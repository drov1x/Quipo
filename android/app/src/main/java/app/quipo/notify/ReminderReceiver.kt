package app.quipo.notify

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import app.quipo.data.AppDatabase
import app.quipo.data.TimetablePrefs
import app.quipo.domain.isDueOn
import app.quipo.domain.occurrencesOn
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import java.time.LocalDate
import java.time.ZoneId

/**
 * 闹钟到点 → 现读数据库 → 判断还该不该提醒 → 投递（静默/提示音/闹铃）→ 重新对账。
 *
 * 为什么每次都重读：闹钟是几天前挂的，期间标题/时间/完成状态都可能变了；
 * 只带 id 进来、内容现场取，才不会出现"通知还是旧标题"或"这条早完成了还提醒"。
 */
class ReminderReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val typeName = intent.getStringExtra(EXTRA_TYPE) ?: return
        val type = ReminderType.entries.firstOrNull { it.name == typeName } ?: return
        Log.i(TAG, "收到闹钟 type=$typeName 额外=${intent.extras?.keySet()?.joinToString(",")}")

        // 番茄钟走单独通道：
        // - 带 token：只是"这一轮结束"的信号，内容在 PomodoroAlarmHandler 里处理；
        // - 不带 token：番茄提醒通知上的「稍后」，只把同一条提醒延后重发，
        //   不落库、不推进番茄状态机（见 handlePomodoroSnooze）。
        if (type == ReminderType.POMODORO) {
            val token = intent.getStringExtra(EXTRA_TOKEN)
            if (token != null) {
                val pending = goAsync()
                CoroutineScope(Dispatchers.IO).launch {
                    try {
                        PomodoroAlarmHandler.handle(context, token)
                    } catch (t: Throwable) {
                        Log.w(TAG, "处理番茄钟闹钟失败", t)
                    } finally {
                        pending?.finish()
                    }
                }
                return
            }
            handlePomodoroSnooze(context, intent)
            return
        }

        val refId = intent.getLongExtra(EXTRA_REF_ID, -1L)
        if (refId == -1L) return
        val occurrenceDay = intent.getLongExtra(EXTRA_OCCURRENCE_DAY, Long.MIN_VALUE)
            .takeIf { it != Long.MIN_VALUE }

        val pendingResult = goAsync()
        CoroutineScope(Dispatchers.IO).launch {
            try {
                val spec = buildSpec(context, type, refId, intent, occurrenceDay)
                if (spec == null) {
                    Log.i(TAG, "跳过 type=$type refId=$refId（数据已不成立或还没到时间）")
                    if (type == ReminderType.COURSE) {
                        // F09 A2：课程已删/改课/周次不再覆盖时，旧闹钟不能留下旧通知，
                        // 并立即对账把当前课表重新排好（失效的这一条不会再挂）。
                        val triggerAt = intent.getLongExtra(EXTRA_TRIGGER_AT, 0L)
                        val slot = if (triggerAt > 0L) (triggerAt / 60_000L) % 100_000L else 0L
                        ReminderScheduler.cancelNotification(
                            context,
                            ReminderSpec(type, refId, triggerAt, ReminderStrength.NOTIFICATION, slot = slot).requestCode
                        )
                        ReminderScheduler.reconcile(context)
                    }
                    return@launch
                }
                val isSnooze = intent.getBooleanExtra(EXTRA_SNOOZE, false)
                val dedupKey = firedKeyFor(type, refId, occurrenceDay, snooze = isSnooze)
                val scheduledValue = intent.getLongExtra(EXTRA_TRIGGER_AT, spec.triggerAt).toString()
                /*
                 * 同一档只发一次（稍后的重复闹钟/重排不会重复弹）。
                 *
                 * 稍后提醒用单独的 dedup key，绝不能用"稍后的触发时刻"覆盖原提醒的 firedValue：
                 * 原提醒的 firedValue 是 [ReminderCatchUp] 判断"是否已经提醒过"的依据，
                 * 被覆盖后下次启动 catch-up 会再报一次「错过」。
                 */
                val firedValue = if (isSnooze) {
                    scheduledValue
                } else {
                    canonicalFiredValue(type, spec, scheduledValue)
                }
                if (ReminderPrefs.firedValue(context, dedupKey) == firedValue) return@launch

                Log.i(TAG, "到点 type=$type refId=$refId 应提醒=${spec.title}")
                val delivered = ReminderScheduler.deliver(context, spec)
                Log.i(TAG, "投递 type=$type 结果=$delivered")
                if (delivered) {
                    if (isSnooze) {
                        /*
                         * 稍后提醒响过：把原提醒的 fired 记录按规范值补写（幂等），
                         * 兼容旧版本已经把 firedValue 覆盖成"稍后时间"、升级后 catch-up 会误报「错过」的设备。
                         * 只对日程/备忘做：它们的规范值是原计划触发时刻（与"今天"无关）；
                         * 习惯的规范值是"当天 epochDay"，跨零点稍后时不能按今天重写，否则会误伤新一天的提醒。
                         * 同时从"稍后列表"里删掉，避免下次对账又挂一次。
                         */
                        if (type == ReminderType.TASK || type == ReminderType.MEMO) {
                                ReminderPrefs.markFired(
                                    context,
                                    firedKeyFor(type, refId, occurrenceDay, snooze = false),
                                    canonicalFiredValue(type, spec, scheduledValue)
                                )
                        }
                    }
                    ReminderPrefs.markFired(context, dedupKey, firedValue)
                    if (isSnooze) {
                        // 与对账/挂稍后共用同一把锁：对账的「读 snoozes → 过滤 → 写回」不能把刚移除的稍后项写回来
                        ReminderScheduler.withSnoozeLock {
                            ReminderPrefs.removeSnooze(context, type, refId, occurrenceDay)
                        }
                    }
                }
                // 习惯/汇总这类是"下一次"式的重复提醒，响过要立刻排下一次
                ReminderScheduler.reconcile(context)
            } catch (t: Throwable) {
                Log.w(TAG, "处理提醒失败", t)
            } finally {
                pendingResult?.finish()
            }
        }
    }

    /**
     * 番茄提醒通知上的「稍后」：无 token 的 POMODORO 广播。
     *
     * 只把同一条标题/正文重新展示一次（走 [ReminderScheduler.showPomodoro] 的 POMODORO 通知路径），
     * 不写数据库、不推进番茄状态机；响过之后从稍后列表里删掉。真正的"这一轮结束"信号仍然带 token，
     * 走 [PomodoroAlarmHandler]，两条路径互不干扰。
     */
    private fun handlePomodoroSnooze(context: Context, intent: Intent) {
        val title = intent.getStringExtra(EXTRA_TITLE).orEmpty()
        val body = intent.getStringExtra(EXTRA_BODY).orEmpty()
        if (title.isBlank() && body.isBlank()) {
            Log.i(TAG, "忽略没有内容的番茄稍后提醒")
            return
        }
        val pending = goAsync()
        CoroutineScope(Dispatchers.IO).launch {
            try {
                val scheduledAt = intent.getLongExtra(EXTRA_TRIGGER_AT, 0L)
                val dedupKey = firedKeyFor(ReminderType.POMODORO, 0L, null, snooze = true)
                val value = scheduledAt.toString()
                if (scheduledAt > 0L && ReminderPrefs.firedValue(context, dedupKey) == value) {
                    Log.i(TAG, "番茄稍后提醒已经发过，跳过")
                    return@launch
                }
                val shown = ReminderScheduler.showPomodoro(
                    context,
                    title.ifBlank { "番茄钟" },
                    body
                )
                if (shown) {
                    if (scheduledAt > 0L) ReminderPrefs.markFired(context, dedupKey, value)
                    ReminderScheduler.withSnoozeLock {
                        ReminderPrefs.removeSnooze(context, ReminderType.POMODORO, 0L)
                    }
                } else if (!ReminderScheduler.pomodoroRemindersEnabled(context)) {
                    // F09 A3：番茄提醒已关闭：不再保留稍后项，避免下次对账又把它挂回来。
                    ReminderScheduler.withSnoozeLock {
                        ReminderPrefs.removeSnooze(context, ReminderType.POMODORO, 0L)
                    }
                }
            } catch (t: Throwable) {
                Log.w(TAG, "处理番茄稍后提醒失败", t)
            } finally {
                pending?.finish()
            }
        }
    }

    /**
     * fired 去重 key：原提醒用 `TYPE:refId`；稍后提醒用 `TYPE:refId:snooze` 单独记账，
     * 这样稍后既不会覆盖原提醒的 fired 记录，又能对重复广播去重。
     */
    private fun firedKeyFor(
        type: ReminderType,
        refId: Long,
        occurrenceDay: Long?,
        snooze: Boolean
    ): String {
        val base = if (occurrenceDay != null) {
            "${type.name}:$refId:o$occurrenceDay"
        } else {
            "${type.name}:$refId"
        }
        return if (snooze) "$base:snooze" else base
    }

    /**
     * 与 [ReminderCatchUp] 对齐的"这条提醒已经提醒过"的规范值：
     * 日程 / 备忘 = 计划触发时刻（不是稍后的时间）、习惯 = 当天 epochDay；
     * 其余类型（课表 / 汇总 / 番茄）不参与错过补齐，用本次闹钟的触发时刻即可。
     */
    private fun canonicalFiredValue(
        type: ReminderType,
        spec: ReminderSpec,
        scheduledValue: String
    ): String = when (type) {
        ReminderType.TASK, ReminderType.MEMO -> spec.triggerAt.toString()
        ReminderType.HABIT -> LocalDate.now().toEpochDay().toString()
        else -> scheduledValue
    }

    /** 现场读库，生成真正要投递的 spec；数据已经不成立时返回 null。 */
    internal suspend fun buildSpec(
        context: Context,
        type: ReminderType,
        refId: Long,
        intent: Intent,
        occurrenceDay: Long? = null
    ): ReminderSpec? {
        val db = AppDatabase.get(context)
        val strength = ReminderStrength.of(intent.getIntExtra(EXTRA_STRENGTH, 1))
        val fallbackTitle = intent.getStringExtra(EXTRA_TITLE).orEmpty()
        val fallbackBody = intent.getStringExtra(EXTRA_BODY).orEmpty()
        val now = System.currentTimeMillis()

        // 测试提醒：不查库，直接用挂闹钟时带的内容
        if (intent.getBooleanExtra(EXTRA_TEST, false)) {
            return ReminderSpec(
                type = type,
                refId = refId,
                triggerAt = System.currentTimeMillis(),
                strength = strength,
                title = fallbackTitle,
                body = fallbackBody,
                test = true
            )
        }

        return when (type) {
            ReminderType.TASK -> {
                val task = db.taskDao().getTask(refId) ?: return null
                if (occurrenceDay != null) {
                    /*
                     * 重复任务（ToA §3.2）：先对账该任务（补齐 ≤ 今天 的期），再按目标 epochDay 判定。
                     * - 已有行：仅 PENDING 才响，DONE/SKIPPED 静默；
                     * - 无行且是未来有效预测期：正常响；
                     * - 无行且已过期/规则已停/改期不再匹配：静默丢弃。
                     */
                    val target = ReminderOccurrenceTargets.resolve(
                        db.taskDao(),
                        refId,
                        occurrenceDay,
                        now,
                        ZoneId.systemDefault()
                    ) ?: return null
                    if (target.state != ReminderOccurrenceState.PENDING &&
                        target.state != ReminderOccurrenceState.PREDICTED
                    ) {
                        return null
                    }
                    // 任务/规则被改期：旧闹钟到点不该再响（新的时间由对账重排）
                    val triggerAt = target.scheduledAt - task.reminderMinutes * 60_000L
                    if (triggerAt > now + 60_000L) return null
                    ReminderSpec(
                        type = type,
                        refId = refId,
                        triggerAt = triggerAt,
                        strength = strength,
                        title = task.title,
                        body = fallbackBody,
                        occurrenceDay = target.epochDay,
                        occurrenceTaskUuid = target.taskUuid
                    )
                } else {
                    if (task.done) return null
                    val dueAt = task.dueAt ?: return null
                    // 任务被改期了：旧闹钟到点不该再响（新的到期时间会由对账重排）
                    val triggerAt = dueAt - task.reminderMinutes * 60_000L
                    if (triggerAt > now + 60_000L) return null
                    ReminderSpec(
                        type = type,
                        refId = refId,
                        triggerAt = triggerAt,
                        strength = strength,
                        title = task.title,
                        body = fallbackBody
                    )
                }
            }

            ReminderType.HABIT -> {
                val habit = db.habitDao().findHabit(refId) ?: return null
                if (habit.archived || !habit.isDueOn(LocalDate.now())) return null
                val today = LocalDate.now().toEpochDay()
                val logged = db.habitDao().allLogs().any { it.habitId == refId && it.epochDay == today }
                if (logged) return null
                ReminderSpec(
                    type = type,
                    refId = refId,
                    triggerAt = System.currentTimeMillis(),
                    strength = ReminderPrefs.strength(context, type),
                    title = "习惯提醒：${habit.name}",
                    body = "今天还没打卡"
                )
            }

            ReminderType.MEMO -> {
                val memo = db.habitDao().findMemo(refId) ?: return null
                val remindAt = memo.remindAt ?: return null
                if (remindAt > now + 60_000L) return null
                ReminderSpec(
                    type = type,
                    refId = refId,
                    triggerAt = remindAt,
                    strength = ReminderPrefs.strength(context, type),
                    title = "备忘提醒",
                    body = memo.text.replace('\n', ' ').take(60)
                )
            }

            ReminderType.COURSE -> {
                // 课程内容仍用挂闹钟时的快照；但先按与 Planner 同源的现读数据确认
                // 这门课还在、这一分钟的触发仍对应当前节次，避免已删/改课/停用后旧闹钟乱响。
                if (fallbackTitle.isBlank()) return null
                val scheduledTriggerAt = intent.getLongExtra(EXTRA_TRIGGER_AT, 0L)
                if (!courseTriggerStillValid(context, db, refId, scheduledTriggerAt)) return null
                ReminderSpec(
                    type = type,
                    refId = refId,
                    triggerAt = System.currentTimeMillis(),
                    strength = strength,
                    title = fallbackTitle,
                    body = fallbackBody
                )
            }

            ReminderType.DIGEST -> {
                ReminderSpec(
                    type = type,
                    refId = refId,
                    triggerAt = System.currentTimeMillis(),
                    strength = ReminderPrefs.strength(context, type),
                    title = fallbackTitle.ifBlank { "汇总提醒" },
                    body = digestBody(context, refId, fallbackBody)
                )
            }

            ReminderType.POMODORO -> null
        }
    }

    /**
     * 课程到点校验（F09 A2）。
     *
     * 用当前课程行 + 当前课表设置重新展开触发日那天的节次：
     * - 课程已删除 / 周次不再覆盖 / 学期外 / 星期改掉 → 没有任何 occurrence，失效；
     * - 当前节次开始时间与提醒提前量算出的触发分钟必须等于挂闹钟时记录的触发分钟，
     *   改课时间/改提前量后旧闹钟失效（新的会由对账重排）。
     *
     * 用闹钟记录的触发时刻比较，而不是 `now`：Doze/锁屏导致几十秒到几分钟的调度延迟时，
     * 合法提醒仍然匹配，不会因为"已经过了几分钟"被误丢。
     */
    private suspend fun courseTriggerStillValid(
        context: Context,
        db: AppDatabase,
        courseId: Long,
        scheduledTriggerAt: Long
    ): Boolean {
        val course = db.taskDao().allCourses().firstOrNull { it.id == courseId } ?: return false
        val timetable = TimetablePrefs.load(context)
        val triggerDate: LocalDate
        val triggerMinute: Int
        if (scheduledTriggerAt > 0L) {
            val local = java.time.Instant.ofEpochMilli(scheduledTriggerAt).atZone(ZoneId.systemDefault())
            triggerDate = local.toLocalDate()
            triggerMinute = local.hour * 60 + local.minute
        } else {
            // 旧版本闹钟没带触发时刻：只校验今天仍有这门课，不按 now 误杀延迟到的合法提醒。
            triggerDate = LocalDate.now()
            triggerMinute = -1
        }
        val occurrences = occurrencesOn(timetable, listOf(course), triggerDate)
        if (occurrences.isEmpty()) return false
        if (triggerMinute < 0) return true
        val courseMinutes = ReminderPrefs.courseMinutes(context)
        return occurrences.any { it.startMinute - courseMinutes == triggerMinute }
    }

    private suspend fun digestBody(context: Context, refId: Long, fallback: String): String {
        return when (refId) {
            ReminderPlanner.DIGEST_EVENING -> {
                val tasks = AppDatabase.get(context).taskDao().pendingTasks()
                val today = LocalDate.now()
                val todayLeft = tasks.count { task ->
                    task.dueAt != null && app.quipo.domain.DateLabels.toDate(task.dueAt) == today
                }
                if (todayLeft == 0) "今天的日程都清完了，早点休息" else "今天还有 $todayLeft 项没完成"
            }

            ReminderPlanner.DIGEST_MORNING -> {
                val tasks = AppDatabase.get(context).taskDao().pendingTasks()
                val today = LocalDate.now()
                val todayCount = tasks.count { task ->
                    task.dueAt != null && app.quipo.domain.DateLabels.toDate(task.dueAt) == today
                }
                if (todayCount == 0) "今天没有安排，可以给自己留点空" else "今天有 $todayCount 项待办，看看先做哪个"
            }

            else -> fallback.ifBlank { "这一周过得怎么样？" }
        }
    }

    companion object {
        const val EXTRA_TYPE = "extra_reminder_type"
        const val EXTRA_REF_ID = "extra_reminder_ref_id"
        const val EXTRA_TITLE = "extra_reminder_title"
        const val EXTRA_BODY = "extra_reminder_body"
        const val EXTRA_STRENGTH = "extra_reminder_strength"
        const val EXTRA_TRIGGER_AT = "extra_reminder_trigger_at"
        const val EXTRA_TEST = "extra_reminder_test"
        const val EXTRA_TOKEN = "extra_pomodoro_token"
        const val EXTRA_SNOOZE = "extra_reminder_snooze"
        const val EXTRA_OCCURRENCE_DAY = "extra_occurrence_day"
        const val EXTRA_OCCURRENCE_TASK_UUID = "extra_occurrence_task_uuid"
        private const val TAG = "ReminderReceiver"
    }
}
