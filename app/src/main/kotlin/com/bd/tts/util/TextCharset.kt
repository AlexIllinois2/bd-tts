package com.bd.tts.util

import java.nio.ByteBuffer
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction

/**
 * 文本文件输入编码探测（中文 txt 常见 UTF-8 / GBK / GB2312 / UTF-16）。
 * 「txt 转 tts」与听书直读 txt 共用，判定结果只决定怎么解码输入。
 */
object TextCharset {

    /**
     * ① BOM（UTF-8 / UTF-16LE / UTF-16BE）；
     * ② 无 BOM 但采样含 0x00 → UTF-16（合法 UTF-8 / GB 文本几乎不含 NUL），
     *    按 0 在偶/奇位的分布判 LE / BE；
     * ③ 严格 UTF-8 校验通过 → UTF-8（采样末尾可能切碎多字节字符，裁 1~3 字节重试）；
     * ④ 兜底 GB18030（GBK / GB2312 的超集，大陆中文 txt 最常见的非 UTF-8 编码）。
     *
     * @param sample 采样缓冲区；[0, size) 必须全部是真实读到的字节
     *              （缓冲区尾部未填充区是全 0，会误判成 UTF-16）。
     */
    fun detect(sample: ByteArray, size: Int): Charset {
        if (size < 2) return Charsets.UTF_8

        if (sample[0] == 0xEF.toByte() && sample[1] == 0xBB.toByte()
            && size >= 3 && sample[2] == 0xBF.toByte()) return Charsets.UTF_8
        if (sample[0] == 0xFF.toByte() && sample[1] == 0xFE.toByte()) return Charsets.UTF_16LE
        if (sample[0] == 0xFE.toByte() && sample[1] == 0xFF.toByte()) return Charsets.UTF_16BE

        var hasNul = false
        var even = 0
        var odd = 0
        for (i in 0 until size) {
            if (sample[i] == 0.toByte()) {
                hasNul = true
                if (i % 2 == 0) even++ else odd++
            }
        }
        if (hasNul) return if (odd >= even) Charsets.UTF_16LE else Charsets.UTF_16BE

        for (trim in 0..3) {
            try {
                Charsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(sample, 0, size - trim))
                return Charsets.UTF_8
            } catch (_: Throwable) { /* 换下一个 trim 或落到 GB18030 */ }
        }
        return try { Charset.forName("GB18030") }
               catch (_: Throwable) { Charset.forName("GBK") }
    }

    fun detect(sample: ByteArray): Charset = detect(sample, sample.size)
}
