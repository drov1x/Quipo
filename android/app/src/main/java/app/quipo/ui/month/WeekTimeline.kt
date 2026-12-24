package app.quipo.ui.month

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.quipo.data.Task
import app.quipo.domain.CourseOccurrence
import app.quipo.domain.quadrant
import app.quipo.ui.components.quadrantColors
import app.quipo.ui.repeat.LocalRepeatCardInfo
import app.quipo.ui.theme.ListPalette
import app.quipo.ui.theme.Space
import java.time.LocalDate
import java.time.LocalTime

/** 5 分钟一档的基准高度，缩放系数乘在它上面。 */
private val BaseSlotHeight = 3.dp

/**
 * 时间轴左侧刻度栏的宽度。
 *
 * 外面的星期表头（日程页横屏、视图页周视图）必须用同一个值 + 同样的列内边距，
 * 否则表头会比时间轴窄一截 / 整体右移，看起来就是"周历没和列表对齐"。
 */
internal val TimelineGutterWidth = 38.dp

/** 时间轴每一列左右各留的缝；表头的列也要留一样宽。 */
internal val TimelineColumnPadding = 1.dp

/**
 * 多列竖向时间轴（周视图 7 列、横屏三日视图 3 列）。
 *
 * - 纵轴 00:00–24:00，列数由 [dates] 决定（周视图对应周一到周日）；
 * - 事件按 5 分钟吸附定位，有起止区间就画成条、只有时间点就画成小卡；
 * - 同一时段按列宽并排 1~4 件事（手机周视图 1 件、平板 2 件），再多的挤成一条「⋯」，
 *   点它进二级页面看这一段的完整情况；
 * - 已完成 / 时间已过的事件变灰，并排时优先给「未完成且没过去」的让位；
 * - 双指缩放调整时间轴密度，右上角也有 ± 按钮。
 */
@Composable
fun WeekTimeline(
    dates: List<LocalDate>,
    byDay: Map<LocalDate, List<Task>>,
    /** 日程块颜色：所属清单色（无清单时由调用方回退主色）。 */
    accentOf: (Task) -> Color,
    coursesByDay: Map<LocalDate, List<CourseOccurrence>> = emptyMap(),
    onOpen: (Long) -> Unit,
    /** 点省略号：回调「哪一天、这一段的起止分钟」。 */
    onOpenOverflow: (LocalDate, Int, Int) -> Unit = { _, _, _ -> },
    modifier: Modifier = Modifier
) {
    val today = app.quipo.ui.repeat.LocalToday.current
    val density = LocalDensity.current
    val baseSlotPx = with(density) { BaseSlotHeight.toPx() }
    val focusMinutes = 5 * 60          // 默认聚焦 5 小时
    // drawBehind 里不能调 Composable，颜色先取出来
    val nowMinute = rememberNowMinute()
    val nowColor = MaterialTheme.colorScheme.primary
    val axisLineColor = MaterialTheme.colorScheme.onSurfaceVariant
        .copy(alpha = if (MaterialTheme.colorScheme.background.luminance() < 0.5f) 0.10f else 0.14f)
    BoxWithConstraints(modifier.fillMaxSize()) {
        // 缩放控制行高度固定，视口 = 整块 − 控制行：首帧就能算出 zoom 与初始滚动位置，
        // 不再先按 1.0 画一帧、再在 LaunchedEffect 里跳过去（K16 / M-U02-11）。
        val viewportPx = with(density) {
            (maxHeight - TimelineZoomRowHeight).coerceAtLeast(0.dp).roundToPx()
        }
        // 配置变更（旋转/深色切换）后保留 zoom；否则已保存的 scroll 会和新缩放下限错配。
        var zoom by rememberSaveable {
            mutableFloatStateOf(initialTimelineZoom(viewportPx, baseSlotPx, focusMinutes))
        }
        val slotHeight = BaseSlotHeight * zoom
        val axisHeight = slotHeight * TIMELINE_TOTAL_SLOTS
        val scroll = rememberScrollState(
            initial = initialTimelineScrollPx(zoom, baseSlotPx, viewportPx, nowMinute)
        )

        Column(Modifier.fillMaxSize()) {
            // ---------- 缩放控制 ----------
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(TimelineZoomRowHeight)
                    .padding(horizontal = Space.pageGutter),
                verticalAlignment = Alignment.CenterVertically
            ) {
            Text(
                text = timelineTimeLabel(TIMELINE_START_HOUR * 60) + " – " +
                    timelineTimeLabel(TIMELINE_END_HOUR * 60 - 1),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Spacer(Modifier.weight(1f))
            ZoomButton("−", contentDescription = "缩小时间轴", enabled = zoom > 0.6f) {
                zoom = (zoom - 0.25f).coerceAtLeast(0.6f)
            }
            ZoomButton("+", contentDescription = "放大时间轴", enabled = zoom < 2.6f) {
                zoom = (zoom + 0.25f).coerceAtMost(2.6f)
            }
            }

            // ---------- 轴 ----------
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    /*
                     * 只认双指缩放，不碰单指拖动。
                     *
                     * 之前用 detectTransformGestures：它把单指拖动也当 pan，抢在 verticalScroll 之前
                     * consume 掉，导致快速滑动时时间轴"不跟手"、甚至滑不动（实测快滑完全没反应）。
                     * 这里只在按下 ≥2 根手指时处理缩放，单指拖动全部让给垂直滚动。
                     */
                    .pointerInput(Unit) {
                        awaitEachGesture {
                            awaitFirstDown(requireUnconsumed = false)
                            var zooming = false
                            var lastDistance = 0f
                            while (true) {
                                val event = awaitPointerEvent()
                                val pressed = event.changes.filter { it.pressed }
                                if (pressed.size >= 2) {
                                    val distance = (pressed[1].position - pressed[0].position).getDistance()
                                    if (!zooming) {
                                        zooming = true
                                        lastDistance = distance
                                    } else if (lastDistance > 0f && distance > 0f) {
                                        zoom = (zoom * (distance / lastDistance)).coerceIn(0.6f, 2.6f)
                                        lastDistance = distance
                                    }
                                    pressed.forEach { it.consume() }
                                } else if (zooming) {
                                    zooming = false
                                }
                                if (event.changes.none { it.pressed }) break
                            }
                        }
                    }
                    .verticalScroll(scroll)
            ) {
                // 小时线画在整条网格上（不是每列各画一次），所以各列共享同一组线
                Box(
                    Modifier
                        .fillMaxWidth()
                        .height(axisHeight)
                        .padding(start = TimelineGutterWidth)
                        .drawBehind {
                            val hourPx = (slotHeight * (60 / TIMELINE_SLOT_MINUTES)).toPx()
                            var y = 0f
                            while (y <= size.height) {
                                drawLine(
                                    color = axisLineColor,
                                    start = Offset(0f, y),
                                    end = Offset(size.width, y),
                                    strokeWidth = 1f
                                )
                                y += hourPx
                            }
                        }
                )

                Row(Modifier.fillMaxWidth()) {
                    // 左侧刻度：每小时一个（半小时刻度太密，视觉上像表格）
                    Column(Modifier.width(TimelineGutterWidth).height(axisHeight)) {
                        var minute = TIMELINE_START_HOUR * 60
                        while (minute < TIMELINE_END_HOUR * 60) {
                            Box(
                                Modifier
                                    .height(slotHeight * (60 / TIMELINE_SLOT_MINUTES))
                                    .fillMaxWidth()
                                    .padding(top = 1.dp),
                                contentAlignment = Alignment.TopEnd
                            ) {
                                Text(
                                    text = timelineTimeLabel(minute),
                                    style = MaterialTheme.typography.labelSmall.copy(fontSize = 11.sp),
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.padding(end = 3.dp)
                                )
                            }
                            minute += 60
                        }
                    }

                    // 每天一列：列之间画分隔线，今天那列加淡底
                    val dividerColor = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.12f)
                    val todayBand = MaterialTheme.colorScheme.primary.copy(alpha = 0.05f)
                    BoxWithConstraints(Modifier.weight(1f)) {
                        // 单列宽度决定同时能并排几件事：窄屏（手机周视图）只放一个半
                        // 列数按 dates 走，别写死 7：三日视图只传三个日期
                        val columnCount = dates.size.coerceAtLeast(1)
                        val capacity = timelineLaneCapacity(maxWidth / columnCount)
                        Row(Modifier.fillMaxWidth().height(axisHeight)) {
                            dates.forEachIndexed { index, day ->
                                Box(
                                    Modifier
                                        .weight(1f)
                                        .fillMaxHeight()
                                        .drawBehind {
                                            if (index > 0) {
                                                drawLine(
                                                    color = dividerColor,
                                                    start = Offset(0f, 0f),
                                                    end = Offset(0f, size.height),
                                                    strokeWidth = 1f
                                                )
                                            }
                                            if (day == today) {
                                                drawRect(color = todayBand)
                                            }
                                        }
                                ) {
                                    DayAxisColumn(
                                        date = day,
                                        tasks = byDay[day].orEmpty(),
                                        previousDayTasks = byDay[day.minusDays(1)].orEmpty(),
                                        accentOf = accentOf,
                                        courseOccurrences = coursesByDay[day].orEmpty(),
                                        slotHeight = slotHeight,
                                        axisHeight = axisHeight,
                                        capacity = capacity,
                                        nowMinute = nowMinute,
                                        onOpen = onOpen,
                                        onOpenOverflow = onOpenOverflow
                                    )
                                }
                            }
                        }
                    }
                }

                /*
                 * 「现在」指针单独一层、画在事件块之上。
                 *
                 * 之前它画在底层网格里，会事件块盖住；而「⋯」折叠块是半透明的，
                 * 于是同一根线一半被挡、一半透出来，看着像断线。放到最上层后
                 * 贯穿各列连续可见，和主流日历一致。
                 */
                Box(
                    Modifier
                        .fillMaxWidth()
                        .height(axisHeight)
                        .padding(start = TimelineGutterWidth)
                        .drawBehind {
                            val nowY = (slotHeight * (nowMinute / TIMELINE_SLOT_MINUTES)).toPx()
                            if (nowMinute > 0 && nowY in 0f..size.height) {
                                drawLine(
                                    color = nowColor.copy(alpha = 0.85f),
                                    start = Offset(0f, nowY),
                                    end = Offset(size.width, nowY),
                                    strokeWidth = 2.dp.toPx()
                                )
                                drawCircle(
                                    color = nowColor,
                                    radius = 3.dp.toPx(),
                                    center = Offset(0f, nowY)
                                )
                            }
                        }
                )
            }
        }
    }
}

@Composable
private fun ZoomButton(
    text: String,
    contentDescription: String,
    enabled: Boolean,
    onClick: () -> Unit
) {
    // 视觉仍是 26dp 小圆键，可点区域扩到 44dp（无障碍最小触控尺寸）
    Box(
        modifier = Modifier
            .padding(start = 4.dp)
            .size(44.dp)
            .clip(RoundedCornerShape(8.dp))
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .semantics { this.contentDescription = contentDescription },
        contentAlignment = Alignment.Center
    ) {
        Surface(
            shape = RoundedCornerShape(8.dp),
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
            modifier = Modifier.size(26.dp)
        ) {
            Box(contentAlignment = Alignment.Center) {
                Text(
                    text,
                    style = MaterialTheme.typography.labelLarge,
                    color = if (enabled) MaterialTheme.colorScheme.onSurface
                    else MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.35f)
                )
            }
        }
    }
}

/**
 * 一天的轴：背景是小时横线，上面按时间摆放事件块。
 *
 * 同一段重叠的事件会被分到 1~2 列里并排，放不下的折叠成一条省略号。
 */
@Composable
private fun DayAxisColumn(
    date: LocalDate,
    tasks: List<Task>,
    /** 前一天 due 的任务：只用于画跨到这一天的剩余段，不进入当天列表/计数。 */
    previousDayTasks: List<Task>,
    accentOf: (Task) -> Color,
    courseOccurrences: List<CourseOccurrence>,
    slotHeight: Dp,
    axisHeight: Dp,
    capacity: Int,
    nowMinute: Int,
    onOpen: (Long) -> Unit,
    onOpenOverflow: (LocalDate, Int, Int) -> Unit
) {
    val today = app.quipo.ui.repeat.LocalToday.current
    val dark = MaterialTheme.colorScheme.background.luminance() < 0.5f
    val neutral = MaterialTheme.colorScheme.onSurfaceVariant
    val repeatInfo = LocalRepeatCardInfo.current
    // 可读下限按当前字号/字体缩放测量，且不乘时间轴 zoom（用户 Q4）
    val minBlockHeight = minReadableBlockHeight(
        with(LocalDensity.current) { TimelineBlockLineHeight.toDp() }
    )
    val minSpanSlots = minBlockSpanSlots(minBlockHeight, slotHeight)
    val clusters = remember(tasks, date, capacity, nowMinute, minSpanSlots, today) {
        layoutTimeline(
            tasks = tasks,
            date = date,
            nowMinute = nowMinute,
            capacity = capacity,
            minSpanSlots = minSpanSlots,
            today = today
        )
    }
    val continuations = remember(previousDayTasks, date, capacity, nowMinute, minSpanSlots, today) {
        layoutTimelineContinuations(
            tasks = previousDayTasks,
            date = date,
            nowMinute = nowMinute,
            capacity = capacity,
            minSpanSlots = minSpanSlots,
            today = today
        )
    }
    val overflowBackground = neutral.copy(alpha = 0.25f)
    val courseContainer = MaterialTheme.colorScheme.surfaceContainerHigh
    val doneContainer = MaterialTheme.colorScheme.surfaceContainerHigh

    BoxWithConstraints(
        Modifier
            .height(axisHeight)
            .padding(horizontal = TimelineColumnPadding)
    ) {
        val columnWidth = maxWidth

        // 课程：固定内容，容器保持中性色；描边用该课程在课表里的颜色，不参与列分配
        courseOccurrences.forEach { occurrence ->
            val courseBorder = ListPalette.color(occurrence.colorIndex).copy(alpha = 0.55f)
            val startSlot = ((occurrence.startMinute - TIMELINE_START_HOUR * 60) /
                TIMELINE_SLOT_MINUTES).coerceIn(0, TIMELINE_TOTAL_SLOTS - 1)
            val span = (((occurrence.endMinute - occurrence.startMinute) + TIMELINE_SLOT_MINUTES - 1) /
                TIMELINE_SLOT_MINUTES).coerceAtLeast(1)
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .offset(y = slotHeight * startSlot)
                    .height(slotHeight * span)
                    .padding(vertical = 1.dp)
                    .clip(RoundedCornerShape(6.dp))
                    .background(courseContainer)
                    .border(1.dp, courseBorder, RoundedCornerShape(6.dp))
                    .padding(horizontal = 3.dp, vertical = 2.dp)
            ) {
                Text(
                    text = occurrence.name,
                    style = MaterialTheme.typography.labelSmall.copy(fontSize = 11.sp, lineHeight = 12.sp),
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 3,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }

        // 跨天剩余段：只作视觉延展，画在当天主段下面（先画，主段后画盖在上面），
        // 不参与主段的并排列，也不进入当天列表/统计。
        val continuationLaneWidth = columnWidth / continuations.laneCount
        continuations.blocks.forEach { block ->
            TimelineTaskBlock(
                task = block.task,
                block = block,
                laneWidth = continuationLaneWidth,
                slotHeight = slotHeight,
                dark = dark,
                neutral = neutral,
                doneContainer = doneContainer,
                accent = accentOf(block.task),
                today = today,
                pendingOverdue = repeatInfo[block.task.id]?.pendingOverdue ?: 0,
                onOpen = onOpen
            )
        }

        // 事件块：每段重叠单独算宽度，一列就独占、两列就并排、有折叠就再挤出半列放「⋯」
        clusters.forEach { cluster ->
            val unit = if (cluster.hasCollapsed) {
                1f / (cluster.laneCount + 0.5f)
            } else {
                1f / cluster.laneCount
            }
            val laneWidth = columnWidth * unit
            val overflowWidth = columnWidth * (unit * 0.5f)
            val overflowX = laneWidth * cluster.laneCount

            cluster.blocks.forEach { block ->
                if (block.collapsed) return@forEach
                TimelineTaskBlock(
                    task = block.task,
                    block = block,
                    laneWidth = laneWidth,
                    slotHeight = slotHeight,
                    dark = dark,
                    neutral = neutral,
                    doneContainer = doneContainer,
                    accent = accentOf(block.task),
                    today = today,
                    pendingOverdue = repeatInfo[block.task.id]?.pendingOverdue ?: 0,
                    onOpen = onOpen
                )
            }

            if (cluster.hasCollapsed) {
                // 省略号 chip：固定一小段高度、锚在簇起点，不再整簇等高（否则像第二条任务）。
                val clusterHeight =
                    (slotHeight * (cluster.endSlot - cluster.startSlot)).coerceAtLeast(slotHeight)
                val overflowShape = RoundedCornerShape(6.dp)
                Box(
                    modifier = Modifier
                        .offset(
                            x = overflowX,
                            y = timelineOverflowChipTop(cluster.startSlot, slotHeight)
                        )
                        .width(overflowWidth)
                        .height(timelineOverflowChipHeight(clusterHeight))
                        .padding(vertical = 1.dp)
                        .clip(overflowShape)
                        .background(overflowBackground.copy(alpha = 0.14f))
                        .border(1.dp, neutral.copy(alpha = 0.35f), overflowShape)
                        .clickable {
                            onOpenOverflow(date, cluster.startMinute, cluster.endMinute)
                        }
                        .semantics { contentDescription = "查看更多日程" },
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = "⋯",
                        style = MaterialTheme.typography.labelSmall.copy(fontSize = 11.sp),
                        fontWeight = FontWeight.Bold,
                        color = neutral
                    )
                }
            }
        }
    }
}

/**
 * 时间轴上的任务块：due 日主段与跨天剩余段共用同一套样式。
 *
 * 逾期（M-U02-07）：保留中性 tooltip/灰化语义，只额外加红边 + 红点；
 * 块高 ≥ [TimelineOverdueDetailMinHeight] 时第二行显示逾期/积压详情，标题让成一行。
 */
@Composable
private fun TimelineTaskBlock(
    task: Task,
    block: TimelineBlock,
    laneWidth: Dp,
    slotHeight: Dp,
    dark: Boolean,
    neutral: Color,
    doneContainer: Color,
    accent: Color,
    today: LocalDate,
    pendingOverdue: Int,
    onOpen: (Long) -> Unit
) {
    val container = if (block.past) doneContainer
    else accent.copy(alpha = if (dark) 0.28f else 0.16f)
    val textColor = when {
        block.past -> neutral.copy(alpha = 0.9f)
        dark -> accent
        else -> accent.darker()
    }
    val blockHeight = (slotHeight * block.slotSpan).coerceAtLeast(slotHeight)
    val overdueLabel = timelineOverdueLabel(task, today, pendingOverdue)
    val showOverdueDetail =
        overdueLabel != null && timelineShowsOverdueDetail(blockHeight)
    val error = MaterialTheme.colorScheme.error
    val shape = RoundedCornerShape(6.dp)

    Box(
        modifier = Modifier
            .offset(x = laneWidth * block.lane, y = slotHeight * block.startSlot)
            .width(laneWidth)
            .height(blockHeight)
            .padding(vertical = TimelineBlockOuterGap)
            .clip(shape)
            .background(container)
            .then(
                if (overdueLabel != null) {
                    Modifier.border(1.dp, error.copy(alpha = 0.65f), shape)
                } else {
                    Modifier
                }
            )
            .clickable { onOpen(task.id) }
            .padding(horizontal = 3.dp, vertical = TimelineBlockInnerPadding)
    ) {
        Column {
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (overdueLabel != null) {
                    Box(
                        Modifier
                            .size(3.dp)
                            .clip(CircleShape)
                            .background(error)
                    )
                    Spacer(Modifier.width(2.dp))
                }
                Text(
                    text = task.title,
                    style = MaterialTheme.typography.labelSmall.copy(
                        fontSize = 11.sp,
                        lineHeight = TimelineBlockLineHeight
                    ),
                    fontWeight = FontWeight.SemiBold,
                    color = textColor,
                    maxLines = if (showOverdueDetail) 1 else 2,
                    overflow = TextOverflow.Ellipsis
                )
            }
            if (showOverdueDetail) {
                Text(
                    text = overdueLabel.orEmpty(),
                    style = MaterialTheme.typography.labelSmall.copy(
                        fontSize = 11.sp,
                        lineHeight = 13.sp
                    ),
                    color = error,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
    }
}

private fun Color.darker() = Color(
    red = red * 0.62f,
    green = green * 0.62f,
    blue = blue * 0.62f,
    alpha = 1f
)

/** 当前时刻（分钟），每 30 秒刷新一次，用来画「此时此刻」指针。 */
@Composable
internal fun rememberNowMinute(): Int {
    var minute by remember {
        mutableIntStateOf(LocalTime.now().let { it.hour * 60 + it.minute })
    }
    LaunchedEffect(Unit) {
        while (true) {
            minute = LocalTime.now().let { it.hour * 60 + it.minute }
            kotlinx.coroutines.delay(30_000)
        }
    }
    return minute
}
