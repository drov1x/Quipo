package app.quipo.desktop

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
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
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.onPointerEvent
import androidx.compose.ui.input.pointer.isSecondaryPressed
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.quipo.core.Merger
import java.time.LocalDate

/**
 * 四象限页的右栏看板（0.618 宽）。
 *
 * - 左键点日程行 / 看板卡片：打开只读详情；选择态或 Ctrl/Shift+左键：加选/减选；
 * - 按住拖动：把卡片摔进任意象限格子即归类（多选时整批移动）；
 * - 有选中项时，点格子也能整批归类。
 */
@Composable
fun QuadrantBoard(
    tasks: List<Merger.Entity>,
    selectedIds: Set<String>,
    /** 解析选择用的全量任务（含已完成）；默认只看板任务，旧调用兼容。 */
    selectionSource: List<Merger.Entity> = tasks,
    dragHover: Int,
    /** 显式多选态：点击条目切换选择而不是打开详情（K25 已删右侧多选框）。 */
    selectMode: Boolean = false,
    onSelect: (String, Boolean) -> Unit,
    onAssignQuadrant: (Int) -> Unit,
    onCellBounds: (Int, Rect) -> Unit,
    onDragStart: (Set<String>, String, Offset) -> Unit,
    onDragMove: (Offset) -> Unit,
    onDragEnd: () -> Unit,
    onToggle: (Merger.Entity) -> Unit,
    /** 右键任务卡：与中栏 TaskRow 共用 Main 的 ContextMenuTarget。 */
    onContextMenu: (Merger.Entity, Offset, FocusRequester) -> Unit = { _, _, _ -> },
    /** 今天（来自 App 级状态；默认本地今天保持旧调用兼容）。 */
    today: LocalDate = LocalDate.now(),
    /** taskId → occurrence 计数（来自 Main 的 occInfoMap）；用于积压标签，默认空。 */
    occInfoMap: Map<String, TaskRepeatUi.OccurrenceInfo> = emptyMap(),
    modifier: Modifier = Modifier
) {
    val pending = remember(tasks) { tasks.filter { !isDone(it) } }
    // 选中集合仍按全量任务解析（done 可供批量取消完成）；armed/current 只看 pending，done 不触发格子归类。
    val selection = remember(selectionSource, selectedIds) { quadrantSelection(selectionSource, selectedIds) }
    val selectedPending = selection.pending
    val armed = selection.armed

    Column(modifier.fillMaxSize().padding(start = 20.dp, end = 20.dp, top = 12.dp, bottom = 18.dp)) {
        Column(Modifier.weight(1f)) {
            Row(Modifier.weight(1f), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                BoardCell(
                    index = 0, title = QuadrantNames.q1,
                    tasks = pending.filter { isImportant(it) && isUrgent(it) },
                    selectedIds = selectedIds, armed = armed,
                    current = armed && selectedPending.all { isImportant(it) && isUrgent(it) },
                    dragHover = dragHover == 0,
                    selectMode = selectMode,
                    onSelect = onSelect, onAssign = { onAssignQuadrant(0) },
                    onCellBounds = onCellBounds,
                    onDragStart = onDragStart, onDragMove = onDragMove, onDragEnd = onDragEnd,
                    onToggle = onToggle,
                    onContextMenu = onContextMenu,
                    today = today, occInfoMap = occInfoMap,
                    modifier = Modifier.weight(1f)
                )
                BoardCell(
                    index = 1, title = QuadrantNames.q2,
                    tasks = pending.filter { isImportant(it) && !isUrgent(it) },
                    selectedIds = selectedIds, armed = armed,
                    current = armed && selectedPending.all { isImportant(it) && !isUrgent(it) },
                    dragHover = dragHover == 1,
                    selectMode = selectMode,
                    onSelect = onSelect, onAssign = { onAssignQuadrant(1) },
                    onCellBounds = onCellBounds,
                    onDragStart = onDragStart, onDragMove = onDragMove, onDragEnd = onDragEnd,
                    onToggle = onToggle,
                    onContextMenu = onContextMenu,
                    today = today, occInfoMap = occInfoMap,
                    modifier = Modifier.weight(1f)
                )
            }
            Spacer(Modifier.height(12.dp))
            Row(Modifier.weight(1f), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                BoardCell(
                    index = 2, title = QuadrantNames.q3,
                    tasks = pending.filter { !isImportant(it) && isUrgent(it) },
                    selectedIds = selectedIds, armed = armed,
                    current = armed && selectedPending.all { !isImportant(it) && isUrgent(it) },
                    dragHover = dragHover == 2,
                    selectMode = selectMode,
                    onSelect = onSelect, onAssign = { onAssignQuadrant(2) },
                    onCellBounds = onCellBounds,
                    onDragStart = onDragStart, onDragMove = onDragMove, onDragEnd = onDragEnd,
                    onToggle = onToggle,
                    onContextMenu = onContextMenu,
                    today = today, occInfoMap = occInfoMap,
                    modifier = Modifier.weight(1f)
                )
                BoardCell(
                    index = 3, title = QuadrantNames.q4,
                    tasks = pending.filter { !isImportant(it) && !isUrgent(it) },
                    selectedIds = selectedIds, armed = armed,
                    current = armed && selectedPending.all { !isImportant(it) && !isUrgent(it) },
                    dragHover = dragHover == 3,
                    selectMode = selectMode,
                    onSelect = onSelect, onAssign = { onAssignQuadrant(3) },
                    onCellBounds = onCellBounds,
                    onDragStart = onDragStart, onDragMove = onDragMove, onDragEnd = onDragEnd,
                    onToggle = onToggle,
                    onContextMenu = onContextMenu,
                    today = today, occInfoMap = occInfoMap,
                    modifier = Modifier.weight(1f)
                )
            }
        }
    }
}

/**
 * K29 区域状态只用中性明度：默认 surfaceHigh，拖拽/armed/current 用 surfaceHover。
 * 不再按象限角色画彩色边框或彩色底。
 */
internal fun quadrantCellBackground(active: Boolean) =
    if (active) Ink.surfaceHover else Ink.surfaceHigh

@Composable
private fun BoardCell(
    index: Int,
    title: String,
    tasks: List<Merger.Entity>,
    selectedIds: Set<String>,
    armed: Boolean,
    current: Boolean,
    dragHover: Boolean,
    selectMode: Boolean,
    onSelect: (String, Boolean) -> Unit,
    onAssign: () -> Unit,
    onCellBounds: (Int, Rect) -> Unit,
    onDragStart: (Set<String>, String, Offset) -> Unit,
    onDragMove: (Offset) -> Unit,
    onDragEnd: () -> Unit,
    onToggle: (Merger.Entity) -> Unit,
    onContextMenu: (Merger.Entity, Offset, FocusRequester) -> Unit,
    today: LocalDate,
    occInfoMap: Map<String, TaskRepeatUi.OccurrenceInfo>,
    modifier: Modifier = Modifier
) {
    val role = QuadrantTokens.byIndex(index, isLightTheme)

    Column(
        modifier
            .fillMaxHeight()
            .onGloballyPositioned { coords ->
                if (coords.isAttached) onCellBounds(index, coords.boundsInRoot())
            }
            .clip(RoundedCornerShape(20.dp))
            // K29：区域不再有彩色外框；状态只用中性表面明度区分。
            .background(quadrantCellBackground(dragHover || armed || current))
            .clickable(enabled = armed) { onAssign() }
            .semantics {
                contentDescription = "$title 象限，${tasks.size} 项未完成"
                if (armed) stateDescription = if (current) "已选任务都在此" else "可归入此象限"
            }
            .padding(14.dp)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            QuadrantBadge(index, role)
            Spacer(Modifier.width(8.dp))
            Text(title, style = AppType.section.copy(fontSize = 15.sp), color = role.text)
            Spacer(Modifier.weight(1f))
            if (armed) {
                Text(
                    if (current) "已在此" else "放到这里",
                    style = AppType.micro,
                    color = role.text
                )
            }
            if (armed) Spacer(Modifier.width(6.dp))
            // 计数始终是“全部未完成”的格内任务数；选择态只额外显示动作提示。
            QuadrantCountPill(tasks.size, role)
        }
        Spacer(Modifier.height(10.dp))
        if (tasks.isEmpty()) {
            Box(Modifier.fillMaxWidth().weight(1f), contentAlignment = Alignment.Center) {
                Text(
                    if (armed) "点这里归入「$title」" else "暂无",
                    style = AppType.meta,
                    color = role.text
                )
            }
        } else {
            LazyColumn(
                Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(6.dp),
                // 卡片焦点环外扩 2dp 画在自身边界外；LazyColumn 视口会裁剪滚动内容，
                // 不留这 2dp 内边距时左右两侧的环只剩上下横线（P3-A）。
                // 只加内边距、不缩卡：卡片仍按可用宽度布局，拖拽/右键命中坐标不变。
                contentPadding = PaddingValues(2.dp)
            ) {
                items(tasks, key = { it.id }) { task ->
                    BoardChip(
                        task = task,
                        role = role,
                        selected = task.id in selectedIds,
                        dragIds = if (task.id in selectedIds) selectedIds else setOf(task.id),
                        selectMode = selectMode,
                        onSelect = onSelect,
                        onToggle = { onToggle(task) },
                        onDragStart = onDragStart,
                        onDragMove = onDragMove,
                        onDragEnd = onDragEnd,
                        onContextMenu = onContextMenu,
                        today = today,
                        info = occInfoMap[task.id] ?: TaskRepeatUi.OccurrenceInfo.EMPTY
                    )
                }
            }
        }
    }
}

@Composable
@OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)
private fun BoardChip(
    task: Merger.Entity,
    role: QuadrantRole,
    selected: Boolean,
    dragIds: Set<String>,
    selectMode: Boolean,
    onSelect: (String, Boolean) -> Unit,
    onToggle: () -> Unit,
    onDragStart: (Set<String>, String, Offset) -> Unit,
    onDragMove: (Offset) -> Unit,
    onDragEnd: () -> Unit,
    onContextMenu: (Merger.Entity, Offset, FocusRequester) -> Unit,
    today: LocalDate,
    info: TaskRepeatUi.OccurrenceInfo
) {
    val source = remember { MutableInteractionSource() }
    val hovered by source.collectIsHoveredAsState()
    val contextAnchor = remember { FocusRequester() }
    var focused by remember { mutableStateOf(false) }
    var completeFocused by remember { mutableStateOf(false) }
    var selectionFocused by remember { mutableStateOf(false) }
    var origin by remember { mutableStateOf(Offset.Zero) }
    val scheme = MaterialTheme.colorScheme
    val title = task.data["title"]?.toString() ?: "(无标题)"
    val done = isDone(task)
    // 逾期/积压：仅未完成任务标红；多选选中描边优先于逾期警示描边。
    // 只剩历史（有 occurrence 但无 PENDING，如已跳过/已完成）不按 task.dueAt 标红。
    val onlyHistory = info.hasOccurrences && info.pendingCount == 0
    val overdueDays = if (onlyHistory) 0 else TaskRepeatUi.overdueDaysOf(task, today)
    val overdueTag = TaskRepeatUi.overdueLabel(overdueDays)
    val backlogTag = TaskRepeatUi.backlogLabel(info.pendingOverdue)

    // pointerInput(task.id) 不会因选中集合变化而重启；用最新值包装，
    // 保证多选后拖动任何已选卡片时拖的是整批，而不是首次组合时的那一张。
    val latestDragIds by rememberUpdatedState(dragIds)
    val latestOnSelect by rememberUpdatedState(onSelect)
    val latestOnDragStart by rememberUpdatedState(onDragStart)
    val latestOnDragMove by rememberUpdatedState(onDragMove)
    val latestOnDragEnd by rememberUpdatedState(onDragEnd)
    val latestOnToggle by rememberUpdatedState(onToggle)

    Row(
        Modifier
            .fillMaxWidth()
            .onGloballyPositioned { coords ->
                if (coords.isAttached) origin = coords.positionInRoot()
            }
            .focusRequester(contextAnchor)
            .focusRing(
                visible = focused,
                color = scheme.primary.copy(alpha = ButtonTokens.focusRingAlpha),
                radius = 11.dp,
                width = ButtonTokens.focusRingWidth,
                offset = 1.dp
            )
            .clip(RoundedCornerShape(11.dp))
            .background(
                when {
                    selected -> scheme.primaryContainer
                    hovered -> Ink.surfaceHover
                    else -> Ink.surface
                }
            )
            .hoverable(source)
            .onFocusChanged { focused = it.isFocused }
            .onKeyEvent { event ->
                if (event.type != KeyEventType.KeyDown) return@onKeyEvent false
                if (event.key == Key.Enter || event.key == Key.Spacebar) {
                    // 与鼠标一致：Ctrl/Shift 进入多选；显式多选态由 Main 的 selectionActive 处理。
                    latestOnSelect(task.id, ModifierKeys.ctrl || ModifierKeys.shift)
                    true
                } else {
                    false
                }
            }
            .focusable(interactionSource = source)
            .semantics {
                this.role = Role.Button
                contentDescription = "$title，${if (selected) "已选" else "未选"}"
                stateDescription = if (selected) "已选" else "未选"
                onClick(label = if (selectMode) "切换选择" else "打开详情；按住 Ctrl 或 Shift 可多选") {
                    latestOnSelect(task.id, selectMode)
                    true
                }
            }
            .pointerInput(task.id) {
                tapOrDrag(
                    toRoot = { it + origin },
                    onTap = { ctrl, shift ->
                        latestOnSelect(task.id, ctrl || shift)
                    },
                    onDragStart = { pos ->
                        // 拖的是已选中的卡片就整批拖，否则只拖这一张
                        latestOnDragStart(latestDragIds, task.data["title"]?.toString() ?: "日程", pos)
                    },
                    onDragMove = { pos -> latestOnDragMove(pos) },
                    onDragEnd = { latestOnDragEnd() }
                )
            }
            .then(
                Modifier.onPointerEvent(androidx.compose.ui.input.pointer.PointerEventType.Press) { event ->
                    if (event.buttons.isSecondaryPressed && event.changes.none { it.isConsumed }) {
                        val position = event.changes.firstOrNull()?.position
                        if (position != null) onContextMenu(task, origin + position, contextAnchor)
                    }
                }
            )
            .padding(horizontal = 10.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        // K27：默认左侧是圆形完成；只有显式多选态才在同一位置换成方形选择框。
        if (selectMode) {
            Box(
                Modifier.size(32.dp)
                    .focusRing(
                        visible = selectionFocused,
                        color = scheme.primary.copy(alpha = ButtonTokens.focusRingAlpha),
                        radius = 11.dp,
                        width = 1.5.dp,
                        offset = 1.dp
                    )
                    .onFocusChanged { selectionFocused = it.isFocused }
                    .semantics {
                        contentDescription = if (selected) "取消选择" else "选择任务"
                        this.role = Role.Checkbox
                        stateDescription = if (selected) "已选" else "未选"
                    }
                    .clickable(
                        role = Role.Checkbox,
                        onClick = { latestOnSelect(task.id, true) }
                    ),
                contentAlignment = Alignment.Center
            ) {
                Box(
                    Modifier.size(24.dp).clip(RoundedCornerShape(7.dp))
                        .background(if (selected) scheme.primary else Color.Transparent)
                        .border(
                            2.dp,
                            if (selected) scheme.primary else Ink.muted.copy(alpha = 0.75f),
                            RoundedCornerShape(7.dp)
                        ),
                    contentAlignment = Alignment.Center
                ) {
                    if (selected) {
                        Text("✓", style = AppType.meta, color = readableTextOn(scheme.primary))
                    }
                }
            }
        } else {
            Box(
                Modifier.size(32.dp)
                    .focusRing(
                        visible = completeFocused,
                        color = scheme.primary.copy(alpha = ButtonTokens.focusRingAlpha),
                        radius = 16.dp,
                        width = 1.5.dp,
                        offset = 1.dp
                    )
                    .onFocusChanged { completeFocused = it.isFocused }
                    .semantics {
                        contentDescription = if (done) "取消完成" else "标记完成"
                        this.role = Role.Checkbox
                        stateDescription = if (done) "已完成" else "未完成"
                    }
                    .clickable(role = Role.Checkbox, onClick = { latestOnToggle() }),
                contentAlignment = Alignment.Center
            ) {
                Box(
                    Modifier.size(24.dp).clip(CircleShape)
                        .background(if (done) role.accent else role.accent.copy(alpha = 0.14f))
                        .border(2.dp, role.text, CircleShape),
                    contentAlignment = Alignment.Center
                ) {
                    if (done) {
                        Text("✓", style = AppType.meta, color = role.onAccent)
                    }
                }
            }
        }
        Spacer(Modifier.width(5.dp))
        Column(Modifier.weight(1f)) {
            Text(
                title,
                style = AppType.meta.copy(fontWeight = FontWeight.Medium),
                color = if (selected) scheme.onPrimaryContainer else Ink.ink,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Text(
                buildList {
                    overdueTag?.let { add(it) }
                    backlogTag?.let { add(it) }
                    add(meta(task))
                }.joinToString(" · "),
                style = AppType.micro,
                color = when {
                    selected -> scheme.onPrimaryContainer.copy(alpha = 0.82f)
                    overdueTag != null || backlogTag != null -> Ink.overdue
                    else -> Ink.muted
                },
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
        Spacer(Modifier.width(8.dp))
        Text(
            dueLabel(task, today),
            style = AppType.micro,
            color = when {
                overdueDays > 0 -> Ink.overdue
                selected -> scheme.onPrimaryContainer
                else -> role.text
            }
        )
    }
}

@Composable
fun QuadrantMoveMenu(onAssign: (Int) -> Unit, modifier: Modifier = Modifier) {
    var open by remember { mutableStateOf(false) }
    OverlayLayerEffect("quadrant-move-menu", OverlayKind.Popup, open, "QuadrantMoveMenu") { open = false }
    Box(modifier) {
        QButton("移入象限", ButtonRole.Tool, onClick = { open = true })
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            TaskForm.quadrantOptions.forEach { option ->
                val role = QuadrantTokens.byIndex(option.index, isLightTheme)
                DropdownMenuItem(
                    text = {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            QuadrantBadge(option.index, role)
                            Spacer(Modifier.width(9.dp))
                            Column(Modifier.weight(1f)) {
                                Text(option.name, style = AppType.meta, color = role.text)
                                Text(option.hint, style = AppType.micro, color = Ink.muted)
                            }
                        }
                    },
                    onClick = {
                        open = false
                        onAssign(option.index)
                    }
                )
            }
        }
    }
}

@Composable
internal fun QuadrantBadge(index: Int, role: QuadrantRole, size: androidx.compose.ui.unit.Dp = 22.dp) {
    Box(
        Modifier.size(size).clip(CircleShape).background(role.accent),
        contentAlignment = Alignment.Center
    ) {
        Text(quadrantNumeral(index), style = AppType.micro, color = role.onAccent)
    }
}

@Composable
private fun QuadrantCountPill(count: Int, role: QuadrantRole) {
    Box(
        Modifier.heightIn(min = 18.dp).clip(RoundedCornerShape(9.dp))
            .background(role.accent)
            .padding(horizontal = 6.dp, vertical = 1.dp),
        contentAlignment = Alignment.Center
    ) {
        Text("$count", style = AppType.micro, color = role.onAccent)
    }
}
