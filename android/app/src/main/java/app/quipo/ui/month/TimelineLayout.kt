package app.quipo.ui.month

import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.quipo.data.Task
import app.quipo.domain.DateLabels
import app.quipo.ui.repeat.RepeatFormat
import java.time.LocalDate
import kotlin.math.ceil

/** 时间轴一档的分钟数：事件按 5 分钟吸附。 */
const val TIMELINE_SLOT_MINUTES = 5
const val TIMELINE_START_HOUR = 0
const val TIMELINE_END_HOUR = 24
const val TIMELINE_TOTAL_SLOTS = (TIMELINE_END_HOUR - TIMELINE_START_HOUR) * 60 / TIMELINE_SLOT_MINUTES
private const val MINUTES_PER_DAY = 24 * 60

/**
 * 只有时间点、没有起止区间的日程的“名义时长”。
 *
 * 只用于判断是否已经过去、以及二级页的区间归属；**不再作为块的视觉高度**：
 * 视觉高度由 [minReadableBlockHeight] 保证（用户 Q4：不按分钟数近似）。
 */
private const val POINT_DURATION_MINUTES = 10

/**
 * 日程块标题最多显示两行，行高与时间轴 UI 的文本样式一致（10sp / 12sp）。
 *
 * 最小可读高度按这两行 + 内边距测量，并且**不乘时间轴 zoom**：缩小时间轴时
 * 块在时间上占的档位变多，但屏幕高度不会低于可读下限。
 */
const val TIMELINE_BLOCK_MAX_LINES = 2
val TimelineBlockLineHeight = 12.sp

/** 块内上下留白（与时间轴块的 vertical padding 一致）。 */
val TimelineBlockInnerPadding = 2.dp

/** 块与块之间的上下间隙（外层 vertical padding）。 */
val TimelineBlockOuterGap = 1.dp

/** 时间轴顶部缩放控制行的固定高度；首帧视口 = 整块高度 − 它。 */
val TimelineZoomRowHeight = 48.dp

/**
 * 一条日程块的最小可读高度：完整容纳两行文字 + 内边距。
 *
 * [lineHeight] 由当前字号/字体缩放换算成 dp（`12.sp.toDp()` 已含 fontScale），
 * 因此系统字体放大时下限同步变大；时间轴 zoom 不参与计算。
 */
fun minReadableBlockHeight(lineHeight: Dp): Dp =
    lineHeight * TIMELINE_BLOCK_MAX_LINES +
        (TimelineBlockInnerPadding + TimelineBlockOuterGap) * 2

/** 一条并排列至少要有这么宽，否则标题会被挤成一个字。 */
private val MinTimelineLaneWidth = 48.dp

/** 一列最多并排 4 件事（4.5 个身位：4 列 + 半个省略号条）。 */
const val MAX_TIMELINE_LANES = 4

/**
 * 按列宽决定同时能并排几件事：
 * 手机周视图只有 1 列（一个半）、平板周视图 2 列（两个半）、
 * 平板四象限右侧那种很宽的日视图能到 4 列（四个半）。
 */
fun timelineLaneCapacity(columnWidth: Dp): Int =
    (columnWidth / MinTimelineLaneWidth).toInt().coerceIn(1, MAX_TIMELINE_LANES)

/**
 * 当前缩放下，一条事件块至少占几个 5 分钟档位，才能保证屏幕高度不小于
 * [minHeight]（可读下限）。slotHeight 随 zoom 变大时档位变少，但乘积始终 ≥ 下限。
 */
fun minBlockSpanSlots(minHeight: Dp, slotHeight: Dp): Int =
    ceil((minHeight / slotHeight).toDouble()).toInt().coerceAtLeast(1)

/**
 * 一条日程在时间轴上所属当天的时间段（分钟，0–1440）。
 *
 * Q5 口径 + 用户 00:40 的 Q1 跨天裁决：
 * - 日期归属一律按 `dueAt` 的本地日期；
 * - `startAt` 在 due 日当天时提供开始时/分；**已经开始于更早一天时，due 日这一段从 00:00 起**
 *   （跨午夜已开始的任务，当天剩余整段都要画）；startAt 为空才用 dueAt 的时分；
 * - `endAt` 跨到次日时截到当天 24:00，不延伸到次日，也不新增全天行；次日剩余段由
 *   [timelineDaySegments] 单独给出；
 * - 没有结束时间时 [TimelineDaySpan.endMinute] 只是溢出区间的占位（[POINT_DURATION_MINUTES]），
 *   不参与「是否已过去」判定；块高另由 [minReadableBlockHeight] 保证。
 */
data class TimelineDaySpan(
    val date: LocalDate,
    val startMinute: Int,
    val endMinute: Int
)

fun timelineDaySpan(task: Task): TimelineDaySpan? {
    val anchorMillis = task.dueAt ?: task.startAt ?: return null
    val anchor = DateLabels.toDateTime(anchorMillis)
    val date = anchor.toLocalDate()
    val start = task.startAt?.let(DateLabels::toDateTime)
    // 开始于 due 日之前：当天这一段从 00:00 起（不把昨天的 23:57 画到今天 23:57）。
    val startMinute = when {
        start == null -> anchor.hour * 60 + anchor.minute
        start.toLocalDate().isBefore(date) -> 0
        else -> start.hour * 60 + start.minute
    }
    val endMinute = if (task.endAt != null) {
        val end = DateLabels.toDateTime(task.endAt)
        when {
            end.toLocalDate().isAfter(date) -> MINUTES_PER_DAY
            end.toLocalDate().isBefore(date) ->
                (startMinute + TIMELINE_SLOT_MINUTES).coerceAtMost(MINUTES_PER_DAY)
            else -> {
                val minute = end.hour * 60 + end.minute
                if (minute > startMinute) minute
                else (startMinute + TIMELINE_SLOT_MINUTES).coerceAtMost(MINUTES_PER_DAY)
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
 * - 仍属于原 dueAt 任务（同一个 task id、同一次点击/完成/提醒）；
 * - 不进入次日的列表、统计或重复计数（那些仍按 dueAt 归日）；
 * - 没有结束时间、或结束不在 due 日之后时，只有 due 日一段。
 *
 * 时区/夏令时沿用 [DateLabels] 的本地时间换算，不另造规则。
 */
fun timelineDaySegments(task: Task): List<TimelineDaySpan> {
    val primary = timelineDaySpan(task) ?: return emptyList()
    val endAt = task.endAt ?: return listOf(primary)
    val end = DateLabels.toDateTime(endAt)
    if (!end.toLocalDate().isAfter(primary.date)) return listOf(primary)

    val nextDate = primary.date.plusDays(1)
    // 第三日及以后：次日段画满到 24:00，不向第三日延伸。
    val endMinute = if (end.toLocalDate().isAfter(nextDate)) {
        MINUTES_PER_DAY
    } else {
        end.hour * 60 + end.minute
    }
    if (endMinute <= 0) return listOf(primary)
    return listOf(primary, TimelineDaySpan(nextDate, 0, endMinute))
}

/**
 * 绘制/命中用的起始档位：保证整块（[spanSlots] 档）落在 24:00 以内。
 *
 * 日终的任务如果从真实开始时刻画满最小可读高度就会超出时间轴，24:00 的截断会把
 * 块高压回不可读。这里只回移**视觉/命中**起点，逻辑真实开始时刻仍由
 * [timelineDaySpan] 保留，用于「是否已过去」、二级页归属与详情。
 */
fun visibleTimelineStartSlot(startSlot: Int, spanSlots: Int): Int =
    startSlot.coerceIn(0, (TIMELINE_TOTAL_SLOTS - spanSlots).coerceAtLeast(0))

/** 时间轴上的一条日程。 */
data class TimelineBlock(
    val task: Task,
    val startSlot: Int,
    val slotSpan: Int,
    /** >= 0：展示在第几列；-1：被折叠进省略号。 */
    val lane: Int,
    /** 已完成或已经过去：画成灰色，同时排到后面让位。 */
    val past: Boolean
) {
    val collapsed: Boolean get() = lane < 0
}

/**
 * 一组在时间上连着重叠的事件。
 *
 * [laneCount] 是实际用到的列数（1 或 2），决定每块占多宽：
 * 只有一列时独占，两列时并排；有折叠时再挤出半列画省略号。
 */
data class TimelineCluster(
    val blocks: List<TimelineBlock>,
    val startSlot: Int,
    val endSlot: Int,
    val laneCount: Int
) {
    val hasCollapsed: Boolean get() = blocks.any { it.collapsed }
    val collapsedCount: Int get() = blocks.count { it.collapsed }

    /** 这一段在一天里的起止分钟数，点省略号时用来定位要看哪一段。 */
    val startMinute: Int get() = TIMELINE_START_HOUR * 60 + startSlot * TIMELINE_SLOT_MINUTES
    val endMinute: Int get() = TIMELINE_START_HOUR * 60 + endSlot * TIMELINE_SLOT_MINUTES
}

fun timelineTimeLabel(minuteOfDay: Int): String =
    "%02d:%02d".format((minuteOfDay / 60) % 24, minuteOfDay % 60)

/**
 * 把某一天的日程摆到时间轴上。
 *
 * 规则（用户定的）：
 * - 一个时间轴最多并排 [capacity] 件事（手机竖屏周视图 1 列、更宽处 2 列），
 *   再多的折叠成一条省略号，点开看详情；
 * - 优先级：未完成、没过期的先展示，同样情况下开始时间早的优先；
 * - 已完成或时间已过的会变灰，并且排到最后让位。
 */
fun layoutTimeline(
    tasks: List<Task>,
    date: LocalDate,
    nowMinute: Int,
    capacity: Int,
    /** 至少占多少个 5 分钟档位：由当前缩放与可读下限决定，见 [minBlockSpanSlots]。 */
    minSpanSlots: Int = 1,
    /** 进程级今天（跨天会重组）：判断「今天已过去的时间段」用，普通纯函数显式传入。 */
    today: LocalDate
): List<TimelineCluster> {
    val events = tasks
        .mapNotNull { toEvent(it, date, nowMinute, minSpanSlots, today) }
        .sortedBy { it.start }
    if (events.isEmpty()) return emptyList()

    // 1. 按重叠关系切组：后一件的开始时间 < 当前组的最晚结束时间，就算同一组
    val groups = mutableListOf<MutableList<TimelineEvent>>()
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

    // 2. 组内按优先级贪心分列
    return groups.map { group ->
        val ranked = group.sortedWith(compareBy({ it.past }, { it.start }))
        val laneEnds = IntArray(capacity) { -1 }
        var laneCount = 1
        val blocks = ranked.map { event ->
            val lane = (0 until capacity).firstOrNull { laneEnds[it] <= event.start }
            if (lane == null) {
                // 列都满了：折叠进省略号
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

/**
 * 次日剩余段的布局结果。
 *
 * 与 due 日主段**分开计算**：次日段不占主段的并排列、不改变主段的列宽/折叠，
 * 只在同一列里按自己的列数叠放。这样跨天视觉溢出不会影响次日列表、计数或重叠样式。
 */
data class TimelineContinuationLayout(
    val blocks: List<TimelineBlock>,
    val laneCount: Int
)

/**
 * 跨天剩余段的绘制约定：先画剩余段、后画 due 日主段。
 *
 * 两者在时间上可能重叠（例如前一天的任务跨到当天上午），但剩余段不参与主段分列、
 * 也不会改变主段的列宽，所以重叠时只是主段盖在剩余段上；这是有意的视觉层次，
 * 不是重复条目。剩余段仍可点击打开原任务。
 */

/**
 * 把「前一天开始、跨到 [date]」的剩余段摆到 [date] 列上（从 00:00 画到剩余段的结束）。
 *
 * 入参 [tasks] 应是前一天 due 的任务（调用方传 `byDay[date - 1]`），不是当天的任务：
 * 否则会在次日列表里重复出现同一条任务。列数只在本组剩余段之间贪心分配，
 * 溢出时叠到最早空出的列，不影响当天主段的布局。
 */
fun layoutTimelineContinuations(
    tasks: List<Task>,
    date: LocalDate,
    nowMinute: Int,
    capacity: Int,
    minSpanSlots: Int = 1,
    today: LocalDate
): TimelineContinuationLayout {
    val events = tasks.mapNotNull { task ->
        val segment = timelineDaySegments(task).getOrNull(1)?.takeIf { it.date == date }
            ?: return@mapNotNull null
        val spanByTime = ((segment.endMinute + TIMELINE_SLOT_MINUTES - 1) /
            TIMELINE_SLOT_MINUTES).coerceAtLeast(1)
        val span = maxOf(spanByTime, minSpanSlots).coerceAtMost(TIMELINE_TOTAL_SLOTS)
        // 与主段同一套过去判定：次日段按它在次日的真实结束时刻。
        val past = task.done || date.isBefore(today) ||
            (date == today && nowMinute >= segment.endMinute)
        TimelineEvent(task, 0, span, past)
    }.sortedBy { it.start }
    if (events.isEmpty()) return TimelineContinuationLayout(emptyList(), 1)

    val lanes = capacity.coerceAtLeast(1)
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

/**
 * 时间轴块的逾期文案（与列表卡的 [RepeatFormat] 口径一致）：
 * 「已逾期 N 天」+（重复任务多期时）「积压 M 次」。已完成/未逾期返回 null。
 */
fun timelineOverdueLabel(
    task: Task,
    today: LocalDate,
    pendingOverdue: Int
): String? {
    if (task.done) return null
    val days = RepeatFormat.overdueDays(task.dueAt, today)
    if (days <= 0) return null
    val backlog = RepeatFormat.backlogLabel(pendingOverdue)
    return listOfNotNull(
        "已逾期 $days 天",
        backlog
    ).joinToString(" · ")
}

/** 时间轴块高 ≥ 40dp 时才画第二行逾期详情（M-U02-07；与 Desktop 同一阈值）。 */
val TimelineOverdueDetailMinHeight = 40.dp

/**
 * 溢出「⋯」指示条的高度：固定一小段（约 36dp），不再与整个 cluster 等高。
 *
 * cluster 可能跨整天，等高会看起来像第二条任务（验证 P3-1）。
 * 高度不超过 cluster 本身，避免短簇时越界；36dp 够 11sp 文字和触控。
 */
val TimelineOverflowChipHeight = 36.dp

fun timelineOverflowChipHeight(clusterHeight: Dp): Dp =
    minOf(TimelineOverflowChipHeight, clusterHeight).coerceAtLeast(0.dp)

/** 溢出指示条锚在 cluster 起始时间对应的 y，而不是簇的垂直中心。 */
fun timelineOverflowChipTop(startSlot: Int, slotHeight: Dp): Dp =
    slotHeight * startSlot

fun timelineShowsOverdueDetail(blockHeight: Dp): Boolean =
    blockHeight >= TimelineOverdueDetailMinHeight

/** 时间轴缩放下限/上限（与 ± 按钮一致）。 */
const val TIMELINE_MIN_ZOOM = 0.6f
const val TIMELINE_MAX_ZOOM = 2.6f

/**
 * 首次进入时间轴时按视口高度铺满 [focusMinutes]（周 5h、日 8h）所需的缩放。
 *
 * 纯函数：用首帧就能拿到的视口高度直接算出初值，避免「先按 1.0 画一帧、再跳」。
 */
fun initialTimelineZoom(
    viewportPx: Int,
    baseSlotPx: Float,
    focusMinutes: Int
): Float {
    if (viewportPx <= 0 || baseSlotPx <= 0f || focusMinutes <= 0) return 1f
    val focusSlots = focusMinutes / TIMELINE_SLOT_MINUTES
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
    val max = (slotPx * TIMELINE_TOTAL_SLOTS - viewportPx).coerceAtLeast(0f)
    if (max <= 0f) return 0
    val targetMinutes = (nowMinute - leadMinutes).coerceAtLeast(0)
    val targetPx = (targetMinutes / TIMELINE_SLOT_MINUTES) * slotPx
    return targetPx.coerceIn(0f, max).toInt()
}

private data class TimelineEvent(
    val task: Task,
    val start: Int,
    val end: Int,
    val past: Boolean
)

private fun toEvent(
    task: Task,
    date: LocalDate,
    nowMinute: Int,
    minSpanSlots: Int,
    today: LocalDate
): TimelineEvent? {
    val daySpan = timelineDaySpan(task) ?: return null
    // 日期归属按 dueAt：别的日期的任务不画到这一天
    if (daySpan.date != date) return null
    val snapped = (daySpan.startMinute / TIMELINE_SLOT_MINUTES) * TIMELINE_SLOT_MINUTES
    val realStartSlot = ((snapped - TIMELINE_START_HOUR * 60) / TIMELINE_SLOT_MINUTES)
        .coerceIn(0, TIMELINE_TOTAL_SLOTS - 1)
    val spanByTime = ((daySpan.endMinute - daySpan.startMinute + TIMELINE_SLOT_MINUTES - 1) /
        TIMELINE_SLOT_MINUTES).coerceAtLeast(1)
    val span = maxOf(spanByTime, minSpanSlots).coerceAtMost(TIMELINE_TOTAL_SLOTS)
    // 日终：起点回移，保证块完整可读；真实时刻仍用 realStartSlot
    val startSlot = visibleTimelineStartSlot(realStartSlot, span)
    val endSlot = (startSlot + span).coerceAtMost(TIMELINE_TOTAL_SLOTS)

    /*
     * 过去的日期整天的都算过期；今天按**真实**时刻判断，不用吸附/取整后的槽位：
     * - 无结束时间 = 点事件，真实开始时刻到达即过去（不再加 10 分钟名义时长）；
     * - 有时长任务用真实 endAt（跨天已截到 24:00）。
     */
    val pastMinute = if (task.endAt != null) daySpan.endMinute else daySpan.startMinute
    val past = task.done || date.isBefore(today) ||
        (date == today && nowMinute >= pastMinute)

    return TimelineEvent(task, startSlot, endSlot, past)
}
