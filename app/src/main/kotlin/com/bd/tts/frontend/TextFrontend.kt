package com.bd.tts.frontend

import android.content.Context
import android.util.Log
import com.chaquo.python.PyObject
import com.chaquo.python.Python
import com.chaquo.python.android.AndroidPlatform
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.jvm.JvmStatic

/**
 * 注音前端（源码来自 git submodule txt-to-tts）：所有要进引擎的文本先经注音
 * 前端处理成 [[字词|pin1 yin2]] 全注音文本，再交给 PinyinInline 转 SSML 合成。
 * 架构（2026-12 Rust 化后）：Rust 引擎（libtxttts.so，jieba + pypinyin +
 * 41.3 万词表 + 语境决策层 + 变调）承担核心注音；内嵌 Python 只做编排
 * （SSML 放行 / 标记保护 / 汉字探测）与增量规则层（merged + 外挂 py），
 * 经 Chaquopy Java 互操作回调 [RustBridge]。预热从 ~30s 降到 ~1s，
 * 常驻内存从 ~450MB 降到 ~100MB 以内。
 * txt→tts 的编码探测、流式行数、批量注音会话、进度与校对 prompt 由同一
 * submodule 的 tts_pipeline.py 提供。
 *
 * 语义（frontend_adapter.py）：
 *   - 裸汉字 run            → 全注音
 *   - 已有 [[...]] 标记      → 原样保留（支持部分/全部注音的输入）
 *   - SSML（<speak>/<phoneme>）→ 原样放行
 *   - 未就绪 / 失败 / 出错   → 本方法返回 null，调用方按原文朗读兜底
 *
 * 生命周期：EngineController 构造时 warmup（后台线程先 RustBridge 装数据
 * 再起 Python，期间所有句子按原文合成，不影响可用性）。
 * GIL + 适配层锁保证 Python 侧串行，Rust 侧 Data 不可变线程安全。
 */
object TextFrontend {
    private const val TAG = "TextFrontend"
    private const val MODULE = "frontend_adapter"
    private const val MAX_WARMUP_ATTEMPTS = 3

    private val started = AtomicBoolean(false)
    private val attempts = AtomicInteger(0)
    private val moduleRef = AtomicReference<PyObject?>(null)
    private val pyLock = Any()
    // 增量规则（merged_unified_rule.txt）的期望状态：未就绪时先记下，warmup 完成即下发
    private val rulesEnabled = AtomicBoolean(false)
    private val rulesPath = AtomicReference<String?>(null)
    private val rulesExtraPath = AtomicReference<String?>(null)

    /**
     * 后台预热（幂等、可重试）：Rust 引擎装载词典 → 启动 Python（编排+规则层）。
     * onReady 在就绪后回调（EngineController 借此第一时间下发增量规则）。
     * 自 2026-12 起核心注音由 Rust 承担（数据释放+装载约 1 秒），Python 不再
     * 装 jieba / 大词表；Rust 失败时 Python 侧 annotate 会走 None → 原文兜底，
     * 规则层照常可用。
     */
    @JvmStatic
    fun warmup(context: Context, onReady: Runnable? = null) {
        val app = context.applicationContext
        if (moduleRef.get() != null) { onReady?.run(); return }
        if (attempts.get() >= MAX_WARMUP_ATTEMPTS) return
        Thread {
            try {
                RustBridge.ensureInit(app)          // 核心注音引擎（失败仅降级，不阻断）
                ensureStarted(app)
                val m = Python.getInstance().getModule(MODULE)
                m.callAttr("warmup")          // Python 侧自锁；内部失败不抛，用 status() 区分
                moduleRef.set(m)
                applyDesiredRules(m)
                Log.i(TAG, "注音前端就绪 · " + m.callAttr("status").toString())
                onReady?.run()
            } catch (t: Throwable) {
                val n = attempts.incrementAndGet()
                Log.w(TAG, "注音前端预热失败（$n/$MAX_WARMUP_ATTEMPTS），朗读按原文兜底：${t.message}")
            }
        }.apply { name = "tts-frontend-warmup"; isDaemon = true }.start()
    }

    /**
     * 合成前调用：返回注音后的文本；null 表示前端未就绪 / 失败 / 本句出错，
     * 调用方应直接用原文继续（引擎自带 g2p + 规则仍然兜底）。
     * 幂等：全注音文本再次进入走适配层无汉字快速直通。
     */
    @JvmStatic
    fun annotate(context: Context, text: String): String? {
        if (text.isEmpty()) return text
        val m = moduleRef.get()
        if (m == null) {
            warmup(context)   // 还没起来：本轮按原文，别堵合成
            return null
        }
        return try {
            synchronized(pyLock) { m.callAttr("annotate", text)?.toString() }
        } catch (t: Throwable) {
            Log.w(TAG, "注音失败，本句按原文朗读：" + t.message)
            null
        }
    }

    /** 给诊断页 / 状态展示用。 */
    @JvmStatic
    fun describe(): String = try {
        val m = moduleRef.get()
        if (m == null) "未就绪（重试 ${attempts.get()}/$MAX_WARMUP_ATTEMPTS）"
        else RustBridge.describe() + " · " + m.callAttr("status").toString()
    } catch (t: Throwable) {
        "异常：" + t.message
    }

    // ---- txt -> tts 文本流水线能力（来自 submodule txt-to-tts/tts_pipeline.py）----
    // 这些接口只依赖轻量模块，不需要等 annotate_tts 的 41 万词表 warmup 完成。

    private fun pipeline(context: Context): PyObject? = try {
        ensureStarted(context.applicationContext)
        Python.getInstance().getModule("tts_pipeline")
    } catch (t: Throwable) {
        Log.w(TAG, "流水线模块加载失败：" + t.message)
        null
    }

    /** 输入 txt 编码探测，返回 UTF-8 / UTF-16LE / UTF-16BE / GB18030。 */
    @JvmStatic
    fun detectCharset(context: Context, sample: ByteArray): String? = try {
        pipeline(context)?.callAttr("detect_charset", sample)?.toString()
    } catch (t: Throwable) {
        Log.w(TAG, "编码探测失败：" + t.message)
        null
    }

    /** 流式行数统计器（喂字节块，不整本进内存）。 */
    @JvmStatic
    fun newLineCounter(context: Context): PyObject? = pipeline(context)?.callAttr("new_line_counter")

    /** 流式批量注音会话；total 仅用于进度分母。 */
    @JvmStatic
    fun newAnnotator(context: Context, total: Int): PyObject? =
        pipeline(context)?.callAttr("new_annotator", total)

    /** 预注音 .tts 的 agent 校对提示词。 */
    @JvmStatic
    fun fixPrompt(context: Context): String? = try {
        pipeline(context)?.callAttr("fix_prompt")?.toString()
    } catch (t: Throwable) {
        Log.w(TAG, "提示词生成失败：" + t.message)
        null
    }

    /**
     * 下发增量规则：merged_unified_rule.txt（三层合并产物）只喂给前端，
     * 引擎恒为空规则（见 RuleManager.apply）。enabled=false（听书模式 / 规则总
     * 开关短路 / 前端未就绪期）时传 None 清空。期望状态先记住，Python 就绪后生效。
     * 外挂 py 规则（frontend_extra.py，最高权重）由 [extraRulesPath] 定位后一并下发。
     */
    @JvmStatic
    fun setRules(context: Context, enabled: Boolean, mergedPath: String?) {
        rulesEnabled.set(enabled)
        rulesPath.set(mergedPath)
        rulesExtraPath.set(if (enabled) extraRulesPath(context) else null)
        val m = moduleRef.get() ?: return
        applyDesiredRules(m)
    }

    /**
     * 外挂 py 规则路径（最高权重，热改生效不用重打包）：
     * 1. 内部 files/rules/frontend_extra.py —— 规则页「添加规则文件」导入 .py 的
     *    物化产物（RuleManager.apply 写/删，页面里可启停 / 排序 / 编辑）；
     * 2. 外部 Android/data/<包>/files/rules/frontend_extra.py —— adb push 的手工方式；
     * 3. 都没有时返回外部路径作为 push 落点（Python 侧容错「文件尚不存在」）。
     * 页面管理的内部文件优先于手工 push 的外部文件；想用外部的，在规则页禁用 py 来源。
     */
    private fun extraRulesPath(context: Context): String? {
        val internal = File(context.filesDir, "rules/frontend_extra.py")
        if (internal.isFile) return internal.absolutePath
        val ext = context.getExternalFilesDir(null)?.let { File(it, "rules/frontend_extra.py") }
        if (ext != null && ext.isFile) return ext.absolutePath
        return ext?.absolutePath
    }

    private fun applyDesiredRules(m: PyObject) {
        try {
            synchronized(pyLock) {
                m.callAttr("set_rules",
                        if (rulesEnabled.get()) rulesPath.get() else null,
                        if (rulesEnabled.get()) rulesExtraPath.get() else null)
            }
        } catch (t: Throwable) {
            Log.w(TAG, "增量规则下发失败（下次 applyRules 重试）：" + t.message)
        }
    }

    private fun ensureStarted(context: Context) {
        if (started.get()) return
        synchronized(started) {
            if (!started.get()) {
                Python.start(AndroidPlatform(context))
                started.set(true)
            }
        }
    }
}
