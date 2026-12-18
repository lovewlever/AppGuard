package com.appguard.app.engine

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.appguard.app.util.Notifications

/** 开机 / app 更新后恢复监控服务。 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action ?: return
        if (action == Intent.ACTION_BOOT_COMPLETED ||
            action == Intent.ACTION_LOCKED_BOOT_COMPLETED ||
            action == Intent.ACTION_MY_PACKAGE_REPLACED
        ) {
            Notifications.ensureChannels(context)
            MonitorService.start(context)
        }
    }
}
