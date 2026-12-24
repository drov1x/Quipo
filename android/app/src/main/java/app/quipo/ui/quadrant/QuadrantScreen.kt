package app.quipo.ui.quadrant

import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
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
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.quipo.data.Task
import app.quipo.domain.Quadrant
import app.quipo.domain.QuadrantBoard
import app.quipo.domain.quadrant
import app.quipo.data.TaskList
import app.quipo.ui.components.CircleCheck
import app.quipo.ui.components.quadrantColors
import app.quipo.ui.components.QuadrantBadge
import app.quipo.ui.components.MoveToListSheet
import app.quipo.ui.components.MoveToQuadrantSheet
import app.quipo.ui.components.SelectionActionBar
import app.quipo.ui.components.SelectionCheck
import app.quipo.ui.components.SelectionTopBar
import app.quipo.ui.theme.SelectedTokens
import app.quipo.ui.theme.CardShape
import app.quipo.ui.theme.ListPalette
import app.quipo.ui.theme.Space

/**
 * 四象限矩阵：四格各自独立滚动。
 *
 * 格子用「白卡 + 1dp 描边 + 14dp 圆角」，比背景亮一层才分得开 ——
 * 之前用 surfaceContainerLow 叠在 background 上，对比度不到 1.05:1，四格是糊在一起的。
 */
@Composable
fun QuadrantScreen(
    tasks: List<Task>,
    /** 清单列表：用于按所属清单给时间轴日程块上色；空列表时回退主色。 */
    lists: List<TaskList> = emptyList(),
    /** 「我的一天」成员 id：每格内优先排序；只影响显示顺序，不改象限/计数。 */
    myDayIds: Set<Long> = emptySet(),
    onOpen: (Long) -> Unit,
    onToggleDone: (Task) -> Unit,
    /** 右侧单日时间轴上点省略号：跳到「这一段时间」的二级页面。 */
    onOpenOverflow: (java.time.LocalDate, Int, Int) -> Unit = { _, _, _ -> },
    // ---------------- 多选（与日程页共用 ViewModel 选择集） ----------------
    selectedIds: Set<Long> = emptySet(),
    onLongPressSelect: (Long) -> Unit = {},
    onToggleSelect: (Long) -> Unit = {},
    onSelectAll: (Collection<Long>) -> Unit = {},
    onClearSelection: () -> Unit = {},
    onBatchSetDone: (Boolean) -> Unit = {},
    /** 批量移入清单：listId = null 表示收件箱。 */
    onBatchMoveList: (Long?, String) -> Unit = { _, _ -> },
    onBatchMoveQuadrant: (Boolean, Boolean) -> Unit = { _, _ -> },
    /** 删除确认里的子任务数量（D6）。 */
    subtaskCountFor: suspend (List<Long>) -> Int = { 0 },
    onBatchDelete: () -> Unit = {}
) {
    // 看板只显示未完成；每格内 MyDay 成员优先，其余未完成随后（组内沿用 DAO 确定性顺序）。
    val board = remember(tasks, myDayIds) { QuadrantBoard.build(tasks, myDayIds) }
    val groups = board.groups
    val pendingTasks = remember(board) { groups.values.flatten() }
    val listColorById = remember(lists) { lists.associate { it.id to it.color } }
    val baseAccent = MaterialTheme.colorScheme.primary
    fun accentOf(task: Task): Color =
        task.listId?.let { listColorById[it] }?.let { ListPalette.color(it) } ?: baseAccent
    val pendingCount = board.pendingCount
    val selectionMode = selectedIds.isNotEmpty()
    val selectedTasks = remember(tasks, selectedIds) { tasks.filter { it.id in selectedIds } }
    // “全选”只针对看板可见的未完成项（已完成不在本页显示）。
    val allSelected = pendingTasks.isNotEmpty() && pendingTasks.all { it.id in selectedIds }
    val allDone = selectedTasks.isNotEmpty() && selectedTasks.all { it.done }
    val haptic = LocalHapticFeedback.current
    var showQuadrantSheet by remember { mutableStateOf(false) }
    var showMoveListSheet by remember { mutableStateOf(false) }
    var confirmBatchDelete by remember { mutableStateOf(false) }
    BackHandler(enabled = selectionMode) { onClearSelection() }

    BoxWithConstraints(Modifier.fillMaxSize()) {
    // 宽屏：左边四象限占宽，右边窄栏放当天时间轴
    val isWide = maxWidth >= 720.dp
    Row(Modifier.fillMaxSize()) {
    Column(
        Modifier
            .weight(if (isWide) 0.618f else 1f)
            .fillMaxHeight()
            .padding(horizontal = Space.pageGutter)
    ) {
        if (selectionMode) {
            SelectionTopBar(
                selectedCount = selectedIds.size,
                allSelected = allSelected,
                onExit = onClearSelection,
                onToggleSelectAll = {
                    if (allSelected) onClearSelection() else onSelectAll(pendingTasks.map { it.id })
                }
            )
        } else {
            Text(
                text = "四象限",
                style = MaterialTheme.typography.displaySmall,
                color = MaterialTheme.colorScheme.onBackground,
                modifier = Modifier.padding(top = Space.pageTop)
            )
            Text(
                // 选择入口只有长按：给一句可发现的提示，不加按钮也不改布局。
                text = if (pendingCount > 0) "$pendingCount 项待办 · 长按可多选" else "$pendingCount 项待办",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(start = Space.xs, top = Space.xxs, bottom = Space.m)
            )
        }

        Row(Modifier.weight(1f).fillMaxWidth()) {
            QuadrantCell(
                quadrant = Quadrant.Q1,
                items = groups[Quadrant.Q1].orEmpty(),
                modifier = Modifier.weight(1f).fillMaxHeight(),
                onOpen = onOpen,
                onToggleDone = onToggleDone,
                selectedIds = selectedIds,
                selectionMode = selectionMode,
                onLongPressSelect = {
                    haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                    onLongPressSelect(it)
                },
                onToggleSelect = onToggleSelect
            )
            Spacer(Modifier.width(10.dp))
            QuadrantCell(
                quadrant = Quadrant.Q2,
                items = groups[Quadrant.Q2].orEmpty(),
                modifier = Modifier.weight(1f).fillMaxHeight(),
                onOpen = onOpen,
                onToggleDone = onToggleDone,
                selectedIds = selectedIds,
                selectionMode = selectionMode,
                onLongPressSelect = {
                    haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                    onLongPressSelect(it)
                },
                onToggleSelect = onToggleSelect
            )
        }
        Spacer(Modifier.height(10.dp))
        Row(Modifier.weight(1f).fillMaxWidth()) {
            QuadrantCell(
                quadrant = Quadrant.Q3,
                items = groups[Quadrant.Q3].orEmpty(),
                modifier = Modifier.weight(1f).fillMaxHeight(),
                onOpen = onOpen,
                onToggleDone = onToggleDone,
                selectedIds = selectedIds,
                selectionMode = selectionMode,
                onLongPressSelect = {
                    haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                    onLongPressSelect(it)
                },
                onToggleSelect = onToggleSelect
            )
            Spacer(Modifier.width(10.dp))
            QuadrantCell(
                quadrant = Quadrant.Q4,
                items = groups[Quadrant.Q4].orEmpty(),
                modifier = Modifier.weight(1f).fillMaxHeight(),
                onOpen = onOpen,
                onToggleDone = onToggleDone,
                selectedIds = selectedIds,
                selectionMode = selectionMode,
                onLongPressSelect = {
                    haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                    onLongPressSelect(it)
                },
                onToggleSelect = onToggleSelect
            )
        }
        Spacer(Modifier.height(84.dp + if (selectionMode) 64.dp else 0.dp))
    }

    if (isWide) {
        val today = app.quipo.ui.repeat.LocalToday.current
        // 与 U02 日/周时间轴同一口径：按 dueAt 归日，前一天的任务只用来画跨天剩余段。
        val timelineDays = remember(tasks, today) { quadrantTimelineDays(tasks, today) }
        Column(
            Modifier
                .weight(0.382f)
                .fillMaxHeight()
                .padding(top = Space.pageTop, end = Space.pageGutter, bottom = 84.dp)
        ) {
            app.quipo.ui.month.DayTimeline(
                date = today,
                tasks = timelineDays.today,
                previousDayTasks = timelineDays.previousDay,
                accentOf = ::accentOf,
                onOpen = onOpen,
                onOpenOverflow = onOpenOverflow
            )
        }
    }

    }
    // 多选：底部浮动操作条（dock 上方）+ 移入清单面板 + 批量删除确认
    if (selectionMode) {
        Box(Modifier.fillMaxSize()) {
            SelectionActionBar(
                allDone = allDone,
                onSetDone = { onBatchSetDone(!allDone) },
                onMove = { showMoveListSheet = true },
                onMoveSecondary = { showQuadrantSheet = true },
                moveLabel = "移入清单",
                secondaryMoveLabel = "移入象限",
                onDelete = { confirmBatchDelete = true },
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .navigationBarsPadding()
                    .padding(bottom = 96.dp)
            )
        }
    }
    if (showQuadrantSheet) {
        MoveToQuadrantSheet(
            onDismiss = { showQuadrantSheet = false },
            onPick = { quadrant ->
                showQuadrantSheet = false
                onBatchMoveQuadrant(quadrant == Quadrant.Q1 || quadrant == Quadrant.Q2, quadrant == Quadrant.Q1 || quadrant == Quadrant.Q3)
            }
        )
    }
    if (showMoveListSheet) {
        MoveToListSheet(
            lists = lists,
            onDismiss = { showMoveListSheet = false },
            onPick = { list ->
                showMoveListSheet = false
                onBatchMoveList(list?.id, list?.name ?: "收件箱")
            }
        )
    }
    if (confirmBatchDelete) {
        var subtaskCount by remember { mutableIntStateOf(0) }
        val ids = selectedIds.toList()
        LaunchedEffect(ids) { subtaskCount = subtaskCountFor(ids) }
        val repeatInfo = app.quipo.ui.repeat.LocalRepeatCardInfo.current
        val hasRepeat = tasks.any { task ->
            task.id in selectedIds &&
                (app.quipo.ui.repeat.RepeatFormat.isRepeating(task) ||
                    repeatInfo[task.id]?.hasOccurrences == true)
        }
        AlertDialog(
            onDismissRequest = { confirmBatchDelete = false },
            title = { Text("删除所选 ${selectedIds.size} 项？") },
            text = {
                Text(
                    app.quipo.ui.repeat.RepeatFormat.batchDeleteConfirmText(
                        selectedIds.size,
                        hasRepeat,
                        subtaskCount
                    )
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
}
}

@Composable
private fun QuadrantCell(
    quadrant: Quadrant,
    items: List<Task>,
    modifier: Modifier,
    onOpen: (Long) -> Unit,
    onToggleDone: (Task) -> Unit,
    selectedIds: Set<Long>,
    selectionMode: Boolean,
    onLongPressSelect: (Long) -> Unit,
    onToggleSelect: (Long) -> Unit
) {
    val colors = quadrantColors(quadrant)
    // 只显示未完成；计数与顶部「N 项待办」、统计四象限同一集合（重复任务仍按任务行）。

    Card(
        modifier = modifier,
        shape = CardShape,
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        elevation = CardDefaults.cardElevation(
            defaultElevation = if (MaterialTheme.colorScheme.background.luminance() < 0.5f) 0.dp else 1.dp
        )
    ) {
        Column(Modifier.fillMaxSize().padding(10.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                QuadrantBadge(quadrant, size = 22)
                Spacer(Modifier.width(Space.s))
                Text(
                    text = quadrant.title,
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    color = colors.text,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )
                CountPill(count = items.size, color = colors)
            }

            if (items.isEmpty()) {
                Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Text(
                            text = "暂无",
                            style = MaterialTheme.typography.labelMedium,
                            // 55% 在浅色下太淡；保持次要但可读。
                            color = MaterialTheme.colorScheme.onSurfaceVariant.copy(
                                alpha = if (selectionMode) 0.9f else 0.7f
                            )
                        )
                        if (selectionMode) {
                            Spacer(Modifier.height(Space.xxs))
                            // Windows 在看板选择态会提示「点这里归入」；Android 的归类入口是底部
                            // 「移入象限」面板，这里给同义的轻提示，不新增点击行为。
                            Text(
                                text = "用下方「移入象限」归入这里",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.8f)
                            )
                        }
                    }
                }
            } else {
                LazyColumn(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(2.dp)
                ) {
                    items(items, key = { it.id }) { task ->
                        QuadrantTaskRow(
                            task = task,
                            onOpen = onOpen,
                            onToggleDone = onToggleDone,
                            selectionMode = selectionMode,
                            selected = task.id in selectedIds,
                            onLongPress = { onLongPressSelect(task.id) },
                            onToggleSelect = { onToggleSelect(task.id) },
                            modifier = Modifier.animateItem(
                                fadeInSpec = tween(120),
                                fadeOutSpec = tween(120),
                                placementSpec = tween(140)
                            )
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun CountPill(count: Int, color: app.quipo.ui.theme.QuadrantColors) {
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(12.dp))
            .background(color.container)
            .padding(horizontal = 6.dp, vertical = 1.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = "$count",
            style = MaterialTheme.typography.labelMedium,
            fontWeight = FontWeight.SemiBold,
            color = color.text,
            modifier = Modifier.semantics { contentDescription = "$count 项" }
        )
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun QuadrantTaskRow(
    task: Task,
    onOpen: (Long) -> Unit,
    onToggleDone: (Task) -> Unit,
    modifier: Modifier = Modifier,
    selectionMode: Boolean = false,
    selected: Boolean = false,
    onLongPress: () -> Unit = {},
    onToggleSelect: () -> Unit = {}
) {
    val dark = MaterialTheme.colorScheme.background.luminance() < 0.5f
    val selectedColor = SelectedTokens.container(
        accent = MaterialTheme.colorScheme.primary,
        surface = MaterialTheme.colorScheme.surface,
        dark = dark
    )
    Row(
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = Space.touchMin)
            .clip(RoundedCornerShape(10.dp))
            .background(if (selected) selectedColor else androidx.compose.ui.graphics.Color.Transparent)
            .combinedClickable(
                onClick = { if (selectionMode) onToggleSelect() else onOpen(task.id) },
                onLongClick = if (selectionMode) null else onLongPress,
                onLongClickLabel = if (selectionMode) null else "多选"
            ),
        verticalAlignment = Alignment.CenterVertically
    ) {
        if (selectionMode) {
            SelectionCheck(
                checked = selected,
                onClick = onToggleSelect,
                accessibilityLabel = if (selected) "取消选择" else "选择"
            )
        } else {
            // 圆形 = 完成勾选框；选择态才用圆角矩形（SelectionCheck）。
            // 完成圆与日程行/番茄一致，继续表达象限色（Q4=中性灰），不再用 primary 另起一套。
            // 勾色消费 onAccent（琥珀象限上不再是 1.58:1 的白勾）；未选环按背景校正到 ≥3:1。
            val qColors = quadrantColors(task.quadrant())
            CircleCheck(
                checked = task.done,
                color = qColors.accent,
                onColor = qColors.onAccent,
                backgroundColor = if (selected) selectedColor else MaterialTheme.colorScheme.surface,
                onClick = { onToggleDone(task) },
                accessibilityLabel = if (task.done) "取消完成" else "完成"
            )
        }
        Column(Modifier.weight(1f)) {
            Text(
                text = task.title,
                // 四象限格子窄，用 13sp/18sp 比正文小一档，一屏能多放一条
                style = MaterialTheme.typography.bodyMedium.copy(fontSize = 13.sp, lineHeight = 18.sp),
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                textDecoration = if (task.done) TextDecoration.LineThrough else null,
                color = MaterialTheme.colorScheme.onSurface.copy(alpha = if (task.done) 0.5f else 1f)
            )
            app.quipo.ui.components.OverdueTag(
                task = task,
                style = MaterialTheme.typography.labelSmall
            )
        }
    }
}
