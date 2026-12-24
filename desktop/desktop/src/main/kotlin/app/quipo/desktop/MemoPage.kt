package app.quipo.desktop

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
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
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.staggeredgrid.LazyVerticalStaggeredGrid
import androidx.compose.foundation.lazy.staggeredgrid.StaggeredGridCells
import androidx.compose.foundation.lazy.staggeredgrid.items as gridItems
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.quipo.core.Merger
import app.quipo.core.Store
import app.quipo.core.HABIT_NOTE_MAX
import app.quipo.core.codePointLength
import app.quipo.core.computeHabitStats
import app.quipo.core.habitCheckInError
import app.quipo.core.habitLogDays
import app.quipo.core.habitNoteSummary
import app.quipo.core.memoDisplayTitle
import app.quipo.core.memoSummary
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/** 备忘页正在编辑什么：习惯或备忘录，null 表示没有打开编辑器。 */
private sealed interface MemoEditorTarget {
    data class Habit(val habit: Merger.Entity?) : MemoEditorTarget
    data class Memo(val memo: Merger.Entity?) : MemoEditorTarget
}

/** 未保存提示确认后才真正执行的离开动作。 */
private sealed interface MemoLeaveAction {
    data object CloseEditor : MemoLeaveAction
    data object NewMemo : MemoLeaveAction
    data class OpenMemo(val memo: Merger.Entity) : MemoLeaveAction
    data object NewHabit : MemoLeaveAction
    data class EditHabit(val habit: Merger.Entity) : MemoLeaveAction
    /** 停用/启用习惯：走同一未保存确认，确认后才真正写。 */
    data class ArchiveHabit(val habit: Merger.Entity, val archived: Boolean) : MemoLeaveAction
    data class SwitchPage(val page: Page) : MemoLeaveAction
    data object ExitApp : MemoLeaveAction
}

/**
 * 备忘页（三栏 + 编辑栏滑入）：
 *
 *   常态   [竖排周历 120dp] [当日习惯 0.382] [备忘录 0.618]
 *   编辑习惯 周历 | 习惯 | 习惯编辑（备忘录收 0）
 *   编辑备忘 周历 | 备忘录列表（占中栏位置） | 备忘编辑（习惯收 0）
 *
 * 布局按方案 A：三列**最终宽度固定**（见 [memoColumnWeights]），不做 weight 连续动画；
 * 编辑器只在自身列内做 300ms 滑入（translationX/alpha），列表从第一帧就是最终宽度。
 */
@Composable
fun MemoPage(
    store: Store,
    habits: List<Merger.Entity>,
    memos: List<Merger.Entity>,
    logs: List<Merger.Entity>,
    newHabitSignal: Int,
    onChanged: () -> Unit,
    leaveRequests: MemoLeaveRequests,
    onNavigate: (Page) -> Unit,
    onExit: () -> Unit,
    onGuardStateChange: (MemoGuardState) -> Unit,
    /** App 级今天（跨天刷新）；默认本地今天保持旧调用兼容。 */
    today: LocalDate = LocalDate.now(),
    modifier: Modifier = Modifier
) {
    var selected by remember { mutableStateOf(today) }
    // 跨零点 today 变化时重算窗口中心（selected 保留用户选择，只夹到 ≤ today）。
    var windowStart by remember(today) { mutableStateOf(today.minusDays(3)) }
    var editor by remember { mutableStateOf<MemoEditorTarget?>(null) }
    var editorDirty by remember { mutableStateOf(false) }
    var pendingLeave by remember { mutableStateOf<MemoLeaveAction?>(null) }
    var refocusSignal by remember { mutableIntStateOf(0) }
    // 每次明确打开编辑器都换一个 key：放弃修改后重开同一条/新建时，编辑区状态会彻底重置。
    var editorGeneration by remember { mutableIntStateOf(0) }
    // 备忘多选批量删除（会话内，撤销走全局 Ctrl+Z）。
    var memoBatch by remember { mutableStateOf(false) }
    var memoSelected by remember { mutableStateOf<Set<String>>(emptySet()) }
    var pageError by remember { mutableStateOf<String?>(null) }
    // 删除后的可见撤销提示（会话内，Ctrl+Z 同一撤销栈）。
    // 提示条带显式撤销目标：删除走全局撤销栈，停用/启用只反向写该习惯。
    var notice by remember { mutableStateOf<MemoNotice?>(null) }
    // 未保存确认里的「保存」：向当前编辑器发一次保存请求，并记住保存后要执行的离开动作。
    var saveRequest by remember { mutableIntStateOf(0) }
    var saveThenAction by remember { mutableStateOf<MemoLeaveAction?>(null) }

    // 与 core 同一日志集合（含 id 兜底），不在这里重复解析。
    val doneKeys = remember(logs) { habitLogDays(logs) }
    fun isDone(habit: Merger.Entity, date: LocalDate): Boolean =
        (habit.id to date.toEpochDay()) in doneKeys
    // 面板的应做/完成计数直接用共享统计函数（selected 作为基准日）。
    val dayStats = remember(habits, logs, selected) { computeHabitStats(habits, logs, selected) }

    val earliestLogDay = remember(logs) {
        logs.mapNotNull { (it.data["epochDay"] as? Number)?.toLong() }.minOrNull()
    }
    val minStart = ((earliestLogDay ?: today.toEpochDay()) - 3).coerceAtMost(today.toEpochDay() - 3)
    val maxStart = today.toEpochDay() - 3
    val start = LocalDate.ofEpochDay(windowStart.toEpochDay().coerceIn(minStart, maxStart))

    fun flip(dir: Int) {
        val next = (start.toEpochDay() + dir * 7L).coerceIn(minStart, maxStart)
        val nextStart = LocalDate.ofEpochDay(next)
        windowStart = nextStart
        if (selected.isBefore(nextStart) || selected.isAfter(nextStart.plusDays(6))) {
            selected = nextStart.plusDays(3).coerceAtMost(today)
        }
    }

    /** 把 dirty/弹窗状态同步给 Main：快捷键与退出拦截都依赖它。 */
    fun publishGuard() {
        onGuardStateChange(MemoGuardState(editorDirty, pendingLeave != null))
    }

    /** 用户已明确离开（无改动，或已放弃修改）：执行动作并清空脏状态。 */
    fun performLeave(action: MemoLeaveAction) {
        editorDirty = false
        saveThenAction = null
        when (action) {
            MemoLeaveAction.CloseEditor -> editor = null
            MemoLeaveAction.NewMemo -> {
                editorGeneration++
                editor = MemoEditorTarget.Memo(null)
            }
            is MemoLeaveAction.OpenMemo -> {
                editorGeneration++
                editor = MemoEditorTarget.Memo(action.memo)
            }
            MemoLeaveAction.NewHabit -> {
                editorGeneration++
                editor = MemoEditorTarget.Habit(null)
            }
            is MemoLeaveAction.EditHabit -> {
                editorGeneration++
                editor = MemoEditorTarget.Habit(action.habit)
            }
            is MemoLeaveAction.ArchiveHabit -> {
                val archivedBefore = habitArchived(action.habit)
                store.setHabitArchived(action.habit.id, action.archived)
                notice = MemoNotice(
                    message = if (action.archived) {
                        "已停用「${habitName(action.habit)}」，打卡记录保留"
                    } else {
                        "已启用「${habitName(action.habit)}」"
                    },
                    undo = MemoNoticeUndo.Archive(action.habit.id, archivedBefore)
                )
                onChanged()
                editor = null
            }
            is MemoLeaveAction.SwitchPage -> onNavigate(action.page)
            MemoLeaveAction.ExitApp -> onExit()
        }
        publishGuard()
    }

    /**
     * 所有关闭/离开入口的唯一入口：有未保存修改就挂起动作并弹确认，
     * 一次只挂起一个动作，避免弹窗叠加。
     */
    fun requestLeave(action: MemoLeaveAction) {
        if (pendingLeave != null) return
        if (editorDirty) {
            pendingLeave = action
            publishGuard()
        } else {
            performLeave(action)
        }
    }

    fun keepEditing() {
        pendingLeave = null
        publishGuard()
        refocusSignal++
        // 明确取消：Main 可以清掉 Dock/提醒挂起的后续收尾（保存中不能清）。
        leaveRequests.aborted++
    }

    fun discardChanges() {
        val action = pendingLeave ?: return
        pendingLeave = null
        performLeave(action)
    }

    /**
     * 未保存确认选「保存」：先收起弹窗并发保存请求。
     * 保存成功由编辑器回调 onSaved 执行原离开动作；校验失败则停在编辑器里改。
     */
    fun saveAndLeave() {
        saveThenAction = pendingLeave
        pendingLeave = null
        publishGuard()
        saveRequest++
    }

    // 失焦/ Esc 统一登记：编辑器始终保留（可能正在输入），只读选择条可安全退出。
    OverlayLayerEffect(
        key = "memo-editor",
        kind = OverlayKind.PagePanel,
        active = editor != null,
        label = "MemoEditor",
        blurPolicy = BlurPolicy.KEEP
    ) { requestLeave(MemoLeaveAction.CloseEditor) }
    OverlayLayerEffect(
        key = "memo-selection",
        kind = OverlayKind.Selection,
        active = memoBatch || memoSelected.isNotEmpty(),
        label = "MemoSelection",
        blurPolicy = BlurPolicy.DISMISS
    ) {
        memoBatch = false
        memoSelected = emptySet()
    }

    LaunchedEffect(newHabitSignal) {
        if (newHabitSignal > 0) requestLeave(MemoLeaveAction.NewHabit)
    }

    LaunchedEffect(leaveRequests.pageSwitch) {
        val target = leaveRequests.pageSwitch ?: return@LaunchedEffect
        leaveRequests.pageSwitch = null
        requestLeave(MemoLeaveAction.SwitchPage(target))
    }

    LaunchedEffect(leaveRequests.exit) {
        if (!leaveRequests.exit) return@LaunchedEffect
        leaveRequests.exit = false
        requestLeave(MemoLeaveAction.ExitApp)
    }

    // QA 截图入口：SM_MEMO_QA_DEMO=1 时在临时数据目录新建一条 Markdown 示例备忘并打开编辑器。
    LaunchedEffect(Unit) {
        if (System.getenv("SM_MEMO_QA_DEMO") == "1" && editor == null) {
            val demo = """
                # 周末安排

                这周要 **先做重要的事**，`复习` 安排在下午。

                - 买牛奶
                - 跑步 5 公里
                1. 写周报
                2. 整理书桌

                > 早点睡，明天早起

                ```kotlin
                val plan = "周末"
                ```

                | 科目 | 时间 | 地点 | 老师 | 备注 | 状态 |
                | --- | --- | --- | --- | --- | --- |
                | 数学 | 08:00 | 教一 | 陈老师 | 带计算器 | 待复习 |
                | 语文 | 10:00 | 教二 | 李老师 | 作文 | 已完成 |

                ---
            """.trimIndent()
            val createdId = store.createMemo(demo, null)
            onChanged()
            store.memos().firstOrNull { it.id == createdId }?.let {
                editor = MemoEditorTarget.Memo(it)
            }
        }
    }

    val layoutMode = when (editor) {
        is MemoEditorTarget.Habit -> MemoLayoutMode.HabitEditor
        is MemoEditorTarget.Memo -> MemoLayoutMode.MemoEditor
        null -> MemoLayoutMode.Normal
    }
    val weights = memoColumnWeights(layoutMode)
    // 方案 A：列宽固定，只有编辑器自身做 300ms 抽屉滑入（translationX/alpha）。
    val drawer = remember { Animatable(1f) }
    LaunchedEffect(editor) {
        drawer.animateTo(
            targetValue = if (editor == null) 1f else 0f,
            animationSpec = tween(300, easing = FastOutSlowInEasing)
        )
    }
    // 删除提示 8 秒后自动消失；期间仍可 Ctrl+Z。
    LaunchedEffect(notice) {
        if (notice != null) {
            kotlinx.coroutines.delay(8000)
            notice = null
        }
    }

    fun handleSaved() {
        onChanged()
        editorDirty = false
        pendingLeave = null
        publishGuard()
        val action = saveThenAction
        saveThenAction = null
        if (action != null) performLeave(action) else editor = null
    }

    fun handleDirty(dirty: Boolean) {
        editorDirty = dirty
        publishGuard()
    }

    BoxWithConstraints(modifier.fillMaxSize()) {
    // 列数按当前模式的最终宽度算（常态 .618 / 编辑态 .382）；无 weight 动画，只在模式切换时一次性重排。
    val memoColumns = memoGridColumns(memoPanelWidthFor(maxWidth.value, weights.memos))
    Column(Modifier.fillMaxSize()) {
        // 页面标题（和日程页同一套排版）
        PageHeader(title = "备忘", subtitle = "习惯与随手记")

        Row(Modifier.weight(1f).fillMaxWidth()) {
            CalendarStrip(
                start = start,
                selected = selected,
                today = today,
                habits = habits,
                isDone = ::isDone,
                onSelect = { selected = it },
                onFlip = ::flip,
                modifier = Modifier.width(124.dp).fillMaxHeight()
            )

            if (weights.habits > 0f) {
                Box(Modifier.weight(weights.habits).fillMaxHeight()) {
                    HabitsPanel(
                        habits = habits,
                        selected = selected,
                        today = today,
                        dueCount = dayStats.dueToday,
                        doneCount = dayStats.doneToday,
                        isDone = ::isDone,
                        onToggle = { habit, date ->
                            try {
                                store.setHabitDone(habit.id, date.toEpochDay(), !isDone(habit, date), today)
                                pageError = null
                                onChanged()
                            } catch (e: IllegalArgumentException) {
                                pageError = e.message
                            }
                        },
                        onEdit = { requestLeave(MemoLeaveAction.EditHabit(it)) },
                        store = store,
                        onChanged = onChanged,
                        onHint = { notice = it },
                        modifier = Modifier.fillMaxSize()
                    )
                }
            }

            if (weights.memos > 0f) {
                Box(Modifier.weight(weights.memos).fillMaxHeight()) {
                    MemoListPanel(
                        memos = memos,
                        columns = memoColumns,
                        batchMode = memoBatch,
                        selected = memoSelected,
                        onBatchModeChange = {
                            memoBatch = it
                            if (!it) memoSelected = emptySet()
                        },
                        onSelect = { memo ->
                            memoSelected = if (memo.id in memoSelected) memoSelected - memo.id else memoSelected + memo.id
                        },
                        onSelectAll = { memoSelected = memos.map { it.id }.toSet() },
                        onClearSelection = { memoSelected = emptySet() },
                        onDeleteSelected = {
                            val ids = memoSelected.toList()
                            if (ids.isNotEmpty()) {
                                val count = store.deleteMemos(ids)
                                if (count > 0) {
                                    notice = MemoNotice(
                                        "已删除 $count 条备忘，可按 Ctrl+Z 撤销",
                                        MemoNoticeUndo.Global
                                    )
                                }
                                memoSelected = emptySet()
                                memoBatch = false
                                onChanged()
                            }
                        },
                        onNew = { requestLeave(MemoLeaveAction.NewMemo) },
                        onOpen = { requestLeave(MemoLeaveAction.OpenMemo(it)) },
                        modifier = Modifier.fillMaxSize()
                    )
                }
            }

            if (weights.editor > 0f) {
                Box(
                    Modifier.weight(weights.editor).fillMaxHeight()
                        .graphicsLayer {
                            translationX = drawer.value * size.width
                            alpha = 1f - drawer.value * 0.2f
                        }
                        .clipToBounds()
                ) {
                    when (val target = editor) {
                        is MemoEditorTarget.Habit -> HabitEditorPanel(
                            store = store,
                            habit = target.habit,
                            logs = logs,
                            today = today,
                            saveRequest = saveRequest,
                            refocusSignal = refocusSignal,
                            onClose = { requestLeave(MemoLeaveAction.CloseEditor) },
                            onArchive = { archived ->
                                target.habit?.let { requestLeave(MemoLeaveAction.ArchiveHabit(it, archived)) }
                            },
                            onDeleteHint = { notice = it },
                            onChanged = onChanged,
                            onDirtyChange = ::handleDirty,
                            onSaved = ::handleSaved,
                            onSaveFailed = {
                                saveThenAction = null
                                leaveRequests.aborted++
                            }
                        )
                        is MemoEditorTarget.Memo -> MemoEditorPanel(
                            store = store,
                            memo = target.memo,
                            documentKey = "memo-${target.memo?.id ?: "new"}-$editorGeneration",
                            saveRequest = saveRequest,
                            onClose = { requestLeave(MemoLeaveAction.CloseEditor) },
                            onSaved = ::handleSaved,
                            onSaveFailed = {
                                saveThenAction = null
                                leaveRequests.aborted++
                            },
                            onDeleted = {
                                notice = MemoNotice(
                                    "已删除备忘，可按 Ctrl+Z 撤销",
                                    MemoNoticeUndo.Global
                                )
                            },
                            onDirtyChange = ::handleDirty,
                            refocusSignal = refocusSignal
                        )
                        null -> Unit
                    }
                }
            }
        }
    }
    pendingLeave?.let {
        MemoUnsavedDialog(
            onContinue = ::keepEditing,
            onDiscard = ::discardChanges,
            onSave = ::saveAndLeave
        )
    }
    pageError?.let { message ->
        Box(
            Modifier.fillMaxSize().padding(24.dp),
            contentAlignment = Alignment.BottomCenter
        ) {
            Text(
                message,
                style = AppType.meta,
                color = readableTextOn(Ink.danger),
                modifier = Modifier
                    .clip(RoundedCornerShape(10.dp))
                    .background(Ink.danger)
                    .clickable { pageError = null }
                    .padding(horizontal = 12.dp, vertical = 8.dp)
            )
        }
    }
    notice?.let { hint ->
        Box(
            Modifier.fillMaxSize().padding(24.dp),
            contentAlignment = Alignment.BottomEnd
        ) {
            Row(
                Modifier
                    .clip(RoundedCornerShape(10.dp))
                    .background(Ink.surfaceHigh)
                    .border(1.dp, Ink.outline, RoundedCornerShape(10.dp))
                    .padding(horizontal = 12.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(hint.message, style = AppType.micro, color = Ink.muted)
                if (hint.undo != MemoNoticeUndo.None) {
                    Spacer(Modifier.width(10.dp))
                    Text(
                        "撤销",
                        style = AppType.micro,
                        color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.clickable {
                            applyMemoNoticeUndo(
                                notice = hint,
                                globalUndo = { store.undo() },
                                setArchived = { id, archived -> store.setHabitArchived(id, archived) }
                            )
                            notice = null
                            onChanged()
                        }
                    )
                }
                Spacer(Modifier.width(10.dp))
                Text(
                    "关闭",
                    style = AppType.micro,
                    color = Ink.faint,
                    modifier = Modifier.clickable { notice = null }
                )
            }
        }
    }
    }
}

// ---------------- 左：竖排周历 ----------------

@Composable
private fun CalendarStrip(
    start: LocalDate,
    selected: LocalDate,
    today: LocalDate,
    habits: List<Merger.Entity>,
    isDone: (Merger.Entity, LocalDate) -> Boolean,
    onSelect: (LocalDate) -> Unit,
    onFlip: (Int) -> Unit,
    modifier: Modifier = Modifier
) {
    Column(
        modifier
            .padding(start = 14.dp, end = 8.dp, top = 4.dp, bottom = 8.dp)
            .pointerInput(start) {
                awaitPointerEventScope {
                    while (true) {
                        val event = awaitPointerEvent()
                        if (event.type == PointerEventType.Scroll) {
                            val dy = event.changes.firstOrNull()?.scrollDelta?.y ?: 0f
                            if (dy != 0f) {
                                onFlip(if (dy > 0f) 1 else -1)
                                event.changes.forEach { it.consume() }
                            }
                        }
                    }
                }
            }
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth().height(26.dp)) {
            Text(
                "${start.plusDays(3).year}年${start.plusDays(3).monthValue}月",
                style = AppType.meta,
                color = Ink.muted
            )
            Spacer(Modifier.weight(1f))
            if (selected != today) {
                Text(
                    "今天",
                    style = AppType.micro,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.clickable { onSelect(today) }
                )
            }
        }
        (0..6).forEach { offset ->
            val date = start.plusDays(offset.toLong())
            DayCell(
                date = date,
                selected = date == selected,
                isToday = date == today,
                dueHabits = habits.filter { isHabitDueOn(it, date) },
                doneHabits = habits.filter { isHabitDueOn(it, date) && isDone(it, date) },
                onClick = { onSelect(date) }
                , modifier = Modifier.weight(1f)
            )
        }
        Text(
            "滚轮翻周",
            style = AppType.micro,
            color = Ink.faint.copy(alpha = 0.6f),
            modifier = Modifier.fillMaxWidth().padding(top = 2.dp),
            textAlign = TextAlign.Center
        )
    }
}

@Composable
private fun DayCell(
    date: LocalDate,
    selected: Boolean,
    isToday: Boolean,
    dueHabits: List<Merger.Entity>,
    doneHabits: List<Merger.Entity>,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val primary = MaterialTheme.colorScheme.primary
    val source = remember { MutableInteractionSource() }
    val hovered by source.collectIsHoveredAsState()
    val allDone = dueHabits.isNotEmpty() && doneHabits.size == dueHabits.size
    Column(
        modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(
                when {
                    selected -> primary.copy(alpha = 0.16f)
                    hovered -> Ink.ink.copy(alpha = 0.05f)
                    else -> Color.Transparent
                }
            )
            .hoverable(source)
            .clickable(interactionSource = source, indication = null, onClick = onClick)
            .padding(vertical = 2.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center
    ) {
        Text(
            dayLabel(date).removePrefix("周"),
            style = AppType.micro,
            color = if (isToday) primary else Ink.faint
        )
        Spacer(Modifier.height(3.dp))
        Box(Modifier.size(50.dp), contentAlignment = Alignment.Center) {
            HabitDayRing(
                dueHabits = dueHabits,
                doneHabits = doneHabits,
                size = 50.dp,
                stroke = 4.dp,
                trackColor = Ink.outline.copy(alpha = 0.8f)
            )
            Text(
                "${date.dayOfMonth}",
                style = AppType.section.copy(
                    fontSize = 18.sp,
                    fontWeight = if (selected || isToday) FontWeight.Bold else FontWeight.Medium
                ),
                color = if (selected || isToday) primary else Ink.ink
            )
        }
        Spacer(Modifier.height(3.dp))
        Text(
            if (dueHabits.isEmpty()) " " else "${doneHabits.size}/${dueHabits.size}",
            style = AppType.micro.copy(fontSize = 10.sp),
            color = when {
                allDone -> primary
                isToday -> primary.copy(alpha = 0.75f)
                else -> Ink.faint
            }
        )
    }
}

/** 一天里完成了几个习惯的环形进度（按习惯颜色分段，和 Android 的 HabitRing 一致）。 */
@Composable
private fun HabitDayRing(
    dueHabits: List<Merger.Entity>,
    doneHabits: List<Merger.Entity>,
    size: Dp,
    stroke: Dp,
    trackColor: Color
) {
    Canvas(Modifier.size(size)) {
        val total = dueHabits.size
        val strokePx = stroke.toPx()
        val radius = (this.size.minDimension - strokePx) / 2f
        val topLeft = Offset(center.x - radius, center.y - radius)
        val arcSize = Size(radius * 2, radius * 2)
        drawArc(
            color = trackColor,
            startAngle = 0f,
            sweepAngle = 360f,
            useCenter = false,
            topLeft = topLeft,
            size = arcSize,
            style = Stroke(width = strokePx, cap = StrokeCap.Butt)
        )
        if (total <= 0 || doneHabits.isEmpty()) return@Canvas
        val slot = 360f / total
        val gap = if (total > 1) 1.5f else 0f
        // 分段位置按“应做列表”位置，而不是完成列表下标（与 Android B4 同一纯函数口径）。
        val segments = habitRingSegments(
            dueHabits.map { it.id },
            doneHabits.map { it.id }.toSet()
        )
        segments.forEachIndexed { index, done ->
            if (!done) return@forEachIndexed
            drawArc(
                color = Palette.color(habitColorIndex(dueHabits[index])),
                startAngle = -90f + index * slot,
                sweepAngle = slot - gap,
                useCenter = false,
                topLeft = topLeft,
                size = arcSize,
                style = Stroke(width = strokePx, cap = StrokeCap.Butt)
            )
        }
    }
}

// ---------------- 中：当日习惯 ----------------

@Composable
private fun HabitsPanel(
    habits: List<Merger.Entity>,
    selected: LocalDate,
    today: LocalDate,
    dueCount: Int,
    doneCount: Int,
    isDone: (Merger.Entity, LocalDate) -> Boolean,
    onToggle: (Merger.Entity, LocalDate) -> Unit,
    onEdit: (Merger.Entity) -> Unit,
    store: Store,
    onChanged: () -> Unit,
    onHint: (MemoNotice) -> Unit,
    modifier: Modifier = Modifier
) {
    val active = habits.filter { !habitArchived(it) }
    val archived = habits.filter { habitArchived(it) }
    val due = remember(habits, selected) { active.filter { isHabitDueOn(it, selected) } }
    var batch by remember { mutableStateOf(false) }
    var picked by remember { mutableStateOf<Set<String>>(emptySet()) }
    var showArchived by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var confirmBatchDelete by remember { mutableStateOf(false) }
    var archiveDeleteTarget by remember { mutableStateOf<Merger.Entity?>(null) }
    // 切日必须清空批量选择：A 日的选择绝不能作用到 B 日。
    var batchDate by remember { mutableStateOf(selected) }
    LaunchedEffect(selected) {
        picked = clearHabitSelectionOnDateChange(batchDate.toEpochDay(), selected.toEpochDay(), picked)
        batchDate = selected
    }
    fun runBatch(done: Boolean) {
        val result = store.setHabitsDone(picked.toList(), selected.toEpochDay(), done, today)
        error = if (result.skipped.isEmpty()) null
        else "已跳过 ${result.skipped.size} 项：" + result.skipped.values.distinct().joinToString("；")
        picked = emptySet()
        onChanged()
    }
    Column(modifier.padding(horizontal = 18.dp, vertical = 2.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth().height(30.dp)) {
            Text(
                if (selected == today) "今天" else "${selected.monthValue}月${selected.dayOfMonth}日",
                style = AppType.section.copy(fontSize = 16.sp),
                color = Ink.ink
            )
            Spacer(Modifier.width(7.dp))
            Text("$doneCount/$dueCount", style = AppType.label, color = Ink.muted)
            Spacer(Modifier.weight(1f))
            Text(
                if (batch) "取消多选" else "多选",
                style = AppType.micro,
                color = MaterialTheme.colorScheme.primary,
                modifier = Modifier.clickable {
                    batch = !batch
                    picked = emptySet()
                }
            )
        }
        if (batch) {
            Row(
                Modifier.fillMaxWidth().padding(vertical = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text("已选 ${picked.size}", style = AppType.micro, color = Ink.muted)
                Spacer(Modifier.weight(1f))
                Text(
                    "全选",
                    style = AppType.micro,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.clickable { picked = due.map { it.id }.toSet() }
                )
                Text(
                    "清空",
                    style = AppType.micro,
                    color = if (picked.isEmpty()) Ink.faint else Ink.muted,
                    modifier = Modifier.clickable { picked = emptySet() }
                )
                val pickedDue = due.filter { it.id in picked }
                val allDone = pickedDue.isNotEmpty() && pickedDue.all { isDone(it, selected) }
                QButton(
                    habitBatchToggleLabel(allDone),
                    ButtonRole.Secondary,
                    enabled = picked.isNotEmpty(),
                    onClick = { if (picked.isNotEmpty()) runBatch(!allDone) }
                )
                QButton("删除", ButtonRole.DestructiveTrigger, onClick = {
                    if (picked.isNotEmpty()) confirmBatchDelete = true
                })
            }
        }
        if (confirmBatchDelete) {
            QConfirmDialog(
                title = "删除所选习惯？",
                message = "将删除所选的 ${picked.size} 个习惯及其打卡记录；删除后可按 Ctrl+Z 撤销。",
                confirmText = "删除",
                cancelText = "取消",
                onConfirm = {
                    confirmBatchDelete = false
                    val count = store.deleteHabits(picked.toList())
                    error = null
                    if (count > 0) {
                        onHint(MemoNotice("已删除 $count 个习惯，可按 Ctrl+Z 撤销", MemoNoticeUndo.Global))
                    }
                    picked = emptySet()
                    onChanged()
                },
                onDismiss = { confirmBatchDelete = false }
            )
        }
        error?.let {
            Text(it, style = AppType.micro, color = Ink.dangerText, modifier = Modifier.padding(bottom = 3.dp))
        }
        Spacer(Modifier.height(4.dp))
        if (due.isEmpty()) {
            Box(Modifier.fillMaxWidth().weight(1f), contentAlignment = Alignment.Center) {
                BoxWithConstraints(Modifier.fillMaxWidth()) {
                    val panelWidth = maxWidth.value
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp)
                    ) {
                        Glyph(GlyphIcon.SUN, Ink.faint, size = 22.dp)
                        Spacer(Modifier.height(8.dp))
                        Text(
                            "这天没有习惯",
                            style = AppType.meta,
                            color = Ink.muted,
                            maxLines = 1,
                            softWrap = false,
                            overflow = TextOverflow.Ellipsis
                        )
                        if (habitEmptyHintVisible(panelWidth)) {
                            Spacer(Modifier.height(3.dp))
                            Text(
                                "底部 ＋ 或 Ctrl+N 新建习惯",
                                style = AppType.micro,
                                color = Ink.faint,
                                maxLines = 1,
                                softWrap = false,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                }
            }
        } else {
            LazyColumn(
                Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(4.dp),
                contentPadding = PaddingValues(bottom = 8.dp)
            ) {
                items(due, key = { it.id }) { habit ->
                    HabitRow(
                        habit = habit,
                        done = isDone(habit, selected),
                        canToggle = habitCheckInError(habit, selected, today) == null,
                        onToggle = { onToggle(habit, selected) },
                        onClick = { onEdit(habit) },
                        selectable = batch,
                        checked = habit.id in picked,
                        onCheck = {
                            picked = if (habit.id in picked) picked - habit.id else picked + habit.id
                        }
                    )
                }
            }
        }
        if (archived.isNotEmpty()) {
            Row(
                Modifier.fillMaxWidth().height(28.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    "已停用 ${archived.size}",
                    style = AppType.micro,
                    color = Ink.muted,
                    modifier = Modifier.clickable { showArchived = !showArchived }
                )
                Spacer(Modifier.width(6.dp))
                Text(
                    if (showArchived) "收起" else "管理",
                    style = AppType.micro,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.clickable { showArchived = !showArchived }
                )
            }
            if (showArchived) {
                Text(
                    "停用只暂停提醒并保留打卡记录，不是任务归档。",
                    style = AppType.micro,
                    color = Ink.faint,
                    modifier = Modifier.padding(bottom = 3.dp)
                )
                LazyColumn(Modifier.heightIn(max = 160.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    items(archived, key = { "arch-${it.id}" }) { habit ->
                        Row(
                            Modifier.fillMaxWidth()
                                .clip(RoundedCornerShape(10.dp))
                                .background(Ink.surfaceHigh)
                                .padding(horizontal = 10.dp, vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Box(Modifier.size(7.dp).clip(CircleShape).background(Palette.color(habitColorIndex(habit))))
                            Spacer(Modifier.width(8.dp))
                            Text(
                                habitName(habit),
                                style = AppType.meta,
                                color = Ink.muted,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f)
                            )
                            Text(
                                "启用",
                                style = AppType.micro,
                                color = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.clickable {
                                    store.setHabitArchived(habit.id, false)
                                    onChanged()
                                    onHint(
                                        MemoNotice(
                                            "已启用「${habitName(habit)}」",
                                            MemoNoticeUndo.Archive(habit.id, archivedBefore = true)
                                        )
                                    )
                                }
                            )
                            Spacer(Modifier.width(10.dp))
                            Text(
                                "编辑",
                                style = AppType.micro,
                                color = Ink.muted,
                                modifier = Modifier.clickable { onEdit(habit) }
                            )
                            Spacer(Modifier.width(16.dp))
                            Text(
                                "删除",
                                style = AppType.micro,
                                color = Ink.dangerText,
                                modifier = Modifier
                                    .clip(RoundedCornerShape(6.dp))
                                    .background(Ink.danger.copy(alpha = 0.10f))
                                    .clickable { archiveDeleteTarget = habit }
                                    .padding(horizontal = 6.dp, vertical = 2.dp)
                            )
                        }
                    }
                }
            }
        }
        archiveDeleteTarget?.let { target ->
            QConfirmDialog(
                title = "删除习惯？",
                message = "「${habitName(target)}」及其全部打卡记录将被删除；删除后可按 Ctrl+Z 撤销。",
                confirmText = "删除",
                cancelText = "取消",
                onConfirm = {
                    archiveDeleteTarget = null
                    store.deleteHabit(target.id)
                    onChanged()
                    onHint(
                        MemoNotice(
                            "已删除习惯「${habitName(target)}」，可按 Ctrl+Z 撤销",
                            MemoNoticeUndo.Global
                        )
                    )
                },
                onDismiss = { archiveDeleteTarget = null }
            )
        }
    }
}

@Composable
private fun HabitRow(
    habit: Merger.Entity,
    done: Boolean,
    onToggle: () -> Unit,
    onClick: () -> Unit,
    canToggle: Boolean = true,
    selectable: Boolean = false,
    checked: Boolean = false,
    onCheck: () -> Unit = {}
) {
    val color = Palette.color(habitColorIndex(habit))
    val source = remember { MutableInteractionSource() }
    val hovered by source.collectIsHoveredAsState()
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = 54.dp)
            .clip(RoundedCornerShape(13.dp))
            .background(
                when {
                    selectable && checked -> MaterialTheme.colorScheme.primary.copy(alpha = 0.14f)
                    hovered -> Ink.surfaceHover
                    else -> Ink.surface
                }
            )
            .border(
                if (selectable && checked) 1.5.dp else 1.dp,
                if (selectable && checked) MaterialTheme.colorScheme.primary.copy(alpha = 0.65f)
                else Ink.outline.copy(alpha = 0.7f),
                RoundedCornerShape(13.dp)
            )
            .hoverable(source)
            // 多选态点行=切换勾选；非多选点行才打开编辑器（30dp 圆圈仍可单独点）。
            .clickable(
                interactionSource = source,
                indication = null,
                onClick = if (selectable) onCheck else onClick
            )
            .padding(horizontal = 12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(
            Modifier.size(30.dp).clickable(enabled = selectable || canToggle) {
                if (selectable) onCheck() else onToggle()
            },
            contentAlignment = Alignment.Center
        ) {
            Box(
                Modifier.size(21.dp).clip(CircleShape)
                    .background(if (selectable && checked) MaterialTheme.colorScheme.primary else if (done) color else Color.Transparent)
                    .border(1.6.dp, if (canToggle || selectable) color else color.copy(alpha = 0.35f), CircleShape),
                contentAlignment = Alignment.Center
            ) {
                if (selectable && checked) Text("✓", style = AppType.micro, color = Color.White)
                else if (done) Text("✓", style = AppType.micro, color = Color.White)
            }
        }
        Spacer(Modifier.width(10.dp))
        Box(Modifier.size(8.dp).clip(CircleShape).background(color))
        Spacer(Modifier.width(10.dp))
        Column(Modifier.weight(1f)) {
            Text(
                habitName(habit),
                style = AppType.rowTitle,
                color = Ink.ink,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Text(
                habitRepeatLabel(habit) +
                    (habitRemindMinute(habit)?.let { " · " + formatMinuteOfDay(it) } ?: ""),
                style = AppType.micro,
                color = Ink.faint,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            habitNoteSummary(habit).takeIf { it.isNotEmpty() }?.let { note ->
                Text(
                    note,
                    style = AppType.micro,
                    color = Ink.muted,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
    }
}

// ---------------- 右：备忘录 ----------------

@Composable
private fun MemoListPanel(
    memos: List<Merger.Entity>,
    columns: Int,
    batchMode: Boolean,
    selected: Set<String>,
    onBatchModeChange: (Boolean) -> Unit,
    onSelect: (Merger.Entity) -> Unit,
    onSelectAll: () -> Unit,
    onClearSelection: () -> Unit,
    onDeleteSelected: () -> Unit,
    onNew: () -> Unit,
    onOpen: (Merger.Entity) -> Unit,
    modifier: Modifier = Modifier
) {
    var confirmDelete by remember { mutableStateOf(false) }
    Column(modifier.padding(horizontal = 18.dp, vertical = 2.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth().height(30.dp)) {
            Text("备忘录", style = AppType.section.copy(fontSize = 16.sp), color = Ink.ink)
            Spacer(Modifier.width(7.dp))
            Text("${memos.size} 条", style = AppType.label, color = Ink.muted)
            Spacer(Modifier.weight(1f))
            Text(
                if (batchMode) "取消" else "多选",
                style = AppType.micro,
                color = MaterialTheme.colorScheme.primary,
                modifier = Modifier.clickable { onBatchModeChange(!batchMode) }
            )
        }
        if (batchMode) {
            Row(
                Modifier.fillMaxWidth().padding(vertical = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text("已选 ${selected.size}", style = AppType.micro, color = Ink.muted)
                Spacer(Modifier.weight(1f))
                Text(
                    "全选",
                    style = AppType.micro,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.clickable(onClick = onSelectAll)
                )
                Text(
                    "清空",
                    style = AppType.micro,
                    color = if (selected.isEmpty()) Ink.faint else Ink.muted,
                    modifier = Modifier.clickable(onClick = onClearSelection)
                )
                QButton(
                    "删除所选",
                    ButtonRole.DestructiveTrigger,
                    enabled = selected.isNotEmpty(),
                    onClick = { confirmDelete = true }
                )
            }
        }
        if (confirmDelete) {
            QConfirmDialog(
                title = "删除所选备忘？",
                message = "将删除所选的 ${selected.size} 条备忘；删除后可按 Ctrl+Z 撤销。",
                confirmText = "删除",
                cancelText = "取消",
                onConfirm = {
                    confirmDelete = false
                    onDeleteSelected()
                },
                onDismiss = { confirmDelete = false }
            )
        }
        Spacer(Modifier.height(6.dp))
        LazyVerticalStaggeredGrid(
            // 瀑布流：卡片按自身高度落位，不会因为同一行有高卡片而留下空档
            // 列数由当前模式的最终宽度算好传入；编辑器开合按新模式宽度一次性重排。
            columns = StaggeredGridCells.Fixed(columns),
            modifier = Modifier.weight(1f),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalItemSpacing = 10.dp,
            contentPadding = PaddingValues(bottom = 12.dp)
        ) {
            item { Box(Modifier.qaRect("memo_new_card")) { NewMemoCard(onNew) } }
            gridItems(memos, key = { it.id }) { memo ->
                Box(Modifier.qaRect("memo_card_${memo.id.take(8)}")) {
                    MemoCard(
                        memo,
                        selected = memo.id in selected,
                        selectable = batchMode,
                        onClick = { if (batchMode) onSelect(memo) else onOpen(memo) }
                    )
                }
            }
        }
    }
}

@Composable
private fun MemoCard(
    memo: Merger.Entity,
    onClick: () -> Unit,
    selectable: Boolean = false,
    selected: Boolean = false
) {
    val source = remember { MutableInteractionSource() }
    val hovered by source.collectIsHoveredAsState()
    val paper = memoPaperPalette(isLightTheme)
    val time = memoCardTime(memoRemindAt(memo), memoUpdatedAt(memo))
    Box(
        Modifier
            .fillMaxWidth()
            // K42：备忘网格是密集卡片，浅色不再堆阴影（暖纸色本身已与冷灰页面底区分，再加清晰描边）。
            // 深色仍保留原品牌光。
            .then(
                if (isLightTheme) Modifier else Modifier.inkShadow(
                    darkElevation = 8.dp,
                    shape = RoundedCornerShape(14.dp),
                    brand = MaterialTheme.colorScheme.primary,
                    lightElevation = 3.dp
                )
            )
            .clip(RoundedCornerShape(14.dp))
            .background(if (hovered) paper.paper.copy(alpha = 0.94f) else paper.paper)
            .border(
                if (selectable && selected) 2.dp else 1.dp,
                if (selectable && selected) MaterialTheme.colorScheme.primary
                else Ink.outline.copy(alpha = if (isLightTheme) 0.85f else 0.45f),
                RoundedCornerShape(14.dp)
            )
            .hoverable(source)
            .clickable(interactionSource = source, indication = null, onClick = onClick)
    ) {
        Column(Modifier.fillMaxWidth().padding(14.dp)) {
            val title = memoDisplayTitle(memoTitle(memo), memoText(memo))
            Text(
                title.ifBlank { "（空）" },
                style = AppType.rowTitle.copy(fontWeight = FontWeight.Bold),
                color = paper.title,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis
            )
            Spacer(Modifier.height(4.dp))
            Text(
                memoSummary(memoText(memo)).ifBlank { "（无更多内容）" },
                style = AppType.body,
                color = paper.body,
                maxLines = 6,
                overflow = TextOverflow.Ellipsis
            )
            Spacer(Modifier.height(8.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (time.isReminder) {
                    Glyph(GlyphIcon.TIMER, paper.meta, size = 11.dp)
                    Spacer(Modifier.width(3.dp))
                }
                Text(
                    formatMemoTime(time.millis),
                    style = AppType.micro,
                    color = paper.meta
                )
            }
        }
        if (selectable && selected) {
            Box(
                Modifier.align(Alignment.TopEnd).padding(8.dp).size(18.dp)
                    .clip(CircleShape)
                    .background(MaterialTheme.colorScheme.primary),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    "✓",
                    style = AppType.micro,
                    color = readableTextOn(MaterialTheme.colorScheme.primary, MaterialTheme.colorScheme.onPrimary)
                )
            }
        }
    }
}

@Composable
private fun NewMemoCard(onClick: () -> Unit) {
    val source = remember { MutableInteractionSource() }
    val hovered by source.collectIsHoveredAsState()
    Box(
        Modifier
            .fillMaxWidth()
            .height(96.dp)
            .clip(RoundedCornerShape(14.dp))
            .background(if (hovered) Ink.surfaceHigh else Ink.surface)
            .border(1.dp, Ink.outline, RoundedCornerShape(14.dp))
            .hoverable(source)
            .clickable(interactionSource = source, indication = null, onClick = onClick),
        contentAlignment = Alignment.Center
    ) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Glyph(GlyphIcon.PLUS, Ink.muted, size = 18.dp)
            Spacer(Modifier.height(5.dp))
            Text("新建备忘录", style = AppType.micro, color = Ink.muted)
        }
    }
}

// ---------------- 备忘编辑器 ----------------

/**
 * 右栏编辑器统一外壳：24dp 圆角、1dp 描边、与备忘编辑器一致的外边距。
 *
 * 必须 `clip(shape)`（而不是只 `clipToBounds`），否则内部圆角内容在方角列里露边。
 */
@Composable
private fun EditorShell(content: @Composable ColumnScope.() -> Unit) {
    Box(Modifier.fillMaxSize().padding(start = 10.dp, end = 12.dp, top = 8.dp, bottom = 12.dp)) {
        Column(
            Modifier.fillMaxSize()
                .clip(RoundedCornerShape(24.dp))
                .background(Ink.surface)
                .border(1.dp, Ink.outline, RoundedCornerShape(24.dp))
                .padding(horizontal = 18.dp, vertical = 16.dp),
            content = content
        )
    }
}

@Composable
private fun MemoEditorPanel(
    store: Store,
    memo: Merger.Entity?,
    documentKey: Any,
    saveRequest: Int,
    onClose: () -> Unit,
    onSaved: () -> Unit,
    onSaveFailed: () -> Unit,
    onDeleted: () -> Unit,
    onDirtyChange: (Boolean) -> Unit,
    refocusSignal: Int
) {
    val key = documentKey
    // 基线 = 打开时的原文（新建为 ""）；之后只比较 Markdown 文本，改回原文就不算 dirty。
    val baseline = remember(key) { memoUnsavedBaseline(memo?.let { memoText(it) }) }
    var text by remember(key) { mutableStateOf(baseline) }
    val initialTitle = remember(key) { memo?.let { memoTitle(it) } ?: "" }
    var title by remember(key) { mutableStateOf(initialTitle) }
    val initialRemind = memo?.let { memoRemindAt(it) }
    val initialRemindOn = initialRemind != null
    val defaultReminder = remember(key) { defaultMemoReminderFields(LocalDateTime.now()) }
    val initialDateText = initialRemind?.let {
        Instant.ofEpochMilli(it).atZone(ZoneId.systemDefault()).toLocalDate().toString()
    } ?: defaultReminder.first
    val initialTimeText = initialRemind?.let {
        Instant.ofEpochMilli(it).atZone(ZoneId.systemDefault()).toLocalTime()
            .format(DateTimeFormatter.ofPattern("HH:mm"))
    } ?: defaultReminder.second
    var remindOn by remember(key) { mutableStateOf(initialRemindOn) }
    var dateText by remember(key) { mutableStateOf(initialDateText) }
    var timeText by remember(key) { mutableStateOf(initialTimeText) }
    var error by remember(key) { mutableStateOf<String?>(null) }
    var confirmDelete by remember(key) { mutableStateOf(false) }
    var lastSaveRequest by remember(key) { mutableIntStateOf(saveRequest) }
    val textFocus = remember { FocusRequester() }
    val initialDraft = remember(key) {
        MemoDraft(baseline, initialTitle, initialRemindOn, initialDateText, initialTimeText)
    }
    // 标题、正文、提醒开关/日期/时间任一变化都同步 dirty 给 Main 的退出拦截。
    LaunchedEffect(key, text, title, remindOn, dateText, timeText) {
        onDirtyChange(
            memoEditDirty(
                initialDraft,
                MemoDraft(text, title, remindOn, dateText, timeText)
            )
        )
    }
    LaunchedEffect(key) {
        // 等编辑栏滑入（300ms）后再抢焦点，否则宽度还是 0，焦点会丢
        if (memo == null) {
            kotlinx.coroutines.delay(340)
            runCatching { textFocus.requestFocus() }
        }
    }
    LaunchedEffect(refocusSignal) {
        // 未保存提示选择「继续编辑」后把焦点还给编辑区。
        if (refocusSignal > 0) runCatching { textFocus.requestFocus() }
    }

    fun save() {
        if (text.isBlank()) {
            error = "内容不能为空"
            onSaveFailed()
            return
        }
        app.quipo.core.memoTitleError(title.trim())?.let {
            error = it
            onSaveFailed()
            return
        }
        val remindAt = if (!remindOn) null else runCatching {
            LocalDate.parse(dateText.trim())
                .atTime(LocalTime.parse(timeText.trim().ifBlank { "20:00" }))
                .atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
        }.getOrNull()
        if (remindOn && remindAt == null) {
            error = "提醒日期或时间格式不对"
            onSaveFailed()
            return
        }
        // 存储统一 canonical（编辑器 change 时已序列化，这里幂等再保证一次；不自动保存）。
        val canonical = canonicalMemoMarkdown(text.trim())
        if (canonical.isBlank()) {
            error = "内容不能为空"
            onSaveFailed()
            return
        }
        if (memo == null) store.createMemo(canonical, remindAt, title.trim())
        else store.updateMemo(memo, canonical, remindAt, title.trim())
        onSaved()
    }

    // 未保存确认里点「保存」：只处理比进入本编辑器时更新的请求，避免重开时误保存。
    LaunchedEffect(saveRequest) {
        if (saveRequest > lastSaveRequest) {
            lastSaveRequest = saveRequest
            save()
        }
    }

    EditorShell {
        Box(Modifier.qaRect("memo_panel_bar")) {
            PanelBar(if (memo == null) "新建备忘录" else "编辑备忘录", onClose)
        }
        Spacer(Modifier.height(8.dp))
        AppTextField(
            value = title,
            onValueChange = {
                title = it
                error = null
            },
            placeholder = memoDisplayTitle("", text).ifBlank { "可选标题（留空自动从正文生成）" },
            modifier = Modifier.fillMaxWidth(),
            height = 40.dp
        )
        Spacer(Modifier.height(10.dp))
        Box(Modifier.fillMaxWidth().weight(1f).qaRect("memo_editor_body")) {
            MemoMarkdownEditor(
                markdown = text,
                onMarkdownChange = { updated ->
                    text = updated
                    error = null
                },
                documentKey = key,
                modifier = Modifier.fillMaxSize(),
                focusRequester = textFocus
            )
        }
        Spacer(Modifier.height(12.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            SectionLabel("提醒")
            Spacer(Modifier.width(10.dp))
            ToggleChip(if (remindOn) "开" else "不提醒", remindOn, MaterialTheme.colorScheme.primary) {
                remindOn = !remindOn
                error = null
            }
            if (remindOn) {
                Spacer(Modifier.width(8.dp))
                DatePickerField(
                    value = dateText,
                    onValueChange = { dateText = it; error = null },
                    placeholder = "yyyy-MM-dd",
                    modifier = Modifier.width(150.dp)
                )
                Spacer(Modifier.width(6.dp))
                TimePickerField(
                    value = timeText,
                    onValueChange = { timeText = it; error = null },
                    placeholder = "HH:mm",
                    modifier = Modifier.width(120.dp)
                )
            }
        }
        error?.let {
            Spacer(Modifier.height(6.dp))
            Text(it, style = AppType.meta, color = Ink.dangerText)
        }
        Spacer(Modifier.height(12.dp))
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (memo != null) {
                QButton("删除", ButtonRole.DestructiveTrigger, onClick = { confirmDelete = true })
            }
            Spacer(Modifier.weight(1f))
            Box(Modifier.qaRect("memo_cancel")) { ActionButton("取消", false, onClose) }
            Box(Modifier.qaRect("memo_save")) { ActionButton("保存", true) { save() } }
        }
        if (confirmDelete && memo != null) {
            QConfirmDialog(
                title = "删除备忘？",
                message = "「${memoTitle(memo).ifBlank { "备忘" }}」将从本机删除；如需找回，可在撤销提示消失前按 Ctrl+Z。",
                confirmText = "删除",
                cancelText = "取消",
                onConfirm = {
                    confirmDelete = false
                    store.deleteEntity("memo", memo.id)
                    onDeleted()
                    onSaved()
                },
                onDismiss = { confirmDelete = false }
            )
        }
    }
}

// ---------------- 习惯编辑器 ----------------

@Composable
private fun HabitEditorPanel(
    store: Store,
    habit: Merger.Entity?,
    logs: List<Merger.Entity>,
    today: LocalDate,
    saveRequest: Int,
    refocusSignal: Int,
    onClose: () -> Unit,
    onArchive: (Boolean) -> Unit,
    onDeleteHint: (MemoNotice) -> Unit,
    onChanged: () -> Unit,
    onDirtyChange: (Boolean) -> Unit,
    onSaved: () -> Unit,
    onSaveFailed: () -> Unit
) {
    val key = habit?.id ?: "new"
    var name by remember(key) { mutableStateOf(habit?.let { habitName(it) } ?: "") }
    var colorIndex by remember(key) { mutableStateOf(habit?.let { habitColorIndex(it) } ?: 0) }
    var remindOn by remember(key) { mutableStateOf(habit?.let { habitRemindMinute(it) } != null) }
    var remindText by remember(key) {
        mutableStateOf(habit?.let { habitRemindMinute(it) }?.let { formatMinuteOfDay(it) } ?: "08:00")
    }
    var repeatType by remember(key) { mutableStateOf(habit?.let { habitRepeatType(it) } ?: 0) }
    var weekdays by remember(key) { mutableStateOf(habit?.let { habitWeekdays(it) } ?: 0b1111111) }
    var intervalDays by remember(key) { mutableStateOf(habit?.let { habitIntervalDays(it) } ?: 2) }
    var note by remember(key) { mutableStateOf(habit?.let { habitNoteText(it) } ?: "") }
    var error by remember(key) { mutableStateOf<String?>(null) }
    var confirmDelete by remember(key) { mutableStateOf(false) }
    var lastSaveRequest by remember(key) { mutableIntStateOf(saveRequest) }
    val initialDraft = remember(key) { habitDraftOf(habit) }
    val nameFocus = remember { FocusRequester() }
    LaunchedEffect(key) {
        if (habit == null) {
            kotlinx.coroutines.delay(340)
            runCatching { nameFocus.requestFocus() }
        }
    }
    LaunchedEffect(refocusSignal) {
        // 未保存提示选「继续编辑」后把焦点还给名称框（与备忘编辑器一致）。
        if (refocusSignal > 0) runCatching { nameFocus.requestFocus() }
    }
    // 名称/备注/颜色/提醒/重复/周几/间隔任一变化都同步 dirty。
    LaunchedEffect(key, name, colorIndex, remindOn, remindText, repeatType, weekdays, intervalDays, note) {
        onDirtyChange(
            habitEditDirty(
                initialDraft,
                HabitDraft(
                    name = name,
                    colorIndex = colorIndex,
                    remindOn = remindOn,
                    remindText = remindText,
                    repeatType = repeatType,
                    weekdays = weekdays,
                    intervalDays = intervalDays,
                    note = note
                )
            )
        )
    }

    val doneDays = remember(logs, habit?.id) {
        if (habit == null) emptySet()
        else habitLogDays(logs).filter { it.first == habit.id }.map { it.second }.toSet()
    }

    fun save() {
        if (name.isBlank()) {
            error = "名称不能为空"
            onSaveFailed()
            return
        }
        val remindMinute = if (!remindOn) null else parseHabitRemindMinute(remindText)
        if (remindOn && remindMinute == null) {
            error = "提醒时间无效：请输入 00:00–23:59（HH:mm）"
            onSaveFailed()
            return
        }
        val safeNote = note.trim()
        if (codePointLength(safeNote) > HABIT_NOTE_MAX) {
            error = "备注不能超过 $HABIT_NOTE_MAX 个字符（当前 ${codePointLength(safeNote)}）"
            onSaveFailed()
            return
        }
        if (safeNote.any { it.isISOControl() && it != '\n' && it != '\t' }) {
            error = "备注不能包含控制字符"
            onSaveFailed()
            return
        }
        if (habit == null) {
            store.createHabit(
                name = name.trim(),
                colorIndex = colorIndex,
                remindMinute = remindMinute,
                repeatType = repeatType,
                weekdays = weekdays,
                intervalDays = intervalDays,
                note = safeNote
            )
        } else {
            store.updateHabit(
                habit = habit,
                name = name.trim(),
                colorIndex = colorIndex,
                remindMinute = remindMinute,
                repeatType = repeatType,
                weekdays = weekdays,
                intervalDays = intervalDays,
                archived = habitArchived(habit),
                note = safeNote
            )
        }
        onSaved()
    }

    // 未保存确认里点「保存」：只处理比进入本编辑器时更新的请求。
    LaunchedEffect(saveRequest) {
        if (saveRequest > lastSaveRequest) {
            lastSaveRequest = saveRequest
            save()
        }
    }

    EditorShell {
        PanelBar(if (habit == null) "新建习惯" else "编辑习惯", onClose)
        Spacer(Modifier.height(12.dp))
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState())) {
            AppTextField(
                value = name,
                onValueChange = { name = it; error = null },
                placeholder = "比如 阅读 30 分钟",
                modifier = Modifier.fillMaxWidth().focusRequester(nameFocus),
                height = 44.dp,
                textStyle = AppType.section.copy(fontSize = 16.sp)
            )
            Spacer(Modifier.height(16.dp))
            SectionLabel("颜色")
            Spacer(Modifier.height(7.dp))
            (0 until Palette.size).chunked(10).forEach { row ->
                Row(horizontalArrangement = Arrangement.spacedBy(7.dp)) {
                    row.forEach { index ->
                        Box(
                            Modifier.size(26.dp).clip(CircleShape)
                                .background(Palette.color(index))
                                .border(
                                    if (index == colorIndex) 2.dp else 0.dp,
                                    Ink.ink,
                                    CircleShape
                                )
                                .clickable { colorIndex = index },
                            contentAlignment = Alignment.Center
                        ) {
                            if (index == colorIndex) {
                                Text("✓", style = AppType.micro, color = Palette.textOn(index))
                            }
                        }
                    }
                }
                Spacer(Modifier.height(7.dp))
            }
            Spacer(Modifier.height(6.dp))
            SectionLabel("备注（可选）")
            Spacer(Modifier.height(7.dp))
            AppTextField(
                value = note,
                onValueChange = { note = it; error = null },
                placeholder = "纯文本备注，可多行；${HABIT_NOTE_MAX} 字以内",
                modifier = Modifier.fillMaxWidth(),
                height = 74.dp,
                singleLine = false
            )
            Text(
                "${codePointLength(note.trim())}/$HABIT_NOTE_MAX",
                style = AppType.micro,
                color = if (codePointLength(note.trim()) > HABIT_NOTE_MAX) Ink.dangerText else Ink.faint,
                modifier = Modifier.padding(top = 3.dp)
            )
            Spacer(Modifier.height(6.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                SectionLabel("提醒时间")
                Spacer(Modifier.width(10.dp))
                ToggleChip(if (remindOn) "开" else "不提醒", remindOn, MaterialTheme.colorScheme.primary) {
                    remindOn = !remindOn
                }
                if (remindOn) {
                    Spacer(Modifier.width(8.dp))
                    TimePickerField(
                        value = remindText,
                        onValueChange = { remindText = it; error = null },
                        placeholder = "HH:mm",
                        modifier = Modifier.width(120.dp)
                    )
                }
            }
            Spacer(Modifier.height(8.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                SectionLabel("开始日")
                Spacer(Modifier.width(10.dp))
                // 只读展示：新建保存后记为今天，已有习惯读存储值。
                val startDay = habit?.let { habitStartEpochDay(it) } ?: today.toEpochDay()
                Text(
                    if (startDay > 0) {
                        LocalDate.ofEpochDay(startDay)
                            .format(DateTimeFormatter.ofPattern("yyyy年M月d日"))
                    } else {
                        "未记录"
                    },
                    style = AppType.body,
                    color = Ink.muted
                )
                Spacer(Modifier.width(8.dp))
                Text("只读，不提供修改", style = AppType.micro, color = Ink.faint)
            }
            Spacer(Modifier.height(16.dp))
            SectionLabel("重复")
            Spacer(Modifier.height(7.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                ToggleChip("每周固定几天", repeatType == 0, MaterialTheme.colorScheme.primary) { repeatType = 0 }
                ToggleChip("每隔 N 天", repeatType == 1, MaterialTheme.colorScheme.primary) { repeatType = 1 }
            }
            Spacer(Modifier.height(9.dp))
            if (repeatType == 0) {
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    listOf("一", "二", "三", "四", "五", "六", "日").forEachIndexed { index, label ->
                        val on = (weekdays shr index) and 1 == 1
                        Box(
                            Modifier.size(34.dp).clip(CircleShape)
                                .background(if (on) MaterialTheme.colorScheme.primary.copy(alpha = 0.20f) else Ink.surfaceHigh)
                                .border(
                                    1.dp,
                                    if (on) MaterialTheme.colorScheme.primary.copy(alpha = 0.6f) else Ink.outline,
                                    CircleShape
                                )
                                .clickable {
                                    weekdays = if (on) weekdays and (1 shl index).inv()
                                    else weekdays or (1 shl index)
                                },
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                label,
                                style = AppType.meta,
                                color = if (on) MaterialTheme.colorScheme.primary else Ink.muted
                            )
                        }
                    }
                }
            } else {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("每隔", style = AppType.body, color = Ink.muted)
                    Spacer(Modifier.width(8.dp))
                    QButton(
                        "−", ButtonRole.Stepper,
                        onClick = { intervalDays = (intervalDays - 1).coerceAtLeast(1) },
                        enabled = intervalDays > 1
                    )
                    Text(
                        "$intervalDays",
                        style = AppType.section,
                        color = Ink.ink,
                        modifier = Modifier.padding(horizontal = 14.dp)
                    )
                    QButton(
                        "＋", ButtonRole.Stepper,
                        onClick = { intervalDays = (intervalDays + 1).coerceAtMost(90) },
                        enabled = intervalDays < 90
                    )
                    Spacer(Modifier.width(8.dp))
                    Text("天", style = AppType.body, color = Ink.muted)
                }
            }

            Spacer(Modifier.height(18.dp))
            SectionLabel("近 30 天打卡")
            Spacer(Modifier.height(7.dp))
            if (habit != null) {
                val startDay = today.toEpochDay() - 29
                (0 until 3).forEach { rowIndex ->
                    Row(horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                        repeat(10) { colIndex ->
                            val epoch = startDay + rowIndex * 10 + colIndex
                            val date = LocalDate.ofEpochDay(epoch)
                            val done = epoch in doneDays
                            val legal = habitCheckInError(habit, date, today) == null
                            Box(
                                Modifier.size(30.dp).clip(RoundedCornerShape(7.dp))
                                    .background(
                                        when {
                                            done -> MaterialTheme.colorScheme.primary.copy(alpha = 0.28f)
                                            date == today -> Ink.surfaceHover
                                            !legal -> Ink.surface.copy(alpha = 0.5f)
                                            else -> Ink.surfaceHigh
                                        }
                                    )
                                    .border(
                                        1.dp,
                                        if (done) MaterialTheme.colorScheme.primary.copy(alpha = 0.6f) else Ink.outline,
                                        RoundedCornerShape(7.dp)
                                    )
                                    .clickable(enabled = legal) {
                                        try {
                                            store.setHabitDone(habit.id, epoch, !done, today)
                                            error = null
                                        } catch (e: IllegalArgumentException) {
                                            error = e.message
                                        }
                                        onChanged()
                                    },
                                contentAlignment = Alignment.Center
                            ) {
                                Text(
                                    "${date.dayOfMonth}",
                                    style = AppType.micro,
                                    color = if (done) MaterialTheme.colorScheme.primary else Ink.faint
                                )
                            }
                        }
                    }
                    Spacer(Modifier.height(5.dp))
                }
            } else {
                Text("保存后可以在这里补打卡", style = AppType.micro, color = Ink.faint)
            }

            error?.let {
                Spacer(Modifier.height(8.dp))
                Text(it, style = AppType.meta, color = Ink.dangerText)
            }
            Spacer(Modifier.height(12.dp))
        }
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (habit != null) {
                Text(
                    if (habitArchived(habit)) "启用" else "停用",
                    style = AppType.meta,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier
                        .clip(RoundedCornerShape(8.dp))
                        .clickable { onArchive(!habitArchived(habit)) }
                        .padding(horizontal = 8.dp, vertical = 5.dp)
                )
                QButton("删除", ButtonRole.DestructiveTrigger, onClick = { confirmDelete = true })
            }
            Spacer(Modifier.weight(1f))
            ActionButton("取消", false, onClose)
            ActionButton("保存", true) { save() }
        }
        if (confirmDelete && habit != null) {
            QConfirmDialog(
                title = "删除习惯？",
                message = "「${habit.data["name"]?.toString() ?: "习惯"}」及其全部打卡记录将被删除；删除后可按 Ctrl+Z 撤销。",
                confirmText = "删除",
                cancelText = "取消",
                onConfirm = {
                    confirmDelete = false
                    store.deleteHabit(habit.id)
                    onDeleteHint(
                        MemoNotice(
                            "已删除习惯「${habitName(habit)}」，可按 Ctrl+Z 撤销",
                            MemoNoticeUndo.Global
                        )
                    )
                    onSaved()
                },
                onDismiss = { confirmDelete = false }
            )
        }
    }
}
