package app.quipo.notify

import android.content.Context
import app.quipo.data.AppDatabase
import app.quipo.data.HabitLog
import app.quipo.domain.isCheckableOn
import app.quipo.data.TaskRepository
import app.quipo.domain.PomodoroAutoPause
import java.time.LocalDate
import java.time.ZoneId

/**
 * 提醒上的动作（完成 / 打卡 / 知道了）真正落到数据上的地方。
 *
 * 通知按钮会在广播里调这里，所以不依赖界面是否在前台。
 */
object ReminderActions {

    /**
     * 通知上的「完成」。
     *
     * @param occurrenceDay 重复任务的期（epochDay）：只完成这一期，且仅当它仍为 PENDING；
     *        不自动跳过其它积压。普通任务/旧通知为 null，沿用原逻辑。
     */
    suspend fun done(
        context: Context,
        type: ReminderType,
        refId: Long,
        occurrenceDay: Long? = null
    ) {
        val db = AppDatabase.get(context)
        when (type) {
            ReminderType.TASK -> {
                val repository = TaskRepository(db.taskDao(), db)
                if (occurrenceDay != null) {
                    /*
                     * ToA §3.3：只作用于通知携带的那一期，先对账/ensure。
                     * - 已有 PENDING 行：直接完成；
                     * - 有效未来预测期（无行）：先物化该期 PENDING，再完成；
                     * - DONE/SKIPPED/已过期/规则已停：幂等无操作，不改其它行。
                     */
                    val now = System.currentTimeMillis()
                    val zone = ZoneId.systemDefault()
                    val target = ReminderOccurrenceTargets.resolve(
                        db.taskDao(), refId, occurrenceDay, now, zone
                    )
                    val completed = when (target?.state) {
                        ReminderOccurrenceState.PENDING ->
                            repository.completeOccurrence(refId, target.epochDay, now, zone)
                        ReminderOccurrenceState.PREDICTED -> {
                            // 核心 ensureOccurrence：只物化该期 PENDING（不跳其它、不生成未来序列），
                            // 随后 completeOccurrence 统一处理任务行镜像。
                            val materialized = repository.ensureOccurrence(
                                refId, target.epochDay, now, zone
                            )
                            if (materialized != null) {
                                repository.completeOccurrence(refId, materialized.epochDay, now, zone)
                            } else null
                        }
                        else -> null
                    }
                    if (completed?.completedOccurrence != null) {
                        PomodoroAutoPause.onTaskCompleted(refId)
                    }
                } else {
                    val task = db.taskDao().getTask(refId)
                    if (task != null && !task.done) {
                        repository.setDone(task, true)
                        PomodoroAutoPause.onTaskCompleted(refId)
                    }
                }
            }

            ReminderType.HABIT -> {
                val habit = db.habitDao().findHabit(refId)
                val today = app.quipo.domain.Today.today.value
                if (habit != null && habit.isCheckableOn(today, today)) {
                    db.habitDao().addLog(
                        HabitLog(habitId = refId, epochDay = today.toEpochDay())
                    )
                }
            }

            ReminderType.MEMO -> {
                val memo = db.habitDao().findMemo(refId)
                if (memo != null) {
                    db.habitDao().upsertMemo(memo.copy(remindAt = null))
                }
            }

            else -> Unit
        }
    }

    /**
     * 通知「稍后」的目标是否仍合法（ToA §3.3）：有效 PENDING 行或有效未来预测期。
     *
     * 不落库（预测期只校验）；DONE/SKIPPED、规则已停/改期不匹配、过期无行都返回 false，
     * 调用方应静默丢弃本次稍后。
     */
    suspend fun canSnooze(
        context: Context,
        type: ReminderType,
        refId: Long,
        occurrenceDay: Long?
    ): Boolean {
        if (occurrenceDay == null) return true
        if (type != ReminderType.TASK) return true
        val db = AppDatabase.get(context)
        val now = System.currentTimeMillis()
        val target = ReminderOccurrenceTargets.resolve(
            db.taskDao(), refId, occurrenceDay, now, ZoneId.systemDefault()
        ) ?: return false
        if (target.task.reminderMinutes < 0) return false
        return target.state == ReminderOccurrenceState.PENDING ||
            target.state == ReminderOccurrenceState.PREDICTED
    }

    /** 关掉提醒但不动数据（例如闹铃上的"关闭"）。 */
    suspend fun silentDismiss(context: Context, type: ReminderType, refId: Long) {
        if (type == ReminderType.MEMO) {
            val db = AppDatabase.get(context)
            val memo = db.habitDao().findMemo(refId)
            if (memo != null) db.habitDao().upsertMemo(memo.copy(remindAt = null))
        }
    }
}
