package app.quipo.ui.memo

import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.rememberSplineBasedDecay
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.staggeredgrid.LazyVerticalStaggeredGrid
import androidx.compose.foundation.lazy.staggeredgrid.StaggeredGridCells
import androidx.compose.foundation.lazy.staggeredgrid.items
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Check
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.quipo.data.Habit
import app.quipo.data.HabitLog
import app.quipo.data.Memo
import app.quipo.domain.formatMinuteOfDay
import app.quipo.domain.isDueOn
import app.quipo.domain.repeatLabel
import app.quipo.domain.markdown.memoDisplayTitle
import app.quipo.domain.markdown.memoSummary
import app.quipo.ui.components.CircleCheck
import app.quipo.ui.components.SelectionActionBar
import app.quipo.ui.components.SelectionCheck
import app.quipo.ui.components.SelectionTopBar
import app.quipo.ui.theme.ListPalette
import app.quipo.ui.theme.Space
import app.quipo.ui.theme.compositeOver
import app.quipo.ui.theme.ensureContrast
import java.time.LocalDate
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * 备忘页：上半是习惯（日期条 + 当天习惯），下半是备忘录卡片流，各占一半。
 */
@Composable
fun MemoScreen(
    habits: List<Habit>,
    archivedHabits: List<Habit> = emptyList(),
    logs: List<HabitLog>,
    memos: List<Memo>,
    onToggleHabit: (habitId: Long, epochDay: Long) -> Unit,
    onSetHabitArchived: (habitId: Long, archived: Boolean) -> Unit = { _, _ -> },
    onOpenHabit: (Habit?) -> Unit,
    onOpenMemo: (Memo?) -> Unit,
    modifier: Modifier = Modifier,
    // ---------------- 多选批量（习惯 / 备忘录两种多选互斥） ----------------
    onSetHabitsDone: (ids: Collection<Long>, epochDay: Long, done: Boolean) -> Unit = { _, _, _ -> },
    onDeleteHabits: (ids: Collection<Long>) -> Unit = {},
    /** 单条删除（已停用管理区用）；保留现有 F05 撤销条。 */
    onDeleteHabit: (id: Long) -> Unit = {},
    onDeleteMemos: (ids: Collection<Long>) -> Unit = {},
    /** 底部浮动操作条离屏幕底部的留白：有 dock 时 96dp（与日程页一致），无 dock 时 16dp。 */
    bottomInset: Dp = 96.dp
) {
    val doneKeys = remember(logs) { logs.map { it.habitId to it.epochDay }.toHashSet() }

    /*
     * 多选状态放在页面本地（不 saveable）：离开备忘页 composable 即销毁 → 自动退出多选，
     * 也不会和日程页的任务选择集（vm.selectedIds）混在一起。
     */
    var selection by remember { mutableStateOf(MemoSelection()) }
    val habitSelectionIds = selection.idsOf(MemoSelectKind.HABIT)
    val memoSelectionIds = selection.idsOf(MemoSelectKind.MEMO)
    val selectionMode = selection.active
    var confirmBatchDelete by remember { mutableStateOf(false) }
    var showArchivedHabits by remember { mutableStateOf(false) }
    var archivedDeleteTarget by remember { mutableStateOf<Habit?>(null) }

    BackHandler(enabled = selectionMode) { selection = selection.clear() }

    /*
     * 日期条是屏宽 7 等份的连续横向卷轴（无级滑动）：
     * - 初始今天居中（左右各露 3 天）；拖动连续跟手，松手带惯性并轻吸附到最近一天居中；
     * - 只有居中（或过渡中相邻）的一两天放大，其余日期统一基础大小（顶部对齐：星期一行齐平，大的向下长）；
     * - 可滚动范围：最早一条习惯记录的前 3 天（无记录 = 今天前 3 天）到今天的后 3 天；点可居中的一天会动画滚到正中；
     * - 选中的就是居中那一天，下面习惯列表与「今天 x/y」跟着它走。
     */
    val today = app.quipo.ui.repeat.LocalToday.current
    val earliestLogDay = remember(logs) { logs.minOfOrNull { it.epochDay } }
    val carouselBounds = remember(today, earliestLogDay) {
        memoCarouselDayBounds(today.toEpochDay(), earliestLogDay)
    }
    // 中心只能在最早记录~今天内停（无记录时只有今天）；可见范围是「最早记录-3~今天+3」，保证 7 列始终填满。
    val centerBounds = remember(today, earliestLogDay) {
        memoCarouselCenterBounds(today.toEpochDay().toInt(), earliestLogDay?.toInt())
    }
    var selectedEpochDay by rememberSaveable { mutableLongStateOf(today.toEpochDay()) }
    val selected = LocalDate.ofEpochDay(selectedEpochDay)
    val onSelectDate: (LocalDate) -> Unit = { date ->
        selectedEpochDay = date.toEpochDay()
        // 习惯多选的作用域是「当前选中日期」：日期一变就清空，避免选中项不在列表里
        if (selection.kind == MemoSelectKind.HABIT) selection = selection.clear()
    }
    // 习惯多选期间日期条禁用（拖拽/点选都不响应），日期不会在选中过程中变化
    val dateStripEnabled = selection.kind != MemoSelectKind.HABIT

    BoxWithConstraints(modifier.fillMaxSize()) {
        val isWide = maxWidth >= 720.dp
        Column(Modifier.fillMaxSize()) {
            // ---------- 标题 ----------
            val dueToday = habits.filter { it.isDueOn(selected) }
            val doneToday = dueToday.filter { (it.id to selected.toEpochDay()) in doneKeys }
            val habitsAllSelected = dueToday.isNotEmpty() && dueToday.all { it.id in habitSelectionIds }
            val memosAllSelected = memos.isNotEmpty() && memos.all { it.id in memoSelectionIds }
            val allSelected =
                if (selection.kind == MemoSelectKind.HABIT) habitsAllSelected else memosAllSelected

            /*
             * 多选时标题区换成 SelectionTopBar；量下普通标题的高度做最小高度，
             * 进出多选时下面的列表不会因为标题变矮而跳一下。
             */
            var titleHeightPx by remember { mutableIntStateOf(0) }
            val density = LocalDensity.current
            Column(Modifier.fillMaxWidth()) {
                if (selectionMode) {
                    Box(
                        Modifier
                            .heightIn(min = with(density) { titleHeightPx.toDp() })
                            .padding(horizontal = Space.pageGutter)
                    ) {
                        SelectionTopBar(
                            selectedCount = selection.ids.size,
                            allSelected = allSelected,
                            onExit = { selection = selection.clear() },
                            onToggleSelectAll = {
                                selection = when {
                                    !selectionMode -> selection
                                    selection.kind == MemoSelectKind.HABIT ->
                                        if (habitsAllSelected) selection.clear()
                                        else selection.selectAll(MemoSelectKind.HABIT, dueToday.map { it.id })
                                    else ->
                                        if (memosAllSelected) selection.clear()
                                        else selection.selectAll(MemoSelectKind.MEMO, memos.map { it.id })
                                }
                            }
                        )
                    }
                } else {
                    Column(
                        Modifier
                            .fillMaxWidth()
                            .onSizeChanged { titleHeightPx = it.height }
                            .padding(start = Space.pageGutter, end = Space.s, top = Space.pageTop)
                    ) {
                        Text(
                            text = "备忘",
                            style = MaterialTheme.typography.displaySmall,
                            color = MaterialTheme.colorScheme.onBackground
                        )
                        Text(
                            text = "习惯与随手记",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }

            if (isWide) {
                // 宽屏：日期条属于习惯那一栏并居中，左右两栏同顶对齐
                Row(Modifier.weight(1f).fillMaxWidth()) {
                    Column(
                        Modifier
                            .weight(0.382f)
                            .fillMaxHeight()
                            .padding(top = Space.s)
                    ) {
                        DateStrip(
                            habits = habits,
                            doneKeys = doneKeys,
                            bounds = carouselBounds,
                            centerBounds = centerBounds,
                            selected = selected,
                            onSelect = onSelectDate,
                            enabled = dateStripEnabled
                        )
                        SectionRow(
                            title = if (selected == today) "今天"
                            else "${selected.monthValue}月${selected.dayOfMonth}日",
                            trailing = "${doneToday.size}/${dueToday.size}"
                        )
                    HabitList(
                        habits = dueToday,
                        doneKeys = doneKeys,
                        selected = selected,
                        onToggleHabit = onToggleHabit,
                        onOpenHabit = onOpenHabit,
                        modifier = Modifier.weight(1f),
                        selectionIds = habitSelectionIds,
                        onLongPress = { selection = selection.start(MemoSelectKind.HABIT, it.id) },
                        onToggleSelect = { selection = selection.toggle(MemoSelectKind.HABIT, it.id) },
                        bottomPadding = if (selectionMode) 72.dp else 0.dp
                    )
                    ArchivedHabitsEntry(archivedHabits.size) { showArchivedHabits = true }
                    }
                    Box(
                        Modifier
                            .width(1.dp)
                            .fillMaxHeight()
                            .background(MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
                    )
                    Column(
                        Modifier
                            .weight(0.618f)
                            .fillMaxHeight()
                            .padding(top = Space.s)
                    ) {
                        SectionRow(title = "备忘录", trailing = "${memos.size} 条")
                        MemoGrid(
                            memos = memos,
                            onOpenMemo = onOpenMemo,
                            columns = 4,
                            modifier = Modifier.weight(1f),
                            selectionIds = memoSelectionIds,
                            onLongPress = { selection = selection.start(MemoSelectKind.MEMO, it.id) },
                            onToggleSelect = { selection = selection.toggle(MemoSelectKind.MEMO, it.id) },
                            bottomPadding = if (selectionMode) 72.dp else 0.dp
                        )
                    }
                }
            } else {
                // 手机：日期条横跨整宽，习惯区固定 5 行，下面接备忘录
                DateStrip(
                    habits = habits,
                    doneKeys = doneKeys,
                    bounds = carouselBounds,
                    centerBounds = centerBounds,
                    selected = selected,
                    onSelect = onSelectDate,
                    enabled = dateStripEnabled
                )
                Column(Modifier.heightIn(max = HabitRowHeight * 5)) {
                    SectionRow(
                        title = if (selected == today) "今天"
                        else "${selected.monthValue}月${selected.dayOfMonth}日",
                        trailing = "${doneToday.size}/${dueToday.size}"
                    )
                    HabitList(
                        habits = dueToday,
                        doneKeys = doneKeys,
                        selected = selected,
                        onToggleHabit = onToggleHabit,
                        onOpenHabit = onOpenHabit,
                        selectionIds = habitSelectionIds,
                        onLongPress = { selection = selection.start(MemoSelectKind.HABIT, it.id) },
                        onToggleSelect = { selection = selection.toggle(MemoSelectKind.HABIT, it.id) }
                    )
                    ArchivedHabitsEntry(archivedHabits.size) { showArchivedHabits = true }
                }
                HorizontalDivider(
                    modifier = Modifier.padding(horizontal = Space.pageGutter),
                    thickness = 1.dp,
                    color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f)
                )
                Column(Modifier.weight(1f)) {
                    SectionRow(title = "备忘录", trailing = "${memos.size} 条")
                    MemoGrid(
                        memos = memos,
                        onOpenMemo = onOpenMemo,
                        modifier = Modifier.weight(1f),
                        selectionIds = memoSelectionIds,
                        onLongPress = { selection = selection.start(MemoSelectKind.MEMO, it.id) },
                        onToggleSelect = { selection = selection.toggle(MemoSelectKind.MEMO, it.id) },
                        bottomPadding = if (selectionMode) 72.dp else 0.dp
                    )
                }
            }
        }

        // ---------- 多选：底部浮动操作条（dock 上方）+ 批量删除确认 ----------
        if (selectionMode) {
            val selectedEpochDay = selected.toEpochDay()
            val allDone = habitsAllDone(habitSelectionIds, doneKeys, selectedEpochDay)
            SelectionActionBar(
                allDone = allDone,
                onSetDone = {
                    onSetHabitsDone(habitSelectionIds, selectedEpochDay, !allDone)
                },
                onMove = {},
                onDelete = { confirmBatchDelete = true },
                // 混合选择时也明确显示“全部完成/全部取消”，不只按 allDone 切换“完成/取消完成”
                explicitDoneLabels = true,
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .navigationBarsPadding()
                    .padding(bottom = bottomInset),
                showSetDone = selection.kind == MemoSelectKind.HABIT,
                showMove = false
            )
        }

        if (confirmBatchDelete) {
            val isHabit = selection.kind == MemoSelectKind.HABIT
            val count = selection.ids.size
            val ids = selection.ids
            AlertDialog(
                onDismissRequest = { confirmBatchDelete = false },
                title = { Text(if (isHabit) "删除所选 $count 个习惯？" else "删除所选 $count 条备忘录？") },
                text = {
                    Text(if (isHabit) "历史打卡记录也会一并删除；删除后可在撤销条里整体恢复。" else "删除后可在撤销条里恢复。")
                },
                confirmButton = {
                    TextButton(onClick = {
                        confirmBatchDelete = false
                        if (isHabit) onDeleteHabits(ids) else onDeleteMemos(ids)
                        selection = selection.clear()
                    }) {
                        Text("删除", color = MaterialTheme.colorScheme.error)
                    }
                },
                dismissButton = {
                    TextButton(onClick = { confirmBatchDelete = false }) { Text("取消") }
                }
            )
        }

        if (showArchivedHabits) {
            AlertDialog(
                onDismissRequest = { showArchivedHabits = false },
                title = { Text("已停用的习惯") },
                text = {
                    if (archivedHabits.isEmpty()) {
                        Text("没有已停用的习惯")
                    } else {
                        Column(
                            Modifier
                                .heightIn(max = 360.dp)
                                .verticalScroll(rememberScrollState())
                        ) {
                            Text(
                                text = "停用只暂停提醒并保留打卡记录，不是任务归档。",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(bottom = Space.xs)
                            )
                            archivedHabits.forEach { habit ->
                                Column(Modifier.padding(vertical = Space.xxs)) {
                                    Text(
                                        habit.name,
                                        style = MaterialTheme.typography.bodyMedium
                                    )
                                    Row(
                                        Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.End
                                    ) {
                                        TextButton(onClick = {
                                            showArchivedHabits = false
                                            onOpenHabit(habit)
                                        }) {
                                            Text("编辑")
                                        }
                                        TextButton(onClick = { onSetHabitArchived(habit.id, false) }) {
                                            Text("启用")
                                        }
                                        TextButton(onClick = { archivedDeleteTarget = habit }) {
                                            Text("删除", color = MaterialTheme.colorScheme.error)
                                        }
                                    }
                                }
                            }
                        }
                    }
                },
                confirmButton = {
                    TextButton(onClick = { showArchivedHabits = false }) { Text("关闭") }
                }
            )
        }

        archivedDeleteTarget?.let { target ->
            AlertDialog(
                onDismissRequest = { archivedDeleteTarget = null },
                title = { Text("删除这个已停用的习惯？") },
                text = {
                    Text("「${target.name}」的历史打卡记录也会一并删除；删除后可在撤销条里恢复。")
                },
                confirmButton = {
                    TextButton(onClick = {
                        archivedDeleteTarget = null
                        // 同时关掉管理对话框：撤销条在主界面，被带 scrim 的对话框盖住就点不到。
                        showArchivedHabits = false
                        onDeleteHabit(target.id)
                    }) {
                        Text("删除", color = MaterialTheme.colorScheme.error)
                    }
                },
                dismissButton = {
                    TextButton(onClick = { archivedDeleteTarget = null }) { Text("取消") }
                }
            )
        }
    }
}

@Composable
private fun ArchivedHabitsEntry(count: Int, onClick: () -> Unit) {
    if (count <= 0) return
    TextButton(onClick = onClick, modifier = Modifier.padding(horizontal = Space.s)) {
        Text("已停用（$count）")
    }
}

/**
 * 日期条：屏宽 7 等份的**连续横向卷轴**（无级滑动，不按页翻）。
 *
 * - 拖动跟手：手指移多少，日期带就移多少；松手后惯性滑行，再轻吸附到最近一天居中；
 * - 大小：离中心 < 1 格的那一两天放大（居中 1.0、过渡时两相邻日各一半），其余统一基础大小 0.94；
 *   所有日期顶部对齐（星期一行齐平），两端会半露相邻日期；
 * - 可见日期范围是 [bounds]（最早记录前 3 天 ~ 今天后 3 天），但中心只能停在 [centerBounds]
 *   （最早记录 ~ 今天）：窗口永远 7 列填满，边界日期只做上下文、不能滑到中心/点选；
 * - 停稳后居中那天 = 选中日，由父级 [selected] 持有；拖动/停稳/点击中心范围内日期时通过 [onSelect] 通知。
 *
 * 滑动坐标用 [anchorDay]（上次停稳时的选中日）+ [offsetPx]（相对锚点内容向左的位移，手指左滑为正），
 * 中心连续位置 = anchorDay + offsetPx / 格宽；白天居中时为整数。
 */
@Composable
private fun DateStrip(
    habits: List<Habit>,
    doneKeys: Set<Pair<Long, Long>>,
    bounds: IntRange,
    centerBounds: IntRange,
    selected: LocalDate,
    onSelect: (LocalDate) -> Unit,
    /** 习惯多选期间禁用：拖拽与点选都不响应，避免选中过程中切换日期。 */
    enabled: Boolean = true
) {
    val scope = rememberCoroutineScope()
    val decay = rememberSplineBasedDecay<Float>()
    // 状态用 State 对象持有：draggable / 动画协程中始终读写同一个实例，避免闭包拿到旧快照。
    val anchorDay = rememberSaveable { mutableIntStateOf(selected.toEpochDay().toInt()) }
    val offsetPx = remember { mutableFloatStateOf(0f) }
    val moveJob = remember { mutableStateOf<Job?>(null) }
    val latestSelected by rememberUpdatedState(selected)
    val latestOnSelect by rememberUpdatedState(onSelect)

    BoxWithConstraints(
        Modifier
            .fillMaxWidth()
            .height(DateStripHeight)
            .clipToBounds()
    ) {
        val slotPx = constraints.maxWidth / MEMO_CAROUSEL_SLOTS.toFloat()
        val slotDp = maxWidth / MEMO_CAROUSEL_SLOTS
        val halfWidthDp = maxWidth / 2
        val rawCenterPos = memoCarouselCenterPos(anchorDay.intValue, offsetPx.floatValue, slotPx)
        val centerPos = memoCarouselClampCenterPos(rawCenterPos, centerBounds)
        val visibleRange = memoCarouselVisibleRangeInBounds(centerPos, bounds)

        fun clampOffset(rawOffset: Float, anchor: Int): Float {
            val raw = memoCarouselCenterPos(anchor, rawOffset, slotPx)
            val clamped = memoCarouselClampCenterPos(raw, centerBounds)
            return (clamped - anchor) * slotPx
        }

        // 记录/上下限变化（最早记录出现、记录被删）时，把卷轴与选中日夹回可滚动范围。
        LaunchedEffect(bounds, centerBounds) {
            moveJob.value?.cancel()
            moveJob.value = null
            val anchor = anchorDay.intValue.coerceIn(centerBounds.first, centerBounds.last)
            anchorDay.intValue = anchor
            offsetPx.floatValue = clampOffset(offsetPx.floatValue, anchor)
            if (latestSelected.toEpochDay().toInt() !in centerBounds) {
                latestOnSelect(LocalDate.ofEpochDay(anchor.toLong()))
            }
        }

        // 重新计算「离中心最近的一天」，变化时通知父级（避免把旧 selected 捕获进长生命周期闭包）。
        fun reportNearest() {
            val nowCenter = memoCarouselClampCenterPos(
                memoCarouselCenterPos(anchorDay.intValue, offsetPx.floatValue, slotPx),
                centerBounds
            )
            val nearest = memoCarouselNearestDay(nowCenter).coerceIn(centerBounds.first, centerBounds.last)
            if (nearest != latestSelected.toEpochDay().toInt()) {
                latestOnSelect(LocalDate.ofEpochDay(nearest.toLong()))
            }
        }

        val dragState = rememberDraggableState { delta ->
            offsetPx.floatValue = clampOffset(offsetPx.floatValue - delta, anchorDay.intValue)
            reportNearest()
        }

        // 松手：spline 惯性滑行 → 轻吸附到最近一天居中 → 重设锚点。
        fun settle(velocity: Float) {
            moveJob.value?.cancel()
            moveJob.value = scope.launch {
                val anchor = anchorDay.intValue
                val anim = Animatable(offsetPx.floatValue)
                // 手指右滑（velocity > 0）→ 内容向右 → offsetPx 减小
                anim.animateDecay(initialVelocity = -velocity, animationSpec = decay) {
                    offsetPx.floatValue = clampOffset(value, anchor)
                    reportNearest()
                }
                val settledCenter = memoCarouselClampCenterPos(
                    memoCarouselCenterPos(anchor, offsetPx.floatValue, slotPx),
                    centerBounds
                )
                val targetDay = memoCarouselNearestDay(settledCenter).coerceIn(centerBounds.first, centerBounds.last)
                val targetOffset = memoCarouselOffsetForDay(anchor, targetDay, slotPx)
                anim.animateTo(
                    targetValue = targetOffset,
                    animationSpec = spring(
                        dampingRatio = Spring.DampingRatioNoBouncy,
                        stiffness = Spring.StiffnessMediumLow
                    )
                ) {
                    offsetPx.floatValue = clampOffset(value, anchor)
                    reportNearest()
                }
                anchorDay.intValue = targetDay
                offsetPx.floatValue = 0f
                if (latestSelected.toEpochDay().toInt() != targetDay) {
                    latestOnSelect(LocalDate.ofEpochDay(targetDay.toLong()))
                }
            }
        }

        // 点某天：立即选中并把那天滚到正中（不把中间经过的日期报成选中日）。
        fun animateToDay(day: Int) {
            if (day !in centerBounds) return
            val targetDay = day.coerceIn(centerBounds.first, centerBounds.last)
            moveJob.value?.cancel()
            if (targetDay != latestSelected.toEpochDay().toInt()) {
                latestOnSelect(LocalDate.ofEpochDay(targetDay.toLong()))
            }
            moveJob.value = scope.launch {
                val anchor = anchorDay.intValue
                val anim = Animatable(offsetPx.floatValue)
                anim.animateTo(
                    targetValue = memoCarouselOffsetForDay(anchor, targetDay, slotPx),
                    animationSpec = tween(durationMillis = 240)
                ) {
                    offsetPx.floatValue = value
                }
                anchorDay.intValue = targetDay
                offsetPx.floatValue = 0f
            }
        }

        Box(
            Modifier
                .fillMaxSize()
                .draggable(
                    state = dragState,
                    orientation = Orientation.Horizontal,
                    enabled = enabled,
                    onDragStarted = {
                        moveJob.value?.cancel()
                        moveJob.value = null
                    },
                    onDragStopped = { velocity -> settle(velocity) }
                )
        ) {
            for (day in visibleRange) {
                val date = LocalDate.ofEpochDay(day.toLong())
                val dist = memoCarouselSlotOffset(centerPos, day)
                val scale = memoCarouselScale(dist)
                val due = habits.filter { it.isDueOn(date) }
                val done = due.filter { (it.id to day.toLong()) in doneKeys }
                Box(
                    modifier = Modifier
                        .width(slotDp)
                        .fillMaxHeight()
                        .offset(x = halfWidthDp + slotDp * dist - slotDp / 2f)
                        .graphicsLayer {
                            scaleX = scale
                            scaleY = scale
                            // 顶部对齐：星期一行齐平，数字/圆环向下放大（不上下漂）
                            transformOrigin = TransformOrigin(0.5f, 0f)
                        },
                    contentAlignment = Alignment.TopCenter
                ) {
                    DayPill(
                        date = date,
                        dueHabits = due,
                        doneHabits = done,
                        selected = date == selected,
                        enabled = enabled && day in centerBounds,
                        onClick = { animateToDay(day) },
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            }
        }
    }
}

/** 日期条高度：中心日期最大（含选中底色 ≈ 68dp）留一点余量。 */
private val DateStripHeight = 76.dp
/** 习惯列表：可滚动，不够高时按内容自适应。 */
@Composable
private fun HabitList(
    habits: List<Habit>,
    doneKeys: Set<Pair<Long, Long>>,
    selected: LocalDate,
    onToggleHabit: (Long, Long) -> Unit,
    onOpenHabit: (Habit?) -> Unit,
    modifier: Modifier = Modifier,
    /** 习惯多选态下已选中的习惯 id；非空即多选态。 */
    selectionIds: Set<Long> = emptySet(),
    onLongPress: (Habit) -> Unit = {},
    onToggleSelect: (Habit) -> Unit = {},
    /** 多选时给列表底部多留一截，避免最后一行被浮动操作条盖住。 */
    bottomPadding: Dp = 0.dp
) {
    if (habits.isEmpty()) {
        Box(modifier.fillMaxWidth().padding(horizontal = Space.pageGutter)) {
            Text(
                text = "还没有习惯，点右下角 ＋ 新建",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        return
    }
    Box(modifier.fillMaxWidth().clipToBounds()) {
        Column(
            Modifier
                .verticalScroll(rememberScrollState())
                .padding(horizontal = Space.pageGutter)
                .padding(bottom = Space.m + bottomPadding)
        ) {
            habits.forEach { habit ->
                HabitRow(
                    habit = habit,
                    done = (habit.id to selected.toEpochDay()) in doneKeys,
                    selected = habit.id in selectionIds,
                    selectionMode = selectionIds.isNotEmpty(),
                    onToggle = { onToggleHabit(habit.id, selected.toEpochDay()) },
                    onClick = { onOpenHabit(habit) },
                    onLongPress = { onLongPress(habit) },
                    onToggleSelect = { onToggleSelect(habit) }
                )
            }
        }
        Box(
            Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                .height(20.dp)
                .background(
                    Brush.verticalGradient(
                        listOf(Color.Transparent, MaterialTheme.colorScheme.background)
                    )
                )
        )
    }
}

/** 备忘录瀑布流。 */
@Composable
private fun MemoGrid(
    memos: List<Memo>,
    onOpenMemo: (Memo?) -> Unit,
    columns: Int = 2,
    modifier: Modifier = Modifier,
    /** 备忘录多选态下已选中的备忘录 id；非空即多选态。 */
    selectionIds: Set<Long> = emptySet(),
    onLongPress: (Memo) -> Unit = {},
    onToggleSelect: (Memo) -> Unit = {},
    /** 多选时给瀑布流底部多留一截，避免最后一张卡被浮动操作条盖住。 */
    bottomPadding: Dp = 0.dp
) {
    LazyVerticalStaggeredGrid(
        columns = StaggeredGridCells.Fixed(columns),
        contentPadding = PaddingValues(
            start = Space.pageGutter,
            end = Space.pageGutter,
            top = 0.dp,
            bottom = Space.listBottom + bottomPadding
        ),
        horizontalArrangement = Arrangement.spacedBy(Space.s),
        verticalItemSpacing = Space.s,
        modifier = modifier.fillMaxWidth()
    ) {
        item { NewMemoCard(onClick = { onOpenMemo(null) }) }
        items(memos, key = { it.id }) { memo ->
            MemoCard(
                memo = memo,
                selected = memo.id in selectionIds,
                selectionMode = selectionIds.isNotEmpty(),
                onClick = { onOpenMemo(memo) },
                onLongPress = { onLongPress(memo) },
                onToggleSelect = { onToggleSelect(memo) }
            )
        }
    }
}
/** 区块标题：左边名字，右边计数。 */
@Composable
private fun SectionRow(title: String, trailing: String) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = Space.pageGutter, vertical = Space.xxs),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = title,
            style = MaterialTheme.typography.titleSmall,
            color = MaterialTheme.colorScheme.onSurface
        )
        Spacer(Modifier.width(Space.xs))
        Text(
            text = trailing,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Spacer(Modifier.weight(1f))
    }
}

/** 日期格：星期 + 日数，外面一圈"完成进度环"。 */
@Composable
private fun DayPill(
    date: LocalDate,
    dueHabits: List<Habit>,
    doneHabits: List<Habit>,
    selected: Boolean,
    enabled: Boolean = true,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val isToday = date == app.quipo.ui.repeat.LocalToday.current
    val weekday = listOf("一", "二", "三", "四", "五", "六", "日")[date.dayOfWeek.value - 1]
    val ringSize = 36.dp
    val dateLabel = buildString {
        append("${date.monthValue}月${date.dayOfMonth}日 周$weekday")
        if (dueHabits.isNotEmpty()) append("，完成 ${doneHabits.size}/${dueHabits.size}")
        if (isToday) append("，今天")
    }

    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        modifier = modifier
            // 日期格宽约 46dp、高约 66dp；用 selectable 让读屏和 uiautomator 能识别选中态
            .selectable(
                selected = selected,
                enabled = enabled,
                role = Role.RadioButton,
                onClick = onClick
            )
            .semantics { contentDescription = dateLabel }
            .padding(vertical = Space.xxs)
    ) {
        Text(
            text = weekday,
            style = MaterialTheme.typography.labelSmall,
            color = if (isToday) ensureContrast(
                MaterialTheme.colorScheme.primary,
                MaterialTheme.colorScheme.background
            )
            else MaterialTheme.colorScheme.onSurfaceVariant
        )
        Spacer(Modifier.height(2.dp))
        Box(contentAlignment = Alignment.Center) {
            if (selected) {
                Box(
                    Modifier
                        .size(ringSize + 10.dp)
                        .background(
                            MaterialTheme.colorScheme.primary.copy(alpha = 0.14f),
                            CircleShape
                        )
                )
            }
            HabitRing(
                dueHabits = dueHabits,
                doneHabitIds = doneHabits.map { it.id }.toSet(),
                size = ringSize,
                stroke = 3.5.dp,
                trackColor = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.20f)
            )
            Text(
                text = "${date.dayOfMonth}",
                style = MaterialTheme.typography.labelMedium,
                fontWeight = if (selected || isToday) FontWeight.Bold else FontWeight.Normal,
                color = when {
                    isToday -> {
                        // 选中时数字压在 primary@14% 的圆底上，按实际合成底色算对比度。
                        val behind = if (selected) {
                            compositeOver(
                                MaterialTheme.colorScheme.primary.copy(alpha = 0.14f),
                                MaterialTheme.colorScheme.background
                            )
                        } else {
                            MaterialTheme.colorScheme.background
                        }
                        ensureContrast(MaterialTheme.colorScheme.primary, behind)
                    }
                    else -> MaterialTheme.colorScheme.onSurface
                }
            )
        }
    }
}

/**
 * 完成进度环。
 *
 * 规则：**从 12 点方向开始顺时针铺**，第 i 段对应“当天应做列表”第 i 个习惯
 * （[habitRingSegments]）；完成的段用习惯颜色，没完成的段留黑（[trackColor]）。
 */
@Composable
fun HabitRing(
    dueHabits: List<Habit>,
    doneHabitIds: Set<Long>,
    size: Dp,
    stroke: Dp,
    trackColor: Color
) {
    Box(
        Modifier
            .size(size)
            .drawBehind {
                val strokePx = stroke.toPx()
                val radius = (this.size.minDimension - strokePx) / 2f
                val center = Offset(this.size.width / 2f, this.size.height / 2f)
                val arcSize = Size(radius * 2, radius * 2)
                val topLeft = Offset(center.x - radius, center.y - radius)

                // 底环：全灰，代表"还没做"
                drawArc(
                    color = trackColor,
                    startAngle = 0f,
                    sweepAngle = 360f,
                    useCenter = false,
                    topLeft = topLeft,
                    size = arcSize,
                    style = Stroke(width = strokePx, cap = StrokeCap.Butt)
                )

                val segments = habitRingSegments(dueHabits, doneHabitIds)
                if (segments.isEmpty() || segments.all { it == null }) return@drawBehind

                val slot = 360f / segments.size
                val gap = if (segments.size > 1) 1.5f else 0f
                segments.forEachIndexed { index, colorIndex ->
                    if (colorIndex == null) return@forEachIndexed
                    drawArc(
                        color = ListPalette.color(colorIndex),
                        startAngle = -90f + index * slot,
                        sweepAngle = slot - gap,
                        useCenter = false,
                        topLeft = topLeft,
                        size = arcSize,
                        style = Stroke(width = strokePx, cap = StrokeCap.Butt)
                    )
                }
            }
    )
}

private val HabitRowHeight = 48.dp

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun HabitRow(
    habit: Habit,
    done: Boolean,
    selected: Boolean,
    selectionMode: Boolean,
    onToggle: () -> Unit,
    onClick: () -> Unit,
    onLongPress: () -> Unit,
    onToggleSelect: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(HabitRowHeight)
            .clip(RoundedCornerShape(12.dp))
            .background(
                if (selected) {
                    MaterialTheme.colorScheme.primary.copy(alpha = 0.10f)
                } else {
                    Color.Transparent
                }
            )
            .combinedClickable(
                onClick = { if (selectionMode) onToggleSelect() else onClick() },
                onLongClick = if (selectionMode) null else onLongPress,
                onLongClickLabel = if (selectionMode) null else "多选"
            ),
        verticalAlignment = Alignment.CenterVertically
    ) {
        if (selectionMode) {
            SelectionCheck(checked = selected, onClick = onToggleSelect)
        } else {
            CircleCheck(
                checked = done,
                color = ListPalette.color(habit.colorIndex),
                onClick = onToggle
            )
        }
        Spacer(Modifier.width(Space.s))
        Box(
            Modifier
                .size(8.dp)
                .background(ListPalette.color(habit.colorIndex), CircleShape)
        )
        Spacer(Modifier.width(Space.s))
        Column(Modifier.weight(1f)) {
            Text(
                text = habit.name,
                style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Text(
                text = habit.repeatLabel() +
                    (habit.remindMinute?.let { " · " + formatMinuteOfDay(it) } ?: ""),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            if (habit.note.isNotBlank()) {
                Text(
                    text = habit.note.lineSequence().first().trim(),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.8f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
    }
}

/** 备忘录卡片：类纸质感，浅色底。 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun MemoCard(
    memo: Memo,
    selected: Boolean,
    selectionMode: Boolean,
    onClick: () -> Unit,
    onLongPress: () -> Unit,
    onToggleSelect: () -> Unit
) {
    // 浅色是暖米白纸；深色是暖黑纸配暖白墨（不能退回普通主题容器灰，否则纸感会消失）
    val dark = MaterialTheme.colorScheme.background.luminance() < 0.5f
    val paper = if (dark) PaperDarkColor else PaperColor
    val ink = if (dark) PaperDarkInk else PaperInk
    val inkMuted = ink.copy(alpha = 0.55f)
    val paperEdge = ink.copy(alpha = if (dark) 0.16f else 0.10f)
    Surface(
        shape = RoundedCornerShape(14.dp),
        color = paper,
        contentColor = ink,
        tonalElevation = 0.dp,
        // 纸片轻轻浮起；深色靠细边线 + 弱阴影保留层次，不变成普通灰卡片
        shadowElevation = 2.dp,
        // 选中态：主色描边 + 右上角勾选角标，纸的底色/墨色不变，保持类纸风格
        border = BorderStroke(
            if (selected) 1.5.dp else 1.dp,
            if (selected) MaterialTheme.colorScheme.primary else paperEdge
        ),
        modifier = Modifier
            .fillMaxWidth()
            .combinedClickable(
                onClick = { if (selectionMode) onToggleSelect() else onClick() },
                onLongClick = if (selectionMode) null else onLongPress,
                onLongClickLabel = if (selectionMode) null else "多选"
            )
    ) {
        Box {
            Column(Modifier.padding(Space.m)) {
                val displayTitle = memoDisplayTitle(memo.title, memo.text)
                Text(
                    text = displayTitle.ifEmpty { "（空）" },
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    color = ink,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
                Spacer(Modifier.height(Space.xs))
                val summary = memoSummary(memo.text)
                Text(
                    text = summary.ifEmpty { "（无更多内容）" },
                    style = MaterialTheme.typography.bodyMedium,
                    color = ink,
                    maxLines = 6,
                    overflow = TextOverflow.Ellipsis
                )
                Spacer(Modifier.height(Space.s))
                Text(
                    text = memoCardTimeLabel(memo.remindAt, memo.updatedAt),
                    style = MaterialTheme.typography.labelSmall,
                    color = inkMuted
                )
            }
            if (selected) {
                Box(
                    Modifier
                        .align(Alignment.TopEnd)
                        .padding(Space.s)
                        .size(20.dp)
                        .clip(CircleShape)
                        .background(MaterialTheme.colorScheme.primary),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = Icons.Default.Check,
                        contentDescription = "已选中",
                        tint = MaterialTheme.colorScheme.onPrimary,
                        modifier = Modifier.size(14.dp)
                    )
                }
            }
        }
    }
}

@Composable
private fun NewMemoCard(onClick: () -> Unit) {
    Surface(
        onClick = onClick,
        shape = RoundedCornerShape(14.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        modifier = Modifier.fillMaxWidth().height(88.dp)
    ) {
        Box(contentAlignment = Alignment.Center) {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Icon(
                    imageVector = Icons.Default.Add,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Text(
                    text = "新建备忘录",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}

/** 纸的颜色：略微偏暖的米白。 */
private val PaperColor = Color(0xFFF3EDE1)

/** 纸上的墨色：和纸色配套的暖黑，仅浅色模式使用。 */
private val PaperInk = Color(0xFF2A2622)

/** 深色模式的暖黑纸：比主题背景略暖、略亮，保留纸感但不刺眼。 */
private val PaperDarkColor = Color(0xFF2E2A25)

/** 深色模式纸上的暖白墨色。 */
private val PaperDarkInk = Color(0xFFEDE4D6)
