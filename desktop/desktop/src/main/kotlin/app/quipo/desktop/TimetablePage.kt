package app.quipo.desktop

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.quipo.core.CourseLike
import app.quipo.core.Merger
import app.quipo.core.PeriodTime
import app.quipo.core.Store
import app.quipo.core.TimetableCodec
import app.quipo.core.TimetableSettings
import app.quipo.core.courseValidationError
import app.quipo.core.formatMinute
import app.quipo.core.reflowAfter
import app.quipo.core.toCourseProjection
import app.quipo.core.toTimetableSettings
import app.quipo.core.weeksIntersect
import java.time.LocalDate

private val WEEKDAY_NAMES = listOf("周一", "周二", "周三", "周四", "周五", "周六", "周日")

/** 全局 Esc 关闭课表侧栏面板的入口（Main 的 AWT Esc 先于 Compose 收到按键）。 */
object TimetablePanelCloseRequest {
    var handler: (() -> Unit)? = null
}

/**
 * 课表页：整表展示，设置和课程详情从右侧挤出（0.618 / 0.382）。
 *
 * 对齐口径（U06 / B5）：
 * - 页头保留三栏与“课表”标题 + 周次副标题；星期表头按 Q6 保持现状（不加日期）。
 * - 课程块内容 `⚠N 名 → @教室 · 教师 → 节次 → 备注`，按高度折叠。
 * - 冲突只按“当前查看周”统计，块内 `⚠N` 与网格上方列表同源。
 * - 周次显式集合：旧空串读取展开全周，保存写显式集合；`coversWeek` 算法不变。
 */
@Composable
fun TimetablePage(
    courses: List<Merger.Entity>,
    settingsEntity: Merger.Entity?,
    store: Store,
    onChanged: () -> Unit,
    newCourseSignal: Int = 0,
    openCourseId: String? = null,
    /** App 级今天（跨天刷新）；默认本地今天保持旧调用兼容。 */
    today: LocalDate = LocalDate.now(),
    /** 未保存守卫：课程编辑/设置面板向 Main 注册脏状态与关闭入口。 */
    leaveGuard: TimetableLeaveGuard? = null,
    modifier: Modifier = Modifier
) {
    val settings = remember(settingsEntity) { parseSettings(settingsEntity) }
    val courseLikes = remember(courses) { courses.map { it.toCourseLike() } }
    val remoteHint = remember { TimetableRemoteHint() }
    var showRemoteHint by remember { mutableStateOf(false) }
    LaunchedEffect(settingsEntity, settings) {
        if (remoteHint.onSettings(settings, settingsEntity?.origin, store.deviceId())) {
            showRemoteHint = true
        }
    }

    val currentWeek = settings.weekOf(today).coerceIn(1, settings.totalWeeks.coerceAtLeast(1))
    var week by remember { mutableIntStateOf(currentWeek) }
    val semesterState = when {
        settings.isBeforeSemester(today) -> "未开学"
        settings.isAfterSemester(today) -> "学期已结束"
        else -> null
    }
    // 当前查看周的重叠分组：与块内 ⚠N 同口径（只算本周生效的课程，传递闭包分组）。
    val overlaps = remember(courseLikes, week) { overlapGroups(courseLikes, week) }
    val overlapCounts = remember(courseLikes, week) {
        courseLikes.associate { it.id to blockOverlapCount(it, courseLikes, week, ghost = false) }
    }

    var editing by remember { mutableStateOf<Merger.Entity?>(null) }
    var newSlot by remember { mutableStateOf<Pair<Int, Int>?>(null) } // weekday, period
    var settingsOpen by remember { mutableStateOf(false) }
    var handledCourseId by remember { mutableStateOf<String?>(null) }
    // 页内替换面板（设置/新建/换课程）也先经过当前面板的未保存确认。
    val pendingPanelAction = remember { DeferredAction() }
    // 面板再次打开同一目标时重建草稿基线（否则 keyed remember 会保留旧脏 draft）。
    var panelGeneration by remember { mutableIntStateOf(0) }
    val panelOpen = editing != null || newSlot != null || settingsOpen

    fun onPanelClosed() {
        // 先清守卫再继续挂起的离开动作，避免退出流程在组合 dispose 前重复弹确认。
        leaveGuard?.markClosed()
        panelGeneration++
        pendingPanelAction.runOnce()
        leaveGuard?.onClosed?.invoke()
    }

    fun onPanelLeaveCancelled() {
        pendingPanelAction.clear()
        leaveGuard?.onCancelled?.invoke()
    }

    fun requestPanelChange(action: () -> Unit) {
        if (!panelOpen) {
            action()
            return
        }
        // 新请求作废上一次未完成的挂起（例如保存失败后留下的切页/退出），
        // 防止它在后续无关的面板关闭时被执行。
        pendingPanelAction.clear()
        leaveGuard?.onCancelled?.invoke()
        pendingPanelAction.set(action)
        val close = leaveGuard?.requestClose
        if (close != null) close() else {
            pendingPanelAction.clear()
            action()
        }
    }

    /** 用户主动关闭（× / 取消 / Esc）：先作废 Main 挂起的切页/退出，再走面板自己的脏确认。 */
    fun userClosePanel() {
        leaveGuard?.onCancelled?.invoke()
        pendingPanelAction.clear()
        // 由当前面板自己的 requestClose 处理脏确认。
        TimetablePanelCloseRequest.handler?.invoke()
    }
    OverlayLayerEffect(
        key = "timetable-panel",
        kind = OverlayKind.PagePanel,
        active = panelOpen,
        label = "TimetablePanel",
        // 课程/设置草稿在失焦时必须保留；Esc 仍走面板自己的脏确认。
        blurPolicy = BlurPolicy.KEEP
    ) { userClosePanel() }

    // 从日程页点课程跳过来：直接打开该课程的编辑面板
    LaunchedEffect(openCourseId, courses) {
        if (openCourseId != null && openCourseId != handledCourseId) {
            handledCourseId = openCourseId
            val id = openCourseId
            requestPanelChange {
                settingsOpen = false
                newSlot = null
                // 用最新 Store 列表解析：保存成功后拿新实体，删除后为 null（不重开）。
                editing = resolveCourseForReopen(store.courses(), id)
            }
        }
    }
    // 右下角 + 号：打开新建课程（预填今天、第 1 节）
    LaunchedEffect(newCourseSignal) {
        if (newCourseSignal > 0) {
            val toggleOff = newSlot != null && editing == null
            requestPanelChange {
                if (toggleOff) {
                    // 再点一次 +：收回新建面板
                    newSlot = null
                } else {
                    settingsOpen = false
                    editing = null
                    val weekday = today.dayOfWeek.value.coerceIn(1, 7)
                    if (weekday > 5 && !settings.showWeekends) {
                        store.saveTimetable(settings.copy(showWeekends = true))
                        onChanged()
                    }
                    newSlot = weekday to 1
                }
            }
        }
    }
    val panelProgress by animateFloatAsState(
        targetValue = if (panelOpen) 1f else 0f,
        animationSpec = tween(240),
        label = "timetablePanel"
    )
    val weekendWeight by animateFloatAsState(
        targetValue = if (settings.showWeekends) 1f else 0f,
        animationSpec = tween(220),
        label = "weekendColumns"
    )

    // 周次越界时夹回来（设置被改了总周数）
    LaunchedEffect(settings.totalWeeks) {
        if (week > settings.totalWeeks) week = settings.totalWeeks
        if (week < 1) week = 1
    }
    // 学期起点变化后回到当前周（而不是停留在旧周）
    LaunchedEffect(settings.semesterMonday) { week = currentWeek }

    // 格子布局：节次 + 午休/晚休间隔（和手机版一致），并记录每节顶部的 y 偏移（单位 dp）
    val (slots, periodTops) = remember(settings) {
        val s = mutableListOf<Any>()
        val tops = IntArray(settings.periods.size)
        var y = 0
        settings.periods.forEachIndexed { index, _ ->
            tops[index] = y
            s += index
            y += 56
            if (index == settings.morningCount - 1) { s += "午休"; y += 18 }
            if (index == settings.morningCount + settings.afternoonCount - 1) { s += "晚休"; y += 18 }
        }
        s to tops
    }

    fun openCourse(course: CourseLike) {
        val id = course.id
        requestPanelChange {
            settingsOpen = false
            newSlot = null
            // 不能使用点击时闭包里的旧 courses：保存成功后它会回滚刚保存的字段。
            editing = resolveCourseForReopen(store.courses(), id)
        }
    }

    Column(modifier.fillMaxSize()) {
        // ---------- 顶部 ----------
        PageHeader(
            title = "课表",
            subtitle = if (semesterState != null) {
                "$semesterState · 共 ${settings.totalWeeks} 周 · 查看第 $week 周"
            } else {
                "第 $week 周 · 共 ${settings.totalWeeks} 周"
            }
        ) {
            HeadChip("本周", enabled = week != currentWeek) { week = currentWeek }
            Spacer(Modifier.width(6.dp))
            HeadChip("‹", enabled = week > 1) { if (week > 1) week-- }
            Spacer(Modifier.width(4.dp))
            HeadChip("›", enabled = week < settings.totalWeeks) { if (week < settings.totalWeeks) week++ }
            Spacer(Modifier.width(10.dp))
            HeadChip("周末") {
                store.saveTimetable(settings.copy(showWeekends = !settings.showWeekends))
                onChanged()
            }
            Spacer(Modifier.width(6.dp))
            HeadChip(if (settingsOpen) "收起" else "设置") {
                val open = !settingsOpen
                requestPanelChange {
                    editing = null
                    newSlot = null
                    settingsOpen = open
                }
            }
        }
        if (showRemoteHint) {
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 22.dp, vertical = 2.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    "已采用另一台设备的课表设置",
                    style = AppType.micro,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.weight(1f)
                )
                Text(
                    "知道了",
                    style = AppType.micro,
                    color = Ink.muted,
                    modifier = Modifier.clickable { showRemoteHint = false }
                )
            }
        }
        // 当前查看周的重叠课程：不依赖网格块是否被裁切，每条都能点进编辑器。
        if (overlaps.isNotEmpty()) {
            Column(
                // 重叠组很多时不挤占网格：最多 4 行，超出内部滚动。
                Modifier.fillMaxWidth().padding(horizontal = 22.dp, vertical = 2.dp)
                    .heightIn(max = 72.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(2.dp)
            ) {
                overlaps.forEach { group ->
                    Row(
                        Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            "${WEEKDAY_NAMES[group.weekday - 1]} 时间重叠 ${group.courses.size} 门：",
                            style = AppType.micro,
                            color = Ink.warning
                        )
                        group.courses.forEach { overlapped ->
                            val place = buildString {
                                append(TimetableBlockStyle.periodLabel(overlapped.startPeriod, overlapped.endPeriod))
                                if (overlapped.room.isNotBlank()) append(" · @${overlapped.room}")
                            }
                            Text(
                                "${overlapped.name}（$place）",
                                style = AppType.micro,
                                color = Ink.muted,
                                modifier = Modifier
                                    .clip(RoundedCornerShape(4.dp))
                                    .clickable { openCourse(overlapped) }
                                    .padding(horizontal = 4.dp, vertical = 1.dp)
                            )
                        }
                    }
                }
            }
        }
        // 空课表轻量引导：不重做网格。
        if (courses.isEmpty()) {
            Text(
                "还没有课程：点空白格子开始添加，或按 Ctrl+N 新建课程",
                style = AppType.micro,
                color = Ink.faint,
                modifier = Modifier.padding(horizontal = 22.dp, vertical = 2.dp)
            )
        }

        // ---------- 表体 ----------
        BoxWithConstraints(
            Modifier.weight(1f).fillMaxWidth().padding(start = 22.dp, end = 22.dp, top = 4.dp, bottom = 10.dp)
        ) {
            val tableScroll = rememberScrollState()
            Row(Modifier.fillMaxSize()) {
                // 左：节次 / 时间
                Column(Modifier.width(54.dp).fillMaxHeight().verticalScroll(tableScroll)) {
                    Spacer(Modifier.height(30.dp))
                    slots.forEach { slot ->
                        if (slot is Int) {
                            val index = slot
                            val period = settings.periods[index]
                            Column(
                                Modifier.fillMaxWidth().height(56.dp),
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.Center
                            ) {
                                Text(
                                    "${index + 1}",
                                    style = AppType.label.copy(fontWeight = FontWeight.SemiBold),
                                    color = Ink.ink
                                )
                                Text(
                                    period.startText,
                                    style = AppType.micro.copy(fontSize = 10.sp),
                                    color = Ink.muted
                                )
                                Text(
                                    period.endText,
                                    style = AppType.micro.copy(fontSize = 10.sp),
                                    color = Ink.faint
                                )
                            }
                        } else {
                            Box(Modifier.fillMaxWidth().height(18.dp), contentAlignment = Alignment.Center) {
                                Text(
                                    slot as String,
                                    style = AppType.micro.copy(fontSize = 10.sp),
                                    color = Ink.faint
                                )
                            }
                        }
                    }
                }

                // 右：星期表头 + 网格
                Column(Modifier.weight(1f - 0.382f * panelProgress).fillMaxHeight()) {
                    Row(Modifier.fillMaxWidth().height(30.dp)) {
                        for (day in 1..7) {
                            val colWeight = if (day <= 5) 1f else weekendWeight.coerceAtLeast(0.0001f)
                            val date = settings.weekStart(week).plusDays((day - 1).toLong())
                            val isToday = date == today
                            if (day <= 5 || weekendWeight > 0.01f) {
                                Text(
                                    if (isToday) "${WEEKDAY_NAMES[day - 1]} · 今天" else WEEKDAY_NAMES[day - 1],
                                    style = AppType.meta.copy(
                                        fontWeight = if (isToday) FontWeight.SemiBold else FontWeight.Normal
                                    ),
                                    color = if (isToday) MaterialTheme.colorScheme.primary else Ink.muted,
                                    textAlign = TextAlign.Center,
                                    modifier = Modifier.weight(colWeight)
                                )
                            }
                        }
                    }
                    Column(Modifier.weight(1f).verticalScroll(tableScroll)) {
                        BoxWithConstraints(Modifier.fillMaxWidth()) {
                            Row(Modifier.fillMaxWidth()) {
                                for (day in 1..7) {
                                    val colWeight = if (day <= 5) 1f else weekendWeight.coerceAtLeast(0.0001f)
                                    if (day > 5 && weekendWeight <= 0.01f) continue
                                    val date = settings.weekStart(week).plusDays((day - 1).toLong())
                                    val isToday = date == today
                                    val dayCourses = courseLikes.filter { it.weekday == day }
                                    // 本周课程正常色在上层；非本周课程灰色垫在下层，只画没被盖住的片段
                                    val dayLayout = layoutDay(
                                        dayCourses = dayCourses,
                                        week = week,
                                        periodCount = settings.periodCount,
                                        showInactiveCourses = settings.showInactiveCourses
                                    )
                                    Box(
                                        Modifier.weight(colWeight).fillMaxHeight()
                                            .background(
                                                if (isToday) MaterialTheme.colorScheme.primary.copy(alpha = 0.05f)
                                                else Color.Transparent
                                            )
                                            .clickable(
                                                interactionSource = remember { MutableInteractionSource() },
                                                indication = null
                                            ) { }
                                    ) {
                                        Column(Modifier.fillMaxWidth()) {
                                            slots.forEach { slot ->
                                                if (slot is Int) {
                                                    TimetableEmptyCell {
                                                        requestPanelChange {
                                                            settingsOpen = false
                                                            editing = null
                                                            newSlot = day to (slot + 1)
                                                        }
                                                    }
                                                } else {
                                                    Box(
                                                        Modifier.fillMaxWidth().height(18.dp)
                                                            .background(Ink.surfaceHigh.copy(alpha = 0.65f))
                                                    )
                                                }
                                            }
                                        }
                                        // 先画 ghost（下层），再画本周课程（上层）：后画的盖住先画的
                                        // 零节次（periods 为空）时不画课程块，避免 coerceIn(0,-1) 崩溃。
                                        if (periodTops.isNotEmpty()) dayLayout.ghosts.forEach { ghostPlacement ->
                                            val c = ghostPlacement.course
                                            CourseBlock(
                                                course = c,
                                                startPeriod = ghostPlacement.startPeriod,
                                                endPeriod = ghostPlacement.endPeriod,
                                                overlapCount = 1,
                                                ghost = true,
                                                top = periodTops[(ghostPlacement.startPeriod - 1).coerceIn(0, periodTops.lastIndex)].dp,
                                                height = blockHeight(periodTops, ghostPlacement.startPeriod, ghostPlacement.endPeriod),
                                                onClick = { openCourse(c) }
                                            )
                                        }
                                        if (periodTops.isNotEmpty()) dayLayout.active.forEach { activePlacement ->
                                            val c = activePlacement.course
                                            CourseBlock(
                                                course = c,
                                                startPeriod = activePlacement.startPeriod,
                                                endPeriod = activePlacement.endPeriod,
                                                overlapCount = overlapCounts[c.id] ?: 1,
                                                ghost = false,
                                                top = periodTops[(activePlacement.startPeriod - 1).coerceIn(0, periodTops.lastIndex)].dp,
                                                height = blockHeight(periodTops, activePlacement.startPeriod, activePlacement.endPeriod),
                                                onClick = { openCourse(c) }
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }

                // 右：设置 / 编辑面板
                if (panelProgress > 0.01f) {
                    Spacer(Modifier.width(12.dp))
                    Box(
                        Modifier.weight(0.382f * panelProgress).fillMaxHeight()
                            .clip(RoundedCornerShape(22.dp))
                            .background(Ink.surface)
                            .border(1.dp, Ink.outline, RoundedCornerShape(22.dp))
                    ) {
                        when {
                            settingsOpen -> TimetableSettingsPanel(
                                settings = settings,
                                courses = courses,
                                store = store,
                                onChanged = onChanged,
                                generation = panelGeneration,
                                onUserClose = { userClosePanel() },
                                leaveGuard = leaveGuard,
                                onLeaveCancelled = { onPanelLeaveCancelled() },
                                onClose = {
                                    settingsOpen = false
                                    onPanelClosed()
                                }
                            )
                            else -> CourseEditorPanel(
                                existing = editing,
                                initialWeekday = newSlot?.first,
                                initialPeriod = newSlot?.second,
                                settings = settings,
                                store = store,
                                onChanged = onChanged,
                                generation = panelGeneration,
                                onUserClose = { userClosePanel() },
                                leaveGuard = leaveGuard,
                                onLeaveCancelled = { onPanelLeaveCancelled() },
                                onClose = {
                                    editing = null
                                    newSlot = null
                                    onPanelClosed()
                                }
                            )
                        }
                    }
                }
            }
        }
    }
}

/** 课程块高度：跨节高度减 4dp 间距。 */
private fun blockHeight(periodTops: IntArray, startPeriod: Int, endPeriod: Int): Dp {
    val startTop = periodTops[(startPeriod - 1).coerceIn(0, periodTops.lastIndex)]
    val endTop = periodTops[(endPeriod - 1).coerceIn(0, periodTops.lastIndex)]
    return (endTop + 56 - startTop - 4).dp
}

/**
 * 课程块：字段与折叠顺序对齐 Android（M-U06-10），圆角 8dp，标题/辅助文字都有对比度兜底。
 * 非本周灰块只用中性令牌，且不显示 `⚠N`。
 */
@Composable
private fun CourseBlock(
    course: CourseLike,
    startPeriod: Int,
    endPeriod: Int,
    overlapCount: Int,
    ghost: Boolean,
    top: Dp,
    height: Dp,
    onClick: () -> Unit
) {
    val fontScale = LocalDensity.current.fontScale
    val content = remember(course, startPeriod, endPeriod, overlapCount, ghost, height, fontScale) {
        TimetableBlockStyle.content(
            name = course.name,
            room = course.room,
            teacher = course.teacher,
            note = course.note,
            startPeriod = startPeriod,
            endPeriod = endPeriod,
            overlapCount = overlapCount,
            heightDp = height.value,
            fontScale = fontScale,
            ghost = ghost
        )
    }
    val colors = remember(course.color, ghost, isLightTheme) {
        TimetableBlockStyle.colors(
            base = Palette.color(course.color),
            background = Ink.surface,
            surfaceHigh = Ink.surfaceHigh,
            outline = Ink.outline,
            dark = !isLightTheme,
            ghost = ghost
        )
    }
    Column(
        Modifier.fillMaxWidth().padding(horizontal = 3.dp)
            .offset(y = top)
            .height(height)
            .clip(RoundedCornerShape(TimetableBlockStyle.corner))
            .background(colors.container)
            .border(1.dp, colors.border, RoundedCornerShape(TimetableBlockStyle.corner))
            .clickable(onClick = onClick)
            .padding(horizontal = 5.dp, vertical = 4.dp)
    ) {
        Text(
            content.title,
            style = AppType.meta.copy(
                fontWeight = FontWeight.SemiBold,
                lineHeight = TimetableBlockStyle.titleLineHeight
            ),
            color = colors.title,
            maxLines = content.maxTitleLines,
            overflow = TextOverflow.Ellipsis
        )
        content.lines.forEach { line ->
            when (line) {
                CourseBlockLine.RoomTeacher -> Text(
                    content.roomTeacher.orEmpty(),
                    style = AppType.micro.copy(fontSize = 10.sp),
                    color = colors.meta,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                CourseBlockLine.Period -> Text(
                    content.period,
                    style = AppType.micro.copy(fontSize = 10.sp),
                    color = colors.meta,
                    maxLines = 1
                )
                CourseBlockLine.Note -> Text(
                    content.note.orEmpty(),
                    style = AppType.micro.copy(fontSize = 10.sp),
                    color = colors.meta,
                    maxLines = content.noteMaxLines,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
    }
}

/** 空格子：鼠标悬浮时淡出一个 +，点一下新建。 */
@Composable
private fun TimetableEmptyCell(onClick: () -> Unit) {
    val hoverSource = remember { MutableInteractionSource() }
    val hovered by hoverSource.collectIsHoveredAsState()
    Box(
        Modifier.fillMaxWidth().height(56.dp)
            .hoverable(hoverSource)
            .background(if (hovered) Ink.surfaceHigh.copy(alpha = 0.35f) else Color.Transparent)
            .border(0.5.dp, Ink.outline.copy(alpha = 0.5f))
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onClick = onClick
            ),
        contentAlignment = Alignment.Center
    ) {
        if (hovered) {
            Text("+", style = AppType.title.copy(fontSize = 18.sp), color = Ink.faint.copy(alpha = 0.6f))
        }
    }
}

@Composable
private fun HeadChip(text: String, enabled: Boolean = true, onClick: () -> Unit) {
    Box(
        Modifier.clip(RoundedCornerShape(10.dp))
            .background(if (enabled) Ink.surfaceHigh else Ink.surfaceHigh.copy(alpha = 0.4f))
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 7.dp)
    ) {
        Text(text, style = AppType.meta, color = if (enabled) Ink.muted else Ink.faint)
    }
}

// ---------------- 课程编辑器 ----------------

@Composable
private fun CourseEditorPanel(
    existing: Merger.Entity?,
    initialWeekday: Int?,
    initialPeriod: Int?,
    settings: TimetableSettings,
    store: Store,
    onChanged: () -> Unit,
    generation: Int = 0,
    onUserClose: () -> Unit = {},
    leaveGuard: TimetableLeaveGuard? = null,
    onLeaveCancelled: () -> Unit = {},
    onClose: () -> Unit
) {
    val initial = remember(existing?.id, settings.totalWeeks, generation) {
        CourseEditorState(
            name = existing?.data?.get("name")?.toString() ?: "",
            room = existing?.data?.get("room")?.toString() ?: "",
            teacher = existing?.data?.get("teacher")?.toString() ?: "",
            weekday = (existing?.data?.get("weekday") as? Number)?.toInt() ?: initialWeekday ?: 1,
            startPeriod = (existing?.data?.get("startPeriod") as? Number)?.toInt() ?: initialPeriod ?: 1,
            endPeriod = (existing?.data?.get("endPeriod") as? Number)?.toInt() ?: initialPeriod ?: 1,
            // 旧数据 weeks="" 表示每周：打开编辑器时展开成全周，保存写显式集合。
            weeks = editorWeeks(existing?.data?.get("weeks")?.toString() ?: "", settings.totalWeeks),
            color = (existing?.data?.get("color") as? Number)?.toInt() ?: 0,
            note = existing?.data?.get("note")?.toString() ?: ""
        )
    }
    var draft by remember(existing?.id, generation) { mutableStateOf(initial) }
    var error by remember(existing?.id, generation) { mutableStateOf<String?>(null) }
    var copyMode by remember(existing?.id, generation) { mutableStateOf(false) }
    var pendingConflicts by remember(existing?.id, generation) { mutableStateOf<List<CourseLike>?>(null) }
    var confirmDelete by remember(existing?.id, generation) { mutableStateOf(false) }
    var confirmDiscard by remember(existing?.id, generation) { mutableStateOf(false) }
    val periodCount = settings.periodCount.coerceAtLeast(1)
    val dirty = draft != initial

    fun requestClose() {
        if (dirty) confirmDiscard = true else onClose()
    }

    // 把脏状态与关闭入口交给 Main：切页/退出/页内换面板都走同一个确认。
    val guardToken = remember { Any() }
    LaunchedEffect(dirty) {
        leaveGuard?.register(guardToken, dirty) { requestClose() }
    }
    DisposableEffect(guardToken) {
        onDispose { leaveGuard?.unregister(guardToken) }
    }

    fun save(conflictConfirmed: Boolean = false) {
        val validation = courseValidationError(
            name = draft.name, room = draft.room, teacher = draft.teacher, note = draft.note.trim(),
            weekday = draft.weekday, startPeriod = draft.startPeriod, endPeriod = draft.endPeriod,
            periodCount = periodCount, color = draft.color, weeks = draft.weeksWire,
            totalWeeks = settings.totalWeeks,
            requireWeeks = true
        )
        if (validation != null) {
            error = validation
            pendingConflicts = null
            return
        }
        val conflicts = store.courses()
            .filter { copyMode || it.id != existing?.id }
            .map { it.toCourseProjection() }
            .filter {
                it.weekday == draft.weekday && it.startPeriod <= draft.endPeriod &&
                    draft.startPeriod <= it.endPeriod &&
                    weeksIntersect(it.weeks, draft.weeksWire)
            }
        if (conflictBlocksSave(conflicts.size, conflictConfirmed)) {
            pendingConflicts = conflicts
            error = null
            return
        }
        error = null
        pendingConflicts = null
        try {
            if (draft.weekday > 5 && !settings.showWeekends) {
                store.saveTimetable(settings.copy(showWeekends = true))
            }
            if (existing == null || copyMode) {
                store.createCourse(
                    draft.name.trim(), draft.room, draft.teacher, draft.weekday,
                    draft.startPeriod, draft.endPeriod, draft.weeksWire, draft.color, draft.note.trim()
                )
            } else {
                store.updateCourse(
                    existing, draft.name.trim(), draft.room, draft.teacher, draft.weekday,
                    draft.startPeriod, draft.endPeriod, draft.weeksWire, draft.color, draft.note.trim()
                )
            }
        } catch (failure: Exception) {
            // 写入失败：面板保持打开并显示错误，不假装保存成功。
            error = failure.message ?: "保存失败，请重试"
            return
        }
        onChanged()
        onClose()
    }

    val closeRequest by rememberUpdatedState { requestClose() }
    DisposableEffect(Unit) {
        TimetablePanelCloseRequest.handler = { closeRequest() }
        onDispose { TimetablePanelCloseRequest.handler = null }
    }

    Box(Modifier.fillMaxSize()) {
        Column(Modifier.fillMaxSize().padding(18.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    when {
                        copyMode -> "复制课程"
                        existing == null -> "新建课程"
                        else -> "编辑课程"
                    },
                    style = AppType.label.copy(fontWeight = FontWeight.SemiBold),
                    color = Ink.muted,
                    modifier = Modifier.weight(1f)
                )
                QIconButton(onClick = { onUserClose() }, size = 26.dp) {
                    Text("×", style = AppType.meta, color = Ink.muted)
                }
            }
            Spacer(Modifier.height(12.dp))
            // 字段区可滚动，保存动作固定在底部：错误永远紧贴保存按钮上方可见。
            Column(Modifier.weight(1f).verticalScroll(rememberScrollState())) {
            AppTextField(
                draft.name,
                { draft = draft.copy(name = it) },
                "课程名称",
                Modifier.fillMaxWidth(),
                height = 46.dp,
                textStyle = AppType.title.copy(fontSize = 18.sp),
                autoFocus = true
            )
            Spacer(Modifier.height(10.dp))
            AppTextField(draft.room, { draft = draft.copy(room = it) }, "教室（可选）", Modifier.fillMaxWidth())
            Spacer(Modifier.height(8.dp))
            AppTextField(draft.teacher, { draft = draft.copy(teacher = it) }, "老师（可选）", Modifier.fillMaxWidth())
            Spacer(Modifier.height(12.dp))
            Text("星期", style = AppType.micro, color = Ink.faint)
            Spacer(Modifier.height(5.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                for (d in 1..7) {
                    ToggleChip(WEEKDAY_NAMES[d - 1].replace("周", ""), draft.weekday == d, MaterialTheme.colorScheme.primary) {
                        draft = draft.copy(weekday = d)
                    }
                }
            }
            Spacer(Modifier.height(10.dp))
            Text("节次", style = AppType.micro, color = Ink.faint)
            Spacer(Modifier.height(5.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                NumStepper(draft.startPeriod, 1, periodCount) {
                    draft = draft.copy(startPeriod = it, endPeriod = if (draft.endPeriod < it) it else draft.endPeriod)
                }
                Spacer(Modifier.width(8.dp))
                Text("至", style = AppType.meta, color = Ink.faint)
                Spacer(Modifier.width(8.dp))
                NumStepper(draft.endPeriod, 1, periodCount) {
                    draft = draft.copy(endPeriod = it, startPeriod = if (draft.startPeriod > it) it else draft.startPeriod)
                }
            }
            Spacer(Modifier.height(10.dp))
            Text("上课周数（至少一周）", style = AppType.micro, color = Ink.faint)
            Spacer(Modifier.height(5.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                QButton("全选", ButtonRole.Tertiary, onClick = {
                    draft = draft.copy(weeks = applyWeeksQuick(draft.weeks, WeeksQuick.All, settings.totalWeeks))
                })
                QButton("单周", ButtonRole.Tertiary, onClick = {
                    draft = draft.copy(weeks = applyWeeksQuick(draft.weeks, WeeksQuick.Odd, settings.totalWeeks))
                })
                QButton("双周", ButtonRole.Tertiary, onClick = {
                    draft = draft.copy(weeks = applyWeeksQuick(draft.weeks, WeeksQuick.Even, settings.totalWeeks))
                })
            }
            Spacer(Modifier.height(5.dp))
            val maxW = settings.totalWeeks.coerceIn(1, 40)
            Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
                for (rowStart in 1..maxW step 10) {
                    Row(horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                        for (w in rowStart until minOf(rowStart + 10, maxW + 1)) {
                            ToggleChip("$w", w in draft.weeks, MaterialTheme.colorScheme.primary) {
                                val set = draft.weeks.toMutableSet()
                                if (!set.add(w)) set.remove(w)
                                draft = draft.copy(weeks = set)
                            }
                        }
                    }
                }
            }
            Spacer(Modifier.height(10.dp))
            Text("颜色", style = AppType.micro, color = Ink.faint)
            Spacer(Modifier.height(6.dp))
            Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
                for (rowStart in 0 until Palette.size step 10) {
                    Row(horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                        for (i in rowStart until minOf(rowStart + 10, Palette.size)) {
                            Box(
                                Modifier.size(20.dp).clip(CircleShape).background(Palette.color(i))
                                    .clickable { draft = draft.copy(color = i) },
                                contentAlignment = Alignment.Center
                            ) {
                                if (draft.color == i) {
                                    Text("✓", style = AppType.micro, color = Palette.textOn(i))
                                }
                            }
                        }
                    }
                }
            }
            Spacer(Modifier.height(10.dp))
            AppTextField(
                draft.note,
                { draft = draft.copy(note = it) },
                "备注（可选）",
                Modifier.fillMaxWidth(),
                height = 78.dp,
                singleLine = false
            )
            Spacer(Modifier.height(3.dp))
            Text(
                "${noteCodePointCount(draft.note)}/2000",
                style = AppType.micro,
                color = if (noteCodePointCount(draft.note) > 2000) Ink.dangerText else Ink.faint
            )
            }
            if (error != null) {
                Spacer(Modifier.height(8.dp))
                Column(
                    Modifier.fillMaxWidth()
                        .clip(RoundedCornerShape(8.dp))
                        .background(Ink.danger.copy(alpha = 0.10f))
                        .border(1.dp, Ink.danger.copy(alpha = 0.35f), RoundedCornerShape(8.dp))
                        .padding(horizontal = 10.dp, vertical = 7.dp)
                ) {
                    Text("无法保存，请检查：", style = AppType.micro, color = Ink.dangerText)
                    Spacer(Modifier.height(2.dp))
                    Text("· ${error!!}", style = AppType.micro, color = Ink.dangerText)
                }
            }
            Spacer(Modifier.height(10.dp))
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                if (existing != null) {
                    QButton(
                        if (copyMode) "复制中" else "复制课程",
                        ButtonRole.Secondary,
                        enabled = !copyMode,
                        onClick = {
                            draft = draft.copy(
                                name = copyCourseName(draft.name),
                                weeks = if (draft.weeks.isEmpty()) {
                                    (1..settings.totalWeeks).toSet()
                                } else draft.weeks
                            )
                            copyMode = true
                            error = null
                            pendingConflicts = null
                        }
                    )
                    // 复制模式下“删除”针对的仍是原课程，容易误删：只在编辑原课程时提供。
                    if (!copyMode) {
                        Spacer(Modifier.width(12.dp))
                        QButton("删除", ButtonRole.DestructiveTrigger, onClick = { confirmDelete = true })
                    }
                    Spacer(Modifier.weight(1f))
                } else {
                    Spacer(Modifier.weight(1f))
                }
                QButton("取消", ButtonRole.Secondary, onClick = { onUserClose() })
                Spacer(Modifier.width(8.dp))
                QButton("保存", ButtonRole.Primary, onClick = { save() })
            }
        }
        if (confirmDelete && existing != null) {
            QConfirmDialog(
                title = "删除课程？",
                message = "「${existing.data["name"]?.toString() ?: "课程"}」将从课表中删除；历史课表的归档不受影响。",
                confirmText = "删除",
                cancelText = "取消",
                onConfirm = {
                    confirmDelete = false
                    store.deleteCourse(existing)
                    onChanged()
                    onClose()
                },
                onDismiss = { confirmDelete = false }
            )
        }
        if (pendingConflicts != null) {
            val names = pendingConflicts!!.joinToString("、") {
                "${it.name}（${WEEKDAY_NAMES[(it.weekday - 1).coerceIn(0, 6)]} ${TimetableBlockStyle.periodLabel(it.startPeriod, it.endPeriod)}）"
            }
            QConfirmDialog(
                title = "时间冲突",
                message = "与以下课程时间冲突：$names。可以返回修改，或仍然保存（允许重叠）。",
                confirmText = "仍然保存",
                cancelText = "返回修改",
                onConfirm = {
                    pendingConflicts = null
                    // 显式带上“已确认冲突”，否则会在同一调用栈里重新拦截（V-B5D-01）。
                    save(conflictConfirmed = true)
                },
                onDismiss = { pendingConflicts = null }
            )
        }
        if (confirmDiscard) {
            DiscardChangesDialog(
                title = "有未保存的修改",
                onSave = {
                    confirmDiscard = false
                    save()
                },
                onDiscard = {
                    confirmDiscard = false
                    onClose()
                },
                onCancel = {
                    confirmDiscard = false
                    onLeaveCancelled()
                }
            )
        }
    }
}

/**
 * 脏退出确认：保存 / 放弃 / 取消，默认焦点在“取消”（安全项）。
 */
@Composable
private fun DiscardChangesDialog(
    title: String,
    onSave: () -> Unit,
    onDiscard: () -> Unit,
    onCancel: () -> Unit
) {
    val cancelFocus = remember { FocusRequester() }
    val discardFocus = remember { FocusRequester() }
    val saveFocus = remember { FocusRequester() }
    DialogScrim(
        onClose = onCancel,
        initialFocus = cancelFocus,
        firstFocus = cancelFocus,
        lastFocus = saveFocus
    ) {
        Column(
            Modifier.width(440.dp).clip(RoundedCornerShape(CardTokens.dialogRadius))
                .background(Ink.surface)
                .border(1.dp, Ink.outline, RoundedCornerShape(CardTokens.dialogRadius))
                .padding(20.dp)
        ) {
            Text(title, style = AppType.section, color = Ink.ink)
            Spacer(Modifier.height(10.dp))
            Text(
                "关闭后当前修改会丢失。可以保存后关闭、放弃修改，或继续编辑。",
                style = AppType.body,
                color = Ink.muted
            )
            Spacer(Modifier.height(18.dp))
            QDialogActions {
                QButton("保存", ButtonRole.Primary, onClick = onSave, modifier = Modifier.focusRequester(saveFocus))
                Spacer(Modifier.width(8.dp))
                QButton("放弃修改", ButtonRole.DestructiveTrigger, onClick = onDiscard, modifier = Modifier.focusRequester(discardFocus))
                Spacer(Modifier.width(8.dp))
                QButton("取消", ButtonRole.Cancel, onClick = onCancel, modifier = Modifier.focusRequester(cancelFocus))
            }
        }
    }
}

@Composable
private fun NumStepper(value: Int, min: Int, max: Int, onChange: (Int) -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Box(
            Modifier.size(26.dp).clip(RoundedCornerShape(8.dp)).background(Ink.surfaceHigh)
                .clickable(enabled = value > min) { if (value > min) onChange(value - 1) },
            contentAlignment = Alignment.Center
        ) { Text("−", style = AppType.meta, color = if (value > min) Ink.muted else Ink.faint) }
        Text(" $value ", style = AppType.meta, color = Ink.ink)
        Box(
            Modifier.size(26.dp).clip(RoundedCornerShape(8.dp)).background(Ink.surfaceHigh)
                .clickable(enabled = value < max) { if (value < max) onChange(value + 1) },
            contentAlignment = Alignment.Center
        ) { Text("+", style = AppType.meta, color = if (value < max) Ink.muted else Ink.faint) }
    }
}

/** 分钟步进器：显示 HH:mm，每次 ±5 分钟。 */
@Composable
private fun MinuteStepper(minute: Int, onChange: (Int) -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Box(
            Modifier.size(24.dp).clip(RoundedCornerShape(7.dp)).background(Ink.surfaceHigh)
                .clickable { onChange(minute - 5) },
            contentAlignment = Alignment.Center
        ) { Text("−", style = AppType.micro, color = Ink.muted) }
        Text(
            formatMinuteAllowEndOfDay(minute),
            style = AppType.micro,
            color = Ink.ink,
            modifier = Modifier.padding(horizontal = 6.dp)
        )
        Box(
            Modifier.size(24.dp).clip(RoundedCornerShape(7.dp)).background(Ink.surfaceHigh)
                .clickable { onChange(minute + 5) },
            contentAlignment = Alignment.Center
        ) { Text("+", style = AppType.micro, color = Ink.muted) }
    }
}

// ---------------- 课表设置 ----------------

/** 设置面板的草稿：单独一份才能判断“有未保存改动”。 */
private data class SettingsDraft(
    val semester: String,
    val totalWeeks: String,
    val showWeekends: Boolean,
    val showInactive: Boolean,
    val morning: Int,
    val afternoon: Int,
    val evening: Int,
    val periodMinutes: Int,
    val breakMinutes: Int,
    val periods: List<PeriodTime>
)

private fun draftOf(settings: TimetableSettings) = SettingsDraft(
    semester = settings.semesterMonday.toString(),
    totalWeeks = settings.totalWeeks.toString(),
    showWeekends = settings.showWeekends,
    showInactive = settings.showInactiveCourses,
    morning = settings.morningCount,
    afternoon = settings.afternoonCount,
    evening = settings.eveningCount,
    periodMinutes = settings.periodMinutes,
    breakMinutes = settings.breakMinutes,
    periods = settings.periods
)

/** 课表设置面板：学期开始、总周数、节次生成等。 */
@Composable
private fun TimetableSettingsPanel(
    settings: TimetableSettings,
    courses: List<Merger.Entity>,
    store: Store,
    onChanged: () -> Unit,
    generation: Int = 0,
    onUserClose: () -> Unit = {},
    leaveGuard: TimetableLeaveGuard? = null,
    onLeaveCancelled: () -> Unit = {},
    onClose: () -> Unit
) {
    val initial = remember(settings, generation) { draftOf(settings) }
    var draft by remember(settings, generation) { mutableStateOf(initial) }
    // 同一设置面板按 generation 重建时，所有瞬态也一起回到基线，避免继承旧弹窗/错误。
    var archives by remember(generation) { mutableStateOf(store.timetableArchives()) }
    var confirmNewSemester by remember(generation) { mutableStateOf(false) }
    var viewingArchive by remember(generation) { mutableStateOf<Store.TimetableArchiveRecord?>(null) }
    var archiveToDelete by remember(generation) { mutableStateOf<Store.TimetableArchiveRecord?>(null) }
    var settingsError by remember(generation) { mutableStateOf<String?>(null) }
    var periodsError by remember(generation) { mutableStateOf<String?>(null) }
    var confirmRestoreDefaults by remember(generation) { mutableStateOf(false) }
    var confirmRegenerate by remember(generation) { mutableStateOf(false) }
    var pendingSaveRebuild by remember(generation) { mutableStateOf(false) }
    var confirmDiscard by remember(generation) { mutableStateOf(false) }
    val dirty = draft != initial

    fun requestClose() {
        if (dirty) confirmDiscard = true else onClose()
    }

    val guardToken = remember { Any() }
    LaunchedEffect(dirty) {
        leaveGuard?.register(guardToken, dirty) { requestClose() }
    }
    DisposableEffect(guardToken) {
        onDispose { leaveGuard?.unregister(guardToken) }
    }

    fun applyPeriodEdit(index: Int, newStart: Int?, newEnd: Int?) {
        val list = draft.periods.toMutableList()
        val current = list.getOrNull(index) ?: return
        list[index] = if (newStart != null) {
            val start = newStart.coerceIn(0, 1435)
            current.copy(startMinute = start, endMinute = (start + (current.endMinute - current.startMinute)).coerceAtMost(1440))
        } else {
            current.copy(endMinute = (newEnd ?: current.endMinute).coerceIn(current.startMinute + 5, 1440))
        }
        val reflowed = reflowAfter(list, index, draft.breakMinutes)
        val bad = reflowed.firstOrNull { it.startMinute !in 0..1439 || it.endMinute !in 1..1440 || it.startMinute >= it.endMinute }
        if (bad != null) {
            periodsError = "第 ${reflowed.indexOf(bad) + 1} 节起止时间不合法或超过 24:00，请先调整前面的节次"
            return
        }
        periodsError = null
        draft = draft.copy(periods = reflowed)
    }

    fun save(rebuildConfirmed: Boolean = false) {
        val totalPeriods = draft.morning + draft.afternoon + draft.evening
        if (totalPeriods < 1) {
            settingsError = "至少需要 1 个节次"
            return
        }
        if (totalPeriods > 24) {
            settingsError = "总节数最多 24"
            return
        }
        val sem = runCatching { LocalDate.parse(draft.semester.trim()) }.getOrNull()
        if (sem == null) {
            settingsError = "学期开始日期格式应为 YYYY-MM-DD"
            return
        }
        if (draft.periods.any { it.startMinute >= it.endMinute || it.endMinute > 1440 }) {
            settingsError = "逐节时间不合法：开始必须早于结束，且不超过 24:00"
            return
        }
        // 节数与逐节条数不一致：保存会按参数重建，必须先确认（不能静默重置自定义时间）。
        if (draft.periods.size != totalPeriods && !rebuildConfirmed) {
            pendingSaveRebuild = true
            settingsError = null
            return
        }
        settingsError = null
        val normalized = TimetableSettings.mondayOf(sem)
        val effectivePeriods = if (draft.periods.size != totalPeriods) {
            TimetableSettings.generatePeriods(draft.morning, draft.afternoon, draft.evening, draft.periodMinutes, draft.breakMinutes)
        } else {
            draft.periods
        }
        // 重新生成也可能是非法值（节数 × 时长超过当天 24:00）：明确报错，不写 Store。
        if (effectivePeriods.any { it.startMinute !in 0..1439 || it.endMinute !in 1..1440 || it.startMinute >= it.endMinute }) {
            settingsError = "生成的节次时间不合法（超过 24:00 或起止倒置）：请减少节数、每节分钟或课间后重试"
            return
        }
        // 旧数据总周数 > 40：用户没改这一项时原样保留（F06 残余口径），改了才限制到 1..40。
        val typedWeeks = draft.totalWeeks.toIntOrNull() ?: settings.totalWeeks
        val effectiveWeeks = if (settings.totalWeeks > 40 && typedWeeks == settings.totalWeeks) {
            settings.totalWeeks
        } else {
            typedWeeks.coerceIn(1, 40)
        }
        store.saveTimetable(
            settings.copy(
                semesterMonday = normalized,
                totalWeeks = effectiveWeeks,
                showWeekends = draft.showWeekends,
                showInactiveCourses = draft.showInactive,
                morningCount = draft.morning,
                afternoonCount = draft.afternoon,
                eveningCount = draft.evening,
                periodMinutes = draft.periodMinutes,
                breakMinutes = draft.breakMinutes,
                periods = effectivePeriods
            )
        )
        onChanged()
        onClose()
    }

    val closeRequest by rememberUpdatedState { requestClose() }
    DisposableEffect(Unit) {
        TimetablePanelCloseRequest.handler = { closeRequest() }
        onDispose { TimetablePanelCloseRequest.handler = null }
    }

    Box(Modifier.fillMaxSize()) {
        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(18.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    "课表设置",
                    style = AppType.label.copy(fontWeight = FontWeight.SemiBold),
                    color = Ink.muted,
                    modifier = Modifier.weight(1f)
                )
                QIconButton(onClick = { onUserClose() }, size = 26.dp) {
                    Text("×", style = AppType.meta, color = Ink.muted)
                }
            }
            Spacer(Modifier.height(12.dp))
            Text("学期开始（第 1 周周一）", style = AppType.micro, color = Ink.faint)
            Spacer(Modifier.height(5.dp))
            AppTextField(draft.semester, { draft = draft.copy(semester = it) }, "2025-09-01", Modifier.fillMaxWidth())
            Spacer(Modifier.height(10.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("总周数", style = AppType.micro, color = Ink.faint, modifier = Modifier.weight(1f))
                NumStepper(draft.totalWeeks.toIntOrNull() ?: 20, 1, 40) { draft = draft.copy(totalWeeks = it.toString()) }
            }
            Spacer(Modifier.height(6.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("显示周末", style = AppType.meta, color = Ink.muted, modifier = Modifier.weight(1f))
                ToggleChip(if (draft.showWeekends) "显示" else "隐藏", draft.showWeekends, MaterialTheme.colorScheme.primary) {
                    draft = draft.copy(showWeekends = !draft.showWeekends)
                }
            }
            Spacer(Modifier.height(6.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("灰显非本周课程", style = AppType.meta, color = Ink.muted, modifier = Modifier.weight(1f))
                ToggleChip(if (draft.showInactive) "开" else "关", draft.showInactive, MaterialTheme.colorScheme.primary) {
                    draft = draft.copy(showInactive = !draft.showInactive)
                }
            }
            Spacer(Modifier.height(12.dp))
            Text("节次生成", style = AppType.micro, color = Ink.faint)
            Spacer(Modifier.height(6.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("上午", style = AppType.meta, color = Ink.muted, modifier = Modifier.width(40.dp))
                NumStepper(draft.morning, 0, 8) { draft = draft.copy(morning = it) }
                Spacer(Modifier.width(10.dp))
                Text("下午", style = AppType.meta, color = Ink.muted, modifier = Modifier.width(40.dp))
                NumStepper(draft.afternoon, 0, 8) { draft = draft.copy(afternoon = it) }
            }
            Spacer(Modifier.height(6.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("晚上", style = AppType.meta, color = Ink.muted, modifier = Modifier.width(40.dp))
                NumStepper(draft.evening, 0, 8) { draft = draft.copy(evening = it) }
            }
            Spacer(Modifier.height(6.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("每节分钟", style = AppType.meta, color = Ink.muted, modifier = Modifier.width(70.dp))
                NumStepper(draft.periodMinutes, 15, 120) { draft = draft.copy(periodMinutes = it) }
            }
            Spacer(Modifier.height(6.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("课间分钟", style = AppType.meta, color = Ink.muted, modifier = Modifier.width(70.dp))
                NumStepper(draft.breakMinutes, 0, 30) { draft = draft.copy(breakMinutes = it) }
            }
            Spacer(Modifier.height(6.dp))
            Text(
                "改上午/下午/晚上节数会重建作息并重置逐节自定义；只改时长/课间不会自动重排。",
                style = AppType.micro,
                color = Ink.faint
            )
            Spacer(Modifier.height(10.dp))
            QButton("按上方参数重新生成节次", ButtonRole.Secondary, onClick = { confirmRegenerate = true })
            Spacer(Modifier.height(6.dp))
            Text(
                "当前共 ${draft.periods.size} 节",
                style = AppType.micro,
                color = Ink.faint
            )
            Spacer(Modifier.height(8.dp))
            Text("逐节时间（改一节，后面的节次自动顺延）", style = AppType.micro, color = Ink.faint)
            Spacer(Modifier.height(5.dp))
            draft.periods.forEachIndexed { index, p ->
                Row(
                    Modifier.fillMaxWidth().padding(vertical = 2.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        "第 ${index + 1} 节",
                        style = AppType.micro,
                        color = Ink.muted,
                        modifier = Modifier.width(48.dp)
                    )
                    MinuteStepper(p.startMinute) { applyPeriodEdit(index, it, null) }
                    Text("–", style = AppType.micro, color = Ink.faint, modifier = Modifier.padding(horizontal = 4.dp))
                    MinuteStepper(p.endMinute) { applyPeriodEdit(index, null, it) }
                }
            }
            if (periodsError != null) {
                Spacer(Modifier.height(4.dp))
                Text(periodsError!!, style = AppType.micro, color = Ink.dangerText)
            }
            Spacer(Modifier.height(16.dp))
            Text("历史课表", style = AppType.micro, color = Ink.faint)
            Spacer(Modifier.height(5.dp))
            QButton("开始新课表（归档并清空）", ButtonRole.DestructiveTrigger, onClick = {
                if (courses.isEmpty()) {
                    confirmNewSemester = false
                } else {
                    confirmNewSemester = true
                }
            })
            if (confirmNewSemester) {
                QConfirmDialog(
                    title = "开始新课表？",
                    message = "当前 ${courses.size} 门课会先归档到「历史课表」，然后清空课表（日程不受影响）。" +
                        "归档只保存在本机、不会同步；清空课程会同步到其它已配对的已登录设备；课表设置不重置。",
                    confirmText = "归档并清空",
                    cancelText = "取消",
                    onConfirm = {
                        val name = "${settings.semesterMonday.year} 学期 · ${settings.totalWeeks} 周"
                        val payload = TimetableCodec.encode(settings, courses.map { it.toCourseLike() })
                        store.addTimetableArchive(name, payload, courses.size)
                        // 清空课程：逐条走 delete op，其它设备也会跟着清掉
                        courses.forEach { store.deleteEntity("course", it.id) }
                        archives = store.timetableArchives()
                        confirmNewSemester = false
                        onChanged()
                    },
                    onDismiss = { confirmNewSemester = false }
                )
            }
            Spacer(Modifier.height(8.dp))
            if (archives.isEmpty()) {
                Text("还没有归档的课表", style = AppType.micro, color = Ink.faint)
            }
            archives.forEach { record ->
                Row(
                    Modifier.fillMaxWidth().padding(vertical = 3.dp)
                        .clip(RoundedCornerShape(8.dp))
                        .background(Ink.surfaceHigh.copy(alpha = 0.5f))
                        .clickable { viewingArchive = record }
                        .padding(horizontal = 8.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(record.name, style = AppType.meta, color = Ink.ink, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(
                            "${record.courseCount} 门课 · ${formatMinuteDate(record.createdAt)} 归档",
                            style = AppType.micro,
                            color = Ink.faint
                        )
                    }
                    QIconButton(onClick = { archiveToDelete = record }, size = 24.dp) {
                        Text("×", style = AppType.meta, color = Ink.dangerText)
                    }
                }
            }
            viewingArchive?.let { rec ->
                Spacer(Modifier.height(8.dp))
                ArchiveDetail(
                    record = rec,
                    onClose = { viewingArchive = null }
                )
            }
            Spacer(Modifier.height(14.dp))
            if (settings.totalWeeks > 40) {
                Text(
                    "旧数据的学期总周数超过 40：未改这一项时会原样保留，改成新值时才限制为 1..40。",
                    style = AppType.micro,
                    color = Ink.warning
                )
                Spacer(Modifier.height(6.dp))
            }
            if (settingsError != null) {
                Text(settingsError!!, style = AppType.micro, color = Ink.dangerText)
                Spacer(Modifier.height(6.dp))
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                QButton("恢复默认", ButtonRole.Tertiary, onClick = { confirmRestoreDefaults = true })
                Spacer(Modifier.width(8.dp))
                QButton("保存", ButtonRole.Primary, onClick = { save() })
            }
        }

        if (confirmRestoreDefaults) {
            QConfirmDialog(
                title = "恢复默认设置？",
                message = "学期开始、总周数、显示开关与全部节次时间都会恢复默认值；未保存的修改会丢失。",
                confirmText = "恢复默认",
                cancelText = "取消",
                onConfirm = {
                    confirmRestoreDefaults = false
                    draft = draftOf(TimetableSettings())
                    periodsError = null
                    settingsError = null
                },
                onDismiss = { confirmRestoreDefaults = false }
            )
        }
        if (confirmRegenerate) {
            QConfirmDialog(
                title = "重新生成节次？",
                message = "会按上方上午/下午/晚上节数、每节分钟与课间重建全部节次时间，逐节自定义的起止时间会被覆盖。",
                confirmText = "重新生成",
                cancelText = "取消",
                onConfirm = {
                    confirmRegenerate = false
                    val generated = TimetableSettings.generatePeriods(
                        draft.morning, draft.afternoon, draft.evening, draft.periodMinutes, draft.breakMinutes
                    )
                    if (generated.any { it.startMinute !in 0..1439 || it.endMinute !in 1..1440 || it.startMinute >= it.endMinute }) {
                        periodsError = "按当前参数生成的节次超过 24:00，请减少节数、每节分钟或课间"
                    } else {
                        draft = draft.copy(periods = generated)
                        periodsError = null
                    }
                },
                onDismiss = { confirmRegenerate = false }
            )
        }
        if (pendingSaveRebuild) {
            QConfirmDialog(
                title = "节次数量与逐节时间不一致",
                message = "上午/下午/晚上节数之和是 ${draft.morning + draft.afternoon + draft.evening}，" +
                    "但逐节时间有 ${draft.periods.size} 条。继续保存会按上方参数重新生成作息，覆盖逐节自定义时间。",
                confirmText = "重新生成并保存",
                cancelText = "返回修改",
                onConfirm = {
                    pendingSaveRebuild = false
                    save(rebuildConfirmed = true)
                },
                onDismiss = { pendingSaveRebuild = false }
            )
        }
        if (confirmDiscard) {
            DiscardChangesDialog(
                title = "有未保存的设置修改",
                onSave = { confirmDiscard = false; save() },
                onDiscard = { confirmDiscard = false; onClose() },
                onCancel = {
                    confirmDiscard = false
                    onLeaveCancelled()
                }
            )
        }
        archiveToDelete?.let { record ->
            QConfirmDialog(
                title = "删除历史课表？",
                message = "「${record.name}」的归档（${record.courseCount} 门课）将从本机删除，不可恢复；当前课表不受影响。",
                confirmText = "删除归档",
                cancelText = "取消",
                onConfirm = {
                    archiveToDelete = null
                    store.deleteTimetableArchive(record.id)
                    archives = store.timetableArchives()
                    if (viewingArchive?.id == record.id) viewingArchive = null
                },
                onDismiss = { archiveToDelete = null }
            )
        }
    }
}

// ---------------- 归档详情（Q5=C：网格为主 + 清单摘要） ----------------

@Composable
private fun ArchiveDetail(
    record: Store.TimetableArchiveRecord,
    onClose: () -> Unit
) {
    val (arcSettings, arcCourses) = remember(record.id) { TimetableCodec.decode(record.payload) }
    val summary = remember(record.id) { archiveCourseSummary(arcCourses) }
    var arcWeek by remember(record.id) { mutableIntStateOf(1) }
    Column(
        Modifier.fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .background(Ink.surface)
            .border(1.dp, Ink.outline, RoundedCornerShape(10.dp))
            .padding(10.dp)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                record.name,
                style = AppType.meta.copy(fontWeight = FontWeight.SemiBold),
                color = Ink.ink,
                modifier = Modifier.weight(1f),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            QIconButton(onClick = onClose, size = 22.dp) {
                Text("×", style = AppType.meta, color = Ink.faint)
            }
        }
        Text(
            "学期开始 ${arcSettings.semesterMonday} · 共 ${arcSettings.totalWeeks} 周 · ${arcCourses.size} 门课（只读）",
            style = AppType.micro,
            color = Ink.faint
        )
        Spacer(Modifier.height(4.dp))
        if (arcCourses.isEmpty()) {
            Text("这份归档里没有课程", style = AppType.micro, color = Ink.faint)
        } else {
            Text(
                buildString {
                    append("${summary.courseCount} 门课 · 节次跨度 ${summary.periodRange}")
                    if (summary.notedCount > 0) append(" · ${summary.notedCount} 门有备注")
                },
                style = AppType.micro,
                color = Ink.muted
            )
            summary.rows.forEach { row ->
                Row(Modifier.fillMaxWidth().padding(vertical = 1.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(row.schedule, style = AppType.micro, color = Ink.faint, modifier = Modifier.width(96.dp))
                    Text(
                        listOfNotNull(row.name, row.note.ifEmpty { null }).joinToString(" · "),
                        style = AppType.micro,
                        color = Ink.ink,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f)
                    )
                }
            }
            if (summary.hiddenCount > 0) {
                Text("另有 ${summary.hiddenCount} 门课在下方网格中查看", style = AppType.micro, color = Ink.faint)
            }
            Spacer(Modifier.height(6.dp))
            ArchiveWeekGrid(
                settings = arcSettings,
                courses = arcCourses,
                week = arcWeek,
                onWeek = { arcWeek = it }
            )
        }
    }
}

/** 归档只读网格：周次可翻，块只画课程名，不带任何编辑动作。 */
@Composable
private fun ArchiveWeekGrid(
    settings: TimetableSettings,
    courses: List<CourseLike>,
    week: Int,
    onWeek: (Int) -> Unit
) {
    val total = settings.totalWeeks.coerceAtLeast(1)
    val safeWeek = week.coerceIn(1, total)
    val dayCount = if (settings.showWeekends) 7 else 5
    val rowHeight = 22.dp
    val breakHeight = 8.dp
    val overlaps = remember(courses, safeWeek) { overlapGroups(courses, safeWeek) }
    val counts = remember(courses, safeWeek) {
        courses.associate { it.id to blockOverlapCount(it, courses, safeWeek, ghost = false) }
    }
    Column(Modifier.fillMaxWidth()) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            QIconButton(onClick = { onWeek(safeWeek - 1) }, size = 22.dp, enabled = safeWeek > 1) {
                Text("‹", style = AppType.meta, color = if (safeWeek > 1) Ink.muted else Ink.faint)
            }
            Text(
                "第 $safeWeek 周",
                style = AppType.micro,
                color = Ink.muted,
                modifier = Modifier.padding(horizontal = 8.dp)
            )
            QIconButton(onClick = { onWeek(safeWeek + 1) }, size = 22.dp, enabled = safeWeek < total) {
                Text("›", style = AppType.meta, color = if (safeWeek < total) Ink.muted else Ink.faint)
            }
            if (overlaps.isNotEmpty()) {
                Spacer(Modifier.width(8.dp))
                Text(
                    "时间重叠 ${overlaps.sumOf { it.courses.size }} 门",
                    style = AppType.micro,
                    color = Ink.warning
                )
            }
        }
        Row(Modifier.fillMaxWidth()) {
            Spacer(Modifier.width(26.dp))
            for (day in 1..dayCount) {
                Text(
                    WEEKDAY_NAMES[day - 1],
                    style = AppType.micro,
                    color = Ink.muted,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.weight(1f)
                )
            }
        }
        Row(Modifier.fillMaxWidth()) {
            Column(Modifier.width(26.dp)) {
                settings.periods.forEachIndexed { index, _ ->
                    Box(Modifier.fillMaxWidth().height(rowHeight), contentAlignment = Alignment.Center) {
                        Text("${index + 1}", style = AppType.micro, color = Ink.faint)
                    }
                    if (index == settings.morningCount - 1 || index == settings.morningCount + settings.afternoonCount - 1) {
                        Spacer(Modifier.height(breakHeight))
                    }
                }
            }
            for (day in 1..dayCount) {
                val dayCourses = courses.filter { it.weekday == day }
                val layout = layoutDay(dayCourses, safeWeek, settings.periodCount, settings.showInactiveCourses)
                Box(Modifier.weight(1f).fillMaxHeight()) {
                    Column {
                        settings.periods.forEachIndexed { index, _ ->
                            Box(
                                Modifier.fillMaxWidth().height(rowHeight)
                                    .border(0.5.dp, Ink.outline.copy(alpha = 0.4f))
                            )
                            if (index == settings.morningCount - 1 || index == settings.morningCount + settings.afternoonCount - 1) {
                                Spacer(Modifier.height(breakHeight))
                            }
                        }
                    }
                    fun topOf(period: Int): Dp {
                        val p = (period - 1).coerceIn(0, settings.periods.lastIndex.coerceAtLeast(0))
                        val breaks = listOf(settings.morningCount - 1, settings.morningCount + settings.afternoonCount - 1)
                            .count { p > it }
                        return (p * 22 + breaks * 8).dp
                    }
                    layout.drawOrder.forEach { placement ->
                        val c = placement.course
                        val height = (topOf(placement.endPeriod) + rowHeight - topOf(placement.startPeriod) - 1.dp)
                        val fill = if (placement.ghost) {
                            androidx.compose.ui.graphics.lerp(Ink.surface, Ink.outline, 0.45f)
                        } else {
                            androidx.compose.ui.graphics.lerp(Ink.surface, Palette.color(c.color), 0.28f)
                        }
                        Column(
                            Modifier.fillMaxWidth().padding(horizontal = 1.dp)
                                .offset(y = topOf(placement.startPeriod))
                                .height(height)
                                .clip(RoundedCornerShape(3.dp))
                                .background(fill)
                                .padding(horizontal = 2.dp, vertical = 1.dp)
                        ) {
                            val label = if (!placement.ghost && (counts[c.id] ?: 1) > 1) {
                                "⚠${counts[c.id]} ${c.name}"
                            } else {
                                c.name
                            }
                            Text(
                                label,
                                style = AppType.micro.copy(fontSize = 8.sp),
                                color = if (placement.ghost) Ink.muted else ensureContrast(Palette.color(c.color), fill),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                }
            }
        }
    }
}

// ---------- 实体 ↔ 领域 ----------

/** 页面/Store/MCP/归档共用同一解析（F06：缺省一致，兼容 0/1 与 true/false）。 */
fun parseSettings(entity: Merger.Entity?): TimetableSettings = entity.toTimetableSettings()

fun Merger.Entity.toCourseLike() = CourseLike(
    id = id,
    name = data["name"]?.toString() ?: "",
    room = data["room"]?.toString() ?: "",
    teacher = data["teacher"]?.toString() ?: "",
    weekday = (data["weekday"] as? Number)?.toInt() ?: 1,
    startPeriod = (data["startPeriod"] as? Number)?.toInt() ?: 1,
    endPeriod = (data["endPeriod"] as? Number)?.toInt() ?: 1,
    weeks = data["weeks"]?.toString() ?: "",
    color = (data["color"] as? Number)?.toInt() ?: 0,
    note = data["note"]?.toString() ?: ""
)

private fun formatMinuteDate(ms: Long): String =
    java.time.Instant.ofEpochMilli(ms).atZone(java.time.ZoneId.systemDefault()).toLocalDate().toString()
