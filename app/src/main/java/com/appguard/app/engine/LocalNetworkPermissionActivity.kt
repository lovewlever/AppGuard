package com.appguard.app.engine

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.util.Log
import androidx.core.app.NotificationCompat
import com.appguard.app.R
import com.appguard.app.util.Notifications

/**
 * Android 17（API 37）+ 本地网络权限申请中转页。
 *
 * targetSdk 37 起，NsdManager / 本地局域网 socket 默认被系统屏蔽；
 * 未授予 ACCESS_LOCAL_NETWORK 时调用 NsdManager.discoverServices 会被系统拦下并弹出
 * 「Choose a device to connect」设备选择器（一直转圈且无法配对）。
 * 因此必须先在 Activity 中申请该运行时权限，再启动无线调试搜索服务。
 */
class LocalNetworkPermissionActivity : Activity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (hasLocalNetworkPermission()) {
            WirelessAdbService.start(this)
            finish()
            return
        }
        requestPermissions(arrayOf(Manifest.permission.ACCESS_LOCAL_NETWORK), REQUEST_CODE)
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode != REQUEST_CODE) {
            finish()
            return
        }
        if (hasLocalNetworkPermission()) {
            Log.i(TAG, "本地网络权限已授予，开始搜索无线调试")
            WirelessAdbService.start(this)
        } else {
            Log.w(TAG, "本地网络权限被拒绝")
            WirelessAdbService.showPermissionDenied(this)
        }
        finish()
    }

    private fun hasLocalNetworkPermission(): Boolean =
        Build.VERSION.SDK_INT < 37 ||
            checkSelfPermission(Manifest.permission.ACCESS_LOCAL_NETWORK) == PackageManager.PERMISSION_GRANTED

    companion object {
        private const val TAG = "AppGuard-LocalNet"
        private const val REQUEST_CODE = 4321

        fun start(context: android.content.Context) {
            context.startActivity(
                Intent(context, LocalNetworkPermissionActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        }

        /** 权限被拒绝时的提示：点击直达应用权限设置页。 */
        fun deniedNotification(context: android.content.Context): android.app.Notification {
            Notifications.ensureChannels(context)
            val pi = android.app.PendingIntent.getActivity(
                context, 11,
                Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                    data = android.net.Uri.parse("package:${context.packageName}")
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                },
                android.app.PendingIntent.FLAG_UPDATE_CURRENT or android.app.PendingIntent.FLAG_IMMUTABLE
            )
            return NotificationCompat.Builder(context, Notifications.CHANNEL_ALERT)
                .setSmallIcon(R.drawable.ic_stat_shield)
                .setContentTitle(context.getString(R.string.notif_local_net_denied))
                .setContentText(context.getString(R.string.notif_local_net_denied_text))
                .setContentIntent(pi)
                .addAction(0, context.getString(R.string.action_open_settings), pi)
                .setAutoCancel(true)
                .build()
        }
    }
}
