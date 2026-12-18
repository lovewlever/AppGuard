package com.appguard.app.data

import android.content.Context
import android.content.SharedPreferences

/**
 * 全局设置。用 SharedPreferences 足够，不需要再引 DataStore。
 */
class Settings(context: Context) {
    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences("appguard_settings", Context.MODE_PRIVATE)

    /** 全局后台停留超时（分钟），默认 5 */
    var globalTimeoutMinutes: Int
        get() = prefs.getInt(KEY_GLOBAL_TIMEOUT, DEFAULT_TIMEOUT)
        set(value) = prefs.edit().putInt(KEY_GLOBAL_TIMEOUT, value.coerceIn(1, 1440)).apply()

    /** 是否启用「新装 app 自动加入名单并停用」 */
    var autoDisableNewApps: Boolean
        get() = prefs.getBoolean(KEY_AUTO_DISABLE_NEW, true)
        set(value) = prefs.edit().putBoolean(KEY_AUTO_DISABLE_NEW, value).apply()

    /** 是否已经向用户展示过首次引导 */
    var onboardingDone: Boolean
        get() = prefs.getBoolean(KEY_ONBOARDING_DONE, false)
        set(value) = prefs.edit().putBoolean(KEY_ONBOARDING_DONE, value).apply()

    companion object {
        private const val KEY_GLOBAL_TIMEOUT = "global_timeout_min"
        private const val KEY_AUTO_DISABLE_NEW = "auto_disable_new"
        private const val KEY_ONBOARDING_DONE = "onboarding_done"
        const val DEFAULT_TIMEOUT = 5

        @Volatile
        private var INSTANCE: Settings? = null

        fun get(context: Context): Settings = INSTANCE ?: synchronized(this) {
            INSTANCE ?: Settings(context).also { INSTANCE = it }
        }
    }
}
