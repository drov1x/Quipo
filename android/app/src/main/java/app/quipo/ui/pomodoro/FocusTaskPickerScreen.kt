package app.quipo.ui.pomodoro

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.quipo.data.Task
import app.quipo.domain.DateLabels
import app.quipo.domain.quadrant
import app.quipo.ui.components.QuadrantBadge
import app.quipo.ui.components.listLabel
import app.quipo.ui.components.quadrantColors
import app.quipo.ui.theme.Space
import java.time.LocalDate

/**
 * 「选择专注的日程」二级页面。
 *
 * 全屏列表，按「今天 / 接下来 / 未安排」分组、组内按时间排序，
 * 一眼能看到优先该做哪条，而不是从一个小弹窗里翻。点一行就选中并退回番茄钟页。
 */
@Composable
fun FocusTaskPickerScreen(
    tasks: List<Task>,
    selectedTaskId: Long?,
    frozen: Boolean = false,
    /** 本轮是否已暂停：只影响提示文案，不改变冻结/可选规则。 */
    paused: Boolean = false,
    onPick: (Long?) -> Unit,
    onBack: () -> Unit
) {
    val pending = remember(tasks) { tasks.filter { !it.done } }
    val today = app.quipo.ui.repeat.LocalToday.current
    val grouped = remember(pending) {
        // 逾期也要能选：逾期未完成现在会出现在「我的一天」，没理由不能拿它开番茄
        val overdueTasks = pending
            .filter { it.dueAt?.let { due -> DateLabels.toDate(due).isBefore(today) } == true }
            .sortedBy { it.dueAt }
        val todayTasks = pending
            .filter { it.dueAt?.let { due -> DateLabels.toDate(due) == today } == true }
            .sortedBy { it.dueAt }
        val laterTasks = pending
            .filter { it.dueAt?.let { due -> DateLabels.toDate(due).isAfter(today) } == true }
            .sortedBy { it.dueAt }
        // D1 之后不再有无时间日程；“未安排”分组移除（历史数据在迁移/入站时已补时间）。
        listOf(
            "逾期" to overdueTasks,
            "今天" to todayTasks,
            "接下来" to laterTasks
        )
    }

    Column(Modifier.fillMaxSize()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = Space.xs, end = Space.pageGutter, top = Space.s, bottom = Space.xs),
            verticalAlignment = Alignment.CenterVertically
        ) {
            IconButton(onClick = onBack) {
                Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "返回")
            }
            Column(Modifier.weight(1f)) {
                Text(
                    text = "选择专注的日程",
                    style = MaterialTheme.typography.titleLarge,
                    color = MaterialTheme.colorScheme.onBackground
                )
                Spacer(Modifier.height(2.dp))
                Text(
                    text = "${pending.size} 条待办 · 按时间先后排",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }

        val currentLabel = when {
            frozen && paused -> "已暂停"
            frozen -> "专注中"
            else -> "已选"
        }

        if (frozen) {
            Text(
                text = if (paused) {
                    "本轮专注已暂停，继续或重置后可切换"
                } else {
                    "本轮专注进行中，结束后可切换"
                },
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = Space.pageGutter, vertical = Space.xs)
            )
        }

        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(
                start = Space.pageGutter,
                end = Space.pageGutter,
                bottom = Space.listBottom
            ),
            verticalArrangement = Arrangement.spacedBy(Space.s)
        ) {
            if (pending.isEmpty()) {
                item(key = "empty") {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 48.dp),
                        horizontalAlignment = Alignment.CenterHorizontally
                    ) {
                        Text(
                            text = "没有待完成的日程",
                            style = MaterialTheme.typography.titleMedium,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        Spacer(Modifier.height(Space.xs))
                        Text(
                            text = "先去日程页新建一条，或者不关联日程、直接开始专注。",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }

            grouped.forEach { (title, items) ->
                if (items.isEmpty()) return@forEach
                item(key = "header-$title") {
                    PickerSectionHeader(title = title, count = items.size)
                }
                items(items, key = { "task-${it.id}" }) { task ->
                    FocusTaskPickerRow(
                        task = task,
                        selected = task.id == selectedTaskId,
                        enabled = !frozen,
                        currentLabel = currentLabel,
                        onClick = { if (!frozen) onPick(task.id) }
                    )
                }
            }

            item(key = "free") {
                Spacer(Modifier.height(Space.s))
                Surface(
                    onClick = { if (!frozen) onPick(null) },
                    enabled = !frozen,
                    shape = RoundedCornerShape(18.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerLow,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = Space.m, vertical = Space.m),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Box(
                            Modifier
                                .size(20.dp)
                                .clip(CircleShape)
                                .background(MaterialTheme.colorScheme.outline.copy(alpha = 0.35f)),
                            contentAlignment = Alignment.Center
                        ) {
                            Text("－", style = MaterialTheme.typography.labelMedium)
                        }
                        Spacer(Modifier.width(Space.s))
                        Column(Modifier.weight(1f)) {
                            Text(
                                text = "不关联日程",
                                style = MaterialTheme.typography.bodyLarge,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                            Text(
                                text = "自由专注，不计到某一条日程上",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        if (selectedTaskId == null) {
                            CurrentPill(currentLabel)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun PickerSectionHeader(title: String, count: Int) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = Space.m, bottom = Space.xxs),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(
            Modifier
                .size(width = 3.dp, height = 14.dp)
                .background(MaterialTheme.colorScheme.primary, CircleShape)
        )
        Spacer(Modifier.width(Space.s))
        Text(
            text = title,
            style = MaterialTheme.typography.titleSmall,
            fontWeight = FontWeight.SemiBold,
            color = MaterialTheme.colorScheme.onSurface
        )
        Spacer(Modifier.width(Space.xs))
        Text(
            text = "$count 项",
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}

@Composable
private fun FocusTaskPickerRow(
    task: Task,
    selected: Boolean,
    enabled: Boolean = true,
    currentLabel: String = "已选",
    onClick: () -> Unit
) {
    val qColors = quadrantColors(task.quadrant())
    Surface(
        onClick = onClick,
        enabled = enabled,
        shape = RoundedCornerShape(18.dp),
        color = if (selected) {
            MaterialTheme.colorScheme.primary.copy(alpha = 0.10f)
        } else {
            MaterialTheme.colorScheme.surface
        },
        shadowElevation = if (selected) 0.dp else 1.dp,
        modifier = Modifier.fillMaxWidth()
    ) {
        Row(
            modifier = Modifier.padding(horizontal = Space.m, vertical = Space.m),
            verticalAlignment = Alignment.CenterVertically
        ) {
            QuadrantBadge(task.quadrant(), size = 20)
            Spacer(Modifier.width(Space.s))
            Column(Modifier.weight(1f)) {
                Text(
                    text = task.title,
                    style = MaterialTheme.typography.bodyLarge,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Spacer(Modifier.height(2.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    if (task.dueAt != null) {
                        Text(
                            text = DateLabels.time(task.dueAt),
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.SemiBold,
                            color = qColors.text,
                            fontSize = 11.sp
                        )
                        Text(
                            text = "  ·  ",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Text(
                        text = task.listLabel(),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                app.quipo.ui.components.OverdueTag(
                    task = task,
                    style = MaterialTheme.typography.labelSmall
                )
            }
            Spacer(Modifier.width(Space.s))
            if (selected) CurrentPill(currentLabel) else Text(
                text = "›",
                style = MaterialTheme.typography.titleLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f)
            )
        }
    }
}

/**
 * 「专注中 / 已暂停 / 已选」状态胶囊。
 *
 * 用 primaryContainer + onPrimaryContainer，而不是 primary 小字压在 primary@16% 上：
 * 后者在默认玉绿浅色只有约 2.7:1、琥珀约 1.5:1（B0 验证 P3）。
 */
@Composable
private fun CurrentPill(label: String) {
    Box(
        Modifier
            .clip(RoundedCornerShape(10.dp))
            .background(MaterialTheme.colorScheme.primaryContainer)
            .padding(horizontal = 8.dp, vertical = 3.dp)
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            fontWeight = FontWeight.SemiBold,
            color = MaterialTheme.colorScheme.onPrimaryContainer
        )
    }
}
