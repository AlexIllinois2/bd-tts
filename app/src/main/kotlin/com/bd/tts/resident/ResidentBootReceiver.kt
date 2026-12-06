package com.bd.tts.resident

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.bd.tts.util.Prefs

/**
 * 开机 / 应用升级 / 定时自检广播：按「服务常驻」开关把服务与三条链路拉起来。
 * goAsync 保证广播处理期间预热线程不会被系统立刻冻结。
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
            ResidentKeeper.sync(app)   // 关着就撤销调度
            return
        }
        val pending = goAsync()
        Thread {
            try {
                // 先把服务拉起来（划掉后台后靠它撑住进程），再自检三条链路。
                ResidentService.start(app)
                ResidentKeeper.sync(app)
            } finally {
                pending.finish()
            }
        }.apply { name = "bd-resident-boot"; isDaemon = true }.start()
    }
}
