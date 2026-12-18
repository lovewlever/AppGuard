package com.appguard.app.data

import androidx.room.Entity
import androidx.room.PrimaryKey

/**
 * 已选名单中的一条记录。
 *
 * 状态说明：
 * - enabledNow: 我们最后一次执行 enable/disable 后记录的启用状态（true=启用，false=已停用）
 * - timeoutMinutes: 该 app 的后台超时子上限（null 表示使用全局值）
 * - lastForegroundMs: 最后一次观测到该 app 处于前台的时间戳
 * - lastBackgroundMs: 最近一次从前台转入后台的时间戳；用于计算后台停留时长（0 表示未记录）
 * - inRecents: 上次轮询时该 app 是否出现在最近任务列表；用于检测「被划走」
 * - autoAdded: 是否由「新装 app」自动加入（用于通知里的取消按钮判断）
 */
@Entity(tableName = "managed_apps")
data class ManagedApp(
    @PrimaryKey val packageName: String,
    val label: String,
    val enabledNow: Boolean = true,
    val timeoutMinutes: Int? = null,
    val lastForegroundMs: Long = 0L,
    val lastBackgroundMs: Long = 0L,
    val inRecents: Boolean = false,
    val autoAdded: Boolean = false,
    val addedAt: Long = System.currentTimeMillis()
)
