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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.*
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
import com.appguard.app.ui.theme.AppGuardTheme
import com.appguard.app.util.AppGroup
import com.appguard.app.util.Notifications
import rikka.shizuku.Shizuku

class MainActivity : ComponentActivity() {

    private val requestPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { /* 结果在 onResume 里统一刷新 */ }

    private val shizukuPermissionListener = Shizuku.OnRequestPermissionResultListener { _, grantResult ->
        // 转发给 ViewModel 由它处理连接
        onShizukuResultCompat(grantResult == PackageManager.PERMISSION_GRANTED)
    }

    // binder 到达时自动连接：解决 App 启动瞬间 Shizuku 尚未就绪、用户已授权却连不上的问题
    private val binderReceivedListener = Shizuku.OnBinderReceivedListener {
        onBinderEvent(true)
    }
    private val binderDeadListener = Shizuku.OnBinderDeadListener {
        onBinderEvent(false)
    }

    private var shizukuCallback: ((Boolean) -> Unit)? = null
    private var binderCallback: ((Boolean) -> Unit)? = null

    fun onShizukuResultCompat(granted: Boolean) {
        shizukuCallback?.invoke(granted)
    }

    fun onBinderEvent(connected: Boolean) {
        binderCallback?.invoke(connected)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // 系统栏外观跟随系统浅色/深色模式自动切换（默认行为，不再强制白色状态栏文字）
        enableEdgeToEdge()
        com.appguard.app.AppGuardApp.init(this)
        Notifications.ensureChannels(this)
        Shizuku.addRequestPermissionResultListener(shizukuPermissionListener)
        // sticky：若 binder 已就绪会立即回调一次，覆盖"用户已在 Shizuku 授权、但 App 启动晚"的场景
        Shizuku.addBinderReceivedListenerSticky(binderReceivedListener)
        Shizuku.addBinderDeadListener(binderDeadListener)
        requestNotificationPermissionIfNeeded()

        setContent {
            AppGuardTheme() {
                AppGuardRoot(
                    openShizukuGuide = intent?.getBooleanExtra("open_shizuku_guide", false) ?: false,
                    registerShizukuCallback = { shizukuCallback = it },
                    registerBinderCallback = { binderCallback = it }
                )
            }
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

    override fun onDestroy() {
        Shizuku.removeRequestPermissionResultListener(shizukuPermissionListener)
        runCatching { Shizuku.removeBinderReceivedListener(binderReceivedListener) }
        runCatching { Shizuku.removeBinderDeadListener(binderDeadListener) }
        super.onDestroy()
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
    var tab by remember { mutableIntStateOf(0) }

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
                onConnect = { vm.requestShizukuPermission() }
            )

            TabRow(selectedTabIndex = tab) {
                Tab(selected = tab == 0, onClick = { tab = 0 }, text = { Text("全部应用") })
                Tab(selected = tab == 1, onClick = { tab = 1 }, text = { Text("已选名单") })
            }

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState())
                    .padding(horizontal = 12.dp, vertical = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                FilterChip(
                    selected = state.groupFilter == null,
                    onClick = { vm.setGroupFilter(null) },
                    label = { Text("全部分组") }
                )
                AppGroup.entries.forEach { group ->
                    FilterChip(
                        selected = state.groupFilter == group,
                        onClick = { vm.setGroupFilter(group) },
                        label = { Text(group.label) }
                    )
                }
            }

            if (state.loading) {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    CircularProgressIndicator()
                }
            } else {
                val rows = state.rows.filter { row ->
                    val passTab = tab == 0 || row.managed
                    val passGroup = state.groupFilter == null || row.group == state.groupFilter
                    val q = state.query.trim()
                    val passQuery = q.isEmpty() ||
                        row.label.contains(q, ignoreCase = true) ||
                        row.packageName.contains(q, ignoreCase = true)
                    passTab && passGroup && passQuery
                }
                val grouped = listOf(AppGroup.SYSTEM, AppGroup.USER, AppGroup.FRAMEWORK)
                    .mapNotNull { group ->
                        val groupRows = rows.filter { it.group == group }
                        if (groupRows.isEmpty()) null else group to groupRows
                    }
                LazyColumn(modifier = Modifier.weight(1f)) {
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
                                onIconClick = if (tab == 1) openAction else ({ vm.onIconClick(row) }),
                                onLabelClick = if (tab == 1) openAction else null,
                                clickOpensApp = tab == 1,
                                showDisableButton = tab == 1,
                                onDisableClick = { vm.disableApp(row) },
                                onTimeout = { vm.setTimeout(row, it) }
                            )
                            HorizontalDivider()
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
            onGlobalTimeout = { vm.setGlobalTimeout(it) },
            onAutoDisableNew = { vm.setAutoDisableNew(it) },
            onRequestShizuku = { vm.requestShizukuPermission() },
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
                if (shizukuReady) "● Shizuku 已连接，监控运行中"
                else "● Shizuku 未连接 · 点击重新授权（已停用应用无法打开）",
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
    onDisableClick: () -> Unit = {}
) {
    var showTimeoutDialog by remember { mutableStateOf(false) }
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
                Spacer(Modifier.width(6.dp))
                EnabledLabel(enabled)
            }
            Spacer(Modifier.height(2.dp))
            Text(
                "${row.packageName} · ${row.group.label}" +
                    (if (row.managed) " · ${row.timeoutMinutes?.let { "$it 分钟" } ?: "全局"}" else ""),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            if (showDisableButton && row.managed) {
                Spacer(Modifier.height(4.dp))
                FilledTonalButton(
                    onClick = onDisableClick,
                    enabled = enabled,
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 0.dp),
                    modifier = Modifier.height(32.dp)
                ) {
                    Text(
                        "立即禁用",
                        style = MaterialTheme.typography.labelSmall,
                        maxLines = 1
                    )
                }
            }
        }
        if (row.managed) {
            TextButton(onClick = { showTimeoutDialog = true }) { Text("超时") }
        }
        Switch(checked = row.managed, onCheckedChange = onToggleManaged)
    }
    if (showTimeoutDialog) {
        TimeoutDialog(
            current = row.timeoutMinutes,
            onConfirm = { onTimeout(it); showTimeoutDialog = false },
            onDismiss = { showTimeoutDialog = false }
        )
    }
}

/** 启用/禁用状态标签。 */
@Composable
fun EnabledLabel(enabled: Boolean) {
    val container = if (enabled) MaterialTheme.colorScheme.primaryContainer
    else MaterialTheme.colorScheme.surfaceVariant
    val content = if (enabled) MaterialTheme.colorScheme.onPrimaryContainer
    else MaterialTheme.colorScheme.onSurfaceVariant
    Surface(
        color = container,
        contentColor = content,
        shape = RoundedCornerShape(4.dp)
    ) {
        Text(
            text = if (enabled) "已启用" else "已禁用",
            style = MaterialTheme.typography.labelSmall,
            modifier = Modifier.padding(horizontal = 5.dp, vertical = 1.dp)
        )
    }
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
    onGlobalTimeout: (Int) -> Unit,
    onAutoDisableNew: (Boolean) -> Unit,
    onRequestShizuku: () -> Unit,
    onDismiss: () -> Unit
) {
    var timeoutText by remember { mutableStateOf(globalTimeout.toString()) }
    ModalBottomSheet(onDismissRequest = onDismiss) {
        Column(Modifier.padding(16.dp).fillMaxWidth()) {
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
            Button(
                onClick = onRequestShizuku,
                enabled = !shizukuReady,
                modifier = Modifier.fillMaxWidth()
            ) { Text(if (shizukuReady) "Shizuku 已连接" else "授权 / 连接 Shizuku") }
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
                    Text("暂无日志，点一次「授权 / 连接 Shizuku」后查看", style = MaterialTheme.typography.bodySmall)
                } else {
                    shown.forEach { line ->
                        Text(line, style = MaterialTheme.typography.bodySmall, fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace)
                    }
                }
            }
        }
    }
}
