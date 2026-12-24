package app.quipo.ui.focus

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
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
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.quipo.domain.DateLabels
import app.quipo.domain.stats.FocusDay
import app.quipo.domain.stats.FocusPeriod
import app.quipo.domain.stats.FocusRecord
import app.quipo.domain.stats.FocusSnapshot
import app.quipo.domain.stats.FocusTask
import app.quipo.domain.stats.PomodoroStats
import app.quipo.domain.stats.focusDeviceLabel
import app.quipo.domain.stats.focusRecordTime
import app.quipo.domain.stats.formatMinutes
import app.quipo.ui.components.CardTitle
import app.quipo.ui.components.SectionHeader
import app.quipo.ui.components.StatCard
import app.quipo.ui.theme.Space
import java.time.LocalDate

/**
 * 专注统计（番茄钟的二级页）。
 *
 * 只读：数据由 [FocusSnapshot] 一次算好，本地计算、不进同步。
 * 入口在番茄钟页：标题行右上角环形图、「今日 N 个」那行、表盘长按。
 */
@Composable
fun FocusStatsScreen(
    snapshot: FocusSnapshot,
    onBack: () -> Unit,
    onOpenTask: (Long) -> Unit,
    modifier: Modifier = Modifier
) {
    val context = androidx.compose.ui.platform.LocalContext.current
    val localOrigin = remember(context) { app.quipo.data.SyncPrefs.deviceId(context) }
    // 0 = 今日，1 = 本周，2 = 本月
    var window by remember { mutableIntStateOf(1) }
    // 趋势图里选中的那天（epochDay）；默认今天
    var selectedEpochDay by remember(snapshot.daily) {
        mutableLongStateOf(snapshot.daily.lastOrNull()?.epochDay ?: 0L)
    }
    val period = when (window) {
        0 -> snapshot.today
        2 -> snapshot.month
        else -> snapshot.week
    }
    val periodLabel = when (window) {
        0 -> "今天"
        2 -> "本月"
        else -> "本周"
    }
    val todayDayOfMonth = snapshot.daily.lastOrNull()?.dayOfMonth ?: 1
    val averageMinutes = when (window) {
        0 -> snapshot.today.minutes
        2 -> snapshot.month.minutes / todayDayOfMonth.coerceAtLeast(1)
        // 周日均 = 本周分钟 / 已过天数（今天计入，周一为第 1 天）
        else -> {
            val today = LocalDate.ofEpochDay(snapshot.daily.lastOrNull()?.epochDay ?: 0L)
            val elapsedDays = (today.dayOfWeek.value).coerceAtLeast(1)
            snapshot.week.minutes / elapsedDays
        }
    }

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
                    text = "专注统计",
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

        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(
                start = Space.pageGutter,
                end = Space.pageGutter,
                top = Space.s,
                bottom = Space.listBottom
            ),
            verticalArrangement = Arrangement.spacedBy(Space.s)
        ) {
            item {
                WindowSwitcher(current = window, onChange = { window = it })
            }
            item {
                PeriodCard(
                    period = period,
                    label = periodLabel,
                    averageMinutes = averageMinutes,
                    streakDays = snapshot.streakDays,
                    longestStreakDays = snapshot.longestStreakDays,
                    goalProgress = snapshot.goalProgress,
                    totalCount = snapshot.totalCount,
                    totalMinutes = snapshot.totalMinutes
                )
            }
            item { SectionHeader("趋势") }
            item {
                DailyTrendCard(
                    daily = snapshot.daily,
                    selectedEpochDay = selectedEpochDay,
                    onSelect = { selectedEpochDay = it },
                    recordsByDay = snapshot.recordsByDay,
                    localOrigin = localOrigin,
                    peerNames = snapshot.peerNames
                )
            }
            item { HourCard(hours = snapshot.hours, peakHour = snapshot.peakHour) }
            item { SectionHeader("投入去向") }
            item {
                TaskRankCard(
                    tasks = snapshot.topTasks,
                    onOpenTask = onOpenTask
                )
            }
            item { SectionHeader("按任务累计") }
            item {
                TaskTotalCard(tasks = snapshot.byTask, onOpenTask = onOpenTask)
            }
            // F04 C2：计划 vs 实际卡隐藏。`pomodoroPlanned` 没有真实输入（两端都恒为默认 1），
            // 不能用假计划值冒充真实完成；底层字段与同步保留，待将来有编辑入口再启用。
            item { SectionHeader("最近") }
            item {
                RecentFourCard(records = snapshot.recent4, localOrigin = localOrigin, peerNames = snapshot.peerNames)
            }
            item {
                RecentCard(
                    records = snapshot.recent,
                    localOrigin = localOrigin,
                    peerNames = snapshot.peerNames,
                    onOpenTask = onOpenTask
                )
            }
        }
    }
}

// ---------------- 今日 / 本周 / 本月 ----------------

@Composable
private fun WindowSwitcher(current: Int, onChange: (Int) -> Unit) {
    val labels = listOf("今日", "本周", "本月")
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(MaterialTheme.colorScheme.surfaceContainerHigh)
            .padding(3.dp),
        horizontalArrangement = Arrangement.spacedBy(3.dp)
    ) {
        labels.forEachIndexed { index, label ->
            val selected = index == current
            Box(
                modifier = Modifier
                    .weight(1f)
                    .clip(RoundedCornerShape(11.dp))
                    .background(
                        if (selected) MaterialTheme.colorScheme.surface
                        else androidx.compose.ui.graphics.Color.Transparent
                    )
                    .clickable { onChange(index) }
                    .padding(vertical = Space.s),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = label,
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                    color = if (selected) MaterialTheme.colorScheme.onSurface
                    else MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}

@Composable
private fun PeriodCard(
    period: FocusPeriod,
    label: String,
    averageMinutes: Int,
    streakDays: Int,
    longestStreakDays: Int,
    goalProgress: Int,
    totalCount: Int,
    totalMinutes: Int
) {
    StatCard {
        CardTitle(label, "连续专注 $streakDays 天")
        Spacer(Modifier.height(Space.s))
        Row(verticalAlignment = Alignment.Bottom) {
            Text(
                text = "${period.count}",
                style = MaterialTheme.typography.displaySmall,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.primary
            )
            Text(
                text = " 个番茄",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(bottom = 7.dp)
            )
            Spacer(Modifier.weight(1f))
            Column(horizontalAlignment = Alignment.End) {
                Text(
                    text = formatMinutes(period.minutes),
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurface
                )
                Text(
                    text = "日均 $averageMinutes 分钟 · 最长 $longestStreakDays 天",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
        Spacer(Modifier.height(Space.s))
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = "今日目标",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Spacer(Modifier.width(Space.xs))
            repeat(4) { index ->
                Box(
                    Modifier
                        .padding(end = 4.dp)
                        .size(10.dp)
                        .clip(CircleShape)
                        .background(
                            if (index < goalProgress) MaterialTheme.colorScheme.primary
                            else MaterialTheme.colorScheme.surfaceContainerHighest
                        )
                )
            }
            Spacer(Modifier.width(Space.xs))
            // 目标可视化补一句差额说明（与 Windows 同义，不新增配置入口）。
            Text(
                text = if (goalProgress >= PomodoroStats.GOAL_TARGET) {
                    "已达成"
                } else {
                    "还差 ${PomodoroStats.GOAL_TARGET - goalProgress} 个"
                },
                style = MaterialTheme.typography.labelSmall,
                color = if (goalProgress >= PomodoroStats.GOAL_TARGET) {
                    MaterialTheme.colorScheme.primary
                } else {
                    MaterialTheme.colorScheme.onSurfaceVariant
                }
            )
            Spacer(Modifier.weight(1f))
            Text(
                text = "累计 $totalCount 个 · ${formatMinutes(totalMinutes)}",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

// ---------------- 近 28 天 ----------------

@Composable
private fun DailyTrendCard(
    daily: List<FocusDay>,
    selectedEpochDay: Long,
    onSelect: (Long) -> Unit,
    recordsByDay: Map<Long, List<FocusRecord>>,
    localOrigin: String,
    peerNames: Map<String, String>
) {
    val maxCount = daily.maxOfOrNull { it.count }?.coerceAtLeast(1) ?: 1
    val selected = daily.firstOrNull { it.epochDay == selectedEpochDay } ?: daily.lastOrNull()
    val selectedRecords = remember(selected?.epochDay, recordsByDay) {
        // 按贡献的来源本地 epochDay 取明细，不用查看端时区重算 startedAt
        selected?.let { recordsByDay[it.epochDay] }.orEmpty()
    }

    StatCard {
        val last7 = daily.takeLast(7)
        CardTitle(
            "近 28 天",
            // 近 7 天先给一眼能看的短期数字；28 天总量仍保留。
            "近 7 天 ${last7.sumOf { it.count }} 个 · " +
                "共 ${daily.sumOf { it.count }} 个 / ${formatMinutes(daily.sumOf { it.minutes })}"
        )
        Spacer(Modifier.height(Space.s))
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(64.dp),
            verticalAlignment = Alignment.Bottom
        ) {
            daily.forEachIndexed { index, day ->
                val selectedDay = day.epochDay == selectedEpochDay
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxHeight()
                        .clip(RoundedCornerShape(3.dp))
                        .clickable { onSelect(day.epochDay) },
                    contentAlignment = Alignment.BottomCenter
                ) {
                    Box(
                        Modifier
                            .fillMaxWidth(if (day.count == 0) 0.45f else 0.72f)
                            .fillMaxHeight(
                                if (day.count == 0) 0.035f
                                else (day.count.toFloat() / maxCount).coerceAtLeast(0.06f)
                            )
                            .clip(RoundedCornerShape(topStart = 2.dp, topEnd = 2.dp))
                            .background(
                                when {
                                    selectedDay -> MaterialTheme.colorScheme.primary
                                    day.count == 0 -> MaterialTheme.colorScheme.surfaceContainerHighest
                                    else -> MaterialTheme.colorScheme.primary.copy(alpha = 0.35f)
                                }
                            )
                    )
                }
                if (index != daily.lastIndex) Spacer(Modifier.width(1.dp))
            }
        }
        Spacer(Modifier.height(4.dp))
        Row(Modifier.fillMaxWidth()) {
            Text(
                text = "28 天前",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Spacer(Modifier.weight(1f))
            Text(
                text = "今天",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.primary
            )
        }

        if (selected != null) {
            Spacer(Modifier.height(Space.s))
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f))
            Spacer(Modifier.height(Space.xs))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = focusDayTitle(selected.epochDay),
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurface
                )
                Spacer(Modifier.width(Space.s))
                Text(
                    text = "${selected.count} 个 · ${formatMinutes(selected.minutes)}",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            Spacer(Modifier.height(Space.xs))
            if (selectedRecords.isEmpty()) {
                Text(
                    text = "这天没有专注记录",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            } else {
                selectedRecords.take(4).forEach { record ->
                    Row(Modifier.fillMaxWidth().padding(vertical = 2.dp)) {
                        Text(
                            text = focusRecordTime(record.minuteOfDay, record.startedAt),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.width(48.dp)
                        )
                        Text(
                            text = buildString {
                                append(record.title)
                                focusDeviceLabel(record.origin, localOrigin, peerNames)?.let { append(" · $it") }
                            },
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurface,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f)
                        )
                        Text(
                            text = "${record.minutes} 分钟",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }
        }
    }
}

// ---------------- 时段分布 ----------------

@Composable
private fun HourCard(hours: List<Int>, peakHour: Int?) {
    val maxCount = hours.maxOrNull()?.coerceAtLeast(1) ?: 1
    StatCard {
        CardTitle(
            "时段分布",
            if (peakHour != null) "最常在 $peakHour 点前后专注" else "近 28 天"
        )
        Spacer(Modifier.height(Space.s))
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(48.dp),
            verticalAlignment = Alignment.Bottom
        ) {
            hours.forEachIndexed { hour, count ->
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxHeight(),
                    contentAlignment = Alignment.BottomCenter
                ) {
                    Box(
                        Modifier
                            .fillMaxWidth(0.68f)
                            .fillMaxHeight(
                                if (count == 0) 0.03f
                                else (count.toFloat() / maxCount).coerceAtLeast(0.07f)
                            )
                            .clip(RoundedCornerShape(topStart = 2.dp, topEnd = 2.dp))
                            .background(
                                when {
                                    hour == peakHour -> MaterialTheme.colorScheme.primary
                                    count == 0 -> MaterialTheme.colorScheme.surfaceContainerHighest
                                    else -> MaterialTheme.colorScheme.primary.copy(alpha = 0.35f)
                                }
                            )
                    )
                }
            }
        }
        Spacer(Modifier.height(4.dp))
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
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

// ---------------- 任务排行 ----------------

@Composable
private fun TaskRankCard(tasks: List<FocusTask>, onOpenTask: (Long) -> Unit) {
    StatCard {
        CardTitle("时间花在哪", "近 28 天 · 前 ${tasks.size} 个")
        Spacer(Modifier.height(Space.xs))
        if (tasks.isEmpty()) {
            Text(
                text = "近 28 天还没有绑定任务的番茄",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            return@StatCard
        }
        val maxMinutes = tasks.maxOf { it.minutes }.coerceAtLeast(1)
        tasks.forEach { task ->
            Column(
                Modifier
                    .fillMaxWidth()
                    .then(
                        if (task.taskId != null) {
                            Modifier.clickable { onOpenTask(task.taskId) }
                        } else {
                            Modifier
                        }
                    )
                    .padding(vertical = 5.dp)
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = task.title,
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f)
                    )
                    Text(
                        text = "${task.count} 个 · ${task.minutes} 分",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Spacer(Modifier.height(3.dp))
                Box(
                    Modifier
                        .fillMaxWidth()
                        .height(6.dp)
                        .clip(RoundedCornerShape(3.dp))
                        .background(MaterialTheme.colorScheme.surfaceContainerHighest)
                ) {
                    Box(
                        Modifier
                            .fillMaxWidth(task.minutes.toFloat() / maxMinutes)
                            .fillMaxHeight()
                            .clip(RoundedCornerShape(3.dp))
                            .background(MaterialTheme.colorScheme.primary.copy(alpha = 0.75f))
                    )
                }
            }
        }
    }
}

// ---------------- 计划 vs 实际 ----------------

@Composable
private fun PlanCard(planned: Int, done: Int, deviations: List<FocusTask>) {
    val gap = done - planned
    StatCard {
        CardTitle("计划 vs 实际", "未完成的任务")
        Spacer(Modifier.height(Space.s))
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = "计划 $planned 个",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Spacer(Modifier.width(Space.m))
            Text(
                text = "已投入 $done 个",
                style = MaterialTheme.typography.labelMedium,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onSurface
            )
            Spacer(Modifier.weight(1f))
            Text(
                text = when {
                    gap == 0 -> "正好"
                    gap > 0 -> "多做 $gap 个"
                    else -> "还欠 ${-gap} 个"
                },
                style = MaterialTheme.typography.labelSmall,
                color = if (gap > 0) MaterialTheme.colorScheme.primary
                else MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        if (deviations.isEmpty()) {
            Spacer(Modifier.height(Space.xs))
            Text(
                text = "还没有投入过番茄的待办，先专注几轮吧",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        } else {
            Spacer(Modifier.height(Space.xs))
            deviations.forEach { task ->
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
                        text = "计划 ${task.planned} · 实际 ${task.done}",
                        style = MaterialTheme.typography.labelSmall,
                        color = if (task.gap > 0) MaterialTheme.colorScheme.primary
                        else MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }
    }
}

// ---------------- 最近记录 ----------------

/** 按任务累计的完整列表（不截断；Top 卡片只覆盖近 28 天）。 */
@Composable
private fun TaskTotalCard(tasks: List<FocusTask>, onOpenTask: (Long) -> Unit) {
    StatCard {
        CardTitle("按任务累计", if (tasks.isEmpty()) null else "共 ${tasks.size} 个任务")
        Spacer(Modifier.height(Space.xs))
        if (tasks.isEmpty()) {
            Text(
                text = "还没有绑定任务的番茄",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            return@StatCard
        }
        tasks.forEach { task ->
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .then(
                        if (task.taskId != null) Modifier.clickable { onOpenTask(task.taskId) } else Modifier
                    )
                    .padding(vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = task.title,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )
                Text(
                    text = "${task.count} 个 · ${task.minutes} 分",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}

/** 最近 4 条的短入口（最近记录完整列表另有 30 条卡片）。 */
@Composable
private fun RecentFourCard(
    records: List<FocusRecord>,
    localOrigin: String,
    peerNames: Map<String, String>
) {
    StatCard {
        CardTitle("最近 4 条", if (records.isEmpty()) null else "最新在前")
        Spacer(Modifier.height(Space.xs))
        if (records.isEmpty()) {
            Text(
                text = "还没有番茄记录",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            return@StatCard
        }
        records.forEach { record ->
            Row(Modifier.fillMaxWidth().padding(vertical = 3.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = focusRecordTime(record.minuteOfDay, record.startedAt),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.width(48.dp)
                )
                Text(
                    text = buildString {
                        append(record.title)
                        focusDeviceLabel(record.origin, localOrigin, peerNames)?.let { append(" · $it") }
                    },
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )
                Text(
                    text = "${record.minutes} 分钟",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}

@Composable
private fun RecentCard(
    records: List<FocusRecord>,
    localOrigin: String,
    peerNames: Map<String, String>,
    onOpenTask: (Long) -> Unit
) {
    StatCard {
        CardTitle("最近记录", if (records.isEmpty()) null else "共 ${records.size} 条")
        Spacer(Modifier.height(Space.xs))
        if (records.isEmpty()) {
            Text(
                text = "还没有番茄记录，去番茄钟专注一轮吧",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            return@StatCard
        }
        records.take(30).forEach { record ->
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .then(
                        if (record.taskId != null) {
                            Modifier.clickable { onOpenTask(record.taskId) }
                        } else {
                            Modifier
                        }
                    )
                    .padding(vertical = 5.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Box(
                    Modifier
                        .size(6.dp)
                        .clip(CircleShape)
                        .background(MaterialTheme.colorScheme.primary.copy(alpha = 0.7f))
                )
                Spacer(Modifier.width(Space.s))
                Text(
                    text = record.title,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )
                Text(
                    text = buildString {
                        val date = if (record.epochDay >= 0) {
                            LocalDate.ofEpochDay(record.epochDay)
                        } else {
                            DateLabels.toDate(record.startedAt)
                        }
                        append("${date.monthValue}月${date.dayOfMonth}日 ")
                        append(focusRecordTime(record.minuteOfDay, record.startedAt))
                        focusDeviceLabel(record.origin, localOrigin, peerNames)?.let { append(" · $it") }
                    },
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}

/**
 * 趋势图选中那天的标题（如「12月15日 周二」）。
 *
 * 用 epochDay 还原真实日期，不再写死月份；跨年（例如 1 月回看 12 月）也能显示正确月份。
 * 纯函数，单测见 `FocusStatsFormatTest`。
 */
fun focusDayTitle(epochDay: Long): String {
    val date = LocalDate.ofEpochDay(epochDay)
    return "${date.monthValue}月${date.dayOfMonth}日 ${DateLabels.weekday(date)}"
}
