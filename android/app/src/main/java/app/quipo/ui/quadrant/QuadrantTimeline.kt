package app.quipo.ui.quadrant

import app.quipo.data.Task
import app.quipo.ui.month.tasksByDueDay
import java.time.LocalDate

/**
 * 四象限宽屏右栏「当日时间轴」的两组输入。
 *
 * - [today]：`dueAt` 落在当天的任务，全部画成主段；
 * - [previousDay]：前一天的 `dueAt` 任务，只用于画**跨天剩余段**（00:00 → min(endAt, 24:00)）。
 *
 * 口径与 U02 日/周时间轴完全一致（[tasksByDueDay]）：一个任务只按 `dueAt` 归到一天，
 * 次日剩余段只是视觉延展，**不会**在次日列表/计数里重复出现；已完成任务也照常显示
 * （与 U02 母版一致，时间轴对完成项有自己的弱化样式）。
 */
data class QuadrantTimelineDays(
    val today: List<Task>,
    val previousDay: List<Task>
)

fun quadrantTimelineDays(tasks: List<Task>, today: LocalDate): QuadrantTimelineDays {
    val byDay = tasksByDueDay(tasks)
    return QuadrantTimelineDays(
        today = byDay[today].orEmpty(),
        previousDay = byDay[today.minusDays(1)].orEmpty()
    )
}
