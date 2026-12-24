package app.quipo.ui.stats

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyGridScope
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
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
import androidx.compose.foundation.BorderStroke
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.quipo.domain.formatMinuteOfDay
import app.quipo.domain.stats.AgeBucket
import app.quipo.domain.stats.FocusStats
import app.quipo.domain.stats.HabitStats
import app.quipo.domain.stats.QuadrantSlice
import app.quipo.domain.stats.StatsSnapshot
import app.quipo.domain.stats.TimetableStats
import app.quipo.domain.stats.formatMinutes
import app.quipo.domain.stats.formatRate
import app.quipo.ui.components.quadrantColors
import app.quipo.ui.components.CardTitle
import app.quipo.ui.components.SectionHeader
import app.quipo.ui.components.StatCard
import app.quipo.ui.theme.Space
import app.quipo.ui.theme.ensureContrast

/**
 * 统计页：只读。数据全部由 [StatsSnapshot] 一次算好，这里只负责画。
 * 统计是离线计算、不参与同步。
 */
@Composable
fun StatsScreen(
    stats: StatsSnapshot,
    onBack: () -> Unit,
    onOpenToday: () -> Unit,
    onOpenQuadrant: () -> Unit,
    onOpenPomodoro: () -> Unit,
    onOpenHabits: () -> Unit,
    onOpenTimetable: () -> Unit,
    modifier: Modifier = Modifier
) {
    Column(modifier.fillMaxSize()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = Space.s, end = Space.pageGutter, top = Space.pageTop),
            verticalAlignment = Alignment.CenterVertically
        ) {
            IconButton(onClick = onBack) {
                Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "返回")
            }
            Column {
                Text(
                    text = "统计",
                    style = MaterialTheme.typography.headlineMedium,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.onBackground
                )
                Text(
                    text = "只读 · 本地计算",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }

        // 平板/横屏两列，手机一列
        BoxWithConstraints(Modifier.fillMaxSize()) {
            val columns = if (maxWidth >= 700.dp) 2 else 1
            LazyVerticalGrid(
                columns = GridCells.Fixed(columns),
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(
                    start = Space.pageGutter,
                    end = Space.pageGutter,
                    top = Space.s,
                    bottom = Space.listBottom
                ),
                horizontalArrangement = Arrangement.spacedBy(Space.s),
                verticalArrangement = Arrangement.spacedBy(Space.s)
            ) {
                fullWidthItem { TodayCard(stats, onOpenToday) }
                fullWidthItem { SectionHeader("趋势") }
                item { TrendCard(stats) }
                item { HeatmapCard(stats) }
                fullWidthItem { SectionHeader("结构") }
                item { QuadrantCard(stats, onOpenQuadrant) }
                item { ListTopCard(stats) }
                item { DebtCard(stats, onOpenToday) }
                fullWidthItem { SectionHeader("投入与坚持") }
                item { FocusCard(stats.focus, onOpenPomodoro) }
                stats.habits?.let { habits ->
                    item { HabitCard(habits, onOpenHabits) }
                }
                stats.timetable?.let { timetable ->
                    item { TimetableCard(timetable, onOpenTimetable) }
                }
            }
        }
    }
}

/** 一列时和普通 item 一样，两列时占满整行。 */
private fun LazyGridScope.fullWidthItem(content: @Composable () -> Unit) {
    item(span = { GridItemSpan(maxLineSpan) }) { content() }
}

// ---------------- M0：今天 ----------------

@Composable
private fun TodayCard(stats: StatsSnapshot, onOpenToday: () -> Unit) {
    val today = stats.today
    StatCard(onClick = onOpenToday) {
        CardTitle("今天")
        Spacer(Modifier.height(Space.xs))
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Metric(
                label = "完成率",
                value = formatRate(today.rate),
                sub = if (today.due == 0) "今天没有到期" else "${today.done}/${today.due} 项到期",
                modifier = Modifier.weight(1f),
                highlight = today.rate != null && today.rate!! >= 1f
            )
            MetricDivider()
            Metric(
                label = "专注",
                value = "${today.focusMinutes} 分",
                sub = "${today.focusSessions} 个番茄",
                modifier = Modifier.weight(1f)
            )
            MetricDivider()
            Metric(
                label = "逾期",
                value = "${stats.overdue.count} 项",
                sub = if (stats.overdue.count == 0) "保持住" else "最久 ${stats.overdue.oldestDays} 天",
                modifier = Modifier.weight(1f),
                danger = stats.overdue.count > 0
            )
        }
        if (today.doneWithoutDue > 0) {
            Spacer(Modifier.height(Space.xs))
            Text(
                text = "另外完成 ${today.doneWithoutDue} 项（没有排在今天，不计入完成率）",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        Spacer(Modifier.height(Space.xs))
        // Desktop M0：当前范围摘要（任务行口径，每任务一次）。
        Text(
            text = "全部范围 ${stats.range.total} 项 · 已完成 ${stats.range.done} · " +
                "待办 ${stats.range.pending} · 完成占比 ${stats.range.donePercent}%",
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        // Desktop M1：较昨日对比（同一 occurrence/任务行口径）。
        // 与 Desktop 一致：整数完成率的百分点差（不是完成项数差）。
        val todayPercent = today.percent
        val yesterdayPercent = stats.yesterday.percent
        val delta = if (todayPercent != null && yesterdayPercent != null) {
            todayPercent - yesterdayPercent
        } else {
            null
        }
        Text(
            text = when {
                delta == null -> "较昨日：昨日 ${stats.yesterday.done}/${stats.yesterday.due}"
                delta > 0 -> "较昨日 +$delta%（昨日 ${stats.yesterday.done}/${stats.yesterday.due}）"
                delta < 0 -> "较昨日 $delta%（昨日 ${stats.yesterday.done}/${stats.yesterday.due}）"
                else -> "与昨日持平（${stats.yesterday.done}/${stats.yesterday.due}）"
            },
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}

@Composable
private fun Metric(
    label: String,
    value: String,
    sub: String,
    modifier: Modifier = Modifier,
    highlight: Boolean = false,
    danger: Boolean = false
) {
    val valueColor = when {
        danger -> MaterialTheme.colorScheme.error
        highlight -> MaterialTheme.colorScheme.primary
        else -> MaterialTheme.colorScheme.onSurface
    }
    Column(modifier, horizontalAlignment = Alignment.CenterHorizontally) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Spacer(Modifier.height(2.dp))
        Text(
            text = value,
            style = MaterialTheme.typography.headlineSmall,
            fontWeight = FontWeight.SemiBold,
            color = valueColor,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
        Spacer(Modifier.height(2.dp))
        Text(
            text = sub,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}

@Composable
private fun MetricDivider() {
    Box(
        Modifier
            .width(1.dp)
            .height(38.dp)
            .background(MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
    )
}

// ---------------- M1：近 7 天趋势 ----------------

@Composable
private fun TrendCard(stats: StatsSnapshot) {
    val week = stats.week
    val maxValue = week.maxOfOrNull { maxOf(it.due, it.done) }?.coerceAtLeast(1) ?: 1
    val totalDone = week.sumOf { it.done }
    val totalCreated = week.sumOf { it.created }
    val totalDue = week.sumOf { it.due }
    val net = totalCreated - totalDone
    val averageDone = totalDone / 7.0
    val bestDay = week.maxByOrNull { it.done }

    StatCard {
        CardTitle("近 7 天", "到期 $totalDue · 完成 $totalDone · 日均 ${"%.1f".format(averageDone)}")
        Spacer(Modifier.height(Space.s))
        Row(
            Modifier
                .fillMaxWidth()
                .height(84.dp),
            verticalAlignment = Alignment.Bottom
        ) {
            week.forEachIndexed { index, point ->
                Column(
                    modifier = Modifier.weight(1f),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Bottom
                ) {
                    Box(
                        Modifier
                            .width(18.dp)
                            .height(58.dp),
                        contentAlignment = Alignment.BottomCenter
                    ) {
                        // 底柱 = 当天到期数（轨道色）
                        Box(
                            Modifier
                                .fillMaxWidth(0.72f)
                                .fillMaxHeight(point.due.toFloat() / maxValue)
                                .clip(RoundedCornerShape(topStart = 3.dp, topEnd = 3.dp))
                                .background(MaterialTheme.colorScheme.surfaceContainerHighest)
                        )
                        // 前柱 = 当天完成数（主色）
                        Box(
                            Modifier
                                .fillMaxWidth(0.36f)
                                .fillMaxHeight(point.done.toFloat() / maxValue)
                                .clip(RoundedCornerShape(topStart = 3.dp, topEnd = 3.dp))
                                .background(MaterialTheme.colorScheme.primary)
                        )
                    }
                    Spacer(Modifier.height(4.dp))
                    Text(
                        text = point.weekdayLabel.removePrefix("周"),
                        style = MaterialTheme.typography.labelSmall,
                        color = if (index == week.lastIndex) ensureContrast(
                            MaterialTheme.colorScheme.primary,
                            MaterialTheme.colorScheme.surface
                        )
                        else MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }
        Spacer(Modifier.height(Space.xs))
        Row(verticalAlignment = Alignment.CenterVertically) {
            Legend(MaterialTheme.colorScheme.surfaceContainerHighest, "到期")
            Spacer(Modifier.width(Space.m))
            Legend(MaterialTheme.colorScheme.primary, "完成")
            Spacer(Modifier.weight(1f))
            Text(
                text = when {
                    net > 0 -> "这 7 天新增 $totalCreated 项，进账比完成多 $net"
                    else -> "这 7 天新增 $totalCreated 项"
                },
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        if (bestDay != null && bestDay.done > 0) {
            Spacer(Modifier.height(2.dp))
            Text(
                text = "最佳日：${bestDay.weekdayLabel}（完成 ${bestDay.done} 项）",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

@Composable
private fun Legend(color: Color, text: String) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Box(
            Modifier
                .size(8.dp)
                .clip(CircleShape)
                .background(color)
        )
        Spacer(Modifier.width(4.dp))
        Text(
            text = text,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}

// ---------------- 时段热力 ----------------

@Composable
private fun HeatmapCard(stats: StatsSnapshot) {
    val labels = listOf("周一", "周二", "周三", "周四", "周五", "周六", "周日")
    StatCard {
        CardTitle("时段热力", "近 4 周 · 按完成时间")
        Spacer(Modifier.height(Space.s))
        if (stats.heatmapMax == 0) {
            Text(
                text = "最近 4 周还没有完成记录",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            return@StatCard
        }
        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
            labels.forEachIndexed { row, label ->
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = label.removePrefix("周"),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.width(16.dp)
                    )
                    Spacer(Modifier.width(6.dp))
                    Row(
                        Modifier.weight(1f),
                        horizontalArrangement = Arrangement.spacedBy(2.dp)
                    ) {
                        (0..23).forEach { hour ->
                            val value = stats.heatmap[row][hour]
                            val ratio = value.toFloat() / stats.heatmapMax
                            Box(
                                Modifier
                                    .weight(1f)
                                    .height(7.dp)
                                    .clip(RoundedCornerShape(2.dp))
                                    .background(
                                        if (value == 0) {
                                            MaterialTheme.colorScheme.surfaceContainerHighest
                                        } else {
                                            MaterialTheme.colorScheme.primary.copy(alpha = 0.25f + 0.75f * ratio)
                                        }
                                    )
                            )
                        }
                    }
                }
            }
            Spacer(Modifier.height(2.dp))
            // 只在 0 / 6 / 12 / 18 点下面标一下，位置对上 24 列网格
            Row(Modifier.fillMaxWidth()) {
                Spacer(Modifier.width(22.dp))
                Row(Modifier.weight(1f), horizontalArrangement = Arrangement.SpaceBetween) {
                    listOf("0", "6", "12", "18", "24").forEach { label ->
                        Text(
                            text = label,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }
        }
    }
}

// ---------------- 四象限 ----------------

@Composable
private fun QuadrantCard(stats: StatsSnapshot, onOpenQuadrant: () -> Unit) {
    val slices = stats.quadrants
    val total = slices.sumOf { it.count }
    StatCard(onClick = onOpenQuadrant) {
        CardTitle("四象限", "未完成 $total 项")
        if (total == 0) {
            Spacer(Modifier.height(Space.xs))
            Text(
                "暂无未完成日程",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        Spacer(Modifier.height(Space.s))
        Row(
            Modifier
                .fillMaxWidth()
                .height(8.dp)
                .clip(RoundedCornerShape(4.dp))
                .background(MaterialTheme.colorScheme.surfaceContainerHighest)
        ) {
            slices.forEach { slice ->
                if (slice.count > 0) {
                    Box(
                        Modifier
                            .weight(slice.count.toFloat())
                            .fillMaxHeight()
                            .background(quadrantColors(slice.quadrant).accent)
                    )
                }
            }
        }
        Spacer(Modifier.height(Space.s))
        slices.chunked(2).forEach { rowSlices ->
            Row(Modifier.fillMaxWidth()) {
                rowSlices.forEach { slice ->
                    QuadrantRow(slice, Modifier.weight(1f))
                }
                if (rowSlices.size == 1) Spacer(Modifier.weight(1f))
            }
        }
    }
}

@Composable
private fun QuadrantRow(slice: QuadrantSlice, modifier: Modifier = Modifier) {
    Row(modifier.padding(vertical = 3.dp), verticalAlignment = Alignment.CenterVertically) {
        Box(
            Modifier
                .size(6.dp)
                .clip(CircleShape)
                .background(quadrantColors(slice.quadrant).accent)
        )
        Spacer(Modifier.width(6.dp))
        Text(
            text = slice.quadrant.title,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f, fill = false)
        )
        Spacer(Modifier.width(4.dp))
        Text(
            text = "${slice.count}",
            style = MaterialTheme.typography.labelMedium,
            fontWeight = FontWeight.SemiBold,
            color = MaterialTheme.colorScheme.onSurface
        )
        Spacer(Modifier.width(3.dp))
        Text(
            text = "${slice.percent}%",
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}

// ---------------- 欠账 ----------------

/** 清单占比 Top3（未完成）：Desktop 已有、Android 之前只算不显示。 */
@Composable
private fun ListTopCard(stats: StatsSnapshot) {
    StatCard {
        CardTitle("清单占比", "未完成 Top3")
        Spacer(Modifier.height(Space.s))
        if (stats.listTop.isEmpty()) {
            Text(
                "还没有未完成的日程",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        } else {
            val total = stats.range.pending.coerceAtLeast(1)
            stats.listTop.forEach { slice ->
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        slice.name,
                        style = MaterialTheme.typography.labelMedium,
                        modifier = Modifier.weight(1f),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        "${slice.count} · ${slice.count * 100 / total}%",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Spacer(Modifier.height(Space.xxs))
            }
            val topCount = stats.listTop.sumOf { it.count }
            val other = stats.range.pending - topCount
            if (other > 0) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        "其他",
                        style = MaterialTheme.typography.labelMedium,
                        modifier = Modifier.weight(1f)
                    )
                    Text(
                        "$other · ${other * 100 / stats.range.pending.coerceAtLeast(1)}%",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }
    }
}

@Composable
private fun DebtCard(stats: StatsSnapshot, onOpenToday: () -> Unit) {
    StatCard(onClick = onOpenToday) {
        CardTitle("欠账", if (stats.overdue.count > 0) "点开看逾期" else null)
        Spacer(Modifier.height(Space.s))
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(
                Modifier
                    .size(6.dp)
                    .clip(CircleShape)
                    .background(
                        if (stats.overdue.count > 0) MaterialTheme.colorScheme.error
                        else MaterialTheme.colorScheme.primary
                    )
            )
            Spacer(Modifier.width(6.dp))
            Text(
                text = if (stats.overdue.count > 0) {
                    "${stats.overdue.count} 项逾期 · 最久 ${stats.overdue.oldestDays} 天"
                } else {
                    "没有逾期 · 保持住"
                },
                style = MaterialTheme.typography.labelMedium,
                color = if (stats.overdue.count > 0) MaterialTheme.colorScheme.error
                else MaterialTheme.colorScheme.onSurface
            )
            Spacer(Modifier.weight(1f))
            if (stats.overdue.count > 0) {
                Text(
                    text = "本周清掉 ${stats.overdue.clearedThisWeek} 项",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
        if (stats.overdue.count > 0) {
            Spacer(Modifier.height(2.dp))
            Text(
                text = "涉及 ${stats.overdue.taskCount} 个任务 · 重复积压 ${stats.overdue.backlog} 次",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        if (stats.overdue.byList.isNotEmpty()) {
            Spacer(Modifier.height(4.dp))
            Text(
                text = "最集中：" + stats.overdue.byList.joinToString("、") { "${it.name} ${it.count}" },
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }

        Spacer(Modifier.height(Space.m))
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f))
        Spacer(Modifier.height(Space.m))

        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = "欠着最久的已经 ${stats.oldestUnfinishedDays} 天",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        Spacer(Modifier.height(Space.s))
        AgeBars(stats.ages)

        Spacer(Modifier.height(Space.m))
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = "准时完成率",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Spacer(Modifier.weight(1f))
            Text(
                text = if (stats.onTime.total == 0) {
                    "—"
                } else {
                    "${formatRate(stats.onTime.rate)}（${stats.onTime.onTime}/${stats.onTime.total}）"
                },
                style = MaterialTheme.typography.labelMedium,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onSurface
            )
            Text(
                text = " 近 30 天",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

@Composable
private fun AgeBars(buckets: List<AgeBucket>) {
    val max = buckets.maxOfOrNull { it.count }?.coerceAtLeast(1) ?: 1
    Column(verticalArrangement = Arrangement.spacedBy(Space.xxs)) {
        buckets.forEach { bucket ->
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = bucket.label,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.width(64.dp)
                )
                Box(
                    Modifier
                        .weight(1f)
                        .height(8.dp)
                        .clip(RoundedCornerShape(4.dp))
                        .background(MaterialTheme.colorScheme.surfaceContainerHighest)
                ) {
                    Box(
                        Modifier
                            .fillMaxWidth(bucket.count.toFloat() / max)
                            .fillMaxHeight()
                            .clip(RoundedCornerShape(4.dp))
                            .background(
                                if (bucket.label == "超过 30 天") MaterialTheme.colorScheme.error.copy(alpha = 0.75f)
                                else MaterialTheme.colorScheme.primary.copy(alpha = 0.65f)
                            )
                    )
                }
                Spacer(Modifier.width(Space.s))
                Text(
                    text = "${bucket.count}",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.width(18.dp)
                )
            }
        }
    }
}

// ---------------- 专注 ----------------

@Composable
private fun FocusCard(focus: FocusStats, onOpenPomodoro: () -> Unit) {
    val maxCount = focus.last7.maxOrNull()?.coerceAtLeast(1) ?: 1
    StatCard(onClick = onOpenPomodoro) {
        CardTitle("专注", "本周 ${formatMinutes(focus.weekMinutes)}")
        Spacer(Modifier.height(Space.s))
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Metric(
                label = "今天",
                value = "${focus.todaySessions} 个",
                sub = formatMinutes(focus.todayMinutes),
                modifier = Modifier.weight(1f)
            )
            MetricDivider()
            Metric(
                label = "本周",
                value = "${focus.weekSessions} 个",
                sub = formatMinutes(focus.weekMinutes),
                modifier = Modifier.weight(1f)
            )
        }
        Spacer(Modifier.height(Space.s))
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.Bottom) {
            Text(
                text = "近 7 天",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(bottom = 1.dp)
            )
            Spacer(Modifier.width(Space.s))
            Row(
                Modifier.weight(1f),
                horizontalArrangement = Arrangement.spacedBy(4.dp),
                verticalAlignment = Alignment.Bottom
            ) {
                focus.last7.forEachIndexed { index, count ->
                    Box(
                        Modifier
                            .weight(1f)
                            .height(22.dp),
                        contentAlignment = Alignment.BottomCenter
                    ) {
                        Box(
                            Modifier
                                .fillMaxWidth()
                                .fillMaxHeight(count.toFloat() / maxCount)
                                .clip(RoundedCornerShape(topStart = 2.dp, topEnd = 2.dp))
                                .background(
                                    if (index == focus.last7.lastIndex) MaterialTheme.colorScheme.primary
                                    else MaterialTheme.colorScheme.primary.copy(alpha = 0.35f)
                                )
                        )
                    }
                }
            }
        }
        if (focus.topTasks.isNotEmpty()) {
            Spacer(Modifier.height(Space.s))
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f))
            Spacer(Modifier.height(Space.xs))
            focus.topTasks.forEach { task ->
                Row(Modifier.fillMaxWidth().padding(vertical = 3.dp)) {
                    Text(
                        text = task.title,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f)
                    )
                    Text(
                        text = "${task.minutes} 分钟",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                }
            }
        }
    }
}

// ---------------- 习惯 ----------------

@Composable
private fun HabitCard(habits: HabitStats, onOpenHabits: () -> Unit) {
    StatCard(onClick = onOpenHabits) {
        CardTitle("连续打卡", "本周 ${habits.weekDone}/${habits.weekDue}")
        Spacer(Modifier.height(Space.s))
        Row(verticalAlignment = Alignment.Bottom) {
            Text(
                text = "${habits.currentStreak}",
                style = MaterialTheme.typography.headlineMedium,
                fontWeight = FontWeight.SemiBold,
                // 主色在浅色/亮色主题下可能不足 3:1（大字号最低要求），按实际 surface 校正。
                color = ensureContrast(
                    MaterialTheme.colorScheme.primary,
                    MaterialTheme.colorScheme.surface,
                    minRatio = 3f
                )
            )
            Text(
                text = " 天连续 · 最长 ${habits.longestStreak} 天",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(bottom = 4.dp)
            )
            Spacer(Modifier.weight(1f))
            Row(horizontalArrangement = Arrangement.spacedBy(3.dp)) {
                habits.last7.forEachIndexed { index, count ->
                    Box(
                        Modifier
                            .size(8.dp)
                            .clip(RoundedCornerShape(2.dp))
                            .background(
                                if (count > 0) MaterialTheme.colorScheme.primary
                                else MaterialTheme.colorScheme.surfaceContainerHighest
                            )
                    )
                }
            }
        }
        if (habits.todayDue > 0) {
            Spacer(Modifier.height(Space.xs))
            Text(
                text = if (habits.todayDone >= habits.todayDue) "今天的习惯都完成了"
                else "今天习惯 ${habits.todayDone}/${habits.todayDue}",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        if (habits.worst.isNotEmpty()) {
            Spacer(Modifier.height(Space.s))
            habits.worst.forEach { rate ->
                Row(Modifier.fillMaxWidth().padding(vertical = 2.dp)) {
                    Text(
                        text = rate.name,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f)
                    )
                    Text(
                        text = "${rate.done}/${rate.due}",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                }
            }
        }
    }
}

// ---------------- 课表 ----------------

@Composable
private fun TimetableCard(timetable: TimetableStats, onOpenTimetable: () -> Unit) {
    StatCard(onClick = onOpenTimetable) {
        CardTitle("课表负荷", "本周 ${timetable.weekSessions} 节")
        Spacer(Modifier.height(Space.s))
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Metric(
                label = "总时长",
                value = if (timetable.weekMinutes >= 60) {
                    "${timetable.weekMinutes / 60} 小时"
                } else {
                    "${timetable.weekMinutes} 分钟"
                },
                sub = if (timetable.weekMinutes >= 60) {
                    "共 ${timetable.weekMinutes} 分钟"
                } else {
                    "本周课表"
                },
                modifier = Modifier.weight(1f)
            )
            MetricDivider()
            Metric(
                label = "最忙",
                value = timetable.busiestDay ?: "—",
                sub = if (timetable.busiestDayCount > 0) "${timetable.busiestDayCount} 节课" else "这周没课",
                modifier = Modifier.weight(1f)
            )
            MetricDivider()
            Metric(
                label = "最早一节",
                value = timetable.earliestMinute?.let { formatMinuteOfDay(it) } ?: "—",
                sub = "开始时间",
                modifier = Modifier.weight(1f)
            )
        }
    }
}
