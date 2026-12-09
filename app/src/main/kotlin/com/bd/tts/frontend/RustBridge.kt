package com.bd.tts.frontend

import android.content.Context
import android.util.Log
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Rust 注音引擎桥（自 2026-12 起接管核心注音，取代内嵌 Python 的
 * jieba + pypinyin + 41.3 万词表管线；Python 只保留编排与规则层）。
 *
 * 原生库：libtxttts.so（由本地 txt-to-tts 的 rs_engine/ 交叉编译，
 * `cargo build --release --target aarch64-linux-android`，产物放
 * src/main/jniLibs/arm64-v8a/）。数据文件：APK assets/tts_data/（约 24MB，
 * 由 syncRustData 从 txt-to-tts rs_engine/data/ 复制），首次启动释放到
 * filesDir/tts_data/ 后由 native 装载（约 1 秒，取代原 Python 预热 30s）。
 *
 * 本类方法均为 @JvmStatic，是 Rust 引擎对 Kotlin 的唯一入口：nativeInit /
 * nativeAnnotateLine（完整编排：SSML 放行 / TAG 保护 / 逐段注音 + 增量规则）/
 * nativeSetRules / nativeSegment。
 *
 * 失败语义：未就绪 / 数据缺失 / native 报错 → annotateLine 返回 null，
 * 调用方按原文朗读兜底（与原 Python 前端的 None 约定一致）。
 */
object RustBridge {
    private const val TAG = "RustBridge"

    /** APK assets/tts_data/ 与 rs_engine/data/ 对齐的文件清单（同步改）。 */
    private val DATA_FILES = listOf(
        "phrases.tsv", "singles.tsv", "freq.tsv", "tags.tsv",
        "hmm.json", "posseg.json", "novel_keys.txt", "chu_blocks.txt", "erhua.json"
    )

    private val inited = AtomicBoolean(false)

    init {
        System.loadLibrary("txttts")
    }

    /**
     * 释放数据文件（首次/版本变化时）→ 装载词典。幂等；失败返回 false，
     * 之后 annotateLine 恒为 null（原文兜底），不影响引擎可用性。
     */
    @JvmStatic
    @Synchronized
    fun ensureInit(context: Context): Boolean {
        if (inited.get()) return true
        val dir = materializeData(context) ?: return false
        val ok = try {
            nativeInit(dir.absolutePath)
        } catch (t: Throwable) {
            Log.w(TAG, "nativeInit 异常：" + t.message)
            false
        }
        inited.set(ok)
        Log.i(TAG, if (ok) "Rust 注音引擎就绪（数据目录 $dir）"
                   else "Rust 引擎数据装载失败，注音按原文兜底")
        return ok
    }

    /** 引擎就绪状态（TextFrontend 判断是否需要预热）。 */
    @JvmStatic
    fun isReady(): Boolean = inited.get()

    /** 核心注音（Rust annotate_full：SSML 放行 / TAG 保护 / 逐段注音 + 增量规则）；
     *  null = 未就绪/出错，调用方按原文兜底。 */
    @JvmStatic
    fun annotateLine(text: String): String? = if (!inited.get()) null else try {
        nativeAnnotateLine(text)
    } catch (t: Throwable) {
        Log.w(TAG, "annotateLine 异常：" + t.message)
        null
    }

    /**
     * 装载增量规则（merged = merged_unified_rule 文本，null=清空；
     * extra = 外挂 LINES 文本，最高权重，null=清空外挂层）。
     * 返回规则概况（诊断页），失败/未就绪返回 null。
     */
    @JvmStatic
    fun setRules(mergedText: String?, extraLinesText: String?): String? =
        if (!inited.get()) null else try {
            nativeSetRules(mergedText, extraLinesText)
        } catch (t: Throwable) {
            Log.w(TAG, "setRules 异常：" + t.message)
            null
        }

    /**
     * jieba 分词（frontend_rules.py 的 WORD_INSIDE 条件用）。
     * Python 侧经 Chaquopy 互操作调用；null = 未就绪/出错，调用方放弃该条件。
     */
    @JvmStatic
    fun segment(text: String): Array<String>? = if (!inited.get()) null else try {
        nativeSegment(text)
    } catch (t: Throwable) {
        Log.w(TAG, "segment 异常：" + t.message)
        null
    }

    /**
     * [[字词|pin1]] → 字词(pin1)（.tts 写盘用）。纯字符串函数，不依赖引擎初始化；
     * 只转换合法 TAG（词纯汉字、音节 [a-züv]+[1-5]、音节数=字数），非法原样保留。
     */
    @JvmStatic
    fun toDisplay(text: String): String = try {
        nativeToDisplay(text)
    } catch (t: Throwable) {
        Log.w(TAG, "toDisplay 异常：" + t.message)
        text
    }

    /**
     * 字词(pin1) → [[字词|pin1]]。annotate_full 入口已内置同一转换；
     * 供显示层（去注音/切句保护）复用同一套校验。失败返回原文。
     */
    @JvmStatic
    fun fromDisplay(text: String): String = try {
        nativeFromDisplay(text)
    } catch (t: Throwable) {
        Log.w(TAG, "fromDisplay 异常：" + t.message)
        text
    }

    /** 引擎状态（诊断页）。 */
    @JvmStatic
    fun describe(): String =
        if (!inited.get()) "Rust 未就绪" else "Rust 引擎 · 数据已装载"

    /**
     * assets/tts_data/ → filesDir/tts_data/。以构建时生成的内容哈希作盖章：
     * 词典数据一变就整体重释放，不再依赖 versionCode；同时逐文件校验存在性防半删状态。
     */
    private fun materializeData(context: Context): File? = try {
        val outDir = File(context.filesDir, "tts_data")
        // 戳文件不能用点开头：AGP 打包 assets 会过滤隐藏文件，旧版 ".stamp"
        // 从未进过 APK，Kotlin 侧一直读到空戳，升级后词典数据不会重新释放。
        val stamp = File(outDir, "data_stamp.txt")
        val mark = try {
            context.assets.open("tts_data/data_stamp.txt").bufferedReader().use { it.readText().trim() }
        } catch (t: Throwable) {
            ""   // 老包没有戳文件：下面强制重释放一次
        }
        val complete = DATA_FILES.all { File(outDir, it).isFile }
        // mark 为空说明 APK 内没有戳文件（老包/构建异常），必须每次重释放，
        // 否则 filesDir 里的旧词典会一直盖住新数据。
        if (mark.isEmpty() || !stamp.exists() || stamp.readText().trim() != mark || !complete) {
            outDir.mkdirs()
            for (name in DATA_FILES) {
                context.assets.open("tts_data/$name").use { input ->
                    File(outDir, name).outputStream().use { output ->
                        input.copyTo(output)
                    }
                }
            }
            stamp.writeText(mark)
        }
        outDir
    } catch (t: Throwable) {
        Log.w(TAG, "tts_data 释放失败：" + t.message)
        null
    }

    // native 入口：object 的 external 方法是类 RustBridge 的实例方法（jobject）。
    private external fun nativeInit(dataDir: String): Boolean
    private external fun nativeAnnotateLine(text: String): String?
    private external fun nativeSetRules(merged: String?, extra: String?): String?
    private external fun nativeSegment(text: String): Array<String>?
    private external fun nativeToDisplay(text: String): String
    private external fun nativeFromDisplay(text: String): String
}
