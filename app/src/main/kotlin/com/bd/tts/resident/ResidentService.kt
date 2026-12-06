package com.bd.tts.resident

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.IBinder
import android.util.Log
import com.bd.tts.ui.MainActivity
import com.bd.tts.util.Prefs
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

/**
 * 「服务常驻」的前台服务载体（设置页开关，默认开）。
 *
 * 划掉后台 / 系统回收后进程仍要活着，Android 上只能靠前台服务（常驻通知）。
 * 服务的职责不是单纯保进程，而是把三条链路保持在就绪态：
 * 引擎支持环境（dex + PrepareEnvironment）、引擎（handle）、注音前端（Rust so + 词典）。
 *
 * 保活：START_STICKY + 前台通知 + onDestroy 时 alarm 兜底重拉 + 电池优化白名单（设置页）。
 */
class ResidentService : Service() {

    companion object {
        const val ACTION_START = "com.bd.tts.resident.START"
        const val ACTION_STOP = "com.bd.tts.resident.STOP"

        private const val TAG = "ResidentService"
        private const val CHANNEL = "bd_resident"
        private const val NOTIF_ID = 1004
        private const val CHECK_INTERVAL_SEC = 180L

        @Volatile
        var running = false
            private set

        /** 开关开启时拉起服务；Android 12+ 后台启动限制用 try/catch 兜住，广播/Activity 会再试。 */
        fun start(c: Context) {
            if (running) return
            try {
                val i = Intent(c, ResidentService::class.java).setAction(ACTION_START)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) c.startForegroundService(i)
                else c.startService(i)
            } catch (t: Throwable) {
                Log.w(TAG, "启动服务失败：${t.message}")
            }
        }

        fun stop(c: Context) {
            try {
                c.startService(Intent(c, ResidentService::class.java).setAction(ACTION_STOP))
            } catch (t: Throwable) {
                Log.w(TAG, "停止服务失败：${t.message}")
            }
        }

        fun sync(c: Context) {
            if (Prefs.get(c).residentEnabled()) start(c) else stop(c)
        }

        private fun pendingFlags(): Int =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M)
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            else PendingIntent.FLAG_UPDATE_CURRENT
    }

    private var checker: ScheduledExecutorService? = null
    @Volatile private var stopping = false

    override fun onCreate() {
        super.onCreate()
        createChannel()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopping = true
            running = false
            shutdownChecker()
            @Suppress("DEPRECATION") stopForeground(true)
            stopSelf()
            return START_NOT_STICKY
        }

        stopping = false
        startForeground(NOTIF_ID, buildNotification())
        running = true
        ResidentKeeper.ensureWarm(this)
        if (checker == null) {
            checker = Executors.newSingleThreadScheduledExecutor { r ->
                Thread(r, "bd-resident-check").apply { isDaemon = true }
            }.also {
                it.scheduleWithFixedDelay({ ResidentKeeper.ensureWarm(applicationContext) },
                    CHECK_INTERVAL_SEC, CHECK_INTERVAL_SEC, TimeUnit.SECONDS)
            }
        }
        // 被系统杀掉后由系统重启；START_STICKY 不给 null intent 之外的动作。
        return START_STICKY
    }

    override fun onDestroy() {
        shutdownChecker()
        running = false
        // 非主动关闭且开关仍开：alarm 兜底重拉（START_STICKY 之外的第二道保险）。
        if (!stopping && Prefs.get(this).residentEnabled()) ResidentKeeper.scheduleRestart(this)
        super.onDestroy()
    }

    private fun shutdownChecker() {
        checker?.shutdownNow()
        checker = null
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(NotificationManager::class.java)
            val ch = NotificationChannel(CHANNEL, "服务常驻", NotificationManager.IMPORTANCE_LOW)
            ch.description = "保持引擎支持环境、引擎与注音前端就绪"
            nm.createNotificationChannel(ch)
        }
    }

    private fun buildNotification(): Notification {
        val flags = pendingFlags()
        val open = PendingIntent.getActivity(this, 0,
            Intent(this, MainActivity::class.java), flags)
        val stop = PendingIntent.getService(this, 1,
            Intent(this, ResidentService::class.java).setAction(ACTION_STOP), flags)
        val b = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
            Notification.Builder(this, CHANNEL)
        else @Suppress("DEPRECATION") Notification.Builder(this)
        return b.setSmallIcon(android.R.drawable.ic_media_play)
            .setContentTitle("BD 离线朗读 · 服务常驻")
            .setContentText("引擎支持环境 / 引擎 / 注音前端保持就绪")
            .setContentIntent(open)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "关闭", stop)
            .setOngoing(true)
            .build()
    }
}
