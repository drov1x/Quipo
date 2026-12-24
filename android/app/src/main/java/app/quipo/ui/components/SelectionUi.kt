package app.quipo.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.quipo.data.TaskList
import app.quipo.domain.Quadrant
import app.quipo.ui.theme.ListPalette
import app.quipo.ui.theme.Space

/**
 * 多选态顶部条：`← 退出` + `已选 N 项` + `全选 / 取消全选`。
 *
 * 日程页与四象限共用；放在页面原来的标题区域（高度接近原标题，避免列表跳动）。
 */
@Composable
fun SelectionTopBar(
    selectedCount: Int,
    allSelected: Boolean,
    onExit: () -> Unit,
    onToggleSelectAll: () -> Unit,
    modifier: Modifier = Modifier
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .padding(top = Space.pageTop, bottom = Space.xs),
        verticalAlignment = Alignment.CenterVertically
    ) {
        IconButton(onClick = onExit, modifier = Modifier.size(Space.touchMin)) {
            Icon(
                imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                contentDescription = "退出多选",
                tint = MaterialTheme.colorScheme.onSurface
            )
        }
        Spacer(Modifier.width(Space.xs))
        Text(
            text = "已选 $selectedCount 项",
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.SemiBold,
            color = MaterialTheme.colorScheme.onSurface,
            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }
        )
        Spacer(Modifier.weight(1f))
        TextButton(onClick = onToggleSelectAll) {
            Text(if (allSelected) "取消全选" else "全选")
        }
    }
}

/**
 * 多选态底部浮动操作条（挂在 dock 上方）：
 * 完成/取消完成（按选中项是否都已完成自适应一个按钮）、移入清单、删除。
 */
@Composable
fun SelectionActionBar(
    allDone: Boolean,
    onSetDone: () -> Unit,
    onMove: () -> Unit,
    onDelete: () -> Unit,
    modifier: Modifier = Modifier,
    /** 四象限页传「移入象限」，日程页用默认「移入清单」。 */
    moveLabel: String = "移入清单",
    /** 四象限页同时需要「移入清单」和「移入象限」两个入口；其它页面保持单入口。 */
    onMoveSecondary: (() -> Unit)? = null,
    secondaryMoveLabel: String = "移入象限",
    /** 没有「完成/未完成」概念的页面（如备忘录）可以只留删除。 */
    showSetDone: Boolean = true,
    /** 没有「移动」操作的页面（如习惯/备忘录）不显示移动按钮。 */
    showMove: Boolean = true,
    /**
     * 完成按钮是否用明确的「全部完成 / 全部取消」文案。
     *
     * 默认沿用「完成 / 取消完成」；混合选择（部分已完成）时默认文案只显示「完成」，
     * 看不出它会把所有选中项都置为完成。习惯批量在 MemoScreen 传 true。
     */
    explicitDoneLabels: Boolean = false
) {
    Surface(
        modifier = modifier,
        shape = RoundedCornerShape(24.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        shadowElevation = 6.dp
    ) {
        Row(
            modifier = Modifier.padding(horizontal = Space.s, vertical = 2.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            if (showSetDone) {
                TextButton(onClick = onSetDone) {
                    Text(
                        when {
                            explicitDoneLabels && allDone -> "全部取消"
                            explicitDoneLabels -> "全部完成"
                            allDone -> "取消完成"
                            else -> "完成"
                        }
                    )
                }
            }
            if (showMove) {
                TextButton(onClick = onMove) {
                    Text(moveLabel)
                }
            }
            if (showMove && onMoveSecondary != null) {
                TextButton(onClick = onMoveSecondary) {
                    Text(secondaryMoveLabel)
                }
            }
            TextButton(onClick = onDelete) {
                Text("删除", color = MaterialTheme.colorScheme.error)
            }
        }
    }
}

/**
 * 四象限批量移动的底部面板：选一个象限，把选中任务批量写入 important/urgent。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MoveToQuadrantSheet(
    onDismiss: () -> Unit,
    onPick: (Quadrant) -> Unit
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = MaterialTheme.colorScheme.surface
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(bottom = Space.xl)
        ) {
            Text(
                text = "移入象限",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.padding(horizontal = Space.l, vertical = Space.m)
            )
            Quadrant.entries.forEach { quadrant ->
                val colors = quadrantColors(quadrant)
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { onPick(quadrant) }
                        .padding(horizontal = Space.l, vertical = Space.m),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    QuadrantBadge(quadrant, size = 28)
                    Spacer(Modifier.width(Space.m))
                    Column(Modifier.weight(1f)) {
                        Text(
                            text = quadrant.title,
                            style = MaterialTheme.typography.bodyLarge,
                            color = colors.text,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        Text(
                            text = quadrant.hint,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }
        }
    }
}

/**
 * 移入清单的底部面板：收件箱 + 全部清单。
 *
 * [onPick] 传 null 表示移入收件箱；传 TaskList 表示移入该清单。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MoveToListSheet(
    lists: List<TaskList>,
    onDismiss: () -> Unit,
    onPick: (TaskList?) -> Unit
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = MaterialTheme.colorScheme.surface
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(bottom = Space.xl)
        ) {
            Text(
                text = "移入清单",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.padding(horizontal = Space.l, vertical = Space.m)
            )
            Column(
                modifier = Modifier
                    .heightIn(max = 420.dp)
                    .verticalScroll(rememberScrollState())
            ) {
                MoveRow(
                    name = "收件箱",
                    note = "未固定的日程",
                    dotColor = MaterialTheme.colorScheme.primary,
                    onClick = { onPick(null) }
                )
                HorizontalDivider(
                    modifier = Modifier.padding(horizontal = Space.l, vertical = Space.xs),
                    thickness = 1.dp,
                    color = MaterialTheme.colorScheme.outlineVariant
                )
                lists.forEach { list ->
                    MoveRow(
                        name = list.name,
                        note = list.note.ifBlank { null },
                        dotColor = ListPalette.color(list.color),
                        onClick = { onPick(list) }
                    )
                }
            }
        }
    }
}

@Composable
private fun MoveRow(
    name: String,
    note: String?,
    dotColor: androidx.compose.ui.graphics.Color,
    onClick: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = Space.l, vertical = Space.m),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(
            Modifier
                .size(10.dp)
                .clip(CircleShape)
                .background(dotColor)
        )
        Spacer(Modifier.width(Space.m))
        Column(Modifier.weight(1f)) {
            Text(
                text = name,
                style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            if (note != null) {
                Text(
                    text = note,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
    }
}
