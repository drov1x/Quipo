package app.quipo.ui.month

import androidx.compose.foundation.background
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
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import app.quipo.data.Task
import app.quipo.data.TaskList
import app.quipo.domain.DateLabels
import app.quipo.ui.components.TaskRow
import app.quipo.ui.theme.ListPalette
import app.quipo.ui.theme.Space
import java.time.LocalDate

/**
 * 时间轴上点「⋯」打开的二级页面：看这一段时间里同时进行的所有日程。
 *
 * 上面是这一段（同一时间点叠在一起、在轴上放不下的那些），
 * 下面是这天其余的安排，避免为了看一条还要退回去。
 */
@Composable
fun TimelineOverflowScreen(
    date: LocalDate,
    fromMinute: Int,
    toMinute: Int,
    tasks: List<Task>,
    lists: List<TaskList>,
    glowStyle: Int,
    onOpen: (Long) -> Unit,
    onToggleDone: (Task) -> Unit,
    onBack: () -> Unit
) {
    val listColorById = remember(lists) { lists.associate { it.id to it.color } }
    val baseAccent = MaterialTheme.colorScheme.primary
    fun accentOf(task: Task): Color =
        task.listId?.let { listColorById[it] }?.let { ListPalette.color(it) } ?: baseAccent

    val dayTasks = remember(tasks, date) {
        tasks
            .filter { it.dueAt != null && DateLabels.toDate(it.dueAt!!) == date }
            .sortedBy { it.dueAt ?: 0L }
    }
    val (inWindow, others) = remember(dayTasks, fromMinute, toMinute) {
        dayTasks.partition { task ->
            // 与时间轴同一套 Q5 口径：dueAt 归日、startAt 当天时分、跨天截 24:00
            val span = timelineDaySpan(task) ?: return@partition false
            span.startMinute < toMinute && span.endMinute > fromMinute
        }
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
                    text = "${date.monthValue}月${date.dayOfMonth}日 ${DateLabels.weekday(date)}",
                    style = MaterialTheme.typography.titleLarge,
                    color = MaterialTheme.colorScheme.onBackground
                )
                Spacer(Modifier.height(2.dp))
                Text(
                    text = "${timelineTimeLabel(fromMinute)} – ${timelineTimeLabel(toMinute)}" +
                        " · 同时 ${inWindow.size} 项",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.primary
                )
            }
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
            item(key = "window-title") {
                GroupTitle(text = "这一段时间", count = inWindow.size)
            }
            if (inWindow.isEmpty()) {
                item(key = "window-empty") {
                    Text(
                        text = "这一段已经没有安排了。",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            } else {
                items(inWindow, key = { "w-${it.id}" }) { task ->
                    TaskRow(
                        task = task,
                        onClick = { onOpen(task.id) },
                        onToggleDone = { onToggleDone(task) },
                        glowStyle = glowStyle,
                        accentColor = accentOf(task)
                    )
                }
            }

            if (others.isNotEmpty()) {
                item(key = "others-title") {
                    GroupTitle(text = "这天其他安排", count = others.size)
                }
                items(others, key = { "o-${it.id}" }) { task ->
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

@Composable
private fun GroupTitle(text: String, count: Int) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(top = Space.m, bottom = Space.xxs),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(
            Modifier
                .size(width = 3.dp, height = 14.dp)
                .background(MaterialTheme.colorScheme.primary)
        )
        Spacer(Modifier.width(Space.s))
        Text(
            text = text,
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
