package app.quipo.ui.month

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import app.quipo.data.Task
import app.quipo.data.TaskList
import app.quipo.domain.DateLabels
import app.quipo.domain.splitPendingDone
import app.quipo.ui.components.CompletedDivider
import app.quipo.ui.components.TaskRow
import app.quipo.ui.theme.ListPalette
import app.quipo.ui.theme.Space
import java.time.LocalDate

/**
 * 宽屏时「视图」页右侧的日程栏：列出某一天的日程。
 *
 * 独立成一个组件，是为了不去动 [MonthScreen] 内部的布局 ——
 * 左边的日历照常工作，右边只是多一列信息。
 */
@Composable
fun DayAgendaPane(
    date: LocalDate,
    tasks: List<Task>,
    lists: List<TaskList>,
    glowStyle: Int,
    onOpen: (Long) -> Unit,
    onToggleDone: (Task) -> Unit,
    modifier: Modifier = Modifier
) {
    val dayTasks = tasks
        .filter { it.dueAt != null && DateLabels.toDate(it.dueAt!!) == date }
        .sortedBy { it.dueAt ?: 0L }
    // 完成切换后 tasks 变化 → 重新分组，已完成的自动移到分隔条下面
    val sections = remember(dayTasks) { splitPendingDone(dayTasks) }
    val listColorById = lists.associate { it.id to it.color }
    val baseAccent = MaterialTheme.colorScheme.primary

    Column(
        modifier
            .fillMaxHeight()
            .padding(top = Space.pageTop, end = Space.pageGutter, bottom = Space.listBottom)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = "${date.monthValue}月${date.dayOfMonth}日",
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onBackground
            )
            Spacer(Modifier.width(Space.xs))
            Text(
                text = DateLabels.weekday(date),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.primary
            )
            Spacer(Modifier.weight(1f))
            Text(
                text = "${dayTasks.size} 项",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        Spacer(Modifier.height(Space.s))
        if (dayTasks.isEmpty()) {
            Text(
                text = "这天没有安排",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        } else {
            LazyColumn(
                contentPadding = PaddingValues(bottom = Space.xl),
                verticalArrangement = Arrangement.spacedBy(Space.xs)
            ) {
                items(sections.pending, key = { it.id }) { task ->
                    TaskRow(
                        task = task,
                        onClick = { onOpen(task.id) },
                        onToggleDone = { onToggleDone(task) },
                        glowStyle = glowStyle,
                        accentColor = task.listId
                            ?.let { listColorById[it] }
                            ?.let { ListPalette.color(it) }
                            ?: baseAccent
                    )
                }
                if (sections.completed.isNotEmpty()) {
                    item(key = "completed-divider") {
                        CompletedDivider(sections.completed.size)
                    }
                }
                items(sections.completed, key = { it.id }) { task ->
                    TaskRow(
                        task = task,
                        onClick = { onOpen(task.id) },
                        onToggleDone = { onToggleDone(task) },
                        glowStyle = glowStyle,
                        accentColor = task.listId
                            ?.let { listColorById[it] }
                            ?.let { ListPalette.color(it) }
                            ?: baseAccent
                    )
                }
            }
        }
    }
}
