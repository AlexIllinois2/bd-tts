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
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

/**
 * 注音前端常驻（设置页开关，默认开）：开机自启 + 三条链路保持预热驻留，
 * 不新增前台通知服务，进程仍由系统 TTS 绑定 / 听书 / Legado 服务承载。
 *
 * 常驻的三条链路：
 * 1. 引擎支持环境：MttsRuntime 的 dex 释放 + DexClassLoader + PrepareEnvironment
 *    （TTNet adapter 由 MttsRuntime 强引用持有，不被 GC）；
 * 2. 合成引擎：ResourceRoot 镜像 + createEngine/initEngine，handle 进程内复用；
 * 3. 注音前端：libtxttts.so + tts_data 词典 + 增量规则，常驻约 80MB。
 *
 * 保活手段：进程内周期自检 + AlarmManager 自检广播（进程被回收后拉起重新预热），
 * 以及设置页可选的「忽略电池优化」白名单。自检只补未就绪的部分，不打断正在合成。
 */
object ResidentKeeper {
    const val ACTION_CHECK = "com.bd.tts.resident.CHECK"

    private const val TAG = "ResidentKeeper"
    private const val CHECK_INTERVAL_MS = 10 * 60 * 1000L
    private const val IN_PROCESS_INTERVAL_SEC = 180L

    /** 进程内自检调度器；进程被系统回收后由 AlarmManager 广播重新拉起。 */
    private var checker: ScheduledExecutorService? = null

    /** 供设置页 / 诊断显示：三条链路是否都处于就绪状态。 */
    @Volatile
    var warm = false
        private set

    /** 开关变动、Application 启动、开机广播都走这里。幂等，可反复调用。 */
    @JvmStatic
    fun sync(context: Context) {
        val app = context.applicationContext
        if (!Prefs.get(app).residentEnabled()) {
            cancelCheck(app)
            synchronized(this) {
                checker?.shutdownNow()
                checker = null
            }
            warm = false
            return
        }
        ensureWarm(app)
        scheduleCheck(app)
        scheduleInProcess(app)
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
                "注音前端=${yes(frontendReady)}")
            if (!frontendReady) TextFrontend.warmup(app)
            if (!envReady || !engineReady) EngineController.get(app).warmupEngine()
        } catch (t: Throwable) {
            Log.w(TAG, "常驻自检异常：${t.message}")
        }
    }

    private fun yes(ok: Boolean): String = if (ok) "常驻" else "预热中"

    /** 进程被回收后用 alarm 广播把进程拉回来并重新预热；关掉开关时撤销。 */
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

    private fun checkPendingIntent(context: Context): PendingIntent {
        val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M)
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        else PendingIntent.FLAG_UPDATE_CURRENT
        return PendingIntent.getBroadcast(context, 2,
            Intent(context, ResidentBootReceiver::class.java).setAction(ACTION_CHECK), flags)
    }

    /** 进程活着时的细粒度自检：alarm 周期较长，兜底 handle 被超时/报错销毁的情况。 */
    @Synchronized
    private fun scheduleInProcess(context: Context) {
        if (checker != null) return
        val app = context.applicationContext
        checker = Executors.newSingleThreadScheduledExecutor { r ->
            Thread(r, "bd-resident-check").apply { isDaemon = true }
        }.also {
            it.scheduleWithFixedDelay({ ensureWarm(app) },
                IN_PROCESS_INTERVAL_SEC, IN_PROCESS_INTERVAL_SEC, TimeUnit.SECONDS)
        }
    }
}
