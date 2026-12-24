package app.quipo.ui.trash

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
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
import androidx.compose.ui.unit.dp
import app.quipo.data.TrashEntry
import app.quipo.data.TrashRestoreResult
import app.quipo.domain.DateLabels
import app.quipo.ui.repeat.RepeatFormat
import app.quipo.ui.theme.Space
import java.time.LocalDateTime

/** 剩余保留天数（向上取整，最小 0）；纯函数便于单测。 */
fun trashRemainingDays(expiresAt: Long, now: Long): Int {
    val left = expiresAt - now
    if (left <= 0) return 0
    return ((left + DAY_MILLIS - 1) / DAY_MILLIS).toInt()
}

private const val DAY_MILLIS = 86_400_000L

/**
 * 本机持久回收站（D4 方案 B）。
 *
 * 列表不跨端共享；恢复走原 UUID + 新 HLC 写回，随后正常同步。
 * 冲突时先提示，用户确认后才用回收站版本覆盖。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun TrashScreen(
    entries: List<TrashEntry>,
    onBack: () -> Unit,
    /** 恢复一条；force=true 表示用户确认覆盖冲突版本。 */
    onRestore: (id: Long, force: Boolean, onResult: (TrashRestoreResult?) -> Unit) -> Unit,
    /** 批量恢复：整批一个事务。 */
    onRestoreBatch: (ids: List<Long>, onDone: () -> Unit) -> Unit = { _, done -> done() },
    onDeletePermanently: (List<Long>) -> Unit,
    onClear: () -> Unit,
    onMessage: (String) -> Unit = {}
) {
    var selected by remember { mutableStateOf<Set<Long>>(emptySet()) }
    var confirmDelete by remember { mutableStateOf<List<Long>?>(null) }
    var confirmClear by remember { mutableStateOf(false) }
    var conflictId by remember { mutableStateOf<Long?>(null) }
    val now = System.currentTimeMillis()

    fun restore(id: Long, force: Boolean) {
        onRestore(id, force) { result ->
            when {
                result == null -> onMessage("恢复失败")
                result.conflict -> conflictId = id
                result.corrupted -> onMessage("该条快照已损坏，无法恢复")
                result.expired -> onMessage("已超过 30 天保留期，无法恢复")
                result.restoredTaskId != null -> {
                    selected = selected - id
                    onMessage(
                        if (result.listFallback) "原清单已删除，已恢复到「收件箱」"
                        else "已恢复「${result.title}」"
                    )
                }
            }
        }
    }

    Scaffold(
        contentWindowInsets = WindowInsets(0, 0, 0, 0),
        topBar = {
            TopAppBar(
                title = { Text("回收站", style = MaterialTheme.typography.titleLarge) },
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
                    if (selected.isNotEmpty()) {
                        TextButton(onClick = {
                            onRestoreBatch(selected.toList()) { selected = emptySet() }
                        }) {
                            Text("恢复所选")
                        }
                        TextButton(onClick = { confirmDelete = selected.toList() }) {
                            Text("删除所选", color = MaterialTheme.colorScheme.error)
                        }
                    } else if (entries.isNotEmpty()) {
                        TextButton(onClick = { confirmClear = true }) {
                            Text("清空", color = MaterialTheme.colorScheme.error)
                        }
                    }
                }
            )
        }
    ) { padding ->
        if (entries.isEmpty()) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(padding)
                    .padding(Space.pageGutter),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center
            ) {
                Text("回收站是空的", style = MaterialTheme.typography.titleMedium)
                Text(
                    "删除的日程会在这里保留 30 天，可随时恢复。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        } else {
            LazyColumn(
                modifier = Modifier.fillMaxSize().padding(padding),
                contentPadding = androidx.compose.foundation.layout.PaddingValues(
                    start = Space.pageGutter,
                    end = Space.pageGutter,
                    top = Space.s,
                    bottom = Space.listBottom
                ),
                verticalArrangement = Arrangement.spacedBy(Space.s)
            ) {
                items(entries, key = { it.id }) { entry ->
                    TrashRow(
                        entry = entry,
                        now = now,
                        checked = entry.id in selected,
                        onCheck = {
                            selected = if (entry.id in selected) selected - entry.id
                            else selected + entry.id
                        },
                        onRestore = { restore(entry.id, false) },
                        onDelete = { confirmDelete = listOf(entry.id) }
                    )
                }
            }
        }
    }

    if (confirmDelete != null) {
        val ids = confirmDelete!!
        AlertDialog(
            onDismissRequest = { confirmDelete = null },
            title = { Text("彻底删除？") },
            text = { Text("将永久删除 ${ids.size} 项，无法恢复。") },
            confirmButton = {
                TextButton(onClick = {
                    onDeletePermanently(ids)
                    selected = selected - ids.toSet()
                    confirmDelete = null
                }) { Text("彻底删除", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = { TextButton(onClick = { confirmDelete = null }) { Text("取消") } }
        )
    }

    if (confirmClear) {
        AlertDialog(
            onDismissRequest = { confirmClear = false },
            title = { Text("清空回收站？") },
            text = { Text("将永久删除全部 ${entries.size} 项，无法恢复。") },
            confirmButton = {
                TextButton(onClick = {
                    onClear()
                    selected = emptySet()
                    confirmClear = false
                }) { Text("清空", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = { TextButton(onClick = { confirmClear = false }) { Text("取消") } }
        )
    }

    conflictId?.let { id ->
        AlertDialog(
            onDismissRequest = { conflictId = null },
            title = { Text("该日程已被其它设备修改") },
            text = {
                Text(
                    "直接恢复可能覆盖另一设备上更新的内容。" +
                        "可以放弃恢复，或确认用回收站里的版本覆盖。"
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    conflictId = null
                    restore(id, force = true)
                }) { Text("用回收站版本覆盖", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = {
                TextButton(onClick = { conflictId = null }) { Text("取消") }
            }
        )
    }
}

@Composable
private fun TrashRow(
    entry: TrashEntry,
    now: Long,
    checked: Boolean,
    onCheck: () -> Unit,
    onRestore: () -> Unit,
    onDelete: () -> Unit
) {
    Surface(
        shape = androidx.compose.foundation.shape.RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surface,
        tonalElevation = 1.dp,
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(Modifier.padding(horizontal = Space.m, vertical = Space.s)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Checkbox(checked = checked, onCheckedChange = { onCheck() })
                Spacer(Modifier.width(Space.xs))
                Column(Modifier.weight(1f)) {
                    Text(
                        entry.title.ifBlank { "（无标题）" },
                        style = MaterialTheme.typography.bodyLarge,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1
                    )
                    val due = entry.dueAt?.let {
                        LocalDateTime.ofInstant(
                            java.time.Instant.ofEpochMilli(it),
                            java.time.ZoneId.systemDefault()
                        )
                    }
                    Text(
                        buildString {
                            append(entry.listName.ifBlank { "收件箱" })
                            if (due != null) {
                                append(" · ").append(due.monthValue).append("月")
                                append(due.dayOfMonth).append("日")
                                entry.dueAt?.let { append(" ").append(DateLabels.time(it)) }
                            }
                        },
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1
                    )
                    Text(
                        "剩余 ${trashRemainingDays(entry.expiresAt, now)} 天" +
                            (if (entry.subtaskCount > 0) " · ${entry.subtaskCount} 个子任务" else "") +
                            (if (entry.repeatMode != app.quipo.data.RepeatRule.MODE_NONE) " · 重复" else ""),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                IconButton(onClick = onRestore) {
                    Icon(Icons.Default.Check, contentDescription = "恢复")
                }
                IconButton(onClick = onDelete) {
                    Icon(
                        Icons.Default.Delete,
                        contentDescription = "彻底删除",
                        tint = MaterialTheme.colorScheme.error
                    )
                }
            }
        }
    }
}
