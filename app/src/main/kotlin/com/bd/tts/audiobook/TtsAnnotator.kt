package com.bd.tts.audiobook

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.util.Log
import com.bd.tts.frontend.TextFrontend
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.BufferedReader
import java.io.File
import java.io.FileOutputStream
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.nio.ByteBuffer
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction

/**
 * 「生成 tts」：把用户选的 txt 全文经注音前端转成 .tts（听书专用注音版），
 * 同时产出一份注音校对 prompt（`<名字>-prompt.md`）。两个文件都落在系统的
 * Download/ 目录（MediaStore，API 29+；更旧设备退回 app 外部私有目录），
 * 用户可以把这两个文件一起交给 agent（按 prompt 里的规则校对注音错误），
 * 拿回修正后的全文存成 .tts 再添加进书架即可播放。
 *
 * 结构保持：一行进、一行出（.tts 一行 = 一次朗读单元，与 TtsBooks 约定一致）。
 * 注音按批（BATCH_LINES 行）整块送前端——前端是行内 Han 替换，换行原样透传；
 * 批结果行数对不上时退回逐行注音，再失败该批按原文保留，绝不中断整本。
 * 空行 / # 注释行 / 纯标点行原样直通，不浪费前端调用。
 */
object TtsAnnotator {
    private const val TAG = "TtsAnnotator"
    private const val BATCH_LINES = 64
    /** 注音前端冷启动预热较长（词典装载），等它就绪的耐心上限。 */
    private const val FRONTEND_TIMEOUT_MS = 300_000L

    data class State(
        val running: Boolean = false,
        val phase: String = "",      // 当前阶段：等待前端就绪 / 注音中 / 写出中
        val done: Int = 0,           // 已处理行数
        val total: Int = 0,          // 总行数
        val message: String = ""     // 一次性完成 / 失败提示，页面 toast 后调用 clearMessage()
    )

    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state.asStateFlow()

    @Volatile private var worker: Thread? = null

    fun start(appContext: Context, uri: Uri, displayName: String) {
        if (_state.value.running) return
        val app = appContext.applicationContext
        _state.value = State(running = true, phase = "准备中")
        worker = Thread({ run(app, uri, displayName) }, "tts-annotator")
            .apply { isDaemon = true; start() }
    }

    /** 中断当前生成：已写出的 .tts 会保留（半成品），prompt 文件不再写出。 */
    fun cancel() {
        worker?.interrupt()
    }

    fun clearMessage() {
        val s = _state.value
        if (s.message.isNotBlank()) _state.value = s.copy(message = "")
    }

    private fun update(s: State) { _state.value = s }

    private fun run(app: Context, uri: Uri, displayName: String) {
        val base = sanitizeName(displayName)
        try {
            // 0) 探测源文件编码（中文 txt 常见 UTF-8 / GBK / GB18030 / UTF-16）。
            //    输出恒为 UTF-8；探测只影响输入解码。
            update(State(running = true, phase = "探测文件编码"))
            val charset = detectCharset(app, uri)

            // 1) 前端就绪：annotate() 返回 null 即未就绪，内部会自己触发预热。
            update(State(running = true, phase = "等待注音前端就绪（首次约半分钟）"))
            waitFrontendReady(app)

            // 2) 预扫总行数（进度分母）。
            val total = countLines(app, uri, charset)
            update(State(running = true, phase = "注音中", total = total))

            // 3) 逐行注音写出 .tts。
            var done = 0
            // .tts 不是标准文本扩展名，MediaStore 会校验扩展名与 MIME 一致性，
            // 报 octet-stream 最稳（播放端只认字节流，不认 MIME）。
            createOutput(app, "$base.tts", "application/octet-stream").use { os ->
                val w = OutputStreamWriter(os, Charsets.UTF_8)
                BufferedReader(InputStreamReader(
                    app.contentResolver.openInputStream(uri)
                        ?: throw IllegalStateException("所选 txt 文件打不开"),
                    charset)).use { r ->
                    val batch = ArrayList<String>(BATCH_LINES)
                    var first = true
                    fun flushBatch() {
                        if (batch.isEmpty()) return
                        if (Thread.currentThread().isInterrupted) throw InterruptedException()
                        val out = if (batch.all { it.isBlank() }) batch
                                  else annotateBatch(app, batch)
                        for (line in out) {
                            if (!first) w.write("\n")
                            w.write(line)
                            first = false
                        }
                        done += batch.size
                        batch.clear()
                        update(State(running = true, phase = "注音中", done = done, total = total))
                    }
                    while (true) {
                        var line = r.readLine() ?: break
                        // 去 BOM / \r（与 TtsBookReader 的行为一致）
                        if (first && line.isNotEmpty()) line = line.removePrefix("\uFEFF")
                        if (line.endsWith("\r")) line = line.removeSuffix("\r")
                        // 空行 / 注释行原样直通，但会中断当前批（结构必须逐行保真）
                        if (line.isBlank() || line.startsWith("#")) {
                            flushBatch()
                            if (!first) w.write("\n")
                            w.write(line)
                            first = false
                            done++
                            update(State(running = true, phase = "注音中", done = done, total = total))
                            continue
                        }
                        batch.add(line)
                        if (batch.size >= BATCH_LINES) flushBatch()
                    }
                    flushBatch()
                }
            }
            if (Thread.currentThread().isInterrupted) throw InterruptedException()

            // 3) 写出校对 prompt。
            update(State(running = true, phase = "写出校对 prompt", done = done, total = total))
            createOutput(app, "$base-prompt.md", "text/markdown").use { os ->
                os.write(fixPrompt().toByteArray(Charsets.UTF_8))
            }

            update(State(running = false, done = done, total = total,
                message = "已生成 Download/$base.tts 与 $base-prompt.md，" +
                        "两个文件一起交给 agent 校对后再添加进书架"))
        } catch (_: InterruptedException) {
            update(State(running = false, message = "已取消生成"))
        } catch (t: Throwable) {
            Log.e(TAG, "生成 tts 失败", t)
            update(State(running = false, message = "生成失败：${t.message}"))
        } finally {
            worker = null
        }
    }

    /** 注音前端未就绪时轮询等待（annotate 内部会触发预热）；超时抛 InterruptedException。 */
    private fun waitFrontendReady(app: Context) {
        val deadline = System.currentTimeMillis() + FRONTEND_TIMEOUT_MS
        while (TextFrontend.annotate(app, "预热") == null) {
            if (Thread.currentThread().isInterrupted) throw InterruptedException()
            if (System.currentTimeMillis() > deadline) {
                throw IllegalStateException("注音前端长时间未就绪")
            }
            Thread.sleep(500)
        }
    }

    /**
     * 整批注音：前端是行内 Han 替换（换行原样透传），按批调用省 Python 往返。
     * 批结果行数与输入不一致时退回逐行；每行独立失败兜为原文，批结果行数
     * 恒与输入一致（调用方直接按行写出）。
     */
    private fun annotateBatch(app: Context, batch: List<String>): List<String> {
        val joined = batch.joinToString("\n")
        val out = TextFrontend.annotate(app, joined)
        if (out != null) {
            val lines = out.split("\n")
            if (lines.size == batch.size) return lines
        }
        return batch.map { TextFrontend.annotate(app, it) ?: it }
    }

    /**
     * 输入编码探测（输出恒为 UTF-8，探测只决定怎么读）：
     * ① BOM（UTF-8 / UTF-16LE / UTF-16BE）；
     * ② 无 BOM 但采样里有 0x00 → UTF-16（合法 UTF-8 / GB 文本几乎不含 NUL），
     *    按 0 在偶/奇位的分布判 LE / BE；
     * ③ 严格 UTF-8 校验通过 → UTF-8（截尾重试，避免采样边界切碎多字节字符）；
     * ④ 兜底 GB18030（GBK / GB2312 的超集，大陆中文 txt 最常见的非 UTF-8 编码）。
     */
    private fun detectCharset(app: Context, uri: Uri): Charset {
        val buf = ByteArray(64 * 1024)
        var n = 0
        try {
            app.contentResolver.openInputStream(uri)?.use { input ->
                while (n < buf.size) {
                    val r = input.read(buf, n, buf.size - n)
                    if (r <= 0) break
                    n += r
                }
            }
        } catch (t: Throwable) {
            Log.w(TAG, "编码探测读取失败，按 UTF-8 兜底：${t.message}")
            return Charsets.UTF_8
        }
        if (n < 2) return Charsets.UTF_8

        if (buf[0] == 0xEF.toByte() && buf[1] == 0xBB.toByte() && n >= 3 && buf[2] == 0xBF.toByte()) return Charsets.UTF_8
        if (buf[0] == 0xFF.toByte() && buf[1] == 0xFE.toByte()) return Charsets.UTF_16LE
        if (buf[0] == 0xFE.toByte() && buf[1] == 0xFF.toByte()) return Charsets.UTF_16BE

        if (buf.contains(0.toByte())) {
            var even = 0
            var odd = 0
            for (i in 0 until n) if (buf[i] == 0.toByte()) { if (i % 2 == 0) even++ else odd++ }
            return if (odd >= even) Charsets.UTF_16LE else Charsets.UTF_16BE
        }

        // 严格 UTF-8 校验：采样末尾可能切碎多字节字符，末尾裁 1~3 字节重试。
        for (trim in 0..3) {
            try {
                Charsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(buf, 0, n - trim))
                return Charsets.UTF_8
            } catch (_: Throwable) { /* 换下一个 trim 或落到 GB18030 */ }
        }
        Log.i(TAG, "输入编码判定为 GB18030（非 UTF-8 / UTF-16）")
        return try { Charset.forName("GB18030") }
               catch (_: Throwable) { Charset.forName("GBK") }
    }

    /**
     * 数总行数（进度分母）。UTF-8 / GB18030 里 0x0A 只可能是换行
     * （UTF-8 续字节 ≥0x80，GB 双字节首 0x81-0xFE / 次 0x40-0xFE），
     * 字节扫描最快；UTF-16 0x0A 可能落在码元内，必须按字符流数。
     */
    private fun countLines(app: Context, uri: Uri, cs: Charset): Int {
        if (cs == Charsets.UTF_16LE || cs == Charsets.UTF_16BE) {
            return try {
                app.contentResolver.openInputStream(uri)?.use { input ->
                    BufferedReader(InputStreamReader(input, cs)).use { r ->
                        var n = 0
                        while (r.readLine() != null) n++
                        n
                    }
                } ?: -1
            } catch (t: Throwable) {
                Log.w(TAG, "数行数失败（进度分母未知）：${t.message}")
                -1
            }
        }
        return try {
            app.contentResolver.openInputStream(uri)?.use { input ->
                var n = 0
                val buf = ByteArray(64 * 1024)
                var lastByte = -1
                while (true) {
                    val read = input.read(buf)
                    if (read <= 0) break
                    for (i in 0 until read) if (buf[i] == 0x0A.toByte()) n++
                    lastByte = buf[read - 1].toInt()
                }
                if (lastByte >= 0 && lastByte != 0x0A) n + 1 else n
            } ?: -1
        } catch (t: Throwable) {
            Log.w(TAG, "数行数失败（进度分母未知）：${t.message}")
            -1
        }
    }

    /** 输出目标：API 29+ 走 MediaStore Download/（重名自动加 (1)）；旧设备退回 app 外部私有目录。 */
    private fun createOutput(app: Context, name: String, mime: String): java.io.OutputStream {
        return if (Build.VERSION.SDK_INT >= 29) {
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, name)
                put(MediaStore.MediaColumns.MIME_TYPE, mime)
                put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
            }
            val target = app.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                ?: throw IllegalStateException("无法在 Download 创建 $name")
            app.contentResolver.openOutputStream(target)
                ?: throw IllegalStateException("Download/$name 打开输出流失败")
        } else {
            val dir = app.getExternalFilesDir(null) ?: app.filesDir
            FileOutputStream(File(dir, name))
        }
    }

    private fun sanitizeName(raw: String): String =
        raw.substringBeforeLast('.')
            .replace(Regex("[\\\\/:*?\"<>|\\r\\n\\u001f]"), "_")
            .trim()
            .ifBlank { "听书" }
            .take(80)

    /**
     * 注音校对 prompt：与注音 prompt 同一套硬规则，但角色是「校对」——
     * 输入是机器预标注的 .tts，改错音、补漏标、修格式，其余原样保留。
     */
    private fun fixPrompt(): String = """
你是一名听书文本注音校对助手。我会发给你一本已经按「听书专用注音版」标注过的书籍文本，请逐句校对并修复其中的注音标注，然后把修正后的完整全文输出给我。

## 背景
文本用内联注音语法 [[字词|拼音]] 给听书引擎精确标注多音字与易错词读音。文中标注由机器预生成，可能有错音、漏标或格式错误。你的任务是校对：**错的改对、漏的补上、格式违规的修好**，除此之外一个字都不要动。

## 注音语法（硬规则，违反的标注会被引擎静默忽略）
1. 格式：[[字词|拼音 拼音 …]]——竖线右侧是该词每个字的读音，用空格分隔，逐字对应
2. 字词必须是纯汉字（1~24 个字，不含标点/字母/空格）；要标的目标中间有标点时，拆开分别标注
3. 每个音节 = 小写拼音 + 声调数字 1~5（5=轻声），ü 写作 v
4. 儿化音词语: 儿字用none5占位, 拼音后跟r, : [[这儿|zher4 none5]], [[老头儿|lao3 tour2 none5]]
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
""".trim() + "\n"
}
