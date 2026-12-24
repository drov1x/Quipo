package app.quipo.desktop

import app.quipo.core.Merger
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/**
 * 日程列表的纯显示逻辑：日期头、任务卡三层内容、分组与完成分隔。
 *
 * 口径对齐 Android `AgendaScreen` / `Common.TaskRow` / `RepeatFormat`：
 * - 第二行**始终**是 `HH:mm · 清单`（无 dueAt 用「未安排」），不被徽标替换；
 * - 逾期 / 积压 / 另有 N 期只进第三行，顺序固定；
 * - 重复规则摘要不上卡，只进 hover tooltip；
 * - 未完成按 due 日期升序分组，已完成全部置后并按 doneAt 降序。
 *
 * 只读任务字段，不修改任何数据。
 */
object ScheduleCards {

    /**
     * 日程卡的 Windows 紧凑比例（平台自有密度，不照搬 Android 24dp/64dp）。
     * 只放比例常量，便于单测锁定；具体绘制仍在 AgendaColumn。
     */
    data class CompactMetrics(
        val radius: Dp,
        val minHeight: Dp,
        val maxHeight: Dp,
        val checkOuter: Dp,
        val checkInner: Dp,
        val checkBorder: Dp
    )

    val compactMetrics = CompactMetrics(
        radius = 15.dp,
        minHeight = 58.dp,
        // 用户 16:56 最终口径：回到最开始那款 Windows 比例（旧 max 72dp），不是三层卡的 96dp。
        maxHeight = 72.dp,
        checkOuter = 30.dp,
        checkInner = 20.dp,
        checkBorder = 1.5.dp
    )

    /**
     * 大字号时的安全高度上限：随 fontScale 线性放大（1.0× 不增加日常高度），
     * 上限 3× 防止异常字号把卡片撑到整屏。纯函数，便于边界测试。
     */
    fun compactMaxHeight(fontScale: Float): Dp =
        compactMetrics.maxHeight * fontScale.coerceIn(1f, 3f)

    /**
     * 标题最多几行：有状态徽标时只给 1 行，保证「标题 + 第二行 + 第三行」不超过 72dp；
     * 无徽标时可以 2 行（42 + 1 + 17 = 60dp，仍 ≤ 72dp）。
     */
    fun titleMaxLines(badgeCount: Int): Int = if (badgeCount > 0) 1 else 2

    /**
     * 卡片纵向内容估算（dp），用于单测锁定“不裁掉内容”的预算：
     * 标题行 21 / 第二行 17 / 行间隔 1；徽标行 14（RepeatBadge 无纵向内边距）+ 行间距 2。
     * 文字行高随 fontScale 缩放，dp 间距不缩放。横向多徽标仍在同一行，不增加高度。
     */
    fun contentHeight(titleLines: Int, badgeRows: Int, fontScale: Float = 1f): Dp {
        val scale = fontScale.coerceAtLeast(1f)
        val text = (21.dp * titleLines + 17.dp) * scale
        val badges = if (badgeRows > 0) {
            2.dp + 14.dp * badgeRows * scale + badgeRowSpacing * (badgeRows - 1)
        } else {
            0.dp
        }
        return text + 1.dp + badges
    }

    /** 第三行徽标换行后的行间距（FlowRow 的 verticalArrangement）。 */
    val badgeRowSpacing = 2.dp

    private val hm: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm")
    private val weekdayNames = listOf("周一", "周二", "周三", "周四", "周五", "周六", "周日")
    private val zone: ZoneId get() = ZoneId.systemDefault()

    /** 与 Android `DateLabels.dayTitle` 同格式：今天/明天/后天/昨天带前缀，其余只写日期。 */
    fun dayTitle(day: LocalDate, today: LocalDate): String {
        val date = "${day.monthValue}月${day.dayOfMonth}日 ${weekdayNames[day.dayOfWeek.value - 1]}"
        val prefix = when (day) {
            today -> "今天"
            today.plusDays(1) -> "明天"
            today.plusDays(2) -> "后天"
            today.minusDays(1) -> "昨天"
            else -> null
        }
        return if (prefix == null) date else "$prefix · $date"
    }

    fun dueLocalDate(task: Merger.Entity, zone: ZoneId = this.zone): LocalDate? =
        (task.data["dueAt"] as? Number)?.toLong()
            ?.let { Instant.ofEpochMilli(it).atZone(zone).toLocalDate() }

    fun dueTimeText(task: Merger.Entity, zone: ZoneId = this.zone): String? =
        (task.data["dueAt"] as? Number)?.toLong()
            ?.let { Instant.ofEpochMilli(it).atZone(zone).format(hm) }

    /**
     * 卡片第二行：`HH:mm  ·  清单`；无 dueAt 用 `未安排  ·  清单`。
     * [showDatePrefix] 只用于没有日期头的范围（MyDay / Done），且 due 日期不是今天时
     * 在时间前加 `dayTitle`，与 Android `showDateFor` 同规则。
     */
    fun metaLine(
        task: Merger.Entity,
        today: LocalDate,
        showDatePrefix: Boolean = false,
        zone: ZoneId = this.zone
    ): String {
        val date = dueLocalDate(task, zone)
        val time = dueTimeText(task, zone) ?: "未安排"
        val prefix = if (showDatePrefix && date != null && date != today) {
            dayTitle(date, today) + " "
        } else {
            ""
        }
        return "$prefix$time  ·  ${listLabel(task)}"
    }

    /** 停止重复后仍保留多个待完成期：`另有 N 期待完成`（N = pendingCount - 1）。 */
    fun retainedPendingLabel(pendingCount: Int): String? =
        if (pendingCount > 1) "另有 ${pendingCount - 1} 期待完成" else null

    enum class BadgeKind { OVERDUE, BACKLOG, REMAINING }

    data class CardBadge(val text: String, val kind: BadgeKind)

    /**
     * 第三行徽标，顺序固定：已逾期 → 积压 → 另有 N 期待完成。已完成不显示。
     * [repeating] 为活跃重复任务时不显示“另有 N 期”：Android 只在停止重复后提示保留期数。
     */
    fun badges(
        done: Boolean,
        overdueDays: Int,
        pendingOverdue: Int,
        pendingCount: Int,
        repeating: Boolean
    ): List<CardBadge> {
        if (done) return emptyList()
        return buildList {
            if (overdueDays > 0) add(CardBadge("已逾期 $overdueDays 天", BadgeKind.OVERDUE))
            if (pendingOverdue > 1) add(CardBadge("积压 $pendingOverdue 次", BadgeKind.BACKLOG))
            if (!repeating) {
                retainedPendingLabel(pendingCount)?.let { add(CardBadge(it, BadgeKind.REMAINING)) }
            }
        }
    }

    /** hover tooltip 的补充信息（规则摘要、待完成/积压、起止区间），不是唯一入口。 */
    fun tooltipLines(
        task: Merger.Entity,
        info: TaskRepeatUi.OccurrenceInfo,
        today: LocalDate
    ): List<String> = buildList {
        TaskRepeatUi.ruleSummary(task)?.let { add("重复：$it") }
        TaskRepeatUi.occurrenceSummary(info)?.let { add(it) }
        scheduleFullLabel(task, today).takeIf { it != "没有时间" }?.let { add(it) }
    }

    data class DateGroup(val date: LocalDate, val tasks: List<Merger.Entity>)

    data class Grouped(
        /** 未完成任务，按 due 本地日期升序；无 dueAt 的任务不在其中（Android 现态）。 */
        val pending: List<DateGroup>,
        /** 已完成，doneAt 降序。 */
        val completed: List<Merger.Entity>
    ) {
        val isEmpty: Boolean get() = pending.isEmpty() && completed.isEmpty()
    }

    /**
     * 分组成「日期升序的未完成 + 末尾已完成」。
     * 逾期任务留在原到期日组；MyDay 是否画日期头由 [entries] 决定。
     */
    fun group(
        tasks: List<Merger.Entity>,
        zone: ZoneId = this.zone
    ): Grouped {
        val pending = tasks.filter { !isDone(it) }
        val completed = tasks.filter { isDone(it) }
            .sortedByDescending { doneAt(it) }
        val dated = pending
            .mapNotNull { task -> dueLocalDate(task, zone)?.let { it to task } }
            .groupBy({ it.first }, { it.second })
            .toSortedMap()
            .map { (date, list) -> DateGroup(date, list) }
        return Grouped(dated, completed)
    }

    /** 列表渲染顺序：日期头（MyDay 不画）→ 未完成 → 完成分隔 → 已完成。 */
    sealed interface Entry {
        data class DayHeader(val title: String, val count: Int) : Entry
        data class CompletedHeader(val count: Int) : Entry
        data class TaskItem(val task: Merger.Entity) : Entry
    }

    fun entries(grouped: Grouped, myDay: Boolean, today: LocalDate): List<Entry> = buildList {
        grouped.pending.forEach { group ->
            if (!myDay) add(Entry.DayHeader(dayTitle(group.date, today), group.tasks.size))
            group.tasks.forEach { add(Entry.TaskItem(it)) }
        }
        if (grouped.completed.isNotEmpty()) {
            add(Entry.CompletedHeader(grouped.completed.size))
            grouped.completed.forEach { add(Entry.TaskItem(it)) }
        }
    }

    fun doneAt(task: Merger.Entity): Long = (task.data["doneAt"] as? Number)?.toLong() ?: 0L
}
