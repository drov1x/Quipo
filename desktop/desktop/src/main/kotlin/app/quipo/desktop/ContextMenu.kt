package app.quipo.desktop

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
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
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.isSecondaryPressed
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import app.quipo.core.Merger
import java.time.LocalDate

/**
 * 右键菜单的目标：任务 id、点击处的窗口坐标（px）、关闭后要归还焦点的锚点，
 * 以及是否来自四象限看板卡（[fromBoard]：完成/改象限/打开详情/删除后该卡会离开看板，
 * 焦点改投到中栏容器的稳定落点；中栏行不设此标记）。
 */
data class ContextMenuTarget(
    val taskId: String,
    val position: Offset,
    val anchor: FocusRequester? = null,
    val fromBoard: Boolean = false
)

/**
 * 日程卡片的右键菜单：打开、完成、改清单、改象限、改期、复制、删除。
 * 改清单 / 改象限 / 改期在原位展开二级选项，避免嵌套浮层。
 */
@Composable
@OptIn(ExperimentalLayoutApi::class, ExperimentalFoundationApi::class)
fun TaskContextMenu(
    task: Merger.Entity,
    lists: List<Merger.Entity>,
    position: Offset,
    onDismiss: () -> Unit,
    onOpen: () -> Unit,
    onToggleDone: () -> Unit,
    onMoveList: (String?, String) -> Unit,
    onSetQuadrant: (Boolean, Boolean) -> Unit,
    onReschedule: (LocalDate) -> Unit,
    onDuplicate: () -> Unit,
    onDelete: () -> Unit,
    today: LocalDate = LocalDate.now()
) {
    var section by remember(task.id) { mutableStateOf<String?>(null) }
    val firstItemFocus = remember(task.id) { FocusRequester() }
    val lastItemFocus = remember(task.id) { FocusRequester() }
    var menuHasFocus by remember(task.id) { mutableStateOf(false) }
    val focusManager = LocalFocusManager.current
    LaunchedEffect(task.id) { runCatching { firstItemFocus.requestFocus() } }
    fun moveMenuFocus(direction: FocusDirection) {
        val moved = focusManager.moveFocus(direction)
        if (!moved || !menuHasFocus) {
            if (direction == FocusDirection.Down) {
                firstItemFocus.requestFocusSafely()
            } else {
                lastItemFocus.requestFocusSafely()
            }
        }
    }
    val density = LocalDensity.current
    val scrollState = rememberScrollState()
    BoxWithConstraints(Modifier.fillMaxSize().zIndex(20f)) {
        val menuWidth = 240.dp
        val menuHeightGuess = 340.dp
        // 展开二级选项后实际高度会变大：先按实测高度夹取，未测量时退回估算值。
        var measuredMenuHeight by remember(task.id) { mutableIntStateOf(0) }
        val menuHeight = with(density) { measuredMenuHeight.toDp() }
            .takeIf { it > 0.dp } ?: menuHeightGuess
        val x = with(density) { position.x.toDp() }
            .coerceIn(0.dp, (maxWidth - menuWidth).coerceAtLeast(0.dp))
        val y = with(density) { position.y.toDp() }
            .coerceIn(0.dp, (maxHeight - menuHeight).coerceAtLeast(0.dp))
        // 点菜单外面关闭；打开时在遮罩上右键也关闭（只关，不抢下层卡片改目标）。
        Box(Modifier.matchParentSize().pointerInput(onDismiss) {
            awaitEachGesture {
                val down = awaitFirstDown(requireUnconsumed = false)
                if (currentEvent.buttons.isSecondaryPressed) {
                    down.consume()
                    onDismiss()
                } else {
                    val up = waitForUpOrCancellation()
                    if (up != null) {
                        up.consume()
                        onDismiss()
                    }
                }
            }
        })
        Column(
            Modifier.offset(x = x, y = y).width(menuWidth)
                // 超过窗口可视高度时不再挤出窗：限制高度并允许滚轮滚动到底部项。
                .heightIn(max = (maxHeight - 8.dp).coerceAtLeast(0.dp))
                .onGloballyPositioned { measuredMenuHeight = it.size.height }
                .clip(RoundedCornerShape(12.dp))
                .background(Ink.surface)
                .border(1.dp, Ink.outline, RoundedCornerShape(12.dp))
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null
                ) {}
                .onFocusChanged { menuHasFocus = it.hasFocus }
                .focusGroup()
                .onPreviewKeyEvent { event ->
                    if (event.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                    when (event.key) {
                        Key.DirectionUp -> {
                            moveMenuFocus(FocusDirection.Up)
                            true
                        }
                        Key.DirectionDown -> {
                            moveMenuFocus(FocusDirection.Down)
                            true
                        }
                        else -> false
                    }
                }
                .verticalScroll(scrollState)
                .padding(vertical = 5.dp)
        ) {
            val title = task.data["title"]?.toString() ?: "(无标题)"
            Text(
                title,
                style = AppType.micro, color = Ink.faint,
                maxLines = 1,
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 5.dp)
            )
            MenuRow("打开详情", onClick = onOpen, focusRequester = firstItemFocus)
            MenuRow(if (isDone(task)) "取消完成" else "完成", onClick = onToggleDone)

            MenuRow(if (section == "list") "改清单 ▾" else "改清单 ▸") {
                section = if (section == "list") null else "list"
            }
            if (section == "list") {
                FlowRow(
                    Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 4.dp),
                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                    verticalArrangement = Arrangement.spacedBy(5.dp)
                ) {
                    val current = task.data["listUuid"] as? String
                    ToggleChip("收件箱", current == null, MaterialTheme.colorScheme.primary) {
                        onMoveList(null, "收件箱")
                    }
                    lists.forEach { list ->
                        val name = list.data["name"]?.toString() ?: "清单"
                        ToggleChip(name, current == list.id, MaterialTheme.colorScheme.primary) {
                            onMoveList(list.id, name)
                        }
                    }
                }
            }

            val done = isDone(task)
            if (done) {
                // K27：已完成任务不显示在四象限，也不写不可见的象限字段；直接禁用入口并说明。
                MenuRow("改象限（已完成任务不可用）", color = Ink.faint) {}
            } else {
                MenuRow(if (section == "quadrant") "改象限 ▾" else "改象限 ▸") {
                    section = if (section == "quadrant") null else "quadrant"
                }
                if (section == "quadrant") {
                    val important = isImportant(task)
                    val urgent = isUrgent(task)
                    FlowRow(
                        Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 4.dp),
                        horizontalArrangement = Arrangement.spacedBy(5.dp),
                        verticalArrangement = Arrangement.spacedBy(5.dp)
                    ) {
                        ToggleChip(QuadrantNames.q1, important && urgent, Ink.q1) { onSetQuadrant(true, true) }
                        ToggleChip(QuadrantNames.q2, important && !urgent, Ink.q2) { onSetQuadrant(true, false) }
                        ToggleChip(QuadrantNames.q3, !important && urgent, Ink.q3) { onSetQuadrant(false, true) }
                        ToggleChip(QuadrantNames.q4, !important && !urgent, Ink.q4) { onSetQuadrant(false, false) }
                    }
                }
            }

            MenuRow(if (section == "date") "改期 ▾" else "改期 ▸") {
                section = if (section == "date") null else "date"
            }
            if (section == "date") {
                FlowRow(
                    Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 4.dp),
                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                    verticalArrangement = Arrangement.spacedBy(5.dp)
                ) {
                    taskRescheduleChoices.forEach { choice ->
                        QButton(
                            choice.label,
                            ButtonRole.Tertiary,
                            onClick = { onReschedule(today.plusDays(choice.daysAhead)) }
                        )
                    }
                }
            }

            MenuRow("复制", onClick = onDuplicate)
            MenuRow("删除", color = Ink.danger, focusRequester = lastItemFocus, onClick = onDelete)
        }
    }
}

@Composable
private fun MenuRow(
    text: String,
    color: Color = Ink.ink,
    focusRequester: FocusRequester? = null,
    onClick: () -> Unit
) {
    QMenuItem(
        text = text,
        onClick = onClick,
        enabled = color != Ink.faint,
        danger = color == Ink.danger,
        focusRequester = focusRequester
    )
}

/** Alt+Space 的窗口菜单：还原 / 最小化 / 最大化 / 关闭。 */
@Composable
fun WindowSystemMenu(
    maximized: Boolean,
    onDismiss: () -> Unit,
    onRestore: () -> Unit,
    onMinimize: () -> Unit,
    onMaximize: () -> Unit,
    onClose: () -> Unit
) {
    val firstItemFocus = remember(maximized) { FocusRequester() }
    val lastItemFocus = remember { FocusRequester() }
    var menuHasFocus by remember { mutableStateOf(false) }
    val focusManager = LocalFocusManager.current
    LaunchedEffect(maximized) { runCatching { firstItemFocus.requestFocus() } }
    fun moveMenuFocus(direction: FocusDirection) {
        val moved = focusManager.moveFocus(direction)
        if (!moved || !menuHasFocus) {
            if (direction == FocusDirection.Down) {
                firstItemFocus.requestFocusSafely()
            } else {
                lastItemFocus.requestFocusSafely()
            }
        }
    }
    BoxWithConstraints(Modifier.fillMaxSize().zIndex(21f)) {
        Box(Modifier.matchParentSize().pointerInput(onDismiss) {
            detectTapGestures { onDismiss() }
        })
        Column(
            Modifier.offset(x = 12.dp, y = 44.dp).width(180.dp)
                .clip(RoundedCornerShape(12.dp))
                .background(Ink.surface)
                .border(1.dp, Ink.outline, RoundedCornerShape(12.dp))
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null
                ) {}
                .onFocusChanged { menuHasFocus = it.hasFocus }
                .focusGroup()
                .onPreviewKeyEvent { event ->
                    if (event.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                    when (event.key) {
                        Key.DirectionUp -> {
                            moveMenuFocus(FocusDirection.Up)
                            true
                        }
                        Key.DirectionDown -> {
                            moveMenuFocus(FocusDirection.Down)
                            true
                        }
                        else -> false
                    }
                }
                .padding(vertical = 5.dp)
        ) {
            MenuRow(
                "还原",
                color = if (maximized) Ink.ink else Ink.faint,
                focusRequester = if (maximized) firstItemFocus else null,
                onClick = { if (maximized) onRestore() }
            )
            MenuRow("最小化", onClick = onMinimize)
            MenuRow(
                "最大化",
                color = if (maximized) Ink.faint else Ink.ink,
                focusRequester = if (!maximized) firstItemFocus else null,
                onClick = { if (!maximized) onMaximize() }
            )
            MenuRow("关闭", color = Ink.danger, focusRequester = lastItemFocus, onClick = onClose)
        }
    }
}
