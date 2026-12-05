package com.bd.tts

import android.app.Application
import com.bd.tts.frontend.TextFrontend

/**
 * 应用入口：注音前端常驻。
 *
 * 前端（libtxttts.so + tts_data 词典，约 1 秒）以前是第一次合成时才 lazy warmup，
 * 冷启动 / 跳转后的第一句会落到「原文兜底」，出现括号注音被当正文朗读的问题。
 * 现在进程一起来就在后台装载，所有朗读路径（听书 / 系统 TTS / Legado）都能直接拿到
 * 注音结果；失败重试仍由 [TextFrontend] 内部幂等处理，不阻塞 Application.onCreate。
 */
class BdTtsApp : Application() {
    override fun onCreate() {
        super.onCreate()
        TextFrontend.warmup(this)
    }
}
