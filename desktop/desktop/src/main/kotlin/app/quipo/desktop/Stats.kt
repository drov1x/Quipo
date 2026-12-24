package app.quipo.desktop

import androidx.compose.foundation.ScrollbarStyle
import androidx.compose.foundation.VerticalScrollbar
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.rememberScrollbarAdapter
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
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
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import app.quipo.core.Merger
import app.quipo.core.Store
import app.quipo.core.HabitStats
import app.quipo.core.computeHabitStats
import app.quipo.core.TimetableLoad
import app.quipo.core.formatMinute
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import kotlin.math.roundToInt

/**
 * 右栏统计（设计见 docs/stats-design.md）。
 *
 * 全部数据从内存里的 tasks / sessions 算，按 tasks、scope 记忆化，重组时不重复扫描。
 * 口径：
 *  - “今天”= 本地日期；到期日取 dueAt，完成日取 doneAt（缺失时用 dueAt 回填）
 *  - 有 occurrence 历史或 repeatMode != NONE 的任务按 occurrence 口径（见 TaskRepeatStats.kt），
 *    普通任务保持任务行口径；四象限 / 清单占比仍按任务行、每任务一次
 *  - M0–M3、M5 跟随左栏范围；M4 逾期、M6 番茄是全局指标
 */
@Composable
fun StatsSection(
    tasks: List<Merger.Entity>,
    lists: List<Merger.Entity>,
    scope: Scope,
    myDayMarks: MyDayMarks,
    contributions: List<app.quipo.core.PomodoroContribution>,
    onScope: (Scope) -> Unit,
    onOpenPomodoro: () -> Unit,
    onOpenQuadrant: () -> Unit = {},
    onOpenTimetable: (() -> Unit)? = null,
    base: Color,
    occurrences: List<Merger.Entity> = emptyList(),
    today: LocalDate = LocalDate.now(),
    habits: List<Merger.Entity> = emptyList(),
    habitLogs: List<Merger.Entity> = emptyList(),
    timetableLoad: TimetableLoad? = null
) {
    // M0 跟随左栏当前选择；M1/M2/M3/M5 跟随“清单”维度（智能列表仍是全部），
    // 避免选中「我的一天」时趋势/象限只剩今天几条。
    val scopeTasks = remember(tasks, scope, myDayMarks, today) {
        filterByScope(tasks, scope, myDayMarks, today)
    }
    val statsTasks = remember(tasks, scope) {
        if (scope is Scope.ListScope) tasks.filter { it.data["listUuid"] == scope.id } else tasks
    }
    val pending = remember(statsTasks) { statsTasks.filter { !isDone(it) } }
    val todayData = remember(statsTasks, occurrences, today) { todayStat(statsTasks, today, occurrences) }
    val trendData = remember(statsTasks, occurrences, today) { trend(statsTasks, today, occurrences) }
    // 四象限分布与看板同口径：全部未完成任务行，不跟随左栏清单/范围（其余统计指标保持原范围行为）。
    val allPending = remember(tasks) { tasks.filter { !isDone(it) } }
    val quadrantData = remember(allPending) { quadrantCounts(allPending) }
    val overdueData = remember(tasks, occurrences, today) { overdueStat(tasks, today, occurrences) }
    val sharesData = remember(pending, lists) { listShares(pending, lists) }
    val pomoData = remember(contributions, today) { pomodoroStat(contributions, today) }
    val insightsData = remember(statsTasks, occurrences, today) { agendaInsights(statsTasks, today, occurrences) }
    val habitData = remember(habits, habitLogs, today) { computeHabitStats(habits, habitLogs, today) }

    val scroll = rememberScrollState()
    Box(Modifier.fillMaxHeight()) {
        Column(
            Modifier.fillMaxHeight().verticalScroll(scroll)
                .padding(start = 14.dp, end = 20.dp, top = 14.dp, bottom = 14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text("统计", style = AppType.section, color = Ink.ink)
                Spacer(Modifier.weight(1f))
                Text("只读 · 本地计算", style = AppType.micro, color = Ink.muted)
            }
            ScopeHero(scope, lists, scopeTasks, base)
            TodayCard(todayData, pomoData, overdueData)
            StatsGroupLabel("趋势")
            TrendCard(trendData, today)
            HeatmapCard(insightsData)
            StatsGroupLabel("结构")
            QuadrantCard(quadrantData, onOpenQuadrant)
            ListShareCard(sharesData) { onScope(Scope.ListScope(it)) }
            DebtCard(overdueData, insightsData) { onScope(Scope.MyDay) }
            StatsGroupLabel("投入与坚持")
            PomodoroCard(pomoData, tasks, onOpenPomodoro)
            // 无习惯/课表数据时整卡不渲染（同 Android），不显示 0 值空卡。
            if (habits.isNotEmpty()) HabitStatsCard(habitData)
            if (timetableLoad != null) {
                TimetableLoadCard(timetableLoad, onOpenTimetable ?: TimetableOpenRequest.handler)
            }
            Spacer(Modifier.height(2.dp))
        }
        // 底部渐隐提示「下面还有卡片」，滚动到底后自动消失
        if (scroll.canScrollForward) {
            Box(
                Modifier.align(Alignment.BottomCenter).fillMaxWidth().height(26.dp)
                    .background(Brush.verticalGradient(listOf(Color.Transparent, Ink.surface)))
            )
        }
        VerticalScrollbar(
            adapter = rememberScrollbarAdapter(scroll),
            style = ScrollbarStyle(
                minimalHeight = 28.dp,
                thickness = 5.dp,
                shape = RoundedCornerShape(3.dp),
                hoverDurationMillis = 160,
                unhoverColor = Ink.faint.copy(alpha = 0.45f),
                hoverColor = Ink.muted.copy(alpha = 0.9f)
            ),
            modifier = Modifier.align(Alignment.CenterEnd).fillMaxHeight()
                .padding(vertical = 10.dp)
        )
    }
}

@Composable
private fun StatsGroupLabel(text: String) {
    Text(
        text,
        style = AppType.label.copy(fontWeight = FontWeight.SemiBold),
        color = Ink.muted,
        modifier = Modifier.padding(top = 4.dp)
    )
}

// ---------------- 范围渐变头（K30/K34 A：恢复 Windows 自己的紧凑 ScopeHero） ----------------

internal data class ScopeHeroSummary(
    val total: Int,
    val done: Int,
    val remaining: Int,
    val ratio: Float,
    val percent: Int,
    val progressLabel: String
)

/** 纯逻辑：总数/完成数做防御夹取，保证进度条与文案一致。 */
internal fun scopeHeroSummary(total: Int, done: Int): ScopeHeroSummary {
    val safeTotal = total.coerceAtLeast(0)
    val safeDone = done.coerceIn(0, safeTotal)
    val remaining = safeTotal - safeDone
    val ratio = if (safeTotal == 0) 0f else safeDone.toFloat() / safeTotal
    val percent = (ratio * 100).roundToInt()
    val label = when {
        safeTotal == 0 -> "还没有日程"
        remaining == 0 -> "全部完成 · 100%"
        else -> "已完成 $safeDone/$safeTotal · $percent%"
    }
    return ScopeHeroSummary(safeTotal, safeDone, remaining, ratio, percent, label)
}

internal fun scopeHeroDescription(name: String, summary: ScopeHeroSummary): String =
    if (summary.total == 0) {
        "$name：还没有日程"
    } else {
        "$name：共 ${summary.total} 项，已完成 ${summary.done} 项，待办 ${summary.remaining} 项"
    }

internal fun scopeHeroName(scope: Scope, lists: List<Merger.Entity>): String = when (scope) {
    Scope.MyDay -> "我的一天"
    Scope.Inbox -> "收件箱"
    Scope.All -> "全部日程"
    Scope.Pending -> "未完成"
    Scope.Done -> "已完成"
    Scope.Past7 -> "过去七天"
    Scope.Next7 -> "未来七天"
    is Scope.ListScope ->
        lists.firstOrNull { it.id == scope.id }?.data?.get("name")?.toString() ?: "清单"
}

@Composable
private fun ScopeHero(
    scope: Scope,
    lists: List<Merger.Entity>,
    scopeTasks: List<Merger.Entity>,
    base: Color
) {
    val summary = scopeHeroSummary(
        total = scopeTasks.size,
        done = scopeTasks.count { isDone(it) }
    )
    val name = scopeHeroName(scope, lists)
    val colorIndex = when (scope) {
        is Scope.ListScope ->
            (lists.firstOrNull { it.id == scope.id }?.data?.get("color") as? Number)?.toInt() ?: 0
        else -> colorIndex(base)
    }
    val gradient = Palette.gradientStops(colorIndex)
    val description = scopeHeroDescription(name, summary)

    Column(
        Modifier.fillMaxWidth()
            .heightIn(min = 88.dp)
            .clip(RoundedCornerShape(20.dp))
            .background(Brush.linearGradient(gradient))
            .clearAndSetSemantics {
                contentDescription = description
                progressBarRangeInfo = ProgressBarRangeInfo(summary.ratio, 0f..1f)
            }
            .padding(horizontal = 16.dp, vertical = 12.dp)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                name,
                style = AppType.meta,
                color = Color.White.copy(alpha = 0.86f),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f)
            )
            Spacer(Modifier.width(8.dp))
            Text(
                "${summary.remaining} 项待办",
                style = AppType.number.copy(fontFeatureSettings = "tnum"),
                color = Color.White,
                maxLines = 1
            )
        }
        Spacer(Modifier.height(9.dp))
        Box(
            Modifier.fillMaxWidth().height(4.dp).clip(RoundedCornerShape(2.dp))
                .background(Color.White.copy(alpha = 0.25f))
                .clearAndSetSemantics {}
        ) {
            if (summary.ratio > 0f) {
                Box(
                    Modifier.fillMaxHeight().fillMaxWidth(summary.ratio)
                        .clip(RoundedCornerShape(2.dp))
                        .background(Color.White)
                )
            }
        }
        Spacer(Modifier.height(7.dp))
        Text(
            summary.progressLabel,
            style = AppType.micro,
            color = Color.White.copy(alpha = 0.86f)
        )
    }
}

// ---------------- M0 今天（对齐 Android TodayCard） ----------------

@Composable
private fun TodayCard(
    stat: TodayStat,
    pomo: PomodoroStat,
    overdue: OverdueStat
) {
    // 较昨日 = 今日完成率 − 昨日完成率（百分点）；任一天无到期任务时不显示。
    val delta = if (stat.rate != null && stat.yesterdayRate != null) stat.rate - stat.yesterdayRate else null
    StatCard(title = "今天", height = null) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            MetricColumn(
                label = "完成率",
                value = stat.rate?.let { "$it%" } ?: "—",
                sub = if (stat.due == 0) "今天没有到期" else "${stat.done}/${stat.due} 项到期",
                modifier = Modifier.weight(1f),
                highlight = stat.rate != null && stat.rate >= 100
            )
            MetricDivider()
            MetricColumn(
                label = "专注",
                value = "${pomo.todayMinutes} 分",
                sub = "${pomo.todayCount} 个番茄",
                modifier = Modifier.weight(1f)
            )
            MetricDivider()
            MetricColumn(
                label = "逾期",
                value = "${overdue.count} 项",
                sub = if (overdue.count == 0) "保持住" else "最久 ${overdue.oldestDays} 天",
                modifier = Modifier.weight(1f),
                danger = overdue.count > 0
            )
        }
        if (stat.extraDone > 0) {
            Spacer(Modifier.height(4.dp))
            Text(
                "另外完成 ${stat.extraDone} 项（没有排在今天，不计入完成率）",
                style = AppType.micro,
                color = Ink.muted
            )
        }
        if (delta != null) {
            Text(
                when {
                    delta > 0 -> "较昨日 +$delta%（昨日 ${stat.yesterdayDone}/${stat.yesterdayDue}）"
                    delta < 0 -> "较昨日 $delta%（昨日 ${stat.yesterdayDone}/${stat.yesterdayDue}）"
                    else -> "与昨日持平（${stat.yesterdayDone}/${stat.yesterdayDue}）"
                },
                style = AppType.micro,
                color = if (delta > 0) MaterialTheme.colorScheme.primary else Ink.muted
            )
        } else {
            // 昨日无到期任务时也给出兜底行，不只留空白（Android 同）。
            Text(
                "较昨日：昨日 ${stat.yesterdayDone}/${stat.yesterdayDue}",
                style = AppType.micro,
                color = Ink.muted
            )
        }
    }
}

@Composable
private fun MetricColumn(
    label: String,
    value: String,
    sub: String,
    modifier: Modifier = Modifier,
    highlight: Boolean = false,
    danger: Boolean = false
) {
    val valueColor = when {
        danger -> Ink.dangerText
        highlight -> MaterialTheme.colorScheme.primary
        else -> Ink.ink
    }
    Column(modifier, horizontalAlignment = Alignment.CenterHorizontally) {
        Text(label, style = AppType.micro, color = Ink.muted)
        Spacer(Modifier.height(1.dp))
        Text(
            value,
            style = AppType.section.copy(fontWeight = FontWeight.SemiBold, fontFeatureSettings = "tnum"),
            color = valueColor,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
        Spacer(Modifier.height(1.dp))
        Text(
            sub,
            style = AppType.micro,
            color = Ink.muted,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}

@Composable
private fun MetricDivider() {
    Box(
        Modifier.width(1.dp).height(34.dp)
            .background(Ink.outline.copy(alpha = 0.5f))
    )
}

// ---------------- M2 近 7 天趋势 ----------------

@Composable
private fun TrendCard(trend: List<DayTrend>, today: LocalDate) {
    val totalDone = trend.sumOf { it.done }
    val totalDue = trend.sumOf { it.due }
    val totalCreated = trend.sumOf { it.created }
    val net = totalCreated - totalDone
    // 最佳日 = 完成数最高的一天；并列取最早一天（见 bestTrendDay）。
    val best = bestTrendDay(trend)
    val max = (trend.maxOfOrNull { maxOf(it.due, it.done) } ?: 0).coerceAtLeast(1)
    val primary = MaterialTheme.colorScheme.primary
    StatCard(
        title = "近 7 天",
        height = null,
        trailing = "到期 $totalDue · 完成 $totalDone · 日均 ${"%.1f".format(totalDone / 7.0)}",
        trailingColor = Ink.muted
    ) {
        // 卡高改为内容自适应后，柱区用固定高度，不能再用 weight（父级高度无界）。
        Row(Modifier.height(56.dp).fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            trend.forEach { item ->
                val isToday = item.day == today
                Column(
                    Modifier.weight(1f).fillMaxHeight(),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Box(
                        Modifier.weight(1f).width(15.dp),
                        contentAlignment = Alignment.BottomCenter
                    ) {
                        Box(
                            Modifier.fillMaxWidth()
                                .fillMaxHeight(item.due.toFloat() / max)
                                .clip(RoundedCornerShape(3.dp))
                                .background(Ink.outline.copy(alpha = 0.7f))
                        )
                        Box(
                            Modifier.fillMaxWidth()
                                .fillMaxHeight(item.done.toFloat() / max)
                                .clip(RoundedCornerShape(3.dp))
                                .background(if (isToday) primary else primary.copy(alpha = 0.72f))
                        )
                    }
                    Spacer(Modifier.height(4.dp))
                    Text(
                        dayLabel(item.day).removePrefix("周"),
                        style = AppType.micro,
                        color = if (isToday) primary else Ink.faint
                    )
                }
            }
        }
        Spacer(Modifier.height(4.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            LegendDot(Ink.outline.copy(alpha = 0.7f), "到期")
            Spacer(Modifier.width(10.dp))
            LegendDot(primary, "完成")
        }
        Spacer(Modifier.height(2.dp))
        Text(
            if (net > 0) "这 7 天新增 $totalCreated 项，进账比完成多 $net" else "这 7 天新增 $totalCreated 项",
            style = AppType.micro,
            color = Ink.muted
        )
        Spacer(Modifier.height(2.dp))
        Text(
            if (totalDone == 0 || best == null) "近 7 天还没有完成记录"
            else "最佳日：${dayLabel(best.day)}（完成 ${best.done} 项）",
            style = AppType.micro,
            color = Ink.muted
        )
    }
}

@Composable
private fun LegendDot(color: Color, text: String) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(7.dp).clip(RoundedCornerShape(2.dp)).background(color))
        Spacer(Modifier.width(4.dp))
        Text(text, style = AppType.micro, color = Ink.muted)
    }
}

// ---------------- M3 四象限 ----------------

internal fun quadrantCounts(pending: List<Merger.Entity>): IntArray {
    val counts = IntArray(4)
    pending.forEach { task ->
        val index = when {
            isImportant(task) && isUrgent(task) -> 0
            isImportant(task) -> 1
            isUrgent(task) -> 2
            else -> 3
        }
        counts[index]++
    }
    return counts
}

/** 四象限百分比：前三项四舍五入，末项取余凑 100（与 Android 一致）。 */
internal fun quadrantPercents(counts: IntArray): IntArray {
    val total = counts.sum()
    val out = IntArray(4)
    if (total <= 0) return out
    var used = 0
    for (i in 0..2) {
        out[i] = (counts[i] * 100f / total).roundToInt()
        used += out[i]
    }
    out[3] = (100 - used).coerceIn(0, 100)
    return out
}

@Composable
private fun QuadrantCard(counts: IntArray, onOpen: () -> Unit = {}) {
    val labels = QuadrantNames.all
    val colors = listOf(Ink.q1, Ink.q2, Ink.q3, Ink.q4)
    val total = counts.sum()
    val percents = quadrantPercents(counts)
    StatCard(
        title = "四象限",
        height = 112.dp,
        trailing = "未完成 $total 项",
        trailingColor = Ink.faint,
        onClick = onOpen
    ) {
        Box(
            Modifier.fillMaxWidth().height(6.dp).clip(RoundedCornerShape(3.dp))
                .background(Ink.outline.copy(alpha = 0.7f))
        ) {
            if (total > 0) {
                Row(Modifier.fillMaxSize()) {
                    counts.forEachIndexed { index, count ->
                        if (count > 0) {
                            Box(
                                Modifier.weight(count.toFloat()).fillMaxHeight()
                                    .background(colors[index])
                            )
                        }
                    }
                }
            }
        }
        Spacer(Modifier.height(9.dp))
        Column(verticalArrangement = Arrangement.spacedBy(7.dp)) {
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                QuadrantCellText(labels[0], colors[0], counts[0], percents[0], Modifier.weight(1f))
                QuadrantCellText(labels[1], colors[1], counts[1], percents[1], Modifier.weight(1f))
            }
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                QuadrantCellText(labels[2], colors[2], counts[2], percents[2], Modifier.weight(1f))
                QuadrantCellText(labels[3], colors[3], counts[3], percents[3], Modifier.weight(1f))
            }
        }
    }
}

@Composable
private fun QuadrantCellText(label: String, color: Color, count: Int, pct: Int, modifier: Modifier) {
    Row(modifier, verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(6.dp).clip(CircleShape).background(color))
        Spacer(Modifier.width(6.dp))
        Text(
            label,
            style = AppType.micro,
            color = Ink.muted,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f)
        )
        Text("$count", style = AppType.meta.copy(fontFeatureSettings = "tnum"), color = Ink.ink)
        Spacer(Modifier.width(4.dp))
        Text("$pct%", style = AppType.micro, color = Ink.muted, modifier = Modifier.width(30.dp))
    }
}

// ---------------- 时段热力（对齐 Android HeatmapCard） ----------------

@Composable
private fun HeatmapCard(data: AgendaInsights) {
    val weekdayLabels = listOf("周一", "周二", "周三", "周四", "周五", "周六", "周日")
    StatCard(
        title = "时段热力",
        height = 140.dp,
        trailing = "近 4 周 · 按完成时间",
        trailingColor = Ink.faint
    ) {
        if (data.heatmapMax == 0) {
            Text("最近 4 周还没有完成记录", style = AppType.meta, color = Ink.faint)
            return@StatCard
        }
        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
            weekdayLabels.forEachIndexed { row, label ->
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        label.removePrefix("周"),
                        style = AppType.micro,
                        color = Ink.faint,
                        modifier = Modifier.width(14.dp)
                    )
                    Spacer(Modifier.width(6.dp))
                    Row(Modifier.weight(1f), horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                        data.heatmap[row].forEach { count ->
                            val ratio = count.toFloat() / data.heatmapMax
                            Box(
                                Modifier.weight(1f).height(7.dp).clip(RoundedCornerShape(2.dp))
                                    .background(
                                        if (count == 0) Ink.outline.copy(alpha = 0.45f)
                                        else MaterialTheme.colorScheme.primary.copy(alpha = 0.25f + 0.75f * ratio)
                                    )
                            )
                        }
                    }
                }
            }
            Row(Modifier.fillMaxWidth()) {
                Spacer(Modifier.width(20.dp))
                Row(Modifier.weight(1f), horizontalArrangement = Arrangement.SpaceBetween) {
                    listOf("0", "6", "12", "18", "24").forEach {
                        Text(it, style = AppType.micro, color = Ink.faint)
                    }
                }
            }
        }
    }
}

// ---------------- 欠账（对齐 Android DebtCard） ----------------

@Composable
private fun DebtCard(overdue: OverdueStat, data: AgendaInsights, onClick: () -> Unit) {
    val has = overdue.count > 0
    val onTimeTotal = data.onTime + data.late
    StatCard(
        title = "欠账",
        height = null,
        trailing = if (has) "点开看逾期" else null,
        trailingColor = Ink.overdue,
        onClick = onClick
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(
                Modifier.size(6.dp).clip(RoundedCornerShape(2.dp))
                    .background(if (has) Ink.overdue else MaterialTheme.colorScheme.primary)
            )
            Spacer(Modifier.width(6.dp))
            Text(
                if (has) "${overdue.count} 项逾期 · 最久 ${overdue.oldestDays} 天" else "没有逾期 · 保持住",
                style = AppType.meta.copy(fontWeight = FontWeight.SemiBold),
                color = if (has) Ink.overdue else Ink.ink,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Spacer(Modifier.weight(1f))
            if (has) {
                Text("本周清掉 ${data.clearedThisWeek} 项", style = AppType.micro, color = Ink.faint)
            }
        }
        if (has) {
            Text(
                "涉及 ${overdue.taskCount} 个任务 · 重复积压 ${overdue.backlog} 次",
                style = AppType.micro,
                color = Ink.faint
            )
        }
        if (data.overdueByList.isNotEmpty()) {
            Text(
                "最集中：" + data.overdueByList.joinToString("、") { "${it.first} ${it.second}" },
                style = AppType.micro,
                color = Ink.faint,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
        Spacer(Modifier.height(8.dp))
        Box(Modifier.fillMaxWidth().height(1.dp).background(Ink.outline.copy(alpha = 0.5f)))
        Spacer(Modifier.height(8.dp))
        Text(
            "欠着最久的已经 ${data.oldestUnfinishedDays} 天",
            style = AppType.micro,
            color = Ink.faint
        )
        Spacer(Modifier.height(4.dp))
        AgeBars(data.ageBuckets)
        Spacer(Modifier.height(8.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("准时完成率", style = AppType.micro, color = Ink.faint)
            Spacer(Modifier.weight(1f))
            Text(
                if (onTimeTotal == 0) "—" else "${data.onTimeRate}%（${data.onTime}/$onTimeTotal）",
                style = AppType.meta.copy(fontWeight = FontWeight.SemiBold, fontFeatureSettings = "tnum"),
                color = Ink.ink
            )
            Text(" 近 30 天", style = AppType.micro, color = Ink.faint)
        }
    }
}

@Composable
private fun AgeBars(buckets: List<AgeBucket>) {
    val max = (buckets.maxOfOrNull { it.count } ?: 0).coerceAtLeast(1)
    Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
        buckets.forEach { bucket ->
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(
                    bucket.label,
                    style = AppType.micro,
                    color = Ink.faint,
                    modifier = Modifier.width(64.dp),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Box(
                    Modifier.weight(1f).height(8.dp).clip(RoundedCornerShape(4.dp))
                        .background(Ink.outline.copy(alpha = 0.45f))
                ) {
                    Box(
                        Modifier.fillMaxWidth(bucket.count.toFloat() / max).fillMaxHeight()
                            .clip(RoundedCornerShape(4.dp))
                            .background(
                                if (bucket.label == "超过 30 天") Ink.overdue.copy(alpha = 0.75f)
                                else MaterialTheme.colorScheme.primary.copy(alpha = 0.65f)
                            )
                    )
                }
                Spacer(Modifier.width(6.dp))
                Text(
                    "${bucket.count}",
                    style = AppType.micro,
                    color = Ink.faint,
                    modifier = Modifier.width(18.dp)
                )
            }
        }
    }
}

// ---------------- M5 清单占比 ----------------

internal data class ListShare(val uuid: String?, val name: String, val color: Color, val count: Int)

internal fun listShares(pending: List<Merger.Entity>, lists: List<Merger.Entity>): List<ListShare> {
    // 与 Android 同口径：按清单名分组（含「收件箱」），分母是全部未完成；
    // 已删清单的任务回退收件箱名，不丢数。
    val nameOf = lists.associate { it.id to (it.data["name"]?.toString() ?: "清单") }
    val colorOf = lists.associate {
        it.id to Palette.color((it.data["color"] as? Number)?.toInt() ?: 0)
    }
    val rows = pending.groupBy { task ->
        (task.data["listUuid"] as? String)?.let { nameOf[it] } ?: TaskForm.INBOX_NAME
    }.map { (name, items) ->
        val uuid = items.firstNotNullOfOrNull { it.data["listUuid"] as? String }
        ListShare(
            uuid = uuid,
            name = name,
            // 收件箱没有清单色：用中性聚合色，不冒充某个清单。
            color = uuid?.let { colorOf[it] } ?: Ink.aggregate,
            count = items.size
        )
    }.sortedWith(compareByDescending<ListShare> { it.count }.thenBy { it.name })
    val result = rows.take(3).toMutableList()
    val others = rows.drop(3).sumOf { it.count }
    if (others > 0) result.add(ListShare(null, "其他", Ink.aggregate, others))
    return result
}

@Composable
private fun ListShareCard(shares: List<ListShare>, onPick: (String) -> Unit) {
    val total = shares.sumOf { it.count }
    StatCard(
        title = "清单占比",
        height = 132.dp,
        trailing = "未完成 Top3",
        trailingColor = Ink.faint
    ) {
        if (shares.isEmpty()) {
            Text("还没有未完成的日程", style = AppType.meta, color = Ink.faint)
            return@StatCard
        }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            shares.forEach { share ->
                Row(
                    Modifier.fillMaxWidth()
                        .clickable(enabled = share.uuid != null) { share.uuid?.let(onPick) },
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    ListDot(share.color, 8.dp)
                    Spacer(Modifier.width(8.dp))
                    Text(
                        share.name,
                        style = AppType.micro,
                        color = Ink.muted,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.width(64.dp)
                    )
                    Box(
                        Modifier.weight(1f).height(6.dp).clip(RoundedCornerShape(3.dp))
                            .background(Ink.outline.copy(alpha = 0.6f))
                    ) {
                        Box(
                            Modifier.fillMaxHeight()
                                .fillMaxWidth(share.count.toFloat() / total)
                                .clip(RoundedCornerShape(3.dp))
                                .background(share.color)
                        )
                    }
                    Spacer(Modifier.width(8.dp))
                    Text(
                        "${share.count} · ${share.count * 100 / total.coerceAtLeast(1)}%",
                        style = AppType.meta.copy(fontFeatureSettings = "tnum"),
                        color = Ink.muted,
                        modifier = Modifier.width(62.dp)
                    )
                }
            }
        }
    }
}

// ---------------- M6 专注 · 番茄 ----------------

private data class PomodoroStat(
    val todayCount: Int,
    val todayMinutes: Int,
    val weekCount: Int,
    val weekMinutes: Int,
    val totalCount: Int,
    val weekBars: List<Int>,
    val topTasks: List<app.quipo.core.PomodoroTaskStat>
)

private fun pomodoroStat(
    contributions: List<app.quipo.core.PomodoroContribution>,
    today: LocalDate
): PomodoroStat {
    // 与番茄页/MCP 同一份纯函数，不再从原始会话计算。
    val stats = app.quipo.core.computePomodoroStats(contributions, today)
    return PomodoroStat(
        todayCount = stats.todayCount,
        todayMinutes = stats.todayMinutes,
        weekCount = stats.weekCount,
        weekMinutes = stats.weekMinutes,
        totalCount = stats.totalCount,
        weekBars = stats.last7Days.map { it.count },
        topTasks = stats.topTasks7
    )
}

@Composable
private fun PomodoroCard(stat: PomodoroStat, tasks: List<Merger.Entity>, onOpen: () -> Unit) {
    val primary = MaterialTheme.colorScheme.primary
    val max = (stat.weekBars.maxOrNull() ?: 0).coerceAtLeast(1)
    StatCard(
        title = "专注",
        height = null,
        trailing = "本周 ${formatMinutes(stat.weekMinutes)}",
        trailingColor = Ink.faint,
        onClick = onOpen
    ) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            MetricColumn("今天", "${stat.todayCount} 个", formatMinutes(stat.todayMinutes), Modifier.weight(1f))
            MetricDivider()
            MetricColumn("本周", "${stat.weekCount} 个", formatMinutes(stat.weekMinutes), Modifier.weight(1f))
        }
        Spacer(Modifier.height(8.dp))
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.Bottom) {
            Text("近 7 天", style = AppType.micro, color = Ink.faint, modifier = Modifier.padding(bottom = 1.dp))
            Spacer(Modifier.width(8.dp))
            Row(
                Modifier.weight(1f).height(24.dp),
                horizontalArrangement = Arrangement.spacedBy(4.dp),
                verticalAlignment = Alignment.Bottom
            ) {
                stat.weekBars.forEachIndexed { index, count ->
                    Box(Modifier.weight(1f).height(24.dp), contentAlignment = Alignment.BottomCenter) {
                        Box(
                            Modifier.fillMaxWidth()
                                .height((24f * count / max).coerceAtLeast(if (count > 0) 2f else 0f).dp)
                                .clip(RoundedCornerShape(topStart = 2.dp, topEnd = 2.dp))
                                .background(
                                    if (index == stat.weekBars.lastIndex) primary
                                    else primary.copy(alpha = 0.35f)
                                )
                        )
                    }
                }
            }
        }
        if (stat.topTasks.isNotEmpty()) {
            Spacer(Modifier.height(8.dp))
            Box(Modifier.fillMaxWidth().height(1.dp).background(Ink.outline.copy(alpha = 0.5f)))
            Spacer(Modifier.height(4.dp))
            stat.topTasks.forEach { task ->
                val title = when {
                    task.taskUuid == null -> "自由专注"
                    else -> tasks.firstOrNull { it.id == task.taskUuid }
                        ?.data?.get("title")?.toString() ?: "已删除日程"
                }
                Row(Modifier.fillMaxWidth().padding(vertical = 2.dp)) {
                    Text(
                        title,
                        style = AppType.micro,
                        color = Ink.muted,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f)
                    )
                    Text("${task.minutes} 分钟", style = AppType.micro, color = Ink.ink)
                }
            }
        }
        Spacer(Modifier.height(4.dp))
        Text(
            if (stat.totalCount == 0) "还没有专注记录，点这里开始" else "累计 ${stat.totalCount} 个",
            style = AppType.micro,
            color = Ink.faint
        )
    }
}

/** 习惯统计（与备忘页/MCP 共用 core.computeHabitStats 的同口径结果）。 */
@Composable
private fun HabitStatsCard(stat: HabitStats) {
    val primary = MaterialTheme.colorScheme.primary
    StatCard(
        title = "连续打卡",
        height = null,
        trailing = "本周 ${stat.weeklyDone}/${stat.weeklyDue}",
        trailingColor = Ink.faint
    ) {
        Row(verticalAlignment = Alignment.Bottom) {
            Text(
                "${stat.currentStreak}",
                style = AppType.number,
                color = primary
            )
            Text(
                " 天连续 · 最长 ${stat.longestStreak} 天",
                style = AppType.micro,
                color = Ink.faint,
                modifier = Modifier.padding(bottom = 4.dp)
            )
            Spacer(Modifier.weight(1f))
            Row(horizontalArrangement = Arrangement.spacedBy(3.dp)) {
                stat.last7.forEach { day ->
                    Box(
                        Modifier.size(8.dp).clip(RoundedCornerShape(2.dp))
                            .background(
                                if (day.done > 0) primary
                                else Ink.outline.copy(alpha = 0.55f)
                            )
                    )
                }
            }
        }
        if (stat.dueToday > 0) {
            Text(
                if (stat.doneToday >= stat.dueToday) "今天的习惯都完成了"
                else "今天习惯 ${stat.doneToday}/${stat.dueToday}",
                style = AppType.micro,
                color = Ink.faint
            )
        }
        if (stat.worst3.isNotEmpty()) {
            Spacer(Modifier.height(4.dp))
            stat.worst3.forEach { rate ->
                Row(Modifier.fillMaxWidth().padding(vertical = 1.dp)) {
                    Text(
                        rate.name,
                        style = AppType.micro,
                        color = Ink.muted,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f)
                    )
                    Text("${rate.done}/${rate.due}", style = AppType.micro, color = Ink.ink)
                }
            }
        }
        // Desktop 额外保留的已验收指标，排在母版字段之后作次要说明。
        Text(
            "今日完成率 ${stat.rate?.let { "$it%" } ?: "—"} · 活跃 ${stat.activeCount} · 今日打卡 ${stat.checkedInToday}" +
                (stat.weeklyRate?.let { " · 本周 $it%" } ?: ""),
            style = AppType.micro,
            color = Ink.faint,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}

/**
 * 统计页课表负荷卡的跳转入口：由 Main 注册，避免为一张卡扩 RightRail 的参数表。
 * 未注册时卡片保持不可点（桌面平台允许）。
 */
object TimetableOpenRequest {
    // Compose state：Main 在 DisposableEffect 里注册后，首帧读到的 null 也能触发重组变可点。
    var handler by mutableStateOf<(() -> Unit)?>(null)
}

/** 课表负荷（与 Android 课表统计四项同口径；点整卡进入课表页）。 */
@Composable
private fun TimetableLoadCard(load: TimetableLoad?, onOpen: (() -> Unit)? = null) {
    val weekdays = listOf("周一", "周二", "周三", "周四", "周五", "周六", "周日")
    val sessions = load?.weekSessions ?: 0
    val minutes = load?.weekMinutes ?: 0
    StatCard(
        title = "课表负荷",
        height = 126.dp,
        trailing = "本周 $sessions 节",
        trailingColor = Ink.faint,
        onClick = onOpen
    ) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            MetricColumn(
                "总时长",
                if (minutes >= 60) "${minutes / 60} 小时" else "$minutes 分钟",
                if (minutes >= 60) "共 $minutes 分钟" else "本周课表",
                Modifier.weight(1f)
            )
            MetricDivider()
            MetricColumn(
                "最忙",
                load?.busiestWeekday?.let { weekdays[(it - 1).coerceIn(0, 6)] } ?: "—",
                if ((load?.busiestSessions ?: 0) > 0) "${load!!.busiestSessions} 节课" else "这周没课",
                Modifier.weight(1f)
            )
            MetricDivider()
            MetricColumn(
                "最早一节",
                load?.earliestMinute?.let { formatMinute(it) } ?: "—",
                "开始时间",
                Modifier.weight(1f)
            )
        }
    }
}

// ---------------- 卡片外壳 ----------------

/** 分钟数格式化（与 Android `formatMinutes` 同文案）。 */
private fun formatMinutes(minutes: Int): String = when {
    minutes <= 0 -> "0 分钟"
    minutes < 60 -> "$minutes 分钟"
    minutes % 60 == 0 -> "${minutes / 60} 小时"
    else -> "${minutes / 60} 小时 ${minutes % 60} 分"
}

@Composable
private fun StatCard(
    title: String,
    height: Dp? = null,
    trailing: String? = null,
    trailingColor: Color = Ink.faint,
    onClick: (() -> Unit)? = null,
    content: @Composable ColumnScope.() -> Unit
) {
    Column(
        Modifier.fillMaxWidth()
            .then(if (height != null) Modifier.height(height) else Modifier)
            // K42：统计卡位于白色 RightCard 内，浅色不再叠阴影；改用极浅冷中性填充 + 清晰中性描边。
            .clip(RoundedCornerShape(CardTokens.statRadius))
            .background(Ink.statCard)
            .border(
                1.dp,
                Ink.outline.copy(
                    alpha = if (isLightTheme) CardTokens.statBorderAlphaLight else CardTokens.statBorderAlpha
                ),
                RoundedCornerShape(CardTokens.statRadius)
            )
            .then(if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier)
            .padding(CardTokens.statPadding)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(title, style = TypeTokens.statTitle, color = Ink.muted)
            Spacer(Modifier.weight(1f))
            if (trailing != null) {
                Text(
                    trailing,
                    style = AppType.micro,
                    color = trailingColor,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
        Spacer(Modifier.height(8.dp))
        content()
    }
}
