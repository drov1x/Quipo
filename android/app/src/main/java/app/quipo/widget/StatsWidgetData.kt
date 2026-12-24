package app.quipo.widget

import app.quipo.domain.stats.FocusStats
import app.quipo.domain.stats.TodayStats
import java.time.LocalDate

/**
 * 2x2「今日统计」小组件的内容模型。
 *
 * 数据全部来自现成的 [app.quipo.domain.stats.computeStats] 快照
 * （[TodayStats] + [FocusStats]），这里只做「快照 → 展示数字」的纯映射，方便单测。
 */
data class StatsWidgetUi(
    val date: LocalDate,
    /** 今日到期的任务里已完成的数量。 */
    val done: Int,
    /** 今日到期的任务数（含已完成）。 */
    val due: Int,
    /** 今日专注分钟数。 */
    val focusMinutes: Int,
    /** 今日开始的番茄数。 */
    val pomodoros: Int,
    /** 今日到期完成率；没有到期任务时为 null。 */
    val rate: Float?
)

object StatsWidget {
    fun build(today: TodayStats, focus: FocusStats, date: LocalDate): StatsWidgetUi =
        StatsWidgetUi(
            date = date,
            done = today.done,
            due = today.due,
            focusMinutes = focus.todayMinutes,
            pomodoros = focus.todaySessions,
            rate = today.rate
        )
}
