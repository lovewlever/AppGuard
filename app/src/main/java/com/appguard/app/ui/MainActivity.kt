package com.appguard.app.ui

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.*
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.ColorMatrix
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.painter.BitmapPainter
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import coil3.compose.AsyncImage
import com.appguard.app.engine.MonitorService
import com.appguard.app.engine.RunningApp
import com.appguard.app.ui.theme.AppGuardTheme
import com.appguard.app.util.AppGroup
import com.appguard.app.util.Notifications
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.Locale

class MainActivity : ComponentActivity() {

    private val requestPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            // 拿到本地网络权限后立即开始无线调试搜索（守护进程已在线时会直接收工）
            com.appguard.app.engine.WirelessAdbService.start(this)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // 系统栏外观跟随系统浅色/深色模式自动切换（默认行为，不再强制白色状态栏文字）
        enableEdgeToEdge()
        com.appguard.app.AppGuardApp.init(this)
        Notifications.ensureChannels(this)
        requestNotificationPermissionIfNeeded()
        requestLocalNetworkPermissionIfNeeded()

        setContent {
            AppGuardTheme() {
                Surface(color = MaterialTheme.colorScheme.background) {
                    AppGuardRoot(
                        openShizukuGuide = intent?.getBooleanExtra("open_shizuku_guide", false) ?: false
                    )
                }
            }
        }

        // 首次进入 app 若已配对且守护进程未连接，先尝试通过无线调试连接并启动守护进程
        if (com.appguard.app.engine.adb.AdbKey.isPaired(this) &&
            !com.appguard.app.engine.ExecutorClient.get(this).isReady()
        ) {
            com.appguard.app.engine.WirelessAdbService.start(this)
        }

        // 启动监控服务
        MonitorService.start(this)
    }

    private fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED
            ) {
                requestPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
    }

    /** Android 17+：前台直接申请本地网络权限，否则 NsdManager 会被系统选择器拦截。 */
    private fun requestLocalNetworkPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT >= 37 &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_LOCAL_NETWORK)
            != PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissionLauncher.launch(Manifest.permission.ACCESS_LOCAL_NETWORK)
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ManageScreen(
    vm: MainViewModel,
    showSettingsOnStart: Boolean,
    onSettingsShown: () -> Unit,
    onBack: () -> Unit
) {
    val state by vm.ui.collectAsState()
    var showSettings by remember { mutableStateOf(false) }
    val pagerState = rememberPagerState(pageCount = { 3 })
    val scope = rememberCoroutineScope()
    val allListState = rememberLazyListState()
    val selectedListState = rememberLazyListState()
    val runningListState = rememberLazyListState()

    // 已选名单每秒刷新一次当前时间，用于实时显示后台禁用倒计时
    var nowMs by remember { mutableLongStateOf(System.currentTimeMillis()) }
    val onSelectedPage = pagerState.currentPage == 1
    LaunchedEffect(onSelectedPage) {
        if (onSelectedPage) {
            while (true) {
                nowMs = System.currentTimeMillis()
                delay(1000L)
            }
        }
    }

    // 切到「正在运行」页时立即读取一次进程状态
    val onRunningPage = pagerState.currentPage == 2
    LaunchedEffect(onRunningPage) {
        if (onRunningPage) vm.refreshRunning()
    }

    LaunchedEffect(showSettingsOnStart) {
        if (showSettingsOnStart) {
            showSettings = true
            onSettingsShown()
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("AppGuard · 应用管控") },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.Filled.ArrowBack, contentDescription = "返回")
                    }
                },
                actions = {
                    IconButton(onClick = { showSettings = true }) {
                        Icon(Icons.Filled.Settings, contentDescription = "设置")
                    }
                }
            )
        }
    ) { padding ->
        Column(Modifier.padding(padding).fillMaxSize()) {
            // 状态条
            StatusBanner(
                shizukuReady = state.shizukuReady,
                onConnect = { vm.connectNow() }
            )

            TabRow(selectedTabIndex = pagerState.currentPage) {
                Tab(
                    selected = pagerState.currentPage == 0,
                    onClick = { scope.launch { pagerState.animateScrollToPage(0) } },
                    text = { Text("全部应用") }
                )
                Tab(
                    selected = pagerState.currentPage == 1,
                    onClick = { scope.launch { pagerState.animateScrollToPage(1) } },
                    text = { Text("接管名单") }
                )
                Tab(
                    selected = pagerState.currentPage == 2,
                    onClick = { scope.launch { pagerState.animateScrollToPage(2) } },
                    text = { Text("正在运行") }
                )
            }

            if (pagerState.currentPage != 2) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState())
                        .padding(horizontal = 12.dp, vertical = 4.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    listOf(AppGroup.USER, AppGroup.SYSTEM, AppGroup.FRAMEWORK).forEach { group ->
                        FilterChip(
                            selected = state.groupFilter == group,
                            onClick = { vm.setGroupFilter(group) },
                            label = { Text(group.label) }
                        )
                    }
                }
            }

            if (state.loading) {
                Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                    CircularProgressIndicator()
                }
            } else {
                HorizontalPager(
                    state = pagerState,
                    modifier = Modifier.weight(1f).fillMaxWidth(),
                    key = { it }
                ) { page ->
                    if (page == 2) {
                        RunningAppsPage(
                            apps = state.running,
                            refreshing = state.runningRefreshing,
                            error = state.runningError,
                            updatedAtMs = state.runningUpdatedAtMs,
                            rows = state.rows,
                            listState = runningListState,
                            onRefresh = { vm.refreshRunning() },
                            onAddManaged = { row -> vm.toggleManaged(row, true) }
                        )
                        return@HorizontalPager
                    }
                    val isSelectedPage = page == 1
                    val rows = state.rows.filter { row ->
                        val passTab = !isSelectedPage || row.managed
                        // 「全部应用」只展示有桌面 LAUNCHER 入口的已安装应用；「已选名单」仍显示全部已选
                        val passLaunch = isSelectedPage || row.launchable
                        val passHidden = isSelectedPage || row.packageName !in state.hiddenPackages
                        val passGroup = row.group == state.groupFilter
                        val q = state.query.trim()
                        val passQuery = q.isEmpty() ||
                            row.label.contains(q, ignoreCase = true) ||
                            row.packageName.contains(q, ignoreCase = true)
                        passTab && passLaunch && passHidden && passGroup && passQuery
                    }
                    val grouped = listOf(AppGroup.USER, AppGroup.SYSTEM, AppGroup.FRAMEWORK)
                        .mapNotNull { group ->
                            val groupRows = rows.filter { it.group == group }
                            if (groupRows.isEmpty()) null else group to groupRows
                        }
                    PullToRefreshBox(
                        isRefreshing = state.refreshing,
                        onRefresh = { vm.pullRefresh() },
                        modifier = Modifier.fillMaxSize()
                    ) {
                        LazyColumn(
                            modifier = Modifier.fillMaxSize(),
                            state = if (isSelectedPage) selectedListState else allListState
                        ) {
                            grouped.forEach { (group, groupRows) ->
                                item(key = "header_${group.name}") {
                                    GroupHeader(group = group, count = groupRows.size)
                                }
                                items(groupRows, key = { it.packageName }, contentType = { "app_package" }) { row ->
                                    val openAction = { vm.openApp(row) }
                                    AppRowItem(
                                        row = row,
                                        onToggleManaged = { vm.toggleManaged(row, it) },
                                        // 已选名单页点击 = 启用(如已禁用)并打开应用；全部应用页保留原“仅启用”行为
                                        onIconClick = if (isSelectedPage) openAction else ({ vm.onIconClick(row) }),
                                        onLabelClick = if (isSelectedPage) openAction else null,
                                        clickOpensApp = isSelectedPage,
                                        showDisableButton = isSelectedPage,
                                        onDisableClick = { vm.disableApp(row) },
                                        onRemoveForever = { vm.removeFromManagedAndExclude(row) },
                                        showManualToggle = !isSelectedPage,
                                        onManualToggle = { enable -> vm.setEnabledManually(row, enable) },
                                        onTimeout = { vm.setTimeout(row, it) },
                                        nowMs = nowMs,
                                        globalTimeoutMinutes = state.globalTimeout
                                    )
                                    HorizontalDivider()
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    if (showSettings) {
        SettingsSheet(
            globalTimeout = state.globalTimeout,
            autoDisableNew = state.autoDisableNew,
            shizukuReady = state.shizukuReady,
            logs = vm.connectionLogs(),
            backgroundAlertMinutes = state.backgroundAlertMinutes,
            backgroundAlertEnabled = state.backgroundAlertEnabled,
            onGlobalTimeout = { vm.setGlobalTimeout(it) },
            onAutoDisableNew = { vm.setAutoDisableNew(it) },
            onBackgroundAlertMinutes = { vm.setBackgroundAlertMinutes(it) },
            onBackgroundAlertEnabled = { vm.setBackgroundAlertEnabled(it) },
            onConnect = { vm.connectNow() },
            onShowLauncher = { vm.daemonLauncherCommand() },
            onDismiss = { showSettings = false }
        )
    }
}

@Composable
fun StatusBanner(shizukuReady: Boolean, onConnect: () -> Unit) {
    val container = if (shizukuReady)
        MaterialTheme.colorScheme.primaryContainer
    else MaterialTheme.colorScheme.errorContainer
    val content = if (shizukuReady)
        MaterialTheme.colorScheme.onPrimaryContainer
    else MaterialTheme.colorScheme.onErrorContainer
    Surface(color = container, contentColor = content, modifier = Modifier.fillMaxWidth()) {
        Row(
            Modifier.padding(12.dp).clickable(enabled = !shizukuReady) { onConnect() },
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                if (shizukuReady) "● 守护进程已连接，监控运行中"
                else "● 守护进程未连接 · 点击重试（已停用应用无法打开）",
                style = MaterialTheme.typography.bodyMedium
            )
        }
    }
}

@Composable
fun GroupHeader(group: AppGroup, count: Int) {
    Surface(
        color = MaterialTheme.colorScheme.secondaryContainer,
        contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
        modifier = Modifier.fillMaxWidth()
    ) {
        Text(
            text = "${group.label}（$count）",
            style = MaterialTheme.typography.titleSmall,
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp)
        )
    }
}

@Composable
fun AppIcon(
    row: AppRow,
    size: Dp,
    modifier: Modifier = Modifier,
    clickOpensApp: Boolean = false,
    onClick: (() -> Unit)? = null
) {
    val enabled = row.actualEnabled
    val disabledFilter = remember {
        ColorFilter.colorMatrix(ColorMatrix().apply { setToSaturation(0f) })
    }
    val iconModifier = modifier
        .size(size)
        .alpha(if (enabled) 1f else 0.45f)
        .then(if (onClick != null) Modifier.clickable { onClick() } else Modifier)
    if (row.icon != null) {
        AsyncImage(
            model = row.icon,
            contentDescription = when {
                clickOpensApp && enabled -> "已启用，点击打开"
                clickOpensApp && !enabled -> "已禁用，点击启用并打开"
                enabled -> "已启用，点击启用"
                else -> "已禁用，点击启用"
            },
            modifier = iconModifier,
            colorFilter = if (enabled) null else disabledFilter
        )
    } else {
        Surface(
            modifier = iconModifier,
            color = if (enabled) MaterialTheme.colorScheme.surfaceVariant
            else MaterialTheme.colorScheme.outlineVariant
        ) { }
    }
}

@Composable
fun AppRowItem(
    row: AppRow,
    onToggleManaged: (Boolean) -> Unit,
    onIconClick: () -> Unit,
    onTimeout: (Int?) -> Unit,
    onLabelClick: (() -> Unit)? = null,
    clickOpensApp: Boolean = false,
    showDisableButton: Boolean = false,
    onDisableClick: () -> Unit = {},
    onRemoveForever: () -> Unit = {},
    showManualToggle: Boolean = false,
    onManualToggle: (Boolean) -> Unit = {},
    nowMs: Long = 0L,
    globalTimeoutMinutes: Int = 5
) {
    var showTimeoutDialog by remember { mutableStateOf(false) }
    var menuExpanded by remember { mutableStateOf(false) }
    val enabled = row.actualEnabled
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        AppIcon(
            row = row,
            size = 40.dp,
            clickOpensApp = clickOpensApp,
            onClick = onIconClick
        )
        Spacer(Modifier.width(12.dp))
        Column(
            Modifier
                .weight(1f)
                .then(
                    if (onLabelClick != null) Modifier.clickable(onClick = onLabelClick)
                    else Modifier
                )
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    row.label,
                    style = MaterialTheme.typography.bodyLarge,
                    color = if (enabled) MaterialTheme.colorScheme.onSurface
                    else MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false)
                )
            }
            Spacer(Modifier.height(2.dp))
            Text(
                "${row.packageName}\n${row.group.label}" +
                    (if (row.managed) "\n${row.timeoutMinutes?.let { "$it 分钟" } ?: "全局"}" else "\n"),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            if (showDisableButton && row.managed) {
                val countdown = countdownText(row, nowMs, globalTimeoutMinutes)
                if (countdown != null) {
                    Spacer(Modifier.height(4.dp))
                    Text(
                        text = countdown,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.primary
                    )
                }
            }
        }
        if (showDisableButton) {
            // 已选名单页：Switch 下方放操作按钮，超时设置和立即禁用收进二级菜单
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Switch(checked = row.managed, onCheckedChange = onToggleManaged)
                if (row.managed) {
                    Box {
                        IconButton(
                            onClick = { menuExpanded = true },
                            modifier = Modifier.size(36.dp)
                        ) {
                            Icon(
                                Icons.Filled.MoreVert,
                                contentDescription = "更多操作",
                                tint = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        DropdownMenu(
                            expanded = menuExpanded,
                            onDismissRequest = { menuExpanded = false }
                        ) {
                            DropdownMenuItem(
                                text = { Text("超时设置") },
                                onClick = {
                                    menuExpanded = false
                                    showTimeoutDialog = true
                                }
                            )
                            DropdownMenuItem(
                                text = { Text("立即禁用") },
                                enabled = enabled,
                                onClick = {
                                    menuExpanded = false
                                    onDisableClick()
                                }
                            )
                            DropdownMenuItem(
                                text = { Text("移除且不再自动添加") },
                                onClick = {
                                    menuExpanded = false
                                    onRemoveForever()
                                }
                            )
                        }
                    }
                }
            }
        } else {
            if (row.managed) {
                TextButton(onClick = { showTimeoutDialog = true }) { Text("超时设置") }
            }
            if (showManualToggle) {
                // 全部应用页：不加入名单也可手动启用/停用
                TextButton(onClick = { onManualToggle(!enabled) }) {
                    Text(if (enabled) "停用" else "启用")
                }
            }
            Switch(checked = row.managed, onCheckedChange = onToggleManaged)
        }
    }
    if (showTimeoutDialog) {
        TimeoutDialog(
            current = row.timeoutMinutes,
            onConfirm = { onTimeout(it); showTimeoutDialog = false },
            onDismiss = { showTimeoutDialog = false }
        )
    }
}

/**
 * 已选名单里的后台禁用倒计时，只返回「分:秒」数字。
 * 只有 app 已启用且正在后台计时时才显示；前台不计时、未开始计时或已禁用时返回 null 不显示。
 */
private fun countdownText(row: AppRow, nowMs: Long, globalTimeoutMinutes: Int): String? {
    if (!row.actualEnabled || row.backgroundSinceMs <= 0L) return null
    val limitMs = (row.timeoutMinutes ?: globalTimeoutMinutes) * 60_000L
    val remainMs = row.backgroundSinceMs + limitMs - nowMs
    if (remainMs <= 0L) return "00:00"
    val totalSec = (remainMs + 999L) / 1000L
    return String.format(Locale.US, "%02d:%02d", totalSec / 60, totalSec % 60)
}

@Composable
fun TimeoutDialog(current: Int?, onConfirm: (Int?) -> Unit, onDismiss: () -> Unit) {
    var text by remember { mutableStateOf(current?.toString() ?: "") }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("后台超时（分钟）") },
        text = {
            Column {
                Text("留空则使用全局设置", style = MaterialTheme.typography.bodySmall)
                Spacer(Modifier.height(8.dp))
                OutlinedTextField(
                    value = text,
                    onValueChange = { text = it.filter { c -> c.isDigit() } },
                    singleLine = true,
                    label = { Text("分钟数") }
                )
            }
        },
        confirmButton = {
            TextButton(onClick = {
                onConfirm(if (text.isBlank()) null else text.toIntOrNull()?.coerceIn(1, 1440))
            }) { Text("确定") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } }
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsSheet(
    globalTimeout: Int,
    autoDisableNew: Boolean,
    shizukuReady: Boolean,
    logs: List<String>,
    backgroundAlertMinutes: Int,
    backgroundAlertEnabled: Boolean,
    onGlobalTimeout: (Int) -> Unit,
    onAutoDisableNew: (Boolean) -> Unit,
    onBackgroundAlertMinutes: (Int) -> Unit,
    onBackgroundAlertEnabled: (Boolean) -> Unit,
    onConnect: () -> Unit,
    onShowLauncher: () -> String,
    onDismiss: () -> Unit
) {
    var timeoutText by remember { mutableStateOf(globalTimeout.toString()) }
    var alertText by remember { mutableStateOf(backgroundAlertMinutes.toString()) }
    var showLauncher by remember { mutableStateOf(false) }
    val launcherCmd = remember(showLauncher) { if (showLauncher) onShowLauncher() else "" }
    val context = androidx.compose.ui.platform.LocalContext.current
    ModalBottomSheet(onDismissRequest = onDismiss) {
        Column(
            Modifier
                .padding(16.dp)
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
        ) {
            Text("设置", style = MaterialTheme.typography.titleLarge)
            Spacer(Modifier.height(16.dp))
            OutlinedTextField(
                value = timeoutText,
                onValueChange = { timeoutText = it.filter { c -> c.isDigit() } },
                label = { Text("全局后台超时（分钟）") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth()
            )
            Button(onClick = {
                timeoutText.toIntOrNull()?.coerceIn(1, 1440)?.let { onGlobalTimeout(it) }
            }) { Text("保存超时") }
            Spacer(Modifier.height(8.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("新装 app 自动选中并停用", Modifier.weight(1f))
                Switch(checked = autoDisableNew, onCheckedChange = onAutoDisableNew)
            }
            Spacer(Modifier.height(8.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("后台非法唤醒运行时长（不自动加入名单）", Modifier.weight(1f))
                Switch(checked = backgroundAlertEnabled, onCheckedChange = onBackgroundAlertEnabled)
            }
            OutlinedTextField(
                value = alertText,
                onValueChange = { alertText = it.filter { c -> c.isDigit() } },
                label = { Text("运行时长（分钟）") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth()
            )
            Button(onClick = {
                alertText.toIntOrNull()?.coerceIn(1, 1440)?.let { onBackgroundAlertMinutes(it) }
            }) { Text("保存运行时长") }
            Spacer(Modifier.height(8.dp))
            Button(
                onClick = onConnect,
                enabled = !shizukuReady,
                modifier = Modifier.fillMaxWidth()
            ) { Text(if (shizukuReady) "守护进程已连接" else "连接守护进程") }
            Spacer(Modifier.height(8.dp))
            Button(
                onClick = { showLauncher = !showLauncher },
                modifier = Modifier.fillMaxWidth()
            ) { Text(if (showLauncher) "收起 adb 启动命令" else "显示 adb 启动命令") }
            if (showLauncher) {
                Spacer(Modifier.height(8.dp))
                Text(
                    text = "开机后需通过无线 adb 执行以下命令启动带鉴权的守护进程：\n\n$launcherCmd",
                    style = MaterialTheme.typography.bodySmall,
                    fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace
                )
                Spacer(Modifier.height(8.dp))
                OutlinedButton(
                    onClick = {
                        val cm = context.getSystemService(android.content.ClipboardManager::class.java)
                        cm?.setPrimaryClip(
                            android.content.ClipData.newPlainText("appguardd adb command", launcherCmd)
                        )
                        android.widget.Toast.makeText(context, "已复制 adb 启动命令", android.widget.Toast.LENGTH_SHORT).show()
                    },
                    modifier = Modifier.fillMaxWidth()
                ) { Text("复制命令") }
            }
            Spacer(Modifier.height(8.dp))
            DiagnosticPanel(logs = logs)
            Spacer(Modifier.height(24.dp))
        }
    }
}

/** 连接诊断面板：把 ExecutorClient 记录的关键步骤直接显示在手机上，便于排查。 */
@Composable
fun DiagnosticPanel(logs: List<String>) {
    var expanded by remember { mutableStateOf(false) }
    Column(Modifier.fillMaxWidth()) {
        TextButton(onClick = { expanded = !expanded }) {
            Text(if (expanded) "▼ 隐藏连接诊断" else "▶ 查看连接诊断（${logs.size} 条）")
        }
        if (expanded) {
            val shown = logs.takeLast(25)
            Column(
                Modifier
                    .fillMaxWidth()
                    .heightIn(max = 260.dp)
                    .verticalScroll(rememberScrollState())
                    .background(MaterialTheme.colorScheme.surfaceVariant, androidx.compose.foundation.shape.RoundedCornerShape(8.dp))
                    .padding(8.dp)
            ) {
                if (shown.isEmpty()) {
                    Text("暂无日志，点一次「连接守护进程」后查看", style = MaterialTheme.typography.bodySmall)
                } else {
                    shown.forEach { line ->
                        Text(line, style = MaterialTheme.typography.bodySmall, fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace)
                    }
                }
            }
        }
    }
}

/** 「正在运行」页：展示每个应用的状态（前台 / 后台 / 缓存）、已运行时长与连续后台时长。 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun RunningAppsPage(
    apps: List<RunningApp>,
    refreshing: Boolean,
    error: String?,
    updatedAtMs: Long,
    rows: List<AppRow>,
    listState: androidx.compose.foundation.lazy.LazyListState,
    onRefresh: () -> Unit,
    onAddManaged: (AppRow) -> Unit
) {
    PullToRefreshBox(
        isRefreshing = refreshing,
        onRefresh = onRefresh,
        modifier = Modifier.fillMaxSize()
    ) {
        LazyColumn(modifier = Modifier.fillMaxSize(), state = listState) {
            item(key = "running_header") {
                Text(
                    text = if (updatedAtMs > 0L) {
                        "共 ${apps.size} 个应用 · 下拉可刷新"
                    } else {
                        "下拉刷新读取正在运行的应用"
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp)
                )
            }
            if (error != null) {
                item(key = "running_error") {
                    Text(
                        text = "读取失败：$error",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp)
                    )
                }
            }
            if (apps.isEmpty() && error == null) {
                item(key = "running_empty") {
                    Text(
                        text = "暂无数据",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 24.dp)
                    )
                }
            }
            items(apps, key = { it.packageName }, contentType = { "running_app" }) { app ->
                val row = rows.firstOrNull { it.packageName == app.packageName }
                RunningAppRow(
                    app = app,
                    row = row,
                    onAddManaged = { if (row != null) onAddManaged(row) }
                )
                HorizontalDivider()
            }
        }
    }
}

@Composable
private fun RunningAppRow(app: RunningApp, row: AppRow?, onAddManaged: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        if (row != null) {
            AppIcon(row = row, size = 40.dp)
        } else {
            Spacer(Modifier.size(40.dp))
        }
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text(
                app.label,
                style = MaterialTheme.typography.bodyLarge,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Spacer(Modifier.height(2.dp))
            val detail = if (app.detail.isNotEmpty()) " · ${app.detail}" else ""
            Text(
                text = "${app.state.label}$detail\n" +
                    "已运行 ${formatDuration(app.elapsedMs)}\n" +
                    "后台 ${formatDuration(app.backgroundMs)}\n" +
                    "非法唤醒后台 ${formatDuration(app.illegalBackgroundMs)}",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        if (app.managed) {
            Text(
                text = "已选",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.primary
            )
        } else if (row != null) {
            TextButton(onClick = onAddManaged) { Text("加入名单") }
        }
    }
}

/** 把毫秒格式化成「X小时YY分 / Y分ZZ秒 / Z秒」；-1 表示该设备拿不到时长。 */
private fun formatDuration(ms: Long): String {
    if (ms < 0L) return "未知"
    val totalSec = ms / 1000L
    val h = totalSec / 3600L
    val m = (totalSec % 3600L) / 60L
    val s = totalSec % 60L
    return when {
        h > 0L -> String.format(Locale.US, "%d小时%02d分", h, m)
        m > 0L -> String.format(Locale.US, "%d分%02d秒", m, s)
        else -> String.format(Locale.US, "%d秒", s)
    }
}
