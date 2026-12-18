package com.appguard.app.util

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.core.app.NotificationCompat
import com.appguard.app.R
import com.appguard.app.engine.CancelDisableReceiver
import com.appguard.app.ui.MainActivity

object Notifications {

    const val CHANNEL_MONITOR = "appguard_monitor"
    const val CHANNEL_ALERT = "appguard_alert"

    fun ensureChannels(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val nm = context.getSystemService(NotificationManager::class.java)
        val monitor = NotificationChannel(
            CHANNEL_MONITOR,
            context.getString(R.string.channel_monitor),
            NotificationManager.IMPORTANCE_LOW
        ).apply { setShowBadge(false) }
        val alert = NotificationChannel(
            CHANNEL_ALERT,
            context.getString(R.string.channel_alert),
            NotificationManager.IMPORTANCE_HIGH
        )
        nm.createNotificationChannel(monitor)
        nm.createNotificationChannel(alert)
    }

    /** 常驻前台服务通知。 */
    fun foreground(context: Context): android.app.Notification {
        ensureChannels(context)
        val intent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pi = PendingIntent.getActivity(
            context, 0, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(context, CHANNEL_MONITOR)
            .setSmallIcon(R.drawable.ic_stat_shield)
            .setContentTitle(context.getString(R.string.notif_monitoring))
            .setContentText(context.getString(R.string.notif_monitoring_text))
            .setContentIntent(pi)
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()
    }

    /** Shizuku 断开提示：点击进授权引导。 */
    fun shizukuLost(context: Context): android.app.Notification {
        ensureChannels(context)
        val intent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra("open_shizuku_guide", true)
        }
        val pi = PendingIntent.getActivity(
            context, 4, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(context, CHANNEL_ALERT)
            .setSmallIcon(R.drawable.ic_stat_shield)
            .setContentTitle(context.getString(R.string.notif_shizuku_lost))
            .setContentText(context.getString(R.string.notif_shizuku_lost_text))
            .setContentIntent(pi)
            .setAutoCancel(false)
            .setOngoing(true)
            .build()
    }

    /** 新装 app 自动停用通知，带「取消」按钮（启用并移出名单）。 */
    fun autoDisabled(context: Context, pkg: String, label: String): android.app.Notification {
        ensureChannels(context)
        val cancelIntent = Intent(context, CancelDisableReceiver::class.java).apply {
            action = CancelDisableReceiver.ACTION_CANCEL
            putExtra("packageName", pkg)
        }
        val cancelPi = PendingIntent.getBroadcast(
            context, pkg.hashCode(), cancelIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(context, CHANNEL_ALERT)
            .setSmallIcon(R.drawable.ic_stat_shield)
            .setContentTitle(context.getString(R.string.notif_auto_disabled, label))
            .setContentText(context.getString(R.string.notif_auto_disabled_text))
            .addAction(0, context.getString(R.string.action_cancel), cancelPi)
            .setAutoCancel(true)
            .build()
    }

    /** 检测到非用户/服务方式启动，已自动加入名单。 */
    fun nonUserLaunchAdded(context: Context, pkg: String, label: String): android.app.Notification {
        ensureChannels(context)
        val intent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pi = PendingIntent.getActivity(
            context, 5, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(context, CHANNEL_ALERT)
            .setSmallIcon(R.drawable.ic_stat_shield)
            .setContentTitle(context.getString(R.string.notif_non_user_added, label))
            .setContentText(context.getString(R.string.notif_non_user_added_text))
            .setContentIntent(pi)
            .setAutoCancel(true)
            .build()
    }

    fun show(context: Context, id: Int, notification: android.app.Notification) {
        val nm = context.getSystemService(NotificationManager::class.java)
        nm.notify(id, notification)
    }

    fun cancel(context: Context, id: Int) {
        val nm = context.getSystemService(NotificationManager::class.java)
        nm.cancel(id)
    }

    const val ID_FOREGROUND = 1001
    const val ID_SHIZUKU_LOST = 1002
    const val ID_NEW_APP_BASE = 2000
    const val ID_NON_USER_BASE = 3000
}
