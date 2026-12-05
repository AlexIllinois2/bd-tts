# -*- coding: utf-8 -*-
"""TTS 前端适配层（bd-tts 内嵌，Kotlin TextFrontend 的 Python 编排层）。

职责：把任何进引擎的文本统一变成「全注音文本」（[[字词|pin1 yin2 ...]]）。
核心注音自 2026-12 起由 Rust 引擎（rs_engine/，与 Python 版 annotate_tts.py
输出逐字节一致）承担：本层只做编排（SSML 放行 / 标记保护 / 汉字探测）、
经 Chaquopy Java 互操作调 RustBridge，并套增量规则层（frontend_rules.py）。
桌面直跑（无 Android Java）时回退本地 Python 管线 annotate_tts.py。

输入处理约定（与引擎消费端 PinyinInline 的语法保持一致）：
  - 裸汉字 run            → 过 annotate_tts 管线注音
  - 已有 [[字词|拼音]] 标记 → 原样保留（支持部分/全部注音的输入，标记内外互不影响）
  - 整段 SSML（<speak> / <phoneme>）→ 原样放行，绝不二次加工
  - 无汉字（英文/数字/标点）→ 快速直通
  - 词典未就绪 / 出错      → 返回 None，调用方按原文朗读兜底（引擎自带 g2p + 规则）

线程约定：warmup() 与 annotate() 内部有锁，可从任意线程调用；.annotate 是纯函数式
接口，重复输入幂等（全注音文本再次进入时走无汉字快速直通）。
"""
import os
import re
import sys
import threading

_DIR = os.path.dirname(os.path.abspath(__file__))
if _DIR not in sys.path:
    sys.path.insert(0, _DIR)

# 与 PinyinInline.java 的 TAG 正则逐字符一致：词 1~24 字、拼音列 ≤80、词内无 | [ ]。
# （TAG 的唯一事实源在 frontend_rules.py，这里 import 保证两边永不漂移。）
from frontend_rules import TAG as _TAG
_HAN = re.compile(r"[\u3400-\u4dbf\u4e00-\u9fff\uf900-\ufaff]")
_SSML = re.compile(r"<\s*(speak|phoneme)\b", re.I)

_lock = threading.Lock()
_ready = False
_failed = ""          # 非空表示预热失败（含异常摘要），annotate 永久走 None 兜底
_rules_fp = None      # (mtime_ns, size) 指纹：文件没变就不重复解析


def warmup():
    """后台预热。核心注音已由 Rust 引擎承担（Kotlin 侧在调本方法前完成
    RustBridge 初始化与数据装载，约 1 秒）；Python 侧只做轻量规则模块装载。
    完成前 annotate() 一直返回 None。失败会置 _failed 并停止重试。"""
    global _ready, _failed
    with _lock:
        if _ready or _failed:
            return
        try:
            import frontend_rules  # noqa: F401
            _ready = True
        except Exception as exc:
            _failed = "%s: %s" % (type(exc).__name__, exc)


def status():
    """给诊断页 / logcat：ready | loading | failed: ...（含增量规则概况）"""
    if not _ready:
        return "failed: " + _failed if _failed else "loading"
    try:
        import frontend_rules
        return "ready · " + frontend_rules.describe()
    except Exception:
        return "ready"


def set_rules(path, extra_path=None):
    """装载增量规则。path = merged_unified_rule.txt（Java 侧三层合并产物）；
    extra_path = 外挂 py 规则（frontend_extra.py，最高权重，见 frontend_rules.load_extra_py）。
    path=None 清空（听书模式 / 规则总开关关闭）。两个文件按 (mtime, size) 指纹缓存，
    任一变化都整体重装（改外挂 py 不用重启进程）；解析失败清空规则并按原文兜底
    （外挂失败只丢外挂，merged 规则保留）。"""
    global _rules_fp
    with _lock:
        try:
            import frontend_rules
            if path is None:
                if _rules_fp is not None:
                    frontend_rules.clear()
                    _rules_fp = None
                    sys.stderr.write("frontend rules cleared\n")
                return
            st = os.stat(path)
            mfp = (st.st_mtime_ns, st.st_size)
            efp = None
            if extra_path:
                try:
                    est = os.stat(extra_path)
                    efp = (est.st_mtime_ns, est.st_size)
                except OSError:
                    efp = None               # 外挂还没放进来：只有 merged 生效
            fp = (mfp, efp)
            if fp == _rules_fp:
                return
            with open(path, "r", encoding="utf-8") as f:
                text = f.read()
            frontend_rules.load(text)
            try:
                frontend_rules.load_extra_py(extra_path if efp else None)
            except Exception as exc2:
                # 坏外挂只丢外挂：merged 规则保留，朗读不受影响
                import traceback
                traceback.print_exc()
                sys.stderr.write("frontend extra rules load failed: %s\n" % exc2)
                frontend_rules.load_extra_py(None)
            _rules_fp = fp
            sys.stderr.write("frontend rules loaded: %s\n" % frontend_rules.describe())
        except Exception as exc:
            import traceback
            traceback.print_exc()
            sys.stderr.write("frontend rules load failed: %s\n" % exc)
            try:
                import frontend_rules
                frontend_rules.clear()
            except Exception:
                pass
            _rules_fp = None


def _han_outside_tags(text):
    """是否还有 [[...]] 标记之外的裸汉字需要注音。"""
    pos = 0
    for m in _TAG.finditer(text):
        if _HAN.search(text, pos, m.start()):
            return True
        pos = m.end()
    return bool(_HAN.search(text, pos))


def _annotate_segment(seg):
    """一段裸文本：先注音，再套 unified_rule 增量规则（不直接进引擎的那份）。

    注音主路径是 Rust 引擎（RustBridge 经 Chaquopy 的 Java 互操作调用，见
    rs_engine/）：Python 只做编排与规则层，不再常驻 jieba / pypinyin /
    41.3 万词表（内存 450MB → <100MB，预热 30s → <1s）。
    桥不可用（桌面直跑 / Rust 未就绪）回退本地 Python 管线——桌面场景
    annotate_tts 就在同目录，行为与 Rust 版逐字节一致。"""
    out = _rust_annotate(seg)
    if out is None:
        import annotate_tts
        out = annotate_tts.annotate_line(seg)
    if _rules_fp is not None:
        try:
            import frontend_rules
            out = frontend_rules.apply(seg, out)
        except Exception as exc:
            import traceback
            traceback.print_exc()
            sys.stderr.write("frontend rules apply failed: %s\n" % exc)
    return out


_RUST = None     # 缓存 Rust 桥（jclass 代理）；False 表示探测失败（桌面环境）


def _rust_annotate(seg):
    """Android 主路径：经 Chaquopy Java 互操作调 RustBridge.annotateLine。
    返回 None 表示桥不可用（桌面 / 类缺失 / native 返回 null），调用方回退。"""
    global _RUST
    if _RUST is None:
        try:
            from java import jclass
            _RUST = jclass("com.bd.tts.frontend.RustBridge")
        except Exception:
            _RUST = False
    if _RUST is False:
        return None
    try:
        return _RUST.annotateLine(seg)
    except Exception:
        return None


def annotate(text):
    """主入口：裸文本 → 全注音；已注音片段 / SSML 原样保留。
    未就绪返回 None（调用方按原文朗读兜底），出错同样返回 None。"""
    if not text:
        return text
    # SSML（PinyinInline 转换产物或调用方直传）原样放行
    if _SSML.search(text):
        return text
    if _failed:
        return None
    if not _ready:
        return None
    with _lock:
        try:
            if not _han_outside_tags(text):
                return text            # 已全注音 / 纯英文数字：直通
            out = []
            pos = 0
            for m in _TAG.finditer(text):
                out.append(_annotate_segment(text[pos:m.start()]))
                out.append(m.group(0))  # 已有标记原样保留
                pos = m.end()
            out.append(_annotate_segment(text[pos:]))
            return "".join(out)
        except Exception as exc:
            # 单句失败不影响后续句子：记日志（python.stderr → logcat），按原文兜底
            import traceback
            traceback.print_exc()
            sys.stderr.write("frontend annotate failed: %s\n" % exc)
            return None
