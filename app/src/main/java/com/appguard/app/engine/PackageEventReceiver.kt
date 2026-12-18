package com.appguard.app.engine

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import com.appguard.app.AppGuardApp
import com.appguard.app.data.ManagedApp
import com.appguard.app.data.Settings
import com.appguard.app.util.AppInfoHelper
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * 新装 app：自动加入名单 + 停用 + 通知（带取消按钮）。
 * 需要 QUERY_ALL_PACKAGES，否则 Android 11+ 收不到 PACKAGE_ADDED。
 */
class PackageEventReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_PACKAGE_ADDED) return
        if (intent.getBooleanExtra(Intent.EXTRA_REPLACING, false)) return // 应用更新，不当作新装
        val pkg = intent.data?.schemeSpecificPart ?: return

        val appContext = context.applicationContext
        AppGuardApp.init(appContext)
        val settings = Settings.get(appContext)
        if (!settings.autoDisableNewApps) return
        if (settings.isAutoAddExcluded(pkg)) return
        if (AppInfoHelper.isGoogleApp(pkg)) return
        if (AppInfoHelper.isFrameworkApp(appContext, pkg)) return
        if (!AppInfoHelper.isDisableable(pkg, appContext)) return

        // goAsync 让广播在协程里异步处理
        val pending = goAsync()
        scope.launch {
            try {
                val label = AppInfoHelper.entryFor(appContext, pkg)?.label ?: pkg

                val executor = ExecutorClient.get(appContext)
                if (executor.isReady() || executor.bind()) {
                    val result = executor.disableApp(pkg)
                    if (result.isSuccess && awaitDisabled(appContext, pkg)) {
                        val dao = AppGuardApp.database.managedAppDao()
                        dao.insert(
                            ManagedApp(
                                packageName = pkg,
                                label = label,
                                enabledNow = false,
                                autoAdded = true
                            )
                        )
                        com.appguard.app.util.Notifications.show(
                            appContext,
                            com.appguard.app.util.Notifications.ID_NEW_APP_BASE + pkg.hashCode(),
                            com.appguard.app.util.Notifications.autoDisabled(appContext, pkg, label)
                        )
                        AppEvents.notifyChanged(pkg, actualEnabled = false)
                        Log.i(TAG, "新装已停用: $pkg")
                    } else {
                        Log.w(TAG, "新装停用失败或未生效: $pkg -> ${result.exceptionOrNull()?.message}")
                    }
                }
            } catch (t: Throwable) {
                Log.e(TAG, "处理新装失败", t)
            } finally {
                pending.finish()
            }
        }
    }

    private suspend fun awaitDisabled(context: Context, pkg: String): Boolean {
        repeat(8) {
            if (AppInfoHelper.entryFor(context, pkg)?.enabled == false) return true
            delay(120L)
        }
        return AppInfoHelper.entryFor(context, pkg)?.enabled == false
    }

    companion object {
        private const val TAG = "AppGuard-PackageEvent"
        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    }
}
