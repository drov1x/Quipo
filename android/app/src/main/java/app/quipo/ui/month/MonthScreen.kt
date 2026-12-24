package app.quipo.ui.month

import androidx.compose.animation.Crossfade
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.ContentTransform
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.material3.Surface
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.requiredHeight
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowLeft
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.quipo.data.Task
import app.quipo.data.TaskList
import app.quipo.domain.occurrencesOn
import app.quipo.domain.TaskSections
import app.quipo.domain.TimetableSettings
import app.quipo.data.Course
import app.quipo.domain.DateLabels
import app.quipo.domain.MonthGrid
import app.quipo.domain.WeekOfYear
import app.quipo.domain.quadrant
import app.quipo.domain.splitPendingDone
import app.quipo.domain.threeDayDates
import app.quipo.ui.components.CompletedDivider
import app.quipo.ui.components.EmptyHint
import app.quipo.ui.components.TaskRow
import app.quipo.ui.components.quadrantColors
import app.quipo.ui.repeat.LocalRepeatCardInfo
import app.quipo.ui.theme.ListPalette
import app.quipo.ui.theme.Space
import app.quipo.ui.theme.readableBoundary
import java.time.LocalDate
import java.time.YearMonth

/**
 * 视图页：月视图 ↔ 周视图。
 *
 * 切换手势：在标题（12月 2026年）上**向右滑**进入周视图，向左滑回到月视图。
 * 切换时标题本身做位移动画——「12月」降级成副标题、年份淡出、「第 N 周」从左侧推进来。
 */
/**
 * 横滑翻页：右滑上一页、左滑下一页。
 *
 * [key] 传当前视图模式（月/周/日）：pointerInput 的 block 只在 key 变化时重启，
 * 之前写死 `pointerInput(Unit)` 会把首次组合时的 `viewMode`/`weekMode` 闭包住，
 * 切到周/日视图后外层手势仍按旧的月视图逻辑翻页。
 */
@Composable
private fun Modifier.horizontalPaging(
    key: Any?,
    onPrevious: () -> Unit,
    onNext: () -> Unit
): Modifier {
    // pointerInput(viewMode) 不会因周窗口变化而重启；若直接捕获 onPrevious/onNext，
    // 它们会一直持有第一次组合时的 windowStart，导致只能翻一次周、后续滑动没有反应。
    // 用 rememberUpdatedState 保证每次松手执行的都是最新状态对应的翻页动作。
    val latestOnPrevious by rememberUpdatedState(onPrevious)
    val latestOnNext by rememberUpdatedState(onNext)
    return this.pointerInput(key) {
        var total = 0f
        val threshold = 80.dp.toPx()
        detectHorizontalDragGestures(
            onDragStart = { total = 0f },
            onDragEnd = {
                when {
                    total > threshold -> latestOnPrevious()
                    total < -threshold -> latestOnNext()
                }
            },
            onHorizontalDrag = { _, dragAmount -> total += dragAmount }
        )
    }
}

@Composable
fun MonthScreen(
    tasks: List<Task>,
    viewMode: Int,
    onViewModeChange: (Int) -> Unit,
    onOpen: (Long) -> Unit,
    onToggleDone: (Task) -> Unit,
    glowStyle: Int = 1,
    lists: List<TaskList> = emptyList(),
    courses: List<Course> = emptyList(),
    timetable: TimetableSettings = TimetableSettings(),
    /**
     * 当前选中的日期（受控）；传 null 时组件内部自持（初始今天），兼容不传参的旧调用点。
     * 月视图 / 周条 / 日视图的翻页与点选都以它为准。
     */
    selectedDate: LocalDate? = null,
    /** 选中日期变化时回调（点日期格、周条、日视图翻页、「今天」）；受控方需把值回写到 [selectedDate]。 */
    onSelectedDateChange: (LocalDate) -> Unit = {},
    /**
     * 周视图窗口第一列日期（受控，通常由 ScheduleViewModel 持有）；传 null 时组件内部自持。
     * 默认规则是「今天 - 1」：今天固定第二列，与选中日/聚焦日无关。
     */
    weekWindowStart: LocalDate? = null,
    /** 周窗口变化时回调（翻周、「今天」）；受控方需把值回写。 */
    onWeekWindowStartChange: (LocalDate) -> Unit = {},
    /** 宽屏（>=720dp）：三日视图、周视图右侧日程、月日程默认展开都由它决定。 */
    isWideLayout: Boolean = false,
    /**
     * 悬浮底栏 + 右下角 + 盖住内容区的高度（没有底栏时传 0）。
     *
     * 月历/月日程是不可滚动的整块内容，不像列表那样能用 contentPadding 让开底栏，
     * 所以要在高度计算里显式扣除，否则 6 周月份的最后 1–2 行会落在底栏和 FAB 下面。
     * 由调用方按「当前页是否显示底栏」决定，复用列表同一个 [Space.listBottom]。
     */
    bottomInset: Dp = 0.dp,
    /** 空状态里那个大 + 号：新建一条日程；参数是当前选中的日期。 */
    onAddTask: (LocalDate) -> Unit = {},
    /** 时间轴上的省略号：跳到「这一段时间」的二级页面。 */
    onOpenOverflow: (LocalDate, Int, Int) -> Unit = { _, _, _ -> }
) {

    val listColorById = remember(lists) { lists.associate { it.id to it.color } }
    val baseAccent = MaterialTheme.colorScheme.primary
    fun accentOf(task: Task): Color =
        task.listId?.let { listColorById[it] }?.let { ListPalette.color(it) } ?: baseAccent
    val weekMode = viewMode >= 1
    val today = app.quipo.ui.repeat.LocalToday.current
    // 首次组合时以外部传入的选中日期为准（没有就今天）；之后受控时由外部回写，非受控时用 internalSelected
    val initialSelected = remember { selectedDate ?: today }
    var internalSelected by remember { mutableStateOf(initialSelected) }
    val selected = selectedDate ?: internalSelected
    /*
     * 所有「选中日期变化」的唯一入口：受控时回调外部，非受控时更新内部状态。
     * 用 rememberUpdatedState 包一层，保证被 pointerInput / 长生命周期 lambda 捕获后仍能读到最新回调。
     */
    val latestSelectedDate by rememberUpdatedState(selectedDate)
    val latestOnSelectedDateChange by rememberUpdatedState(onSelectedDateChange)
    fun selectDate(date: LocalDate) {
        if (latestSelectedDate == null) internalSelected = date
        latestOnSelectedDateChange(date)
    }
    // 选中的日期是恢复出来的（不是今天）时，月历要直接翻到那个月；周窗口不再跟随选中日。
    var month by remember { mutableStateOf(YearMonth.from(initialSelected)) }
    // 当前选中日的课程（课表展开），日视图时间轴要用
    val todayCourses = remember(courses, timetable, selected) {
        occurrencesOn(timetable, courses, selected)
    }
    /*
     * 周视图的滚动窗口：第一列日期，今天固定在第二列。
     *
     * 与选中日完全解耦：不再由 selected - 1 推导，点周条/失焦/选中日变化都不移动窗口。
     * 受控时由 ScheduleViewModel 持有（进详情返回、旋转保留；新进程/跨天重置）；
     * 不传时组件内部自持，初始仍是 today - 1。
     */
    var internalWindowStart by remember { mutableStateOf(today.minusDays(1)) }
    val windowStart = weekWindowStart ?: internalWindowStart
    fun setWindowStart(date: LocalDate) {
        if (weekWindowStart == null) internalWindowStart = date
        onWeekWindowStartChange(date)
    }
    // 宽屏月视图默认展开成月日程；窄屏默认收起。
    // 展开态和「它属于哪种布局」一起保存：Activity 重建恢复的是旧布局的旧值，
    // 布局标记对不上时直接回退到该布局的默认值（竖屏→横屏展开、横屏→竖屏收起）；
    // 同一布局内仍保留用户手动展开/收起、进详情返回后的状态。
    var savedMonthExpanded by rememberSaveable { mutableStateOf(isWideLayout) }
    var savedMonthExpandedWide by rememberSaveable { mutableStateOf(isWideLayout) }
    val monthExpanded =
        if (savedMonthExpandedWide == isWideLayout) savedMonthExpanded else isWideLayout
    fun setMonthExpanded(expanded: Boolean) {
        savedMonthExpanded = expanded
        savedMonthExpandedWide = isWideLayout
    }
    /*
     * 布局切换后把标记写回。
     *
     * 上面的派生只负责「这次显示什么」：标记对不上时就近回退到 isWideLayout，但不改保存值。
     * 少了这一步：横屏收起（saved=false, savedWide=true）→ 竖屏（派生 false，但不写回）
     * → 再回横屏时标记仍是 savedWide=true，读回旧的 saved=false，又变成收起态。
     * 写回后标记始终代表当前布局，同一布局内的手动展开/收起、进详情返回仍由 saved 保留。
     * 只写标记、不改 monthExpanded 的派生意图，所以不会多一帧错误状态或多余动画。
     */
    LaunchedEffect(isWideLayout) {
        if (savedMonthExpandedWide != isWideLayout) {
            savedMonthExpanded = isWideLayout
            savedMonthExpandedWide = isWideLayout
        }
    }
    /*
     * 展开/收起的动画进度：0 = 收起（月历 + 当天日程），1 = 展开（整块月日程）。
     *
     * 所有入口（上下拖动、点日期、宽屏默认展开、旋转后恢复）都只改 monthExpanded，
     * 窄屏再由这一个 Animatable 播放动画：动画中目标再次变化（布局切换等）会 cancel 上一段
     * 并从当前值继续，不会卡在中间态，也不会出现两条动画互相抢值。
     * 动画进行中的手势/点击由月历区域的拦截层挡下（见 MonthCalendarLayers）。
     * 宽屏是静态分栏，进度直接吸附到 0/1，不播放动画（右栏常驻，见 MonthViewBody）。
     */
    val monthExpand = remember { Animatable(if (monthExpanded) 1f else 0f) }
    // 稳定的进度读取函数：传进子组合后，透明度等绘制期读取不会每次重组都换一个新 lambda。
    // MonthScreen 本身不读 monthExpand.value，所以动画期间它不会重组，这个 lambda 实例也不变。
    val monthExpandProgress: () -> Float = remember(monthExpand) { { monthExpand.value } }
    LaunchedEffect(monthExpanded, isWideLayout) {
        if (isWideLayout) {
            // 宽屏不做展开/收起动画：直接吸附到目标值，左侧内容瞬间切换，右栏始终在位。
            monthExpand.snapTo(if (monthExpanded) 1f else 0f)
        } else {
            monthExpand.animateTo(
                targetValue = if (monthExpanded) 1f else 0f,
                animationSpec = tween(
                    durationMillis = if (monthExpanded) 300 else 260,
                    easing = FastOutSlowInEasing
                )
            )
        }
    }
    // 周条点了哪一天，就只看那一天的日程；null = 整周
    var weekFocusedDayEpoch by rememberSaveable { mutableStateOf<Long?>(null) }

    val byDay = remember(tasks) { tasksByDueDay(tasks) }
    val dayTasks = (byDay[selected] ?: emptyList()).sortedBy { it.dueAt ?: 0L }
    // pointerInput 的 block 只在 key 变化时重启；日视图翻页要读「当前」选中日期，不能依赖首次组合捕获的 selected
    val currentSelected by rememberUpdatedState(selected)
    val weekDates = remember(windowStart) { (0L..6L).map { windowStart.plusDays(it) } }
    val weekFocusedDate = weekFocusedDayEpoch
        ?.let { LocalDate.ofEpochDay(it) }
        ?.takeIf { it in weekDates }
    val weekTasks = remember(weekDates, byDay) { weekTasksOf(weekDates, byDay) }
    val weekListTasks = if (weekFocusedDate != null) {
        byDay[weekFocusedDate].orEmpty()
    } else {
        weekTasks
    }
    val weekListTitle = if (weekFocusedDate != null) {
        "${weekFocusedDate.monthValue}月${weekFocusedDate.dayOfMonth}日 ${DateLabels.weekday(weekFocusedDate)}"
    } else {
        "本周事项"
    }
    val weekEmptyText = if (weekFocusedDate != null) "这天没有安排" else "这一周还没有安排"
    val threeDates = remember(selected) { threeDayDates(selected) }

    // 切到周/日视图时只对齐月份标题；周窗口不由选中日决定（进入周视图时由 ViewModel 重置为 today - 1）。
    // 月锚始终跟随选中日：周/三日里翻过日期后再回月视图，不会停在旧月份。
    LaunchedEffect(viewMode) {
        month = YearMonth.from(selected)
    }
    // 外部把选中日重置为今天时（跨天/新开 App），月视图月份跟着走；
    // 周窗口由 ViewModel 在 refreshMonthDateForNewDay 里单独重置，这里不再因 selected 改变而居中窗口。
    LaunchedEffect(selected) {
        if (viewMode == 0) {
            month = YearMonth.from(selected)
        }
        // 不变式：周条聚焦日必须等于选中日。外部把选中日重置（跨天 ON_RESUME、新开、进程恢复）
        // 时清掉残留焦点，否则会出现「列表停在旧日、焦点却不在窗口内、点空白也清不掉」的半新半旧状态。
        val focused = weekFocusedDayEpoch?.let { LocalDate.ofEpochDay(it) }
        if (focused != null && focused != selected) {
            weekFocusedDayEpoch = null
        }
    }

    val goPrevious: () -> Unit = {
        when {
            viewMode == 2 -> {
                val previous = currentSelected.minusDays(1)
                selectDate(previous)
                month = YearMonth.from(previous)
            }
            weekMode -> {
                val next = WeekOfYear.weekWindowBackward(windowStart)
                setWindowStart(next)
                month = YearMonth.from(next.plusDays(1))
                weekFocusedDayEpoch = null
            }
            else -> {
                val page = MonthGrid.pageAfter(month, currentSelected, -1)
                month = page.month
                selectDate(page.selected)
            }
        }
    }
    val goNext: () -> Unit = {
        when {
            viewMode == 2 -> {
                val next = currentSelected.plusDays(1)
                selectDate(next)
                month = YearMonth.from(next)
            }
            weekMode -> {
                val next = WeekOfYear.weekWindowForward(windowStart)
                setWindowStart(next)
                month = YearMonth.from(next.plusDays(1))
                weekFocusedDayEpoch = null
            }
            else -> {
                val page = MonthGrid.pageAfter(month, currentSelected, 1)
                month = page.month
                selectDate(page.selected)
            }
        }
    }
    val goToday: () -> Unit = {
        val now = today
        selectDate(now)
        month = YearMonth.from(now)
        setWindowStart(now.minusDays(1))
        weekFocusedDayEpoch = null
    }
    val changeViewMode: (Int) -> Unit = { mode ->
        weekFocusedDayEpoch = null
        onViewModeChange(mode)
    }

    val monthSwipeThreshold = with(LocalDensity.current) { 48.dp.toPx() }
    // 月视图：在月历网格上向下拖展开成月日程，在月日程上向上拖收回去。
    // 月日程/月历本身不滚动，所以这里直接接管竖向拖动；水平翻页仍由 horizontalPaging 处理。
    val monthCalendarModifier = Modifier.pointerInput(monthExpanded, isWideLayout) {
        var total = 0f
        detectVerticalDragGestures(
            onDragStart = { total = 0f },
            onDragCancel = { total = 0f },
            onVerticalDrag = { _, dragAmount -> total += dragAmount },
            onDragEnd = {
                if (!monthExpanded && total > monthSwipeThreshold) {
                    setMonthExpanded(true)
                } else if (monthExpanded && total < -monthSwipeThreshold) {
                    setMonthExpanded(false)
                }
            }
        )
    }
    val pagingModifier = Modifier.horizontalPaging(
        key = viewMode,
        onPrevious = goPrevious,
        onNext = goNext
    )
    // 周条聚焦时，点周历之外的区域（不含任务行/滚动/周条自身）回到整周。
    val focusClearModifier = Modifier.clearFocusOnUnconsumedTap(
        enabled = viewMode == 1 && weekFocusedDate != null
    ) { weekFocusedDayEpoch = null }

    Box(Modifier.fillMaxSize().then(focusClearModifier)) {
        Column(Modifier.fillMaxSize()) {
            ViewHeader(
                viewMode = viewMode,
                month = month,
                selected = selected,
                weekNumber = WeekOfYear.weekOf(windowStart.plusDays(1)),
                weekDate = windowStart.plusDays(1),
                onSwipeDeeper = { changeViewMode((viewMode + 1).coerceAtMost(2)) },
                onSwipeShallower = { changeViewMode((viewMode - 1).coerceAtLeast(0)) },
                onPrevious = goPrevious,
                onNext = goNext,
                onToday = goToday
            )

            when {
                viewMode == 2 && isWideLayout -> {
                    // 横屏日视图：左三日时间轴，右当天日程。原左栏里的日程列表已删掉，避免两份重复。
                    Row(Modifier.weight(1f).fillMaxWidth()) {
                        Box(
                            Modifier
                                .weight(0.618f)
                                .fillMaxHeight()
                                .then(pagingModifier)
                        ) {
                            Column(Modifier.fillMaxSize()) {
                                WeekStrip(
                                    dates = threeDates,
                                    highlight = selected,
                                    today = today,
                                    byDay = byDay,
                                    onSelect = { selectDate(it); month = YearMonth.from(it) }
                                )
                                HorizontalDivider(
                                    thickness = 1.dp,
                                    color = MaterialTheme.colorScheme.outlineVariant
                                )
                                Box(Modifier.weight(1f)) {
                                    WeekTimeline(
                                        dates = threeDates,
                                        byDay = byDay,
                                        accentOf = ::accentOf,
                                        coursesByDay = remember(courses, timetable, threeDates) {
                                            threeDates.associateWith { occurrencesOn(timetable, courses, it) }
                                        },
                                        onOpen = onOpen,
                                        onOpenOverflow = onOpenOverflow
                                    )
                                }
                            }
                        }
                        VerticalRule()
                        DayAgendaPane(
                            date = selected,
                            tasks = byDay[selected].orEmpty(),
                            lists = lists,
                            glowStyle = glowStyle,
                            onOpen = onOpen,
                            onToggleDone = onToggleDone,
                            modifier = Modifier.weight(0.382f).fillMaxHeight()
                        )
                    }
                }
                viewMode == 1 && isWideLayout -> {
                    // 横屏周视图：左侧整块是周时间轴，右侧是本周/当天日程列表。
                    Row(Modifier.weight(1f).fillMaxWidth()) {
                        Box(
                            Modifier
                                .weight(0.618f)
                                .fillMaxHeight()
                                .then(pagingModifier)
                        ) {
                            Column(Modifier.fillMaxSize()) {
                                WeekStrip(
                                    dates = weekDates,
                                    // 周视图的实心高亮只跟随聚焦日：失焦后不再假装还选中着。
                                    highlight = weekFocusedDate,
                                    today = today,
                                    byDay = byDay,
                                    onSelect = {
                                        selectDate(it)
                                        month = YearMonth.from(it)
                                        weekFocusedDayEpoch = it.toEpochDay()
                                    }
                                )
                                HorizontalDivider(
                                    thickness = 1.dp,
                                    color = MaterialTheme.colorScheme.outlineVariant
                                )
                                Box(Modifier.weight(1f)) {
                                    WeekTimeline(
                                        dates = weekDates,
                                        byDay = byDay,
                                        accentOf = ::accentOf,
                                        coursesByDay = remember(courses, timetable, weekDates) {
                                            weekDates.associateWith { occurrencesOn(timetable, courses, it) }
                                        },
                                        onOpen = onOpen,
                                        onOpenOverflow = onOpenOverflow
                                    )
                                }
                            }
                        }
                        VerticalRule()
                        ScheduleListPane(
                            title = weekListTitle,
                            tasks = weekListTasks,
                            glowStyle = glowStyle,
                            accentOf = ::accentOf,
                            onOpen = onOpen,
                            onToggleDone = onToggleDone,
                            emptyText = weekEmptyText,
                            modifier = Modifier.weight(0.382f).fillMaxHeight()
                        )
                    }
                }
                viewMode == 0 -> {
                    // 月视图：宽屏静态分栏（右栏常驻），窄屏才走展开/收起动画（见 MonthViewBody）。
                    MonthViewBody(
                        progress = monthExpandProgress,
                        expanded = monthExpanded,
                        month = month,
                        selected = selected,
                        today = today,
                        byDay = byDay,
                        accentOf = ::accentOf,
                        onSelectDate = { selectDate(it) },
                        onSelectDateAndCollapse = {
                            selectDate(it)
                            setMonthExpanded(false)
                        },
                        isWideLayout = isWideLayout,
                        bottomInset = bottomInset,
                        calendarModifier = monthCalendarModifier,
                        pagingModifier = pagingModifier,
                        onOpen = onOpen,
                        onToggleDone = onToggleDone,
                        onAddTask = onAddTask,
                        glowStyle = glowStyle,
                        lists = lists
                    )
                }
                else -> {
                    Box(
                        Modifier
                            .weight(1f)
                            .fillMaxWidth()
                    ) {
                        when (viewMode) {
                            2 -> {
                                // 窄屏日视图：时间轴在左，当天日程在右；横滑翻页只挂在左侧时间轴上。
                                Row(Modifier.fillMaxSize()) {
                                    DayTimeline(
                                        date = selected,
                                        tasks = byDay[selected].orEmpty(),
                                        previousDayTasks = byDay[selected.minusDays(1)].orEmpty(),
                                        accentOf = ::accentOf,
                                        courseOccurrences = todayCourses,
                                        onOpen = onOpen,
                                        onOpenOverflow = onOpenOverflow,
                                        modifier = Modifier
                                            .weight(0.382f)
                                            .then(pagingModifier)
                                    )
                                    VerticalRule()
                                    ScheduleListPane(
                                        title = "我的一天",
                                        tasks = dayTasks,
                                        glowStyle = glowStyle,
                                        accentOf = ::accentOf,
                                        onOpen = onOpen,
                                        onToggleDone = onToggleDone,
                                        emptyText = "这天没有安排",
                                        modifier = Modifier.weight(0.618f).fillMaxHeight()
                                    )
                                }
                            }
                            1 -> {
                                // 窄屏周视图：周条 + 时间轴 + 本周事项（可点周条过滤到单天）。
                                // 横滑翻页包住「周条 + 时间轴」容器，底部事项列表不参与翻页。
                                Column(Modifier.fillMaxSize()) {
                                    Column(
                                        Modifier
                                            .weight(0.55f)
                                            .then(pagingModifier)
                                    ) {
                                        WeekStrip(
                                            dates = weekDates,
                                            highlight = weekFocusedDate,
                                            today = today,
                                            byDay = byDay,
                                            onSelect = {
                                                selectDate(it)
                                                month = YearMonth.from(it)
                                                weekFocusedDayEpoch = it.toEpochDay()
                                            }
                                        )
                                        HorizontalDivider(
                                            thickness = 1.dp,
                                            color = MaterialTheme.colorScheme.outlineVariant
                                        )
                                        Box(Modifier.weight(1f)) {
                                            WeekTimeline(
                                                dates = weekDates,
                                                byDay = byDay,
                                                accentOf = ::accentOf,
                                                coursesByDay = remember(courses, timetable, weekDates) {
                                                    weekDates.associateWith { occurrencesOn(timetable, courses, it) }
                                                },
                                                onOpen = onOpen,
                                                onOpenOverflow = onOpenOverflow
                                            )
                                        }
                                    }
                                    HorizontalDivider(
                                        thickness = 1.dp,
                                        color = MaterialTheme.colorScheme.outlineVariant
                                    )
                                    ScheduleListPane(
                                        title = weekListTitle,
                                        tasks = weekListTasks,
                                        glowStyle = glowStyle,
                                        accentOf = ::accentOf,
                                        onOpen = onOpen,
                                        onToggleDone = onToggleDone,
                                        emptyText = weekEmptyText,
                                        modifier = Modifier.weight(0.45f)
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}


/**
 * 标题行。月视图显示「12月 2026年」，周视图显示「第 N 周 12月 · 2026」。
 *
 * 滑动阈值 60dp，太灵敏会在滚动内容时误触。
 */
@Composable
private fun ViewHeader(
    viewMode: Int,
    month: YearMonth,
    selected: LocalDate,
    weekNumber: Int,
    /** 当前周窗口的代表日（第二列），周视图的副标题月份以它为准。 */
    weekDate: LocalDate,
    onSwipeDeeper: () -> Unit,
    onSwipeShallower: () -> Unit,
    onPrevious: () -> Unit,
    onNext: () -> Unit,
    onToday: () -> Unit
) {
    val threshold = with(LocalDensity.current) { 60.dp.toPx() }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = Space.pageGutter, end = Space.s, top = Space.pageTop)
            .heightIn(min = Space.titleRowHeight),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(
            modifier = Modifier
                .weight(1f)
                .pointerInput(viewMode) {
                    var total = 0f
                    detectHorizontalDragGestures(
                        onDragStart = { total = 0f },
                        onDragEnd = {
                            when {
                                total > threshold && viewMode < 2 -> onSwipeDeeper()
                                total < -threshold && viewMode > 0 -> onSwipeShallower()
                            }
                        },
                        onHorizontalDrag = { _, dragAmount -> total += dragAmount }
                    )
                }
        ) {
            // 主标题（12月 / 第N周 / 13日）负责滑动+淡入淡出；
            // 副标题（2026年 / 12月）不参与淡入淡出，只随主标题宽度变化平移。
            Row(verticalAlignment = Alignment.Bottom) {
                AnimatedContent(
                    targetState = viewMode,
                    transitionSpec = {
                        val goingDeeper = targetState > initialState
                        val slideOut = slideOutHorizontally(tween(200)) { width ->
                            if (goingDeeper) width / 3 else -width / 3
                        }
                        val slideIn = slideInHorizontally(tween(220)) { width ->
                            if (goingDeeper) -width / 3 else width / 3
                        }
                        ContentTransform(
                            targetContentEnter = slideIn + fadeIn(tween(150)),
                            initialContentExit = slideOut + fadeOut(tween(120)),
                            sizeTransform = SizeTransform(clip = false)
                        )
                    },
                    contentAlignment = Alignment.CenterStart,
                    label = "mainTitle"
                ) { mode ->
                    Text(
                        text = when (mode) {
                            1 -> "第${weekNumber}周"
                            2 -> "${selected.dayOfMonth}日"
                            else -> "${month.monthValue}月"
                        },
                        style = MaterialTheme.typography.displaySmall,
                        color = MaterialTheme.colorScheme.onBackground,
                        maxLines = 1
                    )
                }
                Spacer(Modifier.width(6.dp))
                Crossfade(targetState = viewMode, animationSpec = tween(120), label = "subTitle") { mode ->
                    Text(
                        text = when (mode) {
                            0 -> "${month.year}年"
                            // 翻周后 selected 可能还停在旧周，副标题要用当前周窗口的月份
                            1 -> "${weekDate.monthValue}月"
                            else -> "${selected.monthValue}月"
                        },
                        style = TextStyle(fontSize = 20.sp, fontWeight = FontWeight.SemiBold),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        // 抬高 6dp 让副标题的基线跟主标题对齐
                        modifier = Modifier.padding(bottom = 6.dp)
                    )
                }
            }
        }
        TextButton(onClick = onToday) { Text("今天") }
        IconButton(onClick = onPrevious, modifier = Modifier.size(Space.touchMin)) {
            Icon(
                Icons.AutoMirrored.Filled.KeyboardArrowLeft,
                contentDescription = when (viewMode) { 1 -> "上一周"; 2 -> "前一天"; else -> "上个月" }
            )
        }
        IconButton(onClick = onNext, modifier = Modifier.size(Space.touchMin)) {
            Icon(
                Icons.AutoMirrored.Filled.KeyboardArrowRight,
                contentDescription = when (viewMode) { 1 -> "下一周"; 2 -> "后一天"; else -> "下个月" }
            )
        }
    }
}

/**
 * 周视图的 7 天条：星期 + 日期 + 有事的圆点。
 *
 * [highlight] 可为 null：周视图里只有「当前聚焦日」画实心主色高亮，失焦后只剩今天的浅色底；
 * 3 日视图（日视图的周条）没有焦点语义，传选中日即可。
 */
@Composable
private fun WeekStrip(
    dates: List<LocalDate>,
    highlight: LocalDate?,
    today: LocalDate,
    byDay: Map<LocalDate, List<Task>>,
    onSelect: (LocalDate) -> Unit,
    modifier: Modifier = Modifier
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .padding(vertical = Space.xs),
    ) {
        // 左边让出时间轴的刻度栏，7 列按时间轴的列宽均分，表格才和下面的时间轴严格对齐
        Spacer(Modifier.width(TimelineGutterWidth))
        dates.forEach { date ->
            val isSelected = date == highlight
            val isToday = date == today
            val items = byDay[date].orEmpty()
            val topQuadrant = items.filter { !it.done }
                .minByOrNull { it.quadrant().ordinal }
                ?.quadrant()
            val pendingCount = items.count { !it.done }

            Column(
                modifier = Modifier
                    .weight(1f)
                    .padding(horizontal = TimelineColumnPadding)
                    .clip(RoundedCornerShape(16.dp))
                    .background(
                        when {
                            isSelected -> MaterialTheme.colorScheme.primary
                            isToday -> MaterialTheme.colorScheme.primaryContainer
                            else -> Color.Transparent
                        }
                    )
                    .clickable { onSelect(date) }
                    .padding(vertical = Space.s),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Text(
                    text = DateLabels.weekday(date),
                    style = MaterialTheme.typography.labelSmall,
                    color = when {
                        isSelected -> MaterialTheme.colorScheme.onPrimary
                        else -> MaterialTheme.colorScheme.onSurfaceVariant
                    }
                )
                Spacer(Modifier.height(2.dp))
                Text(
                    text = date.dayOfMonth.toString(),
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = if (isSelected || isToday) FontWeight.Bold else FontWeight.Normal,
                    color = when {
                        isSelected -> MaterialTheme.colorScheme.onPrimary
                        isToday -> MaterialTheme.colorScheme.onPrimaryContainer
                        else -> MaterialTheme.colorScheme.onSurface
                    }
                )
                Spacer(Modifier.height(2.dp))
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.Center
                ) {
                    Box(
                        Modifier
                            .size(4.dp)
                            .clip(CircleShape)
                            .background(
                                when {
                                    topQuadrant == null -> Color.Transparent
                                    isSelected -> MaterialTheme.colorScheme.onPrimary
                                    else -> quadrantColors(topQuadrant).accent
                                }
                            )
                    )
                    if (pendingCount > 0) {
                        Spacer(Modifier.width(2.dp))
                        Text(
                            text = "$pendingCount",
                            style = MaterialTheme.typography.labelSmall.copy(
                                fontSize = 11.sp,
                                lineHeight = 11.sp
                            ),
                            color = when {
                                isSelected -> MaterialTheme.colorScheme.onPrimary
                                isToday -> MaterialTheme.colorScheme.onPrimaryContainer
                                else -> MaterialTheme.colorScheme.onSurfaceVariant
                            },
                            maxLines = 1
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun WeekdayRow() {
    val labels = listOf("一", "二", "三", "四", "五", "六", "日")
    Row(
        Modifier
            .fillMaxWidth()
            .height(28.dp)
            .padding(horizontal = Space.s)
    ) {
        labels.forEach { label ->
            Text(
                text = label,
                modifier = Modifier.weight(1f),
                textAlign = TextAlign.Center,
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

/**
 * 三种状态三种画法：
 * - 今天（未选中）：primaryContainer 软底
 * - 选中：primary 实底
 * - 今天且选中：按选中画
 */
@Composable
private fun DayCell(
    date: LocalDate,
    isSelected: Boolean,
    isToday: Boolean,
    hasTask: Boolean,
    taskColor: androidx.compose.ui.graphics.Color?,
    cellHeight: Dp = 48.dp,
    /** 是否属于当前展示月；前后月的相邻日期淡化显示、不画任务点。 */
    inMonth: Boolean = true,
    onClick: () -> Unit
) {
    val scheme = MaterialTheme.colorScheme
    val background = when {
        isSelected -> scheme.primary
        isToday -> scheme.primaryContainer
        else -> androidx.compose.ui.graphics.Color.Transparent
    }
    val numberColor = when {
        isSelected -> scheme.onPrimary
        isToday -> scheme.onPrimaryContainer
        !inMonth -> scheme.onSurfaceVariant.copy(alpha = 0.5f)
        else -> scheme.onSurface
    }
    // 小圆点是非文字指示：背景 token 不变，点色按实际背景校正到 ≥3:1。
    val dotBackground = when {
        isSelected -> scheme.primary
        isToday -> scheme.primaryContainer
        else -> scheme.surface
    }
    val dotColor = when {
        isSelected -> scheme.onPrimary
        isToday && taskColor == null -> scheme.onPrimaryContainer
        else -> readableBoundary(taskColor ?: scheme.primary, dotBackground)
    }

    Box(
        modifier = Modifier
            .fillMaxWidth()
            .height(cellHeight),
        contentAlignment = Alignment.Center
    ) {
        // 视觉圆仍是 40dp；外层 44dp 透明可点区，保证触控目标 ≥44dp，波纹也收在圆里
        Box(
            modifier = Modifier
                .size(Space.touchMin)
                .clip(CircleShape)
                .clickable(onClick = onClick),
            contentAlignment = Alignment.Center
        ) {
            Box(
                modifier = Modifier
                    .size(40.dp)
                    .clip(CircleShape)
                    .background(background),
                contentAlignment = Alignment.Center
            ) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(
                        text = date.dayOfMonth.toString(),
                        style = MaterialTheme.typography.labelLarge,
                        color = numberColor,
                        fontWeight = if (isToday || isSelected) FontWeight.Bold else FontWeight.Normal,
                        textAlign = TextAlign.Center
                    )
                    if (hasTask && inMonth) {
                        Spacer(Modifier.height(Space.xxs))
                        Box(
                            Modifier
                                .size(4.dp)
                                .clip(CircleShape)
                                .background(dotColor)
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun SelectedDayHeader(selected: LocalDate, count: Int) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 44.dp)
            .padding(horizontal = Space.pageGutter),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = "${selected.monthValue}月${selected.dayOfMonth}日 ${DateLabels.weekday(selected)}",
            style = MaterialTheme.typography.titleSmall,
            color = MaterialTheme.colorScheme.primary
        )
        Spacer(Modifier.weight(1f))
        Text(
            text = "$count 项",
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}

/** 日视图左半：当天的时间轴（一列，5 分钟吸附；列越宽并排越多，最多四个半事件）。 */
@Composable
fun DayTimeline(
    date: LocalDate,
    tasks: List<Task>,
    /** 前一天 due 的任务：只用于画跨到这一天的剩余段，不进入当天列表/计数。 */
    previousDayTasks: List<Task> = emptyList(),
    /** 日程块颜色：所属清单色（无清单时由调用方回退主色）。 */
    accentOf: (Task) -> Color,
    courseOccurrences: List<app.quipo.domain.CourseOccurrence> = emptyList(),
    onOpen: (Long) -> Unit,
    /** 点省略号：回调「哪一天、这一段的起止分钟」。 */
    onOpenOverflow: (LocalDate, Int, Int) -> Unit = { _, _, _ -> },
    modifier: Modifier = Modifier
) {
    val today = app.quipo.ui.repeat.LocalToday.current
    val density = LocalDensity.current
    val baseSlotPx = with(density) { 3.dp.toPx() }
    val nowMinute = rememberNowMinute()
    val nowColor = MaterialTheme.colorScheme.primary
    val repeatInfo = LocalRepeatCardInfo.current

    BoxWithConstraints(modifier.fillMaxHeight()) {
        // 与周视图同一套首帧定位：视口 = 整块 − 固定高度的缩放行。
        val viewportPx = with(density) {
            (maxHeight - TimelineZoomRowHeight).coerceAtLeast(0.dp).roundToPx()
        }
        // 日视图只有一列、可视高度更大，铺 8 小时刚好；双指或 ± 继续调。
        val focusMinutes = 8 * 60
        // 配置变更后保留 zoom，避免恢复的 scroll 位置与新缩放错配。
        var zoom by rememberSaveable {
            mutableFloatStateOf(initialTimelineZoom(viewportPx, baseSlotPx, focusMinutes))
        }
        val scroll = rememberScrollState(
            initial = initialTimelineScrollPx(zoom, baseSlotPx, viewportPx, nowMinute)
        )
        val slotHeight = 3.dp * zoom
        val detailed = slotHeight >= 6.dp
        // 可读下限按当前字号/字体缩放测量，且不乘时间轴 zoom（用户 Q4）
        val minBlockHeight = minReadableBlockHeight(
            with(density) { TimelineBlockLineHeight.toDp() }
        )
        val axisHeight = slotHeight * TIMELINE_TOTAL_SLOTS
        val dark = MaterialTheme.colorScheme.background.luminance() < 0.5f
        val lineColor = MaterialTheme.colorScheme.onSurfaceVariant
            .copy(alpha = if (dark) 0.10f else 0.14f)

        Column(Modifier.fillMaxSize()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(TimelineZoomRowHeight)
                    .padding(horizontal = Space.s),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.End
            ) {
            // 两个按钮各自带 10dp 透明留白（视觉 24dp / 触控 44dp），不再额外加间距
            SmallZoomButton("−", zoom > 0.6f) { zoom = (zoom - 0.25f).coerceAtLeast(0.6f) }
            SmallZoomButton("+", zoom < 2.6f) { zoom = (zoom + 0.25f).coerceAtMost(2.6f) }
            }

            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f)
                /*
                 * 只认双指缩放，不碰单指拖动（与 WeekTimeline 同一套做法）。
                 * detectTransformGestures 会把单指拖动当 pan 并 consume，既抢垂直滚动，
                 * 也抢挂在外层的横滑翻页；这里只在 ≥2 根手指时处理缩放。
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
                                val distance =
                                    (pressed[1].position - pressed[0].position).getDistance()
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

                Row(Modifier.fillMaxWidth()) {
                // 小时刻度
                Column(Modifier.width(26.dp).height(axisHeight)) {
                    (TIMELINE_START_HOUR until TIMELINE_END_HOUR).forEach { hour ->
                        Box(
                            Modifier
                                .height(slotHeight * (60 / TIMELINE_SLOT_MINUTES))
                                .fillMaxWidth()
                                .padding(top = 1.dp),
                            contentAlignment = Alignment.TopEnd
                        ) {
                            Text(
                                text = "%02d".format(hour),
                                style = MaterialTheme.typography.labelSmall.copy(fontSize = 11.sp),
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(end = 2.dp)
                            )
                        }
                    }
                }

                BoxWithConstraints(
                    Modifier
                        .weight(1f)
                        .height(axisHeight)
                ) {
                    val columnWidth = maxWidth
                    // 列越宽并排的事件越多：手机 2 列（两个半），平板日视图能到 4 列（四个半）
                    val capacity = timelineLaneCapacity(columnWidth)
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
                    val continuations =
                        remember(previousDayTasks, date, capacity, nowMinute, minSpanSlots, today) {
                            layoutTimelineContinuations(
                                tasks = previousDayTasks,
                                date = date,
                                nowMinute = nowMinute,
                                capacity = capacity,
                                minSpanSlots = minSpanSlots,
                                today = today
                            )
                        }
                    val neutral = MaterialTheme.colorScheme.onSurfaceVariant
                    val overflowBackground = neutral.copy(alpha = 0.25f)
                    val courseContainer = MaterialTheme.colorScheme.surfaceContainerHigh

                    // 小时线
                    Box(
                        Modifier
                            .fillMaxSize()
                            .drawBehind {
                                val hourPx = (slotHeight * (60 / TIMELINE_SLOT_MINUTES)).toPx()
                                var y = 0f
                                while (y <= size.height) {
                                    drawLine(lineColor, Offset(0f, y), Offset(size.width, y), 1f)
                                    y += hourPx
                                }
                            }
                    )

                    // 课表展开的课程：容器保持中性色；描边用该课程在课表里的颜色，和任务清单色区分开
                    courseOccurrences.forEach { occurrence ->
                        val startSlot = ((occurrence.startMinute - TIMELINE_START_HOUR * 60) /
                            TIMELINE_SLOT_MINUTES).coerceIn(0, TIMELINE_TOTAL_SLOTS - 1)
                        val span = (((occurrence.endMinute - occurrence.startMinute) +
                            TIMELINE_SLOT_MINUTES - 1) / TIMELINE_SLOT_MINUTES).coerceAtLeast(1)
                        val courseBorder = ListPalette.color(occurrence.colorIndex).copy(alpha = 0.55f)
                        Box(
                            Modifier
                                .fillMaxWidth()
                                .offset(y = slotHeight * startSlot)
                                .height(slotHeight * span)
                                .padding(horizontal = 1.dp, vertical = 0.5.dp)
                                .clip(RoundedCornerShape(4.dp))
                                .background(courseContainer)
                                .border(
                                    1.dp,
                                    courseBorder,
                                    RoundedCornerShape(4.dp)
                                )
                                .padding(horizontal = 3.dp)
                        ) {
                            Column {
                                Text(
                                    text = occurrence.name,
                                    style = MaterialTheme.typography.labelSmall.copy(
                                        fontSize = 11.sp,
                                        lineHeight = 12.sp
                                    ),
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis
                                )
                                // 放大到一定程度才显示教室 / 老师
                                if (detailed) {
                                    if (occurrence.room.isNotBlank()) {
                                        Text(
                                            text = "@${occurrence.room}",
                                            style = MaterialTheme.typography.labelSmall.copy(
                                                fontSize = 11.sp,
                                                lineHeight = 11.sp
                                            ),
                                            color = MaterialTheme.colorScheme.onSurfaceVariant
                                                .copy(alpha = 0.8f),
                                            maxLines = 2,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                    }
                                    if (occurrence.teacher.isNotBlank()) {
                                        Text(
                                            text = occurrence.teacher,
                                            style = MaterialTheme.typography.labelSmall.copy(
                                                fontSize = 11.sp,
                                                lineHeight = 11.sp
                                            ),
                                            color = MaterialTheme.colorScheme.onSurfaceVariant
                                                .copy(alpha = 0.7f),
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                    }
                                }
                            }
                        }
                    }

                    // 跨天剩余段：只作视觉延展，先画在当天主段下面；不参与主段分列，
                    // 也不进入当天列表/统计（仍属前一天 due 的原任务）。
                    val continuationLaneWidth = columnWidth / continuations.laneCount
                    continuations.blocks.forEach { block ->
                        DayTimelineTaskBlock(
                            task = block.task,
                            block = block,
                            laneWidth = continuationLaneWidth,
                            slotHeight = slotHeight,
                            dark = dark,
                            detailed = detailed,
                            neutral = neutral,
                            accent = accentOf(block.task),
                            today = today,
                            pendingOverdue = repeatInfo[block.task.id]?.pendingOverdue ?: 0,
                            onOpen = onOpen
                        )
                    }

                    // 事件块：一列独占、两列并排、放不下的折叠成省略号
                    clusters.forEach { cluster ->
                        val unit = if (cluster.hasCollapsed) {
                            1f / (cluster.laneCount + 0.5f)
                        } else {
                            1f / cluster.laneCount
                        }
                        val laneWidth = columnWidth * unit
                        val overflowWidth = columnWidth * (unit * 0.5f)
                        val overflowX = laneWidth * cluster.laneCount

                        // 先滤掉折叠块再遍历（等价于原来的 if (block.collapsed) return@forEach）
                        cluster.blocks.filterNot { it.collapsed }.forEach { block ->
                            DayTimelineTaskBlock(
                                task = block.task,
                                block = block,
                                laneWidth = laneWidth,
                                slotHeight = slotHeight,
                                dark = dark,
                                detailed = detailed,
                                neutral = neutral,
                                accent = accentOf(block.task),
                                today = today,
                                pendingOverdue = repeatInfo[block.task.id]?.pendingOverdue ?: 0,
                                onOpen = onOpen
                            )
                        }

                        if (cluster.hasCollapsed) {
                            val clusterHeight = (slotHeight *
                                (cluster.endSlot - cluster.startSlot)).coerceAtLeast(slotHeight)
                            val overflowShape = RoundedCornerShape(4.dp)
                            Box(
                                Modifier
                                    .offset(
                                        x = overflowX,
                                        y = timelineOverflowChipTop(cluster.startSlot, slotHeight)
                                    )
                                    .width(overflowWidth)
                                    .height(timelineOverflowChipHeight(clusterHeight))
                                    .padding(horizontal = 1.dp, vertical = 0.5.dp)
                                    .clip(overflowShape)
                                    .background(overflowBackground.copy(alpha = 0.14f))
                                    .border(1.dp, neutral.copy(alpha = 0.35f), overflowShape)
                                    .clickable {
                                        onOpenOverflow(
                                            date,
                                            cluster.startMinute,
                                            cluster.endMinute
                                        )
                                    },
                                contentAlignment = Alignment.Center
                            ) {
                                Text(
                                    text = "⋯",
                                    style = MaterialTheme.typography.labelSmall.copy(
                                        fontSize = 11.sp
                                    ),
                                    fontWeight = FontWeight.Bold,
                                    color = neutral
                                )
                            }
                        }
                    }

                    // 「此时此刻」指针单独一层、画在所有事件块之上，避免被课程/日程遮挡
                    Box(
                        Modifier
                            .fillMaxSize()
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
                                        nowColor,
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
}
}

/**
 * 日视图时间轴上的任务块：due 日主段与跨天剩余段共用同一套样式。
 *
 * 逾期（M-U02-07）：红边 + 红点；块高 ≥ 40dp 时第二行显示逾期/积压详情，
 * 标题让成一行；未逾期且放大到 detailed 时仍显示备注。
 */
@Composable
private fun DayTimelineTaskBlock(
    task: Task,
    block: TimelineBlock,
    laneWidth: Dp,
    slotHeight: Dp,
    dark: Boolean,
    detailed: Boolean,
    neutral: Color,
    accent: Color,
    today: LocalDate,
    pendingOverdue: Int,
    onOpen: (Long) -> Unit
) {
    val blockColor = if (block.past) {
        MaterialTheme.colorScheme.surfaceContainerHigh
    } else {
        accent.copy(alpha = if (dark) 0.34f else 0.22f)
    }
    val textColor = if (block.past) neutral.copy(alpha = 0.9f)
    else MaterialTheme.colorScheme.onSurface
    val blockHeight = (slotHeight * block.slotSpan).coerceAtLeast(slotHeight)
    val overdueLabel = timelineOverdueLabel(task, today, pendingOverdue)
    val showOverdueDetail =
        overdueLabel != null && timelineShowsOverdueDetail(blockHeight)
    val error = MaterialTheme.colorScheme.error
    val shape = RoundedCornerShape(4.dp)

    Box(
        Modifier
            .offset(x = laneWidth * block.lane, y = slotHeight * block.startSlot)
            .width(laneWidth)
            .height(blockHeight)
            .padding(horizontal = 1.dp, vertical = TimelineBlockOuterGap)
            .clip(shape)
            .background(blockColor)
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
                    color = textColor,
                    maxLines = if (showOverdueDetail) 1 else 2,
                    overflow = TextOverflow.Ellipsis
                )
            }
            when {
                showOverdueDetail -> Text(
                    text = overdueLabel.orEmpty(),
                    style = MaterialTheme.typography.labelSmall.copy(
                        fontSize = 11.sp,
                        lineHeight = 13.sp
                    ),
                    color = error,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )

                detailed && !block.past && overdueLabel == null && task.notes.isNotBlank() -> Text(
                    text = task.notes,
                    style = MaterialTheme.typography.labelSmall.copy(
                        fontSize = 11.sp,
                        lineHeight = 12.sp
                    ),
                    color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.65f),
                    maxLines = 3,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
    }
}

/** 时间轴用的小号缩放按钮。 */
@Composable
private fun SmallZoomButton(text: String, enabled: Boolean, onClick: () -> Unit) {
    // 视觉仍是 24dp 的小圆角方块；外面套 44dp 透明可点区（时间轴缩放键最容易点不中）
    Box(
        modifier = Modifier
            .size(Space.touchMin)
            .clip(CircleShape)
            .clickable(enabled = enabled, onClick = onClick),
        contentAlignment = Alignment.Center
    ) {
        Surface(
            shape = RoundedCornerShape(8.dp),
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
            modifier = Modifier.size(24.dp)
        ) {
            Box(contentAlignment = Alignment.Center) {
                Text(
                    text = text,
                    style = MaterialTheme.typography.labelMedium,
                    color = if (enabled) MaterialTheme.colorScheme.onSurface
                    else MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.35f)
                )
            }
        }
    }
}

/** 宽屏左右分栏之间的竖分隔线。 */
@Composable
private fun VerticalRule() {
    Box(
        Modifier
            .width(1.dp)
            .fillMaxHeight()
            .background(MaterialTheme.colorScheme.outlineVariant)
    )
}

/** 星期行高度，与 [WeekdayRow] 一致。 */
private val WeekdayRowHeight = 28.dp

/**
 * 月历（收起态）。宽屏收起时格高上限 76dp，窄屏 48dp；
 * 可用高度不足（如横屏手机 6 周月份）时按周数自适应缩小，保证每个日期都可见可点。
 */
@Composable
private fun MonthGridFixed(
    month: YearMonth,
    selected: LocalDate,
    today: LocalDate,
    byDay: Map<LocalDate, List<Task>>,
    cellHeight: Dp,
    bottomInset: Dp = 0.dp,
    onSelect: (LocalDate) -> Unit,
    modifier: Modifier = Modifier
) {
    BoxWithConstraints(modifier) {
        val weeks = remember(month) { MonthGrid.weeksWithAdjacent(month) }
        // 星期行占固定高度，剩下按周数均分；空间足够时保持调用方给的格高（48 / 76dp）。
        // 再扣掉悬浮底栏/FAB 的高度：横屏手机 6 周月份必须整块落在底栏之上，日期才可见可点。
        val available = (maxHeight - WeekdayRowHeight - bottomInset).coerceAtLeast(0.dp)
        val rowHeight = if (weeks.isEmpty()) {
            cellHeight
        } else {
            (available / weeks.size).coerceAtMost(cellHeight)
        }
        Column(Modifier.fillMaxWidth()) {
            WeekdayRow()
            weeks.forEach { week ->
                Row(Modifier.fillMaxWidth().padding(horizontal = Space.s)) {
                    week.forEach { date ->
                        Box(Modifier.weight(1f)) {
                            val dayItems = byDay[date].orEmpty()
                            val topQuadrant = dayItems.filter { !it.done }
                                .minByOrNull { it.quadrant().ordinal }
                                ?.quadrant()
                            DayCell(
                                date = date,
                                isSelected = date == selected,
                                isToday = date == today,
                                hasTask = topQuadrant != null,
                                taskColor = topQuadrant?.let { quadrantColors(it).accent },
                                cellHeight = rowHeight,
                                inMonth = MonthGrid.inDisplayedMonth(date, month),
                                onClick = { onSelect(date) }
                            )
                        }
                    }
                }
            }
        }
    }
}

/**
 * 月视图主体：宽屏走「静态分栏」，窄屏走「展开/收起动画」，两条路径互不影响。
 *
 * 宽屏（[isWideLayout]）：
 * - 固定 61.8% / 38.2% 分栏，中间竖分隔线常驻，右侧 [DayAgendaPane] 始终显示当天日程；
 * - 不播放展开/收起动画：[expanded] 切换时左栏直接在 [MonthAgendaGrid]（月日程）与
 *   [MonthGridFixed]（月历）之间切换，不插值宽度、不滑出/淡出右栏、也不拦截点击；
 * - 手势/点击照旧：默认展开月日程，上滑收起为月历，展开态点日期收起，翻月/横滑、
 *   底栏让位（[bottomInset]）、6 周月份可见性、右侧日程与已完成分隔都不变。
 *
 * 窄屏：展开与收起共用同一份动画进度 [progress]，0 = 收起态（月历 + 当天日程），
 * 1 = 展开态（整块月日程）。做法是「同一区域叠两层 + 按进度插值布局」：
 * - 月历层 [MonthGridFixed] 的行高从 48dp 收起格高线性长到展开行高；
 * - 月日程层 [MonthAgendaGrid] 按最终高度布局、只做透明度渐入（固定高度 + 外层裁剪揭示），
 *   卡片自身的淡入动画照旧生效，于是展开过程中卡片逐张浮现；
 * - 两层错开淡入淡出（[monthGridLayerAlpha] / [monthAgendaLayerAlpha]），中段不会同时高可见，
 *   动画进行中再由 [ExpandPointerBlocker] 拦住两层的指针事件（两层行高不同，点哪层都可能点错）；
 * - 月历区域高度从「星期行 + N 周 × 收起格高」长到整块可用高度，
 *   下方「选中日日程」被 weight 剩余高度逐帧挤出并淡出。
 *
 * 手势（[calendarModifier] 竖向展开/收起、[pagingModifier] 横向翻页）挂在月历区域外框上，
 * 收起态和展开态共用同一块热区。
 */
@Composable
private fun MonthViewBody(
    progress: () -> Float,
    /** 展开态（月日程）还是收起态（月历）；宽屏用它直接切换左栏内容。 */
    expanded: Boolean,
    month: YearMonth,
    selected: LocalDate,
    today: LocalDate,
    byDay: Map<LocalDate, List<Task>>,
    accentOf: (Task) -> Color,
    onSelectDate: (LocalDate) -> Unit,
    onSelectDateAndCollapse: (LocalDate) -> Unit,
    isWideLayout: Boolean,
    bottomInset: Dp,
    calendarModifier: Modifier,
    pagingModifier: Modifier,
    onOpen: (Long) -> Unit,
    onToggleDone: (Task) -> Unit,
    onAddTask: (LocalDate) -> Unit,
    glowStyle: Int,
    lists: List<TaskList>
) {
    val p = progress().coerceIn(0f, 1f)
    val weeks = remember(month) { MonthGrid.weeks(month) }
    val dayTasks = remember(byDay, selected) {
        byDay[selected].orEmpty().sortedBy { it.dueAt ?: 0L }
    }
    val daySections = remember(dayTasks) { splitPendingDone(dayTasks) }

    BoxWithConstraints(Modifier.fillMaxSize()) {
        // 展开态每行分到的高度（也等于旧收起态里 MonthGridFixed 的可用行高上限）
        val expandedRow = if (weeks.isEmpty()) {
            0.dp
        } else {
            ((maxHeight - WeekdayRowHeight - bottomInset).coerceAtLeast(0.dp) / weeks.size)
        }
        val collapsedCell = if (isWideLayout) 76.dp else 48.dp
        val collapsedRow = expandedRow.coerceAtMost(collapsedCell)
        // 月历层行高按进度插值：p=0 与旧收起态完全一致，p=1 与月日程的行高一致，
        // 观感是「格子被纵向拉开」；两层并不在同一进度上交叉（见 MonthCalendarLayers），
        // 所以行高不同也不会同时高可见、出现日期双影。
        val gridCellHeight = collapsedCell + (expandedRow - collapsedCell) * p
        // 窄屏：月历区域从收起高度长到整块高度，下方当天日程被挤出。
        val calendarHeight = if (isWideLayout) {
            maxHeight
        } else {
            val collapsedHeight = WeekdayRowHeight + collapsedRow * weeks.size
            collapsedHeight + (maxHeight - collapsedHeight) * p
        }

        if (isWideLayout) {
            // 宽屏：静态分栏。右侧当天日程栏常驻，展开/收起只在左栏直接切换内容：
            // 不插值左栏宽度、不滑出/淡出右栏、也不盖拦截层（没有动画，点击不需要等 300ms）。
            Row(Modifier.fillMaxSize()) {
                Box(
                    Modifier
                        .weight(0.618f)
                        .fillMaxHeight()
                        .then(calendarModifier)
                        .then(pagingModifier)
                ) {
                    if (expanded) {
                        // 61.8% 宽度内由 MonthAgendaGrid 按格高自适应卡片，不恢复全宽。
                        MonthAgendaGrid(
                            month = month,
                            selected = selected,
                            today = today,
                            byDay = byDay,
                            accentOf = accentOf,
                            onSelectDate = onSelectDateAndCollapse,
                            onOpen = onOpen,
                            bottomInset = bottomInset,
                            modifier = Modifier.fillMaxSize()
                        )
                    } else {
                        MonthGridFixed(
                            month = month,
                            selected = selected,
                            today = today,
                            byDay = byDay,
                            cellHeight = 76.dp,
                            bottomInset = bottomInset,
                            onSelect = onSelectDate,
                            modifier = Modifier.fillMaxSize()
                        )
                    }
                }
                VerticalRule()
                DayAgendaPane(
                    date = selected,
                    tasks = byDay[selected].orEmpty(),
                    lists = lists,
                    glowStyle = glowStyle,
                    onOpen = onOpen,
                    onToggleDone = onToggleDone,
                    modifier = Modifier.weight(0.382f).fillMaxHeight()
                )
            }
        } else {
            // 展开态的整块高度：Column 的 lambda 里 BoxWithConstraintsScope 会被 ColumnScope 遮蔽，
            // 先取出来给月日程层做固定布局高度。
            val monthAreaHeight = maxHeight
            Column(Modifier.fillMaxSize()) {
                MonthCalendarLayers(
                    month = month,
                    selected = selected,
                    today = today,
                    byDay = byDay,
                    accentOf = accentOf,
                    onSelectDate = onSelectDate,
                    onSelectDateAndCollapse = onSelectDateAndCollapse,
                    onOpen = onOpen,
                    progress = progress,
                    gridCellHeight = gridCellHeight,
                    // 容器高度已经是动画中的月历高度，再扣底栏会让收起态行高变矮，所以这里不扣。
                    gridBottomInset = 0.dp,
                    agendaBottomInset = bottomInset,
                    // 月日程层固定在最终展开高度、由外层容器裁剪揭示：行高与卡片容量
                    // 在动画中不再逐帧变化，也不会因为行高和月历层不同而出现日期双影。
                    // p=1 时容器正好也是这个高度，布局与原来的展开态完全一致。
                    agendaFixedHeight = monthAreaHeight,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(calendarHeight)
                        .clipToBounds()
                        .then(calendarModifier)
                        .then(pagingModifier)
                )
                val dayListFadeModifier = remember(progress) {
                    // 被挤出的同时淡出：留到最后一刻会看到半截标题和被压扁的列表。
                    // 透明度在绘制阶段读进度，不额外触发重组。
                    Modifier.graphicsLayer {
                        alpha = (1f - progress() * 1.5f).coerceIn(0f, 1f)
                    }
                }
                Box(
                    Modifier
                        .weight(1f)
                        .fillMaxWidth()
                        .clipToBounds()
                        .then(dayListFadeModifier)
                ) {
                    // 单独抽成可跳过（skippable）的组合：动画期间 MonthViewBody 每帧重组，
                    // 但这里参数都没变，整段列表不会跟着每帧重组。
                    SelectedDayAgenda(
                        selected = selected,
                        dayTasks = dayTasks,
                        daySections = daySections,
                        glowStyle = glowStyle,
                        accentOf = accentOf,
                        onOpen = onOpen,
                        onToggleDone = onToggleDone,
                        onAddTask = onAddTask
                    )
                }
            }
        }
    }
}

/**
 * 月历区域的两层内容：收起态的 [MonthGridFixed] 与展开态的 [MonthAgendaGrid] 叠在一起，
 * 按进度错开淡入淡出。
 *
 * 两层行高不同（月历层按进度插值、月日程层是最终行高），同时可见会看到日期数字双影，
 * 所以交叉区间被拆开：月历层只在 p < 0.5 参与组合并淡出，月日程层 p > 0.5 才进入组合并淡入。
 * 动画进行中（0 < p < 1）在最上层盖一层透明拦截层 [ExpandPointerBlocker]，
 * 两层都不接收指针事件，结束后立刻恢复。
 *
 * 淡入淡出都放在 graphicsLayer 的绘制期 lambda 里（读 [progress]），不改变尺寸的层
 * 不会因为每帧进度变化而重组或重新测量。
 */
@Composable
private fun MonthCalendarLayers(
    month: YearMonth,
    selected: LocalDate,
    today: LocalDate,
    byDay: Map<LocalDate, List<Task>>,
    accentOf: (Task) -> Color,
    onSelectDate: (LocalDate) -> Unit,
    onSelectDateAndCollapse: (LocalDate) -> Unit,
    onOpen: (Long) -> Unit,
    progress: () -> Float,
    gridCellHeight: Dp,
    gridBottomInset: Dp,
    agendaBottomInset: Dp,
    /** 月日程层布局用的最终高度；非 null 时固定按它布局，由外层容器裁剪揭示。 */
    agendaFixedHeight: Dp?,
    modifier: Modifier = Modifier
) {
    val p = progress().coerceIn(0f, 1f)
    Box(modifier) {
        if (p < 0.5f) {
            MonthGridLayer(
                month = month,
                selected = selected,
                today = today,
                byDay = byDay,
                cellHeight = gridCellHeight,
                bottomInset = gridBottomInset,
                progress = progress,
                onSelect = onSelectDate
            )
        }
        if (p > 0.5f) {
            MonthAgendaLayer(
                month = month,
                selected = selected,
                today = today,
                byDay = byDay,
                accentOf = accentOf,
                onSelectDate = onSelectDateAndCollapse,
                onOpen = onOpen,
                bottomInset = agendaBottomInset,
                fixedHeight = agendaFixedHeight,
                progress = progress
            )
        }
        // 动画进行中两层都不可点：行高不同时，点到「接近透明的那一层」会选错日期。
        // 用 0/1 附近的阈值而不是严格比较，确保动画结束后拦截层一定退出（不会因为浮点残留卡住）。
        if (p > 0.001f && p < 0.999f) {
            ExpandPointerBlocker(fixedHeight = agendaFixedHeight)
        }
    }
}

/** 月历层：行高按进度插值（需要逐帧布局），透明度在绘制阶段读进度。 */
@Composable
private fun MonthGridLayer(
    month: YearMonth,
    selected: LocalDate,
    today: LocalDate,
    byDay: Map<LocalDate, List<Task>>,
    cellHeight: Dp,
    bottomInset: Dp,
    progress: () -> Float,
    onSelect: (LocalDate) -> Unit
) {
    val fadeModifier = remember(progress) {
        Modifier.graphicsLayer { alpha = monthGridLayerAlpha(progress()) }
    }
    MonthGridFixed(
        month = month,
        selected = selected,
        today = today,
        byDay = byDay,
        cellHeight = cellHeight,
        bottomInset = bottomInset,
        onSelect = onSelect,
        modifier = Modifier.fillMaxSize().then(fadeModifier)
    )
}

/**
 * 月日程层：尺寸与进度无关（[fixedHeight] 非 null 时固定在最终高度），
 * 只把透明度放到绘制阶段，于是整个网格（含全部卡片）在动画期间不会重组或重建。
 */
@Composable
private fun MonthAgendaLayer(
    month: YearMonth,
    selected: LocalDate,
    today: LocalDate,
    byDay: Map<LocalDate, List<Task>>,
    accentOf: (Task) -> Color,
    onSelectDate: (LocalDate) -> Unit,
    onOpen: (Long) -> Unit,
    bottomInset: Dp,
    fixedHeight: Dp?,
    progress: () -> Float
) {
    val layerModifier = remember(progress, fixedHeight) {
        val sizeModifier = if (fixedHeight != null) {
            Modifier.fillMaxWidth().requiredHeight(fixedHeight)
        } else {
            Modifier.fillMaxSize()
        }
        sizeModifier.graphicsLayer { alpha = monthAgendaLayerAlpha(progress()) }
    }
    MonthAgendaGrid(
        month = month,
        selected = selected,
        today = today,
        byDay = byDay,
        accentOf = accentOf,
        onSelectDate = onSelectDate,
        onOpen = onOpen,
        bottomInset = bottomInset,
        modifier = layerModifier
    )
}

/**
 * 展开动画中的透明指针拦截层：在 Initial pass 消费所有指针事件，
 * 让下面两层（可能接近全透明、行高还和看到的对不上）都不响应点击/拖动。
 *
 * 只在 0 < p < 1 时参与组合；动画结束（p 到 0 或 1）后这一层被移除，
 * 下一次手势立刻恢复正常。300ms 内不可点，不会让人觉得卡死。
 */
@Composable
private fun ExpandPointerBlocker(fixedHeight: Dp?) {
    // 窄屏月日程层是按最终高度布局、被外层裁剪的，超出容器的部分虽然看不见却仍可能命中；
    // 拦截层跟着铺到同一高度，把这些不可见区域的指针事件也吞掉（列表自己的可点区域先命中，不受影响）。
    val sizeModifier = if (fixedHeight != null) {
        Modifier.fillMaxWidth().requiredHeight(fixedHeight)
    } else {
        Modifier.fillMaxSize()
    }
    Box(
        sizeModifier.pointerInput(Unit) {
            awaitPointerEventScope {
                while (true) {
                    val event = awaitPointerEvent(PointerEventPass.Initial)
                    event.changes.forEach { it.consume() }
                }
            }
        }
    )
}

/**
 * 月历层透明度：p 0 → 0.5 由 1 平方降到 0，到 0.5 已经完全淡出。
 * 前半段只留月历层，避免两层行高不一致时日期数字重影。
 */
private fun monthGridLayerAlpha(p: Float): Float {
    val q = ((0.5f - p) / 0.5f).coerceIn(0f, 1f)
    return q * q
}

/** 月日程层透明度：p 0.5 → 1 用 smoothstep 渐入，与月历层的淡出错开。 */
private fun monthAgendaLayerAlpha(p: Float): Float {
    val q = ((p - 0.5f) / 0.5f).coerceIn(0f, 1f)
    return q * q * (3f - 2f * q)
}

/**
 * 窄屏月视图下方「选中日日程」：标题 + 列表 / 空状态。
 *
 * 抽成独立组合是为了让它在展开动画中可被跳过：MonthViewBody 每帧重组，
 * 这里的参数（remember 过的任务列表、稳定的回调）都没变，整段列表不会跟着重组。
 */
@Composable
private fun SelectedDayAgenda(
    selected: LocalDate,
    dayTasks: List<Task>,
    daySections: TaskSections,
    glowStyle: Int,
    accentOf: (Task) -> Color,
    onOpen: (Long) -> Unit,
    onToggleDone: (Task) -> Unit,
    onAddTask: (LocalDate) -> Unit
) {
    Column(Modifier.fillMaxSize()) {
        HorizontalDivider(
            thickness = 1.dp,
            color = MaterialTheme.colorScheme.outlineVariant
        )
        SelectedDayHeader(selected = selected, count = dayTasks.size)
        if (dayTasks.isEmpty()) {
            EmptyHint(
                title = "这天没有安排",
                description = "点下面的 + 或右下角 + 给这天加一件事。",
                // 新建落到当前选中的日期（而不是今天），保存后仍在这天的列表里
                onAdd = { onAddTask(selected) }
            )
        } else {
            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(
                    start = Space.pageGutter,
                    end = Space.pageGutter,
                    bottom = Space.listBottom
                ),
                verticalArrangement = Arrangement.spacedBy(Space.s)
            ) {
                items(daySections.pending, key = { it.id }) { task ->
                    TaskRow(
                        task = task,
                        onClick = { onOpen(task.id) },
                        onToggleDone = { onToggleDone(task) },
                        glowStyle = glowStyle,
                        accentColor = accentOf(task)
                    )
                }
                if (daySections.completed.isNotEmpty()) {
                    item(key = "completed-divider") {
                        CompletedDivider(count = daySections.completed.size)
                    }
                    items(daySections.completed, key = { it.id }) { task ->
                        TaskRow(
                            task = task,
                            onClick = { onOpen(task.id) },
                            onToggleDone = { onToggleDone(task) },
                            glowStyle = glowStyle,
                            accentColor = accentOf(task)
                        )
                    }
                }
            }
        }
    }
}

/**
 * 观察一次完整点击：只有「没有被任何子控件消费、也没有滑动」的点击才回调。
 *
 * 用于周条聚焦：点周条日期、任务行、时间轴事件、缩放键、滚动列表都不算失焦；
 * 点空白处（时间轴空白、列表空白等）才回到整周。
 * 在 Final pass 观察且不消费事件，因此不影响子控件和滚动手势。
 */
private fun Modifier.clearFocusOnUnconsumedTap(
    enabled: Boolean,
    onTap: () -> Unit
): Modifier {
    if (!enabled) return this
    return this.pointerInput(enabled) {
        val touchSlop = viewConfiguration.touchSlop
        awaitEachGesture {
            val down = awaitFirstDown(
                requireUnconsumed = false,
                pass = PointerEventPass.Final
            )
            val id = down.id
            var consumed = down.isConsumed
            var moved = false
            while (true) {
                val event = awaitPointerEvent(PointerEventPass.Final)
                val change = event.changes.firstOrNull { it.id == id } ?: break
                if (change.isConsumed) consumed = true
                if (!change.pressed) {
                    if (!moved && !consumed) onTap()
                    break
                }
                if ((change.position - down.position).getDistance() > touchSlop) {
                    moved = true
                }
            }
        }
    }
}
