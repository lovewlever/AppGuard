package com.appguard.app

import android.content.Context
import com.appguard.app.data.AppDatabase

/**
 * 全局依赖单例（不使用自定义 Application，也不在 Manifest 里声明 android:name）。
 *
 * 高权限执行改走 Shizuku 服务端的 newProcess 通道（见 ExecutorClient），不再使用 UserService，
 * 因此 shell 辅助进程也不会加载本 APK。数据库为懒加载单例，由各入口（Activity / Service / Receiver）
 * 在需要时先调用 init(context)。
 */
object AppGuardApp {

    @Volatile
    private var appContext: Context? = null
    @Volatile
    private var databaseRef: AppDatabase? = null

    /** 各入口在启动时调用，注入 applicationContext。 */
    fun init(context: Context) {
        appContext = context.applicationContext
    }

    val database: AppDatabase
        get() = databaseRef ?: synchronized(this) {
            databaseRef ?: AppDatabase.get(
                appContext ?: error("AppGuardApp 尚未 init(context)")
            ).also { databaseRef = it }
        }
}
