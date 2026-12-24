package app.quipo.ui.month

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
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
import androidx.compose.ui.graphics.Color
import app.quipo.data.Task
import app.quipo.domain.splitPendingDone
import app.quipo.ui.components.CompletedDivider
import app.quipo.ui.components.TaskRow
import app.quipo.ui.theme.Space

/**
 * 视图页通用的日程列表栏：标题 + 数量、未完成在前、已完成置底并用分隔条隔开。
 *
 * 只负责内容本身，不带背景与圆角；高度、内边距等由调用方通过 [modifier] 控制。
 * 月视图的空状态仍由 MonthScreen 自己处理，这里只显示一行 [emptyText]。
 */
@Composable
fun ScheduleListPane(
    title: String,
    tasks: List<Task>,
    glowStyle: Int,
    accentOf: (Task) -> Color,
    onOpen: (Long) -> Unit,
    onToggleDone: (Task) -> Unit,
    modifier: Modifier = Modifier,
    emptyText: String = "还没有安排"
) {
    val sections = remember(tasks) { splitPendingDone(tasks) }

    Column(modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = Space.pageGutter, vertical = Space.xs),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = title,
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.onSurface
            )
            Spacer(Modifier.width(Space.xs))
            Text(
                text = "${tasks.size} 项",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        if (tasks.isEmpty()) {
            Text(
                text = emptyText,
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = Space.pageGutter)
            )
        } else {
            LazyColumn(
                contentPadding = PaddingValues(
                    start = Space.pageGutter,
                    end = Space.pageGutter,
                    bottom = Space.listBottom
                ),
                verticalArrangement = Arrangement.spacedBy(Space.xs)
            ) {
                items(sections.pending, key = { it.id }) { task ->
                    TaskRow(
                        task = task,
                        onClick = { onOpen(task.id) },
                        onToggleDone = { onToggleDone(task) },
                        glowStyle = glowStyle,
                        accentColor = accentOf(task)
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
                        accentColor = accentOf(task)
                    )
                }
            }
        }
    }
}
