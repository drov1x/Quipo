package app.quipo.desktop

import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import app.quipo.core.CourseLike
import app.quipo.core.Merger
import app.quipo.core.TimetableSettings
import app.quipo.core.coversWeek
import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.temporal.TemporalAdjusters
import java.time.temporal.WeekFields
import kotlin.math.ceil
import kotlin.math.roundToInt

/**
 * 时间轴布局：把某一天的日程摆进一条 00:00–24:00 的竖轴。
 *
 * 规则和安卓对齐：
 * - 5 分钟一档吸附；
 * - 有起止时间就按真实时长，没有就用“最小可读块高”（两行文字 + 内边距，不随缩放缩小）；
 * - 日期归属一律按 dueAt 的本地日期，startAt 只决定当天开始时刻（Q5）；
 * - 重叠的并排分列，列数由列宽决定，放不下的折叠进「＋N」；
 * - 已完成 / 已过去的灰化，并排时排后面让位。
 */
const val SLOT_MINUTES = 5
const val TOTAL_SLOTS = 24 * 60 / SLOT_MINUTES
private const val MINUTES_PER_DAY = 24 * 60

/** 只有时间点、没有起止区间的日程的“名义时长”（只用于溢出区间占位，不决定块高）。 */
private const val POINT_DURATION_MINUTES = 10

private val MinLaneWidth = 56.dp
const val MAX_LANES = 3

/** 块内标题的行高（与 TimelineView 的 11sp/13sp 标题样式一致）。 */
const val BLOCK_LINE_HEIGHT_SP = 13f

/** 最小可读高度要容纳的文字行数。 */
const val BLOCK_MIN_TEXT_LINES = 2

/** 块内上下内边距合计（绘制处 vertical = 3.dp × 2）。 */
val BlockVerticalPadding = 6.dp

/**
 * 最小可读块高 = 两行文字（按 fontScale 换算成 dp）+ 上下内边距。
 *
 * 刻意与 slotHeight/时间轴缩放无关：U02 引入缩放后仍复用同一函数，块高不会随 zoom 缩小。
 * 无结束时间的任务固定用这个高度；有真实结束时间的任务高度取“真实时长映射高度”与本值的较大者。
 */
fun minReadableBlockHeight(
    fontScale: Float = 1f,
    lineHeightSp: Float = BLOCK_LINE_HEIGHT_SP,
    lines: Int = BLOCK_MIN_TEXT_LINES,
    verticalPadding: Dp = BlockVerticalPadding
): Dp = (lineHeightSp * lines.coerceAtLeast(1) * fontScale.coerceAtLeast(0.1f)).dp + verticalPadding

fun laneCapacity(columnWidth: Dp): Int =
    (columnWidth / MinLaneWidth).toInt().coerceIn(1, MAX_LANES)

/** 课程独立泳道与任务的分隔留白。只有任务簇与课程在时间上重叠时，才让出这条泳道和间隔。 */
val TimelineCourseLaneGap = 4.dp

/** 即使窗口很窄，也给任务区预留的最小宽度；再窄时课程退成颜色条。 */
private val TimelineTaskAreaMinWidth = 44.dp

private val TimelineCourseLaneStripWidth = 6.dp
private val TimelineCourseLaneMaxWidth = 88.dp
private val TimelineCourseLaneTextMinWidth = 30.dp
private val TimelineCourseLaneFullTextMinWidth = 56.dp

enum class TimelineCourseTextMode {
    /** 只见课程颜色的细竖条，不画字；名称仍通过 semantics 提供。 */
    STRIP,
    /** 只画一行课名。 */
    SINGLE_LINE,
    /** 可画多行课名；日/三日视图还有空间时补教室/教师。 */
    FULL
}

/**
 * 某一天列的课程/任务重叠分区（全部基于已扣掉列两侧内边距的可用宽）。
 *
 * 课程原先先画在整列底层，任务随后也按整列分列，重叠时课程会被完全盖住。
 * 两侧同时存在时，课程占左侧自适应泳道，重叠任务簇从 [taskAreaOffsetX] 开始、容量只看
 * [taskAreaWidth]。**没课时任务簇不使用这份分区，而是用整列从 x=0 起满宽**（见
 * [timelineClusterTaskArea]）。无论窗口多窄，三者相加都不超过可用宽，不把任务挤出列外。
 */
data class TimelineColumnGeometry(
    val availableWidth: Dp,
    val courseLaneWidth: Dp,
    val taskAreaOffsetX: Dp,
    val taskAreaWidth: Dp
)

fun timelineColumnGeometry(columnWidth: Dp): TimelineColumnGeometry {
    val width = columnWidth.coerceAtLeast(0.dp)
    val desiredLane = when {
        width < 96.dp -> TimelineCourseLaneStripWidth
        width < 140.dp -> width * 0.28f
        else -> minOf(TimelineCourseLaneMaxWidth, width * 0.38f)
    }
    // 极窄列保底留给任务至少 44dp；正常列宽（>=56dp）课程条仍完整显示 6dp。
    val maxLane = (width - TimelineCourseLaneGap - TimelineTaskAreaMinWidth).coerceAtLeast(0.dp)
    val lane = minOf(desiredLane, maxLane).coerceAtLeast(0.dp)
    // 连课程条都放不下（lane=0）时不再留 gap；否则 gap 也不越出列宽。
    val gap = if (lane <= 0.dp) 0.dp else minOf(TimelineCourseLaneGap, (width - lane).coerceAtLeast(0.dp))
    return TimelineColumnGeometry(
        availableWidth = width,
        courseLaneWidth = lane,
        taskAreaOffsetX = lane + gap,
        taskAreaWidth = (width - lane - gap).coerceAtLeast(0.dp)
    )
}

fun timelineCourseLaneWidth(columnWidth: Dp): Dp = timelineColumnGeometry(columnWidth).courseLaneWidth
fun timelineTaskAreaOffsetX(columnWidth: Dp): Dp = timelineColumnGeometry(columnWidth).taskAreaOffsetX
fun timelineTaskAreaWidth(columnWidth: Dp): Dp = timelineColumnGeometry(columnWidth).taskAreaWidth

/** 任务泳道/溢出 chip 的左侧坐标；同一簇内按 lane 向右排，不能越过该簇分区的左边界。 */
fun timelineTaskLaneX(taskStartX: Dp, laneWidth: Dp, lane: Int): Dp =
    taskStartX + laneWidth * lane.coerceAtLeast(0)

/** 「⋯N」溢出 chip 宽度：沿用半列/最少20dp，但必须收在任务区右边界内，不能顶出当天列。 */
fun timelineOverflowChipWidth(taskAreaWidth: Dp, laneWidth: Dp, laneCount: Int): Dp {
    val occupied = laneWidth * laneCount.coerceAtLeast(0)
    val remaining = (taskAreaWidth - occupied).coerceAtLeast(1.dp)
    return minOf((laneWidth * 0.5f).coerceAtLeast(20.dp), remaining)
}

/** 时间轴上的槽位半开区间 [startSlot, endSlotExclusive)。 */
data class TimelineSlotSpan(val startSlot: Int, val endSlotExclusive: Int)

/** 把课程的真实分钟映射到与时间轴块相同的 5 分钟显示槽（起点向下、终点向上取整）。 */
fun timelineCourseSlotSpan(startMinute: Int, endMinute: Int): TimelineSlotSpan {
    val start = (startMinute.coerceIn(0, MINUTES_PER_DAY - 1) / SLOT_MINUTES).coerceIn(0, TOTAL_SLOTS - 1)
    val span = ((endMinute - startMinute + SLOT_MINUTES - 1) / SLOT_MINUTES).coerceAtLeast(1)
    return TimelineSlotSpan(start, (start + span).coerceAtMost(TOTAL_SLOTS))
}

fun timelineSlotSpansOverlap(a: TimelineSlotSpan, b: TimelineSlotSpan): Boolean =
    a.startSlot < a.endSlotExclusive &&
        b.startSlot < b.endSlotExclusive &&
        a.startSlot < b.endSlotExclusive &&
        b.startSlot < a.endSlotExclusive

/** 某个任务簇实际可用的水平区域。 */
data class TimelineTaskArea(val startX: Dp, val width: Dp)

/**
 * K36 的核心修正：课程泳道只在**该任务簇的显示时间与至少一节课重叠**时占位。
 *
 * - 没有课程与这个簇相交：任务区就是整列，从 x=0 起拿回全部宽度；
 * - 有课程相交：课程占左侧自适应 lane + gap，整个簇留在这个簇的剩余区域内分列；
 * - 下一组不重叠的任务簇重新调用本函数，课程结束后自动恢复整列满宽。
 *
 * 课程块本身仍统一画在左侧课程泳道（宽度由 [timelineColumnGeometry] 决定），
 * 不因为这一刻有没有任务而改变位置。本函数只决定任务簇的可用水平区域。
 */
fun timelineClusterTaskArea(
    columnWidth: Dp,
    clusterStartSlot: Int,
    clusterEndSlotExclusive: Int,
    courseSpans: List<TimelineSlotSpan>
): TimelineTaskArea {
    val fullWidth = columnWidth.coerceAtLeast(0.dp)
    val cluster = TimelineSlotSpan(clusterStartSlot, clusterEndSlotExclusive)
    val overlapsCourse = courseSpans.any { timelineSlotSpansOverlap(cluster, it) }
    if (!overlapsCourse) return TimelineTaskArea(startX = 0.dp, width = fullWidth)
    val geometry = timelineColumnGeometry(fullWidth)
    return TimelineTaskArea(startX = geometry.taskAreaOffsetX, width = geometry.taskAreaWidth)
}

/** 课程泳道文字模式由真实泳道宽决定（不是由整列宽猜）。 */
fun timelineCourseTextMode(laneWidth: Dp): TimelineCourseTextMode = when {
    laneWidth < TimelineCourseLaneTextMinWidth -> TimelineCourseTextMode.STRIP
    laneWidth < TimelineCourseLaneFullTextMinWidth -> TimelineCourseTextMode.SINGLE_LINE
    else -> TimelineCourseTextMode.FULL
}

fun minSpanSlots(slotHeight: Dp, minBlockHeight: Dp): Int =
    ceil((minBlockHeight / slotHeight).toDouble()).toInt().coerceAtLeast(1)

/**
 * 周表头的确定高度：基准 80dp，随字体缩放增长但封顶 1.6 倍（128dp）。
 *
 * 必须是**有界**高度：表头内部的一天一格用了 `fillMaxHeight()`，若只给
 * `heightIn(min = …)`，Row 会被撑满整个视图高度，时间轴 weight(1f) 变成 0 高，
 * 整页只剩表头（2026-12-22 用户截图 K24 的根因）。
 */
fun weekHeaderHeight(fontScale: Float): Dp = 80.dp * fontScale.coerceIn(1f, 1.6f)

/**
 * 绘制/命中用的起始档位：保证整块（[spanSlots] 档）落在 24:00 以内。
 *
 * 日终任务按真实开始时刻画满最小可读高度会越出轴底，截断又会把块高压回不可读。
 * 这里只回移**视觉/命中**起点；逻辑真实开始时刻仍由 [timelineDaySpan] 保留，
 * 用于「是否已过去」、溢出区间归属与详情。与 Android `visibleTimelineStartSlot` 同义。
 */
fun visibleTimelineStartSlot(startSlot: Int, spanSlots: Int): Int =
    startSlot.coerceIn(0, (TOTAL_SLOTS - spanSlots).coerceAtLeast(0))

// ---------------- 跨天片段（Q1/K15） ----------------

/** 一条日程在某一自然日的时间段（分钟，0–1440）。 */
data class TimelineDaySpan(
    val date: LocalDate,
    val startMinute: Int,
    val endMinute: Int
)

/**
 * 一条日程在 due 日当天的时间段。
 *
 * 与 Android `timelineDaySpan` 同口径：
 * - 日期归属一律按 dueAt 的本地日期（无 dueAt 才退回 startAt）；
 * - startAt 在 due 日当天时提供开始时/分；**已经开始于更早一天时，当天这一段从 00:00 起**；
 * - endAt 跨到次日及以后时截到当天 24:00；end 早于 due 日或 end<=start 时安全退化为 5 分钟；
 * - 没有结束时间时 endMinute 只是占位，不参与「是否已过去」判定。
 */
fun timelineDaySpan(task: Merger.Entity, zone: ZoneId = ZoneId.systemDefault()): TimelineDaySpan? {
    val dueMs = (task.data["dueAt"] as? Number)?.toLong()
        ?: (task.data["startAt"] as? Number)?.toLong()
        ?: return null
    val dueLocal = Instant.ofEpochMilli(dueMs).atZone(zone)
    val date = dueLocal.toLocalDate()
    val startLocal = (task.data["startAt"] as? Number)?.toLong()
        ?.let { Instant.ofEpochMilli(it).atZone(zone) }
    val startMinute = when {
        startLocal == null -> dueLocal.hour * 60 + dueLocal.minute
        startLocal.toLocalDate().isBefore(date) -> 0
        else -> startLocal.hour * 60 + startLocal.minute
    }
    val endAt = (task.data["endAt"] as? Number)?.toLong()
    val endMinute = if (endAt != null) {
        val endLocal = Instant.ofEpochMilli(endAt).atZone(zone)
        when {
            endLocal.toLocalDate().isAfter(date) -> MINUTES_PER_DAY
            endLocal.toLocalDate().isBefore(date) ->
                (startMinute + SLOT_MINUTES).coerceAtMost(MINUTES_PER_DAY)
            else -> {
                val minute = endLocal.hour * 60 + endLocal.minute
                if (minute > startMinute) minute
                else (startMinute + SLOT_MINUTES).coerceAtMost(MINUTES_PER_DAY)
            }
        }
    } else {
        (startMinute + POINT_DURATION_MINUTES).coerceAtMost(MINUTES_PER_DAY)
    }
    return TimelineDaySpan(date, startMinute, endMinute)
}

/**
 * 一条日程在时间轴上占的全部自然日分段（最多两段）。
 *
 * 用户 00:40 对 Q1 的裁决：跨天日程除 due 日当天片段外，**次日也画剩余段**，
 * 画到 `min(endAt, 次日 24:00)`；不向第三日延伸。次日段只是视觉溢出：
 * - 仍属于原 dueAt 任务（同一个 id、同一次点击/完成/提醒）；
 * - 不进入次日的列表、统计或重复计数（那些仍按 dueAt 归日）；
 * - 没有结束时间、或结束不在 due 日之后时，只有 due 日一段。
 */
fun timelineDaySegments(task: Merger.Entity, zone: ZoneId = ZoneId.systemDefault()): List<TimelineDaySpan> {
    val primary = timelineDaySpan(task, zone) ?: return emptyList()
    val endAt = (task.data["endAt"] as? Number)?.toLong() ?: return listOf(primary)
    val end = Instant.ofEpochMilli(endAt).atZone(zone)
    if (!end.toLocalDate().isAfter(primary.date)) return listOf(primary)

    val nextDate = primary.date.plusDays(1)
    val endMinute = if (end.toLocalDate().isAfter(nextDate)) {
        MINUTES_PER_DAY
    } else {
        end.hour * 60 + end.minute
    }
    if (endMinute <= 0) return listOf(primary)
    return listOf(primary, TimelineDaySpan(nextDate, 0, endMinute))
}

/**
 * 时间轴主段是否允许竖直拖拽。
 *
 * 只在 startAt 与 dueAt 同一本地日（或缺失）时允许：跨午夜已开始的任务用
 * [movedTaskTimes] 平移会把结束时间一起挪错，次日剩余段本来也不可拖。
 */
fun timelineTaskDraggable(task: Merger.Entity, zone: ZoneId = ZoneId.systemDefault()): Boolean {
    val startMs = (task.data["startAt"] as? Number)?.toLong() ?: return true
    val dueMs = (task.data["dueAt"] as? Number)?.toLong() ?: return true
    val startDay = Instant.ofEpochMilli(startMs).atZone(zone).toLocalDate()
    val dueDay = Instant.ofEpochMilli(dueMs).atZone(zone).toLocalDate()
    return startDay == dueDay
}

// ---------------- 周窗口（Q2，与 Android 现行逻辑一致） ----------------

/** 首次进入周视图/点「今天」：今天固定在第二列，窗口 = 今天−1 … 今天+5。 */
fun rollingWeekStart(today: LocalDate): LocalDate = today.minusDays(1)

/** 自然周（周一）首日。 */
fun naturalWeekStart(date: LocalDate): LocalDate =
    date.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY))

/**
 * 周视图「‹」：与 Android 相同。
 * 当前窗口已经是自然周（周一起）就退一整周；否则先回到窗口首日所在自然周的周一。
 */
fun weekBackward(windowStart: LocalDate): LocalDate {
    val monday = naturalWeekStart(windowStart)
    return if (monday == windowStart) monday.minusWeeks(1) else monday
}

/**
 * 周视图「›」：与 Android 相同。
 * 当前窗口已经是自然周就进一整周；否则先到窗口最后一天所在自然周的周一。
 */
fun weekForward(windowStart: LocalDate): LocalDate {
    val monday = naturalWeekStart(windowStart.plusDays(6))
    return if (monday == windowStart) monday.plusWeeks(1) else monday
}

/** 7 天窗口的日期列表。 */
fun weekDays(windowStart: LocalDate): List<LocalDate> = (0L..6L).map { windowStart.plusDays(it) }

/**
 * 视图日期锚点（选中日 / 周窗口 / 月锚点）及事件语义。
 *
 * 与 Android 对照：
 * - 手动翻周只改周窗口，不改选中日（Android `MonthScreen.kt:280-288`）；
 * - 跨天无条件重置为今天并重置周窗口（Android `refreshMonthDateForNewDay`）；
 * - 切模式严格照 Android：只有进周视图会重置周窗口为今天−1，选中日和各月锚点都不改。
 */
data class ViewAnchors(
    val selected: LocalDate,
    val weekStart: LocalDate,
    val monthAnchor: LocalDate
) {
    /** 翻周：只挪周窗口（自然周/滚动窗规则见 [weekBackward]/[weekForward]）。 */
    fun onWeekPage(forward: Boolean): ViewAnchors =
        copy(weekStart = if (forward) weekForward(weekStart) else weekBackward(weekStart))

    /** 点「今天」：选中今天，周窗口回到今天第二列，月锚点回到本月。 */
    fun onToday(today: LocalDate): ViewAnchors =
        ViewAnchors(today, rollingWeekStart(today), monthAnchorOf(today))

    /** 跨天：与 Android 一致，无条件重置为新的今天并重置周窗口。 */
    fun onNewDay(today: LocalDate): ViewAnchors = onToday(today)

    /**
     * 切模式（严格照 Android `ScheduleViewModel.setViewMode`）：
     * - 周：只把周窗口重置为今天−1 的滚动窗，**不改 selected**；selected 可以不在窗口内，左栏照常显示它；
     * - 月/三日：不动 selected、不动月锚点（Android 进月视图不重置月份）。
     */
    fun onSwitchMode(mode: TimelineMode, today: LocalDate): ViewAnchors = when (mode) {
        TimelineMode.WEEK -> copy(weekStart = rollingWeekStart(today))
        TimelineMode.MONTH, TimelineMode.THREE -> this
    }
}

// ---------------- 月网格 ----------------

/** 某月 1 日（月锚点）。 */
fun monthAnchorOf(date: LocalDate): LocalDate = date.withDayOfMonth(1)

/** 月网格首格：当月 1 日所在自然周的周一。 */
fun monthGridStart(month: LocalDate): LocalDate =
    month.withDayOfMonth(1).with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY))

/** 月网格行数：覆盖整月所需周数，最少 5 行。 */
fun monthGridWeeks(month: LocalDate): Int {
    val first = month.withDayOfMonth(1)
    return ((((first.dayOfWeek.value - 1) + first.lengthOfMonth()) + 6) / 7).coerceAtLeast(5)
}

/** 月格是否属于当前展示月份（同时比较年月，避免相邻年同月误判）。 */
fun inDisplayedMonth(day: LocalDate, month: LocalDate): Boolean =
    day.year == month.year && day.month == month.month

/** 5 分钟粒度（SLOT_MINUTES）内的可拖范围：00:00–23:55。 */
const val LAST_DRAGGABLE_MINUTE = 24 * 60 - SLOT_MINUTES

fun clampDraggedMinute(minute: Int): Int = minute.coerceIn(0, LAST_DRAGGABLE_MINUTE)

/**
 * 竖直拖拽的像素位移 → 分钟增量（5 分钟吸附）。
 *
 * [slotPx] 是“一档（5 分钟）”的像素高，已经含时间轴 zoom；先按档位取整，再乘 5。
 * 旧实现多除了一次 [SLOT_MINUTES]，实际只移动了应有距离的 1/5。
 */
fun draggedMinuteDelta(dragDyPx: Float, slotPx: Float): Int =
    if (slotPx <= 0f) 0 else (dragDyPx / slotPx).roundToInt() * SLOT_MINUTES

/** 拖拽后的时间字段（dueAt/startAt/endAt）。 */
data class MovedTaskTimes(val dueAt: Long, val startAt: Long, val endAt: Long?)

/**
 * 时间轴竖直拖拽（只改时刻、不改日期）后的字段。
 *
 * 与 Q5 一致：日期以 dueAt 为准；startAt 只表示当天开始时刻。
 * - startAt 与 dueAt 同一天（正常路径 startAt=dueAt）：dueAt/startAt 一起挪到新时刻；
 * - startAt 在别的日期（异常数据）：不动 dueAt，只把 startAt 归到 dueAt 当天的新时刻；
 * - endAt 原本晚于开始时间：整体平移同样偏移；否则原样保留，不静默删除。
 */
fun movedTaskTimes(
    dueAtMs: Long,
    startAtMs: Long?,
    endAtMs: Long?,
    newMinute: Int,
    zone: ZoneId = ZoneId.systemDefault()
): MovedTaskTimes {
    val dueLocal = Instant.ofEpochMilli(dueAtMs).atZone(zone)
    val day = dueLocal.toLocalDate()
    val anchorMs = startAtMs ?: dueAtMs
    val anchorLocal = Instant.ofEpochMilli(anchorMs).atZone(zone)
    // Q5 统一：startAt 的时/分落到 dueAt 当天；保留 due 与 start 的相对偏移。
    val startMinute = anchorLocal.hour * 60 + anchorLocal.minute
    val offset = (dueLocal.hour * 60 + dueLocal.minute) - startMinute
    // 偏移必须能在一天内实现，否则下限会大于上限：此时不保留该偏移，due 留在原时刻，start 自由移动。
    val offsetFits = offset in -LAST_DRAGGABLE_MINUTE..LAST_DRAGGABLE_MINUTE
    val target: Int
    val newDueMinute: Int
    if (offsetFits) {
        // 夹取新开始时刻，保证 dueAt 仍落在同一天（0:00–23:55）。
        target = clampDraggedMinute(newMinute)
            .coerceIn(maxOf(0, -offset), minOf(LAST_DRAGGABLE_MINUTE, LAST_DRAGGABLE_MINUTE - offset))
        newDueMinute = target + offset
    } else {
        target = clampDraggedMinute(newMinute)
        newDueMinute = dueLocal.hour * 60 + dueLocal.minute
    }
    val newStart = day.atTime(target / 60, target % 60).atZone(zone).toInstant().toEpochMilli()
    val newDue = day.atTime(newDueMinute / 60, newDueMinute % 60).atZone(zone).toInstant().toEpochMilli()
    val newEnd = when {
        endAtMs == null -> null
        // 保留与开始时间的相对时长；异常 startAt 跨日时也不会把结束时间留在开始之前。
        endAtMs > anchorMs -> newStart + (endAtMs - anchorMs)
        else -> endAtMs
    }
    return MovedTaskTimes(newDue, newStart, newEnd)
}

data class TimelineBlock(
    val task: Merger.Entity,
    val startSlot: Int,
    val slotSpan: Int,
    /** >= 0 展示在第几列；-1 表示被折叠。 */
    val lane: Int,
    val past: Boolean
) {
    val collapsed: Boolean get() = lane < 0
}

data class TimelineCluster(
    val blocks: List<TimelineBlock>,
    val startSlot: Int,
    val endSlot: Int,
    val laneCount: Int
) {
    val hasCollapsed: Boolean get() = blocks.any { it.collapsed }
    val collapsedCount: Int get() = blocks.count { it.collapsed }
}

fun layoutTimeline(
    tasks: List<Merger.Entity>,
    date: LocalDate,
    nowMinute: Int,
    capacity: Int,
    minSpan: Int,
    today: LocalDate = LocalDate.now(),
    /**
     * 可选：每个重叠簇实际可用的列数。视图用它在“与课程重叠的簇”里扣掉课程泳道；
     * 不传时保持旧的整列统一容量（纯布局单测/其它调用不需要知道课程）。
     */
    capacityFor: ((startSlot: Int, endSlotExclusive: Int) -> Int)? = null
): List<TimelineCluster> {
    val zone = ZoneId.systemDefault()

    data class Event(val task: Merger.Entity, val start: Int, val end: Int, val past: Boolean)

    val events = tasks.mapNotNull { task ->
        // Q5：日期归属只看 dueAt 的本地日期；跨天时段由 timelineDaySpan 统一裁到当天。
        val daySpan = timelineDaySpan(task, zone) ?: return@mapNotNull null
        if (daySpan.date != date) return@mapNotNull null
        val snapped = (daySpan.startMinute / SLOT_MINUTES) * SLOT_MINUTES
        val realStartSlot = (snapped / SLOT_MINUTES).coerceIn(0, TOTAL_SLOTS - 1)
        val spanByTime = ((daySpan.endMinute - daySpan.startMinute + SLOT_MINUTES - 1) /
            SLOT_MINUTES).coerceAtLeast(1)
        val span = maxOf(spanByTime, minSpan).coerceAtMost(TOTAL_SLOTS)
        // 日终：起点回移，保证块完整可读；真实时刻仍用 realStartSlot。
        val startSlot = visibleTimelineStartSlot(realStartSlot, span)
        val endSlot = (startSlot + span).coerceAtMost(TOTAL_SLOTS)

        // “已过去”用真实开始/结束时刻判断，不用吸附后的槽位。
        // 无结束时间 = 点事件，到达精确开始时刻即过去；跨天时当天结束已截到 24:00。
        val pastMinute = if ((task.data["endAt"] as? Number) != null) daySpan.endMinute else daySpan.startMinute
        val past = isDone(task) || date.isBefore(today) ||
            (date == today && nowMinute >= pastMinute)

        Event(task, startSlot, endSlot, past)
    }.sortedBy { it.start }

    if (events.isEmpty()) return emptyList()

    // 1. 按重叠切簇
    val groups = mutableListOf<MutableList<Event>>()
    var groupEnd = -1
    events.forEach { event ->
        if (groups.isEmpty() || event.start >= groupEnd) {
            groups += mutableListOf(event)
            groupEnd = event.end
        } else {
            groups.last() += event
            groupEnd = maxOf(groupEnd, event.end)
        }
    }

    // 2. 簇内贪心分列（未过去、开始早的优先）
    return groups.map { group ->
        val ranked = group.sortedWith(compareBy({ it.past }, { it.start }))
        val allowedLanes = (capacityFor?.invoke(group.minOf { it.start }, group.maxOf { it.end }) ?: capacity)
            .coerceAtLeast(1)
        val laneEnds = IntArray(allowedLanes) { -1 }
        var laneCount = 1
        val blocks = ranked.map { event ->
            val lane = (0 until allowedLanes).firstOrNull { laneEnds[it] <= event.start }
            if (lane == null) {
                TimelineBlock(event.task, event.start, event.end - event.start, -1, event.past)
            } else {
                laneEnds[lane] = event.end
                laneCount = maxOf(laneCount, lane + 1)
                TimelineBlock(event.task, event.start, event.end - event.start, lane, event.past)
            }
        }
        TimelineCluster(
            blocks = blocks,
            startSlot = group.minOf { it.start },
            endSlot = group.maxOf { it.end },
            laneCount = laneCount
        )
    }.sortedBy { it.startSlot }
}

// ---------------- 跨天次日剩余段（独立布局） ----------------

/**
 * 次日剩余段的布局结果。
 *
 * 与 due 日主段**分开计算**：次日段不占主段的并排列、不改变主段的列宽/折叠，
 * 只在同一列里按自己的列数叠放。这样跨天视觉溢出不会影响次日列表、计数或主段样式。
 */
data class TimelineContinuationLayout(
    val blocks: List<TimelineBlock>,
    val laneCount: Int
)

/**
 * 把「前一天 due、跨到 [date]」的剩余段摆到 [date] 列上（从 00:00 画到剩余段结束）。
 *
 * 入参 [tasks] 应是前一天 due 的任务（调用方传 `tasksByDay[date - 1]`），不是当天的任务：
 * 否则会在次日列表里重复出现同一条任务。列数只在本组剩余段之间贪心分配，
 * 溢出时叠到最早空出的列，不影响当天主段的布局。先画剩余段、后画主段，
 * 重叠时主段在上，这是有意的视觉层次而不是重复条目。
 */
fun layoutTimelineContinuations(
    tasks: List<Merger.Entity>,
    date: LocalDate,
    nowMinute: Int,
    capacity: Int,
    minSpan: Int = 1,
    today: LocalDate = LocalDate.now(),
    zone: ZoneId = ZoneId.systemDefault(),
    /** 与主段同一口径：视图可按这一组剩余段是否撞上课程，决定是否扣掉课程泳道。 */
    capacityFor: ((startSlot: Int, endSlotExclusive: Int) -> Int)? = null
): TimelineContinuationLayout {
    data class Event(val task: Merger.Entity, val start: Int, val end: Int, val past: Boolean)

    val events = tasks.mapNotNull { task ->
        val segment = timelineDaySegments(task, zone).getOrNull(1)?.takeIf { it.date == date }
            ?: return@mapNotNull null
        val spanByTime = ((segment.endMinute + SLOT_MINUTES - 1) / SLOT_MINUTES).coerceAtLeast(1)
        val span = maxOf(spanByTime, minSpan).coerceAtMost(TOTAL_SLOTS)
        // 与主段同一套过去判定：次日段按它在次日的真实结束时刻。
        val past = isDone(task) || date.isBefore(today) ||
            (date == today && nowMinute >= segment.endMinute)
        Event(task, 0, span, past)
    }.sortedBy { it.start }
    if (events.isEmpty()) return TimelineContinuationLayout(emptyList(), 1)

    // 所有次日剩余段都从 00:00 起，是一个整体组；若其中最长的段碰到早晨课程，
    // 整组让出左侧课程泳道。没有碰到课程时仍用整列容量。
    val lanes = (capacityFor?.invoke(0, events.maxOf { it.end }) ?: capacity).coerceAtLeast(1)
    val laneEnds = IntArray(lanes) { -1 }
    var laneCount = 1
    val blocks = events.map { event ->
        val free = (0 until lanes).firstOrNull { laneEnds[it] <= event.start }
            ?: laneEnds.indices.minBy { laneEnds[it] }
        laneEnds[free] = maxOf(laneEnds[free], event.end)
        laneCount = maxOf(laneCount, free + 1)
        TimelineBlock(event.task, event.start, event.end - event.start, free, event.past)
    }
    return TimelineContinuationLayout(blocks, laneCount)
}

// ---------------- 首帧定位 / 缩放（K16） ----------------

/** 时间轴缩放下限/上限（与 ± 按钮、Ctrl+滚轮一致）。 */
const val TIMELINE_MIN_ZOOM = 0.6f
const val TIMELINE_MAX_ZOOM = 2.6f

/**
 * 首次进入时间轴时按视口高度铺满 [focusMinutes]（周/三日 5h、日 8h）所需的缩放。
 *
 * 纯函数：用首帧就能拿到的视口高度直接算出初值，避免「先按 1.0 画一帧、再跳」。
 */
fun initialTimelineZoom(viewportPx: Int, baseSlotPx: Float, focusMinutes: Int): Float {
    if (viewportPx <= 0 || baseSlotPx <= 0f || focusMinutes <= 0) return 1f
    val focusSlots = focusMinutes / SLOT_MINUTES
    if (focusSlots <= 0) return 1f
    val desiredSlotPx = viewportPx.toFloat() / focusSlots
    return (desiredSlotPx / baseSlotPx).coerceIn(TIMELINE_MIN_ZOOM, TIMELINE_MAX_ZOOM)
}

/**
 * 首次进入时间轴时的初始滚动像素：定位到「现在 − [leadMinutes]」，并夹进可滚范围。
 *
 * 直接作为 `rememberScrollState(initial = ...)` 的初值，首帧就在正确位置，
 * 不再先显示 0 点再 `scrollTo` 跳过去（K16/M-U02-11）。
 */
fun initialTimelineScrollPx(
    zoom: Float,
    baseSlotPx: Float,
    viewportPx: Int,
    nowMinute: Int,
    leadMinutes: Int = 120
): Int {
    if (viewportPx <= 0 || baseSlotPx <= 0f || zoom <= 0f) return 0
    val slotPx = baseSlotPx * zoom
    val max = (slotPx * TOTAL_SLOTS - viewportPx).coerceAtLeast(0f)
    if (max <= 0f) return 0
    val targetMinutes = (nowMinute - leadMinutes).coerceAtLeast(0)
    val targetPx = (targetMinutes / SLOT_MINUTES) * slotPx
    return targetPx.coerceIn(0f, max).toInt()
}

/**
 * 缩放后保持视口中心不动的新滚动位置。
 *
 * [oldScroll] 是缩放前的像素偏移，[viewportPx] 是可视高度；不做指针锚定（桌面滚轮位置
 * 不总是可知），只保证视野中心大致停在原来的时间点，避免改 slotHeight 时突然跳走。
 */
fun zoomAnchoredScroll(
    oldScroll: Int,
    viewportPx: Int,
    oldZoom: Float,
    newZoom: Float,
    maxScroll: Int
): Int {
    if (oldZoom <= 0f || newZoom <= 0f) return oldScroll.coerceIn(0, maxScroll.coerceAtLeast(0))
    val center = oldScroll + viewportPx / 2f
    val target = center * (newZoom / oldZoom) - viewportPx / 2f
    return target.coerceIn(0f, maxScroll.coerceAtLeast(0).toFloat()).toInt()
}

// ---------------- 月锚翻页（M-U02-20） ----------------

/** 翻月后的月锚与选中日：目标月仍含选中日则保留，否则选中日移到目标月 1 日。 */
data class MonthPage(val anchor: LocalDate, val selected: LocalDate)

fun monthPageAfter(currentAnchor: LocalDate, selected: LocalDate, delta: Int): MonthPage {
    val target = monthAnchorOf(currentAnchor).plusMonths(delta.toLong())
    val keep = selected.year == target.year && selected.month == target.month
    return MonthPage(target, if (keep) selected else target)
}

// ---------------- 溢出指示条 ----------------

/** 溢出「⋯/＋N」指示条高度：固定一小段，不再与整个 cluster 等高（否则像第二条任务）。 */
val TimelineOverflowChipHeight = 36.dp

fun timelineOverflowChipHeight(clusterHeight: Dp): Dp =
    minOf(TimelineOverflowChipHeight, clusterHeight).coerceAtLeast(0.dp)

/** 溢出指示条锚在 cluster 起始时间，而不是簇的垂直中心。 */
fun timelineOverflowChipTop(startSlot: Int, slotHeight: Dp): Dp = slotHeight * startSlot

// ---------------- 课程只读块 ----------------

/** 课程在时间轴上的一块只读占用（分钟，0–1440）。 */
data class TimelineCourseBlock(
    val course: CourseLike,
    val startMinute: Int,
    val endMinute: Int
)

/**
 * 某天要画的课程块：只取本周有课、且当天星期匹配的课程，用课表节次时间映射。
 *
 * 复用课表现有口径：学校周次（[coversWeek] + 当前周）、周末开关（[TimetableSettings.showWeekends]）、
 * 学期范围。不生成任务、不参与任务分列/拖拽/完成。课表数据缺失时返回空列表，不影响视图。
 */
fun courseBlocksForDay(
    courses: List<CourseLike>,
    settings: TimetableSettings,
    date: LocalDate
): List<TimelineCourseBlock> {
    val weekday = date.dayOfWeek.value
    if (!settings.showWeekends && weekday > 5) return emptyList()
    if (settings.isBeforeSemester(date) || settings.isAfterSemester(date)) return emptyList()
    val week = settings.weekOf(date)
    return courses
        .filter { it.weekday == weekday && coversWeek(it.weeks, week) }
        .mapNotNull { course ->
            val start = settings.periods.getOrNull(course.startPeriod - 1) ?: return@mapNotNull null
            val end = settings.periods.getOrNull(course.endPeriod - 1) ?: return@mapNotNull null
            if (end.endMinute <= start.startMinute) return@mapNotNull null
            TimelineCourseBlock(course, start.startMinute, end.endMinute)
        }
        .sortedBy { it.startMinute }
}

// ---------------- 页头 / 周条信息 ----------------

/** ISO 周号（周一为一周开始，与视图周起始一致）。 */
fun weekOfYear(date: LocalDate): Int = date.get(WeekFields.ISO.weekOfWeekBasedYear())

/**
 * 7 天窗口的展示周号：取窗口内出现天数最多的 ISO 周。
 *
 * 首次进入的滚动窗是 today−1…today+5（今天在第二列）：今天为周一时窗口从周日开始，
 * 直接取 first() 会差一周；按多数日取才与用户看到的“这周”一致。
 */
fun windowWeekOfYear(days: List<LocalDate>): Int =
    days.groupingBy { weekOfYear(it) }.eachCount()
        .maxWithOrNull(compareBy({ it.value }, { -it.key }))?.key
        ?: weekOfYear(days.first())

private fun rangeText(days: List<LocalDate>): String {
    val first = days.first()
    val last = days.last()
    return if (first.year != last.year) {
        "${first.year}年${first.monthValue}月${first.dayOfMonth}日 – " +
            "${last.year}年${last.monthValue}月${last.dayOfMonth}日"
    } else {
        "${first.monthValue}月${first.dayOfMonth}日 – ${last.monthValue}月${last.dayOfMonth}日"
    }
}

/**
 * 页头主标题：日期/范围为主（M-U02-01）。
 * 周视图补「第N周」，跨年补年份；月视图「YYYY年M月」。模块名降为副标题。
 */
fun viewRangeTitle(mode: TimelineMode, days: List<LocalDate>, monthAnchor: LocalDate): String =
    when (mode) {
        TimelineMode.WEEK -> "第${windowWeekOfYear(days)}周 · ${rangeText(days)}"
        TimelineMode.THREE -> rangeText(days)
        TimelineMode.MONTH -> "${monthAnchor.year}年${monthAnchor.monthValue}月"
    }

/** 周条/月格用的最高未完成象限（序号最小者）；全部完成或为空时返回 null。 */
fun highestPendingQuadrant(tasks: List<Merger.Entity>): Int? =
    tasks.filter { !isDone(it) }.minOfOrNull { quadrantIndex(it) }

/**
 * 月格一格的紧凑条目排布：未完成在前，已完成在后并用分隔线隔开，超出的进「＋N」。
 *
 * 与左栏/B1 `ScheduleCards.group` 同一口径（未完成按时间、已完成按 doneAt 降序），
 * 只是月格空间小，需要限制条目数；[hiddenCount] 保证不丢任务（可由 ＋N 溢出列表查看）。
 */
data class MonthCellLayout(
    val pending: List<Merger.Entity>,
    val completed: List<Merger.Entity>,
    val showCompletedDivider: Boolean,
    val hiddenCount: Int
)

fun monthCellLayout(tasks: List<Merger.Entity>, chipLimit: Int): MonthCellLayout {
    val limit = chipLimit.coerceAtLeast(1)
    val grouped = ScheduleCards.group(tasks)
    val pending = grouped.pending.flatMap { it.tasks }.sortedBy {
        (it.data["startAt"] as? Number)?.toLong()
            ?: (it.data["dueAt"] as? Number)?.toLong() ?: 0L
    }
    val completed = grouped.completed
    val visiblePending = pending.take(limit)
    val remaining = limit - visiblePending.size
    val showDivider = completed.isNotEmpty() && visiblePending.isNotEmpty() && remaining >= 2
    val completedSlots = when {
        visiblePending.isEmpty() -> remaining
        showDivider -> remaining - 1
        else -> 0
    }
    val visibleCompleted = completed.take(completedSlots)
    return MonthCellLayout(
        pending = visiblePending,
        completed = visibleCompleted,
        showCompletedDivider = showDivider,
        hiddenCount = tasks.size - visiblePending.size - visibleCompleted.size
    )
}

/**
 * 按 dueAt 本地日归组（与 Android `tasksByDueDay` 同义）。
 *
 * 跨天次日剩余段只是视觉延展，不会在这里多出一条：一个任务只进它 dueAt 的那一天，
 * 次日列表/计数/统计仍只认原 dueAt。
 */
fun tasksByDueDay(
    tasks: List<Merger.Entity>,
    zone: ZoneId = ZoneId.systemDefault()
): Map<LocalDate, List<Merger.Entity>> = tasks.mapNotNull { task ->
    val ms = (task.data["dueAt"] as? Number)?.toLong() ?: return@mapNotNull null
    Instant.ofEpochMilli(ms).atZone(zone).toLocalDate() to task
}.groupBy({ it.first }, { it.second })

// ---------------- 会话内状态保持（M-U02-02） ----------------

/** 视图页在应用会话内保持的状态快照；离开视图页再回来不丢。 */
data class TimelineSessionSnapshot(
    val mode: TimelineMode,
    val selected: LocalDate,
    val threeCenter: LocalDate,
    val weekStart: LocalDate,
    val monthAnchor: LocalDate,
    val today: LocalDate
)

/**
 * 恢复视图状态：没有快照时用默认值；跨天则与 Android 一致无条件重置到今天。
 * 纯函数，便于测试「离开页面再回来保持」与「跨天重置」。
 */
fun restoreTimelineSession(
    snapshot: TimelineSessionSnapshot?,
    today: LocalDate,
    defaultMode: TimelineMode = TimelineMode.WEEK
): TimelineSessionSnapshot {
    if (snapshot == null) {
        return TimelineSessionSnapshot(
            mode = defaultMode,
            selected = today,
            threeCenter = today,
            weekStart = rollingWeekStart(today),
            monthAnchor = monthAnchorOf(today),
            today = today
        )
    }
    if (snapshot.today != today) {
        return snapshot.copy(
            selected = today,
            threeCenter = today,
            weekStart = rollingWeekStart(today),
            monthAnchor = monthAnchorOf(today),
            today = today
        )
    }
    return snapshot
}

/** 关闭视图编辑器前的动作：未打开、需脏确认、可直接关闭。 */
enum class EditorCloseAction { NONE, CONFIRM, CLOSE }

/**
 * 统一的编辑器关闭策略：有未保存改动必须先确认，绝不直接关闭。
 *
 * 纯函数，供视图页所有关闭入口（Esc/×/切日期/切模式/切页/打开别的详情）共用，
 * 避免某个路径绕过 B1 的脏确认。
 */
fun editorCloseAction(editorOpen: Boolean, dirty: Boolean): EditorCloseAction = when {
    !editorOpen -> EditorCloseAction.NONE
    dirty -> EditorCloseAction.CONFIRM
    else -> EditorCloseAction.CLOSE
}

fun minuteOf(ms: Long): Int {
    val t = Instant.ofEpochMilli(ms).atZone(ZoneId.systemDefault())
    return t.hour * 60 + t.minute
}

fun labelOfMinute(minute: Int): String =
    "%02d:%02d".format((minute / 60) % 24, minute % 60)

/** 时间轴块的标题层级：完成=faint，普通未完成=正常可读，逾期=红。 */
enum class TimelineTitleTone { DONE, NORMAL, OVERDUE }

data class TimelineBlockEmphasis(
    /** 0 = 不画红框；未完成普通 0.40；逾期 0.70。 */
    val borderAlpha: Float,
    val titleTone: TimelineTitleTone
)

/**
 * K30/K34-B：所有未完成块都有红框，逾期更强；完成块无红框且标题才 faint。
 * 只决定表达，不改 past/到期归属/布局。
 */
fun timelineBlockEmphasis(done: Boolean, overdueDays: Int): TimelineBlockEmphasis = when {
    done -> TimelineBlockEmphasis(0f, TimelineTitleTone.DONE)
    overdueDays > 0 -> TimelineBlockEmphasis(0.70f, TimelineTitleTone.OVERDUE)
    else -> TimelineBlockEmphasis(0.40f, TimelineTitleTone.NORMAL)
}
