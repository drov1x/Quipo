package app.quipo.notify

import app.quipo.data.Task
import app.quipo.data.TaskDao
import app.quipo.data.TaskOccurrence
import app.quipo.data.TaskRepository
import app.quipo.domain.RepeatRules
import java.time.ZoneId

/** 到点/动作时解析出的目标期状态。 */
enum class ReminderOccurrenceState {
    PENDING,
    DONE,
    SKIPPED,

    /** 无行、但仍是未来有效预测期（仅内存，未落库）。 */
    PREDICTED
}

/**
 * 提醒到点 / 通知动作的目标期解析与物化。
 *
 * 统一顺序（toA §3.2/§3.3）：先对账（生成 ≤ 今天 的期，幂等、失败不崩），再按目标 epochDay 判定：
 * - 已有行：返回行状态（只有 PENDING 才能响/完成/稍后）；
 * - 无行且 epochDay > 今天：用 [RepeatRules.isValidPredictedOccurrence] 校验仍是有效预测期；
 * - 无行且 epochDay <= 今天：过期/无效。
 */
data class ReminderOccurrenceTarget(
    val task: Task,
    val epochDay: Long,
    val scheduledAt: Long,
    val taskUuid: String,
    val state: ReminderOccurrenceState
)

object ReminderOccurrenceTargets {

    suspend fun resolve(
        dao: TaskDao,
        taskId: Long,
        epochDay: Long,
        nowMillis: Long = System.currentTimeMillis(),
        zone: ZoneId = ZoneId.systemDefault()
    ): ReminderOccurrenceTarget? {
        // 跨零点/休眠后到点：先把「今天及以前」的期补齐（幂等；失败也不能让提醒崩掉）。
        runCatching { TaskRepository(dao).reconcileTask(taskId, nowMillis, zone) }
        val task = runCatching { dao.getTask(taskId) }.getOrNull() ?: return null
        val today = RepeatRules.epochDayOf(nowMillis, zone)
        val rows = runCatching { dao.occurrencesOf(taskId) }.getOrDefault(emptyList())
        val row = rows.firstOrNull { it.epochDay == epochDay }
        if (row != null) {
            return ReminderOccurrenceTarget(
                task = task,
                epochDay = row.epochDay,
                scheduledAt = row.scheduledAt,
                taskUuid = row.taskUuid,
                state = when (row.status) {
                    TaskOccurrence.STATUS_DONE -> ReminderOccurrenceState.DONE
                    TaskOccurrence.STATUS_SKIPPED -> ReminderOccurrenceState.SKIPPED
                    else -> ReminderOccurrenceState.PENDING
                }
            )
        }
        if (epochDay <= today) return null
        val existingDays = rows.map { it.epochDay }.toSet()
        if (!RepeatRules.isValidPredictedOccurrence(
                task, existingDays, epochDay, today, zone
            )
        ) return null
        return ReminderOccurrenceTarget(
            task = task,
            epochDay = epochDay,
            scheduledAt = RepeatRules.scheduledAt(epochDay, task, zone),
            taskUuid = task.uuid,
            state = ReminderOccurrenceState.PREDICTED
        )
    }

}
