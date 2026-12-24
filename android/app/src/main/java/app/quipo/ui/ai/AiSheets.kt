package app.quipo.ui.ai

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.quipo.ai.model.AiEntry
import app.quipo.ai.model.AiPermission
import app.quipo.ai.tools.DeleteConfirmItem
import app.quipo.ai.tools.DeleteConfirmRequest
import app.quipo.ai.tools.DeleteDecision
import app.quipo.ai.tools.DeleteKind
import app.quipo.ai.tools.TimetableStartConfirmRequest
import app.quipo.ui.theme.Space
import kotlinx.coroutines.delay

// ---------------------------------------------------------------------------
// 用量 / 会话信息弹层
// ---------------------------------------------------------------------------

/**
 * 助手回复结尾的小气泡点开后：服务商/模型、深度思考、权限、工具调用、已写入、本轮 tokens、隐私说明。
 *
 * 与 PC 右栏信息一致，但**不显示价格/费用**。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AiUsageSheet(
    entry: AiEntry.Assistant,
    permission: AiPermission,
    modelName: String,
    stats: AiTurnStats,
    onDismiss: () -> Unit
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = MaterialTheme.colorScheme.surface
    ) {
        Column(
            Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = Space.l)
                .padding(bottom = Space.xxl)
        ) {
            Text(
                "本轮信息",
                style = MaterialTheme.typography.titleLarge,
                color = MaterialTheme.colorScheme.onSurface
            )
            Spacer(Modifier.height(Space.m))

            InfoRow("服务商", "DeepSeek")
            // 模型用运行时 preset 名；思考开关/权限是该条回答之后的当前值，不伪称历史值。
            InfoRow("模型", modelName)
            InfoRow(
                "当前权限",
                if (permission == AiPermission.READ_WRITE) "读写（删除需确认）" else "只读"
            )
            InfoRow("工具调用", "${stats.toolCalls} 次")
            InfoRow("已写入", "${stats.written} 条")

            HorizontalDivider(
                modifier = Modifier.padding(vertical = Space.s),
                color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f)
            )

            val usage = entry.usage
            if (usage == null) {
                Text(
                    "本轮 tokens：暂无统计（服务端未返回用量）",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            } else {
                Text(
                    "本轮 tokens",
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurface
                )
                Spacer(Modifier.height(Space.xs))
                usageRows(usage).forEach { (label, value) -> InfoRow(label, value) }
            }

            Spacer(Modifier.height(Space.m))
            Surface(
                shape = RoundedCornerShape(14.dp),
                color = MaterialTheme.colorScheme.surfaceContainerLow,
                modifier = Modifier.fillMaxWidth()
            ) {
                Text(
                    "隐私：消息、图片和 AI 读到的日程内容会发送给 DeepSeek 官方 API；" +
                        "API Key 只加密保存在本机，不参与同步与备份。会话与图片保存在本机，可随时删除。",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(Space.m)
                )
            }
        }
    }
}

@Composable
private fun InfoRow(label: String, value: String) {
    Row(Modifier.fillMaxWidth().padding(vertical = 3.dp)) {
        Text(
            label,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.width(96.dp)
        )
        Text(
            value,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurface
        )
    }
}

// ---------------------------------------------------------------------------
// 删除确认（两阶段删除的 UI 端）
// ---------------------------------------------------------------------------

/**
 * 删除确认弹窗（混合类型）：任务显示清单/到期/子任务数，其它类型显示类型标签与副标题。
 *
 * 默认焦点在「取消」，显示 90 秒倒计时。用户选择后交给 [onDecision]：
 * 批准 → [DeleteDecision.APPROVED]，取消按钮 → DENIED，点外部/返回 → CANCELLED。
 * 超时由核心层自己处理（[DeleteDecision.TIMEOUT]）。
 */
@Composable
fun AiDeleteConfirmDialog(
    request: DeleteConfirmRequest,
    expiresAt: Long,
    /** 待删任务里「重复或有 occurrence 历史」的实体 id（见 [AiDeleteFormat]）。 */
    repeatHistoryIds: Set<String> = emptySet(),
    onDecision: (DeleteDecision) -> Unit
) {
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(expiresAt) {
        while (now < expiresAt) {
            delay(1_000)
            now = System.currentTimeMillis()
        }
    }
    val seconds = remainingSeconds(expiresAt, now)
    val focusRequester = remember { FocusRequester() }
    LaunchedEffect(Unit) {
        runCatching { focusRequester.requestFocus() }
    }

    AlertDialog(
        onDismissRequest = { onDecision(DeleteDecision.CANCELLED) },
        title = {
            val allTasks = request.items.all { it.kind == DeleteKind.TASK }
            Text(
                if (allTasks) "AI 助手想删除 ${request.items.size} 项日程"
                else "AI 助手想删除 ${request.items.size} 项"
            )
        },
        text = {
            Column(
                Modifier
                    .heightIn(max = 360.dp)
                    .verticalScroll(rememberScrollState())
            ) {
                Text(
                    "来自 AI 助手 · 只有你确认后才会删除",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(Modifier.height(Space.s))
                val groups = request.items.groupBy { it.kind }
                if (groups.size > 1) {
                    // 混合类型：按类型分组（组顺序按首次出现，组内保持原顺序）
                    groups.forEach { (kind, items) ->
                        Text(
                            text = "${deleteKindLabel(kind)} (${items.size})",
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(top = Space.xs, bottom = 2.dp)
                        )
                        items.forEach { item -> DeleteConfirmItemRow(item, item.id in repeatHistoryIds) }
                    }
                } else {
                    request.items.forEach { item -> DeleteConfirmItemRow(item, item.id in repeatHistoryIds) }
                }
                Spacer(Modifier.height(Space.s))
                AiDeleteFormat.repeatHistoryHint(
                    request.items.count { it.kind == DeleteKind.TASK && it.id in repeatHistoryIds }
                )?.let { hint ->
                    Text(
                        text = hint,
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.error
                    )
                    Spacer(Modifier.height(Space.s))
                }
                Text(
                    text = if (seconds > 0) "$seconds 秒后自动取消" else "即将自动取消",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        },
        confirmButton = {
            TextButton(onClick = { onDecision(DeleteDecision.APPROVED) }) {
                Text("删除", color = MaterialTheme.colorScheme.error)
            }
        },
        dismissButton = {
            TextButton(
                onClick = { onDecision(DeleteDecision.DENIED) },
                modifier = Modifier.focusRequester(focusRequester)
            ) {
                Text("取消")
            }
        }
    )
}

/** 删除确认里的单项卡片：标题 + 类型相关副标题（不存在时用 error 色）。 */
@Composable
private fun DeleteConfirmItemRow(item: DeleteConfirmItem, repeatHistory: Boolean = false) {
    Surface(
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 3.dp)
    ) {
        Column(Modifier.padding(horizontal = Space.m, vertical = Space.s)) {
            Text(
                text = item.title,
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.SemiBold,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis
            )
            Text(
                text = deleteItemSubtitle(item),
                style = MaterialTheme.typography.labelSmall,
                color = if (item.exists) {
                    MaterialTheme.colorScheme.onSurfaceVariant
                } else {
                    MaterialTheme.colorScheme.error
                }
            )
            if (repeatHistory && item.kind == DeleteKind.TASK) {
                Text(
                    text = AiDeleteFormat.repeatHistoryItemHint(),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.error
                )
            }
        }
    }
}

/** 删除确认里每一项的第二行：任务沿用清单/到期/子任务数，其它类型用「类型 · 副标题」。 */
private fun deleteItemSubtitle(item: DeleteConfirmItem): String =
    if (item.kind == DeleteKind.TASK) {
        buildString {
            append(item.listName ?: "收件箱")
            append(" · ")
            append(dueLabel(item.dueAt))
            if (item.subtaskCount > 0) append(" · ${item.subtaskCount} 个子任务")
            if (!item.exists) append(" · 已不存在")
        }
    } else {
        buildString {
            append(deleteKindLabel(item.kind))
            val subtitle = item.subtitle?.takeIf { it.isNotBlank() }
            if (subtitle != null) {
                append(" · ")
                append(subtitle)
            }
            if (!item.exists) append(" · 已不存在")
        }
    }

/** 混合删除确认里的类型标签（历史课表 = 归档的旧课表）。 */
private fun deleteKindLabel(kind: DeleteKind): String = when (kind) {
    DeleteKind.TASK -> "日程"
    DeleteKind.LIST -> "清单"
    DeleteKind.MEMO -> "备忘"
    DeleteKind.HABIT -> "习惯"
    DeleteKind.COURSE -> "课程"
    DeleteKind.TIMETABLE_ARCHIVE -> "历史课表"
}

// ---------------------------------------------------------------------------
// 开始新课表确认（归档并清空）
// ---------------------------------------------------------------------------

/**
 * 「开始新课表」确认弹窗：归档当前课表并清空全部课程，默认焦点在「取消」，显示倒计时。
 *
 * 用户选择后交给 [onDecision]：批准 → [DeleteDecision.APPROVED]，取消按钮 → DENIED，
 * 点外部/返回 → CANCELLED。超时由核心层自己处理（[DeleteDecision.TIMEOUT]）。
 */
@Composable
fun TimetableStartConfirmDialog(
    request: TimetableStartConfirmRequest,
    expiresAt: Long,
    onDecision: (DeleteDecision) -> Unit
) {
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(expiresAt) {
        while (now < expiresAt) {
            delay(1_000)
            now = System.currentTimeMillis()
        }
    }
    val seconds = remainingSeconds(expiresAt, now)
    val focusRequester = remember { FocusRequester() }
    LaunchedEffect(Unit) {
        runCatching { focusRequester.requestFocus() }
    }

    AlertDialog(
        onDismissRequest = { onDecision(DeleteDecision.CANCELLED) },
        title = { Text("开始新课表？") },
        text = {
            Column(
                Modifier
                    .heightIn(max = 360.dp)
                    .verticalScroll(rememberScrollState())
            ) {
                Text(
                    "AI 助手想归档当前课表（${request.archiveName}，共 ${request.courseCount} 门课程）并清空课表。",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurface
                )
                Spacer(Modifier.height(Space.s))
                Text(
                    "归档仅保存在本设备（可在「课表设置 → 历史课表」查看）。",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(Modifier.height(Space.xxs))
                Text(
                    "课程清空会同步到其它设备。",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(Modifier.height(Space.xxs))
                Text(
                    "只有你确认后才会执行。",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(Modifier.height(Space.s))
                Text(
                    text = if (seconds > 0) "$seconds 秒后自动取消" else "即将自动取消",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        },
        confirmButton = {
            TextButton(onClick = { onDecision(DeleteDecision.APPROVED) }) {
                Text("归档并清空", color = MaterialTheme.colorScheme.error)
            }
        },
        dismissButton = {
            TextButton(
                onClick = { onDecision(DeleteDecision.DENIED) },
                modifier = Modifier.focusRequester(focusRequester)
            ) {
                Text("取消")
            }
        }
    )
}

// ---------------------------------------------------------------------------
// 通用确认弹窗
// ---------------------------------------------------------------------------

@Composable
fun AiConfirmDialog(
    title: String,
    message: String,
    confirmText: String = "确定",
    destructive: Boolean = false,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit
) {
    val focusRequester = remember { FocusRequester() }
    LaunchedEffect(Unit) {
        // 危险确认默认焦点放在「取消」，Enter 不会误触发删除。
        runCatching { focusRequester.requestFocus() }
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = { Text(message) },
        confirmButton = {
            TextButton(onClick = {
                onConfirm()
                onDismiss()
            }) {
                Text(
                    confirmText,
                    color = if (destructive) MaterialTheme.colorScheme.error
                    else MaterialTheme.colorScheme.primary
                )
            }
        },
        dismissButton = {
            TextButton(
                onClick = onDismiss,
                modifier = Modifier.focusRequester(focusRequester)
            ) { Text("取消") }
        }
    )
}
