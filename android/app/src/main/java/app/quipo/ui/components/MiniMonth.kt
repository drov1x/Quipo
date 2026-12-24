package app.quipo.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowLeft
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.quipo.data.Task
import app.quipo.domain.DateLabels
import app.quipo.ui.theme.SelectedTokens
import app.quipo.ui.theme.Space
import app.quipo.ui.theme.compositeOver
import app.quipo.ui.theme.readableBoundary
import java.time.LocalDate
import java.time.YearMonth

/**
 * 宽屏右侧常驻的小月历。
 *
 * 和「视图」页的月历不是一个东西：这里只负责**选日期**，
 * 格子小、不显示到期任务，点某天就把当前页切到那天。
 * 日程页和四象限页都复用它。
 */
@Composable
fun MiniMonth(
    tasks: List<Task>,
    selected: LocalDate,
    onSelect: (LocalDate) -> Unit,
    modifier: Modifier = Modifier
) {
    var month by remember(selected) { mutableStateOf(YearMonth.from(selected)) }
    val today = app.quipo.ui.repeat.LocalToday.current
    val doneByDay = remember(tasks) {
        tasks.filter { it.done && it.dueAt != null }
            .groupBy { DateLabels.toDate(it.dueAt!!) }
    }

    Column(modifier) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = "${month.monthValue}月",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onBackground
            )
            Text(
                text = " ${month.year}",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Spacer(Modifier.weight(1f))
            IconButton(onClick = { month = month.minusMonths(1) }) {
                Icon(
                    Icons.AutoMirrored.Filled.KeyboardArrowLeft,
                    contentDescription = "上个月",
                    tint = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            IconButton(onClick = { month = month.plusMonths(1) }) {
                Icon(
                    Icons.AutoMirrored.Filled.KeyboardArrowRight,
                    contentDescription = "下个月",
                    tint = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }

        Row(Modifier.fillMaxWidth()) {
            listOf("一", "二", "三", "四", "五", "六", "日").forEach { label ->
                Text(
                    text = label,
                    style = MaterialTheme.typography.labelSmall.copy(fontSize = 11.sp),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.weight(1f),
                    textAlign = androidx.compose.ui.text.style.TextAlign.Center
                )
            }
        }

        Spacer(Modifier.padding(top = 4.dp))

        val weeks = buildWeeks(month)
        weeks.forEach { week ->
            Row(Modifier.fillMaxWidth()) {
                week.forEach { date ->
                    Box(Modifier.weight(1f), contentAlignment = Alignment.Center) {
                        if (date == null) {
                            Spacer(Modifier.aspectRatio(1f))
                        } else {
                            val isSelected = date == selected
                            val isToday = date == today
                            val hasDone = doneByDay[date].orEmpty().isNotEmpty()
                            val primary = MaterialTheme.colorScheme.primary
                            val surface = MaterialTheme.colorScheme.surface
                            val todayBackground = primary.copy(alpha = 0.16f)
                            val todayBackgroundOpaque = compositeOver(todayBackground, surface)
                            Box(
                                Modifier
                                    .aspectRatio(1f)
                                    .padding(2.dp)
                                    .clip(CircleShape)
                                    .background(
                                        when {
                                            isSelected -> primary
                                            isToday -> todayBackground
                                            else -> Color.Transparent
                                        }
                                    )
                                    .clickable { onSelect(date) },
                                contentAlignment = Alignment.Center
                            ) {
                                Text(
                                    text = "${date.dayOfMonth}",
                                    style = MaterialTheme.typography.labelMedium.copy(fontSize = 11.sp),
                                    fontWeight = if (isSelected || isToday) FontWeight.Bold else FontWeight.Normal,
                                    color = when {
                                        isSelected -> MaterialTheme.colorScheme.onPrimary
                                        // 背景 token 保留（主色 16% 软底），前景改可读 token。
                                        isToday -> SelectedTokens.content(primary, todayBackgroundOpaque)
                                        else -> MaterialTheme.colorScheme.onSurface
                                    }
                                )
                                if (hasDone) {
                                    Box(
                                        Modifier
                                            .align(Alignment.BottomCenter)
                                            .padding(bottom = 3.dp)
                                            .padding(1.dp)
                                            .clip(CircleShape)
                                            .background(
                                                if (isSelected) {
                                                    MaterialTheme.colorScheme.onPrimary
                                                } else {
                                                    readableBoundary(
                                                        primary,
                                                        if (isToday) todayBackgroundOpaque else surface
                                                    )
                                                }
                                            )
                                            .padding(1.5.dp)
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

/** 按周切分，周一开头，空位补 null。 */
private fun buildWeeks(month: YearMonth): List<List<LocalDate?>> {
    val first = month.atDay(1)
    val shift = first.dayOfWeek.value - 1
    val start = first.minusDays(shift.toLong())
    val cells = mutableListOf<LocalDate?>()
    repeat(shift) { cells += null }
    for (day in 1..month.lengthOfMonth()) cells += month.atDay(day)
    while (cells.size % 7 != 0) cells += null
    return cells.chunked(7)
}
