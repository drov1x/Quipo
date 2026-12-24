package app.quipo.ui.timetable

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowLeft
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.sp
import app.quipo.data.Course
import app.quipo.domain.TimetableSettings
import app.quipo.domain.blockOverlapCount
import app.quipo.domain.coversWeek
import app.quipo.ui.theme.ListPalette
import app.quipo.ui.theme.Space

/** 一节的高度：比正方形略扁，横向能给课程名更多字。 */
// 宽度不同时格子高度不同：平板横屏把格子拉长，看着不局促
private val RowHeight = 46.dp
private val RowHeightWide = 64.dp
/** 午休/晚休横杠的高度。 */
private val BreakHeight = 16.dp
/** 左侧时间栏：只放"节号 + 起止"，能窄就窄。 */
private val PeriodColumnWidth = 34.dp

private val weekdayNames = listOf("周一", "周二", "周三", "周四", "周五", "周六", "周日")

/**
 * 网格里的一"行"：要么是第 N 节课，要么是午休/晚休横杠。
 */
private sealed interface GridSlot {
    data class Period(val index: Int) : GridSlot
    data class BreakBar(val label: String) : GridSlot
}

private fun buildSlots(settings: TimetableSettings): List<GridSlot> {
    val slots = mutableListOf<GridSlot>()
    settings.periods.indices.forEach { i ->
        slots += GridSlot.Period(i)
        if (i == settings.morningCount - 1 && settings.afternoonCount > 0) {
            slots += GridSlot.BreakBar("午休")
        } else if (i == settings.morningCount + settings.afternoonCount - 1 &&
            settings.eveningCount > 0
        ) {
            slots += GridSlot.BreakBar("晚休")
        }
    }
    return slots
}

private fun GridSlot.height(wide: Boolean): Dp = when (this) {
    is GridSlot.Period -> if (wide) RowHeightWide else RowHeight
    is GridSlot.BreakBar -> BreakHeight
}

/** 一门课在网格里要占的节次区间；[ghost] = 非本周课程（灰色）。 */
private data class CoursePlacement(
    val course: Course,
    val startPeriod: Int,
    val endPeriod: Int,
    val ghost: Boolean
)

/** 节次越界（改过节数）时夹回可视范围。 */
private fun Course.toPlacement(settings: TimetableSettings, ghost: Boolean): CoursePlacement {
    val start = startPeriod.coerceIn(1, settings.periodCount)
    val end = endPeriod.coerceIn(start, settings.periodCount)
    return CoursePlacement(this, start, end, ghost)
}

/**
 * 非本周课程里，把被本周课程占住的节次挖掉，只剩还需要灰色显示的连续片段。
 *
 * 例：课 A 第 3-4 节、课 B 第 3-5 节。A 是本周的课时，B 只该在第 5 节露出灰色。
 */
private fun uncoveredRuns(placement: CoursePlacement, covered: Set<Int>): List<IntRange> {
    val runs = mutableListOf<IntRange>()
    var runStart = -1
    for (period in placement.startPeriod..placement.endPeriod) {
        val visible = period !in covered
        if (visible && runStart < 0) runStart = period
        if (!visible && runStart >= 0) {
            runs += runStart..(period - 1)
            runStart = -1
        }
    }
    if (runStart >= 0) runs += runStart..placement.endPeriod
    return runs
}

/**
 * 课表主界面：横轴星期、纵轴节次。
 *
 * 课程块按 [Course.startPeriod]..[Course.endPeriod] 跨行显示；
 * 若中间夹着午休/晚休横杠，块高度会把横杠一起算进去，视觉上是一整块。
 */
@Composable
fun TimetableScreen(
    settings: TimetableSettings,
    courses: List<Course>,
    initialWeek: Int,
    onOpenSettings: () -> Unit,
    onEditCourse: (Long, Int, Int) -> Unit,
    /** 以往课表只读：格子不可点、不显示设置入口。 */
    readOnly: Boolean = false,
    /** 刚删除的课程名：非空时显示可见撤销条。 */
    undoCourseName: String? = null,
    onUndoDelete: () -> Unit = {},
    onDismissUndo: () -> Unit = {},
    modifier: Modifier = Modifier
) {
    // 总周数改小时页状态必须跟着夹回范围，不能停在越界页
    var week by remember(initialWeek) {
        mutableIntStateOf(initialWeek.coerceIn(1, settings.totalWeeks.coerceAtLeast(1)))
    }
    androidx.compose.runtime.LaunchedEffect(settings.totalWeeks) {
        week = week.coerceIn(1, settings.totalWeeks.coerceAtLeast(1))
    }
    val today = app.quipo.ui.repeat.LocalToday.current
    val semesterStatus = when {
        settings.isBeforeSemester(today) -> "未开学"
        settings.isAfterSemester(today) -> "学期已结束"
        else -> null
    }
    val dayCount = if (settings.showWeekends) 7 else 5
    val dark = MaterialTheme.colorScheme.background.luminance() < 0.5f
    val slots = remember(settings) { buildSlots(settings) }
    val isWide = androidx.compose.ui.platform.LocalConfiguration.current.screenWidthDp >= 720
    val fontScale = LocalDensity.current.fontScale
    val currentWeek = settings.weekOf(today)
    val canResetWeek = !readOnly && week != currentWeek

    Column(modifier.fillMaxSize().padding(horizontal = Space.pageGutter)) {
        // ---------- 顶部：周次 + 设置 ----------
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = Space.pageTop, bottom = Space.xs),
            verticalAlignment = Alignment.CenterVertically
        ) {
            // 和「视图」页的标题保持一致：主标题 displaySmall + 副标题 20sp 半粗、基线对齐
            Row(
                modifier = Modifier
                    .heightIn(min = 44.dp)
                    .then(
                        if (canResetWeek) {
                            Modifier
                                .clip(RoundedCornerShape(8.dp))
                                .clickable { week = currentWeek }
                                .semantics { contentDescription = "第${week}周，点按回到本周" }
                        } else {
                            Modifier
                        }
                    ),
                verticalAlignment = Alignment.Bottom
            ) {
                Text(
                    text = "第${week}周",
                    style = MaterialTheme.typography.displaySmall,
                    color = MaterialTheme.colorScheme.onBackground,
                    modifier = Modifier.alignByBaseline()
                )
                Spacer(Modifier.width(6.dp))
                Text(
                    text = "共${settings.totalWeeks}周",
                    style = TextStyle(fontSize = 20.sp, fontWeight = FontWeight.SemiBold),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier
                        .alignByBaseline()
                        .padding(bottom = 6.dp)
                )
                if (semesterStatus != null) {
                    Spacer(Modifier.width(6.dp))
                    Text(
                        text = semesterStatus,
                        style = TextStyle(fontSize = 14.sp, fontWeight = FontWeight.SemiBold),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier
                            .alignByBaseline()
                            .padding(bottom = 6.dp)
                    )
                }
            }
            Spacer(Modifier.weight(1f))
            IconButton(onClick = { if (week > 1) week-- }, modifier = Modifier.size(44.dp)) {
                Icon(
                    Icons.AutoMirrored.Filled.KeyboardArrowLeft,
                    contentDescription = "上一周",
                    tint = if (week > 1) MaterialTheme.colorScheme.onSurface
                    else MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.3f)
                )
            }
            IconButton(
                onClick = { if (week < settings.totalWeeks) week++ },
                modifier = Modifier.size(44.dp)
            ) {
                Icon(
                    Icons.AutoMirrored.Filled.KeyboardArrowRight,
                    contentDescription = "下一周",
                    tint = if (week < settings.totalWeeks) MaterialTheme.colorScheme.onSurface
                    else MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.3f)
                )
            }
            if (!readOnly) {
                IconButton(onClick = onOpenSettings, modifier = Modifier.size(44.dp)) {
                    Icon(
                        Icons.Default.Settings,
                        contentDescription = "课表设置",
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(20.dp)
                    )
                }
            }
        }

        // ---------- 星期表头 ----------
        // 重叠课程稳定列表：不依赖网格块（中段被覆盖/文字被裁）也能看到并点进每一门
        val overlaps = remember(settings, courses, week) {
            app.quipo.domain.overlapGroups(settings, courses, week)
        }
        if (overlaps.isNotEmpty()) {
            Column(Modifier.fillMaxWidth()) {
                overlaps.forEach { group ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState()),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "${weekdayNames[group.weekday - 1]} 时间重叠 ${group.courses.size} 门：",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.error
                        )
                        group.courses.forEach { overlapped ->
                            val label = "${overlapped.name}（${
                                CourseBlockStyle.periodLabel(
                                    overlapped.startPeriod,
                                    overlapped.endPeriod
                                )
                            }）"
                            if (readOnly) {
                                Text(
                                    text = label,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.padding(horizontal = 4.dp)
                                )
                            } else {
                                androidx.compose.material3.TextButton(
                                    onClick = {
                                        onEditCourse(
                                            overlapped.id,
                                            group.weekday,
                                            overlapped.startPeriod
                                        )
                                    }
                                ) {
                                    Text(text = label, style = MaterialTheme.typography.labelSmall)
                                }
                            }
                        }
                    }
                }
            }
        }

        if (courses.isEmpty() && !readOnly) {
            Text(
                text = "点空白格子或底栏 ＋ 添加课程",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.primary,
                modifier = Modifier.padding(bottom = Space.xs)
            )
        }

        Row(Modifier.fillMaxWidth()) {
            Spacer(Modifier.width(PeriodColumnWidth))
            for (day in 1..dayCount) {
                Text(
                    text = weekdayNames[day - 1],
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.weight(1f)
                )
            }
        }

        Spacer(Modifier.height(2.dp))

        // ---------- 网格 ----------
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
        ) {
            // 左：节号 + 时间 + 休息标签
            Column(Modifier.width(PeriodColumnWidth)) {
                slots.forEach { slot ->
                    when (slot) {
                        is GridSlot.Period -> {
                            val period = settings.periods[slot.index]
                            Column(
                                modifier = Modifier.height(if (isWide) RowHeightWide else RowHeight),
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.Center
                            ) {
                                Text(
                                    text = "${slot.index + 1}",
                                    style = MaterialTheme.typography.labelMedium,
                                    fontWeight = FontWeight.SemiBold,
                                    color = MaterialTheme.colorScheme.onSurface
                                )
                                Text(
                                    text = period.startText,
                                    style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.sp),
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                                Text(
                                    text = period.endText,
                                    style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.sp),
                                    color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.65f)
                                )
                            }
                        }

                        is GridSlot.BreakBar -> Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(BreakHeight)
                                .background(
                                    MaterialTheme.colorScheme.surfaceContainerHigh
                                        .copy(alpha = if (dark) 0.55f else 0.8f)
                                ),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                text = slot.label,
                                style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.sp),
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }
            }

            // 右：每天一列
            for (day in 1..dayCount) {
                Column(Modifier.weight(1f)) {
                    val dayCourses = courses.filter { it.weekday == day }
                    // 本周的课正常画；非本周的课按开关决定要不要灰色占位
                    val activePlacements = dayCourses
                        .filter { coversWeek(it.weeks, week) }
                        .map { it.toPlacement(settings, ghost = false) }
                    val ghostPlacements = if (!settings.showInactiveCourses) {
                        emptyList()
                    } else {
                        // 被本周课程占住的节次不再重复画灰色块（比如 17-18 周的课会完全盖住 1-16 周的课）
                        val covered = activePlacements
                            .flatMap { (it.startPeriod..it.endPeriod).toList() }
                            .toSet()
                        dayCourses
                            .filterNot { coversWeek(it.weeks, week) }
                            .map { it.toPlacement(settings, ghost = true) }
                            .flatMap { placement ->
                                uncoveredRuns(placement, covered).map { run ->
                                    placement.copy(startPeriod = run.first, endPeriod = run.last)
                                }
                            }
                    }
                    val placements = activePlacements + ghostPlacements

                    var slotIndex = 0
                    while (slotIndex < slots.size) {
                        val slot = slots[slotIndex]
                        if (slot is GridSlot.BreakBar) {
                            Box(
                                Modifier
                                    .fillMaxWidth()
                                    .height(BreakHeight)
                                    .background(
                                        MaterialTheme.colorScheme.surfaceContainerHigh
                                            .copy(alpha = if (dark) 0.55f else 0.8f)
                                    )
                            )
                            slotIndex++
                            continue
                        }

                        val period = (slot as GridSlot.Period).index + 1
                        val covering = placements.filter { period in it.startPeriod..it.endPeriod }
                        val placed = covering.firstOrNull()
                        if (placed == null) {
                            val cellPeriod = period
                            val cellDay = day
                            Box(
                                Modifier
                                    .fillMaxWidth()
                                    .height(if (isWide) RowHeightWide else RowHeight)
                                    .padding(horizontal = 1.dp)
                                    .clip(RoundedCornerShape(6.dp))
                                    .background(
                                        MaterialTheme.colorScheme.surfaceContainerLow
                                            .copy(alpha = if (dark) 0.4f else 0.65f)
                                    )
                                    .clickable(
                                        enabled = !readOnly,
                                        role = Role.Button
                                    ) {
                                        onEditCourse(0L, cellDay, cellPeriod)
                                    }
                                    .semantics {
                                        if (!readOnly) {
                                            contentDescription = "${weekdayNames[cellDay - 1]} 第${cellPeriod}节，添加课程"
                                        }
                                    }
                            )
                            slotIndex++
                        } else {
                            val course = placed.course
                            val start = placed.startPeriod
                            val end = placed.endPeriod
                            // 只在块的起始行绘制；被覆盖的中间行直接跳过
                            if (period != start) {
                                slotIndex++
                                continue
                            }

                            // 覆盖从起点行到终点行的所有行（含中间的休息横杠）
                            val endSlotIndex = slots.indexOfLast {
                                it is GridSlot.Period && it.index + 1 in start..end
                            }.coerceAtLeast(slotIndex)
                            var height = 0.dp
                            for (i in slotIndex..endSlotIndex) height += slots[i].height(isWide)

                            CourseBlock(
                                course = course,
                                startPeriod = start,
                                endPeriod = end,
                                height = height,
                                wide = isWide,
                                fontScale = fontScale,
                                ghost = placed.ghost,
                                overlapCount = blockOverlapCount(
                                    course = course,
                                    courses = courses,
                                    week = week,
                                    ghost = placed.ghost
                                ),
                                onClick = if (readOnly) null else {
                                    { onEditCourse(course.id, day, start) }
                                }
                            )
                            slotIndex = endSlotIndex + 1
                        }
                    }
                }
            }
        }

        undoCourseName?.let { deletedName ->
            androidx.compose.material3.Surface(
                color = MaterialTheme.colorScheme.surfaceContainerHigh,
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier.fillMaxWidth().padding(vertical = Space.s)
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = Space.m, vertical = Space.s),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "已删除「$deletedName」",
                        style = MaterialTheme.typography.bodyMedium,
                        modifier = Modifier.weight(1f)
                    )
                    androidx.compose.material3.TextButton(onClick = onUndoDelete) { Text("撤销") }
                    androidx.compose.material3.TextButton(onClick = onDismissUndo) { Text("关闭") }
                }
            }
        }

        Spacer(Modifier.height(Space.listBottom))
    }
}

@Composable
private fun CourseBlock(
    course: Course,
    startPeriod: Int,
    endPeriod: Int,
    height: Dp,
    wide: Boolean,
    fontScale: Float,
    ghost: Boolean = false,
    overlapCount: Int = 1,
    onClick: (() -> Unit)?
) {
    // 课表里的字要比列表大一号：格子拉高后还用小字会显得空且难认
    val titleSize = if (wide) 13.sp else 12.sp
    val titleLine = if (wide) 16.sp else 14.sp
    val metaSize = 10.sp
    val metaLine = 12.sp
    val base = ListPalette.color(course.color)
    val dark = MaterialTheme.colorScheme.background.luminance() < 0.5f
    val content = CourseBlockStyle.content(
        course = course,
        startPeriod = startPeriod,
        endPeriod = endPeriod,
        overlapCount = overlapCount,
        height = height,
        wide = wide,
        fontScale = fontScale
    )
    // 非本周课程：不带上课程色，整块变成中性灰
    val colors = CourseBlockStyle.colors(
        base = base,
        background = MaterialTheme.colorScheme.background,
        surfaceHigh = MaterialTheme.colorScheme.surfaceContainerHigh,
        onSurfaceVariant = MaterialTheme.colorScheme.onSurfaceVariant,
        outline = MaterialTheme.colorScheme.outline,
        dark = dark,
        ghost = ghost
    )

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .height(height)
            .padding(horizontal = 1.dp, vertical = 1.dp)
            .clip(RoundedCornerShape(CourseBlockStyle.corner))
            .background(colors.container)
            .border(1.dp, colors.border, RoundedCornerShape(CourseBlockStyle.corner))
            .then(if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier)
            .padding(horizontal = 4.dp, vertical = 3.dp)
    ) {
        Text(
            // 重叠数量放在标题行，避免被块高度裁掉
            text = content.title,
            style = MaterialTheme.typography.labelSmall.copy(fontSize = titleSize, lineHeight = titleLine),
            fontWeight = FontWeight.SemiBold,
            color = colors.title,
            maxLines = content.maxTitleLines,
            overflow = TextOverflow.Ellipsis
        )
        content.lines.forEach { line ->
            val text = when (line) {
                CourseBlockLine.RoomTeacher -> content.roomTeacher
                CourseBlockLine.Period -> content.period
                CourseBlockLine.Note -> content.note
            } ?: return@forEach
            Text(
                text = text,
                style = MaterialTheme.typography.labelSmall.copy(fontSize = metaSize, lineHeight = metaLine),
                color = colors.meta,
                maxLines = if (line == CourseBlockLine.Note) content.noteMaxLines else 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}
