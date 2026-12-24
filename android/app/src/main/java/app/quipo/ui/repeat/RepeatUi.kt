package app.quipo.ui.repeat

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import app.quipo.domain.Today
import app.quipo.ui.collectAsStateWithLifecycleCompat
import java.time.LocalDate

/**
 * 进程内「今天」的 UI 侧接入点（toPC.md §5）。
 *
 * 真正的时间源是核心/跨天代理的 [Today.today]（StateFlow），这里只做两层薄包装：
 * - [LocalToday]：让任务卡等深层组件不用一层层传参；
 * - [rememberToday]：订阅 [Today.today] 并确保零点定时器在跑。
 *
 * 不要在 composition 里直接 `LocalDate.now()` 判断逾期/过期：跨天时不会重组。
 */
val LocalToday = staticCompositionLocalOf<LocalDate> { Today.today.value }

/** 任务卡附加信息（重复积压/逾期期数），按 taskId 索引；ScheduleApp 统一提供。 */
val LocalRepeatCardInfo = staticCompositionLocalOf<Map<Long, RepeatCardInfo>> { emptyMap() }

/** 可观察的今天：直接订阅 [Today.today]，回前台/跨零点的刷新由 Today 统一负责。 */
@Composable
fun rememberToday(): LocalDate {
    LaunchedEffect(Unit) { Today.ensureTicking() }
    // 回到前台时重算一次（跨天/改系统日期/时区后立刻生效）；重复刷新是幂等的。
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { Today.refresh() }
    return Today.today.collectAsStateWithLifecycleCompat().value
}
