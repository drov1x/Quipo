package app.quipo.domain

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

/**
 * 进程级「今天」状态（见 toPC §5）。
 *
 * 所有页面/后台逻辑统一读 [today]，不再各自 `LocalDate.now()`：
 * - 冷启动时以当前本地日期初始化；
 * - [refresh] 是唯一更新入口：回到前台、跨零点定时器、系统日期/时间/时区广播、后台被杀重开都调它；
 * - 日期真的变化时才更新 StateFlow 并回调 [setDateChangedListener] 注册的监听者
 *   （由 `notify/DailyRefresh` 负责触发统一对账、提醒重排、小组件刷新）。
 *
 * 纯 Kotlin（只依赖 java.time + coroutines），可在 JVM 单测里固定 now/zone 验证；
 * 零点计算用 `LocalDate.plusDays(1).atStartOfDay(zone)`，跨 DST 也正确。
 */
object Today {

    private val _today = MutableStateFlow(dateOf(System.currentTimeMillis(), ZoneId.systemDefault()))

    /** 当前本地日期；跨天时由 [refresh] 更新。 */
    val today: StateFlow<LocalDate> = _today.asStateFlow()

    @Volatile
    private var dateChangedListener: ((LocalDate) -> Unit)? = null

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var ticker: Job? = null

    /** 按 now/zone 算本地日期（纯函数）。 */
    fun dateOf(nowMillis: Long, zone: ZoneId = ZoneId.systemDefault()): LocalDate =
        Instant.ofEpochMilli(nowMillis).atZone(zone).toLocalDate()

    /** 当前「今天」的即时值（进程刚启动或测试里没走过 [refresh] 时也能拿到正确值）。 */
    fun current(
        nowMillis: Long = System.currentTimeMillis(),
        zone: ZoneId = ZoneId.systemDefault()
    ): LocalDate = dateOf(nowMillis, zone)

    /**
     * 重新计算今天；日期变化时更新 [today] 并回调监听者。
     *
     * @return 日期是否发生变化
     */
    fun refresh(
        nowMillis: Long = System.currentTimeMillis(),
        zone: ZoneId = ZoneId.systemDefault()
    ): Boolean {
        val date = dateOf(nowMillis, zone)
        val previous = _today.value
        if (date == previous) return false
        _today.value = date
        dateChangedListener?.invoke(date)
        return true
    }

    /** 注册进程级日期变化回调（传 null 取消）。同一进程只保留一个，重复注册以最后一次为准。 */
    fun setDateChangedListener(listener: ((LocalDate) -> Unit)?) {
        dateChangedListener = listener
    }

    /** 下一个本地零点的 epoch 毫秒（零点因 DST 不存在时取当天实际起点）。 */
    fun nextMidnightMillis(
        nowMillis: Long,
        zone: ZoneId = ZoneId.systemDefault()
    ): Long {
        val now = Instant.ofEpochMilli(nowMillis).atZone(zone)
        val nextMidnight = now.toLocalDate().plusDays(1).atStartOfDay(zone)
        return nextMidnight.toInstant().toEpochMilli()
    }

    /** 距离下一个本地零点还有多少毫秒（已过零点则为 0）。 */
    fun millisUntilNextMidnight(
        nowMillis: Long,
        zone: ZoneId = ZoneId.systemDefault()
    ): Long = (nextMidnightMillis(nowMillis, zone) - nowMillis).coerceAtLeast(0L)

    /**
     * 确保进程存活期间有一个定时器在下一个本地零点后刷新一次，并继续排下一次。
     *
     * 幂等：已经在跑就不重复起。系统改时间/时区后延迟会算错，调用 [rescheduleTicking] 重排。
     */
    fun ensureTicking() {
        synchronized(this) {
            if (ticker?.isActive == true) return
            ticker = scope.launch {
                while (isActive) {
                    val now = System.currentTimeMillis()
                    val wait = millisUntilNextMidnight(now, ZoneId.systemDefault())
                    // 多等 1 秒，避免刚好卡在零点边界上算出同一日期
                    delay(wait + 1_000L)
                    refresh(System.currentTimeMillis(), ZoneId.systemDefault())
                }
            }
        }
    }

    /** 改时间/时区后重排零点定时器（旧的延迟已不可信）。 */
    fun rescheduleTicking() {
        synchronized(this) {
            ticker?.cancel()
            ticker = null
        }
        ensureTicking()
    }

    /** 测试/进程重启用：取消定时器（不影响 [today] 的值）。 */
    fun stopTicking() {
        synchronized(this) {
            ticker?.cancel()
            ticker = null
        }
    }

    /** 仅供测试：把状态重置到指定日期，避免单例状态在测试间串。 */
    internal fun resetForTest(date: LocalDate) {
        _today.value = date
    }

    /** 休眠时长计算的辅助：两个时刻之间的自然日差（测试/调试用）。 */
    fun daysBetween(fromMillis: Long, toMillis: Long, zone: ZoneId = ZoneId.systemDefault()): Long =
        Duration.between(
            dateOf(fromMillis, zone).atStartOfDay(zone),
            dateOf(toMillis, zone).atStartOfDay(zone)
        ).toDays()
}
