package com.appguard.app.engine

import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow

/**
 * 进程内「单个 app 状态变化」事件。
 *
 * 后台服务/广播停用、启用或增删某个 app 后发出，UI 收到后只同步该 package 对应的那一行，
 * 不重新获取整份应用列表和图标。
 */
data class PackageChange(
    val packageName: String,
    /** 已知的系统真实启用状态；null 表示由 UI 重新查询 PackageManager。 */
    val actualEnabled: Boolean? = null
)

object AppEvents {

    private val _changes = MutableSharedFlow<PackageChange>(
        extraBufferCapacity = 64,
        onBufferOverflow = BufferOverflow.DROP_OLDEST
    )
    val changes: SharedFlow<PackageChange> = _changes.asSharedFlow()

    fun notifyChanged(packageName: String, actualEnabled: Boolean? = null) {
        _changes.tryEmit(PackageChange(packageName, actualEnabled))
    }
}
