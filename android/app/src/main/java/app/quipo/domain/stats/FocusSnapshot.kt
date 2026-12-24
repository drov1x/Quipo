package app.quipo.domain.stats

import app.quipo.data.PomodoroSession
import app.quipo.data.Task
import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.temporal.TemporalAdjusters

/**
 * 番茄/专注的统计快照（番茄钟二级页用）。
 *
 * 和 [StatsSnapshot] 一样：纯 Kotlin、本地计算、不写库、不进同步。
 * 口径与全局统计页的「专注」卡片一致（都按 `startedAt` 的本地日期归档）。
 */
data class FocusSnapshot(
    val generatedAt: Long,
    val today: FocusPeriod,
    val week: FocusPeriod,
    /** 本月（当月 1 日起） */
    val month: FocusPeriod,
    /** 连续专注天数（今天没有就从昨天起算，今天不罚站） */
    val streakDays: Int,
    val longestStreakDays: Int,
    /** 近 28 天，索引 0 = D-27，最后一个是今天 */
    val daily: List<FocusDay>,
    /** 24 格：近 28 天每小时开始的番茄数 */
    val hours: List<Int>,
    /** 番茄最多的那个小时；没有任何记录时为 null */
    val peakHour: Int?,
    /** 近 28 天按分钟排的前 10 个任务 */
    val topTasks: List<FocusTask>,
    /** 未完成任务里「计划番茄数」合计 */
    val planned: Int,
    /** 这些任务里已经吃掉的番茄合计 */
    val plannedDone: Int,
    /** 计划与实际偏差最大的 3 个任务（实际 − 计划，降序） */
    val deviations: List<FocusTask>,
    /** 最近 30 条番茄记录（新的在前） */
    val recent: List<FocusRecord>,
    /** 目标 4 格进度（今日次数封顶 4）。 */
    val goalProgress: Int = 0,
    /** 累计次数 / 分钟（全部贡献）。 */
    val totalCount: Int = 0,
    val totalMinutes: Int = 0,
    /** 最近 4 条（最近记录的短入口）。 */
    val recent4: List<FocusRecord> = emptyList(),
    /** 按任务累计（完整列表，分钟倒序）。 */
    val byTask: List<FocusTask> = emptyList(),
    /** 全部贡献按来源本地日分组：点选历史明细不再受「最近 30 条」限制。 */
    val recordsByDay: Map<Long, List<FocusRecord>> = emptyMap(),
    /** origin → 已配对设备名（用于最近记录标签）。 */
    val peerNames: Map<String, String> = emptyMap()
)

data class FocusPeriod(val count: Int, val minutes: Int)

data class FocusDay(
    val epochDay: Long,
    val dayOfMonth: Int,
    val weekdayLabel: String,
    val count: Int,
    val minutes: Int
)

data class FocusTask(
    val taskId: Long?,
    val title: String,
    val count: Int,
    val minutes: Int,
    val planned: Int,
    val done: Int
) {
    /** 实际 − 计划，正数表示做超了，负数表示还欠着 */
    val gap: Int get() = done - planned
}

data class FocusRecord(
    val taskId: Long?,
    val title: String,
    val startedAt: Long,
    val minutes: Int,
    /** 贡献来源设备号（8 位小写 hex）；旧测试数据可为空。 */
    val origin: String = "",
    /** 来源本地日；-1 表示旧数据，需要时按查看端时区回退。 */
    val epochDay: Long = -1L,
    /** 来源本地分钟（0..1439）；-1 表示旧数据，显示时按查看端时区回退。 */
    val minuteOfDay: Int = -1
)

fun computeFocusStats(
    tasks: List<Task>,
    sessions: List<PomodoroSession>,
    nowMillis: Long = System.currentTimeMillis(),
    zone: ZoneId = ZoneId.systemDefault()
): FocusSnapshot {
    val today = toDate(nowMillis, zone)
    val weekStartMillis = today.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY))
        .atStartOfDay(zone).toInstant().toEpochMilli()
    val monthStartMillis = today.withDayOfMonth(1)
        .atStartOfDay(zone).toInstant().toEpochMilli()
    val windowStart = today.minusDays(27)

    fun inRange(millis: Long, from: LocalDate, to: LocalDate = today): Boolean {
        val date = toDate(millis, zone)
        return !date.isBefore(from) && !date.isAfter(to)
    }

    val todaySessions = sessions.filter { toDate(it.startedAt, zone) == today }
    val periodOf: (List<PomodoroSession>) -> FocusPeriod = { list ->
        FocusPeriod(count = list.size, minutes = list.sumOf { it.minutes })
    }

    val weekSessions = sessions.filter { it.startedAt >= weekStartMillis }
    val monthSessions = sessions.filter { it.startedAt >= monthStartMillis }
    val windowSessions = sessions.filter { inRange(it.startedAt, windowStart) }

    // ---------- 近 28 天每天 ----------
    val daily = (0..27).map { offset ->
        val date = windowStart.plusDays(offset.toLong())
        val daySessions = sessions.filter { toDate(it.startedAt, zone) == date }
        FocusDay(
            epochDay = date.toEpochDay(),
            dayOfMonth = date.dayOfMonth,
            weekdayLabel = weekdayLabel(date),
            count = daySessions.size,
            minutes = daySessions.sumOf { it.minutes }
        )
    }

    // ---------- 时段分布 ----------
    val hours = MutableList(24) { 0 }
    windowSessions.forEach { session ->
        val hour = toDateTime(session.startedAt, zone).hour
        hours[hour] = hours[hour] + 1
    }
    val peakHour = if (hours.all { it == 0 }) {
        null
    } else {
        var best = 0
        hours.forEachIndexed { hour, count -> if (count > hours[best]) best = hour }
        best
    }

    // ---------- 连续专注 ----------
    val focusDays = sessions.map { toDate(it.startedAt, zone).toEpochDay() }.toSortedSet()
    var cursor = if (today.toEpochDay() in focusDays) today else today.minusDays(1)
    var streak = 0
    while (cursor.toEpochDay() in focusDays) {
        streak++
        cursor = cursor.minusDays(1)
    }
    var longest = 0
    var run = 0
    var previous: Long? = null
    focusDays.forEach { day ->
        run = if (previous != null && day == previous!! + 1) run + 1 else 1
        if (run > longest) longest = run
        previous = day
    }

    // ---------- 任务排行 / 最近记录 ----------
    val titleById = tasks.associate { it.id to it.title }
    fun titleOf(taskId: Long?): String =
        taskId?.let { titleById[it] } ?: "未绑定任务"

    val taskMap = tasks.associateBy { it.id }
    val topTasks = windowSessions
        .groupBy { it.taskId }
        .map { (taskId, list) ->
            val task = taskId?.let { taskMap[it] }
            FocusTask(
                taskId = taskId,
                title = titleOf(taskId),
                count = list.size,
                minutes = list.sumOf { it.minutes },
                planned = task?.pomodoroPlanned ?: 0,
                done = task?.pomodoroDone ?: list.size
            )
        }
        .sortedWith(
            compareByDescending<FocusTask> { it.minutes }
                .thenByDescending { it.count }
                .thenBy { it.title }
        )
        .take(10)

    // ---------- 计划 vs 实际：只看还没完成、并且真的投入过番茄的任务 ----------
    // （没碰过的任务 pomodoroDone 还是 0，拉进来只会让"计划 11 个/已投入 0 个"变成噪音）
    val plannedTasks = tasks.filter { !it.done && it.pomodoroPlanned > 0 && it.pomodoroDone > 0 }
    val deviations = plannedTasks
        .map { task ->
            FocusTask(
                taskId = task.id,
                title = task.title,
                count = 0,
                minutes = 0,
                planned = task.pomodoroPlanned,
                done = task.pomodoroDone
            )
        }
        .sortedWith(
            compareByDescending<FocusTask> { it.gap }
                .thenBy { it.title }
        )
        .take(3)

    val recent = sessions
        .sortedByDescending { it.startedAt }
        .take(30)
        .map { session ->
            FocusRecord(
                taskId = session.taskId,
                title = titleOf(session.taskId),
                startedAt = session.startedAt,
                minutes = session.minutes
            )
        }

    return FocusSnapshot(
        generatedAt = nowMillis,
        today = periodOf(todaySessions),
        week = periodOf(weekSessions),
        month = periodOf(monthSessions),
        streakDays = streak,
        longestStreakDays = longest,
        daily = daily,
        hours = hours.toList(),
        peakHour = peakHour,
        topTasks = topTasks,
        planned = plannedTasks.sumOf { it.pomodoroPlanned },
        plannedDone = plannedTasks.sumOf { it.pomodoroDone },
        deviations = deviations,
        recent = recent
    )
}

/** 当前连续天数按「今天没有就从昨天起算」算，和习惯的连续口径保持一致。 */
private fun toDate(millis: Long, zone: ZoneId): LocalDate =
    Instant.ofEpochMilli(millis).atZone(zone).toLocalDate()

private fun toDateTime(millis: Long, zone: ZoneId): java.time.LocalDateTime =
    Instant.ofEpochMilli(millis).atZone(zone).toLocalDateTime()

private fun weekdayLabel(date: LocalDate): String =
    listOf("周一", "周二", "周三", "周四", "周五", "周六", "周日")[date.dayOfWeek.value - 1]

/**
 * F04：专注统计的统一口径适配层。
 *
 * 全部指标来自 [computePomodoroStats]（同步贡献），这里只做 UI 模型映射，**不重算**：
 * 保留 [FocusSnapshot] 的旧字段形状是为了不重写整个页面。
 * 计划 vs 实际（[FocusSnapshot.planned]/[plannedDone]/[deviations]）不纳入 F04（Q5-A），卡片已隐藏，
 * 这里给 0/空；`pomodoroPlanned` 底层字段与同步保持不变。
 */
fun focusSnapshotFrom(
    stats: PomodoroStats,
    tasks: List<Task>,
    allContributions: List<PomodoroContribution> = emptyList(),
    nowMillis: Long = System.currentTimeMillis(),
    /** 已删除任务的 uuid（同步墓碑）：区分「原日程已删除」与「日程未同步」。 */
    deletedTaskUuids: Set<String> = emptySet(),
    /** origin → 已配对设备名。 */
    peerNames: Map<String, String> = emptyMap()
): FocusSnapshot {
    val titleByUuid = tasks.associate { it.uuid to it.title }
    val idByUuid = tasks.associate { it.uuid to it.id }
    fun label(uuid: String?): String = pomodoroTaskLabel(uuid, titleByUuid, deletedTaskUuids)
    fun record(c: PomodoroContribution) = FocusRecord(
        taskId = c.taskUuid?.let { u -> idByUuid[u] },
        title = label(c.taskUuid),
        startedAt = c.startedAt,
        minutes = c.minutes,
        origin = c.origin,
        epochDay = c.epochDay,
        minuteOfDay = c.minuteOfDay
    )
    val recordsByDay = allContributions
        .sortedWith(compareByDescending<PomodoroContribution> { it.startedAt }.thenByDescending { it.id })
        .groupBy { it.epochDay }
        .mapValues { (_, list) -> list.map(::record) }
    return FocusSnapshot(
        generatedAt = nowMillis,
        today = FocusPeriod(stats.todayCount, stats.todayMinutes),
        week = FocusPeriod(stats.weekCount, stats.weekMinutes),
        month = FocusPeriod(stats.monthCount, stats.monthMinutes),
        streakDays = stats.streakDays,
        longestStreakDays = stats.longestStreakDays,
        daily = stats.last28.map {
            FocusDay(it.epochDay, it.date.dayOfMonth, weekdayLabel(it.date), it.count, it.minutes)
        },
        hours = stats.hours,
        peakHour = stats.peakHour,
        topTasks = stats.topTasks28.map {
            FocusTask(
                taskId = it.taskUuid?.let { u -> idByUuid[u] },
                title = label(it.taskUuid),
                count = it.count,
                minutes = it.minutes,
                planned = 0,
                done = it.count
            )
        },
        planned = 0,
        plannedDone = 0,
        deviations = emptyList(),
        recent = stats.recent30.map(::record),
        goalProgress = stats.goalProgress,
        totalCount = stats.totalCount,
        totalMinutes = stats.totalMinutes,
        recent4 = stats.recent4.map(::record),
        byTask = stats.byTask.map {
            FocusTask(
                taskId = it.taskUuid?.let { u -> idByUuid[u] },
                title = label(it.taskUuid),
                count = it.count,
                minutes = it.minutes,
                planned = 0,
                done = it.count
            )
        },
        recordsByDay = recordsByDay,
        peerNames = peerNames
    )
}

/**
 * 最近记录的主时间：来源本地 `HH:mm`（由贡献的 minuteOfDay 得出，不按查看端时区重算）。
 * 旧数据没有 minuteOfDay 时才回退到查看端本地时间。
 */
fun focusRecordTime(minuteOfDay: Int, startedAt: Long, zone: java.time.ZoneId = java.time.ZoneId.systemDefault()): String {
    val minute = if (minuteOfDay in 0..1439) {
        minuteOfDay
    } else {
        val local = java.time.Instant.ofEpochMilli(startedAt).atZone(zone).toLocalTime()
        local.hour * 60 + local.minute
    }
    return "%02d:%02d".format(minute / 60, minute % 60)
}

/** 最近记录的来源设备标签：本机 / 已知设备名 / 未知来源取 origin 前 4 位。 */
fun focusDeviceLabel(
    origin: String,
    localOrigin: String,
    knownNames: Map<String, String> = emptyMap()
): String? {
    val o = origin.trim().lowercase()
    if (o.isEmpty()) return null
    return when {
        o == localOrigin.trim().lowercase() -> "本机"
        knownNames[o]?.isNotBlank() == true -> knownNames.getValue(o)
        else -> o.take(4)
    }
}
