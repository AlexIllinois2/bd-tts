# -*- coding: utf-8 -*-
"""unified_rule 增量规则层：把 merged_unified_rule.txt 应用到注音前端的输出上。

背景（2026-11-22）：注音前端接管全部发音后，规则文件不再直接喂引擎（引擎恒为
空规则），改为对前端输出做**增量读音覆写**。解析语义与 Java 侧 Rules.java 对齐
（stripComment 括号感知、tab/空格等价、括号跨 token 合并）。

支持范围（vendor 1270 条实测：TEXT 1246 / WORD_INSIDE 34 / PINYIN 3 / POS 1）：
  - 无条件 / NONE 条件：整词覆写（目标 = 字词在文本中的出现处）
  - TEXT(模式) / !TEXT(...)：上下文正则，内层 (...) 圈定目标字；
    括号内 [a|b] 备选转成 Python 的 (?:a|b)，[^城] 否定字符集原样保留
  - WORD_INSIDE(0/-1) / !...：jieba 分词近似（0=词首，-1=词尾；两者同时成立
    = 单字词，与引擎语义一致；引擎分词与 jieba 不完全一致，属近似）
  - 读音：hua4 完整拼音 / *n 只改声调 / none5 与儿化音节（见下）

儿化处理（消费端 [[词|拼音]] 要求逐字对应，无法表达合并式儿化）：
  - none5 占位 → 该字（儿）改标 er5，前一音节的儿化 r 去掉（qir4 → qi4）
  - 目标以「儿」结尾且读音数比字数少 1（如 片儿 ← pianr1）→ 展开成
    pian1 + er5（r 去掉）
不支持（解析时整条跳过并计数）：PINYIN(...) / POS(...)（vendor 共 4 条，其中
「不/一」的变调前端已原生处理）、*6 这类非法声调。

应用顺序：按文件顺序逐条套用，后条覆盖前条（引擎逐条应用的语义）。
  merged 规则先套，外挂 py 规则（load_extra_py，最高权重）后套。
CONTEXT：规则在每段（句）文本内匹配，跨句 / 跨既有 [[...]] 标记的上下文不参与。
"""
import re
import sys

# 与 PinyinInline.java 的 TAG 正则逐字符一致（含两个捕获组：词 + 拼音列）。
TAG = re.compile(r"\[\[([^|\[\]]{1,24})\|([^\[\]]{1,80})\]\]")
_SYL = re.compile(r"^[a-züv]+[1-5]$")
# er 是独立韵母（耳 er3），不是"e + 儿化 r"。_ERHUA 会把 er3 误拆成 e+r+3 → e3，
# 因此匹配时要求 r 前的 base 至少 2 个字母，排除单字母 e+er 结构；
# 真正的儿化 pianr1 / huar2 / ger5 的 base（pian/hua/ge）都 >= 2 字母，不受影响。
_ERHUA = re.compile(r"^([a-züv]{2,})r([1-5])$")
_COND = re.compile(r"^(TEXT|WORD_INSIDE|PINYIN|POS)\((.*)\)$", re.S)

_HEADERS = ("移除:", "新增:", "去重:", "分组:", "排序:", "表单定义:", "页面操作:")


class Rule(object):
    __slots__ = ("word", "pron", "text_res", "text_nots", "wi", "raw")

    def __init__(self, word, pron, text_res, text_nots, wi, raw):
        self.word = word
        self.pron = pron          # 读音列（原样小写）
        self.text_res = text_res  # 已编译的 TEXT 模式（全部须命中）
        self.text_nots = text_nots  # 已编译的 !TEXT 模式（任一命中则整条不生效）
        self.wi = wi              # [(negated, 0|-1), ...]
        self.raw = raw


def _balance(s):
    d = 0
    for ch in s:
        if ch in "([":
            d += 1
        elif ch in ")]":
            d -= 1
    return d


def _strip_comment(line):
    depth = 0
    for i, ch in enumerate(line):
        if ch in "([":
            depth += 1
        elif ch in ")]":
            depth = max(0, depth - 1)
        elif ch == "#" and depth == 0 and (i == 0 or line[i - 1].isspace()):
            return line[:i]
    return line


def _tokens(line):
    body = _strip_comment(line).strip()
    if not body:
        return []
    out, pending, depth = [], "", 0
    for p in body.split():
        if pending:
            pending += " "
        pending += p
        depth += _balance(p)
        if depth <= 0:
            out.append(pending)
            pending, depth = "", 0
    if pending:
        out.append(pending)
    return out


def _is_pron(t):
    return bool(re.match(r"^\*\d+$|^none\d+$|^[a-zA-ZüÜ]+[0-9]$", t))


def _dialect(pat):
    """引擎 TEXT 方言 → Python re：[a|b] 备选转 (?:a|b)，其余原样。

    空备选项必须丢弃：正则 (?:天|安|…|) 里的空臂在任意位置都能匹配空串，
    会让"前置语境"条件形同虚设（实际案例：上游规则 `分 fen4 TEXT([天|…|情|](分))`
    末尾多写一个 | ，导致全书所有"分"被改成 fen4）。备选全空的 [ | ] 编译成
    永不命中 (?!)，该条规则自然失效而不误伤。
    """
    out, i, n = [], 0, len(pat)
    while i < n:
        c = pat[i]
        if c != "[":
            out.append(c)
            i += 1
            continue
        j = pat.find("]", i + 1)
        if j < 0:
            out.append(c)
            i += 1
            continue
        inner = pat[i + 1:j]
        if "|" in inner and not inner.startswith("^"):
            alts = [a for a in inner.split("|") if a]
            if not alts:
                out.append(r"(?!)")
            else:
                out.append("(?:" + "|".join(alts) + ")")
        elif "|" in inner:                     # 否定字符集里的 | 无意义，去掉
            out.append("[" + inner.replace("|", "") + "]")
        else:
            out.append(pat[i:j + 1])
        i = j + 1
    return "".join(out)


def parse(text):
    """解析 merged 规则文本 → (rules, skipped)。skipped = 不支持而跳过的条数。"""
    rules, skipped = [], 0
    for line in text.splitlines():
        s = line.strip()
        if not s or s.startswith("#"):
            continue
        if s.startswith(_HEADERS) or s.startswith("-") or s.startswith("@删除"):
            continue                                  # 合并产物不应出现；防御性跳过
        tk = _tokens(line)
        if len(tk) < 2:
            continue
        word, pron, conds = tk[0], [], tk[1:]
        i = 0
        while i < len(conds) and _is_pron(conds[i]):
            pron.append(conds[i].lower())
            i += 1
        conds = conds[i:]
        if not pron:
            skipped += 1
            continue
        text_res, text_nots, wi, bad = [], [], [], False
        for c in conds:
            neg = c.startswith("!")
            body = c[1:] if neg else c
            if body == "NONE":                        # 无条件关键字
                continue
            m = _COND.match(body)
            if not m:
                bad = True
                break
            kind, arg = m.group(1), m.group(2)
            if kind == "TEXT":
                try:
                    pat = re.compile(_dialect(arg))
                except re.error:
                    bad = True
                    break
                (text_nots if neg else text_res).append(pat)
            elif kind == "WORD_INSIDE":
                if arg not in ("0", "-1"):
                    bad = True
                    break
                wi.append((neg, int(arg)))
            else:                                     # PINYIN / POS：不支持
                bad = True
                break
        if bad:
            skipped += 1
            continue
        rules.append(Rule(word, pron, text_res, text_nots, wi, s))
    return rules, skipped


def _pick_group(m, rule):
    """目标组：优先取长度等于读音数的捕获组，否则第 1 组；无组 = 整个匹配。"""
    if m.re.groups == 0:
        return m.start(), m.end()
    n = len(rule.pron)
    for g in range(1, m.re.groups + 1):
        if m.end(g) - m.start(g) == n:
            return m.start(g), m.end(g)
    return m.start(1), m.end(1)


def _targets(rule, raw):
    """产出规则的目标 span（raw 坐标）。TEXT 用首个模式的捕获组定目标，
    其余 TEXT 模式只作上下文校验；无 TEXT 时目标 = 字词出现处。"""
    if rule.text_res:
        pat = rule.text_res[0]
        for m in pat.finditer(raw):
            yield _pick_group(m, rule)
    else:
        w, start = rule.word, 0
        while True:
            i = raw.find(w, start)
            if i < 0:
                return
            yield i, i + len(w)
            start = i + 1


def _context_ok(rule, raw):
    for pat in rule.text_res[1:]:                 # 其余 TEXT：须命中（作上下文）
        if not pat.search(raw):
            return False
    for pat in rule.text_nots:                    # !TEXT：任一命中即整条失效
        if pat.search(raw):
            return False
    return True


def _han_run_at(raw, idx):
    """idx 所在的连续汉字 run：(run 文本, run 内偏移)；非汉字返回 (None, 0)。"""
    for m in _HAN_RUN.finditer(raw):
        if m.start() <= idx < m.end():
            return m.group(0), idx - m.start()
    return None, 0


_HAN_RUN = re.compile(r"[\u3400-\u4dbf\u4e00-\u9fff\uf900-\ufaff]+")  # = annotate_tts.HAN

_JAVA_BRIDGE = None    # Rust 桥（Chaquopy jclass 代理）；None = 未探测/桌面
_JAVA_TRIED = False


def _segment(run):
    """分词：Android 经 Chaquopy 互操作用 Rust 引擎（与 jieba 0.42 的
    get_DAG + HMM 输出逐字节对齐，见 rs_engine/）；桌面回退本地 jieba。
    失败返回 None → 该条 WORD_INSIDE 条件按不生效处理（不抛）。"""
    global _JAVA_TRIED, _JAVA_BRIDGE
    if not _JAVA_TRIED:
        _JAVA_TRIED = True
        try:
            from java import jclass
            _JAVA_BRIDGE = jclass("com.bd.tts.frontend.RustBridge")
        except Exception:
            _JAVA_BRIDGE = None
    if _JAVA_BRIDGE is not None:
        try:
            return list(_JAVA_BRIDGE.segment(run))
        except Exception:
            return None
    try:
        import jieba
        return jieba.lcut(run)
    except Exception:
        return None


def _word_flag(raw, idx, val):
    """WORD_INSIDE(n)：目标首字在其 jieba 词内的位置标志（jieba 近似）。"""
    run, off = _han_run_at(raw, idx)
    if run is None:
        return False
    words = _segment(run)
    if words is None:
        return False
    p = 0
    for w in words:
        n = len(w)
        if p <= off < p + n:
            if val == 0:
                return off == p
            if val == -1:
                return off == p + n - 1
            return False
        p += n
    return False


def _resolve(p, cur):
    """读音 token → 覆写后的音节；None = 该 token 不可用（跳过）。"""
    if p.startswith("*"):                         # *n 只改声调
        d = p[1:]
        if d not in "12345" or not cur:
            return None
        return cur[:-1] + d
    if p.startswith("none"):                      # 儿化占位 → 儿改标 er+调
        d = p[4:]
        return ("er" + d) if d in "12345" else None
    m = _ERHUA.match(p)                           # pianr1 → pian1（去儿化 r）
    if m:
        p = m.group(1) + m.group(2)
    return p if _SYL.match(p) else None


def _is_han(ch):
    return ("\u3400" <= ch <= "\u4dbf" or "\u4e00" <= ch <= "\u9fff"
            or "\uf900" <= ch <= "\ufaff")


def apply(raw, annotated):
    """把增量规则套到一段注音输出上。结构对不上（标签字序列 ≠ 原文汉字投影）
    时原样返回，绝不硬改。"""
    tags = list(TAG.finditer(annotated))
    if not tags:
        return annotated
    words_pys = []            # [[word, [sy1, sy2, ...]], ...]（可变副本）
    han_seq = []
    for m in tags:
        w, pys = m.group(1), m.group(2).split()
        words_pys.append([w, pys])
        han_seq.extend(w)
    han_positions = [i for i, c in enumerate(raw) if _is_han(c)]
    if han_seq != [raw[i] for i in han_positions]:
        return annotated
    pos2tag = {}
    k = 0
    for ti, (w, _pys) in enumerate(words_pys):
        for si in range(len(w)):
            pos2tag[han_positions[k]] = (ti, si)
            k += 1

    changed = set()
    for rule in _RULES:
        if not _context_ok(rule, raw):
            continue
        for (s, e) in _targets(rule, raw):
            tgt = [pos2tag[i] for i in range(s, e) if i in pos2tag]
            if len(tgt) != len(rule.pron):
                continue                           # 逐字对应不上：跳过该处命中
            # 目标首字必须都在标签里（未注出的字没法覆写）
            if any(i not in pos2tag for i in range(s, e)):
                continue
            ok = True
            for neg, val in rule.wi:
                f = _word_flag(raw, s, val)
                if neg:
                    f = not f
                if not f:
                    ok = False
                    break
            if not ok:
                continue
            pron = rule.pron
            # 目标以「儿」结尾且读音数少 1（片儿 ← pianr1）：展开成 base + er5
            if len(pron) == e - s - 1 and raw[e - 1] == "儿":
                last = pron[-1]
                m2 = _ERHUA.match(last)
                pron = list(pron[:-1]) + [
                    (m2.group(1) + m2.group(2)) if m2 else last, "er5"]
            if len(pron) != e - s:
                continue
            for (ti, si), p in zip(tgt, pron):
                cur = words_pys[ti][1][si]
                new = _resolve(p, cur)
                if new and new != cur:
                    words_pys[ti][1][si] = new
                    changed.add(ti)

    if not changed:
        return _override(raw, annotated)
    out, last = [], 0
    for ti, m in enumerate(tags):
        out.append(annotated[last:m.start()])
        if ti in changed:
            w, pys = words_pys[ti]
            out.append("[[" + w + "|" + " ".join(pys) + "]]")
        else:
            out.append(m.group(0))
        last = m.end()
    out.append(annotated[last:])
    return _override(raw, "".join(out))


_RULES = []          # 由 frontend_adapter.set_rules 装载（merged 解析结果 + 外挂 py 追加）
_SKIPPED = 0         # merged 里解析不支持的条数
_OVERRIDE = None     # 外挂 py 可选的 override(raw, annotated) 钩子
_EXTRA_N = 0         # 外挂 py 的 LINES 解析出的条数（仅展示用）
_SKIPPED_EXTRA = [0]  # 外挂 py 的 LINES 里解析不支持的条数


def load(text):
    global _RULES, _SKIPPED
    _RULES, _SKIPPED = parse(text)
    _reset_extra()          # merged 重新装载时外挂必然随后重装（adapter 固定两次连调）


def load_extra_py(path):
    """装载最高权重的外挂 py 规则（如 Android/data/<pkg>/files/rules/frontend_extra.py，
    adb push 即可改动，不用重打包安装）。path=None 仅复位外挂状态。

    文件支持两种形态（可只用其一）：
      LINES = \"\"\"           # 与 unified_rule 同格式的规则文本（复用 parse，语义零新增）
      行\txing2\tTEXT(雪中悍刀(行))
      \"\"\"
      def override(raw, annotated):   # 文本格式表达不了的任意加工；返回新注音文本
          return annotated            #   返回非字符串视为放弃本次加工

    LINES 追加在 merged 规则之后：本层「后条覆盖前条」语义使外挂自然获得最高权重。
    exec 抛异常时由 adapter 兜住：merged 规则保留、外挂丢弃，不阻断朗读。
    """
    global _OVERRIDE, _EXTRA_N
    _reset_extra()
    if not path:
        return
    ns = {"__name__": "frontend_extra"}
    with open(path, "r", encoding="utf-8") as f:
        exec(compile(f.read(), path, "exec"), ns)
    lines = ns.get("LINES")
    if lines:
        rules, sk = parse(str(lines))
        _RULES.extend(rules)               # 后条覆盖前条 → 外挂最高权重
        _EXTRA_N = len(rules)
        _SKIPPED_EXTRA[0] = sk
    fn = ns.get("override")
    if callable(fn):
        _OVERRIDE = fn


def _reset_extra():
    global _OVERRIDE, _EXTRA_N
    _OVERRIDE, _EXTRA_N = None, 0
    _SKIPPED_EXTRA[0] = 0


def _override(raw, annotated):
    """套用外挂 override 钩子；钩子异常 / 返回非字符串都按未加工处理。"""
    if _OVERRIDE is None:
        return annotated
    try:
        r = _OVERRIDE(raw, annotated)
    except Exception as exc:
        sys.stderr.write("frontend extra override failed: %s\n" % exc)
        return annotated
    return r if isinstance(r, str) else annotated


def clear():
    global _RULES, _SKIPPED
    _RULES, _SKIPPED = [], 0
    _reset_extra()


def describe():
    parts = ["规则 %d 条（跳过 %d）" % (len(_RULES), _SKIPPED) if _RULES else "无规则"]
    if _EXTRA_N:
        parts.append("外挂 py +%d 条" % _EXTRA_N)
    if _OVERRIDE is not None:
        parts.append("外挂 override 钩子")
    return " · ".join(parts)
