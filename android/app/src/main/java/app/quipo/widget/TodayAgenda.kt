package app.quipo.widget

import app.quipo.data.Task
import app.quipo.data.TaskOccurrence
import app.quipo.domain.MyDay
import app.quipo.domain.Quadrant
import app.quipo.domain.RepeatRules
import app.quipo.domain.quadrant
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/**
 * 2x2「今日日程」小组件的内容模型。
 *
 * 纯 Kotlin（只依赖 Task / MyDay），不碰 Android 资源与 RemoteViews，方便单测；
 * 「我的一天」的成员规则直接复用 [MyDay.belongs]，和日程页保持同一套语义：
 * 今天到期 ∪ 逾期未完成 ∪ 今天完成 ∪ 今天被拉进来的 − 被移出过的。
 */
data class TodayAgendaUi(
    val date: LocalDate,
    val items: List<TodayAgendaItem>,
    /** 「我的一天」里今天已完成的数量（含今天补完成的）。 */
    val doneCount: Int,
    /** 「我的一天」今天的总数量。 */
    val totalCount: Int
) {
    val empty: Boolean get() = totalCount == 0
    val allDone: Boolean get() = totalCount > 0 && doneCount == totalCount

    /** 底部细进度条要点亮几段（四舍五入，0..segments）。 */
    fun filledSegments(segments: Int = TodayAgenda.PROGRESS_SEGMENTS): Int {
        if (totalCount <= 0 || segments <= 0) return 0
        val filled = (doneCount.toLong() * segments + totalCount / 2) / totalCount
        return filled.toInt().coerceIn(0, segments)
    }
}

/** 小组件里的一行。 */
data class TodayAgendaItem(
    val taskId: Long,
    val title: String,
    /** 今天的时间（HH:mm）；逾期 / 无时间 / 别的日期为 null。 */
    val timeLabel: String?,
    val done: Boolean,
    /** 到期日早于今天（我的一天里的逾期任务）。 */
    val overdue: Boolean,
    /** 此刻正在进行（startAt ≤ now ≤ endAt）。 */
    val ongoing: Boolean,
    /** 四象限：行首小圆点用对应颜色（与应用四象限页一致）。 */
    val quadrant: Quadrant
)

object TodayAgenda {

    /** 2x2 只显示两行，保持每张卡片高度一致。 */
    const val MAX_ITEMS = 2

    /** 底部进度条段数：段数越多越接近连续进度条，8 段在 2x2 宽度下刚好。 */
    const val PROGRESS_SEGMENTS = 8

    private val hhmm = DateTimeFormatter.ofPattern("HH:mm", Locale.US)

    /**
     * 组装今日日程。
     *
     * 排序：未完成在前（按 dueAt/startAt 升序，无时间垫底，同时间按标题），已完成在后（按完成时间倒序）；
     * 只取前 [MAX_ITEMS] 条，剩下的靠底部「已完成 x/y」概括。
     */
    fun build(
        tasks: List<Task>,
        date: LocalDate,
        promotedIds: Set<Long> = emptySet(),
        dismissedIds: Set<Long> = emptySet(),
        nowMillis: Long = System.currentTimeMillis(),
        zone: ZoneId = ZoneId.systemDefault(),
        occurrences: List<TaskOccurrence> = emptyList()
    ): TodayAgendaUi {
        val members = applyOccurrences(tasks, occurrences, zone)
            .filter { MyDay.belongs(it, date, promotedIds, dismissedIds) }
        val pending = members.filter { !it.done }
            .sortedWith(compareBy<Task>({ it.dueAt ?: it.startAt ?: Long.MAX_VALUE }, { it.title }))
        val done = members.filter { it.done }.sortedByDescending { it.doneAt ?: 0L }
        val items = (pending + done)
            .take(MAX_ITEMS)
            .map { toItem(it, date, nowMillis, zone) }
        return TodayAgendaUi(
            date = date,
            items = items,
            doneCount = members.count { it.done },
            totalCount = members.size
        )
    }

    /**
     * 把任务行换成「当前活动 occurrence」的展示值（toPC §4.2 任务行口径：仍然只有一张卡）。
     *
     * - 有 PENDING occurrence：到期时间取最早 PENDING 的 scheduledAt（今天/逾期判断、时间标签、
     *   进行中都用最新一期），任务视为未完成；
     * - 没有 PENDING（已完成/已跳过）：保留任务行，让「今天完成」等旧语义继续工作；
     * - 没有 occurrence 记录的任务原样返回（普通任务/旧数据完全不变）。
     */
    fun applyOccurrences(
        tasks: List<Task>,
        occurrences: List<TaskOccurrence>,
        zone: ZoneId = ZoneId.systemDefault()
    ): List<Task> {
        if (occurrences.isEmpty()) return tasks
        val byTask = occurrences.groupBy { it.taskId }
        return tasks.map { task ->
            val rows = byTask[task.id] ?: return@map task
            val active = rows
                .filter { it.status == TaskOccurrence.STATUS_PENDING }
                .minByOrNull { it.epochDay }
                ?: return@map task
            task.copy(
                dueAt = active.scheduledAt,
                startAt = RepeatRules.startAtFor(active.scheduledAt, task),
                endAt = RepeatRules.endAtFor(active.scheduledAt, task),
                done = false,
                doneAt = null
            )
        }
    }

    private fun toItem(task: Task, date: LocalDate, nowMillis: Long, zone: ZoneId): TodayAgendaItem {
        val dueAt = task.dueAt
        val startAt = task.startAt
        val endAt = task.endAt
        val dueDate = dueAt?.let { toDate(it, zone) }
        val startDate = startAt?.let { toDate(it, zone) }
        return TodayAgendaItem(
            taskId = task.id,
            title = task.title,
            timeLabel = when {
                dueAt != null && dueDate == date -> formatTime(dueAt, zone)
                dueAt == null && startAt != null && startDate == date -> formatTime(startAt, zone)
                else -> null
            },
            done = task.done,
            overdue = !task.done && dueDate != null && dueDate.isBefore(date),
            ongoing = !task.done && startAt != null && endAt != null &&
                nowMillis >= startAt && nowMillis <= endAt,
            quadrant = task.quadrant()
        )
    }

    private fun formatTime(millis: Long, zone: ZoneId): String =
        Instant.ofEpochMilli(millis).atZone(zone).toLocalTime().format(hhmm)

    private fun toDate(millis: Long, zone: ZoneId): LocalDate =
        Instant.ofEpochMilli(millis).atZone(zone).toLocalDate()
}
