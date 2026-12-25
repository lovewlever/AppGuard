package com.appguard.app.ui

import android.content.Intent
import android.net.Uri
import android.provider.Settings as AndroidSettings
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.clickable
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.FloatingActionButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Tab
import androidx.compose.material3.TabRow
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.path
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import kotlinx.coroutines.launch

/** 长按应用菜单与设置菜单共用的圆角与阴影。 */
private val MenuShape = RoundedCornerShape(18.dp)
private val MenuShadowElevation = 4.dp

/** 禁用角标用的「圆圈斜杠」图标（Material Block，material-icons-core 未内置，故本地定义）。 */
private val DisabledBadgeIcon: ImageVector by lazy {
    ImageVector.Builder(
        name = "DisabledBadgeIcon",
        defaultWidth = 24.dp,
        defaultHeight = 24.dp,
        viewportWidth = 24f,
        viewportHeight = 24f
    ).apply {
        path(fill = SolidColor(Color.Black)) {
            // 外圆
            moveTo(12f, 2f)
            curveTo(6.48f, 2f, 2f, 6.48f, 2f, 12f)
            reflectiveCurveTo(6.48f, 22f, 12f, 22f)
            reflectiveCurveTo(22f, 17.52f, 22f, 12f)
            reflectiveCurveTo(17.52f, 2f, 12f, 2f)
            close()
            // 内圆挖空（反向绕向）
            moveTo(12f, 4.2f)
            curveTo(16.3078f, 4.2f, 19.8f, 7.6922f, 19.8f, 12f)
            curveTo(19.8f, 16.3078f, 16.3078f, 19.8f, 12f, 19.8f)
            curveTo(7.6922f, 19.8f, 4.2f, 16.3078f, 4.2f, 12f)
            curveTo(4.2f, 7.6922f, 7.6922f, 4.2f, 12f, 4.2f)
            close()
            // 斜杠
            moveTo(8.323f, 6.909f)
            lineTo(6.909f, 8.323f)
            lineTo(15.677f, 17.091f)
            lineTo(17.091f, 15.677f)
            close()
        }
    }.build()
}

/** 首页：底部悬浮搜索入口（与设置按钮并排，点击打开独立搜索页）+ TabRow 左右滑动切换「已接管应用 / 所有应用」网格。 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun HomeScreen(
    vm: MainViewModel,
    onOpenManage: () -> Unit,
    onOpenHidden: () -> Unit,
    onOpenSearch: () -> Unit
) {
    val state by vm.ui.collectAsState()
    // 仅首页两个网格使用严格过滤后的入口集合（排除无可用启动界面的 app）；其他页面仍用 row.launchable
    val managedRows = state.rows.filter {
        it.managed && it.launchable && it.packageName in state.usableLaunchablePackages
    }
    // 「所有应用」不显示已隐藏的 app；已接管网格仍保留，管理页「已选名单」同样保留
    val allRows = state.rows.filter {
        it.launchable && it.packageName in state.usableLaunchablePackages &&
            it.packageName !in state.hiddenPackages
    }
    val pagerState = rememberPagerState(pageCount = { 2 })
    val scope = rememberCoroutineScope()
    var fabMenuExpanded by remember { mutableStateOf(false) }

    Box(modifier = Modifier.fillMaxSize()) {
        Scaffold { padding -> padding
            Column(modifier = Modifier.padding(top = padding.calculateTopPadding()).fillMaxSize()) {
                TabRow(
                    selectedTabIndex = pagerState.currentPage,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Tab(
                        selected = pagerState.currentPage == 0,
                        onClick = { scope.launch { pagerState.animateScrollToPage(0) } },
                        text = { Text("已接管应用") }
                    )
                    Tab(
                        selected = pagerState.currentPage == 1,
                        onClick = { scope.launch { pagerState.animateScrollToPage(1) } },
                        text = { Text("所有应用") }
                    )
                }
                HorizontalPager(
                    state = pagerState,
                    modifier = Modifier.weight(1f).fillMaxWidth()
                ) { page ->
                    when {
                        state.loading -> {
                            Box(
                                modifier = Modifier.fillMaxSize(),
                                contentAlignment = Alignment.Center
                            ) {
                                CircularProgressIndicator()
                            }
                        }

                        page == 0 && managedRows.isEmpty() -> {
                            EmptyHome(onOpenManage = onOpenManage)
                        }

                        else -> {
                            val rows = if (page == 0) managedRows else allRows
                            val gridState = rememberLazyGridState()
                            LazyVerticalGrid(
                                columns = GridCells.Adaptive(minSize = 70.dp),
                                state = gridState,
                                modifier = Modifier.fillMaxSize(),
                                contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 12.dp, bottom = 88.dp),
                                horizontalArrangement = Arrangement.spacedBy(7.68.dp),
                                verticalArrangement = Arrangement.spacedBy(7.68.dp)
                            ) {
                                items(rows, key = { it.packageName }) { row ->
                                    val hidden = row.packageName in state.hiddenPackages
                                    HomeAppCard(
                                        row = row,
                                        hidden = hidden,
                                        onClick = { vm.openApp(row) },
                                        onHideToggle = { vm.setHidden(row, !hidden) }
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }

        // 底部悬浮一行：搜索框（weight 1f）与设置按钮并排，左右边距一致（各 16.dp）
        Row(
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .navigationBarsPadding()
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            // 搜索入口：点击打开独立搜索页（不在这里输入，避免键盘遮挡首页网格）
            Box(
                modifier = Modifier
                    .weight(1f)
                    .height(45.dp)
                    .shadow(6.dp, shape = CircleShape)
                    .background(MaterialTheme.colorScheme.surfaceContainer, CircleShape)
                    // .border(1.dp, MaterialTheme.colorScheme.secondary, CircleShape)
                    .clickable(onClick = onOpenSearch)
                    .padding(horizontal = 16.dp),
                contentAlignment = Alignment.CenterStart
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Filled.Search, contentDescription = "搜索")
                    Spacer(Modifier.width(8.dp))
                    Text(
                        text = "搜索应用",
                        style = MaterialTheme.typography.bodyLarge,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
            Spacer(Modifier.width(12.dp))
            Box {
                FloatingActionButton(
                    onClick = { fabMenuExpanded = true },
                    modifier = Modifier.scale(0.9f)
                ) {
                    Icon(Icons.Filled.Settings, contentDescription = "设置菜单")
                }
                DropdownMenu(
                    expanded = fabMenuExpanded,
                    onDismissRequest = { fabMenuExpanded = false },
                    shape = MenuShape,
                    shadowElevation = MenuShadowElevation,
                ) {
                    val hiddenCount = state.rows.count { it.packageName in state.hiddenPackages }
                    DropdownMenuItem(
                        text = { Text(if (hiddenCount > 0) "隐藏的app（$hiddenCount）" else "隐藏的app") },
                        onClick = {
                            fabMenuExpanded = false
                            onOpenHidden()
                        }
                    )
                    DropdownMenuItem(
                        text = { Text("app接管设置") },
                        onClick = {
                            fabMenuExpanded = false
                            onOpenManage()
                        }
                    )
                }
            }
        }
    }
}

@Composable
private fun EmptyHome(modifier: Modifier = Modifier, onOpenManage: () -> Unit) {
    Column(
        modifier = modifier.fillMaxSize().padding(32.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center
    ) {
        Text("还没有已接管的应用", style = MaterialTheme.typography.titleMedium)
        Spacer(Modifier.height(8.dp))
        Text(
            "点右下角设置进入应用列表，打开开关即可接管应用",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center
        )
        Spacer(Modifier.height(16.dp))
        Button(onClick = onOpenManage) { Text("去选择应用") }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun HomeAppCard(
    row: AppRow,
    hidden: Boolean,
    onClick: () -> Unit,
    onHideToggle: () -> Unit
) {
    val context = LocalContext.current
    val enabled = row.actualEnabled
    var menuExpanded by remember { mutableStateOf(false) }
    Box {
        Card(
            modifier = Modifier
                .fillMaxWidth()
                // 裁剪放在 combinedClickable 之前，点击/长按的水波纹才会被裁成圆角
                .clip(RoundedCornerShape(16.dp))
                .combinedClickable(
                    onClick = onClick,
                    onLongClick = { menuExpanded = true }
                ),
            shape = RoundedCornerShape(16.dp),
            colors = CardDefaults.cardColors(containerColor = Color.Transparent)
        ) {
            Column(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 14.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Box {
                    // 传一份 actualEnabled = true 的拷贝：仅首页使用亮色原图标，其他页面仍走共享 AppIcon 的灰化逻辑
                    AppIcon(row = row.copy(actualEnabled = true), size = 52.dp, clickOpensApp = true)
                    if (!enabled) {
                        Box(
                            modifier = Modifier
                                .align(Alignment.TopEnd)
                                .offset(x = 4.dp, y = (-4).dp)
                                .size(20.dp)
                                .background(MaterialTheme.colorScheme.surface, CircleShape),
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(
                                imageVector = DisabledBadgeIcon,
                                contentDescription = "已停用",
                                tint = MaterialTheme.colorScheme.error,
                                modifier = Modifier.size(18.dp)
                            )
                        }
                    }
                }
                Spacer(Modifier.height(8.dp))
                Text(
                    text = row.label,
                    style = MaterialTheme.typography.bodyMedium,
                    color = if (enabled) MaterialTheme.colorScheme.onSurface
                    else MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.fillMaxWidth()
                )
            }
        }
        // 长按图标弹出的应用菜单：顶部应用名 + 右上角圆形叹号（应用信息），下方隐藏按钮
        DropdownMenu(
            expanded = menuExpanded,
            onDismissRequest = { menuExpanded = false },
            modifier = Modifier.widthIn(min = 160.dp, max = 240.dp),
            shape = MenuShape,
            shadowElevation = MenuShadowElevation
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 16.dp, end = 4.dp, top = 4.dp, bottom = 4.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = row.label,
                    style = MaterialTheme.typography.titleSmall,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )
                IconButton(
                    onClick = {
                        menuExpanded = false
                        val intent = Intent(
                            AndroidSettings.ACTION_APPLICATION_DETAILS_SETTINGS,
                            Uri.parse("package:${row.packageName}")
                        ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        runCatching { context.startActivity(intent) }
                    },
                    modifier = Modifier.size(36.dp)
                ) {
                    Icon(
                        imageVector = ExclamationCircle,
                        contentDescription = "应用信息"
                    )
                }
            }
            HorizontalDivider()
            DropdownMenuItem(
                text = { Text(if (hidden) "取消隐藏" else "隐藏") },
                onClick = {
                    menuExpanded = false
                    onHideToggle()
                }
            )
        }
    }
}
