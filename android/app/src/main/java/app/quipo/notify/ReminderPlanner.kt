package app.quipo.notify

import app.quipo.data.Course
import app.quipo.data.Habit
import app.quipo.data.HabitLog
import app.quipo.data.Memo
import app.quipo.data.Task
import app.quipo.data.TaskOccurrence
import app.quipo.domain.DateLabels
import app.quipo.domain.RepeatRules
import app.quipo.domain.TimetableSettings
import app.quipo.domain.isDueOn
import app.quipo.domain.occurrencesOn
import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.temporal.TemporalAdjusters

/**
 * 提醒规划器：把「任务 / 习惯 / 备忘 / 课表 / 汇总」算成未来 7 天内要挂的闹钟列表。
 *
 * 纯函数（只依赖入参 + 传进来的 now 和时区），可以单测。真正的挂闹钟在 [ReminderScheduler]。
 */
object ReminderPlanner {

    /** 往后规划多少天。 */
    const val WINDOW_DAYS = 7L

    fun plan(
        nowMillis: Long,
        zone: ZoneId = ZoneId.systemDefault(),
        tasks: List<Task> = emptyList(),
        habits: List<Habit> = emptyList(),
        habitLogs: List<HabitLog> = emptyList(),
        memos: List<Memo> = emptyList(),
        courses: List<Course> = emptyList(),
        timetable: TimetableSettings = TimetableSettings(),
        prefs: ReminderPrefsSnapshot? = null,
        occurrences: List<TaskOccurrence> = emptyList()
    ): List<ReminderSpec> {
        val effectivePrefs = prefs ?: allEnabledPrefs()
        if (!effectivePrefs.enabled) return emptyList()

        val now = Instant.ofEpochMilli(nowMillis)
        val today = now.atZone(zone).toLocalDate()
        val windowEndMillis = nowMillis + WINDOW_DAYS * 24 * 60 * 60 * 1000
        val loggedDays = habitLogs.map { it.habitId to it.epochDay }.toHashSet()

        val specs = mutableListOf<ReminderSpec>()

        fun withinWindow(triggerAt: Long): Boolean = triggerAt > nowMillis && triggerAt <= windowEndMillis

        fun millisOf(date: LocalDate, minuteOfDay: Int): Long =
            date.atTime(LocalTime.of(minuteOfDay / 60, minuteOfDay % 60))
                .atZone(zone).toInstant().toEpochMilli()

        // ---------- 日程 ----------
        if (effectivePrefs.enabled(ReminderType.TASK)) {
            val taskById = tasks.associateBy { it.id }
            val occurrencesByTask = occurrences.groupBy { it.taskId }
            val occurrenceTaskIds = occurrencesByTask.keys
            val todayEpochDay = today.toEpochDay()

            fun occurrenceSpec(
                task: Task,
                epochDay: Long,
                scheduledAt: Long,
                taskUuid: String
            ): ReminderSpec {
                val occurrenceDate = LocalDate.ofEpochDay(epochDay)
                return ReminderSpec(
                    type = ReminderType.TASK,
                    refId = task.id,
                    triggerAt = scheduledAt - task.reminderMinutes * 60_000L,
                    strength = effectivePrefs.strength(ReminderType.TASK),
                    title = task.title,
                    body = buildString {
                        if (occurrenceDate != today) {
                            append("${occurrenceDate.monthValue}月${occurrenceDate.dayOfMonth}日 ")
                        }
                        append(DateLabels.time(scheduledAt))
                        append(
                            if (task.reminderMinutes == 0) " 开始"
                            else " 开始 · 还有 ${task.reminderMinutes} 分钟"
                        )
                        if (task.notes.isNotBlank()) append(" · ").append(task.notes.take(40))
                    },
                    occurrenceDay = epochDay,
                    occurrenceTaskUuid = taskUuid
                )
            }

            /*
             * a) 已落库的 PENDING occurrence 优先（ToA §3.1）：
             * - DONE / SKIPPED 不排；
             * - 早于今天的积压期不再重复提醒；今天及未来的期正常排；
             * - 用行上的 scheduledAt；身份带上 occurrenceDay，同一任务不同日期互不覆盖。
             */
            occurrences
                .filter {
                    it.taskId in taskById &&
                        it.status == TaskOccurrence.STATUS_PENDING &&
                        it.epochDay >= todayEpochDay
                }
                .sortedBy { it.scheduledAt }
                .forEach { occurrence ->
                    val task = taskById[occurrence.taskId] ?: return@forEach
                    if (task.reminderMinutes < 0) return@forEach
                    val triggerAt = occurrence.scheduledAt - task.reminderMinutes * 60_000L
                    if (!withinWindow(triggerAt)) return@forEach
                    specs += occurrenceSpec(task, occurrence.epochDay, occurrence.scheduledAt, occurrence.taskUuid)
                }

            /*
             * b) 有效重复任务：对「没有行」的日期用规则预测（不落库）。
             * 任务行 done=true 不代表系列结束（刚完成当前期、下一期还没生成），仍要预测下一期；
             * 只有停止重复（repeatMode=NONE）才不预测。DONE/SKIPPED 的日期因已有行被跳过。
             */
            tasks
                .filter {
                    RepeatRules.isEffectivelyRepeating(it) &&
                        it.reminderMinutes >= 0
                }
                .forEach { task ->
                    val rows = occurrencesByTask[task.id].orEmpty()
                    val existingDays = rows.map { it.epochDay }.toSet()
                    val reminderMillis = task.reminderMinutes * 60_000L
                    // 只看窗口内可能触发的日期：triggerAt = scheduledAt - reminder。
                    val horizonEpochDay =
                        RepeatRules.epochDayOf(windowEndMillis + reminderMillis, zone) + 1
                    RepeatRules.predictedEpochDays(
                        task = task,
                        existingEpochDays = existingDays,
                        throughEpochDay = horizonEpochDay,
                        todayEpochDay = todayEpochDay,
                        zone = zone
                    ).forEach { epochDay ->
                        val scheduledAt = RepeatRules.scheduledAt(epochDay, task, zone)
                        if (!withinWindow(scheduledAt - reminderMillis)) return@forEach
                        specs += occurrenceSpec(task, epochDay, scheduledAt, task.uuid)
                    }
                }

            // c) 普通任务（非重复且没有 occurrence 历史）沿用任务行提醒，兼容旧数据。
            tasks.filter {
                !it.done && it.id !in occurrenceTaskIds &&
                    !RepeatRules.isEffectivelyRepeating(it)
            }.forEach { task ->
                val dueAt = task.dueAt ?: return@forEach
                if (task.reminderMinutes < 0) return@forEach
                val triggerAt = dueAt - task.reminderMinutes * 60_000L
                if (!withinWindow(triggerAt)) return@forEach
                specs += ReminderSpec(
                    type = ReminderType.TASK,
                    refId = task.id,
                    triggerAt = triggerAt,
                    strength = effectivePrefs.strength(ReminderType.TASK),
                    title = task.title,
                    body = buildString {
                        append(DateLabels.time(dueAt))
                        append(if (task.reminderMinutes == 0) " 开始" else " 开始 · 还有 ${task.reminderMinutes} 分钟")
                        if (task.notes.isNotBlank()) append(" · ").append(task.notes.take(40))
                    }
                )
            }
        }

        // ---------- 习惯：每个习惯只排「下一次」，响过之后再对账排下一次 ----------
        if (effectivePrefs.enabled(ReminderType.HABIT)) {
            habits.filter { !it.archived && it.remindMinute != null }.forEach { habit ->
                val minuteOfDay = habit.remindMinute ?: return@forEach
                var date = today
                var guard = 0
                var triggerAt = -1L
                while (guard <= WINDOW_DAYS.toInt()) {
                    if (habit.isDueOn(date) && (habit.id to date.toEpochDay()) !in loggedDays) {
                        val candidate = millisOf(date, minuteOfDay)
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
                    strength = effectivePrefs.strength(ReminderType.HABIT),
                    title = "习惯提醒：${habit.name}",
                    body = "该打卡了，点开记一下"
                )
            }
        }

        // ---------- 备忘 ----------
        if (effectivePrefs.enabled(ReminderType.MEMO)) {
            memos.filter { it.remindAt != null }.forEach { memo ->
                val remindAt = memo.remindAt ?: return@forEach
                if (!withinWindow(remindAt)) return@forEach
                specs += ReminderSpec(
                    type = ReminderType.MEMO,
                    refId = memo.id,
                    triggerAt = remindAt,
                    strength = effectivePrefs.strength(ReminderType.MEMO),
                    title = "备忘提醒",
                    body = memo.text.replace('\n', ' ').take(60)
                )
            }
        }

        // ---------- 课表 ----------
        if (effectivePrefs.enabled(ReminderType.COURSE) && courses.isNotEmpty()) {
            (0..WINDOW_DAYS).map { today.plusDays(it) }.forEach { date ->
                occurrencesOn(timetable, courses, date).forEach { occurrence ->
                    val minuteOfDay = occurrence.startMinute - effectivePrefs.courseMinutes
                    if (minuteOfDay < 0) return@forEach
                    val triggerAt = millisOf(date, minuteOfDay)
                    if (!withinWindow(triggerAt)) return@forEach
                    specs += ReminderSpec(
                        type = ReminderType.COURSE,
                        refId = occurrence.courseId,
                        triggerAt = triggerAt,
                        strength = effectivePrefs.strength(ReminderType.COURSE),
                        // 同一门课一周可能上多次：用"这一分钟的槽位"区分，避免互相覆盖
                        slot = (triggerAt / 60_000L) % 100_000L,
                        title = "${occurrence.name} · ${occurrence.periodLabel}",
                        body = buildString {
                            append("${DateLabels.weekday(date)} ${occurrence.timeText} 上课")
                            if (occurrence.room.isNotBlank()) append(" · ").append(occurrence.room)
                        }
                    )
                }
            }
        }

        // ---------- 汇总 ----------
        if (effectivePrefs.enabled(ReminderType.DIGEST)) {
            val digestStrength = effectivePrefs.strength(ReminderType.DIGEST)
            if (effectivePrefs.digestEvening) {
                specs += ReminderSpec(
                    type = ReminderType.DIGEST,
                    refId = DIGEST_EVENING,
                    triggerAt = nextDaily(today, effectivePrefs.digestEveningMinute, nowMillis, zone),
                    strength = digestStrength,
                    title = "晚间盘点",
                    body = "看看今天还有哪些没完成"
                )
            }
            if (effectivePrefs.digestMorning) {
                specs += ReminderSpec(
                    type = ReminderType.DIGEST,
                    refId = DIGEST_MORNING,
                    triggerAt = nextDaily(today, effectivePrefs.digestMorningMinute, nowMillis, zone),
                    strength = digestStrength,
                    title = "今天安排",
                    body = "看一下今天的日程和课表"
                )
            }
            if (effectivePrefs.weeklyReview) {
                val nextSunday = today.with(TemporalAdjusters.nextOrSame(DayOfWeek.SUNDAY))
                var triggerAt = millisOf(nextSunday, effectivePrefs.weeklyReviewMinute)
                if (triggerAt <= nowMillis) {
                    triggerAt = millisOf(nextSunday.plusWeeks(1), effectivePrefs.weeklyReviewMinute)
                }
                specs += ReminderSpec(
                    type = ReminderType.DIGEST,
                    refId = DIGEST_WEEKLY,
                    triggerAt = triggerAt,
                    strength = digestStrength,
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
        fun at(date: LocalDate): Long = date.atTime(LocalTime.of(minuteOfDay / 60, minuteOfDay % 60))
            .atZone(zone).toInstant().toEpochMilli()
        val todayAt = at(today)
        return if (todayAt > nowMillis) todayAt else at(today.plusDays(1))
    }

    private fun allEnabledPrefs(): ReminderPrefsSnapshot = ReminderPrefsSnapshot(
        enabled = true,
        typeEnabled = ReminderType.entries.associateWith { true },
        typeStrength = ReminderType.entries.associateWith { ReminderStrength.NOTIFICATION },
        courseMinutes = 10,
        digestEvening = true,
        digestEveningMinute = 21 * 60,
        digestMorning = false,
        digestMorningMinute = 8 * 60,
        weeklyReview = false,
        weeklyReviewMinute = 20 * 60
    )

    const val DIGEST_EVENING = 0L
    const val DIGEST_MORNING = -1L
    const val DIGEST_WEEKLY = -2L

    /** 汇总的 refId → 文案，通知点击/动作里复用。 */
    fun digestKeyOf(refId: Long): String? = when (refId) {
        DIGEST_EVENING -> "evening"
        DIGEST_MORNING -> "morning"
        DIGEST_WEEKLY -> "weekly"
        else -> null
    }

}
