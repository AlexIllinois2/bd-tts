package com.bd.tts.audiobook

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.graphics.drawable.Icon
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.media.session.MediaSession
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import com.bd.tts.engine.EngineController
import com.bd.tts.engine.PcmSink
import com.bd.tts.sound.Knobs
import com.bd.tts.sound.SoundProfiles
import com.bd.tts.sound.StereoWiden
import com.bd.tts.ui.MainActivity
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.max

/**
 * 听书前台播放服务：把一行按句末标点切句、长句再切片段，**逐片段**合成播放。
 *
 * 合成流水线：producer 线程用游标按「行 → 句 → 片段」顺序持续合成，放进有界队列
 * （默认领先播放位置多个片段）；worker 线程只管从队列取现成 PCM 播放。宿主合成
 * 往往比播放慢，提前排队能把长句的等待藏进前面几句的播放时间里，消除句间卡顿。
 * 队列有背压：播得慢时 producer 停在队列满处，不会无限合成占用内存。
 *
 * 暂停 / 跳行用「代数（generation）」作令牌：引擎合成同步且不可中断，旧任务合成完
 * 发现代数变了就丢弃；队列元素带代数校验，跳行 / 停止时整队作废，不会串音。
 * 音频用 WRITE_NON_BLOCKING，暂停能在片段内部立即生效。
 */
class AudiobookService : Service() {

    companion object {
        const val ACTION_PLAY = "com.bd.tts.audiobook.PLAY"
        const val ACTION_PAUSE = "com.bd.tts.audiobook.PAUSE"
        const val ACTION_RESUME = "com.bd.tts.audiobook.RESUME"
        const val ACTION_TOGGLE = "com.bd.tts.audiobook.TOGGLE"
        const val ACTION_STOP = "com.bd.tts.audiobook.STOP"
        const val ACTION_PREV = "com.bd.tts.audiobook.PREV"
        const val ACTION_NEXT = "com.bd.tts.audiobook.NEXT"
        const val ACTION_SEEK = "com.bd.tts.audiobook.SEEK"
        const val EXTRA_BOOK = "book"
        const val EXTRA_LINE = "line"          // 0 基行号；-1 = 按记忆续播
        const val EXTRA_SENTENCE = "sentence"  // 0 基行内句号；-1 = 该行最后一句

        private const val CHANNEL_ID = "bd_audiobook"
        private const val NOTIF_ID = 2001
        private const val TAG = "BdAudiobook"
        /** 单行送给引擎的上限：超长行不截断会把 native 前端和内存拖垮。 */
        private const val MAX_SYNTH_CHARS = 2000
        /** 进度每 3 秒落盘一次即可；行切换 / 暂停 / 停止时强制落盘。 */
        private const val SAVE_INTERVAL_MS = 3000L
        /**
         * 预合成队列容量：领先播放位置这么多个片段。流式模式下每块 PCM 约 350ms，
         * 8 块 ≈ 2.8s 缓冲；播得慢时 producer 停在队列满处，不会无限增长。
         */
        private const val PREFETCH_QUEUE_SIZE = 8

        /**
         * line < 0 表示按记忆的位置续播（此时 sentence 被忽略）。
         * sentence >= 0 为行内 0 基句号，-1 表示从该行最后一句开始。
         */
        fun play(c: Context, bookId: String, line: Int = -1, sentence: Int = 0) {
            start(c, Intent(c, AudiobookService::class.java).setAction(ACTION_PLAY)
                .putExtra(EXTRA_BOOK, bookId).putExtra(EXTRA_LINE, line)
                .putExtra(EXTRA_SENTENCE, sentence))
        }

        fun control(c: Context, action: String) {
            start(c, Intent(c, AudiobookService::class.java).setAction(action))
        }

        fun pause(c: Context) = control(c, ACTION_PAUSE)
        fun resume(c: Context) = control(c, ACTION_RESUME)
        fun stop(c: Context) = control(c, ACTION_STOP)
        fun prev(c: Context) = control(c, ACTION_PREV)
        fun next(c: Context) = control(c, ACTION_NEXT)

        /** 按行跳转（进度条 / 跳行对话框用），从该行第 sentence 句开始；sentence = -1 表示末句。 */
        fun seek(c: Context, line: Int, sentence: Int = 0) {
            start(c, Intent(c, AudiobookService::class.java).setAction(ACTION_SEEK)
                .putExtra(EXTRA_LINE, line).putExtra(EXTRA_SENTENCE, sentence))
        }

        private fun start(c: Context, i: Intent) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) c.startForegroundService(i)
            else @Suppress("DEPRECATION") c.startService(i)
        }
    }

    private val lock = Object()
    private val gen = AtomicInteger(0)
    private val main = Handler(Looper.getMainLooper())
    @Volatile private var worker: Thread? = null
    @Volatile private var paused = false
    @Volatile private var bookId = ""
    @Volatile private var lineIndex = 0        // 当前朗读行的 0 基行号
    @Volatile private var sentenceIndex = 0    // 当前朗读行的行内 0 基句号
    @Volatile private var lineCount = 0        // 全书总行数
    @Volatile private var byteOffset = 0L      // 当前朗读行的行首字节偏移（定位用）
    @Volatile private var fileSize = 0L        // 文件总字节数
    @Volatile private var currentReader: TtsBookReader? = null
    private var lastPublishedLine = -1L        // worker 已发布显示文本的行首，避免同行重复更新
    private var lastPublishedSeq = -1L         // worker 已发布 UI 的片段 seq：流式块只在句首刷一次

    /**
     * 一个朗读片段：行号 + 行首字节偏移 + 行内句号 + 句内片段号 + 全局序号。
     * seq 单调递增，是队列元素与代数的匹配令牌，跳行后旧 seq 一律作废。
     */
    private data class PlayUnit(
        val seq: Long,
        val line: Int,            // 0 基行号
        val lineStart: Long,      // 行首字节偏移
        val sentence: Int,
        val chunk: Int,
        val sentenceCount: Int,
        val chunkCount: Int,
        val text: String,
        val lineByteLength: Long, // 本行字节数，供计算全书进度
        val lineText: String      // 本行显示文本（去注音），worker 播放时发布给 UI
    )

    /** 已合成好的片段；带代数 + seq + 文本三重校验，跳行/停止后整队作废。
     *  pcm 为空且 drain=true 是「排空哨兵」：等常驻 AudioTrack 把已写入的音频播完。 */
    private data class ReadyPcm(
        val g: Int, val unit: PlayUnit, val pcm: ByteArray, val drain: Boolean = false
    )

    /** 有界流水线队列：满时 producer 阻塞，形成背压。 */
    @Volatile private var queue: ArrayBlockingQueue<ReadyPcm>? = null
    @Volatile private var producer: Thread? = null
    @Volatile private var producerError: String? = null
    // 停止后不允许 producer 再进入无规则模式（否则模式会残留到别的朗读路径）。
    @Volatile private var bookModeLeaving = false
    private val seqCounter = AtomicInteger(0)

    private var lastSaveMs = 0L
    private var session: MediaSession? = null
    private var wakeLock: PowerManager.WakeLock? = null

    override fun onCreate() {
        super.onCreate()
        createChannel()
        session = MediaSession(this, "bd_audiobook").apply {
            @Suppress("DEPRECATION")
            setFlags(MediaSession.FLAG_HANDLES_MEDIA_BUTTONS or
                    MediaSession.FLAG_HANDLES_TRANSPORT_CONTROLS)
            setCallback(object : MediaSession.Callback() {
                override fun onPlay() { resumePlayback() }
                override fun onPause() { pausePlayback() }
                override fun onStop() { stopPlayback() }
                override fun onSkipToNext() { seekRelative(1) }
                override fun onSkipToPrevious() { seekRelative(-1) }
                override fun onSeekTo(pos: Long) { seekTo(pos.toInt(), 0) }
            })
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // 前台服务必须在 5 秒内贴出通知：先贴当前状态，再处理动作。
        startForeground(NOTIF_ID, buildNotification())
        when (intent?.action) {
            ACTION_PLAY -> {
                val id = intent?.getStringExtra(EXTRA_BOOK)?.takeIf { it.isNotBlank() }
                    ?: AudiobookState.ui.value.bookId
                if (id.isNullOrBlank()) {
                    AudiobookState.update { it.copy(message = "请先添加并选择一本听书") }
                } else {
                    val line = intent?.getIntExtra(EXTRA_LINE, -1) ?: -1
                    val sentence = intent?.getIntExtra(EXTRA_SENTENCE, 0) ?: 0
                    if (id == bookId && line < 0 && worker?.isAlive == true) resumePlayback()
                    else startBook(id, line, sentence, pausedAtStart = false)
                }
            }
            ACTION_SEEK -> {
                val line = intent?.getIntExtra(EXTRA_LINE, 0) ?: 0
                val sentence = intent?.getIntExtra(EXTRA_SENTENCE, 0) ?: 0
                seekTo(line, sentence)
            }
            ACTION_PAUSE -> pausePlayback()
            ACTION_RESUME -> resumePlayback()
            ACTION_TOGGLE -> if (paused) resumePlayback() else pausePlayback()
            ACTION_PREV -> seekRelative(-1)
            ACTION_NEXT -> seekRelative(1)
            ACTION_STOP -> stopPlayback()
        }
        if (AudiobookState.ui.value.bookId.isNotBlank()) updateNotification()
        return START_NOT_STICKY
    }

    // --------------------------------------------------------------- 播放控制

    private fun startBook(
        id: String, requestedLine: Int, requestedSentence: Int, pausedAtStart: Boolean
    ) {
        val book = TtsBooks.get(this, id)
        if (book == null) {
            AudiobookState.update { it.copy(message = "听书文件已从书架移除，请重新添加") }
            return
        }
        bookId = id
        BookPrefs.setLastBook(this, id)
        bookModeLeaving = false
        // 显式定位（非续播 / 非"末句"）时立即推进游标，保证快速连按上下句能逐句累加；
        // 否则要等 producer 起来才更新，连按会丢事件。续播 / 末句由 producer 算出后回填。
        if (requestedLine >= 0) lineIndex = requestedLine
        if (requestedSentence >= 0) sentenceIndex = requestedSentence
        val g = gen.incrementAndGet()
        clearPrefetch()
        lastPublishedLine = -1L
        // seqCounter 每次 startBook 归零；不重置的话跳转后第一句可能恰好撞上
        // 上一轮的同号 seq 被 worker 跳过发布，界面停留在旧行（看起来像跳转后显示错文本）。
        lastPublishedSeq = -1L
        producerError = null
        synchronized(lock) { paused = pausedAtStart; lock.notifyAll() }
        worker?.interrupt()
        // 新队列 + 新生产者：先启动 producer 尽早开始合成首句，worker 从队列消费。
        val q = ArrayBlockingQueue<ReadyPcm>(PREFETCH_QUEUE_SIZE)
        queue = q
        seqCounter.set(0)
        val prod = Thread(
            { produceBook(g, id, requestedLine, requestedSentence) },
            "bd-audiobook-producer-$g"
        )
            .apply { isDaemon = true }
        producer = prod
        prod.start()
        val t = Thread({ runBook(g) }, "bd-audiobook-$g").apply { isDaemon = true }
        worker = t
        t.start()
        AudiobookState.update {
            it.copy(
                bookId = id, bookName = book.name,
                line = if (requestedLine < 0) it.line else requestedLine,
                lineCount = book.lines,
                sizeBytes = book.bytes,
                sentence = maxOf(0, requestedSentence), sentenceCount = 0,
                fraction = 0f, lineText = "",
                playing = !pausedAtStart, preparing = !pausedAtStart, message = ""
            )
        }
        session?.isActive = true
        if (!pausedAtStart) acquireWakeLock()
    }

    /**
     * 朗读游标：按「行 → 句 → 片段」顺序推进，自动跳过空行 / 注释行。
     * 起始行号经 TtsNative 换成字节偏移后，后续只读当前行、顺序前进；
     * 因此内网盘上一百 MB 的书也只承载一小段文本。只由 producer 线程使用，无需同步。
     */
    private class BookCursor(
        private val service: AudiobookService,
        private val g: Int,
        private val reader: TtsBookReader,
        private val startLine: Int,   // prev 跨行回扫（findPreviousReadableEnd）也要读它，须为属性
        startSentence: Int = 0
    ) {
        private var line = startLine.coerceAtLeast(0)  // 下一个要读的物理行号（0 基）
        // 起始句只作用于第一处可读行；startSentence < 0 表示"最后一句"。
        private var pendingSentence = startSentence
        // 行号 → 行首偏移由 C/JNI 现算；越界（/-1）则直接走到 EOF。
        private var cursor = TtsBooks.lineOffset(reader, line).let { off ->
            if (off >= 0) off else reader.fileSize
        }
        private var current: LineRead? = null
        private var currentLine = 0
        private var sentences: List<String> = emptyList()
        private var sentence = 0
        private var chunks: List<String> = emptyList()
        private var chunk = 0
        private var currentDisplay = ""   // 当前行去注音显示文本
        private var reportedStart = false  // 起始句是否已回填给 service

        init {
            // "上一句"跨行时 startSentence = -1：必须从起始行往前找可读行的末句。
            // 若图省事让 advanceToReadableLine 往后找，遇到空行 / 注释行就会落到当前行末句，
            // 表现为按"上一句"却前进。
            if (startSentence < 0) findPreviousReadableEnd() else advanceToReadableLine()
        }

        /** 仅首次解析出可读行时回填起始句，避免后续顺序推进覆盖用户正在听的位置。 */
        private fun reportStartOnce(line: Int, sentence: Int) {
            if (reportedStart) return
            reportedStart = true
            service.onCursorStart(g, line, sentence)
        }

        /**
         * prev 跨行专用：从 startLine 向前找最近的可读行，停在其最后一句。
         * reader 无状态（每次显式 seek），往前读只读本行，不扫描全书。
         */
        private fun findPreviousReadableEnd(): Boolean {
            var off = TtsBooks.lineOffset(reader, startLine.coerceAtLeast(0))
            if (off < 0) off = reader.fileSize   // 起始行越界：从 EOF 往前找
            while (true) {
                if (off >= reader.fileSize && off > 0) {
                    off = reader.previousLineStart(reader.fileSize) ?: return false
                }
                val lr = reader.readLineAt(off) ?: return false
                val raw = lr.text.trim()
                if (raw.isNotEmpty() && !raw.startsWith("#")) {
                    val ss = AudiobookText.sentences(lr.text)
                    val thisLine = TtsBooks.lineOf(reader, off).let { if (it >= 0) it else currentLine }
                    current = lr
                    currentLine = thisLine
                    currentDisplay = AudiobookText.display(lr.text, 20000)
                    sentences = ss
                    sentence = maxOf(0, ss.size - 1)
                    chunks = if (ss.isEmpty()) emptyList() else AudiobookText.chunks(ss[sentence])
                    chunk = 0
                    cursor = lr.next
                    line = thisLine + 1
                    pendingSentence = 0
                    reportStartOnce(thisLine, sentence)
                    return true
                }
                off = reader.previousLineStart(off) ?: return false
            }
        }

        /** 顺序读行直到遇到可朗读行；null 表示读完。空行 / 注释行也占行号。 */
        private fun advanceToReadableLine(): Boolean {
            while (true) {
                val lr = reader.readLineAt(cursor) ?: return false
                cursor = lr.next
                val thisLine = line
                line++
                val raw = lr.text.trim()
                if (raw.isEmpty() || raw.startsWith("#")) continue
                current = lr
                currentLine = thisLine
                currentDisplay = AudiobookText.display(lr.text, 20000)
                sentences = AudiobookText.sentences(lr.text)
                // 起始句（含末句）只应用一次；后续行从首句开始。
                val want = pendingSentence
                pendingSentence = 0
                sentence = if (want < 0) maxOf(0, sentences.size - 1)
                           else want.coerceIn(0, maxOf(0, sentences.size - 1))
                chunks = if (sentences.isEmpty()) emptyList()
                         else AudiobookText.chunks(sentences[sentence])
                chunk = 0
                // 起始句解析完成（含"末句"）后立刻回填，连按上下句才能基于真实句号累加，
                // 不必等合成完成后的首个 PlayUnit 出队。只回填一次。
                reportStartOnce(thisLine, sentence)
                return true
            }
        }

        fun next(): PlayUnit? {
            while (true) {
                if (chunk < chunks.size) {
                    val text = chunks[chunk]
                    chunk++
                    // 纯标点片段引擎读不出内容，只会合成几秒静音（表现为段尾停顿），
                    // 还白耗一次合成往返——直接跳过。tidy 已合并 ≤2 字碎片，这里兜底更长的情况。
                    if (text.none { it.isLetterOrDigit() }) continue
                    val seq = service.seqCounter.getAndIncrement().toLong()
                    val lr = current ?: return null
                    return PlayUnit(
                        seq, currentLine, lr.start, sentence, chunk - 1,
                        sentences.size, chunks.size, text, lr.byteLength, currentDisplay
                    )
                }
                // 本句片段读完 → 下一句
                sentence++
                if (sentence < sentences.size) {
                    chunks = AudiobookText.chunks(sentences[sentence])
                    chunk = 0
                    continue
                }
                // 本行读完 → 下一非空行
                if (!advanceToReadableLine()) return null
            }
        }
    }

    /** 把当前朗读句回填到游标与 UI，供连按切换 / 续播落盘使用（producer 线程调用）。 */
    private fun onCursorStart(g: Int, line: Int, sentence: Int) {
        if (g != gen.get()) return   // 旧 producer 的解析结果不污染新一次定位
        lineIndex = line
        sentenceIndex = sentence
        AudiobookState.update { it.copy(line = line, sentence = sentence) }
    }

    /** 把当前行的显示文本发布给 UI（由 worker 在实际播放该行时调用，与声音同步）。 */
    private fun publishLineText(text: String) {
        AudiobookState.update { it.copy(lineText = text) }
    }

    /** seq = -1 的哨兵：producer 结束（读完或失败）时入队，唤醒阻塞在 take 的 worker。 */
    private fun endMarker(g: Int) = ReadyPcm(
        g, PlayUnit(-1L, 0, 0L, 0, 0, 0, 0, "", 0L, ""), ByteArray(0)
    )

    /**
     * producer：建立行索引后，用游标持续合成片段塞进有界队列。
     * 队列满时 put 阻塞形成背压；代数变化 / 中断即退出。合成是同步不可中断的，
     * 若恰好卡在引擎里，合成完发现代数变了就丢弃，不会污染新队列。
     * 无论正常读完还是失败，都会入队一个哨兵唤醒 worker（代数已变 / 被中断时除外）。
     */
    private fun produceBook(g: Int, id: String, requestedLine: Int, requestedSentence: Int) {
        try {
            produceIntoQueue(g, id, requestedLine, requestedSentence)
        } finally {
            if (g == gen.get() && !Thread.currentThread().isInterrupted) {
                try {
                    queue?.put(endMarker(g))
                } catch (_: InterruptedException) {
                }
            }
        }
    }

    private fun produceIntoQueue(
        g: Int, id: String, requestedLine: Int, requestedSentence: Int
    ) {
        // 听书期间规则按书的格式切换：.tts 注音书不套规则（发音全靠 字词(拼音) 注音），
        // .txt 原文书套正常规则（跟随规则页总开关）。只在模式变化时重建引擎；
        // 放在 producer 线程：停 daemon 可能要等它退出，别卡住主线程。
        val noRules = TtsBooks.get(this, id)?.txt != true
        if (!bookModeLeaving && g == gen.get()) {
            try { EngineController.get(this).enterBookMode(noRules) }
            catch (t: Throwable) { Log.w(TAG, "切换听书规则模式失败：${t.message}") }
        }
        if (g != gen.get()) {
            // 进入过程中被停止：刚切的模式要立刻退回，别污染后续朗读。
            try { EngineController.get(this).exitBookMode() } catch (_: Throwable) {}
            return
        }
        val reader = try {
            TtsBooks.open(this, id)
        } catch (t: Throwable) {
            Log.e(TAG, "打开听书文件失败", t)
            producerError = if (t is IllegalStateException) t.message ?: "读取失败"
                            else "读取失败：${t.message}"
            return
        }
        if (g != gen.get()) return
        if (reader == null || reader.isEmpty || reader.fileSize <= 0) {
            producerError = if (reader?.isEmpty == true) "文件是空的" else "无法获取文件大小，不能定位进度"
            reader?.close()
            return
        }

        fileSize = reader.fileSize
        currentReader = reader
        // 总行数优先取添加后异步统计的结果；尚未统计好则在 producer 线程现数一次
        // 并写回，保证播放链路的进度分母可靠。这一步只在播放时发生，不拖慢添加。
        var total = TtsBooks.get(this, id)?.lines ?: -1
        if (total <= 0) {
            total = try { TtsNative.countLines(reader.fd) } catch (_: Throwable) { -1 }
            if (total > 0) TtsBooks.refreshLineCount(this, id, total)
        }
        if (total <= 0) {
            producerError = "文件里没有可朗读的行"
            reader.close()
            currentReader = null
            return
        }
        lineCount = total
        var start = requestedLine
        var startSentence = requestedSentence
        if (start < 0) {
            start = BookPrefs.position(this, id)          // 恒定续播；重听跳第 1 行
            startSentence = BookPrefs.sentencePosition(this, id)
        }
        start = start.coerceIn(0, maxOf(0, total - 1))
        lineIndex = start
        sentenceIndex = maxOf(0, startSentence)
        val startOffset = TtsBooks.lineOffset(reader, start)
        byteOffset = if (startOffset >= 0) startOffset else 0L
        if (startSentence >= 0) savePositionIfDue(force = true)
        AudiobookState.update {
            it.copy(
                lineCount = total, line = start, sizeBytes = fileSize, byteOffset = byteOffset,
                sentence = sentenceIndex
            )
        }

        val cursor = BookCursor(this, g, reader, start, startSentence)
        val q = queue ?: return
        while (g == gen.get() && !Thread.currentThread().isInterrupted) {
            val unit = cursor.next() ?: break
            try {
                streamUnit(g, unit, q, noRules)
            } catch (e: InterruptedException) {
                return   // 跳行 / 停止：静默退出，不算错误
            } catch (t: Throwable) {
                Log.e(TAG, "第 ${unit.line + 1} 行片段合成失败", t)
                producerError = "朗读失败：${t.message}"
                return
            }
            if (g != gen.get()) return
        }
    }

    /**
     * 流式合成一个片段：引擎每产出一块 PCM 就 offer 进队列（worker 拿到即播），
     * 不再等整句合成完。整段收集式流水线的吞吐受限于引擎生成速度（实测长句
     * 只有 ~1.2x 实时），句间隔就是这么来的；流式让播放与生成重叠，间隔只剩
     * 引擎出首块的延迟。结束后补一个排空哨兵，worker 等本句真正播完再进下一句。
     * offer 带超时 + 代数检查：跳行 / 停止时丢弃剩余块，不把引擎回调线程堵死。
     */
    private fun streamUnit(g: Int, unit: PlayUnit, q: ArrayBlockingQueue<ReadyPcm>, noRules: Boolean) {
        EngineController.get(this).synthesizeForBookStream(
            unit.text.take(MAX_SYNTH_CHARS), SoundProfiles.active(this), 100, 100,
            noRules,
            PcmSink { pcm, _ ->
                if (pcm.isEmpty()) return@PcmSink
                val item = ReadyPcm(g, unit, pcm)
                while (!q.offer(item, 250, TimeUnit.MILLISECONDS)) {
                    if (g != gen.get()) return@PcmSink   // 代数已变：丢弃剩余块
                }
            })
        val flush = ReadyPcm(g, unit, ByteArray(0), drain = true)
        while (!q.offer(flush, 250, TimeUnit.MILLISECONDS)) {
            if (g != gen.get()) return
        }
    }

    /** worker：从队列取流式 PCM 块播放；排空哨兵处等本句播完再进下一句。 */
    private fun runBook(g: Int) {
        val q = queue ?: return
        try {
            while (g == gen.get()) {
                val ready = try {
                    q.take()   // 队列空时等待 producer
                } catch (e: InterruptedException) {
                    return
                }
                if (g != gen.get() || ready.g != g) continue
                val unit = ready.unit
                if (unit.seq < 0) break   // 结束哨兵：读完或 producer 失败
                lineIndex = unit.line
                sentenceIndex = unit.sentence
                byteOffset = unit.lineStart
                savePositionIfDue()
                // 同一句的几十个流式 PCM 块共用同一个 unit：UI 只在句首发布一次，
                // 否则进度条会随每块来回抖动。
                if (unit.seq != lastPublishedSeq) {
                    lastPublishedSeq = unit.seq
                    if (unit.lineStart != lastPublishedLine) {
                        lastPublishedLine = unit.lineStart
                        publishLineText(unit.lineText)
                    }
                    AudiobookState.update {
                        it.copy(
                            line = unit.line, lineCount = lineCount,
                            byteOffset = unit.lineStart, sizeBytes = fileSize,
                            sentence = unit.sentence, sentenceCount = unit.sentenceCount,
                            fraction = calcFraction(unit, 0f),
                            preparing = false, playing = !paused, message = ""
                        )
                    }
                    main.post { updateNotification() }
                }

                if (!waitWhilePaused(g) || g != gen.get()) return
                if (!playPcm(g, ready.pcm, unit, ready.drain) || g != gen.get()) return
            }
        } finally {
            releaseTrack()
        }

        if (g == gen.get()) {
            savePositionIfDue(force = true)
            val err = producerError
            main.post {
                stopPlayback(clearBook = false, message = err ?: "播放完毕")
            }
        }
    }

    /** 退出无规则听书模式：停 daemon 可能要等它退出，放后台线程，不卡 UI。 */
    private fun leaveBookMode() {
        bookModeLeaving = true
        Thread {
            try { EngineController.get(this).exitBookMode() }
            catch (t: Throwable) { Log.w(TAG, "退出无规则听书模式失败：${t.message}") }
        }.apply { isDaemon = true }.start()
    }

    /**
     * 全书行进度 = (行号 + 行内比例) / 总行数。chunkProgress 是本片段已播放比例 0..1。
     */
    private fun calcFraction(u: PlayUnit, chunkProgress: Float): Float {
        val inSentence = (u.chunk + chunkProgress.coerceIn(0f, 1f)) / maxOf(1, u.chunkCount)
        val inLine = (u.sentence + inSentence) / maxOf(1, u.sentenceCount)
        val total = if (lineCount > 0) lineCount else 1
        return ((u.line + inLine).toFloat() / total).coerceIn(0f, 1f)
    }

    private fun clearPrefetch() {
        queue?.clear()
        producer?.interrupt()
        producer = null
        queue = null
    }

    /** 位置保存节流：逐片段 apply() 在上百万行的书里会造成磁盘写风暴。producer/worker 共用，需同步。 */
    @Synchronized
    private fun savePositionIfDue(force: Boolean = false) {
        val now = SystemClock.elapsedRealtime()
        if (!force && now - lastSaveMs < SAVE_INTERVAL_MS) return
        lastSaveMs = now
        val id = bookId
        if (id.isNotBlank() && lineCount > 0)
            BookPrefs.savePosition(this, id, lineIndex, sentenceIndex, lineCount)
    }

    // worker 常驻 AudioTrack：流式播放每句会来几十个 PCM 块，逐块建/销 track
    // 会有杂音与延迟，整个播放会话复用同一个实例（声道配置变化时重建）。
    private var track: AudioTrack? = null
    private var trackFrameBytes = 0          // 0=未建；2=mono；4=stereo
    private var writtenFrames = 0L           // 累计写入帧数（排空判据）

    private fun ensureTrack(stereo: Boolean): AudioTrack? {
        val frameBytes = if (stereo) 4 else 2
        val cur = track
        if (cur != null && trackFrameBytes == frameBytes) return cur
        releaseTrack()
        val channels = if (stereo) AudioFormat.CHANNEL_OUT_STEREO else AudioFormat.CHANNEL_OUT_MONO
        val minBuf = AudioTrack.getMinBufferSize(24000, channels, AudioFormat.ENCODING_PCM_16BIT)
        if (minBuf <= 0) return null
        val built = AudioTrack.Builder()
            .setAudioAttributes(AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
            .setAudioFormat(AudioFormat.Builder()
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(24000).setChannelMask(channels).build())
            .setTransferMode(AudioTrack.MODE_STREAM)
            .setBufferSizeInBytes(max(minBuf, 32768)).build()
        track = built
        trackFrameBytes = frameBytes
        writtenFrames = 0L
        return built
    }

    private fun releaseTrack() {
        track?.let {
            try { it.pause() } catch (_: Throwable) {}
            try { it.flush() } catch (_: Throwable) {}
            try { it.stop() } catch (_: Throwable) {}
            try { it.release() } catch (_: Throwable) {}
        }
        track = null
        trackFrameBytes = 0
        writtenFrames = 0L
    }

    /**
     * 流式播放：PCM 块直接写入常驻 AudioTrack；drain=true（排空哨兵）时等
     * 已写入音频全部播完才进入下一句。WRITE_NON_BLOCKING + 显式 pause：
     * 暂停和拖动能在片段内部立即生效。
     */
    private fun playPcm(g: Int, pcm: ByteArray, unit: PlayUnit, drain: Boolean): Boolean {
        if (pcm.isNotEmpty()) {
            val profile = SoundProfiles.active(this)
            val widener = StereoWiden(profile.intOf(Knobs.K_STEREO_WIDTH), 24000)
            val stereo = widener.active()
            val data = if (stereo) widener.widen(pcm, pcm.size) else pcm
            val frameBytes = if (stereo) 4 else 2
            val t = ensureTrack(stereo)
            if (t == null) {
                AudiobookState.update { it.copy(message = "音频设备不可用") }
                return false
            }
            var ok = true
            try {
                if (t.playState != AudioTrack.PLAYSTATE_PLAYING) t.play()
                var off = 0
                val chunk = 8192
                while (off < data.size) {
                    if (g != gen.get()) { ok = false; break }
                    if (paused) {
                        t.pause()
                        if (!waitWhilePaused(g)) { ok = false; break }
                        t.play()
                    }
                    val n = t.write(data, off, minOf(chunk, data.size - off),
                        AudioTrack.WRITE_NON_BLOCKING)
                    when {
                        n > 0 -> off += n
                        n == 0 -> if (!sleepShort(10)) { ok = false; break }
                        else -> { ok = false; break }
                    }
                }
                writtenFrames += data.size / frameBytes
            } catch (t2: Throwable) {
                Log.e(TAG, "播放失败", t2)
                AudiobookState.update { it.copy(message = "播放失败：${t2.message}") }
                ok = false
            }
            if (!ok) return g == gen.get()
        }

        if (!drain) return true

        // 排空哨兵：等常驻 track 里已写入的音频全部播完才进入下一句。
        // 余量按缓冲时长 +300ms：旧代码固定 +5000ms 在 playbackHeadPosition
        // 停滞的机型上会让每句白等 5 秒。再加停滞检测：连续 20 次（200ms）
        // 进度不动就认定已排空，提前进入下一句。
        var ok = true
        try {
            val t = track ?: return g == gen.get()
            val bufferedMs = ((writtenFrames - t.playbackHeadPosition) / 24L).coerceAtLeast(0L)
            var deadline = SystemClock.elapsedRealtime() + bufferedMs + 300L
            var lastPos = -1
            var stagnant = 0
            while (ok && g == gen.get() && t.playbackHeadPosition.toLong() < writtenFrames
                && SystemClock.elapsedRealtime() < deadline) {
                if (paused) {
                    t.pause()
                    if (!waitWhilePaused(g)) { ok = false; break }
                    t.play()
                    // 暂停可能远超原 deadline：不按恢复后的剩余帧重算，循环会立刻
                    // 判超时进下一句（听起来像恢复后卡一下才接上 / 句尾被吞）。
                    val leftMs = ((writtenFrames - t.playbackHeadPosition) / 24L)
                        .coerceAtLeast(0L)
                    deadline = SystemClock.elapsedRealtime() + leftMs + 300L
                    lastPos = -1
                    stagnant = 0
                } else {
                    if (!sleepShort(10)) { ok = false; break }
                    val pos = t.playbackHeadPosition
                    stagnant = if (pos <= lastPos) stagnant + 1 else 0
                    lastPos = pos
                    if (stagnant >= 20) break
                }
            }
            if (ok) AudiobookState.update { it.copy(fraction = calcFraction(unit, 1f)) }
        } catch (t2: Throwable) {
            Log.e(TAG, "排空失败", t2)
            AudiobookState.update { it.copy(message = "播放失败：${t2.message}") }
            ok = false
        }
        return ok && g == gen.get()
    }

    private fun waitWhilePaused(g: Int): Boolean {
        synchronized(lock) {
            while (paused && g == gen.get()) {
                try { lock.wait(200) } catch (_: InterruptedException) { return false }
            }
        }
        return g == gen.get()
    }

    private fun sleepShort(ms: Long): Boolean = try {
        Thread.sleep(ms)
        true
    } catch (_: InterruptedException) {
        false
    }

    private fun pausePlayback() {
        if (bookId.isBlank() || worker?.isAlive != true) return
        synchronized(lock) { paused = true; lock.notifyAll() }
        // 立即停住已写进 AudioTrack 的尾音：否则暂停后还会响几百毫秒，
        // 而且恢复时先播这段陈旧缓冲，听感就是「点播放后要等几秒才接上」。
        track?.pause()
        savePositionIfDue(force = true)
        releaseWakeLock()
        AudiobookState.update { it.copy(playing = false, message = "已暂停") }
        updateNotification()
    }

    private fun resumePlayback() {
        if (bookId.isBlank()) return
        if (worker?.isAlive != true) {
            startBook(bookId, -1, 0, pausedAtStart = false)
            return
        }
        synchronized(lock) { paused = false; lock.notifyAll() }
        // 与 pausePlayback 的立即 pause 配对：恢复时先把 track 拉回 PLAYING，
        // 不用等 worker 走到下一次 write 才出声。
        track?.play()
        acquireWakeLock()
        session?.isActive = true
        AudiobookState.update { it.copy(playing = true, preparing = false, message = "") }
        updateNotification()
    }

    private fun seekTo(line: Int, sentence: Int = 0) {
        val id = bookId
        if (id.isBlank()) {
            AudiobookState.update {
                it.copy(line = line.coerceAtLeast(0), sentence = maxOf(0, sentence), fraction = 0f)
            }
            return
        }
        val target = line.coerceIn(0, maxOf(0, lineCount - 1))
        val wasPaused = paused
        savePositionIfDue(force = true)
        startBook(id, target, sentence, pausedAtStart = wasPaused)
        updateNotification()
    }

    /**
     * 前后切换只走「句」：同行内前后句；到行首 / 行尾再跨到相邻行的末句 / 首句。
     * sentenceCount / sentenceIndex 与 lineIndex 由 worker 在同一次状态更新里写入，
     * 因此这里读到的是"正在出声的那一句"，而非 producer 已领先预合成的句。
     */
    private fun seekRelative(delta: Int) {
        if (bookId.isBlank()) return
        val count = AudiobookState.ui.value.sentenceCount
        val cur = sentenceIndex.coerceAtLeast(0)
        val total = lineCount
        if (delta > 0) {
            if (count > 0 && cur + 1 < count) seekTo(lineIndex, cur + 1)       // 同行下一句
            else if (total > 0 && lineIndex >= total - 1) return               // 全书末句：不动
            else seekTo(lineIndex + 1, 0)                                      // 下一行首句
        } else {
            if (cur > 0) seekTo(lineIndex, cur - 1)                            // 同行上一句
            else if (lineIndex <= 0) return                                    // 全书首句：不动
            else seekTo(lineIndex - 1, -1)                                     // 上一行末句
        }
    }

    private fun stopPlayback(clearBook: Boolean = true, message: String = "已停止") {
        gen.incrementAndGet()
        clearPrefetch()
        synchronized(lock) { paused = false; lock.notifyAll() }
        worker?.interrupt()
        worker = null
        savePositionIfDue(force = true)
        releaseWakeLock()
        session?.isActive = false
        leaveBookMode()
        currentReader = null
        if (clearBook) bookId = ""
        AudiobookState.update {
            it.copy(
                bookId = if (clearBook) "" else it.bookId,
                playing = false, preparing = false, lineText = "",
                fraction = if (message == "播放完毕") 1f else 0f,
                message = message
            )
        }
        @Suppress("DEPRECATION") stopForeground(Service.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    // --------------------------------------------------------------- 通知栏

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(NotificationManager::class.java)
            if (nm.getNotificationChannel(CHANNEL_ID) == null) {
                val ch = NotificationChannel(CHANNEL_ID, "听书播放", NotificationManager.IMPORTANCE_LOW)
                ch.description = "听书进度、播放 / 暂停与上下句控制"
                nm.createNotificationChannel(ch)
            }
        }
    }

    private fun updateNotification() {
        try {
            getSystemService(NotificationManager::class.java)
                .notify(NOTIF_ID, buildNotification())
        } catch (t: Throwable) {
            Log.w(TAG, "更新听书通知失败：${t.message}")
        }
    }

    private fun buildNotification(): Notification {
        val ui = AudiobookState.ui.value
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or
                (if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M)
                    PendingIntent.FLAG_IMMUTABLE else 0)
        fun svc(action: String) = PendingIntent.getService(this, action.hashCode(),
            Intent(this, AudiobookService::class.java).setAction(action), flags)
        val open = PendingIntent.getActivity(this, 0,
            Intent(this, MainActivity::class.java).putExtra("tab", "audiobook")
                .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP),
            flags)
        fun act(icon: Int, title: String, action: String) =
            Notification.Action.Builder(Icon.createWithResource(this, icon), title, svc(action))
                .build()
        val playIcon = if (ui.playing) android.R.drawable.ic_media_pause
                       else android.R.drawable.ic_media_play
        val status = when {
            ui.preparing -> "合成中…"
            ui.playing -> "播放中"
            ui.message.isNotBlank() -> ui.message
            else -> "已暂停"
        }
        val text = if (ui.lineCount > 0)
            "第 ${ui.line + 1} / ${ui.lineCount} 行" +
                (if (ui.sentenceCount > 0) " · 第 ${ui.sentence + 1}/${ui.sentenceCount} 句" else "") +
                " · $status" else status

        val b = Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setContentTitle(ui.bookName.ifBlank { "听书" })
            .setContentText(text)
            .setSubText(if (ui.lineCount > 0) "共 ${ui.lineCount} 行" else null)
            .setContentIntent(open)
            .setOngoing(ui.playing || ui.preparing)
            .setOnlyAlertOnce(true)
            .setCategory(Notification.CATEGORY_TRANSPORT)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .setStyle(Notification.MediaStyle()
                .setMediaSession(session?.sessionToken)
                .setShowActionsInCompactView(0, 1, 2))
        b.addAction(act(android.R.drawable.ic_media_previous, "上一句", ACTION_PREV))
        b.addAction(act(playIcon, if (ui.playing) "暂停" else "播放", ACTION_TOGGLE))
        b.addAction(act(android.R.drawable.ic_media_next, "下一句", ACTION_NEXT))
        b.addAction(act(android.R.drawable.ic_menu_close_clear_cancel, "停止", ACTION_STOP))
        return b.build()
    }

    private fun acquireWakeLock() {
        if (wakeLock?.isHeld == true) return
        val pm = getSystemService(PowerManager::class.java) ?: return
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "bd:audiobook").apply {
            setReferenceCounted(false)
            if (!isHeld) acquire()
        }
    }

    private fun releaseWakeLock() {
        try { if (wakeLock?.isHeld == true) wakeLock?.release() } catch (_: Throwable) {}
        wakeLock = null
    }

    override fun onDestroy() {
        gen.incrementAndGet()
        clearPrefetch()
        synchronized(lock) { paused = false; lock.notifyAll() }
        worker?.interrupt()
        savePositionIfDue(force = true)
        releaseWakeLock()
        leaveBookMode()
        currentReader = null
        try { session?.isActive = false; session?.release() } catch (_: Throwable) {}
        session = null
        super.onDestroy()
    }
}
