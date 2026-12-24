package app.quipo.ui.agenda

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.alpha
import androidx.compose.foundation.Canvas
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.quipo.data.Promotion
import app.quipo.domain.MyDay
import app.quipo.data.Task
import app.quipo.data.TaskList
import app.quipo.domain.AgendaScope
import app.quipo.domain.DateLabels
import app.quipo.ui.repeat.LocalToday
import app.quipo.ui.components.DayHeader
import app.quipo.ui.components.CompletedDivider
import app.quipo.ui.month.WeekTimeline
import app.quipo.ui.month.TimelineColumnPadding
import app.quipo.ui.month.TimelineGutterWidth
import app.quipo.ui.components.EmptyHint
import app.quipo.ui.components.MoveToListSheet
import app.quipo.ui.components.SelectionActionBar
import app.quipo.ui.components.SelectionTopBar
import app.quipo.ui.components.StatsGlyph
import app.quipo.ui.components.TaskRow
import app.quipo.ui.theme.BrandGradient
import app.quipo.ui.theme.HeroShape
import app.quipo.ui.theme.ListPalette
import app.quipo.ui.theme.SelectedTokens
import app.quipo.ui.theme.Space
import app.quipo.ui.theme.ensureContrast
import java.time.LocalDate
import kotlin.math.roundToInt
import kotlinx.coroutines.launch

/**
 * 日程页。
 *
 * 左上角「日程」右侧是可展开的当前清单名（小三角），点开后在标题下方铺开一整片清单面板，
 * 在里面选清单或新建清单——不用下拉菜单，因为菜单会脱离标题、还容易被屏幕边缘挤变形。
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun AgendaScreen(
    tasks: List<Task>,
    lists: List<TaskList>,
    promotions: List<Promotion>,
    /** 被左滑「移出我的一天」的日程（持久标记）。 */
    dismissedIds: Set<Long> = emptySet(),
    /** 当天由课表展开的课程；只在「我的一天」显示，作为不可勾选的固定项。 */
    courseOccurrences: List<app.quipo.domain.CourseOccurrence> = emptyList(),
    scope: AgendaScope,
    myDayDate: LocalDate,
    onScopeChange: (AgendaScope) -> Unit,
    onMyDayDateChange: (LocalDate) -> Unit,
    onCreateList: (String, String, Int) -> Unit,
    onUpdateList: (Long, String, String, Int) -> Unit = { _, _, _, _ -> },
    onDeleteList: (Long) -> Unit,
    baseColorIndex: Int,
    onOpenSettings: () -> Unit,
    /** 搜索页入口：列表顶部的下拉手势。 */
    onOpenSearch: () -> Unit = {},
    /** 统计页入口（标题行右侧的「统计」按钮 + 概览卡底部那行摘要）。 */
    statsHook: String = "",
    onOpenStats: () -> Unit = {},
    onPromote: (Task) -> Unit,
    onRemoveFromMyDay: (Task) -> Unit,
    onDeleteTask: (Task) -> Unit,
    /** 删除确认里的子任务数量（D6，按任务 id 批量查询）。 */
    subtaskCountFor: suspend (List<Long>) -> Int = { 0 },
    /** 回收站入口数量。 */
    trashCount: Int = 0,
    onOpenTrash: () -> Unit = {},
    onAddTask: () -> Unit,
    glowStyle: Int = 1,
    /** 周时间轴上点省略号：跳到「这一段时间」的二级页面。 */
    onOpenOverflow: (java.time.LocalDate, Int, Int) -> Unit = { _, _, _ -> },
    onOpen: (Long) -> Unit,
    onToggleDone: (Task) -> Unit,
    // ---------------- 多选（日程页与四象限共用 ViewModel 选择集） ----------------
    selectedIds: Set<Long> = emptySet(),
    onLongPressSelect: (Long) -> Unit = {},
    onToggleSelect: (Long) -> Unit = {},
    onSelectAll: (Collection<Long>) -> Unit = {},
    onClearSelection: () -> Unit = {},
    onBatchSetDone: (Boolean) -> Unit = {},
    onBatchMoveList: (Long?, String) -> Unit = { _, _ -> },
    onBatchDelete: () -> Unit = {}
) {
    val today = LocalToday.current
    var panelOpen by remember { mutableStateOf(false) }
    // 下拉面板要正好贴在标题栏下面、并把下面的色块整块盖住：
    // 标题栏实际高度随字号/字体缩放变化，所以量出来用，不写死 dp
    var titleBarHeight by remember { mutableIntStateOf(0) }
    val overlayDensity = LocalDensity.current
    var showNewList by remember { mutableStateOf(false) }
    var listToEdit by remember { mutableStateOf<TaskList?>(null) }
    var listToDelete by remember { mutableStateOf<TaskList?>(null) }
    /** 右滑删除先弹确认框，确认后才真正删除（删除不可恢复）。 */
    var taskToDelete by remember { mutableStateOf<Task?>(null) }
    var showMoveSheet by remember { mutableStateOf(false) }
    var confirmBatchDelete by remember { mutableStateOf(false) }
    val haptic = LocalHapticFeedback.current
    val selectionMode = selectedIds.isNotEmpty()

    // 选择态下系统返回键先退出选择，而不是直接退出页面
    BackHandler(enabled = selectionMode) { onClearSelection() }
    LaunchedEffect(selectionMode) {
        // 进入选择态时收起清单面板，避免选择面板和列表操作条重叠
        if (selectionMode) panelOpen = false
    }

    // ---------------- 微信式下拉搜索 ----------------
    /*
     * 列表已经在顶部时继续下拉：nestedScroll 接住 LazyColumn 吃不掉的剩余下拉量，
     * 顶部跟随手势长出一条搜索提示；松手过阈值进独立搜索页，否则回弹。
     * 多选态 / 清单面板展开时禁用；行的左滑是水平手势，不产生竖向 nested scroll，互不干扰。
     */
    val listState = rememberLazyListState()
    var pullOffset by remember { mutableFloatStateOf(0f) }
    /** 松手后自增，触发回弹 / 进入搜索页的动画。 */
    var pullReleaseTick by remember { mutableIntStateOf(0) }
    var navigatingToSearch by remember { mutableStateOf(false) }
    val pullDensity = LocalDensity.current
    val searchThreshold = with(pullDensity) { SearchPullThreshold.toPx() }
    val searchMaxPull = with(pullDensity) { SearchMaxPull.toPx() }
    val pullEnabled = !selectionMode && !panelOpen
    val currentOpenSearch by rememberUpdatedState(onOpenSearch)

    val pullConnection = remember(pullEnabled, searchThreshold, searchMaxPull) {
        object : NestedScrollConnection {
            override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset {
                // 先收起已经拉出的搜索提示，列表再继续滚
                if (!pullEnabled || source != NestedScrollSource.UserInput) return Offset.Zero
                if (pullOffset <= 0f || available.y >= 0f) return Offset.Zero
                val target = (pullOffset + available.y).coerceAtLeast(0f)
                val consumed = target - pullOffset
                pullOffset = target
                return Offset(0f, consumed)
            }

            override fun onPostScroll(
                consumed: Offset,
                available: Offset,
                source: NestedScrollSource
            ): Offset {
                if (!pullEnabled || navigatingToSearch) return Offset.Zero
                if (source != NestedScrollSource.UserInput || available.y <= 0f) return Offset.Zero
                // 只有列表已经在顶部，剩余的下拉量才算「下拉搜索」
                if (listState.firstVisibleItemIndex != 0 ||
                    listState.firstVisibleItemScrollOffset != 0
                ) {
                    return Offset.Zero
                }
                pullOffset = (pullOffset + available.y * SearchPullDamping)
                    .coerceAtMost(searchMaxPull)
                // 吃掉剩余量：不让列表再叠加系统拉伸回弹，手势只驱动搜索提示
                return Offset(0f, available.y)
            }
        }
    }

    // 下拉途中进入多选 / 打开清单面板：直接收起提示
    LaunchedEffect(pullEnabled) {
        if (!pullEnabled && pullOffset > 0f) pullOffset = 0f
    }

    // 松手：过阈值 → 动画拉到阈值外再进搜索页；否则回弹到 0
    LaunchedEffect(pullReleaseTick) {
        if (pullReleaseTick == 0 || pullOffset <= 0f || navigatingToSearch) return@LaunchedEffect
        if (pullOffset >= searchThreshold) {
            navigatingToSearch = true
            animate(
                initialValue = pullOffset,
                targetValue = searchMaxPull,
                animationSpec = tween(120)
            ) { value, _ -> pullOffset = value }
            currentOpenSearch()
            // 等页面切换动画把搜索页铺下来，再悄悄复位（此时已被盖住）
            kotlinx.coroutines.delay(220)
            pullOffset = 0f
            navigatingToSearch = false
        } else {
            animate(
                initialValue = pullOffset,
                targetValue = 0f,
                animationSpec = tween(220)
            ) { value, _ -> pullOffset = value }
        }
    }

    val promotedIds = remember(promotions, myDayDate) {
        promotions.filter { it.day == myDayDate.toString() }.map { it.taskId }.toSet()
    }

    val visible = remember(tasks, scope, myDayDate, promotedIds, dismissedIds) {
        when (scope) {
            AgendaScope.All -> tasks
            AgendaScope.Inbox -> tasks.filter { it.listId == null }
            // 今天到期 ∪ 逾期未完成 ∪ 今天完成 ∪ 今天被拉进来的 − 被移出过的
            AgendaScope.MyDay -> tasks.filter { task ->
                MyDay.belongs(task, myDayDate, promotedIds, dismissedIds)
            }
            is AgendaScope.List -> tasks.filter { it.listId == scope.listId }
        }
    }

    val scopeLabel = when (scope) {
        AgendaScope.MyDay -> "我的一天"
        AgendaScope.All -> "全部"
        AgendaScope.Inbox -> "收件箱"
        is AgendaScope.List -> lists.firstOrNull { it.id == scope.listId }?.name ?: "清单"
    }

    val listColorById = remember(lists) { lists.associate { it.id to it.color } }
    // 没有归属清单的日程用基础色，保证"每行都有颜色标签"
    val baseAccent = MaterialTheme.colorScheme.primary
    fun accentOf(task: Task): Color =
        task.listId?.let { listColorById[it] }?.let { ListPalette.color(it) } ?: baseAccent
    // 我的一天里，非今天到期的行（逾期/补完成）要把日期带上，不然只看时间会以为都是今天的
    fun showDateFor(task: Task): Boolean =
        scope is AgendaScope.MyDay && task.dueAt != null &&
            DateLabels.toDate(task.dueAt!!) != myDayDate

    val pending = remember(visible) { visible.filter { !it.done } }
    val completed = remember(visible) {
        visible.filter { it.done }.sortedByDescending { it.doneAt ?: 0L }
    }
    val selectedTasks = remember(tasks, selectedIds) { tasks.filter { it.id in selectedIds } }
    val allSelected = visible.isNotEmpty() && visible.all { it.id in selectedIds }
    val allDone = selectedTasks.isNotEmpty() && selectedTasks.all { it.done }

    val dated = remember(pending) {
        pending.mapNotNull { task -> task.dueAt?.let { due -> DateLabels.toDate(due) to task } }
            .groupBy({ it.first }, { it.second })
            .toSortedMap()
    }

    BoxWithConstraints(Modifier.fillMaxSize()) {
    // 宽屏：左窄（任务列表）右宽（本周时间轴），黄金分割
    val isWide = maxWidth >= 720.dp
    Row(Modifier.fillMaxSize()) {
    Column(
        modifier = if (isWide) {
            Modifier.weight(0.382f).fillMaxHeight()
        } else {
            Modifier.fillMaxSize()
        }
    ) {
    // 标题固定在滚动区域之外：往下滚日程列表时，「日程 + 当前清单名 + 设置」保持不动。
    // 宽屏时它仍只占左侧这一列，不会跨到右侧本周时间轴上面。
    Column(
        Modifier
            .padding(horizontal = Space.pageGutter)
            .onSizeChanged { titleBarHeight = it.height }
    ) {
        val scopeBrush: Brush = when (val s = scope) {
            AgendaScope.MyDay -> BrandGradient
            AgendaScope.All -> SolidColor(MaterialTheme.colorScheme.primary)
            AgendaScope.Inbox -> SolidColor(MaterialTheme.colorScheme.primary)
            is AgendaScope.List -> SolidColor(
                ListPalette.color(lists.firstOrNull { it.id == s.listId }?.color ?: 0)
            )
        }

        if (selectionMode) {
            SelectionTopBar(
                selectedCount = selectedIds.size,
                allSelected = allSelected,
                onExit = onClearSelection,
                onToggleSelectAll = {
                    if (allSelected) onClearSelection() else onSelectAll(visible.map { it.id })
                }
            )
        } else {
            TitleRow(
                scopeLabel = scopeLabel,
                scopeBrush = scopeBrush,
                expanded = panelOpen,
                onToggle = { panelOpen = !panelOpen },
                onOpenSettings = onOpenSettings,
                onOpenStats = onOpenStats,
                showStats = statsHook.isNotEmpty()
            )
        }
    }

    Column(
        Modifier
            .weight(1f)
            .fillMaxWidth()
    ) {
    // 下拉时从顶部露出的搜索提示：高度跟随手势，文字随距离渐显/上移
    if (pullOffset > 0f) {
        PullToSearchHint(pullOffset = pullOffset, threshold = searchThreshold)
    }
    LazyColumn(
        state = listState,
        modifier = Modifier
            .weight(1f)
            .fillMaxWidth()
            .nestedScroll(pullConnection)
            .pointerInput(pullEnabled) {
                if (!pullEnabled) return@pointerInput
                // 只观察手指何时离开，不消费事件：滚动 / 行左滑仍然由列表和行自己处理
                awaitEachGesture {
                    awaitFirstDown(requireUnconsumed = false)
                    do {
                        val event = awaitPointerEvent()
                    } while (event.changes.any { it.pressed })
                    if (pullOffset > 0f) pullReleaseTick += 1
                }
            },
        contentPadding = PaddingValues(
            start = Space.pageGutter,
            end = Space.pageGutter,
            top = 0.dp,
            bottom = Space.listBottom + if (selectionMode) 64.dp else 0.dp
        ),
        verticalArrangement = Arrangement.spacedBy(Space.s)
    ) {
        item {
            Column {
                // 原来标题与下面内容之间的间距，搬进列表首项，首屏视觉保持不变
                Spacer(Modifier.height(Space.s))

                // 概览卡只属于「我的一天」；普通清单看的是清单本身，不需要这张卡
                if (scope is AgendaScope.MyDay) {
                    HeroCard(
                        myDayDate = myDayDate,
                        remaining = visible.count { !it.done },
                        done = visible.count { it.done },
                        statsHook = statsHook,
                        onOpenStats = onOpenStats
                    )

                    // 课表展开的课程：固定内容，不参与勾选，只作为"这天的骨架"
                    if (courseOccurrences.isNotEmpty()) {
                        Spacer(Modifier.height(Space.m))
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                text = "课程",
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.SemiBold,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                            Spacer(Modifier.width(Space.xs))
                            Text(
                                text = "${courseOccurrences.size} 节",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        Spacer(Modifier.height(Space.xs))
                        courseOccurrences.forEach { occurrence ->
                            CourseRow(occurrence)
                            Spacer(Modifier.height(Space.xs))
                        }
                    }
                }

            }
        }

        if (visible.isEmpty()) {
            item {
                EmptyHint(
                    title = when (val s = scope) {
                        AgendaScope.MyDay -> "这天还没有安排"
                        AgendaScope.All -> "还没有日程"
                        AgendaScope.Inbox -> "收件箱是空的"
                        is AgendaScope.List ->
                            "「${lists.firstOrNull { it.id == s.listId }?.name ?: "这个清单"}」还没有日程"
                    },
                    description = when (scope) {
                        AgendaScope.MyDay -> "点上面的 + 或右下角 + 新建一条，它会自动进入当天的我的一天。"
                        AgendaScope.All -> "点上面的 + 或右下角 + 新建一条，给它标上日期就会出现在这里。"
                        AgendaScope.Inbox -> "点上面的 + 或右下角 + 新建一条，未固定的日程会落到这里。"
                        is AgendaScope.List -> "点上面的 + 或右下角 + 新建一条，它会直接归到这个清单。"
                    },
                    onAdd = { onAddTask() }
                )
            }
        }

        dated.forEach { (day, dayTasks) ->
            // 「我的一天」本身就是单日视图，再插一条日期分组标题就是重复信息
            if (scope !is AgendaScope.MyDay) {
                stickyHeader(key = "day-$day") {
                    DayHeader(title = DateLabels.dayTitle(day, today), count = dayTasks.size)
                }
            }
            items(dayTasks, key = { it.id }) { task ->
                SwipeableTaskRow(
                    task = task,
                    accentColor = accentOf(task),
                    glowStyle = glowStyle,
                    // 完成时条目会从"未完成"区移到"已完成"区，animateItem 负责这段滑动
                    modifier = Modifier.animateItem(
                        fadeInSpec = tween(220),
                        fadeOutSpec = tween(160),
                        placementSpec = tween(320)
                    ),
                    showDate = showDateFor(task),
                    leftLabel = swipeLabel(scope),
                    onLeftAction = {
                        if (scope is AgendaScope.MyDay) onRemoveFromMyDay(task) else onPromote(task)
                    },
                    onDelete = { taskToDelete = task },
                    onClick = { onOpen(task.id) },
                    onToggleDone = { onToggleDone(task) },
                    selectionMode = selectionMode,
                    selected = task.id in selectedIds,
                    onLongPress = {
                        haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                        onLongPressSelect(task.id)
                    },
                    onToggleSelect = { onToggleSelect(task.id) }
                )
            }
        }

        if (completed.isNotEmpty()) {
            item(key = "completed-divider") {
                // 分隔条本身也要参与动画，否则它会在列表变化时"闪现"
                CompletedDivider(
                    count = completed.size,
                    modifier = Modifier.animateItem(
                        fadeInSpec = tween(220),
                        fadeOutSpec = tween(160),
                        placementSpec = tween(320)
                    )
                )
            }
            items(completed, key = { it.id }) { task ->
                SwipeableTaskRow(
                    task = task,
                    accentColor = accentOf(task),
                    glowStyle = glowStyle,
                    modifier = Modifier.animateItem(
                        fadeInSpec = tween(220),
                        fadeOutSpec = tween(160),
                        placementSpec = tween(320)
                    ),
                    showDate = showDateFor(task),
                    leftLabel = swipeLabel(scope),
                    onLeftAction = {
                        if (scope is AgendaScope.MyDay) onRemoveFromMyDay(task) else onPromote(task)
                    },
                    onDelete = { taskToDelete = task },
                    onClick = { onOpen(task.id) },
                    onToggleDone = { onToggleDone(task) },
                    selectionMode = selectionMode,
                    selected = task.id in selectedIds,
                    onLongPress = {
                        haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                        onLongPressSelect(task.id)
                    },
                    onToggleSelect = { onToggleSelect(task.id) }
                )
            }
        }
    }
    }
    }

    if (isWide) {
        // 右侧：本周时间轴（周一~周日），点事件进详情
        val weekDates = remember(myDayDate) {
            val weekday = myDayDate.dayOfWeek.value
            val monday = myDayDate.minusDays((weekday - 1).toLong())
            (0L..6L).map { monday.plusDays(it) }
        }
        val weekByDay = remember(visible, weekDates) {
            weekDates.associateWith { date ->
                visible.filter { task ->
                    task.dueAt != null && DateLabels.toDate(task.dueAt!!) == date
                }
            }
        }
        Column(
            Modifier
                .weight(0.618f)
                .fillMaxHeight()
                .padding(top = Space.pageTop, end = Space.pageGutter, bottom = Space.listBottom)
        ) {
            // 星期表头：7 列均分，和下面时间轴的列严格对齐
            // （左边让出刻度栏宽度，每列再留和时间轴一样的 1dp 缝；不要额外加 pageGutter，
            //   否则表头会比时间轴窄一圈、整体右移，看起来就是"周历没对齐"）
            Row(
                Modifier
                    .fillMaxWidth()
                    .padding(vertical = Space.xxs),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Spacer(Modifier.width(TimelineGutterWidth))
                weekDates.forEach { date ->
                    val isToday = date == today
                    Column(
                        modifier = Modifier
                            .weight(1f)
                            .padding(horizontal = TimelineColumnPadding),
                        horizontalAlignment = Alignment.CenterHorizontally
                    ) {
                        Text(
                            text = listOf("周一", "周二", "周三", "周四", "周五", "周六", "周日")[
                                date.dayOfWeek.value - 1
                            ],
                            style = MaterialTheme.typography.labelSmall,
                            color = if (isToday) ensureContrast(
                                MaterialTheme.colorScheme.primary,
                                MaterialTheme.colorScheme.background
                            )
                            else MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Text(
                            text = "${date.dayOfMonth}",
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = if (isToday) FontWeight.Bold else FontWeight.Normal,
                            color = if (isToday) ensureContrast(
                                MaterialTheme.colorScheme.primary,
                                MaterialTheme.colorScheme.background
                            )
                            else MaterialTheme.colorScheme.onSurface
                        )
                    }
                }
            }

            WeekTimeline(
                dates = weekDates,
                byDay = weekByDay,
                accentOf = ::accentOf,
                onOpen = onOpen,
                onOpenOverflow = onOpenOverflow
            )
        }
    }
    }

    // 清单面板改为浮层：点空白区域就能收起
    if (panelOpen) {
        Box(
            Modifier
                .fillMaxSize()
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null
                ) { panelOpen = false }
        )
        AnimatedVisibility(
            visible = panelOpen,
            enter = expandVertically(tween(180)) + fadeIn(tween(120)),
            exit = shrinkVertically(tween(160)) + fadeOut(tween(90))
        ) {
            Column(
                Modifier
                    // 面板只盖左栏：宽屏时不要蔓延到右边的周时间轴
                    .width(if (isWide) maxWidth * 0.382f else maxWidth)
                    .padding(horizontal = Space.pageGutter)
                    /*
                     * 面板顶 = 可滚动区域（LazyColumn）的顶 = 标题栏下沿：紧贴标题栏。
                     * 用标题栏实测高度，而不是写死 dp，字体放大/换行时也跟着走。
                     */
                    .padding(top = with(overlayDensity) { titleBarHeight.toDp() })
            ) {
                ScopePanel(
                    tasks = tasks,
                    lists = lists,
                    scope = scope,
                    myDayDate = myDayDate,
                    promotedIds = promotedIds,
                    dismissedIds = dismissedIds,
                    trashCount = trashCount,
                    onOpenTrash = {
                        panelOpen = false
                        onOpenTrash()
                    },
                    onSelect = {
                        onScopeChange(it)
                        panelOpen = false
                    },
                    onDeleteList = { listToDelete = it },
                    onEditList = { list ->
                        haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                        panelOpen = false
                        listToEdit = list
                    },
                    onCreateList = {
                        panelOpen = false
                        showNewList = true
                    }
                )
            }
        }
    }
    }

    if (showNewList) {
        ListEditorDialog(
            editing = null,
            lists = lists,
            baseColorIndex = baseColorIndex,
            onDismiss = { showNewList = false },
            onConfirm = { name, note, color ->
                onCreateList(name, note, color)
                showNewList = false
            }
        )
    }

    listToEdit?.let { list ->
        ListEditorDialog(
            editing = list,
            lists = lists,
            baseColorIndex = baseColorIndex,
            onDismiss = { listToEdit = null },
            onConfirm = { name, note, color ->
                onUpdateList(list.id, name, note, color)
                listToEdit = null
            }
        )
    }

    listToDelete?.let { list ->
        val count = tasks.count { it.listId == list.id }
        AlertDialog(
            onDismissRequest = { listToDelete = null },
            title = { Text("删除清单") },
            text = {
                Text(
                    if (count > 0) {
                        "「${list.name}」里还有 $count 条日程，不能删除。请先把日程移走或删除。"
                    } else {
                        "「${list.name}」里没有日程，可以放心删除。"
                    }
                )
            },
            confirmButton = {
                if (count == 0) {
                    TextButton(onClick = {
                        onDeleteList(list.id)
                        listToDelete = null
                    }) {
                        Text("删除", color = MaterialTheme.colorScheme.error)
                    }
                } else {
                    TextButton(onClick = { listToDelete = null }) { Text("知道了") }
                }
            },
            dismissButton = {
                if (count == 0) {
                    TextButton(onClick = { listToDelete = null }) { Text("取消") }
                }
            }
        )
    }

    // 多选：底部浮动操作条（dock 上方）+ 移入清单面板 + 批量删除确认
    if (selectionMode) {
        Box(Modifier.fillMaxSize()) {
            SelectionActionBar(
                allDone = allDone,
                onSetDone = { onBatchSetDone(!allDone) },
                onMove = { showMoveSheet = true },
                onDelete = { confirmBatchDelete = true },
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .navigationBarsPadding()
                    .padding(bottom = 96.dp)
            )
        }
    }
    if (showMoveSheet) {
        MoveToListSheet(
            lists = lists,
            onDismiss = { showMoveSheet = false },
            onPick = { list ->
                showMoveSheet = false
                onBatchMoveList(list?.id, list?.name ?: "收件箱")
            }
        )
    }
    if (confirmBatchDelete) {
        val repeatInfo = app.quipo.ui.repeat.LocalRepeatCardInfo.current
        var batchSubtaskCount by remember { mutableIntStateOf(0) }
        val selectedIdList = selectedIds.toList()
        LaunchedEffect(selectedIdList) {
            batchSubtaskCount = subtaskCountFor(selectedIdList)
        }
        val batchHasRepeat = tasks.any { task ->
            task.id in selectedIds &&
                (app.quipo.ui.repeat.RepeatFormat.isRepeating(task) ||
                    repeatInfo[task.id]?.hasOccurrences == true)
        }
        AlertDialog(
            onDismissRequest = { confirmBatchDelete = false },
            title = { Text("删除所选 ${selectedIds.size} 项？") },
            text = {
                Text(
                    app.quipo.ui.repeat.RepeatFormat
                        .batchDeleteConfirmText(selectedIds.size, batchHasRepeat, batchSubtaskCount)
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    confirmBatchDelete = false
                    onBatchDelete()
                }) {
                    Text("删除", color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = {
                TextButton(onClick = { confirmBatchDelete = false }) { Text("取消") }
            }
        )
    }

    taskToDelete?.let { task ->
        val hasHistory =
            app.quipo.ui.repeat.LocalRepeatCardInfo.current[task.id]?.hasOccurrences == true
        var subtaskCount by remember(task.id) { mutableIntStateOf(0) }
        LaunchedEffect(task.id) { subtaskCount = subtaskCountFor(listOf(task.id)) }
        AlertDialog(
            onDismissRequest = { taskToDelete = null },
            title = { Text("删除这条日程？") },
            text = {
                Text(
                    app.quipo.ui.repeat.RepeatFormat
                        .deleteConfirmText(task, hasHistory, subtaskCount)
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    onDeleteTask(task)
                    taskToDelete = null
                }) {
                    Text("删除", color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = {
                TextButton(onClick = { taskToDelete = null }) { Text("取消") }
            }
        )
    }

}

/**
 * 标题行：`日程` + 当前清单名（小一号、底部对齐、颜色跟随清单）。
 *
 * 清单名用 brush 上色：「我的一天」是品牌渐变，普通清单是各自的纯色。
 */
@Composable
private fun TitleRow(
    scopeLabel: String,
    scopeBrush: Brush,
    expanded: Boolean,
    onToggle: () -> Unit,
    onOpenSettings: () -> Unit,
    onOpenStats: () -> Unit,
    showStats: Boolean
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = Space.pageTop, bottom = Space.xs)
    ) {
        Text(
            text = "日程",
            style = MaterialTheme.typography.displaySmall,
            color = MaterialTheme.colorScheme.onBackground,
            modifier = Modifier.alignByBaseline()
        )
        Spacer(Modifier.width(Space.s))
        // 三角符号并进文字里：和主标题共用一条基线，不用再调垂直对齐
        Text(
            text = scopeLabel + if (expanded) "  ▴" else "  ▾",
            style = MaterialTheme.typography.displaySmall.copy(
                fontSize = 24.sp,
                lineHeight = 26.sp,
                fontWeight = FontWeight.SemiBold,
                brush = scopeBrush
            ),
            maxLines = 1,
            modifier = Modifier
                .alignByBaseline()
                .clip(RoundedCornerShape(8.dp))
                .clickable(onClick = onToggle)
                .padding(horizontal = 2.dp, vertical = Space.xxs)
        )
        Spacer(Modifier.weight(1f))
        if (showStats) {
            // 图表图形入口：比「统计」两个字更安静，语义也一眼就懂
            IconButton(
                onClick = onOpenStats,
                modifier = Modifier
                    .size(Space.touchMin)
                    .semantics { contentDescription = "统计" }
            ) {
                StatsGlyph(tint = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        IconButton(onClick = onOpenSettings, modifier = Modifier.size(Space.touchMin)) {
            Icon(
                imageVector = Icons.Default.Settings,
                contentDescription = "设置",
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(22.dp)
            )
        }
    }
}

/**
 * 下拉搜索提示：高度完全跟手，放大镜 + 文案随下拉距离渐显并向上归位。
 * 拉过阈值后变成主色，提示「可以松手了」。
 */
@Composable
private fun PullToSearchHint(pullOffset: Float, threshold: Float) {
    val density = LocalDensity.current
    val progress = (pullOffset / threshold).coerceIn(0f, 1f)
    val active = progress >= 1f
    val tint = if (active) MaterialTheme.colorScheme.primary
    else MaterialTheme.colorScheme.onSurfaceVariant
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .height(with(density) { pullOffset.toDp() }),
        contentAlignment = Alignment.BottomCenter
    ) {
        Row(
            modifier = Modifier
                .padding(bottom = Space.s)
                .offset(y = ((1f - progress) * 12).dp)
                .alpha(progress),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(
                imageVector = Icons.Default.Search,
                contentDescription = null,
                tint = tint,
                modifier = Modifier.size(18.dp)
            )
            Spacer(Modifier.width(Space.xs))
            Text(
                text = "搜索日程",
                style = MaterialTheme.typography.labelMedium,
                color = tint
            )
        }
    }
}

/** 下拉多少距离（松手时）触发搜索页。 */
private val SearchPullThreshold = 72.dp

/** 搜索提示最多拉出多高。 */
private val SearchMaxPull = 160.dp

/** 下拉阻尼：手势 1dp 只让提示长 0.55dp，拉起来更「黏」。 */
private const val SearchPullDamping = 0.55f

/** 新建清单时的取色盘。 */
private val MAX_UNIQUE_LIST_COLORS = ListPalette.size - 1

/** 找一个还没被占用的颜色；都被占了就退回第一个不等于主色的。 */
private fun firstAvailableColor(used: Set<Int>, base: Int): Int {
    val taken = used + base
    return ListPalette.colors.indices.firstOrNull { it !in taken }
        ?: ListPalette.colors.indices.firstOrNull { it != base }
        ?: 0
}

/**
 * 新建 / 编辑清单共用的表单：标题、备注、颜色。
 *
 * [editing] 为空是新建；编辑时预填当前值。重名（不含自己）或空名时禁用保存，
 * 颜色沿用「主色不可选、清单未满时避开其它清单已用颜色」的规则。
 */
@Composable
private fun ListEditorDialog(
    editing: TaskList?,
    lists: List<TaskList>,
    baseColorIndex: Int,
    onDismiss: () -> Unit,
    onConfirm: (String, String, Int) -> Unit
) {
    val editingId = editing?.id
    var name by remember(editingId) { mutableStateOf(editing?.name ?: "") }
    var note by remember(editingId) { mutableStateOf(editing?.note ?: "") }
    var color by remember(editingId) {
        mutableStateOf(
            editing?.color ?: firstAvailableColor(lists.map { it.color }.toSet(), baseColorIndex)
        )
    }

    val trimmedName = name.trim()
    val duplicate = trimmedName.isNotEmpty() && lists.any { it.id != editingId && it.name == trimmedName }
    val canSave = trimmedName.isNotEmpty() && !duplicate
    val otherColors = lists.filter { it.id != editingId }.map { it.color }.toSet()
    val disabledColors = if (lists.size < MAX_UNIQUE_LIST_COLORS) {
        otherColors + baseColorIndex
    } else {
        setOf(baseColorIndex)
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (editing == null) "新建清单" else "编辑清单") },
        text = {
            Column {
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it.take(12) },
                    label = { Text("清单名") },
                    singleLine = true,
                    isError = duplicate,
                    supportingText = if (duplicate) {
                        { Text("已有同名清单") }
                    } else {
                        null
                    },
                    shape = MaterialTheme.shapes.extraSmall,
                    modifier = Modifier.fillMaxWidth()
                )
                Spacer(Modifier.height(Space.s))
                OutlinedTextField(
                    value = note,
                    onValueChange = { note = it.take(30) },
                    label = { Text("备注（可选）") },
                    placeholder = { Text("例如：每周一复盘") },
                    singleLine = true,
                    shape = MaterialTheme.shapes.extraSmall,
                    modifier = Modifier.fillMaxWidth()
                )
                Spacer(Modifier.height(Space.l))
                Text(
                    text = "颜色",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(Modifier.height(Space.s))
                ColorSwatches(
                    selected = color,
                    disabled = disabledColors,
                    onSelect = { color = it }
                )
            }
        },
        confirmButton = {
            TextButton(
                enabled = canSave,
                onClick = { onConfirm(trimmedName, note.trim(), color) }
            ) {
                Text(if (editing == null) "创建" else "保存")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("取消") }
        }
    )
}

@Composable
private fun ColorSwatches(selected: Int, disabled: Set<Int>, onSelect: (Int) -> Unit) {
    // 每行 6 个，颜色多了也不会把对话框撑爆
    Column(verticalArrangement = Arrangement.spacedBy(Space.s)) {
        ListPalette.colors.indices.chunked(6).forEach { row ->
            Row(horizontalArrangement = Arrangement.spacedBy(Space.s)) {
                row.forEach { index ->
                    Swatch(
                        color = ListPalette.colors[index],
                        selected = index == selected,
                        enabled = index !in disabled
                    ) { onSelect(index) }
                }
            }
        }
    }
}

@Composable
private fun Swatch(color: Color, selected: Boolean, enabled: Boolean, onClick: () -> Unit) {
    Box(
        modifier = Modifier
            .size(32.dp)
            .clip(androidx.compose.foundation.shape.CircleShape)
            // 已被占用的颜色变灰
            .background(if (enabled) color else color.copy(alpha = 0.16f))
            .clickable(enabled = enabled, onClick = onClick),
        contentAlignment = Alignment.Center
    ) {
        if (selected && enabled) {
            Text(
                text = "✓",
                style = MaterialTheme.typography.labelLarge,
                color = Color.White,
                fontWeight = FontWeight.Bold
            )
        }
    }
}

/** 展开后的一整片清单面板。 */
@Composable
private fun ScopePanel(
    tasks: List<Task>,
    lists: List<TaskList>,
    scope: AgendaScope,
    myDayDate: LocalDate,
    promotedIds: Set<Long>,
    dismissedIds: Set<Long>,
    trashCount: Int,
    onOpenTrash: () -> Unit,
    onSelect: (AgendaScope) -> Unit,
    onDeleteList: (TaskList) -> Unit,
    onEditList: (TaskList) -> Unit,
    onCreateList: () -> Unit
) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(24.dp),
        color = MaterialTheme.colorScheme.surface,
        border = androidx.compose.foundation.BorderStroke(
            1.dp,
            MaterialTheme.colorScheme.outlineVariant
        )
    ) {
        Column(Modifier.padding(vertical = Space.s)) {
            ScopeRow(
                title = "我的一天",
                subtitle = "今日待办",
                // 和正文同一套规则（今天到期 ∪ 逾期未完成 ∪ 今天完成 ∪ 今天拉进来的 − 移出过的）；
                // 之前这里还是「due == LocalDate.now()」，正文 25 项、面板显示 2 项
                count = tasks.count {
                    !it.done && MyDay.belongs(it, myDayDate, promotedIds, dismissedIds)
                },
                selected = scope is AgendaScope.MyDay,
                dotBrush = BrandGradient,
                onClick = { onSelect(AgendaScope.MyDay) }
            )
            ScopeRow(
                title = "全部",
                subtitle = "全部日程",
                count = tasks.count { !it.done },
                selected = scope is AgendaScope.All,
                dotBrush = SolidColor(MaterialTheme.colorScheme.primary),
                onClick = { onSelect(AgendaScope.All) }
            )
            ScopeRow(
                title = "收件箱",
                subtitle = "未固定的日程",
                count = tasks.count { !it.done && it.listId == null },
                selected = scope is AgendaScope.Inbox,
                dotBrush = SolidColor(MaterialTheme.colorScheme.primary),
                onClick = { onSelect(AgendaScope.Inbox) }
            )
            // D4 入口：在「全部」下面、分隔符上面，独立一项，不混进活动清单。
            ScopeRow(
                title = "回收站",
                subtitle = "保留30天内删除的日程",
                count = trashCount,
                selected = false,
                dotBrush = SolidColor(MaterialTheme.colorScheme.onSurfaceVariant),
                onClick = onOpenTrash
            )

            HorizontalDivider(
                modifier = Modifier.padding(horizontal = Space.l, vertical = Space.xs),
                thickness = 1.dp,
                color = MaterialTheme.colorScheme.outlineVariant
            )

            lists.forEach { list ->
                ScopeRow(
                    title = list.name,
                    subtitle = list.note.ifBlank { null },
                    count = tasks.count { !it.done && it.listId == list.id },
                    selected = scope is AgendaScope.List && scope.listId == list.id,
                    dotBrush = SolidColor(ListPalette.color(list.color)),
                    onEdit = { onEditList(list) },
                    onDelete = { onDeleteList(list) },
                    onClick = { onSelect(AgendaScope.List(list.id)) }
                )
            }

            HorizontalDivider(
                modifier = Modifier.padding(horizontal = Space.l, vertical = Space.xs),
                thickness = 1.dp,
                color = MaterialTheme.colorScheme.outlineVariant
            )

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable(onClick = onCreateList)
                    .padding(horizontal = Space.l, vertical = Space.m),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "＋",
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.primary
                )
                Spacer(Modifier.width(Space.s))
                Text(
                    text = "新建清单",
                    style = MaterialTheme.typography.bodyLarge,
                    color = MaterialTheme.colorScheme.primary
                )
            }
            Text(
                text = "长按清单可编辑",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(start = Space.l, end = Space.l, bottom = Space.s)
            )
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun ScopeRow(
    title: String,
    subtitle: String?,
    count: Int,
    selected: Boolean,
    dotBrush: Brush,
    onEdit: (() -> Unit)? = null,
    onDelete: (() -> Unit)? = null,
    onClick: () -> Unit
) {
    val dark = MaterialTheme.colorScheme.background.luminance() < 0.5f
    val selectedContainer = SelectedTokens.container(
        accent = MaterialTheme.colorScheme.primary,
        surface = MaterialTheme.colorScheme.surface,
        dark = dark
    )
    val selectedContent = SelectedTokens.content(MaterialTheme.colorScheme.primary, selectedContainer)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            // 左右留出间距，选中底色才会是"圆角胶囊"而不是通栏色块
            .padding(horizontal = Space.s, vertical = 1.dp)
            .clip(RoundedCornerShape(14.dp))
            .background(
                if (selected) selectedContainer
                else Color.Transparent
            )
            .combinedClickable(
                onClick = onClick,
                onLongClick = onEdit,
                onLongClickLabel = if (onEdit != null) "编辑清单" else null
            )
            .padding(horizontal = Space.m, vertical = Space.s),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(
            Modifier
                .size(10.dp)
                .clip(CircleShape)
                .background(dotBrush)
        )
        Spacer(Modifier.width(Space.m))
        Column(Modifier.weight(1f)) {
            Text(
                text = title,
                style = MaterialTheme.typography.bodyLarge,
                color = if (selected) selectedContent
                else MaterialTheme.colorScheme.onSurface
            )
            if (subtitle != null) {
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
        Text(
            text = "$count",
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        if (onDelete != null) {
            IconButton(onClick = onDelete, modifier = Modifier.size(36.dp)) {
                Text(
                    text = "×",
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}

/** 渐变概览卡。 */
@Composable
private fun HeroCard(
    myDayDate: LocalDate,
    remaining: Int,
    done: Int,
    statsHook: String,
    onOpenStats: () -> Unit
) {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            // 只保留两行内容：给最小高度而不是固定高度，大字体/窄屏时可以自然长高，不被裁掉。
            .heightIn(min = if (statsHook.isEmpty()) 104.dp else 120.dp)
            .clip(HeroShape)
            .background(BrandGradient)
            .padding(horizontal = Space.xl, vertical = Space.l)
    ) {
        Column(Modifier.align(Alignment.CenterStart)) {
            // 日期交给下方可切换的日期行，这里只放数字，避免同一条信息出现两次
            Text(
                text = "$remaining 项待办",
                style = MaterialTheme.typography.headlineSmall,
                color = Color.White
            )
            if (statsHook.isNotEmpty()) {
                Spacer(Modifier.height(Space.xs))
                // 统计"钩子"：一级就露出关键数字，点它才进统计页（整卡不可点，避免误触）
                Row(
                    modifier = Modifier
                        .clip(RoundedCornerShape(8.dp))
                        .clickable(onClick = onOpenStats)
                        .padding(vertical = 2.dp, horizontal = 2.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = statsHook,
                        style = MaterialTheme.typography.labelSmall,
                        color = Color.White.copy(alpha = 0.9f),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false)
                    )
                    Text(
                        text = " ›",
                        style = MaterialTheme.typography.labelMedium,
                        color = Color.White.copy(alpha = 0.9f)
                    )
                }
            }
        }
        // 环中心恢复 done/total（K11）；没有日程时仍隐藏，避免空态出现一个空环。
        if (HeroProgress.isVisible(done + remaining)) {
            ProgressRing(
                done = done,
                total = done + remaining,
                modifier = Modifier.align(Alignment.CenterEnd)
            )
        }
    }
}

@Composable
private fun ProgressRing(done: Int, total: Int, modifier: Modifier = Modifier) {
    val ratio = HeroProgress.ratio(done, total)
    val density = LocalDensity.current
    val measurer = rememberTextMeasurer()
    val textStyle = MaterialTheme.typography.labelMedium
    val label = HeroProgress.centerLabel(done, total)
    // 大字号时环适度增大，再按真实字体测量把中心数字缩到内径以内（最低 8sp）。
    val ringSize = HeroProgress.ringSizeDp(density.fontScale).dp
    val availableWidth = HeroProgress.availableTextWidthDp(ringSize.value)
    val fontSize = remember(label, textStyle, density.fontScale, density.density, availableWidth) {
        HeroProgress.fittedFontSizeSp(availableWidth) { sp ->
            measurer.measure(
                text = buildAnnotatedString { append(label) },
                style = textStyle.copy(fontSize = sp.sp),
                maxLines = 1,
                softWrap = false
            ).size.width / density.density
        }
    }
    Box(
        modifier = modifier
            .size(ringSize)
            // 图形和数字对读屏是一件事：只暴露一句进度语义，避免读成“画布 + 12 + /13”。
            .clearAndSetSemantics { contentDescription = HeroProgress.description(done, total) },
        contentAlignment = Alignment.Center
    ) {
        Canvas(Modifier.fillMaxSize()) {
            val stroke = HeroProgress.RING_STROKE_DP.dp.toPx()
            val inset = stroke / 2f
            drawArc(
                color = Color.White.copy(alpha = 0.28f),
                startAngle = -90f,
                sweepAngle = 360f,
                useCenter = false,
                topLeft = Offset(inset, inset),
                size = Size(size.width - stroke, size.height - stroke),
                style = Stroke(width = stroke)
            )
            if (ratio > 0f) {
                drawArc(
                    color = Color.White,
                    startAngle = -90f,
                    sweepAngle = 360f * ratio,
                    useCenter = false,
                    topLeft = Offset(inset, inset),
                    size = Size(size.width - stroke, size.height - stroke),
                    style = Stroke(width = stroke, cap = StrokeCap.Round)
                )
            }
        }
        Text(
            text = buildAnnotatedString {
                withStyle(SpanStyle(fontWeight = FontWeight.SemiBold, color = Color.White)) {
                    append(label.substringBefore('/'))
                }
                withStyle(SpanStyle(color = Color.White.copy(alpha = 0.82f))) {
                    append("/${label.substringAfter('/')}")
                }
            },
            style = textStyle.copy(fontSize = fontSize.sp),
            maxLines = 1,
            softWrap = false
        )
    }
}

/**
 * 左滑动作：普通清单里是「加入我的一天」，在我的一天里是「移出」。
 *
 * 2026-12-15 起我的一天里**所有行**都能移出（包括到期/逾期自动进来的）：
 * 移出会记一条持久标记，第二天逾期也不会自己回来，直到用户重新拉进来或改期。
 */
private fun swipeLabel(scope: AgendaScope): String? = when (scope) {
    is AgendaScope.MyDay -> "移出我的一天"
    else -> "加入我的一天"
}

/** 课表里的一节课：左侧色条 + 时间 + 课名，不可勾选。 */
@Composable
private fun CourseRow(occurrence: app.quipo.domain.CourseOccurrence) {
    val accent = ListPalette.color(occurrence.colorIndex)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(18.dp))
            .background(MaterialTheme.colorScheme.surface)
            .padding(horizontal = Space.m, vertical = Space.s),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(
            Modifier
                .width(3.dp)
                .height(30.dp)
                .clip(RoundedCornerShape(2.dp))
                .background(accent)
        )
        Spacer(Modifier.width(Space.m))
        Column(Modifier.weight(1f)) {
            Text(
                text = occurrence.name,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1
            )
            Text(
                text = buildString {
                    append(occurrence.timeText)
                    if (occurrence.room.isNotBlank()) {
                        append(" · ")
                        append("@")
                        append(occurrence.room)
                    }
                    if (occurrence.teacher.isNotBlank()) {
                        append(" · ")
                        append(occurrence.teacher)
                    }
                },
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1
            )
        }
        Text(
            text = occurrence.periodLabel,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}
@Composable
private fun SwipeableTaskRow(
    task: Task,
    accentColor: Color? = null,
    glowStyle: Int = 1,
    /** 行内第二行要不要带日期（我的一天里逾期/补完成的行需要，其它栏位有分组标题）。 */
    showDate: Boolean = false,
    leftLabel: String?,
    onLeftAction: () -> Unit,
    onDelete: () -> Unit,
    onClick: () -> Unit,
    onToggleDone: () -> Unit,
    selectionMode: Boolean = false,
    selected: Boolean = false,
    onLongPress: () -> Unit = {},
    onToggleSelect: () -> Unit = {},
    modifier: Modifier = Modifier
) {
    /*
     * 位移用普通 Float 状态同步更新，回弹交给一个统一的 LaunchedEffect。
     *
     * 之前是每帧 launch { snapTo() }，这些协程会在回弹动画之后才执行完，
     * 把偏移又写回去，于是行会卡在"露出删除"的状态不回去。
     */
    var offsetX by remember { mutableFloatStateOf(0f) }
    var dragging by remember { mutableStateOf(false) }
    val density = LocalDensity.current
    val maxDrag = with(density) { 104.dp.toPx() }
    // 用 onSizeChanged 拿宽度，不再用 BoxWithConstraints：
    // 后者是 SubcomposeLayout，每个列表项都多一次子组合，平板上快速滑动时很容易掉帧
    var rowWidth by remember { mutableIntStateOf(0) }
    // 进入选择态时若正好停在滑开位置，先回正；选择态下左右滑完全禁用
    LaunchedEffect(selectionMode) {
        if (selectionMode) offsetX = 0f
    }

    Box(modifier.onSizeChanged { rowWidth = it.width }) {
        /*
         * 触发阈值必须是"拖得到的距离"：之前直接取 rowWidth * 0.3，宽行（平板/大屏手机）
         * 算出来比最大位移 maxDrag(104dp) 还大 → 松手时永远达不到阈值，左滑「移出」和
         * 右滑「删除」都会滑出标签但松手不生效（只有很窄的屏幕/行才碰巧能用）。
         * 这里把阈值封顶在 maxDrag 的 80%，保证两种动作都一定拖得到。
         * rowWidth 在首帧还没量到时用封顶值兜底，避免阈值 0 导致一碰就触发。
         */
        val threshold = if (rowWidth <= 0) {
            maxDrag * 0.8f
        } else {
            minOf(rowWidth * 0.3f, maxDrag * 0.8f)
        }
        // 左侧没有动作时把最小位移钉在 0：这个方向完全拖不动
        val minOffset = if (leftLabel != null) -maxDrag else 0f

        // 松手后（无论是正常结束还是被取消）都平滑回到 0。
        // 这里只能以 dragging 为 key：如果带上 offsetX，动画每帧都会重启，永远回不到 0。
        LaunchedEffect(dragging) {
            if (!dragging && offsetX != 0f) {
                val anim = Animatable(offsetX)
                anim.animateTo(0f, tween(180)) {
                    offsetX = value
                }
                offsetX = 0f
            }
        }

        // 背景：右侧滑出红色「删除」，左侧滑出紫色「加入/移出」
        if (!selectionMode && offsetX > 1f) {
            Box(
                Modifier
                    .matchParentSize()
                    .clip(RoundedCornerShape(24.dp))
                    .background(MaterialTheme.colorScheme.errorContainer)
                    .padding(start = Space.xl),
                contentAlignment = Alignment.CenterStart
            ) {
                Text(
                    text = "删除",
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.onErrorContainer
                )
            }
        } else if (!selectionMode && offsetX < -1f && leftLabel != null) {
            Box(
                Modifier
                    .matchParentSize()
                    .clip(RoundedCornerShape(24.dp))
                    .background(MaterialTheme.colorScheme.primaryContainer)
                    .padding(end = Space.xl),
                contentAlignment = Alignment.CenterEnd
            ) {
                Text(
                    text = leftLabel,
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.onPrimaryContainer
                )
            }
        }

        Box(
            Modifier
                .offset { IntOffset(offsetX.roundToInt(), 0) }
                // 只认水平手势：竖向列表滚动时手指稍微偏一点，也不会误判成滑动
                .pointerInput(selectionMode, leftLabel, minOffset, threshold) {
                    if (selectionMode) {
                        // 选择态下左右滑禁用：只消费横向拖动，避免被行内 clickable 误判成点击而切换选中
                        detectHorizontalDragGestures { change, _ -> change.consume() }
                    } else {
                        detectHorizontalDragGestures(
                            onDragStart = { dragging = true },
                            onDragEnd = {
                                when {
                                    offsetX > threshold -> onDelete()
                                    offsetX < -threshold && leftLabel != null -> onLeftAction()
                                }
                                dragging = false
                            },
                            onDragCancel = { dragging = false },
                            onHorizontalDrag = { change, dragAmount ->
                                change.consume()
                                offsetX = (offsetX + dragAmount).coerceIn(minOffset, maxDrag)
                            }
                        )
                    }
                }
        ) {
        TaskRow(
            task = task,
            onClick = { if (selectionMode) onToggleSelect() else onClick() },
            onToggleDone = { if (selectionMode) onToggleSelect() else onToggleDone() },
            accentColor = accentColor,
            glowStyle = glowStyle,
            showDate = showDate,
            selectionMode = selectionMode,
            selected = selected,
            onLongClick = if (selectionMode) null else onLongPress
        )
        }
    }
}
