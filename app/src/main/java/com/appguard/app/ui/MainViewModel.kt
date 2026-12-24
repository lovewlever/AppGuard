package com.appguard.app.ui

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.drawable.Drawable
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.appguard.app.AppGuardApp
import com.appguard.app.data.ManagedApp
import com.appguard.app.data.Settings
import com.appguard.app.engine.AppEvents
import com.appguard.app.engine.ExecutorClient
import com.appguard.app.engine.PackageChange
import com.appguard.app.engine.RunningApp
import com.appguard.app.engine.RunningAppWatcher
import com.appguard.app.util.AppGroup
import com.appguard.app.util.AppInfoHelper
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import rikka.shizuku.Shizuku

data class AppRow(
    val packageName: String,
    val label: String,
    val group: AppGroup,
    val actualEnabled: Boolean,      // 系统真实启用状态
    val managed: Boolean,            // 是否在已选名单
    val timeoutMinutes: Int?,        // 子上限
    val backgroundSinceMs: Long = 0L, // 进入后台开始计时的时刻（0=未在后台计时）
    val launchable: Boolean = false, // 是否有桌面启动入口
    val icon: Bitmap? = null
)

data class UiState(
    val loading: Boolean = true,
    val refreshing: Boolean = false,
    val query: String = "",
    val groupFilter: AppGroup = AppGroup.USER,
    val rows: List<AppRow> = emptyList(),
    val shizukuReady: Boolean = false,
    val globalTimeout: Int = Settings.DEFAULT_TIMEOUT,
    val autoDisableNew: Boolean = true,
    val hiddenPackages: Set<String> = emptySet(),
    /** 仅首页网格和搜索页使用：排除无可用启动界面 Activity 的包；其他页面仍看 row.launchable */
    val usableLaunchablePackages: Set<String> = emptySet(),
    val backgroundAlertMinutes: Int = Settings.DEFAULT_BG_ALERT_MINUTES,
    val backgroundAlertEnabled: Boolean = true,
    // 「正在运行」列表（后台长时运行检测的快照）
    val running: List<RunningApp> = emptyList(),
    val runningRefreshing: Boolean = false,
    val runningUpdatedAtMs: Long = 0L,
    val runningError: String? = null,
    val message: String? = null
)

class MainViewModel(private val context: Context) : ViewModel() {

    private val dao = AppGuardApp.database.managedAppDao()
    private val settings = Settings.get(context)
    private val executor = ExecutorClient.get(context)

    private val _ui = MutableStateFlow(UiState())
    val ui: StateFlow<UiState> = _ui.asStateFlow()

    init {
        // 后台服务/通知/新装广播改动某个 app 后，只同步对应的那一行
        viewModelScope.launch {
            AppEvents.changes.collect { change -> syncPackage(change) }
        }
        // 监听数据库里的后台计时时间，已选名单据此实时显示禁用倒计时
        viewModelScope.launch {
            dao.flowAll().collect { list ->
                val sinceMap = list.associate { it.packageName to it.lastBackgroundMs }
                val current = _ui.value
                var changed = false
                val rows = current.rows.map { row ->
                    val since = sinceMap[row.packageName] ?: 0L
                    if (row.backgroundSinceMs != since) {
                        changed = true
                        row.copy(backgroundSinceMs = since)
                    } else {
                        row
                    }
                }
                if (changed) _ui.value = current.copy(rows = rows)
            }
        }
        refresh()
        executor.addConnectionListener { connected ->
            _ui.value = _ui.value.copy(shizukuReady = connected)
        }
        // 启动时若 Shizuku binder 已就绪（用户先进 Shizuku 授权的场景），主动连一次
        try {
            if (Shizuku.pingBinder()) viewModelScope.launch { connectShizuku() }
        } catch (_: Throwable) {
        }
    }

    /** 首次/手动全量加载：扫描应用列表和加载图标全部放在 IO 协程，不阻塞主线程。 */
    fun refresh() = loadAll(showInitialLoading = true)

    /** 下拉刷新：保留当前列表内容，只在顶部显示刷新指示器。 */
    fun pullRefresh() {
        if (_ui.value.refreshing || _ui.value.loading) return
        loadAll(showInitialLoading = false)
    }

    private fun loadAll(showInitialLoading: Boolean) {
        viewModelScope.launch {
            _ui.value = if (showInitialLoading) {
                _ui.value.copy(loading = true)
            } else {
                _ui.value.copy(refreshing = true)
            }
            try {
                val (rows, usableLaunchable) = withContext(Dispatchers.IO) {
                    val managedMap = dao.all().associateBy { it.packageName }
                    val pm = context.packageManager
                    val launchable = AppInfoHelper.launchablePackages(context)
                    val usableSet = AppInfoHelper.usableLauncherPackages(context)
                    val list = AppInfoHelper.listAll(context).map { e ->
                        val m = managedMap[e.packageName]
                        AppRow(
                            packageName = e.packageName,
                            label = e.label,
                            group = e.group,
                            actualEnabled = e.enabled,
                            managed = m != null,
                            timeoutMinutes = m?.timeoutMinutes,
                            backgroundSinceMs = m?.lastBackgroundMs ?: 0L,
                            launchable = e.packageName in launchable,
                            icon = loadIcon(pm, e.packageName)
                        )
                    }
                    list to usableSet
                }
                _ui.value = _ui.value.copy(
                    loading = false,
                    refreshing = false,
                    rows = rows,
                    usableLaunchablePackages = usableLaunchable,
                    shizukuReady = executor.isReady(),
                    globalTimeout = settings.globalTimeoutMinutes,
                    autoDisableNew = settings.autoDisableNewApps,
                    hiddenPackages = settings.hiddenPackages(),
                    backgroundAlertMinutes = settings.backgroundAlertMinutes,
                    backgroundAlertEnabled = settings.backgroundAlertEnabled
                )
            } catch (t: Throwable) {
                _ui.value = _ui.value.copy(loading = false, refreshing = false)
                toast("刷新失败：${t.message ?: "未知错误"}")
            }
        }
    }

    fun setQuery(q: String) {
        _ui.value = _ui.value.copy(query = q)
    }

    /** 分组筛选（单选，默认用户应用）。 */
    fun setGroupFilter(group: AppGroup) {
        _ui.value = _ui.value.copy(groupFilter = group)
    }

    private fun loadIcon(pm: PackageManager, pkg: String): Bitmap? = try {
        val ai = pm.getApplicationInfo(pkg, PackageManager.MATCH_DISABLED_COMPONENTS)
        val drawable: Drawable = pm.getApplicationIcon(ai)
        drawableToBitmap(drawable)
    } catch (t: Throwable) {
        null
    }

    private fun drawableToBitmap(drawable: Drawable): Bitmap {
        if (drawable is android.graphics.drawable.BitmapDrawable && drawable.bitmap != null) {
            return drawable.bitmap
        }
        val w = if (drawable.intrinsicWidth > 0) drawable.intrinsicWidth else 96
        val h = if (drawable.intrinsicHeight > 0) drawable.intrinsicHeight else 96
        val bitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        drawable.setBounds(0, 0, canvas.width, canvas.height)
        drawable.draw(canvas)
        return bitmap
    }

    /** 只替换指定 package 的那一行，其它行与图标保持原对象不变。 */
    private fun updateRow(packageName: String, transform: (AppRow) -> AppRow) {
        val current = _ui.value
        if (current.rows.none { it.packageName == packageName }) return
        _ui.value = current.copy(
            rows = current.rows.map { row ->
                if (row.packageName == packageName) transform(row) else row
            }
        )
    }

    /**
     * 命令退出码成功后再读取真实启用状态，避免「命令失败/未生效但界面与 DB 已标成禁用」。
     * 返回最终读到的真实状态；null 表示应用已不存在。
     */
    private suspend fun waitActualEnabled(pkg: String, expected: Boolean): Boolean? {
        var actual: Boolean? = null
        repeat(8) {
            actual = withContext(Dispatchers.IO) { AppInfoHelper.entryFor(context, pkg)?.enabled }
            if (actual == expected) return actual
            if (actual == null) return null
            delay(120L)
        }
        return actual
    }

    /** 处理后台服务/广播发来的单个 app 变更事件，只同步这一行。 */
    private suspend fun syncPackage(change: PackageChange) {
        val pkg = change.packageName
        val (managed, entry) = withContext(Dispatchers.IO) {
            dao.get(pkg) to AppInfoHelper.entryFor(context, pkg)
        }
        val exists = _ui.value.rows.any { it.packageName == pkg }

        if (entry == null) {
            if (exists) {
                if (managed == null) {
                    _ui.value = _ui.value.copy(
                        rows = _ui.value.rows.filterNot { it.packageName == pkg }
                    )
                } else {
                    updateRow(pkg) {
                        it.copy(
                            actualEnabled = change.actualEnabled ?: false,
                            managed = true,
                            timeoutMinutes = managed.timeoutMinutes
                        )
                    }
                }
            }
            return
        }

        // 始终以 PackageManager 真实状态为准，避免错误事件把 UI 改成与实际不符
        val actualEnabled = entry.enabled
        if (exists) {
            updateRow(pkg) {
                it.copy(
                    label = entry.label,
                    group = entry.group,
                    actualEnabled = actualEnabled,
                    managed = managed != null,
                    timeoutMinutes = managed?.timeoutMinutes
                )
            }
        } else if (managed != null) {
            // 新装 app 被自动选中并停用：只补这一行，不重扫整份列表
            val icon = withContext(Dispatchers.IO) {
                loadIcon(context.packageManager, pkg)
            }
            val (launchable, usable) = withContext(Dispatchers.IO) {
                AppInfoHelper.isLaunchable(context, pkg) to
                    AppInfoHelper.isUsableLaunchable(context, pkg)
            }
            val nextUsableSet = if (usable) {
                _ui.value.usableLaunchablePackages + pkg
            } else {
                _ui.value.usableLaunchablePackages - pkg
            }
            if (_ui.value.rows.none { it.packageName == pkg }) {
                val newRow = AppRow(
                    packageName = pkg,
                    label = entry.label,
                    group = entry.group,
                    actualEnabled = actualEnabled,
                    managed = true,
                    timeoutMinutes = managed.timeoutMinutes,
                    launchable = launchable,
                    icon = icon
                )
                val rows = (_ui.value.rows + newRow)
                    .sortedWith(compareBy(String.CASE_INSENSITIVE_ORDER) { it.label })
                _ui.value = _ui.value.copy(rows = rows, usableLaunchablePackages = nextUsableSet)
            } else {
                _ui.value = _ui.value.copy(usableLaunchablePackages = nextUsableSet)
            }
        }
    }

    /** 勾选/取消「已选」。只更新当前行；勾选时不改变 app 当前启用状态。 */
    fun toggleManaged(row: AppRow, enable: Boolean) {
        val pkg = row.packageName
        viewModelScope.launch {
            if (enable) {
                val actualEnabled = withContext(Dispatchers.IO) {
                    if (!AppInfoHelper.isDisableable(pkg, context)) {
                        null
                    } else {
                        AppInfoHelper.entryFor(context, pkg)?.enabled ?: row.actualEnabled
                    }
                }
                if (actualEnabled == null) {
                    toast("该系统应用不可选")
                    return@launch
                }
                withContext(Dispatchers.IO) {
                    settings.setAutoAddExcluded(pkg, false)
                    dao.insert(
                        ManagedApp(
                            packageName = pkg,
                            label = row.label,
                            enabledNow = actualEnabled
                        )
                    )
                }
                updateRow(pkg) {
                    it.copy(
                        actualEnabled = actualEnabled,
                        managed = true,
                        timeoutMinutes = null,
                        backgroundSinceMs = 0L
                    )
                }
            } else {
                // 从已选名单移除前先确保应用处于启用状态：若已禁用先启用，失败/未生效则不执行移出
                val actualEnabled = withContext(Dispatchers.IO) {
                    AppInfoHelper.entryFor(context, pkg)?.enabled
                }
                if (actualEnabled == false) {
                    if (!ensureShizuku()) return@launch
                    val result = executor.enableApp(pkg)
                    if (result.isFailure) {
                        toast("启用失败：${result.exceptionOrNull()?.message ?: "未知错误"}")
                        return@launch
                    }
                    val verified = waitActualEnabled(pkg, true)
                    if (verified != true) {
                        updateRow(pkg) { it.copy(actualEnabled = verified ?: false) }
                        toast("启用未生效：${row.label}")
                        return@launch
                    }
                }
                withContext(Dispatchers.IO) { dao.delete(pkg) }
                updateRow(pkg) {
                    it.copy(
                        actualEnabled = true,
                        managed = false,
                        timeoutMinutes = null,
                        backgroundSinceMs = 0L
                    )
                }
                if (actualEnabled == false) toast("已启用并移出 ${row.label}")
            }
        }
    }

    /**
     * 点击图标：读取 PackageManager 的实时状态，不信任列表里可能过期的值。
     * 若实际已停用则启用（保留在已选名单）；若实际已启用则只提示并修正列表。
     */
    fun onIconClick(row: AppRow) {
        val pkg = row.packageName
        viewModelScope.launch {
            val actualEnabled = withContext(Dispatchers.IO) {
                AppInfoHelper.entryFor(context, pkg)?.enabled
            }
            if (actualEnabled == null) {
                toast("应用不存在或已卸载")
                syncPackage(PackageChange(pkg, false))
                return@launch
            }

            if (actualEnabled) {
                updateRow(pkg) { it.copy(actualEnabled = true) }
                val m = withContext(Dispatchers.IO) { dao.get(pkg) }
                if (m != null && !m.enabledNow) {
                    withContext(Dispatchers.IO) {
                        dao.setEnabled(pkg, true)
                        dao.setBackgroundTime(pkg, 0L)
                        dao.setInRecents(pkg, false)
                    }
                }
                toast("应用已处于启用状态")
                return@launch
            }

            // 先修正行状态；即使随后 Shizuku 不可用，列表也不会继续显示错误的“已启用”
            updateRow(pkg) { it.copy(actualEnabled = false) }

            if (!ensureShizuku()) return@launch
            val result = executor.enableApp(pkg)
            if (result.isSuccess) {
                val verified = waitActualEnabled(pkg, true)
                if (verified != true) {
                    updateRow(pkg) { it.copy(actualEnabled = verified ?: false) }
                    toast("启用未生效：${row.label}")
                    return@launch
                }
                val m = withContext(Dispatchers.IO) { dao.get(pkg) }
                if (m != null) {
                    withContext(Dispatchers.IO) {
                        dao.setEnabled(pkg, true)
                        dao.setBackgroundTime(pkg, 0L)
                        dao.setInRecents(pkg, false)
                    }
                }
                updateRow(pkg) {
                    it.copy(
                        actualEnabled = true,
                        managed = m != null,
                        timeoutMinutes = m?.timeoutMinutes ?: it.timeoutMinutes,
                        backgroundSinceMs = 0L
                    )
                }
                toast("已启用 ${row.label}")
            } else {
                toast("启用失败：${result.exceptionOrNull()?.message ?: "未知错误"}")
            }
        }
    }

    /**
     * 打开应用前的准备：实时读取真实启用状态，已禁用则先启用并同步名单状态。
     * 返回 true=刚刚从禁用启用；false=本来就已启用；null=已提示错误并中止。
     */
    private suspend fun ensureEnabledForOpen(row: AppRow): Boolean? {
        val pkg = row.packageName
        val actualEnabled = withContext(Dispatchers.IO) {
            AppInfoHelper.entryFor(context, pkg)?.enabled
        }
        if (actualEnabled == null) {
            toast("应用不存在或已卸载")
            syncPackage(PackageChange(pkg, false))
            return null
        }

        if (!actualEnabled) {
            // 先修正行状态；即使随后 Shizuku 不可用，列表也不会继续显示错误的“已启用”
            updateRow(pkg) { it.copy(actualEnabled = false) }
            if (!ensureShizuku()) return null
            val result = executor.enableApp(pkg)
            if (result.isFailure) {
                toast("启用失败：${result.exceptionOrNull()?.message ?: "未知错误"}")
                return null
            }
            val verified = waitActualEnabled(pkg, true)
            if (verified != true) {
                updateRow(pkg) { it.copy(actualEnabled = verified ?: false) }
                toast("启用未生效：${row.label}")
                return null
            }
            val m = withContext(Dispatchers.IO) { dao.get(pkg) }
            if (m != null) {
                withContext(Dispatchers.IO) {
                    dao.setEnabled(pkg, true)
                    dao.setBackgroundTime(pkg, 0L)
                    dao.setInRecents(pkg, false)
                }
            }
            updateRow(pkg) {
                it.copy(
                    actualEnabled = true,
                    managed = m != null,
                    timeoutMinutes = m?.timeoutMinutes ?: it.timeoutMinutes,
                    backgroundSinceMs = 0L
                )
            }
            return true
        }

        updateRow(pkg) { it.copy(actualEnabled = true, backgroundSinceMs = 0L) }
        val m = withContext(Dispatchers.IO) { dao.get(pkg) }
        if (m != null && !m.enabledNow) {
            withContext(Dispatchers.IO) {
                dao.setEnabled(pkg, true)
                dao.setBackgroundTime(pkg, 0L)
                dao.setInRecents(pkg, false)
            }
        }
        return false
    }

    /**
     * 点击已接管/已选名单中的应用：已禁用则先启用，再跳转到该应用；已启用则直接跳转。
     * 应用仍保留在已选名单中继续管控。
     */
    fun openApp(row: AppRow) {
        viewModelScope.launch {
            val justEnabled = ensureEnabledForOpen(row) ?: return@launch
            val launched = launchApp(row.packageName, waitForEnable = justEnabled)
            if (!launched) {
                toast("无法打开 ${row.label}：未找到可启动的界面")
            }
        }
    }

    /** 启动目标应用的启动页；刚启用后系统包状态有短暂延迟，轮询等待其可启动。 */
    private suspend fun launchApp(pkg: String, waitForEnable: Boolean): Boolean =
        withContext(Dispatchers.IO) {
            val pm = context.packageManager
            val attempts = if (waitForEnable) 30 else 1
            for (i in 0 until attempts) {
                val intent = pm.getLaunchIntentForPackage(pkg)
                if (intent != null) {
                    intent.addFlags(
                        Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED
                    )
                    try {
                        context.startActivity(intent)
                        return@withContext true
                    } catch (_: Throwable) {
                        // 系统尚未完成启用，稍后重试
                    }
                }
                if (i < attempts - 1) Thread.sleep(100)
            }
            false
        }

    /** 从已选名单移除，并标记为不再自动加入（新装/非用户启动都不会再自动添加）；若已禁用会先启用。 */
    fun removeFromManagedAndExclude(row: AppRow) {
        val pkg = row.packageName
        viewModelScope.launch {
            val actualEnabled = withContext(Dispatchers.IO) {
                AppInfoHelper.entryFor(context, pkg)?.enabled
            }
            if (actualEnabled == null) {
                toast("应用不存在或已卸载")
                syncPackage(PackageChange(pkg, false))
                return@launch
            }
            if (!actualEnabled) {
                updateRow(pkg) { it.copy(actualEnabled = false) }
                if (!ensureShizuku()) return@launch
                val result = executor.enableApp(pkg)
                if (result.isFailure) {
                    toast("启用失败：${result.exceptionOrNull()?.message ?: "未知错误"}")
                    return@launch
                }
                val verified = waitActualEnabled(pkg, true)
                if (verified != true) {
                    updateRow(pkg) { it.copy(actualEnabled = verified ?: false) }
                    toast("启用未生效：${row.label}")
                    return@launch
                }
            }
            withContext(Dispatchers.IO) {
                dao.delete(pkg)
                settings.setAutoAddExcluded(pkg, true)
            }
            updateRow(pkg) {
                it.copy(
                    actualEnabled = true,
                    managed = false,
                    timeoutMinutes = null,
                    backgroundSinceMs = 0L
                )
            }
            toast("已启用并移除 ${row.label}，不再自动加入")
        }
    }

    /**
     * 「全部应用」页手动启用/停用单个应用，不加入、不移出已选名单。
     * 已选名单中的应用被手动停用/启用时同步数据库状态，避免监控误判。
     */
    fun setEnabledManually(row: AppRow, enable: Boolean) {
        val pkg = row.packageName
        viewModelScope.launch {
            val actualEnabled = withContext(Dispatchers.IO) {
                AppInfoHelper.entryFor(context, pkg)?.enabled
            }
            if (actualEnabled == null) {
                toast("应用不存在或已卸载")
                syncPackage(PackageChange(pkg, false))
                return@launch
            }
            if (actualEnabled == enable) {
                updateRow(pkg) { it.copy(actualEnabled = actualEnabled) }
                toast("${row.label} 已处于${if (enable) "启用" else "禁用"}状态")
                return@launch
            }
            if (!enable && !AppInfoHelper.isDisableable(pkg, context)) {
                toast("该系统应用不可手动停用")
                return@launch
            }
            if (!ensureShizuku()) return@launch
            val result = if (enable) executor.enableApp(pkg) else executor.disableApp(pkg)
            if (result.isSuccess) {
                val verified = waitActualEnabled(pkg, enable)
                if (verified != enable) {
                    updateRow(pkg) { it.copy(actualEnabled = verified ?: actualEnabled) }
                    toast("${if (enable) "启用" else "停用"}未生效：${row.label}")
                    return@launch
                }
                val m = withContext(Dispatchers.IO) { dao.get(pkg) }
                if (m != null) {
                    withContext(Dispatchers.IO) {
                        dao.setEnabled(pkg, enable)
                        dao.setBackgroundTime(pkg, 0L)
                        if (!enable) dao.setInRecents(pkg, false)
                    }
                }
                updateRow(pkg) {
                    it.copy(
                        actualEnabled = enable,
                        backgroundSinceMs = if (enable) it.backgroundSinceMs else 0L
                    )
                }
                toast("${row.label} 已${if (enable) "启用" else "停用"}")
            } else {
                toast(
                    "${if (enable) "启用" else "停用"}失败：" +
                        (result.exceptionOrNull()?.message ?: "未知错误")
                )
            }
        }
    }

    /** 「已选名单」里手动立即禁用：调用 Shizuku 停用该应用并同步当前行状态。 */
    fun disableApp(row: AppRow) {
        val pkg = row.packageName
        viewModelScope.launch {
            val actualEnabled = withContext(Dispatchers.IO) {
                AppInfoHelper.entryFor(context, pkg)?.enabled
            }
            if (actualEnabled == null) {
                toast("应用不存在或已卸载")
                syncPackage(PackageChange(pkg, false))
                return@launch
            }
            if (!actualEnabled) {
                updateRow(pkg) { it.copy(actualEnabled = false, backgroundSinceMs = 0L) }
                toast("${row.label} 已处于禁用状态")
                return@launch
            }

            if (!ensureShizuku()) return@launch
            val result = executor.disableApp(pkg)
            if (result.isSuccess) {
                val verified = waitActualEnabled(pkg, false)
                if (verified != false) {
                    updateRow(pkg) { it.copy(actualEnabled = verified ?: true) }
                    toast("停用未生效：${row.label}")
                    return@launch
                }
                withContext(Dispatchers.IO) {
                    dao.setEnabled(pkg, false)
                    dao.setBackgroundTime(pkg, 0L)
                    dao.setInRecents(pkg, false)
                }
                updateRow(pkg) { it.copy(actualEnabled = false, backgroundSinceMs = 0L) }
                toast("已禁用 ${row.label}")
            } else {
                toast("禁用失败：${result.exceptionOrNull()?.message ?: "未知错误"}")
            }
        }
    }

    /** 隐藏/取消隐藏应用：隐藏后不在「所有应用 / 全部应用」列表内显示，可在设置→隐藏的app中恢复。 */
    fun setHidden(row: AppRow, hidden: Boolean) {
        val pkg = row.packageName
        viewModelScope.launch {
            val updated = withContext(Dispatchers.IO) {
                settings.setHidden(pkg, hidden)
                settings.hiddenPackages()
            }
            _ui.value = _ui.value.copy(hiddenPackages = updated)
            toast(if (hidden) "已隐藏 ${row.label}" else "已取消隐藏 ${row.label}")
        }
    }

    fun setTimeout(row: AppRow, minutes: Int?) {
        val pkg = row.packageName
        viewModelScope.launch {
            withContext(Dispatchers.IO) { dao.setTimeout(pkg, minutes) }
            updateRow(pkg) { rowItem ->
                if (rowItem.managed) rowItem.copy(timeoutMinutes = minutes) else rowItem
            }
        }
    }

    fun setGlobalTimeout(minutes: Int) {
        settings.globalTimeoutMinutes = minutes
        _ui.value = _ui.value.copy(globalTimeout = settings.globalTimeoutMinutes)
    }

    /** 手动刷新「正在运行」列表（只更新列表，不重复发提醒通知）。 */
    fun refreshRunning() {
        if (_ui.value.runningRefreshing) return
        viewModelScope.launch {
            _ui.value = _ui.value.copy(runningRefreshing = true)
            val list = withContext(Dispatchers.IO) {
                runCatching { RunningAppWatcher.scan(context, notify = false) }
                    .getOrElse { RunningAppWatcher.snapshot }
            }
            _ui.value = _ui.value.copy(
                running = list,
                runningRefreshing = false,
                runningUpdatedAtMs = RunningAppWatcher.updatedAtMs,
                runningError = RunningAppWatcher.lastError.ifBlank { null }
            )
        }
    }

    fun setBackgroundAlertMinutes(minutes: Int) {
        settings.backgroundAlertMinutes = minutes
        _ui.value = _ui.value.copy(backgroundAlertMinutes = settings.backgroundAlertMinutes)
    }

    fun setBackgroundAlertEnabled(enabled: Boolean) {
        settings.backgroundAlertEnabled = enabled
        _ui.value = _ui.value.copy(backgroundAlertEnabled = settings.backgroundAlertEnabled)
    }

    fun setAutoDisableNew(enabled: Boolean) {
        settings.autoDisableNewApps = enabled
        _ui.value = _ui.value.copy(autoDisableNew = settings.autoDisableNewApps)
    }

    fun requestShizukuPermission() {
        if (!Shizuku.pingBinder()) {
            toast("未检测到 Shizuku，请先安装并启动 Shizuku")
            return
        }
        if (Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED) {
            viewModelScope.launch { connectShizuku() }
        } else {
            Shizuku.requestPermission(1001)
        }
    }

    fun onShizukuResult(granted: Boolean) {
        if (granted) {
            viewModelScope.launch { connectShizuku() }
        } else {
            toast("Shizuku 授权被拒绝")
        }
    }

    /** Shizuku 服务进程连上后立即尝试绑定，无需用户再点一次。 */
    fun onBinderReceived() {
        viewModelScope.launch {
            if (!executor.isReady()) connectShizuku()
        }
    }

    /** Shizuku 服务断开，状态条变红。 */
    fun onBinderDead() {
        _ui.value = _ui.value.copy(shizukuReady = false)
    }

    private suspend fun connectShizuku(): Boolean {
        val ok = executor.bind()
        if (ok) {
            _ui.value = _ui.value.copy(shizukuReady = true)
            toast("Shizuku 已连接")
            com.appguard.app.engine.MonitorService.start(context)
        } else {
            // 显示具体失败原因，而不是笼统的"连接失败"
            toast("Shizuku 连接失败：${executor.lastError.ifBlank { "未知原因" }}")
        }
        return ok
    }

    /** 供设置页诊断面板读取的近期连接日志。 */
    fun connectionLogs(): List<String> = executor.recentLogs()

    private suspend fun ensureShizuku(): Boolean {
        if (executor.isReady()) return true
        return connectShizuku()
    }

    private fun toast(msg: String) {
        _ui.value = _ui.value.copy(message = msg)
    }

    fun consumeMessage() {
        _ui.value = _ui.value.copy(message = null)
    }

    @Suppress("UNCHECKED_CAST")
    class Factory(private val context: Context) : ViewModelProvider.Factory {
        override fun <T : androidx.lifecycle.ViewModel> create(modelClass: Class<T>): T {
            return MainViewModel(context) as T
        }
    }
}
