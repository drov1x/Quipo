package app.quipo.desktop

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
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
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.key
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.isCtrlPressed
import androidx.compose.ui.input.pointer.onPointerEvent
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.quipo.core.CourseLike
import app.quipo.core.Merger
import app.quipo.core.TimetableSettings
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import kotlinx.coroutines.delay

/** 视图粒度。 */
enum class TimelineMode(val label: String) {
    THREE("三日"), WEEK("周"), MONTH("月")
}

private val BaseSlotHeight = 4.6.dp
private val GutterWidth = 52.dp

/** 视图页在应用会话内保持的状态；离开视图页再回来不丢（M-U02-02）。 */
object TimelineSession {
    var snapshot: TimelineSessionSnapshot? = null
}

/**
 * 视图内编辑器对“离开视图页”的守卫。
 *
 * Main 的切页入口先看这里：有未保存编辑时只触发视图编辑器的脏确认，不切页；
 * 用户确认放弃/保存后再次切页即可。避免切页直接销毁编辑器丢改动。
 */
object TimelineEditorGuard {
    var active: Boolean = false
    var dirty: Boolean = false
    var requestClose: (() -> Unit)? = null
    /** 编辑器真正关闭（放弃/保存成功）后回调；Main 用它继续挂起的退出动作。 */
    var onClosed: (() -> Unit)? = null
    /** 用户在脏确认里选择继续编辑；Main 用它清掉挂起的动作。 */
    var onCancelled: (() -> Unit)? = null

    /** 编辑器已确认关闭：同步清标记，避免退出流程在 dispose 前重复确认。 */
    fun markClosed() {
        active = false
        dirty = false
        requestClose = null
    }
}

/**
 * 「视图」页：左边是时间轴（周视图 7 列 / 三日视图 3 列），右边是选中那一天的清单。
 * 时间轴的布局算法在 TimelineLayout.kt。
 */
/** 左栏焦点状态：整窗口共享；按压只记候选，松开后按 token/选中代次判定是否收起。 */
object RailFocus {
    var visible by mutableStateOf(false)
    /** 每次网格内明确选中日期递增：延迟的“按下外区收起”据此让位给日期切换。 */
    var selectionGeneration by mutableIntStateOf(0)
    var railRightPx = 0f
    /** 分隔条右边界：这一段是调宽度的把手，不算空白 */
    var splitterRightPx = 0f
    var detailLeftPx = Float.MAX_VALUE
    /** 内容区（时间轴/月历所在的大块）在窗口里的范围，范围外点击才算失焦 */
    var contentTopPx = Float.MAX_VALUE
    var contentBottomPx = 0f
}

/**
 * 把“按下即收”拆成“按下候选 → 松开后再决定”。
 *
 * 根 pointer 的 Initial pass 先于子控件 click：按下时不能直接收起，否则点另一天会
 * visible=true→false→true。这里只记录候选；松开后延迟一帧，若期间日期选中
 * （generation 变化）、指针移动过或窗口已失焦，则放弃收起。
 */
internal class RailPressCollapseState {
    private var nextToken = 0
    private var candidateToken: Int? = null
    private var candidateGeneration = 0
    private var candidatePosition: Offset? = null
    private var pendingToken: Int? = null
    private var pendingGeneration = 0

    fun onPress(
        shouldCollapse: Boolean,
        primaryButton: Boolean,
        selectionGeneration: Int,
        position: Offset
    ) {
        candidateToken = if (shouldCollapse && primaryButton) {
            nextToken++
            candidateGeneration = selectionGeneration
            candidatePosition = position
            nextToken
        } else {
            candidatePosition = null
            null
        }
    }

    /** 只有超过点击抖动阈值才算拖动；1–2px 抖动仍按点击处理。 */
    fun onPointerMoved(position: Offset, slopPx: Float) {
        val start = candidatePosition ?: return
        if ((position - start).getDistance() > slopPx) {
            candidateToken = null
            candidatePosition = null
        }
    }

    /** 松开时返回待判定的 token；没有候选（左栏/详情/右键/拖拽过）则为 null。 */
    fun onRelease(): Int? {
        val token = candidateToken
        candidateToken = null
        candidatePosition = null
        if (token != null) {
            pendingToken = token
            pendingGeneration = candidateGeneration
        }
        return token
    }

    /** 延迟判定：只有仍是同一 token、日期未切换、左栏仍可见时才收起。 */
    fun shouldCollapse(token: Int, selectionGeneration: Int, visible: Boolean): Boolean {
        if (pendingToken != token) return false
        pendingToken = null
        return visible && pendingGeneration == selectionGeneration
    }
}

/**
 * 左栏展开时，这次按下是否应该收起左栏。
 *
 * 坐标全部是窗口 root 坐标（px）：左栏/分隔条在 `splitterRightPx` 左侧，详情从
 * `detailLeftPx` 开始；`detailLeftPx == Float.MAX_VALUE` 表示当前没有详情。
 * 容差 ±1px，只读不改事件。
 */
internal fun railPressShouldCollapse(
    x: Float,
    y: Float,
    railRightPx: Float,
    splitterRightPx: Float,
    detailLeftPx: Float,
    contentTopPx: Float,
    contentBottomPx: Float
): Boolean {
    val hasContentBounds = contentTopPx <= contentBottomPx
    if (hasContentBounds && (y < contentTopPx - 1f || y > contentBottomPx + 1f)) return true
    val inRail = x <= railRightPx + 1f
    val inSplitterHandle = x >= railRightPx - 1f && x <= splitterRightPx + 1f
    val inRailOrSplitter = inRail || inSplitterHandle
    val inDetail = detailLeftPx != Float.MAX_VALUE && x >= detailLeftPx - 1f
    return !(inRailOrSplitter || inDetail)
}

/** 详情实际绘制偏移：与布局放置使用同一个 clamp，供 RailFocus 命中测试使用。 */
internal fun clampedDetailOffset(
    detailX: Float,
    containerWidth: Float,
    detailWidth: Float
): Float = detailX.coerceAtMost(containerWidth - detailWidth).coerceAtLeast(0f)

/** Modal 打开时，根 pointer 不应给底层左栏记“收起”候选。 */
internal fun railPressCandidateAllowed(hasModal: Boolean): Boolean = !hasModal

/** 网格内方向键/选日只更新内容，不收起已展开的左栏。 */
internal fun railVisibleAfterGridMove(currentlyVisible: Boolean): Boolean = currentlyVisible

/** 方向键翻日只在没有文本输入、且没有被 Modal/Popup 占用时生效；左栏 PagePanel 不阻止。 */
internal fun gridKeyNavigationAllowed(textInputFocused: Boolean, overlayTop: OverlayKind?): Boolean =
    !textInputFocused && overlayTop != OverlayKind.Modal && overlayTop != OverlayKind.Popup

@Composable
fun TimelinePage(
    tasks: List<Merger.Entity>,
    store: app.quipo.core.Store,
    lists: List<Merger.Entity>,
    onChanged: () -> Unit,
    newTaskSignal: Int = 0,
    /** 全量 occurrence 与今天（来自 Main 的 App 级状态）；默认值保持旧调用兼容。 */
    occurrences: List<Merger.Entity> = emptyList(),
    today: LocalDate = LocalDate.now(),
    /** 课表课程与设置：时间轴画只读课程块；为空时不画，不影响视图。 */
    courses: List<Merger.Entity> = emptyList(),
    timetableSettings: TimetableSettings? = null,
    /** 任务行勾选/完成统一交给 Main（KEEP 完成 → 必要时弹积压询问）；默认回退到 Store 直接完成。 */
    onToggleDone: ((Merger.Entity) -> Unit)? = null,
    /** 详情「开始专注」：由 Main 选中番茄任务并切到番茄页。 */
    onFocusTask: (Merger.Entity) -> Unit = {},
    /** 视图内操作的提示（拖拽失败等），由 Main 弹 toast。 */
    onToast: (String) -> Unit = {},
    modifier: Modifier = Modifier
) {
    val defaultMode = when (System.getenv("SM_VIEW")) {
        "3d" -> TimelineMode.THREE
        "month" -> TimelineMode.MONTH
        else -> TimelineMode.WEEK
    }
    val restored = remember { restoreTimelineSession(TimelineSession.snapshot, today, defaultMode) }
    var mode by remember { mutableStateOf(restored.mode) }
    var selected by remember { mutableStateOf(restored.selected) }
    // 三日视图的窗口锚点：点日期只换选中，不挪窗口
    var threeCenter by remember { mutableStateOf(restored.threeCenter) }
    // 周视图窗口首日（Q2）：首次进入/点「今天」= 今天−1（今天在第二列）；手动翻周后是自然周周一。
    var weekStart by remember { mutableStateOf(restored.weekStart) }
    // 月视图的月份锚点：翻月只挪它，选中日不动
    var monthAnchor by remember { mutableStateOf(restored.monthAnchor) }
    // 时间轴缩放：Ctrl+滚轮或页头 −/+；块高下限不随 zoom 缩小。
    var zoom by rememberSaveable { mutableStateOf(1f) }
    // 周视图左栏范围：单日（默认）/整周（M-U02-19，Q11 默认补切换）。
    var weekListAll by rememberSaveable { mutableStateOf(false) }
    val occInfoMap = remember(occurrences, today) { TaskRepeatUi.occurrenceInfoMap(occurrences, today) }
    // 跨天（App 级 today 变化）时把视图锚点推进到今天，避免仍停留在旧的自然日。
    var lastToday by remember { mutableStateOf(restored.today) }
    LaunchedEffect(mode, selected, threeCenter, weekStart, monthAnchor, today) {
        TimelineSession.snapshot = TimelineSessionSnapshot(
            mode = mode,
            selected = selected,
            threeCenter = threeCenter,
            weekStart = weekStart,
            monthAnchor = monthAnchor,
            today = today
        )
    }
    LaunchedEffect(today) {
        if (lastToday != today) {
            // 与 Android 一致：跨天无条件重置到今天，并重置周窗口（今天第二列）。
            val next = ViewAnchors(selected, weekStart, monthAnchor).onNewDay(today)
            selected = next.selected
            weekStart = next.weekStart
            monthAnchor = next.monthAnchor
            threeCenter = today
        }
        lastToday = today
    }
    val toggleTask: (Merger.Entity) -> Unit = onToggleDone ?: { task ->
        store.toggleDone(task, backlogAction = app.quipo.core.RepeatBacklogAction.KEEP)
        onChanged()
    }
    var editorTask by remember { mutableStateOf<Merger.Entity?>(null) }
    var editorOpen by remember { mutableStateOf(false) }
    // TaskEditorPanel 的脏状态：所有关闭入口据此决定是否先确认（B1 同一套）。
    var editorDirty by remember { mutableStateOf(false) }
    // 编辑器放弃/保存后要执行的后续动作（新建、点日期、打开详情/溢出）。
    // 确认框是模态的，一次只保留一个动作；取消则丢弃。
    val pendingEditorAction = remember { DeferredAction() }
    // 月卡/时间块默认打开只读详情；详情内再点编辑才进编辑器（K17）。
    var detailTask by remember { mutableStateOf<Merger.Entity?>(null) }
    // 时间轴簇溢出：这一段任务 + 当天其余安排。
    var overflowRequest by remember { mutableStateOf<OverflowRequest?>(null) }
    // 月历空白处新建时预填的日期
    var pendingNewDate by remember { mutableStateOf<LocalDate?>(null) }

    /** 执行一次挂起的编辑器后续动作（放弃或保存成功后才调用）。 */
    fun finishPendingEditorAction() {
        pendingEditorAction.runOnce()
    }

    /**
     * 关闭编辑器统一入口：有未保存改动时交给 TaskEditorPanel 注册的脏确认，
     * 确认放弃/保存成功后才真正关闭；无改动即时关闭。
     */
    fun requestCloseEditor() {
        when (editorCloseAction(editorOpen, editorDirty)) {
            EditorCloseAction.NONE -> Unit
            EditorCloseAction.CLOSE -> {
                editorOpen = false
                editorDirty = false
                pendingNewDate = null
                TimelineEditorGuard.markClosed()
                TimelineEditorGuard.onClosed?.invoke()
                finishPendingEditorAction()
            }
            EditorCloseAction.CONFIRM -> {
                val handler = EditorCloseRequest.handler
                if (handler != null) {
                    handler()
                } else {
                    // 兜底：没有注册处理器时也不静默丢改动，保持编辑器打开。
                    return
                }
            }
        }
    }

    /** 需要替换编辑器内容时：先走脏确认，确认后再执行，取消则不执行。 */
    fun runAfterEditorClosed(action: () -> Unit) {
        if (!editorOpen) {
            action()
            return
        }
        pendingEditorAction.set(action)
        requestCloseEditor()
    }
    // 拖动中的比例只被 measure 阶段读取，不参与重组
    val splitState = remember { androidx.compose.runtime.mutableFloatStateOf(0.2f) }
    var fromRail by remember { mutableStateOf(false) }
    // 左栏默认收起，点了某一天才出现
    // 左栏焦点状态提到文件级，方便在整个窗口范围内判断"点到了左栏以外"
    val railVisible = RailFocus.visible
    OverlayLayerEffect(
        key = "timeline-rail",
        kind = OverlayKind.PagePanel,
        active = railVisible,
        label = "TimelineRail",
        blurPolicy = BlurPolicy.DISMISS
    ) { RailFocus.visible = false }
    OverlayLayerEffect(
        key = "timeline-detail",
        kind = OverlayKind.PagePanel,
        active = editorOpen || detailTask != null || overflowRequest != null,
        label = "TimelineDetail",
        // 编辑器可能有草稿；只读详情/溢出列表可在失焦时关闭。
        blurPolicy = if (editorOpen) BlurPolicy.KEEP else BlurPolicy.DISMISS
    ) {
        // Esc 逐层：编辑器有未保存改动时先走 B1 的统一脏确认，不能直接丢。
        if (editorOpen) {
            requestCloseEditor()
        } else {
            detailTask = null
            overflowRequest = null
            pendingNewDate = null
        }
    }
    val railFactor by androidx.compose.animation.core.animateFloatAsState(
        targetValue = if (RailFocus.visible) 1f else 0f,
        animationSpec = androidx.compose.animation.core.tween(240),
        label = "railFactor"
    )
    // 0..1：详情展开进度，栏宽和详情宽都按它插值，打开/关闭都有动画
    val detailOpen = detailTask != null || overflowRequest != null
    val editProgress by androidx.compose.animation.core.animateFloatAsState(
        targetValue = if (!editorOpen) 0f else 1f,
        animationSpec = androidx.compose.animation.core.tween(240),
        label = "editProgress"
    )
    var lastTask by remember { mutableStateOf<Merger.Entity?>(null) }
    val editSettled = editProgress <= 0.01f
    LaunchedEffect(editorOpen, editSettled) {
        // 退出动画期间继续组合最后内容，动画结束后才丢弃，避免闪出空“新建”面板。
        if (!editorOpen && editSettled) lastTask = null
    }
    // 点日期：选中并展开左栏；已展开时直接切到新日期内容，不先收起。
    // 焦点语义：左栏（以及它调用的详情）有焦点时才显示；
    // 只有网格外的非交互空白/页外区域才收起，网格选日与方向键保持左栏。
    val onDayTap: (LocalDate) -> Unit = { day ->
        // 先标记“本次是网格选日”，再进入可能挂起的脏确认：
        // 确认框/取消期间，延迟的按下收起判定必须让位。
        RailFocus.selectionGeneration++
        // 编辑中切换日期先走脏确认；确认放弃/保存后自动执行本次点日期。
        runAfterEditorClosed {
            selected = day
            // 月视图：选中相邻月的日期时，网格/标题一起跟着走，避免标题与实际网格错月。
            if (mode == TimelineMode.MONTH) monthAnchor = monthAnchorOf(day)
            pendingNewDate = null
            // 点某一天 = 回到「视图 + 左栏」；已经打开的详情要关掉，否则会卡在状态 3
            detailTask = null
            overflowRequest = null
            fromRail = false
            RailFocus.visible = true
        }
    }
    // 打开只读详情/溢出前也先处理编辑器未保存改动，避免“打开别的详情”丢输入。
    fun openDetail(task: Merger.Entity, fromList: Boolean) {
        runAfterEditorClosed {
            fromRail = fromList
            if (!fromList) RailFocus.visible = false
            pendingNewDate = null
            editorTask = null
            overflowRequest = null
            detailTask = task
        }
    }
    fun openOverflow(request: OverflowRequest) {
        runAfterEditorClosed {
            detailTask = null
            editorTask = null
            editorOpen = false
            overflowRequest = request
        }
    }
    LaunchedEffect(editorTask) { if (editorTask != null) lastTask = editorTask }
    // 详情打开时数据刷新（完成/编辑保存）后同步最新实体，避免显示旧状态。
    LaunchedEffect(tasks, detailTask?.id) {
        val id = detailTask?.id ?: return@LaunchedEffect
        tasks.firstOrNull { it.id == id }?.let { if (it != detailTask) detailTask = it }
    }
    // Main 的切页入口在视图编辑器有未保存改动时先触发这里，不直接销毁页面。
    DisposableEffect(editorOpen, editorDirty) {
        TimelineEditorGuard.active = editorOpen
        TimelineEditorGuard.dirty = editorDirty
        TimelineEditorGuard.requestClose = if (editorOpen) ({ requestCloseEditor() }) else null
        onDispose {
            TimelineEditorGuard.active = false
            TimelineEditorGuard.dirty = false
            TimelineEditorGuard.requestClose = null
        }
    }
    // 从右下角 + 号请求新建日程：在当前页右侧挤出编辑器，不切页
    LaunchedEffect(newTaskSignal) {
        if (newTaskSignal > 0) {
            // 有未保存改动先确认；确认后自动打开新建，取消则保持编辑。
            runAfterEditorClosed {
                editorTask = null
                editorOpen = true
                editorDirty = false
                fromRail = false
                RailFocus.visible = false
                // 新建默认预填当前选中日，而不是永远为 null。
                pendingNewDate = selected
            }
        }
    }

    val listColors = remember(lists) {
        lists.associate { it.id to Palette.color(((it.data["color"] as? Number)?.toInt() ?: 0)) }
    }

    var nowMinute by remember {
        mutableIntStateOf(LocalTime.now().let { it.hour * 60 + it.minute })
    }
    LaunchedEffect(Unit) {
        while (true) {
            delay(30_000)
            nowMinute = LocalTime.now().let { it.hour * 60 + it.minute }
        }
    }

    val days = remember(mode, selected, threeCenter, weekStart, monthAnchor) {
        when (mode) {
            TimelineMode.WEEK -> weekDays(weekStart)
            TimelineMode.THREE -> (-1L..1L).map { threeCenter.plusDays(it) }
            TimelineMode.MONTH -> (0L..0L).map { monthAnchor }
        }
    }
    // 选中高亮只在左栏/详情确实有焦点时绘制；左栏收起后只保留“今天”提示。
    val showRailSelection = RailFocus.visible || (editorOpen && editorTask != null) ||
        detailTask != null || overflowRequest != null
    // 归日只认 dueAt：跨天次日剩余段不在这里重复出现。
    val tasksByDay = remember(tasks, days) { tasksByDueDay(tasks) }
    val courseLikes = remember(courses) { courses.map { it.toCourseLike() } }
    // 子任务操作只改 subtask 实体、父任务与 tasks 结构可能不变：用显式修订号失效，
    // 不能只以 tasks 作 remember key（否则新增/勾选/删除后列表陈旧、旧行还能再点）。
    var subtaskRevision by remember(detailTask?.id) { mutableIntStateOf(0) }
    val detailSubtasks = remember(detailTask?.id, tasks, subtaskRevision) {
        detailTask?.let { store.subtasksOf(it.id) }.orEmpty()
    }
    // 方向键翻日/翻周：只在没有文本输入、没有更高浮层时生效（M-U02-16）。
    fun moveSelection(deltaDays: Long) {
        selected = selected.plusDays(deltaDays)
        when (mode) {
            TimelineMode.MONTH -> monthAnchor = monthAnchorOf(selected)
            TimelineMode.THREE -> threeCenter = selected
            TimelineMode.WEEK -> if (selected !in days) weekStart = selected.minusDays(1)
        }
        // 焦点仍在网格内：左栏保持展开并直接显示新选中日；同时作废待判的按下收起。
        RailFocus.selectionGeneration++
        RailFocus.visible = railVisibleAfterGridMove(RailFocus.visible)
    }

    Column(
        modifier.fillMaxSize().onPreviewKeyEvent { event ->
            if (event.type != KeyEventType.KeyDown ||
                !gridKeyNavigationAllowed(TextInputFocus.active, OverlayStack.topKind())
            ) {
                return@onPreviewKeyEvent false
            }
            when (event.key) {
                Key.DirectionLeft -> { moveSelection(-1); true }
                Key.DirectionRight -> { moveSelection(1); true }
                Key.DirectionUp -> { moveSelection(if (mode == TimelineMode.MONTH) -7 else -1); true }
                Key.DirectionDown -> { moveSelection(if (mode == TimelineMode.MONTH) 7 else 1); true }
                else -> false
            }
        }
    ) {
        PageHeader(title = viewRangeTitle(mode, days, monthAnchor), subtitle = "视图") {
            StepChip("今天") {
                val next = ViewAnchors(selected, weekStart, monthAnchor).onToday(today)
                selected = next.selected
                weekStart = next.weekStart
                monthAnchor = next.monthAnchor
                threeCenter = selected
            }
            Spacer(Modifier.width(6.dp))
            StepChip("‹") {
                when (mode) {
                    TimelineMode.WEEK -> {
                        // 与 Android 一致：只改周窗口，不改选中日。
                        val next = ViewAnchors(selected, weekStart, monthAnchor).onWeekPage(forward = false)
                        selected = next.selected
                        weekStart = next.weekStart
                        monthAnchor = next.monthAnchor
                    }
                    TimelineMode.THREE -> {
                        threeCenter = threeCenter.minusDays(1)
                        if (selected.isBefore(threeCenter.minusDays(1))) selected = threeCenter.minusDays(1)
                    }
                    else -> {
                        val page = monthPageAfter(monthAnchor, selected, -1)
                        monthAnchor = page.anchor
                        selected = page.selected
                    }
                }
            }
            Spacer(Modifier.width(4.dp))
            StepChip("›") {
                when (mode) {
                    TimelineMode.WEEK -> {
                        val next = ViewAnchors(selected, weekStart, monthAnchor).onWeekPage(forward = true)
                        selected = next.selected
                        weekStart = next.weekStart
                        monthAnchor = next.monthAnchor
                    }
                    TimelineMode.THREE -> {
                        threeCenter = threeCenter.plusDays(1)
                        if (selected.isAfter(threeCenter.plusDays(1))) selected = threeCenter.plusDays(1)
                    }
                    else -> {
                        val page = monthPageAfter(monthAnchor, selected, 1)
                        monthAnchor = page.anchor
                        selected = page.selected
                    }
                }
            }
            Spacer(Modifier.width(14.dp))
            QSegmented(
                options = TimelineMode.entries,
                selected = mode,
                label = { it.label },
                onSelect = { m ->
                    if (m != mode) {
                        if (editorOpen) {
                            // 切模式前先处理未保存改动；确认后再切。
                            requestCloseEditor()
                        } else {
                        // 与 Android 一致：进入周视图回到“今天第二列”；月锚点跟到选中日。
                        val next = ViewAnchors(selected, weekStart, monthAnchor).onSwitchMode(m, today)
                        selected = next.selected
                        weekStart = next.weekStart
                        // 周/三日 ↔ 月往返：月锚跟随选中日（Android pageAfter 口径）。
                        monthAnchor = monthAnchorOf(selected)
                        if (m == TimelineMode.THREE) threeCenter = selected
                        // 切模式 = 回到纯视图：同一帧清掉左栏/详情/fromRail，
                        // 并关闭属于旧上下文的弹出层；selected 与各锚点保留上面的既有计算。
                        // lastTask 保留到 240ms 退出动画结束，避免闪出空“新建”面板。
                        RailFocus.visible = false
                        editorOpen = false
                        detailTask = null
                        overflowRequest = null
                        fromRail = false
                        pendingNewDate = null
                        OverlayStack.dismissPopups()
                        mode = m
                        }
                    }
                }
            )
            Spacer(Modifier.width(10.dp))
            StepChip("−") { zoom = (zoom / 1.15f).coerceIn(TIMELINE_MIN_ZOOM, TIMELINE_MAX_ZOOM) }
            Spacer(Modifier.width(4.dp))
            StepChip("+") { zoom = (zoom * 1.15f).coerceIn(TIMELINE_MIN_ZOOM, TIMELINE_MAX_ZOOM) }
        }

        Box(
            Modifier.weight(1f).fillMaxWidth().padding(start = 22.dp, end = 22.dp, top = 4.dp, bottom = 10.dp)
                .onGloballyPositioned { coords ->
                    val b = coords.boundsInRoot()
                    RailFocus.contentTopPx = b.top
                    RailFocus.contentBottomPx = b.bottom
                }
        ) {

            BoxWithConstraints(Modifier.fillMaxSize()) {
                val totalPx = constraints.maxWidth.toFloat().coerceAtLeast(1f)
            val gapPx = with(androidx.compose.ui.platform.LocalDensity.current) { 12.dp.toPx() }
            Layout(
                content = {
                    // 0 左栏
                    Box(Modifier.fillMaxHeight()) {
                        ItemsPanel(
                            title = if (mode == TimelineMode.WEEK && weekListAll) {
                                "本周事项"
                            } else {
                                "${selected.monthValue}月${selected.dayOfMonth}日 ${weekdayName(selected)}" +
                                    if (selected == today) " · 今天" else ""
                            },
                            tasks = if (mode == TimelineMode.WEEK && weekListAll) {
                                days.flatMap { tasksByDay[it].orEmpty() }.distinctBy { it.id }
                            } else {
                                tasksByDay[selected].orEmpty()
                            },
                            store = store,
                            // 列表行也先打开只读详情（K17）；详情内再编辑。
                            onOpen = { openDetail(it, fromList = true) },
                            onChanged = onChanged,
                            today = today,
                            occInfoMap = occInfoMap,
                            onToggleDone = toggleTask,
                            rangeToggle = if (mode == TimelineMode.WEEK) {
                                (if (weekListAll) "单日" else "整周") to { weekListAll = !weekListAll }
                            } else null,
                            emptyText = if (mode == TimelineMode.WEEK && weekListAll) {
                                "本周还没有安排"
                            } else {
                                "这天还没有安排"
                            },
                            bordered = !editorOpen,
                            modifier = Modifier.fillMaxSize()
                        )
                    }
                    // 1 分隔条
                    Box(
                        Modifier.fillMaxHeight().pointerInput(Unit) {
                            detectHorizontalDragGestures { change, drag ->
                                change.consume()
                                val minSplit = (150.dp.toPx() / totalPx).coerceIn(0.12f, 0.40f)
                                splitState.floatValue = (splitState.floatValue + drag / totalPx)
                                    .coerceIn(minSplit, 0.40f)
                            }
                        },
                        contentAlignment = Alignment.Center
                    ) {
                        Box(Modifier.width(1.dp).height(120.dp).background(Ink.outline))
                    }
                    // 2 主视图
                    Box(Modifier.fillMaxHeight()) {
                        if (mode == TimelineMode.MONTH) {
                            MonthGrid(
                                // 以实际展示的网格月份为准（标题/导航也用 monthAnchor）。
                                month = monthAnchor,
                                tasksByDay = tasksByDay,
                                listColors = listColors,
                                selected = selected,
                                today = today,
                                occInfoMap = occInfoMap,
                                onSelect = onDayTap,
                                // 点日程默认打开只读详情（K17）；编辑从详情里再进。
                                onOpen = { openDetail(it, fromList = false) },
                                showSelection = showRailSelection,
                                onOpenOverflow = { day -> openOverflow(OverflowRequest(day, null, null)) },
                                modifier = Modifier.fillMaxSize()
                            )
                        } else {
                            WeekGrid(
                                days = days,
                                tasks = tasks,
                                today = today,
                                occInfoMap = occInfoMap,
                                tasksByDay = tasksByDay,
                                listColors = listColors,
                                courses = courseLikes,
                                timetableSettings = timetableSettings,
                                zoom = zoom,
                                onZoom = { zoom = it },
                                onBlank = {
                                    RailFocus.visible = false
                                    // 点时间轴空白 = 失焦：收起只读详情/溢出；编辑器有未保存内容不自动关。
                                    if (!editorOpen) {
                                        detailTask = null
                                        overflowRequest = null
                                    }
                                },
                                onMoveTime = { task, newMinute ->
                                    val dueMs = (task.data["dueAt"] as? Number)?.toLong()
                                    if (dueMs != null) {
                                        // Q5：只在 dueAt 当天内挪时刻；startAt 只表示当天开始时刻。
                                        val moved = movedTaskTimes(
                                            dueAtMs = dueMs,
                                            startAtMs = (task.data["startAt"] as? Number)?.toLong(),
                                            endAtMs = (task.data["endAt"] as? Number)?.toLong(),
                                            newMinute = newMinute
                                        )
                                        try {
                                            // 与编辑器/右键改期同一 Store 入口：重复期、撞期、停止重复规则都在这里校验。
                                            store.updateTask(
                                                task,
                                                task.data["title"]?.toString() ?: "",
                                                task.data["notes"]?.toString() ?: "",
                                                moved.dueAt,
                                                isImportant(task),
                                                isUrgent(task),
                                                task.data["listUuid"] as? String,
                                                task.data["listName"]?.toString() ?: "默认",
                                                (task.data["reminderMinutes"] as? Number)?.toInt() ?: 10,
                                                startAt = moved.startAt,
                                                endAt = moved.endAt,
                                                undoLabel = "移动日程时间"
                                            )
                                            onChanged()
                                        } catch (e: IllegalArgumentException) {
                                            // Store 事务已回滚：提示原因，不写入非法数据、不让异常冒出。
                                            onToast("移动失败：${e.message ?: "时间不合法"}")
                                        } catch (e: IllegalStateException) {
                                            onToast("移动失败：${e.message ?: "请稍后再试"}")
                                        }
                                    }
                                },
                                selected = selected,
                                showSelection = showRailSelection,
                                nowMinute = nowMinute,
                                onSelect = onDayTap,
                                onOpen = { openDetail(it, fromList = false) },
                                onOpenOverflow = { day, startMinute, endMinute ->
                                    openOverflow(OverflowRequest(day, startMinute, endMinute))
                                },
                                modifier = Modifier.fillMaxSize()
                            )
                        }
                    }
                    // 3 详情：关闭时保留到动画结束，避免「啪」一下消失
                    val shown = if (editorOpen) editorTask else lastTask
                    if (detailOpen || editorOpen || editProgress > 0.01f) {
                        val panelKey = when {
                            overflowRequest != null -> "overflow-${overflowRequest?.day}"
                            detailTask != null -> "detail-${detailTask?.id}"
                            else -> shown?.id ?: "new"
                        }
                        key(panelKey) {
                            Box(
                                Modifier.fillMaxHeight()
                                    .clip(RoundedCornerShape(22.dp))
                                    .background(Ink.surface)
                                    .border(1.dp, Ink.outline, RoundedCornerShape(22.dp))
                            ) {
                                when {
                                    overflowRequest != null -> TimelineOverflowPanel(
                                        request = overflowRequest!!,
                                        tasks = tasksByDay[overflowRequest!!.day].orEmpty(),
                                        today = today,
                                        onClose = { overflowRequest = null },
                                        onOpenTask = { task -> openDetail(task, fromList = false) }
                                    )
                                    detailTask != null -> {
                                        val t = detailTask!!
                                        TaskDetailPanel(
                                            store = store,
                                            task = t,
                                            subtasks = detailSubtasks,
                                            info = occInfoMap[t.id] ?: TaskRepeatUi.OccurrenceInfo.EMPTY,
                                            today = today,
                                            // 视图页没有番茄贡献数据：隐藏该行，不冒充 0。
                                            pomodoroCount = null,
                                            onClose = { detailTask = null },
                                            onEdit = {
                                                editorTask = t
                                                detailTask = null
                                                editorOpen = true
                                                editorDirty = false
                                                fromRail = false
                                            },
                                            onToggle = { toggleTask(t) },
                                            onDelete = {
                                                // 与日程页删除同一 Store 路径，保留批量撤销。
                                                store.batchUndo("删除日程") {
                                                    store.deleteEntity("task", t.id)
                                                }
                                                detailTask = null
                                                onChanged()
                                            },
                                            onStopRepeat = { skipped ->
                                                onToast(TaskRepeatUi.stopRepeatToast(skipped))
                                                onChanged()
                                            },
                                            onAddSubtask = { title ->
                                                store.addSubtask(t.id, title)
                                                subtaskRevision++
                                                onChanged()
                                            },
                                            onToggleSubtask = { sub ->
                                                store.toggleSubtask(sub)
                                                subtaskRevision++
                                                onChanged()
                                            },
                                            onDeleteSubtask = { sub ->
                                                store.deleteEntity("subtask", sub.id)
                                                subtaskRevision++
                                                onChanged()
                                            },
                                            onFocus = { onFocusTask(t) }
                                        )
                                    }
                                    else -> TaskEditorPanel(
                                        store = store,
                                        existing = shown,
                                        lists = lists,
                                        initialDate = if (editorTask == null) pendingNewDate else null,
                                        onClose = {
                                            editorOpen = false
                                            editorDirty = false
                                            pendingNewDate = null
                                            TimelineEditorGuard.markClosed()
                                            TimelineEditorGuard.onClosed?.invoke()
                                            finishPendingEditorAction()
                                        },
                                        onSaved = {
                                            onChanged()
                                            editorOpen = false
                                            editorDirty = false
                                            pendingNewDate = null
                                            TimelineEditorGuard.markClosed()
                                            TimelineEditorGuard.onClosed?.invoke()
                                            finishPendingEditorAction()
                                        },
                                        occurrences = occurrences,
                                        today = today,
                                        onDirtyChange = { editorDirty = it },
                                        onDiscardCancelled = {
                                            pendingEditorAction.clear()
                                            TimelineEditorGuard.onCancelled?.invoke()
                                        }
                                    )
                                }
                            }
                        }
                    }
                },
                modifier = Modifier.fillMaxSize()
            ) { measurables, constraints ->
                val w = constraints.maxWidth.toFloat()
                val h = constraints.maxHeight
                val editingNow = detailOpen || editorOpen || editProgress > 0.01f
                val panelProgress = if (detailOpen) 1f else editProgress
                // 详情打开时左栏和详情之间只需要一个间隔，别再留出空档
                val gapCount = (if (RailFocus.visible && railFactor > 0.01f && !editorOpen) 1 else 0) +
                    (if (editingNow) 1 else 0)
                val avail = (w - gapPx * gapCount).coerceAtLeast(1f)
                val splitNow = splitState.floatValue
                val baseRail = when {
                    detailOpen && fromRail -> splitNow
                    detailOpen -> 0f
                    editorOpen && fromRail -> splitNow + (0.382f - splitNow) * editProgress
                    editorOpen -> splitNow * (1f - editProgress)
                    else -> splitNow
                }
                val railW = avail * baseRail * railFactor
                val detailFrac = when {
                    !editingNow -> 0f
                    detailOpen -> 0.382f
                    fromRail -> 0.618f
                    else -> 0.382f
                }
                val detailW = avail * detailFrac * panelProgress
                val timelineW = (avail - railW - detailW).coerceAtLeast(1f)

                val railPlaceable = if (railW > 2f) measurables[0].measure(Constraints.fixed(railW.toInt().coerceAtLeast(1), h)) else null
                val splitterPlaceable =
                    if (railW > 2f && !editorOpen && (!detailOpen || fromRail)) {
                        measurables[1].measure(Constraints.fixed(gapPx.toInt(), h))
                    } else {
                        null
                    }
                val timelinePlaceable = measurables[2].measure(Constraints.fixed(timelineW.toInt().coerceAtLeast(1), h))
                val detailPlaceable = if (detailW > 2f) measurables[3].measure(Constraints.fixed(detailW.toInt().coerceAtLeast(1), h)) else null

                val railEnd = if (railPlaceable != null) railW else 0f

                val timelineX = railEnd + (if (splitterPlaceable != null) gapPx else 0f)
                val detailX = timelineX + timelineW + (if (detailPlaceable != null) gapPx else 0f)
                val detailOffset = clampedDetailOffset(detailX, w.toFloat(), detailW)
                val padPx = 22.dp.roundToPx().toFloat()
                RailFocus.railRightPx = padPx + railEnd
                RailFocus.splitterRightPx = padPx + railEnd + (if (splitterPlaceable != null) gapPx else 0f)
                RailFocus.detailLeftPx =
                    if (detailPlaceable != null) padPx + detailOffset else Float.MAX_VALUE

                layout(constraints.maxWidth, h) {
                    railPlaceable?.placeRelative(0, 0)
                    splitterPlaceable?.placeRelative(railEnd.toInt(), 0)
                    timelinePlaceable.placeRelative(timelineX.toInt(), 0)
                    detailPlaceable?.placeRelative(detailOffset.toInt(), 0)
                }
            }
        }
    }
}
}

@Composable
private fun StepChip(text: String, onClick: () -> Unit) {
    Box(
        Modifier.size(30.dp).clip(CircleShape)
            .background(Ink.surface)
            .border(1.dp, Ink.outline, CircleShape)
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center
    ) {
        Text(text, style = AppType.meta, color = Ink.muted)
    }
}

/** 可点元素的键盘焦点环：Tab 到达时可见（B0 的 focusRing token）。 */
@Composable
private fun Modifier.timelineFocusRing(radius: Dp): Modifier {
    var focused by remember { mutableStateOf(false) }
    return this.onFocusChanged { focused = it.isFocused }
        .focusRing(focused, MaterialTheme.colorScheme.primary, radius)
}

// ---------------- 网格 ----------------

@OptIn(ExperimentalComposeUiApi::class)
@Composable
private fun WeekGrid(
    days: List<LocalDate>,
    tasks: List<Merger.Entity>,
    today: LocalDate,
    occInfoMap: Map<String, TaskRepeatUi.OccurrenceInfo>,
    tasksByDay: Map<LocalDate, List<Merger.Entity>>,
    listColors: Map<String, Color>,
    courses: List<CourseLike>,
    timetableSettings: TimetableSettings?,
    /** 时间轴缩放：1f = 基准密度；块高下限不随 zoom 缩小。 */
    zoom: Float,
    onZoom: (Float) -> Unit,
    onBlank: () -> Unit,
    onMoveTime: (Merger.Entity, Int) -> Unit,
    selected: LocalDate,
    showSelection: Boolean = true,
    nowMinute: Int,
    onSelect: (LocalDate) -> Unit,
    onOpen: (Merger.Entity) -> Unit,
    onOpenOverflow: (LocalDate, Int, Int) -> Unit,
    modifier: Modifier = Modifier
) {
    val density = LocalDensity.current
    val primary = MaterialTheme.colorScheme.primary
    // Q4：最小可读块高按当前字号/系统字体缩放测量，与 slotHeight（时间轴缩放）无关。
    val minBlockHeight = minReadableBlockHeight(density.fontScale)
    val slotHeight = BaseSlotHeight * zoom
    val axisHeight = slotHeight * TOTAL_SLOTS
    val detailed = days.size <= 3
    val coursesByDay = remember(courses, timetableSettings, days) {
        if (timetableSettings == null) emptyMap()
        else days.associateWith { courseBlocksForDay(courses, timetableSettings, it) }
    }

    Box(
        modifier.clip(RoundedCornerShape(22.dp))
            .background(Ink.surface)
            .border(1.dp, Ink.outline, RoundedCornerShape(22.dp))
            // Ctrl+滚轮缩放：块高下限不随 zoom 缩小；普通滚轮仍滚动。
            .onPointerEvent(PointerEventType.Scroll, PointerEventPass.Initial) { event ->
                if (event.keyboardModifiers.isCtrlPressed) {
                    val delta = event.changes.firstOrNull()?.scrollDelta?.y ?: 0f
                    if (delta != 0f) {
                        event.changes.forEach { it.consume() }
                        val factor = if (delta < 0f) 1.12f else 1f / 1.12f
                        onZoom((zoom * factor).coerceIn(TIMELINE_MIN_ZOOM, TIMELINE_MAX_ZOOM))
                    }
                }
            }
    ) {
        Column(Modifier.fillMaxSize().padding(horizontal = 10.dp)) {
            // 表头（吸顶）
            // 必须有界高度：DayHeader 用 fillMaxHeight，heightIn 会撑满整列、时间轴变 0 高（K24）。
            Row(Modifier.fillMaxWidth().height(weekHeaderHeight(density.fontScale)).padding(top = 8.dp)) {
                Spacer(Modifier.width(GutterWidth))
                days.forEach { day ->
                    val dayTasks = tasksByDay[day].orEmpty()
                    DayHeader(
                        day = day,
                        selected = day == selected && showSelection,
                        today = day == today,
                        count = dayTasks.count { !isDone(it) },
                        dotColor = highestPendingQuadrant(dayTasks)
                            ?.let { QuadrantTokens.byIndex(it, isLightTheme).accent },
                        onClick = { onSelect(day) },
                        modifier = Modifier.weight(1f).fillMaxHeight().padding(horizontal = 2.dp)
                    )
                }
            }
            Box(Modifier.fillMaxWidth().height(1.dp).background(Ink.outline.copy(alpha = 0.7f)))

            Box(Modifier.weight(1f).fillMaxWidth()) {
                BoxWithConstraints(Modifier.fillMaxSize()) {
                // 首帧就带初始滚动位置：先算视口再创建 ScrollState，去掉 delay(200)+scrollTo 的“抽一下”。
                val viewportPx = constraints.maxHeight
                val baseSlotPx = with(density) { BaseSlotHeight.toPx() }
                val scroll = rememberScrollState(
                    initial = initialTimelineScrollPx(zoom, baseSlotPx, viewportPx, nowMinute)
                )
                // 缩放后保持视口中心大致不动，避免改变 slotHeight 时视野突然跳走。
                var lastZoom by remember { mutableStateOf(zoom) }
                LaunchedEffect(zoom, scroll.maxValue) {
                    if (zoom != lastZoom && lastZoom > 0f) {
                        scroll.scrollTo(
                            zoomAnchoredScroll(scroll.value, viewportPx, lastZoom, zoom, scroll.maxValue)
                        )
                    }
                    lastZoom = zoom
                }
                Box(Modifier.fillMaxSize().verticalScroll(scroll)) {
                BoxWithConstraints(Modifier.fillMaxWidth().height(axisHeight)) {
                    val colWidth = (maxWidth - GutterWidth) / days.size

                    Canvas(Modifier.fillMaxSize()) {
                        val hourPx = (slotHeight * (60 / SLOT_MINUTES)).toPx()
                        val startX = GutterWidth.toPx()
                        // 今天那一列的淡底
                        days.indexOf(today).takeIf { it >= 0 }?.let { index ->
                            val x = startX + colWidth.toPx() * index
                            drawRect(
                                primary.copy(alpha = 0.045f),
                                topLeft = Offset(x, 0f),
                                size = androidx.compose.ui.geometry.Size(colWidth.toPx(), size.height)
                            )
                        }
                        var y = 0f
                        while (y <= size.height) {
                            drawLine(
                                Ink.outline.copy(alpha = 0.55f),
                                Offset(startX, y), Offset(size.width, y), 1f
                            )
                            y += hourPx
                        }
                        // 列分隔线
                        days.indices.drop(1).forEach { index ->
                            val x = startX + colWidth.toPx() * index
                            drawLine(Ink.outline.copy(alpha = 0.5f), Offset(x, 0f), Offset(x, size.height), 1f)
                        }
                    }

                    Row(Modifier.fillMaxSize()) {
                        HourGutter(slotHeight)
                        days.forEach { day ->
                            DayColumn(
                                day = day,
                                tasks = tasksByDay[day].orEmpty(),
                                previousDayTasks = tasksByDay[day.minusDays(1)].orEmpty(),
                                courseBlocks = coursesByDay[day].orEmpty(),
                                detailed = detailed,
                                today = today,
                                occInfoMap = occInfoMap,
                                listColors = listColors,
                                onBlank = onBlank,
                                onMoveTime = onMoveTime,
                                columnWidth = colWidth,
                                slotHeight = slotHeight,
                                minBlockHeight = minBlockHeight,
                                nowMinute = nowMinute,
                                onOpen = onOpen,
                                onOpenOverflow = onOpenOverflow,
                                modifier = Modifier.width(colWidth).fillMaxHeight()
                            )
                        }
                    }
                    // 现在时刻：单独一层画在事件块之上，贯穿当天所有列（与 Android 周时间轴一致），
                    // 左端圆点落在第一列起点；今天不在当前视图（翻到别的周/三天）时不画。
                    if (days.contains(today)) {
                        Canvas(Modifier.fillMaxSize()) {
                            val startX = GutterWidth.toPx()
                            val y = slotHeight.toPx() * (nowMinute / SLOT_MINUTES)
                            if (nowMinute > 0 && y in 0f..size.height) {
                                drawLine(primary, Offset(startX, y), Offset(size.width, y), 2.dp.toPx())
                                drawCircle(primary, 3.5.dp.toPx(), Offset(startX, y))
                            }
                        }
                    }
                }
                }
                }
                // 底部收一下，别硬切在卡片边缘
                Box(
                    Modifier.align(Alignment.BottomCenter).fillMaxWidth().height(26.dp)
                        .background(
                            androidx.compose.ui.graphics.Brush.verticalGradient(
                                listOf(Color.Transparent, Ink.surface)
                            )
                        )
                )
            }
        }
    }
}

@Composable
private fun DayHeader(
    day: LocalDate,
    selected: Boolean,
    today: Boolean,
    count: Int,
    dotColor: Color?,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val primary = MaterialTheme.colorScheme.primary
    val onPrimary = MaterialTheme.colorScheme.onPrimary
    Column(
        modifier.timelineFocusRing(12.dp).clip(RoundedCornerShape(12.dp))
            .then(
                if (today && !selected) {
                    Modifier.border(1.dp, primary.copy(alpha = 0.45f), RoundedCornerShape(12.dp))
                } else Modifier
            )
            .background(
                when {
                    selected -> primary
                    today -> primary.copy(alpha = 0.10f)
                    else -> Color.Transparent
                }
            )
            .clickable(onClick = onClick)
            .semantics {
                contentDescription =
                    "${weekdayName(day)} ${day.monthValue}月${day.dayOfMonth}日，${count} 项未完成" +
                        if (today) "，今天" else ""
                role = Role.Button
            }
            .padding(vertical = 6.dp, horizontal = 2.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center
    ) {
        Text(
            weekdayName(day),
            style = AppType.label.copy(fontSize = 11.sp),
            color = when {
                selected -> onPrimary.copy(alpha = 0.85f)
                today -> primary
                else -> Ink.faint
            }
        )
        Row(verticalAlignment = Alignment.CenterVertically) {
            if (today && !selected) {
                Box(
                    Modifier.heightIn(min = 24.dp).widthIn(min = 24.dp)
                        .clip(CircleShape).background(primary.copy(alpha = 0.16f))
                        .padding(horizontal = 5.dp, vertical = 2.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        "${day.dayOfMonth}",
                        style = AppType.section.copy(fontSize = 15.sp),
                        color = primary
                    )
                }
            } else {
                Text(
                    "${day.dayOfMonth}",
                    style = AppType.section.copy(fontSize = 17.sp),
                    color = if (selected) onPrimary else Ink.ink
                )
            }
            if (dotColor != null) {
                Spacer(Modifier.width(4.dp))
                Box(
                    Modifier.size(5.dp).clip(CircleShape)
                        .background(if (selected) onPrimary.copy(alpha = 0.9f) else dotColor)
                )
            }
        }
        Text(
            if (count > 0) "$count 项" else "—",
            style = AppType.label.copy(fontSize = 11.sp),
            color = when {
                selected -> onPrimary.copy(alpha = 0.85f)
                today -> primary
                else -> Ink.muted
            }
        )
    }
}

@Composable
private fun HourGutter(slotHeight: Dp) {
    Column(Modifier.width(GutterWidth).height(slotHeight * TOTAL_SLOTS)) {
        var minute = 0
        while (minute < 24 * 60) {
            Box(
                Modifier.height(slotHeight * (60 / SLOT_MINUTES)).fillMaxWidth().padding(top = 1.dp),
                contentAlignment = Alignment.TopEnd
            ) {
                Text(
                    "%02d".format(minute / 60),
                    style = AppType.label.copy(fontSize = 11.sp),
                    color = Ink.muted,
                    modifier = Modifier.padding(end = 6.dp)
                )
            }
            minute += 60
        }
    }
}

@Composable
@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
private fun DayColumn(
    day: LocalDate,
    tasks: List<Merger.Entity>,
    /** 前一天 due 的任务：只用于画跨到这一天的剩余段，不进入当天列表/计数。 */
    previousDayTasks: List<Merger.Entity>,
    /** 当天的只读课程块：不参与任务分列/拖拽/完成。 */
    courseBlocks: List<TimelineCourseBlock>,
    /** 日/三日视图显示教室、老师等详细信息。 */
    detailed: Boolean,
    today: LocalDate,
    occInfoMap: Map<String, TaskRepeatUi.OccurrenceInfo>,
    listColors: Map<String, Color>,
    onBlank: () -> Unit,
    onMoveTime: (Merger.Entity, Int) -> Unit,
    columnWidth: Dp,
    slotHeight: Dp,
    minBlockHeight: Dp,
    nowMinute: Int,
    onOpen: (Merger.Entity) -> Unit,
    onOpenOverflow: (LocalDate, Int, Int) -> Unit,
    modifier: Modifier = Modifier
) {
    val innerWidth = (columnWidth - 4.dp).coerceAtLeast(1.dp)
    val columnGeometry = timelineColumnGeometry(innerWidth)
    val courseLaneWidth = columnGeometry.courseLaneWidth
    val courseTextMode = timelineCourseTextMode(courseLaneWidth)
    val courseSpans = remember(courseBlocks) {
        courseBlocks.map { timelineCourseSlotSpan(it.startMinute, it.endMinute) }
    }
    // K36：容量按“这个重叠簇是否与课程同时”动态决定。没课的簇拿整列容量，
    // 与课程同时的簇才扣掉课程泳道；每个簇结束/课程结束后自动恢复整列。
    val fullCapacity = laneCapacity(innerWidth)
    val minSpan = minSpanSlots(slotHeight, minBlockHeight)
    val clusters = remember(tasks, day, innerWidth, courseSpans, nowMinute, minSpan, today, slotHeight) {
        layoutTimeline(
            tasks, day, nowMinute, fullCapacity, minSpan, today,
            capacityFor = { start, end ->
                laneCapacity(timelineClusterTaskArea(innerWidth, start, end, courseSpans).width)
            }
        )
    }
    val continuations = remember(previousDayTasks, day, innerWidth, courseSpans, nowMinute, minSpan, today, slotHeight) {
        layoutTimelineContinuations(
            previousDayTasks, day, nowMinute, fullCapacity, minSpan, today,
            capacityFor = { start, end ->
                laneCapacity(timelineClusterTaskArea(innerWidth, start, end, courseSpans).width)
            }
        )
    }

    Box(modifier.clickable { onBlank() }) {
        Box(Modifier.fillMaxSize().padding(horizontal = 2.dp)) {
            // 课程只读块：独占左侧自适应泳道，不再铺满整列被任务盖住；不参与分列/拖拽/完成。
            // 很窄时是课程颜色竖条（文字交给 semantics）；稍宽一行课名；够宽才显示完整文字。
            if (courseLaneWidth > 0.dp) courseBlocks.forEach { courseBlock ->
                val courseSlots = timelineCourseSlotSpan(courseBlock.startMinute, courseBlock.endMinute)
                val startSlot = courseSlots.startSlot
                val span = courseSlots.endSlotExclusive - startSlot
                val blockHeight = slotHeight * span
                val courseColor = Palette.color(courseBlock.course.color)
                val strip = courseTextMode == TimelineCourseTextMode.STRIP
                val shape = RoundedCornerShape(if (strip) 3.dp else 6.dp)
                Box(
                    Modifier.offset(y = slotHeight * startSlot)
                        .width(courseLaneWidth)
                        .height(blockHeight)
                        .padding(vertical = 1.dp)
                        .clip(shape)
                        .background(if (strip) courseColor.copy(alpha = 0.9f) else Ink.surfaceHigh)
                        .then(
                            if (strip) Modifier
                            else Modifier.border(1.dp, courseColor.copy(alpha = 0.55f), shape)
                        )
                        .padding(horizontal = if (strip) 0.dp else 3.dp, vertical = if (strip) 0.dp else 2.dp)
                        .semantics {
                            contentDescription = "课程 ${courseBlock.course.name}"
                            role = Role.Image
                        }
                        // 课程只读：吞掉点击，避免落到时间轴空白而收起左栏/详情。
                        .pointerInput(courseBlock.course.id) { detectTapGestures { } }
                ) {
                    if (!strip) {
                        Column {
                            Text(
                                courseBlock.course.name,
                                style = AppType.label.copy(fontSize = 11.sp, lineHeight = 13.sp),
                                fontWeight = FontWeight.SemiBold,
                                color = Ink.muted,
                                maxLines = if (courseTextMode == TimelineCourseTextMode.FULL) 3 else 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            if (courseTextMode == TimelineCourseTextMode.FULL && detailed && blockHeight >= 44.dp) {
                                val sub = listOfNotNull(
                                    courseBlock.course.room.takeIf { it.isNotBlank() }?.let { "@$it" },
                                    courseBlock.course.teacher.takeIf { it.isNotBlank() }
                                ).joinToString(" · ")
                                if (sub.isNotEmpty()) {
                                    Text(
                                        sub,
                                        style = AppType.label.copy(fontSize = 11.sp),
                                        color = Ink.muted.copy(alpha = 0.85f),
                                        maxLines = 2,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                            }
                        }
                    }
                }
            }

            // 跨天剩余段：只作视觉延展，先画，主段后画盖在上面；不参与主段分列，也不进列表/统计。
            val continuationArea = timelineClusterTaskArea(
                innerWidth,
                continuations.blocks.minOfOrNull { it.startSlot } ?: 0,
                continuations.blocks.maxOfOrNull { it.startSlot + it.slotSpan } ?: 0,
                courseSpans
            )
            val continuationLaneWidth = continuationArea.width / continuations.laneCount.coerceAtLeast(1)
            continuations.blocks.forEach { block ->
                ContinuationTaskBlock(
                    task = block.task,
                    startSlot = block.startSlot,
                    slotSpan = block.slotSpan,
                    lane = block.lane,
                    startX = continuationArea.startX,
                    laneWidth = continuationLaneWidth,
                    slotHeight = slotHeight,
                    minBlockHeight = minBlockHeight,
                    past = block.past,
                    listColors = listColors,
                    occInfoMap = occInfoMap,
                    today = today,
                    onOpen = onOpen
                )
            }

            clusters.forEach { cluster ->
                val unit = if (cluster.hasCollapsed) 1f / (cluster.laneCount + 0.5f) else 1f / cluster.laneCount
                val area = timelineClusterTaskArea(innerWidth, cluster.startSlot, cluster.endSlot, courseSpans)
                val laneWidth = area.width * unit
                cluster.blocks.filter { !it.collapsed }.forEach { block ->
                    val height = (slotHeight * block.slotSpan).coerceAtLeast(minBlockHeight)
                    // 真实时间高度不足 24dp 的短日程：不放标题，只画清单色条（悬浮 tooltip / 点击看详情）
                    val realHeight = slotHeight * block.slotSpan
                    val compact = realHeight < 24.dp
                    val done = isDone(block.task)
                    val overdueDays = TaskRepeatUi.overdueDaysOf(block.task, today)
                    val emphasis = timelineBlockEmphasis(done, overdueDays)
                    val accent = listColors[block.task.data["listUuid"] as? String] ?: MaterialTheme.colorScheme.primary
                    val blockBg = if (block.past) Ink.surfaceHigh else accent.copy(alpha = 0.22f)
                    // 浅色主题下亮 accent 当小字对比不足：按实际叠色后选可读前景（Q9 不加深清单色）。
                    val effectiveBg = if (blockBg.alpha < 1f) compositeOver(blockBg, Ink.surface) else blockBg
                    val titleColor = when (emphasis.titleTone) {
                        TimelineTitleTone.DONE -> Ink.faint
                        TimelineTitleTone.OVERDUE -> Ink.overdue
                        TimelineTitleTone.NORMAL -> readableTextOn(effectiveBg, accent)
                    }
                    val density = LocalDensity.current
                    val slotPx = with(density) { slotHeight.toPx() }
                    var dragDy by remember(block.task.id) { mutableStateOf(0f) }
                    val dragDp = with(density) { dragDy.toDp() }
                    val baseMs = (block.task.data["startAt"] as? Number)?.toLong()
                        ?: (block.task.data["dueAt"] as? Number)?.toLong()
                    val startMinute = baseMs?.let { minuteOf(it) } ?: 0
                    // 跨午夜已开始的任务（startAt 在 due 日之前）不拖：偏移算法会把结束时间一起挪错。
                    val dragSafe = timelineTaskDraggable(block.task)
                    androidx.compose.foundation.TooltipArea(
                        tooltip = {
                            Column(
                                Modifier.clip(RoundedCornerShape(8.dp)).background(Ink.surfaceHigh)
                                    .border(1.dp, Ink.outline, RoundedCornerShape(8.dp))
                                    .padding(horizontal = 8.dp, vertical = 5.dp)
                            ) {
                                Text(
                                    block.task.data["title"]?.toString() ?: "",
                                    style = AppType.meta.copy(fontWeight = FontWeight.Medium),
                                    color = Ink.ink, maxLines = 2, overflow = TextOverflow.Ellipsis
                                )
                                val startText = timeLabelOf(block.task)
                                if (startText.isNotEmpty()) {
                                    Text(startText, style = AppType.label, color = Ink.muted)
                                }
                            }
                        },
                        delayMillis = 400,
                        modifier = Modifier
                            .offset(
                                x = timelineTaskLaneX(area.startX, laneWidth, block.lane),
                                y = slotHeight * block.startSlot + dragDp
                            )
                            .width(laneWidth)
                            .height(height)
                            .padding(vertical = 1.dp)
                    ) {
                        Box(
                            Modifier.fillMaxSize()
                            .timelineFocusRing(8.dp)
                            .clip(RoundedCornerShape(6.dp))
                            .background(blockBg)
                            .then(
                                if (emphasis.borderAlpha > 0f) {
                                    Modifier.border(
                                        1.dp,
                                        Ink.overdue.copy(alpha = emphasis.borderAlpha),
                                        RoundedCornerShape(6.dp)
                                    )
                                } else Modifier
                            )
                            .then(
                                if (dragSafe) {
                                    Modifier.pointerInput(block.task.id) {
                                        detectDragGestures(
                                            onDragEnd = {
                                                val delta = draggedMinuteDelta(dragDy, slotPx)
                                                if (delta != 0) {
                                                    onMoveTime(block.task, (startMinute + delta).coerceIn(0, 1435))
                                                }
                                                dragDy = 0f
                                            },
                                            onDragCancel = { dragDy = 0f }
                                        ) { change, drag ->
                                            change.consume()
                                            dragDy = (dragDy + drag.y).coerceIn(
                                                -startMinute / SLOT_MINUTES * slotPx,
                                                (1435 - startMinute) / SLOT_MINUTES * slotPx
                                            )
                                        }
                                    }
                                } else Modifier
                            )
                            .clickable { onOpen(block.task) }
                            .semantics {
                                contentDescription =
                                    "${block.task.data["title"]?.toString() ?: "日程"}，${timeLabelOf(block.task)}"
                                role = Role.Button
                            }
                            .padding(horizontal = 5.dp, vertical = 3.dp)
                        ) {
                            if (compact) {
                                Box(
                                    Modifier.fillMaxWidth().height(5.dp).clip(RoundedCornerShape(3.dp))
                                        .background(if (done) Ink.outline else accent.copy(alpha = 0.9f))
                                )
                            } else {
                                // 重复/逾期：未完成且逾期的块在标题下补一行“逾期 N 天 / 积压 M 次”（空间不足时仅标题 + 逾期色描边）。
                                val occ = occInfoMap[block.task.id]
                                val backlog = occ?.let { TaskRepeatUi.backlogLabel(it.pendingOverdue) }
                                Text(
                                    block.task.data["title"]?.toString() ?: "",
                                    style = AppType.label.copy(fontSize = 11.sp, lineHeight = BLOCK_LINE_HEIGHT_SP.sp),
                                    color = titleColor,
                                    maxLines = if (height >= 46.dp) 3 else 2,
                                    overflow = TextOverflow.Ellipsis
                                )
                                if (height >= 40.dp && overdueDays > 0) {
                                    Text(
                                        listOfNotNull(TaskRepeatUi.overdueLabel(overdueDays), backlog).joinToString(" · "),
                                        style = AppType.label.copy(fontSize = 11.sp, lineHeight = 13.sp),
                                        color = Ink.overdue,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                            }
                        }
                    }
                }
                if (cluster.hasCollapsed) {
                    val clusterHeight =
                        (slotHeight * (cluster.endSlot - cluster.startSlot)).coerceAtLeast(minBlockHeight)
                    val chipHeight = timelineOverflowChipHeight(clusterHeight)
                    Box(
                        Modifier.offset(
                            x = timelineTaskLaneX(area.startX, laneWidth, cluster.laneCount),
                            y = timelineOverflowChipTop(cluster.startSlot, slotHeight)
                        )
                            .width(timelineOverflowChipWidth(area.width, laneWidth, cluster.laneCount))
                            .height(chipHeight)
                            .padding(vertical = 1.dp)
                            .timelineFocusRing(6.dp)
                            .clip(RoundedCornerShape(6.dp))
                            .background(Ink.surfaceHover.copy(alpha = 0.7f))
                            .border(1.dp, Ink.outline, RoundedCornerShape(6.dp))
                            .clickable {
                                onOpenOverflow(
                                    day,
                                    cluster.startSlot * SLOT_MINUTES,
                                    cluster.endSlot * SLOT_MINUTES
                                )
                            }
                            .semantics {
                                contentDescription = "还有 ${cluster.collapsedCount} 项安排，打开列表"
                                role = Role.Button
                            },
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            "⋯${cluster.collapsedCount}",
                            style = AppType.label.copy(fontSize = 11.sp),
                            color = Ink.muted
                        )
                    }
                }
            }
        }
    }
}

/**
 * 跨天次日剩余段：与主段同数据、同 past/done 灰化、同逾期标记，但不可拖拽。
 *
 * 次日段只是视觉延展，点击仍打开原任务；它不参与当天主段的分列/折叠/计数。
 * 取舍：剩余段先画、主段后画；极端重叠时主段可能完全盖住剩余段（不可见/不可点），
 * 这是为了避免剩余段反过来遮挡当天真实主段，属有意层次而不是重复条目。
 */
@Composable
private fun ContinuationTaskBlock(
    task: Merger.Entity,
    startSlot: Int,
    slotSpan: Int,
    lane: Int,
    startX: Dp,
    laneWidth: Dp,
    slotHeight: Dp,
    minBlockHeight: Dp,
    past: Boolean,
    listColors: Map<String, Color>,
    occInfoMap: Map<String, TaskRepeatUi.OccurrenceInfo>,
    today: LocalDate,
    onOpen: (Merger.Entity) -> Unit
) {
    val height = (slotHeight * slotSpan).coerceAtLeast(minBlockHeight)
    val compact = slotHeight * slotSpan < 24.dp
    val accent = listColors[task.data["listUuid"] as? String] ?: MaterialTheme.colorScheme.primary
    val overdueDays = TaskRepeatUi.overdueDaysOf(task, today)
    val done = isDone(task)
    val emphasis = timelineBlockEmphasis(done, overdueDays)
    val blockBg = if (past) Ink.surfaceHigh else accent.copy(alpha = 0.22f)
    val effectiveBg = if (blockBg.alpha < 1f) compositeOver(blockBg, Ink.surface) else blockBg
    val titleColor = when (emphasis.titleTone) {
        TimelineTitleTone.DONE -> Ink.faint
        TimelineTitleTone.OVERDUE -> Ink.overdue
        TimelineTitleTone.NORMAL -> readableTextOn(effectiveBg, accent)
    }
    Box(
        Modifier.offset(x = timelineTaskLaneX(startX, laneWidth, lane), y = slotHeight * startSlot)
            .width(laneWidth)
            .height(height)
            .padding(vertical = 1.dp)
            .timelineFocusRing(6.dp)
            .clip(RoundedCornerShape(6.dp))
            .background(blockBg)
            .then(
                if (emphasis.borderAlpha > 0f) {
                    Modifier.border(
                        1.dp,
                        Ink.overdue.copy(alpha = emphasis.borderAlpha),
                        RoundedCornerShape(6.dp)
                    )
                } else Modifier
            )
            .clickable { onOpen(task) }
            .semantics {
                contentDescription = "${task.data["title"]?.toString() ?: "日程"}（次日剩余段）"
                role = Role.Button
            }
            .padding(horizontal = 5.dp, vertical = 3.dp)
    ) {
        if (compact) {
            Box(
                Modifier.fillMaxWidth().height(5.dp).clip(RoundedCornerShape(3.dp))
                    .background(if (done) Ink.outline else accent.copy(alpha = 0.9f))
            )
        } else {
            Column {
                Text(
                    task.data["title"]?.toString() ?: "",
                    style = AppType.label.copy(fontSize = 11.sp, lineHeight = BLOCK_LINE_HEIGHT_SP.sp),
                    color = titleColor,
                    maxLines = if (height >= 46.dp) 3 else 2,
                    overflow = TextOverflow.Ellipsis
                )
                if (height >= 40.dp && overdueDays > 0) {
                    val backlog = occInfoMap[task.id]?.let { TaskRepeatUi.backlogLabel(it.pendingOverdue) }
                    Text(
                        listOfNotNull(TaskRepeatUi.overdueLabel(overdueDays), backlog).joinToString(" · "),
                        style = AppType.label.copy(fontSize = 11.sp, lineHeight = 13.sp),
                        color = Ink.overdue,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
        }
    }
}

private fun timeLabelOf(task: Merger.Entity): String {
    val ms = (task.data["startAt"] as? Number)?.toLong()
        ?: (task.data["dueAt"] as? Number)?.toLong()
        ?: return ""
    return labelOfMinute(minuteOf(ms))
}

private fun weekdayName(day: LocalDate): String =
    listOf("周一", "周二", "周三", "周四", "周五", "周六", "周日")[day.dayOfWeek.value - 1]

// ---------------- 视图内只读详情 / 溢出列表 ----------------

/** 时间轴簇溢出请求：[startMinute]/[endMinute] 为 null 时表示整天的溢出（月格 ＋N）。 */
data class OverflowRequest(
    val day: LocalDate,
    val startMinute: Int?,
    val endMinute: Int?
)


/**
 * 时间轴溢出列表：这一段的任务 + 当天其余安排。
 *
 * 与 Android `TimelineOverflowScreen` 同信息结构；每行都能打开只读详情。
 * 月格的 `＋N` 没有具体时段时按整天处理。
 */
@Composable
private fun TimelineOverflowPanel(
    request: OverflowRequest,
    tasks: List<Merger.Entity>,
    today: LocalDate,
    onClose: () -> Unit,
    onOpenTask: (Merger.Entity) -> Unit
) {
    val start = request.startMinute
    val end = request.endMinute
    val inRange: List<Merger.Entity>
    val others: List<Merger.Entity>
    if (start == null || end == null) {
        inRange = tasks
        others = emptyList()
    } else {
        val overlaps = tasks.filter { task ->
            val segment = timelineDaySpan(task)
            segment != null && segment.startMinute < end && segment.endMinute > start
        }
        inRange = overlaps
        others = tasks - overlaps.toSet()
    }
    Column(Modifier.fillMaxHeight().padding(horizontal = 20.dp, vertical = 16.dp)) {
        PanelBar("更多安排", onClose)
        Spacer(Modifier.height(10.dp))
        Text(
            "${request.day.monthValue}月${request.day.dayOfMonth}日 ${weekdayName(request.day)}" +
                if (start != null && end != null) " · ${labelOfMinute(start)}–${labelOfMinute(end)}" else "",
            style = AppType.meta,
            color = Ink.muted
        )
        Spacer(Modifier.height(14.dp))
        LazyColumn(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            overflowGroup(
                keyPrefix = "range",
                title = if (start == null) "这天安排" else "这一段时间",
                tasks = inRange,
                onOpenTask = onOpenTask
            )
            if (others.isNotEmpty()) {
                item(key = "other-gap") { Spacer(Modifier.height(8.dp)) }
                overflowGroup(
                    keyPrefix = "other",
                    title = "这天其他安排",
                    tasks = others,
                    onOpenTask = onOpenTask
                )
            }
        }
    }
}

/** 溢出列表的一组：未完成在前，已完成细线分隔并弱化置后（与左栏/B1 同口径）。 */
private fun LazyListScope.overflowGroup(
    keyPrefix: String,
    title: String,
    tasks: List<Merger.Entity>,
    onOpenTask: (Merger.Entity) -> Unit
) {
    val grouped = ScheduleCards.group(tasks)
    val pending = grouped.pending.flatMap { it.tasks }.sortedBy {
        (it.data["startAt"] as? Number)?.toLong()
            ?: (it.data["dueAt"] as? Number)?.toLong() ?: 0L
    }
    item(key = "$keyPrefix-header") { OverflowGroupHeader(title, tasks.size) }
    if (tasks.isEmpty()) {
        item(key = "$keyPrefix-empty") {
            Text("这一段没有安排", style = AppType.meta, color = Ink.muted)
        }
        return
    }
    items(pending, key = { "$keyPrefix-p-${it.id}" }) { task ->
        OverflowTaskRow(task, onOpenTask)
    }
    if (grouped.completed.isNotEmpty()) {
        item(key = "$keyPrefix-divider") {
            Row(
                Modifier.fillMaxWidth().padding(vertical = 3.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Box(Modifier.weight(1f).height(1.dp).background(Ink.outline.copy(alpha = 0.7f)))
                Text(
                    "已完成 ${grouped.completed.size}",
                    style = AppType.label,
                    color = Ink.muted,
                    modifier = Modifier.padding(horizontal = 8.dp)
                )
                Box(Modifier.weight(1f).height(1.dp).background(Ink.outline.copy(alpha = 0.7f)))
            }
        }
        items(grouped.completed, key = { "$keyPrefix-c-${it.id}" }) { task ->
            OverflowTaskRow(task, onOpenTask)
        }
    }
}

@Composable
private fun OverflowGroupHeader(title: String, count: Int) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(title, style = AppType.section, color = Ink.ink)
        Spacer(Modifier.width(6.dp))
        Text("$count 项", style = AppType.label, color = Ink.muted)
    }
}

@Composable
private fun OverflowTaskRow(
    task: Merger.Entity,
    onOpenTask: (Merger.Entity) -> Unit
) {
    val color = quadrantColor(task)
    val time = timeLabelOf(task)
    Row(
        Modifier.fillMaxWidth().heightIn(min = 36.dp)
            .timelineFocusRing(8.dp)
            .clip(RoundedCornerShape(8.dp))
            .background(Ink.surfaceHigh.copy(alpha = 0.5f))
            .clickable { onOpenTask(task) }
            .semantics {
                contentDescription =
                    "${task.data["title"]?.toString() ?: "日程"}，${if (isDone(task)) "已完成" else time}"
                role = Role.Button
            }
            .padding(horizontal = 8.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(Modifier.size(6.dp).clip(CircleShape).background(color))
        Spacer(Modifier.width(8.dp))
        Text(
            task.data["title"]?.toString() ?: "",
            style = AppType.meta,
            color = if (isDone(task)) Ink.faint else Ink.ink,
            textDecoration = if (isDone(task)) TextDecoration.LineThrough else null,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f)
        )
        if (time.isNotEmpty()) {
            Text(time, style = AppType.label, color = Ink.muted)
        }
    }
}

// ---------------- 右栏 ----------------

@Composable
private fun ItemsPanel(
    title: String,
    tasks: List<Merger.Entity>,
    store: app.quipo.core.Store,
    onOpen: (Merger.Entity) -> Unit,
    onChanged: () -> Unit,
    today: LocalDate = LocalDate.now(),
    occInfoMap: Map<String, TaskRepeatUi.OccurrenceInfo> = emptyMap(),
    onToggleDone: ((Merger.Entity) -> Unit)? = null,
    /** 周视图「整周/单日」切换：文字 + 动作；其它模式为 null。 */
    rangeToggle: Pair<String, () -> Unit>? = null,
    emptyText: String = "这天还没有安排",
    bordered: Boolean = true,
    modifier: Modifier = Modifier
) {
    // 与日程页/U01 一致：未完成在前（按 due/时间序），已完成分隔并弱化置后。
    val grouped = remember(tasks) { ScheduleCards.group(tasks) }
    val sorted = remember(grouped) {
        grouped.pending.flatMap { it.tasks }.sortedBy {
            (it.data["startAt"] as? Number)?.toLong()
                ?: (it.data["dueAt"] as? Number)?.toLong() ?: 0L
        } + grouped.completed
    }
    Column(
        modifier.clip(RoundedCornerShape(22.dp))
            .background(Ink.surface)
            .then(
                if (bordered) Modifier.border(1.dp, Ink.outline, RoundedCornerShape(22.dp))
                else Modifier
            )
            .padding(horizontal = 10.dp, vertical = 14.dp)
    ) {
        Row(Modifier.padding(horizontal = 6.dp), verticalAlignment = Alignment.Bottom) {
            Text(title, style = AppType.section, color = Ink.ink)
            Spacer(Modifier.width(6.dp))
            Text("${tasks.size} 项", style = AppType.label, color = Ink.muted)
            if (rangeToggle != null) {
                Spacer(Modifier.weight(1f))
                Text(
                    rangeToggle.first,
                    style = AppType.label,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier
                        .timelineFocusRing(6.dp)
                        .clip(RoundedCornerShape(6.dp))
                        .clickable { rangeToggle.second() }
                        .padding(horizontal = 6.dp, vertical = 3.dp)
                )
            }
        }
        Spacer(Modifier.height(10.dp))
        if (sorted.isEmpty()) {
            // 左栏只代表选中那一天，不再沿用周视图的文案。
            Text(emptyText, style = AppType.meta, color = Ink.muted)
            return@Column
        }
        LazyColumn(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            val pending = grouped.pending.flatMap { it.tasks }.sortedBy {
                (it.data["startAt"] as? Number)?.toLong()
                    ?: (it.data["dueAt"] as? Number)?.toLong() ?: 0L
            }
            items(pending, key = { it.id }) { task ->
                TimelineRailRow(task, store, onOpen, onChanged, today, occInfoMap, onToggleDone)
            }
            if (grouped.completed.isNotEmpty()) {
                item(key = "completed-divider") {
                    Row(
                        Modifier.fillMaxWidth().padding(horizontal = 4.dp, vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Box(Modifier.weight(1f).height(1.dp).background(Ink.outline.copy(alpha = 0.7f)))
                        Text(
                            "已完成 ${grouped.completed.size}",
                            style = AppType.label,
                            color = Ink.muted,
                            modifier = Modifier.padding(horizontal = 8.dp)
                        )
                        Box(Modifier.weight(1f).height(1.dp).background(Ink.outline.copy(alpha = 0.7f)))
                    }
                }
                items(grouped.completed, key = { it.id }) { task ->
                    TimelineRailRow(task, store, onOpen, onChanged, today, occInfoMap, onToggleDone)
                }
            }
        }
    }
}

@Composable
private fun TimelineRailRow(
    task: Merger.Entity,
    store: app.quipo.core.Store,
    onOpen: (Merger.Entity) -> Unit,
    onChanged: () -> Unit,
    today: LocalDate,
    occInfoMap: Map<String, TaskRepeatUi.OccurrenceInfo>,
    onToggleDone: ((Merger.Entity) -> Unit)?
) {
    TaskRow(
        task = task,
        selected = false,
        onClick = { onOpen(task) },
        onToggle = {
            (onToggleDone ?: { t ->
                store.toggleDone(t, backlogAction = app.quipo.core.RepeatBacklogAction.KEEP)
                onChanged()
            })(task)
        },
        today = today,
        occInfo = occInfoMap[task.id] ?: TaskRepeatUi.OccurrenceInfo.EMPTY
    )
}

// ---------------- 月视图 ----------------

private val WEEKDAY_LABELS = listOf("周一", "周二", "周三", "周四", "周五", "周六", "周日")

/** 7 列月格、可滚动；格子行高与每格条数随字体缩放自适应，超出显示 +N 并可打开列表。 */
@Composable
private fun MonthGrid(
    month: LocalDate,
    tasksByDay: Map<LocalDate, List<Merger.Entity>>,
    listColors: Map<String, Color>,
    selected: LocalDate,
    today: LocalDate,
    occInfoMap: Map<String, TaskRepeatUi.OccurrenceInfo>,
    onSelect: (LocalDate) -> Unit,
    onOpen: (Merger.Entity) -> Unit,
    showSelection: Boolean = true,
    onOpenOverflow: (LocalDate) -> Unit,
    modifier: Modifier = Modifier
) {
    val gridStart = monthGridStart(month)
    val weeks = monthGridWeeks(month)
    val primary = MaterialTheme.colorScheme.primary
    val onPrimary = MaterialTheme.colorScheme.onPrimary
    val fontScale = LocalDensity.current.fontScale
    // 行高与每格条数随字体缩放自适应，避免 1.3/2.0 时 chip/表头被裁切。
    val rowHeight = 152.dp * fontScale.coerceIn(1f, 1.7f)
    val chipLimit = when {
        fontScale >= 1.7f -> 2
        fontScale >= 1.3f -> 3
        else -> 4
    }
    val scroll = rememberScrollState()
    LaunchedEffect(month) { scroll.scrollTo(0) }

    Box(
        modifier.clip(RoundedCornerShape(22.dp))
            .background(Ink.surface)
            .border(1.dp, Ink.outline, RoundedCornerShape(22.dp))
    ) {
        Column(Modifier.fillMaxSize().padding(horizontal = 10.dp)) {
            Row(Modifier.fillMaxWidth().height(42.dp).padding(top = 10.dp)) {
                WEEKDAY_LABELS.forEach { label ->
                    Box(Modifier.weight(1f), contentAlignment = Alignment.Center) {
                        Text(label, style = AppType.label.copy(fontSize = 11.sp), color = Ink.muted)
                    }
                }
            }
            Box(Modifier.fillMaxWidth().height(1.dp).background(Ink.outline.copy(alpha = 0.7f)))
            Column(Modifier.fillMaxSize().verticalScroll(scroll)) {
                repeat(weeks) { week ->
                    Row(Modifier.fillMaxWidth().height(rowHeight)) {
                        repeat(7) { index ->
                            val day = gridStart.plusDays((week * 7 + index).toLong())
                            val inMonth = inDisplayedMonth(day, month)
                            val tasks = tasksByDay[day].orEmpty().sortedBy {
                                (it.data["startAt"] as? Number)?.toLong()
                                    ?: (it.data["dueAt"] as? Number)?.toLong() ?: 0L
                            }
                            val cell = monthCellLayout(tasks, chipLimit)
                            // 最小逾期/积压标签：按 day 汇总未完成任务的逾期数与最大积压数。
                            val overdueCount = tasks.count {
                                !isDone(it) && TaskRepeatUi.overdueDaysOf(it, today) > 0
                            }
                            val backlogCount = tasks.maxOfOrNull {
                                (occInfoMap[it.id] ?: TaskRepeatUi.OccurrenceInfo.EMPTY).pendingOverdue
                            } ?: 0
                            Column(
                                Modifier.weight(1f).fillMaxHeight()
                                    .timelineFocusRing(6.dp)
                                    .background(
                                        when {
                                            day == selected && showSelection -> primary.copy(alpha = 0.08f)
                                            !inMonth -> Ink.bg.copy(alpha = 0.35f)
                                            else -> Color.Transparent
                                        }
                                    )
                                    // 空白与日期数字同义：选中该日并展开当天日程，不再新建（K17）。
                                    .clickable { onSelect(day) }
                                    .semantics {
                                        contentDescription =
                                            "${day.monthValue}月${day.dayOfMonth}日，${tasks.size} 项安排"
                                        role = Role.Button
                                    }
                                    .padding(horizontal = 6.dp, vertical = 5.dp)
                            ) {
                                Row(
                                    Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    if (day == selected && showSelection) {
                                        Box(
                                            Modifier.heightIn(min = 22.dp).widthIn(min = 22.dp)
                                                .clip(CircleShape).background(primary)
                                                .padding(horizontal = 4.dp, vertical = 2.dp),
                                            contentAlignment = Alignment.Center
                                        ) {
                                            Text(
                                                "${day.dayOfMonth}",
                                                style = AppType.label.copy(fontSize = 11.sp),
                                                color = readableTextOn(primary, onPrimary)
                                            )
                                        }
                                    } else if (day == today) {
                                        Box(
                                            Modifier.heightIn(min = 22.dp).widthIn(min = 22.dp)
                                                .clip(CircleShape)
                                                .background(primary.copy(alpha = 0.14f))
                                                .border(1.dp, primary.copy(alpha = 0.5f), CircleShape)
                                                .padding(horizontal = 4.dp, vertical = 2.dp),
                                            contentAlignment = Alignment.Center
                                        ) {
                                            Text(
                                                "${day.dayOfMonth}",
                                                style = AppType.label.copy(fontSize = 11.sp),
                                                color = primary
                                            )
                                        }
                                    } else {
                                        Text(
                                            "${day.dayOfMonth}",
                                            style = AppType.meta.copy(fontSize = 13.sp),
                                            color = if (inMonth) Ink.muted else Ink.faint.copy(alpha = 0.5f)
                                        )
                                    }
                                    Spacer(Modifier.weight(1f))
                                    if (inMonth && (overdueCount > 0 || backlogCount > 1)) {
                                        Text(
                                            buildString {
                                                if (overdueCount > 0) append("逾期$overdueCount")
                                                if (backlogCount > 1) {
                                                    if (isNotEmpty()) append("·")
                                                    append("积压$backlogCount")
                                                }
                                            },
                                            style = AppType.label.copy(fontSize = 11.sp),
                                            color = Ink.overdue,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                    } else if (inMonth && tasks.isNotEmpty()) {
                                        Text("${tasks.size}", style = AppType.label.copy(fontSize = 11.sp), color = Ink.muted)
                                    }
                                }
                                // 相邻月只保留淡化日期与整格选日入口，不画任务 chip，避免错月打开详情。
                                if (inMonth) {
                                    Spacer(Modifier.height(3.dp))
                                    cell.pending.forEach { task ->
                                    MonthChip(
                                        task,
                                        listColors,
                                        onOpen,
                                        overdue = !isDone(task) && TaskRepeatUi.overdueDaysOf(task, today) > 0
                                    )
                                    }
                                    if (cell.showCompletedDivider) {
                                    // 未完成在前、已完成弱化置后：细线分隔（与左栏同语义）。
                                    Box(
                                        Modifier.fillMaxWidth().padding(vertical = 3.dp)
                                            .height(1.dp)
                                            .background(Ink.outline.copy(alpha = 0.7f))
                                    )
                                    }
                                    cell.completed.forEach { task ->
                                    MonthChip(
                                        task,
                                        listColors,
                                        onOpen,
                                        overdue = false
                                    )
                                    }
                                    if (cell.hiddenCount > 0) {
                                    Text(
                                        "＋${cell.hiddenCount}",
                                        style = AppType.label.copy(fontSize = 11.sp),
                                        color = Ink.muted,
                                        modifier = Modifier
                                            .padding(start = 4.dp, top = 2.dp)
                                            .timelineFocusRing(4.dp)
                                            .clip(RoundedCornerShape(4.dp))
                                            .clickable { onOpenOverflow(day) }
                                            .semantics {
                                                contentDescription = "还有 ${cell.hiddenCount} 项，打开列表"
                                                role = Role.Button
                                            }
                                            .padding(horizontal = 2.dp)
                                    )
                                    }
                                }
                            }
                        }
                    }
                    Box(Modifier.fillMaxWidth().height(1.dp).background(Ink.outline.copy(alpha = 0.45f)))
                }
            }
        }
    }
}

@Composable
private fun MonthChip(
    task: Merger.Entity,
    listColors: Map<String, Color>,
    onOpen: (Merger.Entity) -> Unit,
    overdue: Boolean = false
) {
    val color = listColors[task.data["listUuid"] as? String] ?: MaterialTheme.colorScheme.primary
    val done = isDone(task)
    val title = task.data["title"]?.toString() ?: ""
    val time = timeLabelOf(task)
    Row(
        Modifier.fillMaxWidth().heightIn(min = 24.dp).padding(vertical = 1.dp)
            .timelineFocusRing(4.dp)
            .clip(RoundedCornerShape(4.dp))
            .background(color.copy(alpha = if (done) 0.10f else 0.20f))
            .clickable { onOpen(task) }
            .semantics {
                contentDescription = listOfNotNull(
                    title,
                    time.takeIf { it.isNotEmpty() },
                    if (done) "已完成" else null,
                    if (overdue) "已逾期" else null
                ).joinToString("，")
                role = Role.Button
            }
            .padding(start = 3.dp, end = 4.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(Modifier.size(5.dp).clip(CircleShape).background(if (done) Ink.faint else if (overdue) Ink.overdue else color))
        Spacer(Modifier.width(4.dp))
        Text(
            title,
            style = AppType.label.copy(fontSize = 11.sp),
            color = if (done) Ink.faint else if (overdue) Ink.overdue else Ink.ink,
            textDecoration = if (done) TextDecoration.LineThrough else null,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f)
        )
        if (time.isNotEmpty()) {
            Text(time, style = AppType.label.copy(fontSize = 11.sp), color = Ink.muted)
        }
    }
}
