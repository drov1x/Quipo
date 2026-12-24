package app.quipo.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.flow.StateFlow

/**
 * `collectAsStateWithLifecycle` 的薄封装（保留原函数名/签名，ScheduleApp 等调用点不用改）。
 *
 * 之前这里用普通 `collectAsState`（不引 lifecycle-runtime-compose）：页面退到后台/STOPPED 后
 * 仍持续收集，`WhileSubscribed(5s)` 的上游（Room 查询等）也会被不可见的页面吊着。
 * 现在改为 lifecycle-aware：
 * - 宿主 Lifecycle 至少处于 STARTED 才收集；ON_STOP 自动取消，ON_START 自动恢复；
 * - 默认 `minActiveState = STARTED`，与 Compose 页面「可见即可用」的口径一致；
 * - 退后台后 UI 侧 Flow 全部停收，配合 SyncCoordinator 的前后台门控，前台链路整体安静，
 *   后台只留 SyncBackgroundService / WorkManager 负责同步与通知。
 */
@Composable
fun <T> StateFlow<T>.collectAsStateWithLifecycleCompat(): State<T> =
    collectAsStateWithLifecycle()
