package com.bd.tts

import android.app.Application
import com.bd.tts.engine.EngineController
import com.bd.tts.frontend.TextFrontend
import com.bd.tts.resident.ResidentKeeper
import com.bd.tts.util.Prefs

/**
 * 应用入口：进程起来就把两条常驻链路都在后台预热好，别让第一次朗读吃冷启动。
 *
 * - 注音前端 [TextFrontend]：libtxttts.so + tts_data 词典（约 1 秒）。以前第一次
 *   合成才 lazy warmup，冷启动 / 跳转后第一句会落到「原文兜底」，括号注音被当正文念。
 * - 合成引擎 [EngineController.warmupEngine]：资源根解析/语音包镜像 + dex 释放 +
 *   PrepareEnvironment + createEngine/initEngine（模型加载 0.5~3.5s）。以前别的 app
 *   （系统 TTS / Legado）首次调用要走完整冷启动，实测 ~5s 才出声。
 *
 * 两者都在后台线程、幂等、失败可重试，绝不阻塞 Application.onCreate。
 */
class BdTtsApp : Application() {
    override fun onCreate() {
        super.onCreate()
        TextFrontend.warmup(this)
        EngineController.get(this).warmupEngine()
        // 常驻开启时额外挂上周期自检与 alarm 兜底（不新增前台服务）。
        if (Prefs.get(this).residentEnabled()) ResidentKeeper.sync(this)
    }
}
