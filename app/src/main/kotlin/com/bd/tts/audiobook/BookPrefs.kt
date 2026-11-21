package com.bd.tts.audiobook

import android.content.Context

/** 听书专用轻量偏好：上次打开的书、每本书记住的续播位置（行 + 句，均 0 基）、定时时长。 */
object BookPrefs {
    private const val FILE = "bd_audiobook"
    private const val LAST_BOOK = "last_book"
    private const val SLEEP_MINUTES = "sleep_minutes"
    // 前缀沿革：posb_ = 字节偏移(Long)、posl_ = 行号(Int)、poss_ = 句号(Int)。
    // 每次换语义都换前缀，避免升级后把旧值按新语义解读而跳到错误位置。
    private const val POS_PREFIX = "posl_"
    private const val SENT_PREFIX = "poss_"

    private fun sp(c: Context) =
        c.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    fun lastBook(c: Context): String = sp(c).getString(LAST_BOOK, "") ?: ""

    fun setLastBook(c: Context, id: String) {
        sp(c).edit().putString(LAST_BOOK, id).apply()
    }

    /** 续播行号（0 基）。 */
    fun position(c: Context, id: String): Int =
        maxOf(0, sp(c).getInt("$POS_PREFIX$id", 0))

    /** 续播句号（0 基，行内句序）。旧版本没有该 key，默认 0 = 从行首句续播。 */
    fun sentencePosition(c: Context, id: String): Int =
        maxOf(0, sp(c).getInt("$SENT_PREFIX$id", 0))

    /**
     * 续播位置是固定行为；想重听从第 1 行第 1 句，跳转过去即可。
     * sentence < 0 一律按 0 存（"末句"这类相对语义只在定位时有效，不落盘）。
     */
    fun savePosition(c: Context, id: String, line: Int, sentence: Int, lineCount: Int) {
        if (id.isBlank() || lineCount <= 0) return
        val clampedLine = line.coerceIn(0, lineCount - 1)
        val clampedSentence = maxOf(0, sentence)
        val lk = "$POS_PREFIX$id"
        val sk = "$SENT_PREFIX$id"
        val pref = sp(c)
        if (pref.getInt(lk, -1) != clampedLine || pref.getInt(sk, -1) != clampedSentence) {
            pref.edit().putInt(lk, clampedLine).putInt(sk, clampedSentence).apply()
        }
    }

    fun clearPosition(c: Context, id: String) {
        sp(c).edit().remove("$POS_PREFIX$id").remove("$SENT_PREFIX$id").apply()
    }

    /** 定时时长（分钟）：记住上次输入，默认 30。 */
    fun sleepMinutes(c: Context): Int = maxOf(1, sp(c).getInt(SLEEP_MINUTES, 30))

    fun setSleepMinutes(c: Context, minutes: Int) {
        sp(c).edit().putInt(SLEEP_MINUTES, minutes).apply()
    }
}
