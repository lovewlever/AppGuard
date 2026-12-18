package com.appguard.app.engine

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import com.appguard.app.AppGuardApp
import com.appguard.app.data.Settings
import com.appguard.app.util.Notifications
import com.appguard.app.util.AppInfoHelper
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * 通知上的按钮处理：
 * - 「取消」：启用该 app 并从名单移除，同时消掉通知。
 * - 「取消并忽略」：在取消基础上加入自动添加排除集合，之后即使自启/重装也不再自动添加。
 */
class CancelDisableReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ACTION_CANCEL) return
        val pkg = intent.getStringExtra("packageName") ?: return
        val ignore = intent.getBooleanExtra(EXTRA_IGNORE, false)
        val appContext = context.applicationContext
        AppGuardApp.init(appContext)
        val pending = goAsync()

        scope.launch {
            try {
                val executor = ExecutorClient.get(appContext)
                if (executor.isReady() || executor.bind()) {
                    val result = executor.enableApp(pkg)
                    if (result.isSuccess) {
                        if (!awaitEnabled(appContext, pkg)) {
                            Log.w(TAG, "启用未生效: $pkg")
                            return@launch
                        }
                        val dao = AppGuardApp.database.managedAppDao()
                        dao.delete(pkg)
                        if (ignore) {
                            Settings.get(appContext).setAutoAddExcluded(pkg, true)
                        }
                        Notifications.cancel(
                            appContext,
                            Notifications.ID_NEW_APP_BASE + pkg.hashCode()
                        )
                        Notifications.cancel(
                            appContext,
                            Notifications.ID_NON_USER_BASE + pkg.hashCode()
                        )
                        AppEvents.notifyChanged(pkg, actualEnabled = true)
                        Log.i(TAG, if (ignore) "取消并忽略: $pkg" else "取消并移出名单: $pkg")
                    }
                }
            } catch (t: Throwable) {
                Log.e(TAG, "取消失败", t)
            } finally {
                pending.finish()
            }
        }
    }

    private suspend fun awaitEnabled(context: Context, pkg: String): Boolean {
        repeat(8) {
            if (AppInfoHelper.entryFor(context, pkg)?.enabled == true) return true
            delay(120L)
        }
        return AppInfoHelper.entryFor(context, pkg)?.enabled == true
    }

    companion object {
        const val ACTION_CANCEL = "com.appguard.app.action.CANCEL_DISABLE"
        const val EXTRA_IGNORE = "ignore"
        private const val TAG = "AppGuard-Cancel"
        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    }
}
