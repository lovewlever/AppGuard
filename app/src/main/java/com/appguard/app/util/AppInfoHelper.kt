package com.appguard.app.util

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.content.pm.ResolveInfo

/** 应用分组：列表按这三类展示与筛选。 */
enum class AppGroup(val label: String) {
    SYSTEM("系统应用"),
    USER("用户应用"),
    FRAMEWORK("框架应用")
}

data class AppEntry(
    val packageName: String,
    val label: String,
    val systemApp: Boolean,
    val group: AppGroup,
    val enabled: Boolean
)

object AppInfoHelper {

    private val SYSTEM_PARTITIONS = arrayOf(
        "/system/", "/vendor/", "/product/", "/system_ext/", "/odm/", "/oem/"
    )

    // 少数 Google 应用不使用 com.google.* 包名
    private val GOOGLE_OTHER_PACKAGES = setOf(
        "com.android.vending",
        "com.android.chrome",
        "com.android.gms",
        "com.android.gsf",
        "com.android.googlequicksearchbox"
    )
    private val GOOGLE_OTHER_PREFIXES = arrayOf(
        "com.android.vending",
        "com.android.chrome",
        "com.android.gms",
        "com.android.gsf"
    )

    /**
     * 分组规则：
     * - 框架应用：平台核心包（android / com.android.* / android.* / java.*）
     *   且位于系统分区、系统 UID 或带系统标志；或源路径在 /system/framework/
     * - 系统应用：系统分区预装 / UID < 10000 / FLAG_SYSTEM，且不属于框架
     * - 用户应用：其余（通常是 /data/app 下用户安装的第三方 app）
     */
    fun classifyGroup(ai: ApplicationInfo): AppGroup {
        val pkg = ai.packageName
        val source = ai.sourceDir.orEmpty()
        val inSystemPartition = SYSTEM_PARTITIONS.any { source.startsWith(it) }
        val inFrameworkDir = source.contains("/framework/")
        val isPlatformNamespace = pkg == "android" ||
            pkg.startsWith("com.android.") ||
            pkg.startsWith("android.") ||
            pkg.startsWith("java.")
        val isSystemUid = ai.uid in 1 until 10000
        val isSystemApp = (ai.flags and ApplicationInfo.FLAG_SYSTEM) != 0 ||
            (ai.flags and ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) != 0

        if (inFrameworkDir || (isPlatformNamespace && (isSystemUid || inSystemPartition || isSystemApp))) {
            return AppGroup.FRAMEWORK
        }
        if (isSystemApp || inSystemPartition || isSystemUid) return AppGroup.SYSTEM
        return AppGroup.USER
    }

    /** 结合 enabled 标志与系统启用设置，避免只读缓存字段导致状态判断偏差。 */
    private fun isActuallyEnabled(pm: PackageManager, pkg: String, ai: ApplicationInfo): Boolean {
        val setting = try {
            pm.getApplicationEnabledSetting(pkg)
        } catch (t: Throwable) {
            PackageManager.COMPONENT_ENABLED_STATE_DEFAULT
        }
        val disabledBySetting = setting == PackageManager.COMPONENT_ENABLED_STATE_DISABLED ||
            setting == PackageManager.COMPONENT_ENABLED_STATE_DISABLED_USER ||
            setting == PackageManager.COMPONENT_ENABLED_STATE_DISABLED_UNTIL_USED
        return ai.enabled && !disabledBySetting
    }

    /** 列出设备上全部 app（含系统 app、已停用 app）。需要 QUERY_ALL_PACKAGES。 */
    fun listAll(context: Context): List<AppEntry> {
        val pm = context.packageManager
        // 不加 MATCH_UNINSTALLED_PACKAGES：避免已卸载/未安装到当前用户的系统包混入列表
        val flags = PackageManager.MATCH_DISABLED_COMPONENTS
        val packages: List<PackageInfo> = try {
            @Suppress("DEPRECATION")
            pm.getInstalledPackages(flags)
        } catch (t: Throwable) {
            @Suppress("DEPRECATION")
            pm.getInstalledPackages(0)
        }
        return packages.mapNotNull { pi ->
            val ai: ApplicationInfo = pi.applicationInfo ?: return@mapNotNull null
            val label = try {
                ai.loadLabel(pm).toString()
            } catch (t: Throwable) {
                pi.packageName
            }
            AppEntry(
                packageName = pi.packageName,
                label = label,
                systemApp = (ai.flags and ApplicationInfo.FLAG_SYSTEM) != 0,
                group = classifyGroup(ai),
                enabled = isActuallyEnabled(pm, pi.packageName, ai)
            )
        }.sortedWith(compareBy(String.CASE_INSENSITIVE_ORDER) { it.label })
    }

    /** 读取单个包的信息（含已停用 app），用于只刷新一行，避免重新扫描整份列表。 */
    fun entryFor(context: Context, packageName: String): AppEntry? {
        val pm = context.packageManager
        return try {
            val ai = pm.getApplicationInfo(packageName, PackageManager.MATCH_DISABLED_COMPONENTS)
            val label = try {
                ai.loadLabel(pm).toString()
            } catch (t: Throwable) {
                packageName
            }
            AppEntry(
                packageName = packageName,
                label = label,
                systemApp = (ai.flags and ApplicationInfo.FLAG_SYSTEM) != 0,
                group = classifyGroup(ai),
                enabled = isActuallyEnabled(pm, packageName, ai)
            )
        } catch (t: Throwable) {
            null
        }
    }

    /**
     * 判断一条 LAUNCHER Activity 是否是真正可用的桌面入口。
     * 注意：`MATCH_DISABLED_COMPONENTS` 会把 manifest 中 android:enabled="false"、被单独禁用或
     * 未导出的 Activity 也查出来，这类入口实际无法从桌面打开，必须排除。
     * 而包整体被停用（如 AppGuard 的 pm disable-user）只影响 applicationInfo.enabled，
     * 不影响 Activity 自身的 activityInfo.enabled（manifest 值），因此已停用 app 仍会保留。
     */
    private fun isUsableLauncherEntry(pm: PackageManager, ri: ResolveInfo): Boolean {
        val activityInfo = ri.activityInfo ?: return false
        val ai = activityInfo.applicationInfo ?: return false
        // 只认真正安装着的包：排除仅残留系统分区、对当前用户已卸载的包
        if ((ai.flags and ApplicationInfo.FLAG_INSTALLED) == 0) return false
        // Activity 自身在 manifest 中被禁用，或未导出导致外部无法启动
        if (!activityInfo.enabled || !activityInfo.exported) return false
        // 排除被单独做组件级禁用的 Activity；包级 disable-user 不改单个组件的 setting，这里返回 DEFAULT
        val compSetting = try {
            pm.getComponentEnabledSetting(ComponentName(ai.packageName, activityInfo.name))
        } catch (t: Throwable) {
            PackageManager.COMPONENT_ENABLED_STATE_DEFAULT
        }
        return compSetting != PackageManager.COMPONENT_ENABLED_STATE_DISABLED &&
            compSetting != PackageManager.COMPONENT_ENABLED_STATE_DISABLED_USER
    }

    /** 设备上所有带桌面启动入口的包（ACTION_MAIN + CATEGORY_LAUNCHER，含当前被停用的应用）。 */
    fun launchablePackages(context: Context): Set<String> {
        val pm = context.packageManager
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        return try {
            @Suppress("DEPRECATION")
            pm.queryIntentActivities(
                intent,
                PackageManager.MATCH_DISABLED_COMPONENTS
            ).mapNotNull { ri ->
                val ai = ri.activityInfo?.applicationInfo ?: return@mapNotNull null
                // 只认真正安装着的包：排除仅残留系统分区、对当前用户已卸载的包
                if ((ai.flags and ApplicationInfo.FLAG_INSTALLED) == 0) return@mapNotNull null
                ai.packageName
            }.toSet()
        } catch (t: Throwable) {
            emptySet()
        }
    }

    /** 单个包是否有可启动入口（用于增量同步单行）。 */
    fun isLaunchable(context: Context, packageName: String): Boolean {
        val pm = context.packageManager
        return try {
            val intent = Intent(Intent.ACTION_MAIN)
                .addCategory(Intent.CATEGORY_LAUNCHER)
                .setPackage(packageName)
            @Suppress("DEPRECATION")
            val list = pm.queryIntentActivities(
                intent,
                PackageManager.MATCH_DISABLED_COMPONENTS
            )
            list.any { ri ->
                val ai = ri.activityInfo?.applicationInfo
                ai != null && (ai.flags and ApplicationInfo.FLAG_INSTALLED) != 0
            }
        } catch (t: Throwable) {
            false
        }
    }

    /** 仅首页和搜索页使用：过滤掉无可用启动界面 Activity 的包集合（其他页面仍用上面的宽松集合）。 */
    fun usableLauncherPackages(context: Context): Set<String> {
        val pm = context.packageManager
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        return try {
            @Suppress("DEPRECATION")
            pm.queryIntentActivities(
                intent,
                PackageManager.MATCH_DISABLED_COMPONENTS
            ).mapNotNull { ri ->
                if (!isUsableLauncherEntry(pm, ri)) return@mapNotNull null
                ri.activityInfo.applicationInfo.packageName
            }.toSet()
        } catch (t: Throwable) {
            emptySet()
        }
    }

    /** 单个包是否有可用桌面入口（仅首页/搜索页的增量同步使用）。 */
    fun isUsableLaunchable(context: Context, packageName: String): Boolean {
        val pm = context.packageManager
        return try {
            val intent = Intent(Intent.ACTION_MAIN)
                .addCategory(Intent.CATEGORY_LAUNCHER)
                .setPackage(packageName)
            @Suppress("DEPRECATION")
            pm.queryIntentActivities(intent, PackageManager.MATCH_DISABLED_COMPONENTS)
                .any { ri -> isUsableLauncherEntry(pm, ri) }
        } catch (t: Throwable) {
            false
        }
    }

    /** 是否是 Google 系应用（自动加入名单/通知时跳过）。 */
    fun isGoogleApp(packageName: String): Boolean {
        val pkg = packageName.trim()
        if (pkg == "com.google" || pkg.startsWith("com.google.")) return true
        return pkg in GOOGLE_OTHER_PACKAGES || GOOGLE_OTHER_PREFIXES.any { pkg.startsWith(it) }
    }

    /** 是否是框架应用（自动加入名单/通知时跳过）。 */
    fun isFrameworkApp(context: Context, packageName: String): Boolean {
        return try {
            val ai = context.packageManager.getApplicationInfo(
                packageName,
                PackageManager.MATCH_DISABLED_COMPONENTS
            )
            classifyGroup(ai) == AppGroup.FRAMEWORK
        } catch (t: Throwable) {
            // 取不到信息时按平台包名兜底
            packageName == "android" ||
                packageName.startsWith("com.android.") ||
                packageName.startsWith("android.") ||
                packageName.startsWith("java.")
        }
    }

    /** 该包名是否为一个可停用的普通 app（排除自身与系统核心）。 */
    fun isDisableable(packageName: String, context: Context): Boolean {
        if (packageName == context.packageName) return false
        if (packageName == "moe.shizuku.privileged.api" || packageName == "com.android.shell") return false
        return try {
            val ai = context.packageManager.getApplicationInfo(
                packageName,
                PackageManager.MATCH_DISABLED_COMPONENTS
            )
            // 系统核心（uid < 10000）不允许动，避免变砖
            ai.uid >= 10000
        } catch (t: Throwable) {
            false
        }
    }
}
