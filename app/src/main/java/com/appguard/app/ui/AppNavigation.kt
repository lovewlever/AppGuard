package com.appguard.app.ui

import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation3.runtime.NavKey
import androidx.navigation3.runtime.entryProvider
import androidx.navigation3.runtime.rememberNavBackStack
import androidx.navigation3.ui.NavDisplay
import kotlinx.serialization.Serializable

// 转场时长约 700ms，配合平滑的非线性阻尼缓动曲线
private const val ANIM_DURATION = 700
private val zoomEasing = CubicBezierEasing(0.16f, 1.0f, 0.3f, 1.0f)

@Serializable
data object HomeKey : NavKey

@Serializable
data object ManageKey : NavKey

@Serializable
data object HiddenKey : NavKey

@Serializable
data object SearchKey : NavKey

@Composable
fun AppGuardRoot(
    openShizukuGuide: Boolean,
    registerShizukuCallback: ((Boolean) -> Unit) -> Unit,
    registerBinderCallback: ((Boolean) -> Unit) -> Unit
) {
    val vm: MainViewModel = viewModel(factory = MainViewModel.Factory(LocalContext.current))
    val state by vm.ui.collectAsState()
    val snackbarHostState = remember { SnackbarHostState() }

    val startKey: NavKey = if (openShizukuGuide) ManageKey else HomeKey
    val backStack = rememberNavBackStack(startKey)
    var pendingGuide by remember { mutableStateOf(openShizukuGuide) }

    LaunchedEffect(Unit) {
        registerShizukuCallback { granted -> vm.onShizukuResult(granted) }
        registerBinderCallback { connected ->
            if (connected) vm.onBinderReceived() else vm.onBinderDead()
        }
    }

    LaunchedEffect(state.message) {
        state.message?.let { msg ->
            snackbarHostState.showSnackbar(msg)
            vm.consumeMessage()
        }
    }

    Box(Modifier.fillMaxSize()) {
        NavDisplay(
            backStack = backStack,
            onBack = { if (backStack.size > 1) backStack.removeLastOrNull() },
            entryProvider = entryProvider {
                entry<HomeKey> {
                    HomeScreen(
                        vm = vm,
                        onOpenManage = {
                            if (backStack.lastOrNull() != ManageKey) backStack.add(ManageKey)
                        },
                        onOpenHidden = {
                            if (backStack.lastOrNull() != HiddenKey) backStack.add(HiddenKey)
                        },
                        onOpenSearch = {
                            if (backStack.lastOrNull() != SearchKey) backStack.add(SearchKey)
                        }
                    )
                }
                entry<SearchKey> {
                    SearchScreen(
                        vm = vm,
                        onBack = { if (backStack.size > 1) backStack.removeLastOrNull() }
                    )
                }
                entry<HiddenKey> {
                    HiddenAppsScreen(
                        vm = vm,
                        onBack = { if (backStack.size > 1) backStack.removeLastOrNull() }
                    )
                }
                entry<ManageKey> {
                    ManageScreen(
                        vm = vm,
                        showSettingsOnStart = pendingGuide,
                        onSettingsShown = { pendingGuide = false },
                        onBack = { if (backStack.size > 1) backStack.removeLastOrNull() }
                    )
                }
            },
            // 进入新页面过渡：当前页面往屏幕内缩（targetScale = 0.85f），新页面从屏幕外缩放进屏幕（initialScale = 1.25f -> 1.0f）
            transitionSpec = {
                (scaleIn(
                    initialScale = 1.25f,
                    animationSpec = tween(ANIM_DURATION, easing = zoomEasing)
                ) + fadeIn(
                    animationSpec = tween(ANIM_DURATION, easing = zoomEasing)
                )) togetherWith (scaleOut(
                    targetScale = 0.85f,
                    animationSpec = tween(ANIM_DURATION, easing = zoomEasing)
                ) + fadeOut(
                    animationSpec = tween(ANIM_DURATION / 2, easing = zoomEasing)
                ))
            },
            // 退出/返回过渡：当前页面往屏幕外放大缩出（targetScale = 1.25f），旧页面从屏幕内缩放恢复到正常大小（initialScale = 0.85f -> 1.0f）
            popTransitionSpec = {
                (scaleIn(
                    initialScale = 0.85f,
                    animationSpec = tween(ANIM_DURATION, easing = zoomEasing)
                ) + fadeIn(
                    animationSpec = tween(ANIM_DURATION, easing = zoomEasing)
                )) togetherWith (scaleOut(
                    targetScale = 1.25f,
                    animationSpec = tween(ANIM_DURATION, easing = zoomEasing)
                ) + fadeOut(
                    animationSpec = tween(ANIM_DURATION / 2, easing = zoomEasing)
                ))
            },
            // 预测性返回手势保持与普通返回一致的动效
            predictivePopTransitionSpec = {
                (scaleIn(
                    initialScale = 0.85f,
                    animationSpec = tween(ANIM_DURATION, easing = zoomEasing)
                ) + fadeIn(
                    animationSpec = tween(ANIM_DURATION, easing = zoomEasing)
                )) togetherWith (scaleOut(
                    targetScale = 1.25f,
                    animationSpec = tween(ANIM_DURATION, easing = zoomEasing)
                ) + fadeOut(
                    animationSpec = tween(ANIM_DURATION / 2, easing = zoomEasing)
                ))
            }
        )
        SnackbarHost(
            hostState = snackbarHostState,
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .navigationBarsPadding()
                .padding(horizontal = 12.dp)
        )
    }
}
