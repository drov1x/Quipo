package app.quipo.desktop

import app.quipo.core.PomodoroContribution
import app.quipo.core.PomodoroStats
import java.time.LocalDate

/**
 * 番茄钟与专注统计的纯展示规则。
 *
 * 这里只决定文案/分组/可见范围，不改计时、结算或统计口径；对应 Android
 * `PomodoroLogic.phaseText/primaryActionLabel/canSkip` 与 `FocusStatsScreen` 的展示集合。
 */
object PomodoroUi {

    /** 运行=阶段名；暂停的非 IDLE 轮次一律“已暂停”；IDLE=准备开始。 */
    fun phaseText(phase: PomoPhase, running: Boolean): String = when {
        phase == PomoPhase.IDLE -> PomoPhase.IDLE.label
        !running -> "已暂停"
        else -> phase.label
    }

    fun primaryActionLabel(phase: PomoPhase, running: Boolean): String = when {
        running -> "暂停"
        phase == PomoPhase.IDLE -> "开始专注"
        phase == PomoPhase.WORK -> "继续专注"
        else -> "继续休息"
    }

    /** 非 IDLE 均可跳过（运行/暂停），但待结算时不能丢弃该轮。 */
    fun canSkip(phase: PomoPhase, canDiscard: Boolean): Boolean =
        phase != PomoPhase.IDLE && canDiscard

    /** 只有活动轮次的重置才需要二次确认；IDLE 直接重置。 */
    fun resetNeedsConfirm(phase: PomoPhase): Boolean = phase != PomoPhase.IDLE

    /**
     * 完成绑定任务后是否应暂停：只对“运行中的工作轮 + 绑定任务正好完成”生效。
     * 休息轮、已暂停、未绑定或完成的是其它任务都不动。
     */
    fun shouldPauseForCompletedTask(
        phase: PomoPhase,
        running: Boolean,
        boundTaskId: String?,
        completedTaskIds: Set<String>
    ): Boolean = running &&
        phase == PomoPhase.WORK &&
        boundTaskId != null &&
        boundTaskId in completedTaskIds

    /**
     * 设备标签与 Android 同义：本机 / 已知设备名 / 未知来源只显示 origin 前 4 位。
     * origin 为空时不显示标签。
     */
    fun deviceLabel(
        origin: String,
        localOrigin: String,
        knownNames: Map<String, String>
    ): String? {
        val o = origin.trim().lowercase()
        if (o.isEmpty()) return null
        return when {
            o == localOrigin.trim().lowercase() -> "本机"
            knownNames[o]?.isNotBlank() == true -> knownNames.getValue(o)
            else -> o.take(4)
        }
    }

    /** 专注统计的时段分布固定展示完整一天；轴标只在 0/6/12/18/24。 */
    val hourAxisLabels: List<Int> = listOf(0, 6, 12, 18, 24)

    fun hourBars(stats: PomodoroStats): List<Int> = stats.hourCounts

    /** 周期汇总卡的三个周期。 */
    enum class FocusPeriod(val label: String) { TODAY("今日"), WEEK("本周"), MONTH("本月") }

    data class PeriodSummary(
        val count: Int,
        val minutes: Int,
        val days: Int,
        val dailyAverageMinutes: Int
    )

    fun periodSummary(stats: PomodoroStats, period: FocusPeriod): PeriodSummary {
        val date = LocalDate.ofEpochDay(stats.anchorEpochDay)
        val (count, minutes, days) = when (period) {
            FocusPeriod.TODAY -> Triple(stats.todayCount, stats.todayMinutes, 1)
            FocusPeriod.WEEK -> Triple(stats.weekCount, stats.weekMinutes, date.dayOfWeek.value)
            FocusPeriod.MONTH -> Triple(stats.monthCount, stats.monthMinutes, date.dayOfMonth)
        }
        return PeriodSummary(count, minutes, days, if (days <= 0) 0 else minutes / days)
    }

    /** 28 天趋势默认选中今天；点同一天可取消。 */
    fun defaultTrendDay(stats: PomodoroStats): Long = stats.anchorEpochDay

    fun trendEntries(
        stats: PomodoroStats,
        epochDay: Long,
        limit: Int = 4
    ): List<PomodoroContribution> =
        stats.recent.filter { it.epochDay == epochDay }.take(limit)

    fun trendDayTitle(epochDay: Long): String {
        val date = LocalDate.ofEpochDay(epochDay)
        return "${date.monthValue}月${date.dayOfMonth}日"
    }

    /** 最近记录一行的统一日期+时间（来源本地日与来源本地时分）。 */
    fun recordWhen(session: PomodoroContribution): String {
        val date = LocalDate.ofEpochDay(session.epochDay)
        return "${date.monthValue}月${date.dayOfMonth}日 ${session.timeLabel}"
    }

    fun recentFour(stats: PomodoroStats): List<PomodoroContribution> = stats.recent.take(4)

    fun recentThirty(stats: PomodoroStats): List<PomodoroContribution> = stats.recent.take(30)
}
