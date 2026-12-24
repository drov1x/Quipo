package app.quipo.core

import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.temporal.TemporalAdjusters

// ---------------- 实体字段读取（PC 端文档型实体） ----------------

private fun Merger.Entity.longField(name: String): Long? = (data[name] as? Number)?.toLong()

private fun Merger.Entity.intField(name: String, default: Int): Int =
    (data[name] as? Number)?.toInt() ?: default

private fun Merger.Entity.intOrNullField(name: String): Int? = (data[name] as? Number)?.toInt()

private fun Merger.Entity.boolField(name: String): Boolean = when (val value = data[name]) {
    is Boolean -> value
    is Number -> value.toInt() == 1
    else -> false
}

private fun Merger.Entity.stringField(name: String): String = data[name]?.toString().orEmpty()

private fun Merger.Entity.taskDone(): Boolean = boolField("done")

private fun Merger.Entity.taskDueAt(): Long? = longField("dueAt")

private fun Merger.Entity.taskReminderMinutes(): Int = intField("reminderMinutes", 10)

private fun Merger.Entity.habitRemindMinute(): Int? = intOrNullField("remindMinute")

private fun Merger.Entity.habitArchived(): Boolean = boolField("archived")

private fun Merger.Entity.habitRepeatType(): Int = intField("repeatType", 0)

private fun Merger.Entity.habitWeekdays(): Int = intField("weekdays", 0b1111111)

private fun Merger.Entity.habitIntervalDays(): Int = intField("intervalDays", 2)

private fun Merger.Entity.habitStartEpochDay(): Long = longField("startEpochDay") ?: 0L

private fun Merger.Entity.habitName(): String = stringField("name").ifBlank { "习惯" }

private fun Merger.Entity.memoRemindAt(): Long? = longField("remindAt")

private fun Merger.Entity.memoText(): String = stringField("text")

/** 某天某个习惯是否已打卡；habit_log 的 id 是 `habitUuid@epochDay`。 */
private fun habitLoggedDays(logs: List<Merger.Entity>): Set<Pair<String, Long>> =
    logs.mapNotNull { log ->
        val habitUuid = log.data["habitUuid"]?.toString()
            ?: log.id.substringBefore('@').takeIf { it.isNotBlank() }
            ?: return@mapNotNull null
        val epochDay = (log.data["epochDay"] as? Number)?.toLong()
            ?: log.id.substringAfter('@', "").toLongOrNull()
            ?: return@mapNotNull null
        habitUuid to epochDay
    }.toHashSet()

private fun Merger.Entity.toCourseLike(): CourseLike = CourseLike(
    id = id,
    name = stringField("name"),
    room = stringField("room"),
    teacher = stringField("teacher"),
    weekday = intField("weekday", 1),
    startPeriod = intField("startPeriod", 1),
    endPeriod = intField("endPeriod", 1),
    weeks = stringField("weeks"),
    color = intField("color", 0)
)

private fun timeText(millis: Long, zone: ZoneId): String {
    val time = Instant.ofEpochMilli(millis).atZone(zone).toLocalTime()
    return "%02d:%02d".format(time.hour, time.minute)
}

private fun weekdayText(date: LocalDate): String =
    arrayOf("周一", "周二", "周三", "周四", "周五", "周六", "周日")[date.dayOfWeek.value - 1]

private fun millisOf(date: LocalDate, minuteOfDay: Int, zone: ZoneId): Long {
    val safe = minuteOfDay.coerceIn(0, 1439)
    return date.atTime(LocalTime.of(safe / 60, safe % 60))
        .atZone(zone).toInstant().toEpochMilli()
}

private fun taskBody(task: Merger.Entity, zone: ZoneId): String {
    val dueAt = task.taskDueAt() ?: return ""
    val minutes = task.taskReminderMinutes()
    return buildString {
        append(timeText(dueAt, zone))
        append(if (minutes == 0) " 开始" else " 开始 · 还有 $minutes 分钟")
        val notes = task.stringField("notes")
        if (notes.isNotBlank()) append(" · ").append(notes.take(40))
    }
}

/** 重复任务某一期的正文：非今天时带日期前缀，时间用该期的 scheduledAt。 */
private fun taskOccurrenceBody(
    task: Merger.Entity,
    epochDay: Long,
    scheduledAt: Long,
    today: LocalDate,
    zone: ZoneId
): String {
    val date = LocalDate.ofEpochDay(epochDay)
    val minutes = task.taskReminderMinutes()
    return buildString {
        if (date != today) {
            append("${date.monthValue}月${date.dayOfMonth}日 ")
        }
        append(timeText(scheduledAt, zone))
        append(if (minutes == 0) " 开始" else " 开始 · 还有 $minutes 分钟")
        val notes = task.stringField("notes")
        if (notes.isNotBlank()) append(" · ").append(notes.take(40))
    }
}

/**
 * 重复任务 / 有 occurrence 历史的任务的提醒规划（ToA §3）：
 * 1. 已落库 PENDING 行（epochDay >= 今天）按行上的 scheduledAt 排；
 * 2. 再用规则向 7 天窗口预测「没有行」的日期（不落库、不重复）；
 * 3. DONE/SKIPPED 行不排；逾期行（epochDay < 今天）不排；
 * 4. 任务行 `done=true` 不影响预测（它只代表当前期已完成，系列还没结束）。
 */
private fun planOccurrenceTask(
    task: Merger.Entity,
    taskOccurrences: List<Merger.Entity>,
    occurrences: List<Merger.Entity>,
    nowMillis: Long,
    zone: ZoneId,
    today: LocalDate,
    windowEndMillis: Long,
    prefs: ReminderPrefs,
    specs: MutableList<ReminderSpec>
) {
    val minutes = task.taskReminderMinutes()
    if (minutes < 0) return
    val todayEpochDay = today.toEpochDay()
    val windowEndDay = today.plusDays(WINDOW_DAYS).toEpochDay()
    val existingDays = taskOccurrences.mapTo(HashSet()) { it.occurrenceEpochDay() }

    fun add(epochDay: Long, scheduledAt: Long) {
        // 逾期期（epochDay < 今天）不排：积压由任务/统计处理，不再重复提醒。
        if (epochDay < todayEpochDay) return
        val triggerAt = scheduledAt - minutes * 60_000L
        if (triggerAt <= nowMillis || triggerAt > windowEndMillis) return
        specs += ReminderSpec(
            type = ReminderType.TASK,
            refId = task.id,
            triggerAt = triggerAt,
            strength = prefs.strength(ReminderType.TASK),
            title = task.stringField("title"),
            body = taskOccurrenceBody(task, epochDay, scheduledAt, today, zone),
            occurrenceDay = epochDay,
            occurrenceTaskUuid = task.id
        )
    }

    taskOccurrences
        .filter {
            it.occurrenceStatus() == RepeatRule.STATUS_PENDING &&
                it.occurrenceEpochDay() >= todayEpochDay
        }
        .sortedBy { it.occurrenceEpochDay() }
        .forEach { add(it.occurrenceEpochDay(), it.occurrenceScheduledAt()) }

    TaskReminderForecast.predictedDays(task, occurrences, windowEndDay, zone, todayEpochDay)
        .forEach { day ->
            if (day in existingDays) return@forEach
            add(day, TaskReminderForecast.scheduledAt(task, day, zone))
        }
}

private fun habitBody(): String = "该打卡了，点开记一下"

/**
 * 提醒规划器：把任务 / 习惯 / 备忘 / 课表 / 汇总算成未来 7 天内要投递的提醒列表。
 *
 * 纯函数，只依赖入参（含 now 和时区），可直接单测。
 */
object ReminderPlanner {

    fun plan(
        nowMillis: Long,
        zone: ZoneId = ZoneId.systemDefault(),
        tasks: List<Merger.Entity> = emptyList(),
        habits: List<Merger.Entity> = emptyList(),
        habitLogs: List<Merger.Entity> = emptyList(),
        memos: List<Merger.Entity> = emptyList(),
        courses: List<Merger.Entity> = emptyList(),
        timetable: TimetableSettings = TimetableSettings(),
        prefs: ReminderPrefs = ReminderPrefs(),
        occurrences: List<Merger.Entity> = emptyList()
    ): List<ReminderSpec> {
        if (!prefs.enabled) return emptyList()

        val today = Instant.ofEpochMilli(nowMillis).atZone(zone).toLocalDate()
        val windowEndMillis = nowMillis + WINDOW_DAYS * 24 * 60 * 60 * 1000
        val loggedDays = habitLoggedDays(habitLogs)
        val specs = mutableListOf<ReminderSpec>()

        fun withinWindow(triggerAt: Long): Boolean =
            triggerAt > nowMillis && triggerAt <= windowEndMillis

        // ---------- 日程 ----------
        if (prefs.enabled(ReminderType.TASK)) {
            val occurrenceTaskIds = occurrences
                .filter { it.isOccurrence() && !it.deleted }
                .mapTo(HashSet()) { it.occurrenceTaskUuid() }
            tasks.forEach { task ->
                val taskOccurrences = TaskReminderForecast.occurrencesOf(task.id, occurrences)
                if (task.isRepeatingTask() || taskOccurrences.isNotEmpty() || task.id in occurrenceTaskIds) {
                    planOccurrenceTask(
                        task, taskOccurrences, occurrences, nowMillis, zone, today,
                        windowEndMillis, prefs, specs
                    )
                    return@forEach
                }
                // 没有 occurrence 历史的普通任务：沿用任务行提醒（兼容旧数据）。
                if (task.taskDone()) return@forEach
                val dueAt = task.taskDueAt() ?: return@forEach
                val minutes = task.taskReminderMinutes()
                if (minutes < 0) return@forEach
                val triggerAt = dueAt - minutes * 60_000L
                if (!withinWindow(triggerAt)) return@forEach
                specs += ReminderSpec(
                    type = ReminderType.TASK,
                    refId = task.id,
                    triggerAt = triggerAt,
                    strength = prefs.strength(ReminderType.TASK),
                    title = task.stringField("title"),
                    body = taskBody(task, zone)
                )
            }
        }

        // ---------- 习惯：每个习惯只排「下一次」 ----------
        if (prefs.enabled(ReminderType.HABIT)) {
            habits.filter { !it.habitArchived() && it.habitRemindMinute() != null }
                .forEach { habit ->
                    val minute = habit.habitRemindMinute() ?: return@forEach
                    if (minute !in 0..1439) return@forEach
                    var date = today
                    var guard = 0
                    var triggerAt = -1L
                    while (guard <= WINDOW_DAYS.toInt()) {
                        if (isHabitDueOn(habit, date) &&
                            (habit.id to date.toEpochDay()) !in loggedDays
                        ) {
                            val candidate = millisOf(date, minute, zone)
                            if (candidate > nowMillis) {
                                triggerAt = candidate
                                break
                            }
                        }
                        date = date.plusDays(1)
                        guard++
                    }
                    if (triggerAt <= 0L || !withinWindow(triggerAt)) return@forEach
                    specs += ReminderSpec(
                        type = ReminderType.HABIT,
                        refId = habit.id,
                        triggerAt = triggerAt,
                        strength = prefs.strength(ReminderType.HABIT),
                        title = "习惯提醒：${habit.habitName()}",
                        body = habitBody()
                    )
                }
        }

        // ---------- 备忘 ----------
        if (prefs.enabled(ReminderType.MEMO)) {
            memos.forEach { memo ->
                val remindAt = memo.memoRemindAt() ?: return@forEach
                if (!withinWindow(remindAt)) return@forEach
                specs += ReminderSpec(
                    type = ReminderType.MEMO,
                    refId = memo.id,
                    triggerAt = remindAt,
                    strength = prefs.strength(ReminderType.MEMO),
                    title = "备忘提醒",
                    body = memo.memoText().replace('\n', ' ').take(60)
                )
            }
        }

        // ---------- 课表 ----------
        if (prefs.enabled(ReminderType.COURSE) && courses.isNotEmpty()) {
            val courseLikes = courses.map { it.toCourseLike() }
            (0..WINDOW_DAYS.toInt()).forEach { offset ->
                val date = today.plusDays(offset.toLong())
                val week = timetable.weekOf(date)
                val occurrences = occurrencesInWeek(timetable, courseLikes, week)
                    .getOrDefault(date.dayOfWeek.value, emptyList())
                occurrences.forEach { occurrence ->
                    val minuteOfDay = occurrence.startMinute - prefs.courseMinutes
                    if (minuteOfDay < 0) return@forEach
                    val triggerAt = millisOf(date, minuteOfDay, zone)
                    if (!withinWindow(triggerAt)) return@forEach
                    specs += ReminderSpec(
                        type = ReminderType.COURSE,
                        refId = occurrence.courseId,
                        triggerAt = triggerAt,
                        strength = prefs.strength(ReminderType.COURSE),
                        // 同一门课一周多次：用触发分钟槽位区分，避免互相覆盖
                        slot = (triggerAt / 60_000L) % 100_000L,
                        title = "${occurrence.name} · ${occurrence.periodLabel}",
                        body = buildString {
                            append(weekdayText(date))
                            append(' ')
                            append(formatMinute(occurrence.startMinute))
                            append('-')
                            append(formatMinute(occurrence.endMinute))
                            append(" 上课")
                            if (occurrence.room.isNotBlank()) append(" · ").append(occurrence.room)
                        }
                    )
                }
            }
        }

        // ---------- 汇总 ----------
        if (prefs.enabled(ReminderType.DIGEST)) {
            val strength = prefs.strength(ReminderType.DIGEST)
            if (prefs.digestEvening) {
                specs += ReminderSpec(
                    type = ReminderType.DIGEST,
                    refId = DIGEST_EVENING,
                    triggerAt = nextDaily(today, prefs.digestEveningMinute, nowMillis, zone),
                    strength = strength,
                    title = "晚间盘点",
                    body = "看看今天还有哪些没完成"
                )
            }
            if (prefs.digestMorning) {
                specs += ReminderSpec(
                    type = ReminderType.DIGEST,
                    refId = DIGEST_MORNING,
                    triggerAt = nextDaily(today, prefs.digestMorningMinute, nowMillis, zone),
                    strength = strength,
                    title = "今天安排",
                    body = "看一下今天的日程和课表"
                )
            }
            if (prefs.weeklyReview) {
                val nextSunday = today.with(TemporalAdjusters.nextOrSame(DayOfWeek.SUNDAY))
                var triggerAt = millisOf(nextSunday, prefs.weeklyReviewMinute, zone)
                if (triggerAt <= nowMillis) {
                    triggerAt = millisOf(nextSunday.plusWeeks(1), prefs.weeklyReviewMinute, zone)
                }
                specs += ReminderSpec(
                    type = ReminderType.DIGEST,
                    refId = DIGEST_WEEKLY,
                    triggerAt = triggerAt,
                    strength = strength,
                    title = "本周回顾",
                    body = "这一周完成了多少，下周怎么安排"
                )
            }
        }

        return specs
            .filter { it.triggerAt > nowMillis }
            .sortedBy { it.triggerAt }
            .distinctBy { it.key }
            .take(MAX_REMINDER_SPECS)
    }

    private fun nextDaily(today: LocalDate, minuteOfDay: Int, nowMillis: Long, zone: ZoneId): Long {
        val todayAt = millisOf(today, minuteOfDay, zone)
        return if (todayAt > nowMillis) todayAt else millisOf(today.plusDays(1), minuteOfDay, zone)
    }

    /**
     * 到点投递前现场校验：数据已经变化（完成 / 删除 / 改期 / 打卡）就不响。
     *
     * 1 分钟容差与 Android `ReminderReceiver.buildSpec` 对齐：重算的触发时刻比 now
     * 晚 1 分钟以上才丢弃，避免闹钟本身的几十毫秒误差误杀。
     *
     * [requireDue] 默认 true；重启恢复旧卡时传 false：卡片已经投递过，只校验实体 / 期次 /
     * 开关是否仍有效，不因「当前时钟看起来还没到点」（时钟被往回调）把有效卡误删。
     * 其它所有调用保持原语义。
     */
    fun validate(
        spec: ReminderSpec,
        nowMillis: Long,
        zone: ZoneId = ZoneId.systemDefault(),
        tasks: List<Merger.Entity> = emptyList(),
        habits: List<Merger.Entity> = emptyList(),
        habitLogs: List<Merger.Entity> = emptyList(),
        memos: List<Merger.Entity> = emptyList(),
        prefs: ReminderPrefs = ReminderPrefs(),
        courses: List<Merger.Entity>? = null,
        occurrences: List<Merger.Entity> = emptyList(),
        requireDue: Boolean = true
    ): ReminderSpec? {
        val today = Instant.ofEpochMilli(nowMillis).atZone(zone).toLocalDate()
        return when (spec.type) {
            ReminderType.TASK -> {
                val task = tasks.firstOrNull { it.id == spec.refId } ?: return null
                val minutes = task.taskReminderMinutes()
                if (minutes < 0) return null
                val occurrenceDay = spec.occurrenceDay
                if (occurrenceDay != null) {
                    // 重复任务的某一期：已有行按状态校验；没有行时必须是仍有效的预测期。
                    val row = TaskReminderForecast.occurrencesOf(task.id, occurrences)
                        .firstOrNull { it.occurrenceEpochDay() == occurrenceDay }
                    val scheduledAt = when {
                        row != null -> {
                            if (row.occurrenceStatus() != RepeatRule.STATUS_PENDING) return null
                            row.occurrenceScheduledAt()
                        }

                        // 今天及以前没有行：应已由对账生成；没有就视为过期/无效（ToA §3.2）。
                        occurrenceDay <= today.toEpochDay() -> return null

                        TaskReminderForecast.isEligibleDay(
                            task, occurrences, occurrenceDay, zone, today.toEpochDay()
                        ) -> TaskReminderForecast.scheduledAt(task, occurrenceDay, zone)

                        else -> return null
                    }
                    val triggerAt = scheduledAt - minutes * 60_000L
                    if (requireDue && triggerAt > nowMillis + 60_000L) return null
                    spec.copy(
                        triggerAt = triggerAt,
                        title = task.stringField("title"),
                        body = taskOccurrenceBody(task, occurrenceDay, scheduledAt, today, zone),
                        occurrenceTaskUuid = task.id
                    )
                } else {
                    // 旧式任务行提醒：任务一旦进入重复/occurrence 语义就由带 occurrenceDay 的 spec 接管。
                    if (task.taskDone()) return null
                    if (task.isRepeatingTask()) return null
                    if (TaskReminderForecast.occurrencesOf(task.id, occurrences).isNotEmpty()) return null
                    val dueAt = task.taskDueAt() ?: return null
                    val triggerAt = dueAt - minutes * 60_000L
                    if (requireDue && triggerAt > nowMillis + 60_000L) return null
                    spec.copy(
                        triggerAt = triggerAt,
                        title = task.stringField("title"),
                        body = taskBody(task, zone)
                    )
                }
            }

            ReminderType.HABIT -> {
                val habit = habits.firstOrNull { it.id == spec.refId } ?: return null
                val minute = habit.habitRemindMinute()
                if (minute == null || minute !in 0..1439) return null
                if (habit.habitArchived() || !isHabitDueOn(habit, today)) return null
                if ((habit.id to today.toEpochDay()) in habitLoggedDays(habitLogs)) return null
                spec.copy(
                    triggerAt = nowMillis,
                    strength = prefs.strength(ReminderType.HABIT),
                    title = "习惯提醒：${habit.habitName()}",
                    body = "今天还没打卡"
                )
            }

            ReminderType.MEMO -> {
                val memo = memos.firstOrNull { it.id == spec.refId } ?: return null
                val remindAt = memo.memoRemindAt() ?: return null
                if (requireDue && remindAt > nowMillis + 60_000L) return null
                spec.copy(
                    triggerAt = remindAt,
                    strength = prefs.strength(ReminderType.MEMO),
                    title = "备忘提醒",
                    body = memo.memoText().replace('\n', ' ').take(60)
                )
            }

            // 课表用挂提醒时的快照；汇总正文现场刷新。
            // 传了 courses 时再核对课程仍存在且未删除（课程删掉后旧提醒不响）；
            // 不传时保持旧行为，只要求快照标题非空。
            ReminderType.COURSE -> {
                if (spec.title.isBlank()) return null
                if (courses != null && courses.none { it.id == spec.refId && !it.deleted }) return null
                spec
            }

            // 汇总：对应子开关关掉或 refId 未知时，在途提醒也不再响。
            ReminderType.DIGEST -> {
                val stillEnabled = when (spec.refId) {
                    DIGEST_EVENING -> prefs.digestEvening
                    DIGEST_MORNING -> prefs.digestMorning
                    DIGEST_WEEKLY -> prefs.weeklyReview
                    else -> return null
                }
                if (!stillEnabled) return null
                spec.copy(
                    strength = prefs.strength(ReminderType.DIGEST),
                    title = spec.title.ifBlank { "汇总提醒" },
                    body = digestBody(spec.refId, tasks, nowMillis, zone)
                )
            }

            // 番茄有独立的状态机与投递路径（对齐 Android onReceive 先分流），这里不查库。
            ReminderType.POMODORO -> spec
        }
    }

    /** 免打扰时段内（支持跨零点，例如 23:00–07:00）；start == end 视为不启用。 */
    fun isQuiet(
        nowMillis: Long,
        zone: ZoneId = ZoneId.systemDefault(),
        prefs: ReminderPrefs = ReminderPrefs()
    ): Boolean {
        if (!prefs.quietEnabled) return false
        val time = Instant.ofEpochMilli(nowMillis).atZone(zone).toLocalTime()
        val minute = time.hour * 60 + time.minute
        val start = prefs.quietStartMinute
        val end = prefs.quietEndMinute
        return if (start <= end) {
            minute in start until end
        } else {
            minute >= start || minute < end
        }
    }

    /**
     * 真正投递时的强度：免打扰把非闹铃降成静默；闹铃不受影响。
     * 汇总永远不升级成闹铃（最高只到提示音）。
     */
    fun effectiveStrength(
        type: ReminderType,
        prefs: ReminderPrefs,
        nowMillis: Long = System.currentTimeMillis(),
        zone: ZoneId = ZoneId.systemDefault()
    ): ReminderStrength {
        var base = prefs.strength(type)
        if (type == ReminderType.DIGEST && base == ReminderStrength.ALARM) {
            base = ReminderStrength.NOTIFICATION
        }
        return if (base != ReminderStrength.ALARM && isQuiet(nowMillis, zone, prefs)) {
            ReminderStrength.SILENT
        } else {
            base
        }
    }

    /** 汇总 refId → 简短标识；非汇总返回 null。 */
    fun digestKeyOf(refId: String): String? = when (refId) {
        DIGEST_EVENING -> "evening"
        DIGEST_MORNING -> "morning"
        DIGEST_WEEKLY -> "weekly"
        else -> null
    }

    /** 汇总正文：按今天的未完成任务数现场生成（桌面端刷新提醒卡时复用）。 */
    fun digestBody(
        refId: String,
        tasks: List<Merger.Entity>,
        nowMillis: Long = System.currentTimeMillis(),
        zone: ZoneId = ZoneId.systemDefault()
    ): String {
        val today = Instant.ofEpochMilli(nowMillis).atZone(zone).toLocalDate()
        val todayLeft = tasks.count { task ->
            !task.taskDone() && task.taskDueAt()?.let {
                Instant.ofEpochMilli(it).atZone(zone).toLocalDate() == today
            } == true
        }
        return when (refId) {
            DIGEST_EVENING ->
                if (todayLeft == 0) "今天的日程都清完了，早点休息"
                else "今天还有 $todayLeft 项没完成"

            DIGEST_MORNING ->
                if (todayLeft == 0) "今天没有安排，可以给自己留点空"
                else "今天有 $todayLeft 项待办，看看先做哪个"

            else -> "这一周过得怎么样？"
        }
    }
}

/**
 * 错过补齐：进程没常驻 / 休眠唤醒后，把「触发时刻已过、还没提醒过」的补出来。
 *
 * 只补最近 6 小时，只覆盖 TASK / HABIT / MEMO；首轮只记账不打扰。
 */
object ReminderCatchUp {

    /** 只补最近 6 小时。 */
    const val LOOKBACK_MILLIS = 6 * 60 * 60 * 1000L

    data class CatchUpPlan(
        /** true = 首轮：调用方应只记账并把 state.catchupReady 置 true，不要弹提醒。 */
        val firstRun: Boolean,
        val lines: List<String>,
        val entries: List<ReminderSpec>,
        val firedUpdates: Map<String, String>
    )

    fun plan(
        nowMillis: Long,
        zone: ZoneId = ZoneId.systemDefault(),
        tasks: List<Merger.Entity> = emptyList(),
        habits: List<Merger.Entity> = emptyList(),
        habitLogs: List<Merger.Entity> = emptyList(),
        memos: List<Merger.Entity> = emptyList(),
        prefs: ReminderPrefs = ReminderPrefs(),
        state: ReminderState = ReminderState(),
        occurrences: List<Merger.Entity> = emptyList()
    ): CatchUpPlan {
        // 总开关关着：什么都不做，也不初始化 catchupReady（否则之后打开会漏掉首轮记账）。
        if (!prefs.enabled) {
            return CatchUpPlan(false, emptyList(), emptyList(), emptyMap())
        }

        val firstRun = !state.catchupReady
        val today = Instant.ofEpochMilli(nowMillis).atZone(zone).toLocalDate()
        val loggedDays = habitLoggedDays(habitLogs)
        val lines = mutableListOf<String>()
        val entries = mutableListOf<ReminderSpec>()
        val firedUpdates = linkedMapOf<String, String>()

        fun inLookback(triggerAt: Long): Boolean =
            triggerAt <= nowMillis && nowMillis - triggerAt <= LOOKBACK_MILLIS

        fun alreadyFired(key: String, value: String): Boolean =
            state.firedValue(key) == value || firedUpdates[key] == value

        fun record(type: ReminderType, refId: String, triggerAt: Long, value: String,
                   title: String, body: String, line: String, occurrenceDay: Long? = null) {
            val key = ReminderSpec(
                type, refId, triggerAt, ReminderStrength.NOTIFICATION,
                occurrenceDay = occurrenceDay
            ).firedKey(snooze = false)
            if (state.hasPendingSnooze(type, refId, nowMillis, occurrenceDay)) return
            if (alreadyFired(key, value)) return
            firedUpdates[key] = value
            if (!firstRun) {
                lines += line
                entries += ReminderSpec(
                    type = type,
                    refId = refId,
                    triggerAt = triggerAt,
                    strength = prefs.strength(type),
                    title = title,
                    body = body,
                    occurrenceDay = occurrenceDay,
                    occurrenceTaskUuid = if (occurrenceDay != null) refId else ""
                )
            }
        }

        if (prefs.enabled(ReminderType.TASK)) {
            val taskById = tasks.associateBy { it.id }
            // 重复任务 / 有 occurrence 历史：只补「今天这一期」，不为未来预测期补。
            occurrences
                .filter {
                    it.isOccurrence() && !it.deleted &&
                        it.occurrenceEpochDay() == today.toEpochDay() &&
                        it.occurrenceStatus() == RepeatRule.STATUS_PENDING &&
                        it.occurrenceTaskUuid() in taskById
                }
                .forEach { row ->
                    val task = taskById[row.occurrenceTaskUuid()] ?: return@forEach
                    val minutes = task.taskReminderMinutes()
                    if (minutes < 0) return@forEach
                    val triggerAt = row.occurrenceScheduledAt() - minutes * 60_000L
                    if (!inLookback(triggerAt)) return@forEach
                    val day = row.occurrenceEpochDay()
                    record(
                        type = ReminderType.TASK,
                        refId = task.id,
                        triggerAt = triggerAt,
                        value = triggerAt.toString(),
                        title = task.stringField("title"),
                        body = taskOccurrenceBody(task, day, row.occurrenceScheduledAt(), today, zone),
                        line = "「${task.stringField("title")}」${timeText(row.occurrenceScheduledAt(), zone)} 开始",
                        occurrenceDay = day
                    )
                }
            val occurrenceTaskIds = occurrences
                .filter { it.isOccurrence() && !it.deleted }
                .mapTo(HashSet()) { it.occurrenceTaskUuid() }
            tasks.filter { !it.taskDone() && it.id !in occurrenceTaskIds }.forEach { task ->
                val dueAt = task.taskDueAt() ?: return@forEach
                val minutes = task.taskReminderMinutes()
                if (minutes < 0) return@forEach
                val triggerAt = dueAt - minutes * 60_000L
                if (!inLookback(triggerAt)) return@forEach
                record(
                    type = ReminderType.TASK,
                    refId = task.id,
                    triggerAt = triggerAt,
                    value = triggerAt.toString(),
                    title = task.stringField("title"),
                    body = taskBody(task, zone),
                    line = "「${task.stringField("title")}」${timeText(dueAt, zone)} 开始"
                )
            }
        }

        if (prefs.enabled(ReminderType.HABIT)) {
            habits.filter { !it.habitArchived() && it.habitRemindMinute() != null }
                .forEach { habit ->
                    val minute = habit.habitRemindMinute() ?: return@forEach
                    if (minute !in 0..1439) return@forEach
                    if (!isHabitDueOn(habit, today)) return@forEach
                    if ((habit.id to today.toEpochDay()) in loggedDays) return@forEach
                    val trigger = millisOf(today, minute, zone)
                    if (!inLookback(trigger)) return@forEach
                    record(
                        type = ReminderType.HABIT,
                        refId = habit.id,
                        triggerAt = trigger,
                        value = today.toEpochDay().toString(),
                        title = "习惯提醒：${habit.habitName()}",
                        body = "今天还没打卡",
                        line = "习惯「${habit.habitName()}」还没打卡"
                    )
                }
        }

        if (prefs.enabled(ReminderType.MEMO)) {
            memos.forEach { memo ->
                val remindAt = memo.memoRemindAt() ?: return@forEach
                if (!inLookback(remindAt)) return@forEach
                val short = memo.memoText().replace('\n', ' ').take(20)
                record(
                    type = ReminderType.MEMO,
                    refId = memo.id,
                    triggerAt = remindAt,
                    value = remindAt.toString(),
                    title = "备忘提醒",
                    body = memo.memoText().replace('\n', ' ').take(60),
                    line = "备忘「$short」"
                )
            }
        }

        return if (firstRun) {
            CatchUpPlan(true, emptyList(), emptyList(), firedUpdates)
        } else {
            CatchUpPlan(false, lines, entries, firedUpdates)
        }
    }

    /** 把 plan 的记账结果写回 state；首轮同时完成初始化。 */
    fun recordCatchUp(plan: CatchUpPlan, state: ReminderState) {
        plan.firedUpdates.forEach { (key, value) -> state.markFired(key, value) }
        if (plan.firstRun) state.catchupReady = true
    }
}
