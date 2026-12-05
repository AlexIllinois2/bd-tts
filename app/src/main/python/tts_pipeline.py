# -*- coding: utf-8 -*-
"""听书 txt -> tts 的可复用文本流水线能力。

本模块是「文本注音能力」的单一真相源，供 bd-tts 通过 Chaquopy 内嵌 Python 调用：

  - detect_charset(sample)      中文 txt 编码探测（UTF-8 / UTF-16LE / UTF-16BE / GB18030）
  - new_line_counter()          流式行数统计（喂字节块，不整本进内存）
  - new_annotator(total)        流式批量注音会话：调用方逐批推入文本行，会话负责
                                空行/注释行直通、已有 [[...]] 标记保护、增量规则应用、
                                进度累计
  - fix_prompt()                预注音 .tts 交给 agent 校对时使用的提示词

设计约定：
  - 模块顶层不 import annotate_tts / jieba / frontend_rules，避免仅做编码探测时
    触发大词表装载；重量级 import 推迟到真正需要注音时。
  - push_lines 接收用 "\n" 拼接的一批文本行，返回同样行数的结果（"\n" 拼接）。
    调用方负责 UTF-8 落盘与 MediaStore/SAF 文件选择，属于 App 层职责。
  - 进度由会话对象累计，调用方只读取 done()/total() 映射到 UI 状态。
"""
import codecs  # noqa: F401  保留以便后续扩展 BOM/编码工具

SAMPLE_BYTES = 64 * 1024
BATCH_LINES = 64


_FIX_PROMPT = """你是一名听书文本注音校对助手。我会发给你一本已经按「听书专用注音版」标注过的书籍文本，请逐句校对并修复其中的注音标注，然后把修正后的完整全文输出给我。

## 背景
文本用内联注音语法 [[字词|拼音]] 给听书引擎精确标注多音字与易错词读音。文中标注由机器预生成，可能有错音、漏标或格式错误。你的任务是校对：**错的改对、漏的补上、格式违规的修好**，除此之外一个字都不要动。

## 注音语法（硬规则，违反的标注会被引擎静默忽略）
1. 格式：[[字词|拼音 拼音 …]]——竖线右侧是该词每个字的读音，用空格分隔，逐字对应
2. 字词必须是纯汉字（1~24 个字，不含标点/字母/空格）；要标的目标中间有标点时，拆开分别标注
3. 每个音节 = 小写拼音 + 声调数字 1~5（5=轻声），ü 写作 v
4. 儿化音词语：前字韵母后加 r，儿字用 none5 占位：[[这儿|zher4 none5]]、[[那儿|nar4 none5]]、[[老头儿|lao3 tour2 none5]]；"儿"作实义（女儿/儿子/侄儿/婴儿/人名 X儿）不儿化，按本调标 er2
5. 音节个数必须与汉字个数严格相等：单字 [[了|le5]]，双字 [[手指|shou2 zhi3]]，三字 [[大阪府|da4 ban3 fu3]]

## 校对要点
1. 先查格式：竖线两侧音节个数与汉字个数不等、声调数字越界（1~5 之外）、含大写或 ü 的标注，一律按硬规则修复；无法确定读音的标注宁可疑错改对
2. 再查读音：多音字按上下文判断实际读音。引擎严格按数字调朗读、不做连读变调，注音必须写实际变调读音（一手→yi4 shou3、一个→yi2 ge4、不怕→bu2 pa4）
3. 补漏标：所有不在 [[...]] 内的裸汉字都要补标；已有标注中正确的部分原样保留，不要重写
4. 英文、数字、标点视发音情况可以部分改用中文标注
5. 多音字变音情况复杂, 不要编写脚本或其他程序批量处理, 而是视作普通的文档翻译任务
6. 不确定的词语请联网搜索掌握相关信息后再标注
7. 节约token: 中途失败了重试时尽量接续而不是无脑重来

## 输出要求
- 输出校正后的完整全文：保持原有分段、换行、标点与所有正确的既有标注，可以顺手修一些明显的错字词，不添加任何解释或前后缀
""".strip() + "\n"


def _as_bytes(sample):
    """兼容 Python bytes / bytearray / Java byte[] / 整数列表。"""
    if sample is None:
        return b""
    if isinstance(sample, (bytes, bytearray, memoryview)):
        return bytes(sample)
    try:
        return bytes(sample)
    except (TypeError, ValueError):
        return b""


def detect_charset(sample):
    """探测中文 txt 输入编码，返回规范编码名字符串。

    判定顺序与听书前端既有规则一致：
      BOM -> 无 BOM 但含 NUL 判 UTF-16 字节序 -> 严格 UTF-8 -> GB18030 兜底。
    调用方只应传入真实读到的字节（不要传入未填充的缓冲区尾部）。
    """
    data = _as_bytes(sample)
    size = len(data)
    if size < 2:
        return "UTF-8"

    if data[:3] == b"\xef\xbb\xbf":
        return "UTF-8"
    if data[:2] == b"\xff\xfe":
        return "UTF-16LE"
    if data[:2] == b"\xfe\xff":
        return "UTF-16BE"

    even = odd = 0
    has_nul = False
    for i, b in enumerate(data):
        if b == 0:
            has_nul = True
            if i % 2 == 0:
                even += 1
            else:
                odd += 1
    if has_nul:
        return "UTF-16LE" if odd >= even else "UTF-16BE"

    # 采样末尾可能切碎多字节字符，裁掉 0~3 字节再试。
    for trim in range(4):
        try:
            (data[:size - trim] if trim else data).decode("utf-8", "strict")
            return "UTF-8"
        except UnicodeDecodeError:
            continue
    return "GB18030"


class LineCounter(object):
    """流式统计物理行数；feed 接收字节块，finish 给出总行数。"""

    def __init__(self):
        self.count = 0
        self.last = -1

    def feed(self, chunk):
        data = _as_bytes(chunk)
        if data:
            self.count += data.count(b"\n")
            self.last = data[-1]
        return self.count

    def finish(self):
        if self.last < 0 or self.last == 0x0A:
            return self.count
        return self.count + 1

    def reset(self):
        self.count = 0
        self.last = -1


class AnnotatorSession(object):
    """流式批量注音会话。

    push_lines 接收一批用 "\n" 拼接的文本行，返回同样行数的注音结果。
    空行 / # 注释行原样直通；其余行交给 frontend_adapter.annotate
    （保留已有 [[...]] 标记、SSML，并应用已下发的增量规则）。
    """

    def __init__(self, total=0):
        self._total = int(total or 0)
        self._done = 0

    def set_total(self, total):
        self._total = int(total or 0)
        return self._total

    def done(self):
        return self._done

    def total_count(self):
        return self._total

    def progress(self):
        return {"done": self._done, "total": self._total}

    def reset(self):
        self._done = 0

    def push_lines(self, lines_text):
        if lines_text is None:
            return ""
        text = str(lines_text)
        if text == "":
            return ""

        out = []
        for line in text.split("\n"):
            if not line.strip() or line.startswith("#"):
                out.append(line)
            else:
                import frontend_adapter
                annotated = frontend_adapter.annotate(line)
                out.append(annotated if annotated is not None else line)
            self._done += 1
        return "\n".join(out)


def new_line_counter():
    return LineCounter()


def new_annotator(total=0):
    return AnnotatorSession(total)


def fix_prompt():
    """预注音 .tts 交给 agent 校对时的提示词（与 App 侧文案解耦）。"""
    return _FIX_PROMPT


__all__ = [
    "SAMPLE_BYTES", "BATCH_LINES",
    "detect_charset", "LineCounter", "AnnotatorSession",
    "new_line_counter", "new_annotator", "fix_prompt",
]
