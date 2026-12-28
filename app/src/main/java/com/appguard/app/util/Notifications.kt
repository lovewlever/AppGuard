package com.appguard.app.util

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import android.provider.Settings
import androidx.core.app.NotificationCompat
import androidx.core.app.RemoteInput
import com.appguard.app.R
import com.appguard.app.engine.CancelDisableReceiver
import com.appguard.app.engine.WirelessAdbReceiver
import com.appguard.app.engine.WirelessAdbService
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

    /** 守护进程断开提示：点击开始搜索无线调试并自动拉起守护进程。 */
    fun daemonLost(context: Context): android.app.Notification {
        ensureChannels(context)
        val pi = PendingIntent.getService(
            context, 4, WirelessAdbService.startSearchIntent(context),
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

    /** 正在搜索本机无线调试服务；点击直达开发者选项并关闭本通知。 */
    fun wirelessSearch(context: Context): android.app.Notification {
        ensureChannels(context)
        val pi = PendingIntent.getService(
            context, 7, WirelessAdbService.openDeveloperIntent(context),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(context, CHANNEL_ALERT)
            .setSmallIcon(R.drawable.ic_stat_shield)
            .setContentTitle(context.getString(R.string.notif_wireless_search))
            .setContentText(context.getString(R.string.notif_wireless_search_text))
            .setContentIntent(pi)
            .addAction(0, context.getString(R.string.action_open_developer), pi)
            .setAutoCancel(true)
            .setOngoing(false)
            .build()
    }

    /** Android 17+ 缺少本地网络权限：通知栏 PendingIntent 入口（用户点击可绕过后台启动限制）。 */
    fun localNetworkPermission(context: Context): android.app.Notification {
        ensureChannels(context)
        val pi = PendingIntent.getActivity(
            context, 12,
            Intent(context, com.appguard.app.engine.LocalNetworkPermissionActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(context, CHANNEL_ALERT)
            .setSmallIcon(R.drawable.ic_stat_shield)
            .setContentTitle(context.getString(R.string.notif_local_net_denied))
            .setContentText(context.getString(R.string.notif_local_net_denied_text))
            .setContentIntent(pi)
            .addAction(0, context.getString(R.string.action_grant), pi)
            .setAutoCancel(false)
            .setOngoing(true)
            .build()
    }

    /** 发现配对服务：弹出带 RemoteInput 输入框的通知，直接输入 6 位配对码。 */
    fun wirelessPairInput(context: Context, pairingPort: Int): android.app.Notification {
        ensureChannels(context)
        val remoteInput = RemoteInput.Builder(WirelessAdbReceiver.EXTRA_REMOTE_INPUT_KEY)
            .setLabel(context.getString(R.string.notif_wireless_pair_hint))
            .build()
        val replyIntent = Intent(context, WirelessAdbReceiver::class.java).apply {
            action = WirelessAdbService.ACTION_PAIR
            putExtra(WirelessAdbService.EXTRA_PAIRING_PORT, pairingPort)
        }
        val replyPi = PendingIntent.getBroadcast(
            context, 8, replyIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE
        )
        val cancelPi = PendingIntent.getService(
            context, 10, WirelessAdbService.cancelPairIntent(context),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(context, CHANNEL_ALERT)
            .setSmallIcon(R.drawable.ic_stat_shield)
            .setContentTitle(context.getString(R.string.notif_wireless_pair))
            .setContentText(context.getString(R.string.notif_wireless_pair_text))
            .addAction(
                NotificationCompat.Action.Builder(
                    0, context.getString(R.string.notif_wireless_pair_action), replyPi
                ).addRemoteInput(remoteInput).build()
            )
            .addAction(0, context.getString(R.string.action_cancel), cancelPi)
            .setAutoCancel(false)
            .setOngoing(true)
            .build()
    }

    /** 配对/启动过程中的错误提示：点击重试搜索。 */
    fun wirelessError(context: Context, message: String): android.app.Notification {
        ensureChannels(context)
        val pi = PendingIntent.getService(
            context, 9, WirelessAdbService.startSearchIntent(context),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(context, CHANNEL_ALERT)
            .setSmallIcon(R.drawable.ic_stat_shield)
            .setContentTitle(context.getString(R.string.notif_wireless_error))
            .setContentText(message)
            .setContentIntent(pi)
            .addAction(0, context.getString(R.string.action_cancel), pi)
            .setAutoCancel(true)
            .build()
    }

    /** 构造「取消」/「取消并忽略」按钮的广播 PendingIntent。 */
    private fun cancelActionIntent(
        context: Context,
        pkg: String,
        ignore: Boolean,
        requestCode: Int
    ): PendingIntent {
        val intent = Intent(context, CancelDisableReceiver::class.java).apply {
            action = CancelDisableReceiver.ACTION_CANCEL
            putExtra("packageName", pkg)
            putExtra(CancelDisableReceiver.EXTRA_IGNORE, ignore)
        }
        return PendingIntent.getBroadcast(
            context, requestCode, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    /** 新装 app 自动停用通知，带「取消并忽略」按钮。 */
    fun autoDisabled(context: Context, pkg: String, label: String): android.app.Notification {
        ensureChannels(context)
        val ignorePi = cancelActionIntent(context, pkg, ignore = true, requestCode = pkg.hashCode() * 31 + 1)
        return NotificationCompat.Builder(context, CHANNEL_ALERT)
            .setSmallIcon(R.drawable.ic_stat_shield)
            .setContentTitle(context.getString(R.string.notif_auto_disabled, label))
            .setContentText(context.getString(R.string.notif_auto_disabled_text))
            .addAction(0, context.getString(R.string.action_cancel_ignore), ignorePi)
            .setAutoCancel(true)
            .build()
    }

    /** 后台长时间运行提醒：建议加入管理名单（只提醒，不自动添加）。 */
    fun backgroundRunningAlert(
        context: Context,
        pkg: String,
        label: String,
        minutes: Long
    ): android.app.Notification {
        ensureChannels(context)
        val intent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pi = PendingIntent.getActivity(
            context, 6, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(context, CHANNEL_ALERT)
            .setSmallIcon(R.drawable.ic_stat_shield)
            .setContentTitle(context.getString(R.string.notif_bg_running, label, minutes))
            .setContentText(context.getString(R.string.notif_bg_running_text))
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
    const val ID_WIRELESS_SEARCH = 1003
    const val ID_WIRELESS_PAIR = 1004
    const val ID_WIRELESS_ERROR = 1005
    const val ID_NEW_APP_BASE = 2000
    const val ID_BACKGROUND_BASE = 4000
}
