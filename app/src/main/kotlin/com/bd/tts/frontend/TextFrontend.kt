package com.bd.tts.frontend

import android.content.Context
import android.util.Log
import java.io.File
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.jvm.JvmStatic

/**
 * 注音前端（2026-12 全 Rust 化）：所有要进引擎的文本先经 Rust 引擎
 * （libtxttts.so，jieba + pypinyin + 41.3 万词表 + 语境决策层 + 变调 + 增量规则层）
 * 处理成 [[字词|pin1 yin2]] 全注音文本，再交给 PinyinInline 转 SSML 合成。
 * Chaquopy/内嵌 Python 已整体移除：编排（SSML 放行 / 标记保护 / 汉字探测）、
 * 增量规则（merged + 外挂 LINES）、txt 流水线工具（编码探测 / 行数统计 /
 * 批量注音 / 校对 prompt）全部由 Rust 与本类承担。预热 ~1s、常驻 ~80MB。
 *
 * 语义（rs_engine annotate_full）：
 *   - 显示格式注音 字词(pin1 yin2)（前端主用）→ 转成引擎格式再走注音
 *   - 裸汉字 run            → 全注音（输出恒为引擎格式 [[...]]）
 *   - 已有 [[...]] 标记      → 原样保留（支持部分/全部注音的输入）
 *   - SSML（<speak>/<phoneme>）→ 原样放行
 *   - 未就绪 / 失败 / 出错   → 返回 null，调用方按原文朗读兜底
 *
 * 增量规则：merged_unified_rule.txt 文本经 [RustBridge.setRules] 下发 Rust 解析
 * 应用（TEXT 正则 / WORD_INSIDE 用内置分词 / *n / none5）；外挂规则来源
 * （规则页导入的 .py）只支持 LINES 文本形态——由本类抽取后一并下发；
 * override(raw, annotated) Python 钩子不再支持（检测到即记日志跳过）。
 */
object TextFrontend {
    private const val TAG = "TextFrontend"
    private const val MAX_WARMUP_ATTEMPTS = 3

    private val attempts = AtomicInteger(0)
    // 增量规则（merged_unified_rule.txt）的期望状态：未就绪时先记下，warmup 完成即下发
    private val rulesEnabled = AtomicBoolean(false)
    private val rulesPath = AtomicReferenceCompat()
    private val rulesExtraPath = AtomicReferenceCompat()
    @Volatile private var rulesDesc: String = "无规则"

    /** 兼容 Java 调用方的引用容器（Kotlin AtomicReference 的泛型在 Java 侧不便）。 */
    private class AtomicReferenceCompat {
        @Volatile var value: String? = null
    }

    /**
     * 后台预热（幂等、可重试）：Rust 引擎释放数据 + 装载词典（约 1 秒）。
     * onReady 在就绪后回调（EngineController 借此第一时间下发增量规则）。
     *
     * 常驻入口：[BdTtsApp] 的 Application.onCreate 调用本方法；合成路径里的
     * [annotate] 只在启动预热失败时做兜底重试，正常情况下不会再触发装载。
     */
    @JvmStatic
    fun warmup(context: Context, onReady: Runnable? = null) {
        if (RustBridge.isReady()) { onReady?.run(); return }
        if (attempts.get() >= MAX_WARMUP_ATTEMPTS) return
        Thread {
            try {
                val app = context.applicationContext
                val ok = RustBridge.ensureInit(app)
                if (!ok) throw IllegalStateException("Rust 引擎数据装载失败")
                applyDesiredRules()
                Log.i(TAG, "注音前端就绪 · " + describe())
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
     * 幂等：全注音文本再次进入走无汉字快速直通。
     */
    @JvmStatic
    fun annotate(context: Context, text: String): String? {
        if (text.isEmpty()) return text
        if (!RustBridge.isReady()) {
            warmup(context)   // 还没起来：本轮按原文，别堵合成
            return null
        }
        return RustBridge.annotateLine(text)
    }

    /**
     * annotate 未就绪时的合成兜底归一：把显示格式注音 词(pin1) 转成引擎格式
     * [[词|pin1]]。fromDisplay 是纯字符串函数，不依赖引擎初始化、恒可用。
     * 这样 .tts 注音书冷启动的第一段也能经 PinyinInline 转成 SSML 正确朗读；
     * 否则括号里的拼音会被 mtts 当正文念出来（表现为跳转后第一段「读注音/乱码」，
     * 引擎就绪后的后续段落正常）。对无注音普通文本是恒等变换，无副作用。
     */
    @JvmStatic
    fun fallbackNormalize(text: String): String = RustBridge.fromDisplay(text)

    /** 给诊断页 / 状态展示用。 */
    @JvmStatic
    fun describe(): String = RustBridge.describe() + " · " + rulesDesc

    // ---- txt -> tts 文本流水线能力（原 tts_pipeline.py，Kotlin 化）----

    /** 预注音 .tts 的 agent 校对提示词（原 tts_pipeline.fix_prompt 文案，逐字符一致）。 */
    @JvmStatic
    fun fixPrompt(): String = FIX_PROMPT

    /**
     * 输入 txt 编码探测：BOM → 无 BOM 含 NUL 判 UTF-16 字节序 → 严格 UTF-8 →
     * GB18030 兜底。判定顺序与原 tts_pipeline.detect_charset 一致；调用方只应
     * 传入真实读到的字节（不要传未填充的缓冲区尾部）。
     */
    @JvmStatic
    fun detectCharset(sample: ByteArray): String {
        if (sample.size < 2) return "UTF-8"
        if (sample[0] == 0xEF.toByte() && sample[1] == 0xBB.toByte() && sample[2] == 0xBF.toByte())
            return "UTF-8"
        if (sample[0] == 0xFF.toByte() && sample[1] == 0xFE.toByte()) return "UTF-16LE"
        if (sample[0] == 0xFE.toByte() && sample[1] == 0xFF.toByte()) return "UTF-16BE"
        var even = 0
        var odd = 0
        var hasNul = false
        for ((i, b) in sample.withIndex()) {
            if (b == 0.toByte()) {
                hasNul = true
                if (i % 2 == 0) even++ else odd++
            }
        }
        if (hasNul) return if (odd >= even) "UTF-16LE" else "UTF-16BE"
        // 采样末尾可能切碎多字节字符，裁掉 0~3 字节再试（严格 UTF-8 校验）。
        for (trim in 0..3) {
            val d = if (trim == 0) sample else sample.copyOfRange(0, sample.size - trim)
            if (isStrictUtf8(d)) return "UTF-8"
        }
        return "GB18030"
    }

    private fun isStrictUtf8(data: ByteArray): Boolean = try {
        Charsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
            .decode(ByteBuffer.wrap(data))
        true
    } catch (_: Throwable) {
        false
    }

    /** 流式行数统计器（喂字节块，不整本进内存；与原 LineCounter 语义一致）。 */
    class LineCounter {
        var count = 0
            private set
        private var last = -1

        fun feed(chunk: ByteArray) {
            if (chunk.isNotEmpty()) {
                for (b in chunk) if (b == 0x0A.toByte()) count++
                last = chunk[chunk.size - 1].toInt()
            }
        }

        fun finish(): Int = if (last < 0 || last == 0x0A) count else count + 1

        fun reset() {
            count = 0
            last = -1
        }
    }

    /** 流式批量注音会话（原 AnnotatorSession：空行/注释直通 + 进度累计）。 */
    class Annotator(private val app: Context, total: Int) {
        var total: Int = total
            private set
        var done = 0
            private set

        fun setTotal(t: Int) { total = t }

        /**
         * 一批行（每行独立注音；空行 / # 注释行原样直通）。
         * .tts 主用显示格式 字词(pin1 yin1)：annotate 输出引擎格式 [[字词|pin1]]，
         * 写盘前经 toDisplay 转出（音节校验不过的 TAG 原样保留，朗读不受影响）。
         */
        fun pushLines(lines: List<String>): List<String> = lines.map { line ->
            val out = if (line.isBlank() || line.startsWith("#")) line
                      else annotate(app, line) ?: line
            done++
            RustBridge.toDisplay(out)
        }
    }

    @JvmStatic
    fun newAnnotator(context: Context, total: Int): Annotator = Annotator(context, total)

    /**
     * 下发增量规则：merged_unified_rule.txt（三层合并产物）文本喂给 Rust 增量规则层，
     * 引擎恒为空规则（见 RuleManager.apply）。enabled=false（听书模式 / 规则总
     * 开关短路 / 前端未就绪期）时清空。期望状态先记住，就绪后生效。
     * 外挂规则（frontend_extra.py，最高权重）由 [extraRulesPath] 定位后抽取 LINES 一并下发。
     */
    @JvmStatic
    fun setRules(context: Context, enabled: Boolean, mergedPath: String?) {
        rulesEnabled.set(enabled)
        rulesPath.value = mergedPath
        rulesExtraPath.value = if (enabled) extraRulesPath(context) else null
        applyDesiredRules()
    }

    /**
     * 外挂规则路径（最高权重，热改生效不用重打包）：
     * 1. 内部 files/rules/frontend_extra.py —— 规则页「添加规则文件」导入 .py 的
     *    物化产物（RuleManager.apply 写/删，页面里可启停 / 排序 / 编辑）；
     * 2. 外部 Android/data/<包>/files/rules/frontend_extra.py —— adb push 的手工方式；
     * 3. 都没有时返回外部路径作为 push 落点（抽取时容错「文件尚不存在」）。
     * 页面管理的内部文件优先于手工 push 的外部文件；想用外部的，在规则页禁用 py 来源。
     */
    private fun extraRulesPath(context: Context): String? {
        val internal = File(context.filesDir, "rules/frontend_extra.py")
        if (internal.isFile) return internal.absolutePath
        val ext = context.getExternalFilesDir(null)?.let { File(it, "rules/frontend_extra.py") }
        if (ext != null && ext.isFile) return ext.absolutePath
        return ext?.absolutePath
    }

    /**
     * 从外挂 .py 抽取 LINES 文本（与 unified_rule 同格式的规则文本，Rust 侧解析）。
     * 原 Python exec 的 override(raw, annotated) 钩子不再支持：检测到即记日志跳过。
     * 返回 null = 无有效 LINES。
     */
    private fun extractExtraLines(path: String?): String? {
        if (path == null) return null
        val f = File(path)
        if (!f.isFile) return null
        return try {
            val content = f.readText()
            val m = Regex("(?s)LINES\\s*=\\s*(?:\"\"\"(.*?)\"\"\"|'''(.*?)''')").find(content)
            val lines = m?.let { it.groupValues[1].ifEmpty { it.groupValues[2] } }?.trim()
            if (content.contains(Regex("\\boverride\\s*\\("))) {
                Log.w(TAG, "外挂规则含 override 钩子：全 Rust 化后不再支持，已跳过（LINES 形态不受影响）")
            }
            lines?.takeIf { it.isNotEmpty() }
        } catch (t: Throwable) {
            Log.w(TAG, "外挂规则读取失败：${t.message}")
            null
        }
    }

    private fun applyDesiredRules() {
        try {
            if (!RustBridge.isReady()) return
            val merged = if (rulesEnabled.get()) rulesPath.value?.let { p ->
                File(p).takeIf { it.isFile }?.readText()
            } else null
            val extra = if (rulesEnabled.get()) extractExtraLines(rulesExtraPath.value) else null
            val desc = RustBridge.setRules(merged, extra)
            if (desc != null) rulesDesc = desc
            Log.i(TAG, "增量规则已下发：$rulesDesc")
        } catch (t: Throwable) {
            Log.w(TAG, "增量规则下发失败（下次 applyRules 重试）：" + t.message)
        }
    }
}

/** 校对 prompt 文案（原 tts_pipeline.py _FIX_PROMPT 结构，2026-12 语法改为前端主用的
 *  显示格式 字词(拼音)；txt-to-tts 侧仅作参考保留）。 */
private val FIX_PROMPT = """你是一名听书文本注音校对助手。我会发给你一本已经按「听书专用注音版」标注过的书籍文本，请逐句校对并修复其中的注音标注，然后把修正后的完整全文输出给我。

## 背景
文本用内联注音语法 字词(拼音) 给听书引擎精确标注多音字与易错词读音。文中标注由机器预生成，可能有错音、漏标或格式错误。你的任务是校对：**错的改对、漏的补上、格式违规的修好**，除此之外一个字都不要动。

## 注音语法（硬规则，违反的标注会被当作普通文本重新注音）
1. 格式：字词(拼音 拼音 …)——紧跟在词后面的一对半角括号，括号内是该词每个字的读音，用空格分隔，逐字对应
2. 字词必须是纯汉字（1~24 个字，不含标点/字母/空格）；要标的目标中间有标点时，拆开分别标注
3. 每个音节 = 小写拼音 + 声调数字 1~5（5=轻声），ü 写作 v
4. 儿化音词语：前字韵母后加 r，儿字用 none5 占位：这儿(zher4 none5)、那儿(nar4 none5)、老头儿(lao3 tour2 none5)；"儿"作实义（女儿/儿子/侄儿/婴儿/人名 X儿）不儿化，按本调标 er2
5. 音节个数必须与汉字个数严格相等：单字 了(le5)，双字 手指(shou2 zhi3)，三字 大阪府(da4 ban3 fu3)

## 校对要点
1. 先查格式：括号内音节个数与汉字个数不等、声调数字越界（1~5 之外）、含大写或 ü 的标注，一律按硬规则修复；无法确定读音的标注宁可疑错改对
2. 再查读音：多音字按上下文判断实际读音。引擎严格按数字调朗读、不做连读变调，注音必须写实际变调读音（一手→yi4 shou3、一个→yi2 ge4、不怕→bu2 pa4）
3. 补漏标：所有不带括号注音的裸汉字都要补标；已有标注中正确的部分原样保留，不要重写
4. 英文、数字、标点视发音情况可以部分改用中文标注
5. 多音字变音情况复杂, 不要编写脚本或其他程序批量处理, 而是视作普通的文档翻译任务
6. 不确定的词语请联网搜索掌握相关信息后再标注
7. 节约token: 中途失败了重试时尽量接续而不是无脑重来

## 输出要求
- 输出校正后的完整全文：保持原有分段、换行、标点与所有正确的既有标注，可以顺手修一些明显的错字词，不添加任何解释或前后缀
- 注音一律用上述括号格式 字词(拼音)，不要输出 [[字词|拼音]] 方括号格式（旧文件可兼容读取，但输出不要用）
""".trimIndent() + "\n"
