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
import java.nio.charset.Charset

/**
 * 「生成 tts」：把用户选的 txt 全文经注音前端转成 .tts（听书专用注音版），
 * 同时产出一份注音校对 prompt（`<名字>-prompt.md`）。两个文件都落在系统的
 * Download/ 目录（MediaStore，API 29+；更旧设备退回 app 外部私有目录），
 * 用户可以把这两个文件一起交给 agent（按 prompt 里的规则校对注音错误），
 * 拿回修正后的全文存成 .tts 再添加进书架即可播放。
 *
 * 文本注音能力（编码探测、流式行数统计、批量注音、空行/注释直通、进度累计、
 * 校对 prompt 文案）全部来自 submodule txt-to-tts 的 tts_pipeline.py；本类只做
 * App 层的事：SAF 选文件、按批喂字节/文本、把进度映射到 StateFlow、MediaStore 落盘。
 *
 * 结构保持：一行进、一行出（.tts 一行 = 一次朗读单元，与 TtsBooks 约定一致）。
 * 按 PUSH_BATCH_LINES 行整批推给流水线会话，会话保证输出行数与输入一致；
 * 会话异常时该批按原文保留，绝不中断整本。
 */
object TtsAnnotator {
    private const val TAG = "TtsAnnotator"
    /** 仅控制喂给流水线会话的 I/O 批大小；注音逻辑在 tts_pipeline.py。 */
    private const val PUSH_BATCH_LINES = 64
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

            // 2) 预扫总行数（进度分母），建立流水线会话。
            val total = countLines(app, uri)
            val annotator = TextFrontend.newAnnotator(app, total)
                ?: throw IllegalStateException("注音流水线会话创建失败")
            update(State(running = true, phase = "注音中", total = total))

            // 3) 逐行写出 .tts；空行/注释直通、批量注音与进度累计均由流水线会话负责。
            // .tts 不是标准文本扩展名，MediaStore 会校验扩展名与 MIME 一致性，
            // 报 octet-stream 最稳（播放端只认字节流，不认 MIME）。
            createOutput(app, "$base.tts", "application/octet-stream").use { os ->
                // Writer 必须 close（use）而不能只关底层流：StreamEncoder 里
                // 未满 8KB 的尾巴不 flush 就会丢，输出被截断在 8KB 整数倍。
                OutputStreamWriter(os, Charsets.UTF_8).use { w ->
                    BufferedReader(InputStreamReader(
                        app.contentResolver.openInputStream(uri)
                            ?: throw IllegalStateException("所选 txt 文件打不开"),
                        charset)).use { r ->
                        val batch = ArrayList<String>(PUSH_BATCH_LINES)
                        var first = true
                        fun flushBatch() {
                            if (batch.isEmpty()) return
                            if (Thread.currentThread().isInterrupted) throw InterruptedException()
                            val joined = batch.joinToString("\n")
                            val lines = try {
                                val out = annotator.callAttr("push_lines", joined).toString()
                                val split = out.split("\n")
                                if (split.size == batch.size) split else batch
                            } catch (t: Throwable) {
                                Log.w(TAG, "批量注音失败，本批按原文保留：" + t.message)
                                batch
                            }
                            for (line in lines) {
                                if (!first) w.write("\n")
                                w.write(line)
                                first = false
                            }
                            batch.clear()
                            val doneNow = annotator.callAttr("done").toInt()
                            update(State(running = true, phase = "注音中", done = doneNow, total = total))
                        }
                        while (true) {
                            var line = r.readLine() ?: break
                            // 去 BOM / \r（与 TtsBookReader 的行为一致）
                            if (first && line.isNotEmpty()) line = line.removePrefix("\uFEFF")
                            if (line.endsWith("\r")) line = line.removeSuffix("\r")
                            batch.add(line)
                            if (batch.size >= PUSH_BATCH_LINES) flushBatch()
                        }
                        flushBatch()
                    }
                }
            }
            if (Thread.currentThread().isInterrupted) throw InterruptedException()

            // 4) 写出校对 prompt（文案来自 txt-to-tts/tts_pipeline.py）。
            val doneAtPrompt = annotator.callAttr("done").toInt()
            update(State(running = true, phase = "写出校对 prompt", done = doneAtPrompt, total = total))
            createOutput(app, "$base-prompt.md", "text/markdown").use { os ->
                os.write((TextFrontend.fixPrompt(app) ?: "").toByteArray(Charsets.UTF_8))
            }

            val finalDone = annotator.callAttr("done").toInt()
            update(State(running = false, done = finalDone, total = total,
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
     * 输入编码探测（输出恒为 UTF-8，探测只决定怎么读）。
     * 判定算法来自 txt-to-tts/tts_pipeline.py，App 只负责采样与 Charset 映射。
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
        val name = TextFrontend.detectCharset(app, buf.copyOf(n)) ?: return Charsets.UTF_8
        return try {
            val cs = Charset.forName(name)
            if (cs != Charsets.UTF_8 && cs != Charsets.UTF_16LE && cs != Charsets.UTF_16BE)
                Log.i(TAG, "输入编码判定为 $name")
            cs
        } catch (t: Throwable) {
            Log.w(TAG, "未知编码 $name，按 UTF-8 兜底：${t.message}")
            Charsets.UTF_8
        }
    }

    /**
     * 数总行数（进度分母）。算法来自 txt-to-tts/tts_pipeline.py：
     * 流式喂字节块，UTF-16 的 0x0A 码元同样按字节统计，与逐行解码结果一致。
     */
    private fun countLines(app: Context, uri: Uri): Int {
        val counter = TextFrontend.newLineCounter(app) ?: return -1
        return try {
            app.contentResolver.openInputStream(uri)?.use { input ->
                val buf = ByteArray(64 * 1024)
                while (true) {
                    val read = input.read(buf)
                    if (read <= 0) break
                    counter.callAttr("feed", buf.copyOf(read))
                }
                counter.callAttr("finish").toInt()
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

}
