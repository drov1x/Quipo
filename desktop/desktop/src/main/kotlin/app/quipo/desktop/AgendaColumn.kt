package app.quipo.desktop

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.onPointerEvent
import androidx.compose.ui.input.pointer.isSecondaryPressed
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.quipo.core.Merger
import app.quipo.desktop.CornerGlow.drawCornerGlow
import app.quipo.core.formatMinute
import java.time.LocalDate

/**
 * 中栏（默认占比 0.618）：日程列表。
 * 标题已上移到顶部内容栏，这里只放列表本体，三栏内容从同一条基线开始。
 */
@Composable
fun CenterColumn(
    page: Page,
    title: String,
    subtitle: String,
    chrome: WindowChromeController,
    tasks: List<Merger.Entity>,
    selectedIds: Set<String>,
    onSelect: (String, Boolean) -> Unit,
    onShiftSelect: (String) -> Unit = {},
    onContextMenu: (Merger.Entity, Offset, FocusRequester) -> Unit = { _, _, _ -> },
    onToggle: (Merger.Entity) -> Unit,
    onNew: () -> Unit,
    dragEnabled: Boolean = false,
    onDragStart: (Set<String>, String, Offset) -> Unit = { _, _, _ -> },
    onDragMove: (Offset) -> Unit = {},
    onDragEnd: () -> Unit = {},
    todayCourses: List<app.quipo.core.CourseOccurrence> = emptyList(),
    onOpenCourse: (String) -> Unit = {},
    promotedToday: Set<String> = emptySet(),
    myDayMode: Boolean = false,
    onTogglePromote: (Merger.Entity) -> Unit = {},
    selectMode: Boolean = false,
    /** 全量 occurrence（由 Main 的 refresh 装载）、今天的本地日期；默认空/今天保持旧调用兼容。 */
    occurrences: List<Merger.Entity> = emptyList(),
    today: LocalDate = LocalDate.now(),
    /** 当前选中里是否包含重复任务或有 occurrence 历史（批量删除确认文案用）。 */
    selectedHasRepeat: Boolean = false,
    /** 顶部搜索词：仅用于空结果提示，不改变过滤（过滤在 Main 的 scoped 里）。 */
    searchQuery: String = "",
    modifier: Modifier = Modifier
) {
    Column(modifier.fillMaxHeight()) {
        PageHeader(title = title, subtitle = subtitle, dragChrome = chrome)
        when (page) {
            Page.AGENDA, Page.QUADRANT -> AgendaList(
                tasks = tasks,
                selectedIds = selectedIds,
                onSelect = onSelect,
                onShiftSelect = onShiftSelect,
                onContextMenu = onContextMenu,
                onToggle = onToggle,
                onNew = onNew,
                dragEnabled = dragEnabled,
                onDragStart = onDragStart,
                onDragMove = onDragMove,
                onDragEnd = onDragEnd,
                todayCourses = todayCourses,
                onOpenCourse = onOpenCourse,
                promotedToday = promotedToday,
                myDayMode = myDayMode,
                onTogglePromote = onTogglePromote,
                selectMode = selectMode,
                occurrences = occurrences,
                today = today,
                searchQuery = searchQuery,
                modifier = Modifier.weight(1f)
            )
            Page.POMODORO, Page.VIEW, Page.TIMETABLE, Page.MEMO ->
                PlaceholderPage(page, Modifier.weight(1f))
            // AI 页在 Main 里单独占满内容区，不会走到这里；分支只为穷尽 when。
            Page.AI -> Unit
        }
    }
}

/**
 * 搜索 / 选择 / 批量操作条：放在窗口右上（右栏顶部 74dp 里），不再跟中栏宽度绑定；
 * 中栏展开详情或编辑器时也不会被挤窄、截断或挪位。
 */
@Composable
fun AgendaActionsBar(
    page: Page,
    query: String,
    onQuery: (String) -> Unit,
    selectMode: Boolean,
    selectedCount: Int,
    onSelectMode: (Boolean) -> Unit,
    onSelectAll: () -> Unit,
    onClearSelection: () -> Unit,
    onMoveToList: (String?, String) -> Unit,
    onBatchDelete: () -> Unit,
    onBatchDone: () -> Unit = {},
    onBatchUndone: () -> Unit = {},
    onMoveQuadrant: ((Int) -> Unit)? = null,
    moveTargets: List<Pair<String?, String>>,
    selectedHasRepeat: Boolean = false,
    selectedSubtaskCount: Int = 0,
    modifier: Modifier = Modifier
) {
    Box(
        modifier.fillMaxWidth().height(74.dp).padding(start = 8.dp, end = 22.dp),
        contentAlignment = Alignment.CenterEnd
    ) {
        if (!selectMode) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                SearchBox(
                    query = query,
                    onQuery = onQuery,
                    modifier = Modifier.width(160.dp),
                    placeholder = if (page == Page.QUADRANT) "搜索中栏日程" else "搜索日程"
                )
                // 日程页与四象限页一致：不用先点卡片，直接「选择」进入多选态。
                Spacer(Modifier.width(8.dp))
                ActionButton("选择", false) { onSelectMode(true) }
            }
        } else {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                Text("已选 $selectedCount 项", style = AppType.micro, color = Ink.muted)
                BarButton("全选", onSelectAll)
                BarButton("清空", onClearSelection)
                BarButton("标记完成", onBatchDone)
                BarButton("取消完成", onBatchUndone)
                var showMove by remember { mutableStateOf(false) }
                OverlayLayerEffect("agenda-move-list", OverlayKind.Popup, showMove, "AgendaMoveList") {
                    showMove = false
                }
                Box {
                    BarButton("移入清单") { showMove = true }
                    DropdownMenu(expanded = showMove, onDismissRequest = { showMove = false }) {
                        moveTargets.forEach { (id, label) ->
                            DropdownMenuItem(
                                text = { Text(label, style = AppType.meta, color = Ink.ink) },
                                onClick = {
                                    showMove = false
                                    onMoveToList(id, label)
                                }
                            )
                        }
                    }
                }
                if (page == Page.QUADRANT && onMoveQuadrant != null) {
                    QuadrantMoveMenu(onAssign = onMoveQuadrant)
                }
                QButton("删除", ButtonRole.DestructiveTrigger, onClick = onBatchDelete)
                BarButton("完成选择") { onSelectMode(false) }
            }
        }
    }
}

@Composable
private fun BarButton(text: String, onClick: () -> Unit) {
    QButton(text, ButtonRole.Tool, onClick = onClick)
}

@Composable
fun SearchBox(
    query: String,
    onQuery: (String) -> Unit,
    modifier: Modifier = Modifier,
    placeholder: String = "搜索日程"
) {
    val focusTracking = Modifier.trackTextInputFocus()
    val focusManager = LocalFocusManager.current
    var focused by remember { mutableStateOf(false) }
    DisposableEffect(Unit) {
        onDispose { SearchFocus.active = false }
    }
    BasicTextField(
        value = query,
        onValueChange = onQuery,
        singleLine = true,
        textStyle = TextStyle(fontSize = 12.sp, color = Ink.ink),
        cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
        modifier = modifier
            .then(focusTracking)
            .onFocusChanged {
                focused = it.isFocused
                SearchFocus.active = it.isFocused
            }
            .onPreviewKeyEvent { event ->
                if (event.type == KeyEventType.KeyDown && event.key == Key.Escape) {
                    if (query.isNotEmpty()) onQuery("") else focusManager.clearFocus()
                    true
                } else {
                    false
                }
            },
        decorationBox = { inner ->
            Row(
                Modifier.height(36.dp).clip(RoundedCornerShape(18.dp)).background(Ink.surface)
                    .border(
                        1.dp,
                        if (focused) MaterialTheme.colorScheme.primary else Ink.outline,
                        RoundedCornerShape(18.dp)
                    )
                    .padding(horizontal = 12.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Glyph(GlyphIcon.SEARCH, Ink.faint, size = 13.dp)
                Spacer(Modifier.width(7.dp))
                Box(Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
                    if (query.isEmpty()) Text(placeholder, style = AppType.meta, color = Ink.faint)
                    inner()
                }
                if (query.isNotEmpty()) {
                    Box(
                        Modifier.size(24.dp).clip(CircleShape)
                            .clickable { onQuery("") }
                            .semantics { contentDescription = "清空搜索" },
                        contentAlignment = Alignment.Center
                    ) {
                        Text("×", style = AppType.meta, color = Ink.muted)
                    }
                }
            }
        }
    )
}

@Composable
fun NewButton(onNew: () -> Unit) {
    val primary = MaterialTheme.colorScheme.primary
    val source = remember { MutableInteractionSource() }
    val hovered by source.collectIsHoveredAsState()
    // hover 用与 QButton 相同的“提亮实色”，前景按实际背景重算，而不是固定默认态前景。
    val background = newButtonBackground(primary, hovered)
    val foreground = newButtonContent(background, MaterialTheme.colorScheme.onPrimary)
    Row(
        Modifier.height(36.dp).clip(RoundedCornerShape(12.dp))
            .background(background)
            .hoverable(source)
            .clickable(interactionSource = source, indication = null, onClick = onNew)
            .padding(horizontal = 13.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Glyph(GlyphIcon.PLUS, foreground, size = 14.dp)
        Spacer(Modifier.width(5.dp))
        Text("新建", style = AppType.meta.copy(fontWeight = FontWeight.SemiBold), color = foreground)
    }
}

internal fun newButtonBackground(primary: Color, hovered: Boolean): Color {
    if (!hovered) return primary
    // 与 QButton 一样优先提亮；个别中间明度主色提亮后白/深前景都不足 4.5 时，
    // 改为轻微压暗，保证 hover 态仍可读（不改变布局与默认态）。
    val lighter = lerp(primary, Color.White, 0.08f)
    return if (contrastRatio(readableTextOn(lighter), lighter) >= 4.5) {
        lighter
    } else {
        lerp(primary, Color.Black, 0.08f)
    }
}

internal fun newButtonContent(background: Color, onPrimary: Color): Color =
    BrandOnColor

@Composable
private fun AgendaList(
    tasks: List<Merger.Entity>,
    selectedIds: Set<String>,
    onSelect: (String, Boolean) -> Unit,
    onShiftSelect: (String) -> Unit = {},
    onContextMenu: (Merger.Entity, Offset, FocusRequester) -> Unit = { _, _, _ -> },
    onToggle: (Merger.Entity) -> Unit,
    onNew: () -> Unit,
    dragEnabled: Boolean,
    onDragStart: (Set<String>, String, Offset) -> Unit,
    onDragMove: (Offset) -> Unit,
    onDragEnd: () -> Unit,
    todayCourses: List<app.quipo.core.CourseOccurrence> = emptyList(),
    onOpenCourse: (String) -> Unit = {},
    promotedToday: Set<String> = emptySet(),
    myDayMode: Boolean = false,
    onTogglePromote: (Merger.Entity) -> Unit = {},
    selectMode: Boolean = false,
    occurrences: List<Merger.Entity> = emptyList(),
    today: LocalDate = LocalDate.now(),
    searchQuery: String = "",
    modifier: Modifier = Modifier
) {
    val occInfo = remember(occurrences, today) { TaskRepeatUi.occurrenceInfoMap(occurrences, today) }
    // 与 Android 同口径：未完成按 due 日期升序分组（逾期留在原日期组），已完成置后。
    val grouped = remember(tasks) { ScheduleCards.group(tasks) }

    // 空态用「范围原始任务」判断：只有无 dueAt 任务时不会误报空态（M-U01-03）。
    if (tasks.isEmpty() && todayCourses.isEmpty()) {
        if (searchQuery.isNotBlank()) {
            EmptyState("没有匹配的日程", "换个关键词，或清空搜索", onNew, modifier)
        } else {
            EmptyState("这里还没有日程", "新建一条，或换个清单看看", onNew, modifier)
        }
        return
    }
    LazyColumn(
        modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(4.dp),
        contentPadding = PaddingValues(start = 22.dp, end = 22.dp, top = 4.dp, bottom = 22.dp)
    ) {
        if (todayCourses.isNotEmpty()) {
            item(key = "h-今日课程") {
                Row(
                    Modifier.fillMaxWidth().height(32.dp).padding(top = 8.dp, start = 2.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        "课程",
                        style = AppType.label.copy(fontWeight = FontWeight.SemiBold),
                        color = Ink.muted
                    )
                    Spacer(Modifier.width(7.dp))
                    Text("${todayCourses.size} 节", style = AppType.micro, color = Ink.muted)
                }
            }
            items(todayCourses, key = { "course-${it.courseId}" }) { c ->
                TodayCourseRow(c) { onOpenCourse(c.courseId) }
            }
            item(key = "s-今日课程") { Spacer(Modifier.height(10.dp)) }
        }
        // MyDay 不画日期组头；非 MyDay 每个到期日一组；已完成统一置后。
        val entries = ScheduleCards.entries(grouped, myDayMode, today)
        items(entries, key = { entry ->
            when (entry) {
                is ScheduleCards.Entry.DayHeader -> "h-${entry.title}"
                is ScheduleCards.Entry.CompletedHeader -> "h-completed"
                is ScheduleCards.Entry.TaskItem -> entry.task.id
            }
        }) { entry ->
            when (entry) {
                is ScheduleCards.Entry.DayHeader -> DayHeader(entry.title, entry.count)
                is ScheduleCards.Entry.CompletedHeader -> CompletedDivider(entry.count)
                is ScheduleCards.Entry.TaskItem -> {
                    val task = entry.task
                    TaskRow(
                        task = task,
                        selected = task.id in selectedIds,
                        onClick = { onSelect(task.id, false) },
                        onToggle = { if (!selectMode) onToggle(task) },
                        selectMode = selectMode,
                        checked = task.id in selectedIds,
                        // 勾选框在多选态里永远是「增/减」，不能把已有选择替换掉。
                        onCheck = { onSelect(task.id, true) },
                        promotedToday = task.id in promotedToday,
                        myDayMode = myDayMode,
                        onTogglePromote = { onTogglePromote(task) },
                        dragEnabled = dragEnabled,
                        onCtrlClick = { onSelect(task.id, true) },
                        onShiftClick = { onShiftSelect(task.id) },
                        onContextMenu = { pos, anchor -> onContextMenu(task, pos, anchor) },
                        today = today,
                        occInfo = occInfo[task.id] ?: TaskRepeatUi.OccurrenceInfo.EMPTY,
                        onDragStart = { pos ->
                            val ids = if (task.id in selectedIds) selectedIds else setOf(task.id)
                            onDragStart(ids, task.data["title"]?.toString() ?: "日程", pos)
                        },
                        onDragMove = onDragMove,
                        onDragEnd = onDragEnd
                    )
                }
            }
        }
    }
}

/** Android DayHeader：3×14dp 主色圆角条 + 中文日期标题 + 右侧 N 项。 */
@Composable
private fun DayHeader(title: String, count: Int) {
    Row(
        Modifier.fillMaxWidth().heightIn(min = 36.dp).padding(top = 8.dp, bottom = 2.dp, start = 2.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(
            Modifier.width(3.dp).height(14.dp).clip(RoundedCornerShape(2.dp))
                .background(MaterialTheme.colorScheme.primary)
        )
        Spacer(Modifier.width(8.dp))
        Text(
            title,
            style = AppType.label.copy(fontWeight = FontWeight.SemiBold),
            color = Ink.ink
        )
        Spacer(Modifier.weight(1f))
        Text("$count 项", style = AppType.micro, color = Ink.muted)
    }
}

/** Android CompletedDivider：细线 + 已完成 N + 细线。 */
@Composable
private fun CompletedDivider(count: Int) {
    Row(
        Modifier.fillMaxWidth().padding(top = 14.dp, bottom = 4.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(Modifier.weight(1f).height(1.dp).background(Ink.outline))
        Text(
            "已完成 $count",
            style = AppType.micro,
            color = Ink.muted,
            modifier = Modifier.padding(horizontal = 10.dp)
        )
        Box(Modifier.weight(1f).height(1.dp).background(Ink.outline))
    }
}

/**
 * 今日课程行：与 Android CourseRow 对齐（无装饰描边、3×30dp 左色条、约 52dp 高）。
 * 只是课表展示，不生成日程任务；课程提醒由课表模块独立负责。点击进入课程详情。
 */
@Composable
private fun TodayCourseRow(course: app.quipo.core.CourseOccurrence, onClick: () -> Unit) {
    val color = Palette.color(course.colorIndex)
    Row(
        Modifier.fillMaxWidth().heightIn(min = 52.dp)
            .clip(RoundedCornerShape(18.dp))
            .background(Ink.surface)
            // K43：浅色课程行叠同一套色纸洗色 + 顶部渐隐色边，accent 取课程色（与左侧色条同源）；深色不绘制。
            .then(if (isLightTheme) Modifier.cardColorWash(color) else Modifier)
            .clickable(onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(
            Modifier.width(3.dp).height(30.dp).clip(RoundedCornerShape(2.dp)).background(color)
        )
        Spacer(Modifier.width(10.dp))
        Column(Modifier.weight(1f)) {
            Text(
                course.name,
                style = AppType.body.copy(fontWeight = FontWeight.SemiBold),
                color = Ink.ink,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Text(
                buildString {
                    append("${formatMinute(course.startMinute)}–${formatMinute(course.endMinute)}")
                    if (course.room.isNotBlank()) {
                        append(" · @")
                        append(course.room)
                    }
                    if (course.teacher.isNotBlank()) {
                        append(" · ")
                        append(course.teacher)
                    }
                },
                style = AppType.meta,
                color = Ink.muted,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
        Spacer(Modifier.width(8.dp))
        Text(course.periodLabel, style = AppType.meta, color = Ink.muted)
    }
}

/**
 * 日程行：58dp 高，左侧四象限色条，点击选中（右栏展开详情）。
 */
@Composable
@OptIn(
    androidx.compose.ui.ExperimentalComposeUiApi::class,
    androidx.compose.foundation.ExperimentalFoundationApi::class,
    ExperimentalLayoutApi::class
)
fun TaskRow(
    task: Merger.Entity,
    selected: Boolean,
    onClick: () -> Unit,
    onToggle: () -> Unit,
    selectMode: Boolean = false,
    checked: Boolean = false,
    onCheck: (() -> Unit)? = null,
    promotedToday: Boolean = false,
    myDayMode: Boolean = false,
    onTogglePromote: (() -> Unit)? = null,
    dragEnabled: Boolean = false,
    onCtrlClick: (() -> Unit)? = null,
    onShiftClick: (() -> Unit)? = null,
    onContextMenu: ((Offset, FocusRequester) -> Unit)? = null,
    today: LocalDate = LocalDate.now(),
    occInfo: TaskRepeatUi.OccurrenceInfo = TaskRepeatUi.OccurrenceInfo.EMPTY,
    onDragStart: (Offset) -> Unit = {},
    onDragMove: (Offset) -> Unit = {},
    onDragEnd: () -> Unit = {}
) {
    val done = isDone(task)
    // 三行内容的唯一来源：第二行始终「时间 · 清单」，第三行只放状态徽标。
    val overdueDays = TaskRepeatUi.overdueDaysOf(task, today)
    val repeating = TaskRepeatUi.isRepeatActive(task)
    val badges = ScheduleCards.badges(
        done = done,
        overdueDays = overdueDays,
        pendingOverdue = occInfo.pendingOverdue,
        pendingCount = occInfo.pendingCount,
        repeating = repeating
    )
    // 无日期头的范围（MyDay / 已完成）才在时间前加中文日期前缀。
    val metaText = ScheduleCards.metaLine(task, today, showDatePrefix = myDayMode || done)
    // 勾选圆圈仍用四象限色：表达重要性
    val quadrant = quadrantRole(task)
    val accent = quadrant.accent
    // 卡片视效用清单色：表达归属哪个清单（收件箱 = 基础色）
    val listColor = LocalListColors.current[task.data["listUuid"] as? String] ?: MaterialTheme.colorScheme.primary
    // K43 浅色色洗也只用一种色相：逾期卡跟随逾期状态色，其余跟随清单色（避免红边 + 蓝绿洗色撞色）。
    val cardColorAccent = taskCardColorAccent(overdueDays, listColor, Ink.overdue)
    val source = remember { MutableInteractionSource() }
    val contextAnchor = remember { FocusRequester() }
    val hovered by source.collectIsHoveredAsState()
    val primary = MaterialTheme.colorScheme.primary
    var origin by remember { mutableStateOf(Offset.Zero) }
    // 只有在卡片右侧 1/3 才触发太阳
    var rightHover by remember { mutableStateOf(false) }
    val sunActive = promotedToday || myDayMode
    // 只有鼠标在卡片右侧 1/3 时太阳才从右缘弹出；已加入 / 我的一天不再常驻
    val showSun = onTogglePromote != null && hovered && rightHover
    fun dispatchTap(ctrl: Boolean, shift: Boolean) {
        when {
            shift -> (onShiftClick ?: onCtrlClick)?.invoke() ?: onClick()
            ctrl -> onCtrlClick?.invoke() ?: onClick()
            else -> onClick()
        }
    }
    val cardBg = when {
        selected -> MaterialTheme.colorScheme.primaryContainer
        hovered -> Ink.surfaceHover
        else -> Ink.surface
    }
    // 平台自有比例：恢复 Windows 旧版紧凑卡（不照搬 Android 24dp/64dp）。
    val metrics = ScheduleCards.compactMetrics
    val shape = RoundedCornerShape(metrics.radius)
    // 大字号时高度上限随 fontScale 扩展，1.0× 保持原 96dp；只影响上限，不改文字比例。
    val fontScale = LocalDensity.current.fontScale

    // pointerInput(task.id) 的协程只在 task.id 变化时重启；用它包住回调，
    // 让手势里始终调用最新组合的 onClick / 拖拽回调，而不是首次组合的旧闭包。
    val latestTap by rememberUpdatedState<(Boolean, Boolean) -> Unit> { ctrl, shift ->
        dispatchTap(ctrl || ModifierKeys.ctrl, shift || ModifierKeys.shift)
    }
    val latestDragStart by rememberUpdatedState(onDragStart)
    val latestDragMove by rememberUpdatedState(onDragMove)
    val latestDragEnd by rememberUpdatedState(onDragEnd)

    androidx.compose.foundation.TooltipArea(
        tooltip = { TaskCardTooltip(task, metaText, badges, today, occInfo) },
        delayMillis = 400
    ) {
    Box(
        // Windows 紧凑比例：普通卡 58dp；内容需要时最多 72dp（旧版上限），大字号按 fontScale 放宽。
        Modifier.fillMaxWidth()
            .heightIn(min = metrics.minHeight, max = ScheduleCards.compactMaxHeight(fontScale))
            .onGloballyPositioned { coords ->
                if (coords.isAttached) origin = coords.positionInRoot()
            }
            .then(
                if (onContextMenu != null) Modifier.onPointerEvent(
                    androidx.compose.ui.input.pointer.PointerEventType.Press
                ) { event ->
                    if (event.buttons.isSecondaryPressed) {
                        val p = event.changes.firstOrNull()?.position
                        if (p != null) onContextMenu(origin + p, contextAnchor)
                    }
                } else Modifier
            )
            // K42：密集任务行不再用模糊阴影（K38 的 0.24/0.36 黑晕是浅色“显脏”的主因）；
            // 浅色层次只靠 页面冷灰底 / 纯白卡面 / 轻中性 1dp 边框，深色仍由下方 drawBehind 品牌光负责。
            .clip(shape)
            .background(cardBg)
            // K43：浅色默认白面叠一层很浅的清单色“色纸”洗色与顶部渐隐色边（与深色光弧同源的 accent）；
            // 选中/悬停仍完全显示原 primaryContainer / surfaceHover，不染色；深色不调用，品牌光原样。
            .then(
                if (cardColorWashApplies(isLightTheme, selected, hovered)) {
                    Modifier.cardColorWash(cardColorAccent)
                } else Modifier
            )
            .then(
                when {
                    // 旧 Windows 卡型：默认 1dp 中性描边；选中主色优先，逾期用状态色。
                    selected -> Modifier.border(1.dp, primary.copy(alpha = 0.55f), shape)
                    overdueDays > 0 -> Modifier.border(1.2.dp, Ink.overdue.copy(alpha = 0.55f), shape)
                    else -> Modifier.border(
                        1.dp,
                        Ink.outline.copy(alpha = if (isLightTheme) 1f else 0.7f),
                        shape
                    )
                }
            )
            .hoverable(source)
            .focusRequester(contextAnchor)
            .pointerInput(Unit) {
                awaitPointerEventScope {
                    while (true) {
                        val event = awaitPointerEvent()
                        val pos = event.changes.firstOrNull()?.position ?: continue
                        val w = size.width.toFloat()
                        if (w > 0f) rightHover = pos.x >= w * 2f / 3f
                    }
                }
            }
            .then(
                if (dragEnabled) {
                    Modifier
                        // 拖拽分支没有 clickable 提供的焦点目标；补一个，
                        // 让右键菜单关闭后能可靠归还到任务卡。
                        .focusable(interactionSource = source)
                        .pointerInput(task.id) {
                            tapOrDrag(
                                toRoot = { it + origin },
                                onTap = { ctrl, shift -> latestTap(ctrl, shift) },
                                onDragStart = { pos -> latestDragStart(pos) },
                                onDragMove = { pos -> latestDragMove(pos) },
                                onDragEnd = { latestDragEnd() }
                            )
                        }
                } else {
                    Modifier.clickable(interactionSource = source, indication = null) {
                        dispatchTap(ModifierKeys.ctrl, ModifierKeys.shift)
                    }
                }
            ),
        contentAlignment = Alignment.Center
    ) {
        // 深色保留品牌光弧；浅色不走这套光弧（K43 另用极浅的色纸洗色，见 cardColorWash）。
        if (!isLightTheme) {
            Box(
                Modifier.matchParentSize().clip(shape).drawBehind {
                    val ok = drawCornerGlow(
                        color = listColor,
                        cornerRadius = metrics.radius.toPx(),
                        strength = 0.46f
                    )
                    if (!ok) {
                        // SkSL 不可用时的退路：多段径向渐变近似
                        val radius = minOf(size.width * 0.7f, size.height * 4.2f)
                        val stops = Array(41) { i ->
                            val t = i / 40f
                            t to listColor.copy(alpha = 0.52f * (1f - t) * (1f - t))
                        }
                        drawRect(
                            brush = Brush.radialGradient(
                                colorStops = stops,
                                center = Offset(size.width, size.height),
                                radius = radius
                            ),
                            size = size
                        )
                    }
                }
            )
        }
        Row(
            // 不再 fillMaxSize：否则 Row 会把 Box 撑到 maxHeight（用户看到的 120px 高卡）。
            Modifier.fillMaxWidth().padding(end = 14.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
        Spacer(Modifier.width(13.dp))
        if (selectMode) {
            // 多选模式：圆角方形选择框（和圆形的「完成」区分开）
            Box(
                Modifier.size(metrics.checkOuter)
                    .semantics {
                        contentDescription = if (checked) "取消选择" else "选择任务"
                        role = Role.Checkbox
                        stateDescription = if (checked) "已选" else "未选"
                    }
                    .clickable { onCheck?.invoke() ?: onClick() },
                contentAlignment = Alignment.Center
            ) {
                Box(
                    Modifier.size(18.dp).clip(RoundedCornerShape(5.dp))
                        .background(if (checked) primary else Color.Transparent)
                        .border(
                            1.8.dp,
                            if (checked) primary else Ink.muted.copy(alpha = 0.75f),
                            RoundedCornerShape(5.dp)
                        ),
                    contentAlignment = Alignment.Center
                ) {
                    if (checked) {
                        Text("✓", style = AppType.micro, color = readableTextOn(primary))
                    }
                }
            }
        } else {
            Box(
                Modifier.size(metrics.checkOuter)
                    .semantics {
                        contentDescription = if (done) "标记为未完成" else "标记为完成"
                        role = Role.Checkbox
                        stateDescription = if (done) "已完成" else "未完成"
                    }
                    .clickable(onClick = onToggle),
                contentAlignment = Alignment.Center
            ) {
                Box(
                    Modifier.size(metrics.checkInner).clip(CircleShape)
                        .background(if (done) accent else Color.Transparent)
                        .border(metrics.checkBorder, if (done) accent else quadrant.text.copy(alpha = 0.55f), CircleShape),
                    contentAlignment = Alignment.Center
                ) {
                    if (done) Text("✓", style = AppType.meta, color = readableTextOn(accent, quadrant.onAccent))
                }
            }
        }
        Spacer(Modifier.width(10.dp))
        Column(Modifier.weight(1f)) {
            Text(
                task.data["title"]?.toString() ?: "(无标题)",
                style = AppType.rowTitle,
                color = when {
                    selected -> MaterialTheme.colorScheme.onPrimaryContainer
                    done -> Ink.ink.copy(alpha = 0.45f)
                    else -> Ink.ink
                },
                textDecoration = if (done) TextDecoration.LineThrough else null,
                maxLines = ScheduleCards.titleMaxLines(badges.size),
                overflow = TextOverflow.Ellipsis
            )
            Spacer(Modifier.height(1.dp))
            // 第二行永远保留：时间（无 dueAt=未安排）· 清单。
            Text(
                metaText,
                style = AppType.meta,
                color = if (selected) MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = 0.82f) else Ink.muted,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            if (badges.isNotEmpty()) {
                Spacer(Modifier.height(2.dp))
                FlowRow(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                    verticalArrangement = Arrangement.spacedBy(ScheduleCards.badgeRowSpacing)
                ) {
                    badges.forEach { badge ->
                        RepeatBadge(
                            badge.text,
                            when (badge.kind) {
                                ScheduleCards.BadgeKind.OVERDUE -> Ink.overdue
                                ScheduleCards.BadgeKind.BACKLOG -> Ink.overdue.copy(alpha = 0.85f)
                                ScheduleCards.BadgeKind.REMAINING -> MaterialTheme.colorScheme.primary
                            }
                        )
                    }
                }
            }
        }
        }
        // 「我的一天」开关：只在卡片右侧 1/3 悬停时从右缘弹出（右侧不再放日期/时间文字）。
        AnimatedVisibility(
            visible = showSun,
            enter = fadeIn(tween(140)) +
                scaleIn(tween(170), initialScale = 0.6f, transformOrigin = TransformOrigin(1f, 0.5f)) +
                slideInHorizontally(tween(170)) { it / 3 },
            exit = fadeOut(tween(120)) +
                scaleOut(tween(140), targetScale = 0.6f, transformOrigin = TransformOrigin(1f, 0.5f)) +
                slideOutHorizontally(tween(140)) { it / 3 },
            modifier = Modifier.align(Alignment.CenterEnd).padding(end = 10.dp)
        ) {
            MyDayToggleButton(remove = myDayMode, active = sunActive) { onTogglePromote?.invoke() }
        }
    }
    }
}

/**
 * hover tooltip：完整标题、第二行、状态徽标、重复规则摘要与起止区间。
 * 只是补充入口；卡面第二行始终已有时间和清单。
 */
@Composable
private fun TaskCardTooltip(
    task: Merger.Entity,
    metaText: String,
    badges: List<ScheduleCards.CardBadge>,
    today: LocalDate,
    info: TaskRepeatUi.OccurrenceInfo
) {
    Column(
        Modifier.widthIn(max = 340.dp)
            .clip(RoundedCornerShape(8.dp)).background(Ink.surfaceHigh)
            .border(1.dp, Ink.outline, RoundedCornerShape(8.dp))
            .padding(horizontal = 9.dp, vertical = 6.dp)
    ) {
        Text(
            task.data["title"]?.toString() ?: "(无标题)",
            style = AppType.meta.copy(fontWeight = FontWeight.Medium),
            color = Ink.ink
        )
        Text(metaText, style = AppType.micro, color = Ink.muted)
        if (badges.isNotEmpty()) {
            Text(badges.joinToString(" · ") { it.text }, style = AppType.micro, color = Ink.muted)
        }
        ScheduleCards.tooltipLines(task, info, today).forEach { line ->
            Text(line, style = AppType.micro, color = Ink.muted)
        }
    }
}

/** 卡片第三行的紧凑状态 chip（逾期/积压/另有 N 期）；最小 11sp 可读。 */
@Composable
private fun RepeatBadge(text: String, color: Color) {
    Box(
        Modifier.clip(RoundedCornerShape(5.dp))
            .background(color.copy(alpha = 0.14f))
            // 纵向不留内边距：两行徽标 + 标题仍能压在 72dp 预算内。
            .padding(horizontal = 6.dp)
    ) {
        Text(
            text,
            style = AppType.micro.copy(
                fontSize = TypeTokens.minReadableSp.sp,
                lineHeight = 14.sp,
                fontWeight = FontWeight.Medium,
                fontFeatureSettings = "tnum"
            ),
            color = color,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}

private val SunGold = Color(0xFFFFB224)
private val MoonBlue = Color(0xFF9DB8FF)

/**
 * 我的一天开关：
 * - 「我的一天」范围内是「移出」：月牙 + 冷蓝色，避免和「加入」的太阳混淆；
 * - 其它清单/全部里是「加入我的一天」：金色太阳。
 */
@Composable
private fun MyDayToggleButton(remove: Boolean, active: Boolean, onClick: () -> Unit) {
    val accent = if (remove) MoonBlue else SunGold
    val icon = if (remove) GlyphIcon.MOON else GlyphIcon.SUN
    Box(
        Modifier.size(36.dp)
            // K42：36dp 小圆形操作钮在浅色不投影（原先会变成一圈灰晕）；深色品牌光不变。
            .then(
                if (isLightTheme) Modifier else Modifier.inkShadow(
                    darkElevation = if (active) 14.dp else 8.dp,
                    shape = CircleShape,
                    brand = accent,
                    lightElevation = if (active) 6.dp else 4.dp,
                    ambientAlpha = if (active) 0.55f else 0.30f,
                    spotAlpha = if (active) 0.75f else 0.45f
                )
            )
            .clip(CircleShape)
            .background(
                if (active) accent.copy(alpha = 0.20f) else Color.Transparent
            )
            .semantics {
                contentDescription = when {
                    remove -> "移出我的一天"
                    active -> "已加入我的一天"
                    else -> "加入我的一天"
                }
                role = Role.Button
            }
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center
    ) {
        Glyph(
            icon,
            accent,
            size = 22.dp,
            strokeWidth = 2.0.dp
        )
    }
}

@Composable
private fun EmptyState(title: String, subtitle: String, onNew: () -> Unit, modifier: Modifier = Modifier) {
    Column(
        modifier.fillMaxSize().padding(bottom = 60.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center
    ) {
        Box(
            Modifier.size(64.dp).clip(CircleShape)
                .background(MaterialTheme.colorScheme.primary.copy(alpha = 0.16f)),
            contentAlignment = Alignment.Center
        ) { Glyph(GlyphIcon.SPARK, MaterialTheme.colorScheme.primary, size = 26.dp) }
        Spacer(Modifier.height(14.dp))
        Text(title, style = AppType.section, color = Ink.ink)
        Spacer(Modifier.height(4.dp))
        Text(subtitle, style = AppType.meta, color = Ink.muted)
        Spacer(Modifier.height(16.dp))
        NewButton(onNew)
    }
}

@Composable
private fun PlaceholderPage(page: Page, modifier: Modifier = Modifier) {
    Column(
        modifier.fillMaxSize().padding(bottom = 20.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center
    ) {
        Box(
            Modifier.size(64.dp).clip(CircleShape)
                .background(MaterialTheme.colorScheme.primary.copy(alpha = 0.16f)),
            contentAlignment = Alignment.Center
        ) { Glyph(if (page == Page.TIMETABLE) GlyphIcon.TIMETABLE else GlyphIcon.MEMO, MaterialTheme.colorScheme.primary, size = 26.dp) }
        Spacer(Modifier.height(14.dp))
        Text("${page.title}暂无内容", style = AppType.section, color = Ink.ink)
        Spacer(Modifier.height(4.dp))
        Text("可在对应页面中查看或新建", style = AppType.meta, color = Ink.muted)
    }
}

@Composable
fun ActionButton(text: String, primary: Boolean, onClick: () -> Unit) {
    ActionButton(text, primary, Modifier, onClick)
}

@Composable
fun ActionButton(
    text: String,
    primary: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit
) {
    QButton(
        text = text,
        role = if (primary) ButtonRole.Primary else ButtonRole.Secondary,
        onClick = onClick,
        modifier = modifier
    )
}
