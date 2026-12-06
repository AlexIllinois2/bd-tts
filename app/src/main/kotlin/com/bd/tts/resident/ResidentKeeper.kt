package com.bd.tts.resident

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.SystemClock
import android.util.Log
import com.bd.tts.engine.EngineController
import com.bd.tts.engine.MttsRuntime
import com.bd.tts.frontend.RustBridge
import com.bd.tts.frontend.TextFrontend
import com.bd.tts.util.Prefs

/**
 * 「服务常驻」总控：开/关前台服务 + 三条链路预热自检。
 *
 * 常驻的三条链路：
 * 1. 引擎支持环境：MttsRuntime 的 dex 释放 + DexClassLoader + PrepareEnvironment
 *    （TTNet adapter 由 MttsRuntime 强引用持有，不被 GC）；
 * 2. 合成引擎：ResourceRoot 镜像 + createEngine/initEngine，handle 进程内复用；
 * 3. 注音前端：libtxttts.so + tts_data 词典 + 增量规则，常驻约 80MB。
 *
 * 进程被回收后由前台服务 + START_STICKY + alarm 兜底拉起，重新预热这三条链路。
 */
object ResidentKeeper {
    const val ACTION_CHECK = "com.bd.tts.resident.CHECK"

    private const val TAG = "ResidentKeeper"
    private const val CHECK_INTERVAL_MS = 10 * 60 * 1000L
    private const val RESTART_DELAY_MS = 3 * 1000L

    /** 供设置页 / 诊断显示：三条链路是否都处于就绪状态。 */
    @Volatile
    var warm = false
        private set

    /** 开关变动、Application 启动、开机广播都走这里。幂等。 */
    @JvmStatic
    fun sync(context: Context) {
        val app = context.applicationContext
        if (!Prefs.get(app).residentEnabled()) {
            cancelCheck(app)
            warm = false
            ResidentService.stop(app)
            return
        }
        ResidentService.start(app)
        scheduleCheck(app)
    }

    /**
     * 健康自检：只预热没就绪的部分，已就绪的直接复用，避免重复加载词典/模型。
     * 引擎 handle 因超时/报错被 destroy 后，这里会重新 warmupEngine 补回来。
     */
    @JvmStatic
    fun ensureWarm(context: Context) {
        val app = context.applicationContext
        try {
            val rt = MttsRuntime.get(app)
            val envReady = rt.isReady
            val engineReady = rt.isEngineWarm
            val frontendReady = RustBridge.isReady()
            warm = envReady && engineReady && frontendReady
            Log.i(TAG, "常驻自检：支持环境=${yes(envReady)} 引擎=${yes(engineReady)} " +
                "注音前端=${yes(frontendReady)} 服务=${ResidentService.running}")
            if (!frontendReady) TextFrontend.warmup(app)
            if (!envReady || !engineReady) EngineController.get(app).warmupEngine()
        } catch (t: Throwable) {
            Log.w(TAG, "常驻自检异常：${t.message}")
        }
    }

    private fun yes(ok: Boolean): String = if (ok) "常驻" else "预热中"

    /** 定期自检广播：进程/服务被回收后把服务与三条链路拉回来。 */
    private fun scheduleCheck(context: Context) {
        val am = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
        am.setInexactRepeating(
            AlarmManager.ELAPSED_REALTIME_WAKEUP,
            SystemClock.elapsedRealtime() + CHECK_INTERVAL_MS,
            CHECK_INTERVAL_MS,
            checkPendingIntent(context)
        )
    }

    private fun cancelCheck(context: Context) {
        val am = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
        am.cancel(checkPendingIntent(context))
    }

    /** 服务 onDestroy 的非主动停止兜底：几秒后重新拉起。 */
    fun scheduleRestart(context: Context) {
        if (!Prefs.get(context).residentEnabled()) return
        val am = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
        am.set(AlarmManager.ELAPSED_REALTIME_WAKEUP,
            SystemClock.elapsedRealtime() + RESTART_DELAY_MS,
            checkPendingIntent(context))
    }

    private fun checkPendingIntent(context: Context): PendingIntent {
        val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M)
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        else PendingIntent.FLAG_UPDATE_CURRENT
        return PendingIntent.getBroadcast(context, 2,
            Intent(context, ResidentBootReceiver::class.java).setAction(ACTION_CHECK), flags)
    }
}
