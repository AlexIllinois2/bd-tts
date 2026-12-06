package com.bd.tts.resident

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.bd.tts.util.Prefs

/**
 * 开机 / 应用升级 / 定时自检广播：按「常驻」开关把注音前端、引擎环境与引擎拉起来。
 * 不启动前台服务；用 goAsync 保证广播处理期间预热线程不会被系统立刻冻结。
 */
class ResidentBootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action ?: return
        if (action != Intent.ACTION_BOOT_COMPLETED &&
            action != Intent.ACTION_LOCKED_BOOT_COMPLETED &&
            action != Intent.ACTION_MY_PACKAGE_REPLACED &&
            action != ResidentKeeper.ACTION_CHECK) return

        val app = context.applicationContext
        if (!Prefs.get(app).residentEnabled()) {
            ResidentKeeper.sync(app)   // 关着就撤销自检调度
            return
        }
        val pending = goAsync()
        Thread {
            try {
                ResidentKeeper.sync(app)
            } finally {
                pending.finish()
            }
        }.apply { name = "bd-resident-boot"; isDaemon = true }.start()
    }
}
