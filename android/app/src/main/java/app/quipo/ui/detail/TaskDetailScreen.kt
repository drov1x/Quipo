package app.quipo.ui.detail

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import androidx.compose.material3.AssistChipDefaults
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CheckboxDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.dp
import app.quipo.data.Subtask
import app.quipo.data.Task
import app.quipo.data.TaskOccurrence
import app.quipo.domain.DateLabels
import app.quipo.domain.quadrant
import app.quipo.ui.components.quadrantColors
import app.quipo.ui.components.listLabel
import app.quipo.ui.repeat.LocalToday
import app.quipo.ui.repeat.RepeatFormat
import app.quipo.ui.theme.ButtonShape
import app.quipo.ui.theme.Space

/**
 * 单个日程的详情页：状态、番茄进度、子任务清单都在这里管理。
 *
 * 标题全宽、不带前置勾选框 —— 标题是页面唯一主角，勾选框不该抢第一视觉。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun TaskDetailScreen(
    task: Task,
    subtasks: List<Subtask>,
    /** 该任务按同步贡献聚合的番茄数（F04：不再展示兼容字段 pomodoroDone）。 */
    focusPomodoroCount: Int = 0,
    onBack: () -> Unit,
    onEdit: () -> Unit,
    onDelete: () -> Unit,
    onToggleDone: () -> Unit,
    onStartPomodoro: () -> Unit,
    onAddSubtask: (String) -> Unit,
    onToggleSubtask: (Subtask) -> Unit,
    onDeleteSubtask: (Subtask) -> Unit,
    /** 该任务的全部 occurrence（重复摘要/积压/停止重复用）；普通任务传空。 */
    occurrences: List<TaskOccurrence> = emptyList(),
    /** 确认停止重复；成功后由上层刷新状态并提示。 */
    onStopRepeat: () -> Unit = {}
) {
    var newSubtask by remember { mutableStateOf("") }
    // 删除日程先确认：误触顶栏删除图标不会直接丢数据
    var showDeleteConfirm by remember { mutableStateOf(false) }
    var showStopRepeatConfirm by remember { mutableStateOf(false) }
    val doneSubtasks = subtasks.count { it.done }
    val q = task.quadrant()
    val qColors = quadrantColors(q)
    val today = LocalToday.current
    val repeatInfo = RepeatFormat.cardInfo(task, occurrences, today)
    val repeatSummary = RepeatFormat.fullSummary(task)
    val hasRepeatSection = repeatSummary != null || repeatInfo.hasOccurrences

    Scaffold(
        contentWindowInsets = WindowInsets(0, 0, 0, 0),
        topBar = {
            TopAppBar(
                title = { Text("日程详情", style = MaterialTheme.typography.titleLarge) },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.background
                ),
                windowInsets = WindowInsets(0, 0, 0, 0),
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "返回")
                    }
                },
                actions = {
                    IconButton(onClick = onEdit) {
                        Icon(Icons.Default.Edit, contentDescription = "编辑")
                    }
                    IconButton(onClick = { showDeleteConfirm = true }) {
                        Icon(Icons.Default.Delete, contentDescription = "删除")
                    }
                }
            )
        }
    ) { padding ->
        Column(
            modifier = Modifier
                .padding(padding)
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(Space.pageGutter)
        ) {
            Text(
                text = task.title,
                style = MaterialTheme.typography.headlineSmall,
                textDecoration = if (task.done) TextDecoration.LineThrough else null,
                color = MaterialTheme.colorScheme.onSurface.copy(alpha = if (task.done) 0.55f else 1f)
            )

            Spacer(Modifier.height(Space.m))

            Row(horizontalArrangement = Arrangement.spacedBy(Space.s)) {
                AssistChip(
                    onClick = {},
                    label = { Text(q.title) },
                    shape = MaterialTheme.shapes.small,
                    colors = AssistChipDefaults.assistChipColors(
                        containerColor = qColors.container,
                        labelColor = qColors.text
                    ),
                    border = null
                )
                AssistChip(
                    onClick = {},
                    label = { Text(task.listLabel()) },
                    shape = MaterialTheme.shapes.small,
                    colors = AssistChipDefaults.assistChipColors(
                        containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
                        labelColor = MaterialTheme.colorScheme.onSurfaceVariant
                    ),
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
                )
            }

            Spacer(Modifier.height(Space.m))

            val due = task.dueAt
            Text(
                text = if (due == null) {
                    "未安排时间"
                } else {
                    "${DateLabels.dayTitle(DateLabels.toDate(due), today)} ${DateLabels.time(due)} · 预计 ${task.durationMinutes} 分钟"
                },
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )

            Spacer(Modifier.height(Space.l))

            // ---------- 重复 ----------
            if (hasRepeatSection) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    SectionTitle("重复")
                    Spacer(Modifier.weight(1f))
                    Text(
                        text = RepeatFormat.occurrenceSummary(repeatInfo),
                        style = MaterialTheme.typography.labelMedium,
                        color = if (repeatInfo.pendingOverdue > 0) {
                            MaterialTheme.colorScheme.error
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        }
                    )
                }
                Spacer(Modifier.height(Space.xs))
                if (repeatSummary != null) {
                    Text(
                        text = repeatSummary,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    Spacer(Modifier.height(Space.xs))
                }
                if (task.repeatMode != app.quipo.data.RepeatRule.MODE_NONE) {
                    OutlinedButton(
                        onClick = { showStopRepeatConfirm = true },
                        shape = ButtonShape
                    ) { Text("停止重复", color = MaterialTheme.colorScheme.error) }
                }
                Spacer(Modifier.height(Space.l))
            }

            // 主操作行
            Row(horizontalArrangement = Arrangement.spacedBy(Space.m)) {
                Button(
                    onClick = onStartPomodoro,
                    shape = ButtonShape,
                    modifier = Modifier.weight(1f).height(Space.buttonHeight)
                ) { Text("开始专注") }

                if (task.done) {
                    FilledTonalButton(
                        onClick = onToggleDone,
                        shape = ButtonShape,
                        modifier = Modifier.height(Space.buttonHeight)
                    ) {
                        Icon(Icons.Default.Check, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(Space.xs))
                        Text("已完成")
                    }
                } else {
                    OutlinedButton(
                        onClick = onToggleDone,
                        shape = ButtonShape,
                        modifier = Modifier.height(Space.buttonHeight)
                    ) { Text("标记完成") }
                }
            }

            Spacer(Modifier.height(Space.xxl))

            // 番茄不再在日程里预设数量：这里只展示已经完成的次数
            if (focusPomodoroCount > 0) {
                Text(
                    text = "累计专注 $focusPomodoroCount 个番茄",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(Modifier.height(Space.s))
            }

            Spacer(Modifier.height(Space.xxl))

            // ---------- 子任务 ----------
            Row(verticalAlignment = Alignment.CenterVertically) {
                SectionTitle("子任务")
                Spacer(Modifier.weight(1f))
                Text(
                    text = "$doneSubtasks / ${subtasks.size}",
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            Spacer(Modifier.height(Space.xs))

            if (subtasks.isEmpty()) {
                Text(
                    text = "还没有子任务",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.55f),
                    modifier = Modifier.padding(vertical = Space.s)
                )
            }

            subtasks.forEach { subtask ->
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = Space.touchMin),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Checkbox(
                        checked = subtask.done,
                        onCheckedChange = { onToggleSubtask(subtask) },
                        modifier = Modifier.size(Space.touchMin),
                        colors = CheckboxDefaults.colors(
                            checkedColor = MaterialTheme.colorScheme.primary,
                            uncheckedColor = MaterialTheme.colorScheme.outline,
                            checkmarkColor = MaterialTheme.colorScheme.onPrimary
                        )
                    )
                    Text(
                        text = subtask.title,
                        style = MaterialTheme.typography.bodyMedium,
                        textDecoration = if (subtask.done) TextDecoration.LineThrough else null,
                        color = MaterialTheme.colorScheme.onSurface.copy(
                            alpha = if (subtask.done) 0.5f else 1f
                        ),
                        modifier = Modifier.weight(1f)
                    )
                    IconButton(
                        onClick = { onDeleteSubtask(subtask) },
                        // 44dp 触控目标（和行高一致），图标视觉大小不变
                        modifier = Modifier.size(Space.touchMin)
                    ) {
                        Icon(
                            Icons.Default.Close,
                            contentDescription = "删除子任务",
                            modifier = Modifier.size(18.dp),
                            tint = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }

            Spacer(Modifier.height(Space.s))

            Row(verticalAlignment = Alignment.CenterVertically) {
                OutlinedTextField(
                    value = newSubtask,
                    onValueChange = { newSubtask = it },
                    placeholder = { Text("添加子任务") },
                    singleLine = true,
                    shape = RoundedCornerShape(16.dp),
                    modifier = Modifier.weight(1f)
                )
                Spacer(Modifier.width(Space.s))
                FilledIconButton(
                    onClick = {
                        if (newSubtask.isNotBlank()) {
                            onAddSubtask(newSubtask)
                            newSubtask = ""
                        }
                    },
                    shape = RoundedCornerShape(16.dp),
                    modifier = Modifier.size(48.dp)
                ) {
                    Icon(
                        Icons.Default.Add,
                        contentDescription = "添加子任务",
                        modifier = Modifier.size(20.dp)
                    )
                }
            }

            if (task.notes.isNotBlank()) {
                Spacer(Modifier.height(Space.xxl))
                SectionTitle("备注")
                Spacer(Modifier.height(Space.xs))
                Text(
                    text = task.notes,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurface
                )
            }

            Spacer(Modifier.height(Space.xxxl))
        }
    }

    if (showDeleteConfirm) {
        AlertDialog(
            onDismissRequest = { showDeleteConfirm = false },
            title = { Text("删除这条日程？") },
            text = {
                Text(
                    RepeatFormat.deleteConfirmText(
                        task,
                        repeatInfo.hasOccurrences,
                        subtaskCount = subtasks.size
                    )
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    showDeleteConfirm = false
                    onDelete()
                }) {
                    Text("删除", color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = {
                TextButton(onClick = { showDeleteConfirm = false }) { Text("取消") }
            }
        )
    }

    if (showStopRepeatConfirm) {
        AlertDialog(
            onDismissRequest = { showStopRepeatConfirm = false },
            title = { Text("停止重复？") },
            text = { Text(RepeatFormat.stopRepeatConfirmText(task, repeatInfo)) },
            confirmButton = {
                TextButton(onClick = {
                    showStopRepeatConfirm = false
                    onStopRepeat()
                }) {
                    Text("停止重复", color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = {
                TextButton(onClick = { showStopRepeatConfirm = false }) { Text("取消") }
            }
        )
    }
}

@Composable
private fun SectionTitle(text: String) {
    Text(
        text = text,
        style = MaterialTheme.typography.titleMedium,
        fontWeight = FontWeight.SemiBold,
        color = MaterialTheme.colorScheme.onSurface
    )
}
