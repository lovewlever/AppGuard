package com.appguard.app.engine

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import com.appguard.app.AppGuardApp
import com.appguard.app.util.Notifications
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/** 通知上的「取消」：启用该 app 并从名单移除，同时消掉通知。 */
class CancelDisableReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ACTION_CANCEL) return
        val pkg = intent.getStringExtra("packageName") ?: return
        val appContext = context.applicationContext
        AppGuardApp.init(appContext)
        val pending = goAsync()

        scope.launch {
            try {
                val executor = ExecutorClient.get(appContext)
                if (executor.isReady() || executor.bind()) {
                    val result = executor.enableApp(pkg)
                    if (result.isSuccess) {
                        val dao = AppGuardApp.database.managedAppDao()
                        dao.delete(pkg)
                        Notifications.cancel(
                            appContext,
                            Notifications.ID_NEW_APP_BASE + pkg.hashCode()
                        )
                        AppEvents.notifyChanged(pkg, actualEnabled = true)
                        Log.i(TAG, "取消并移出名单: $pkg")
                    }
                }
            } catch (t: Throwable) {
                Log.e(TAG, "取消失败", t)
            } finally {
                pending.finish()
            }
        }
    }

    companion object {
        const val ACTION_CANCEL = "com.appguard.app.action.CANCEL_DISABLE"
        private const val TAG = "AppGuard-Cancel"
        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    }
}
