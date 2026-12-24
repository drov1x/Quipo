package app.quipo.data

import androidx.room.withTransaction
import app.quipo.domain.RepeatRules
import kotlinx.coroutines.flow.Flow
import java.time.LocalDate
import java.time.ZoneId

/** 完成重复任务后，对其它逾期 occurrence 的处理方式。 */
enum class RepeatBacklogAction { KEEP, SKIP }

/**
 * 一次完成/撤销的结果（供 ViewModel / AI 返回计数或弹窗）。
 *
 * @property task 操作后的任务行（可能为 null：任务已不存在）
 * @property completedOccurrence 本次被标记 DONE 的 occurrence（普通任务为 null）
 * @property overdueOthers 除本次外，仍 PENDING 且 `epochDay < 今天` 的条数（弹窗文案用）
 * @property skipped 本次被标为 SKIPPED 的条数（只有 [RepeatBacklogAction.SKIP] 才会 > 0）
 * @property pendingCount 操作后该任务剩余 PENDING 数
 * @property activeOccurrence 操作后最早 PENDING（无则为 null）
 */
data class TaskCompletionOutcome(
    val task: Task?,
    val completedOccurrence: TaskOccurrence?,
    val overdueOthers: Int,
    val skipped: Int,
    val pendingCount: Int,
    val activeOccurrence: TaskOccurrence?
)

/** 停止重复的结果。 */
data class RepeatStopResult(
    val task: Task,
    /** 被标为 SKIPPED 的积压条数。 */
    val skipped: Int,
    /** 保留为当前一期的 occurrence（没有 PENDING 时为 null）。 */
    val keptOccurrence: TaskOccurrence?
)

/**
 * 批量操作的可撤销快照（内存，不持久化）。
 *
 * [tasks] 是操作前的任务整行；[restoreOccurrences] 为 true 时 [occurrences] 是这些任务
 * 操作前的全部 occurrence，撤销会先清掉当前行再写回。
 */
data class BatchUndoSnapshot(
    val label: String,
    val tasks: List<Task>,
    val occurrences: List<TaskOccurrence>,
    val restoreOccurrences: Boolean
)

/** 批量完成/取消的结果：UI 只按真实 changed 数反馈，0 项不冒充成功。 */
data class BatchDoneResult(
    val requested: Int,
    val changed: Int,
    val skipped: Int,
    val changedIds: List<Long> = emptyList()
) {
    fun message(done: Boolean): String = when {
        changed > 0 && done -> "已完成 $changed 项"
        changed > 0 -> "已取消完成 $changed 项"
        done -> "没有需要完成的项"
        else -> "没有需要取消完成的项"
    }
}

/** 一次对账的结果。 */
data class RepeatReconcileResult(
    val generated: Int,
    val skipped: Int,
    val updatedTasks: Int
) {
    companion object {
        val NONE = RepeatReconcileResult(0, 0, 0)
    }
}

/**
 * 日程仓库：Room DAO 之上的写入口。
 *
 * 重复日程的核心状态机（生成/对账/完成/撤销/停止/删除系列）都在这里；
 * 纯日期规则在 [RepeatRules]。带 [db] 时这些多步操作在同一个 Room 事务里完成；
 * 只传 [dao] 的旧调用点（通知/组件/AI 写端口）仍然可用，只是没有事务包裹。
 */
class TaskRepository(
    private val dao: TaskDao,
    private val db: AppDatabase? = null
) {
    /** 回收站只在有数据库句柄时可用（旧调用点只传 dao 时退化为普通删除）。 */
    private val trashDao: TrashDao? get() = db?.trashDao()

    val tasks: Flow<List<Task>> = dao.observeTasks()

    val lists: Flow<List<TaskList>> = dao.observeLists()

    val promotions: Flow<List<Promotion>> = dao.observePromotions()

    /** 「移出我的一天」的持久标记（本地表，不进同步）。 */
    val dismissed: Flow<List<MyDayDismiss>> = dao.observeDismissed()

    /** 全部 occurrence（ViewModel / 统计 / AI 订阅）。 */
    val occurrences: Flow<List<TaskOccurrence>> = dao.observeOccurrences()

    fun subtasksOf(taskId: Long): Flow<List<Subtask>> = dao.observeSubtasks(taskId)

    private suspend fun <T> tx(block: suspend () -> T): T =
        if (db != null) db.withTransaction { block() } else block()

    // ---------------- 保存（含重复规则） ----------------

    /**
     * 保存任务（新建或编辑），并维护重复规则与当前 occurrence。
     *
     * 与旧版兼容：签名仍返回任务 id；[now]/[zone] 有默认值。
     * 规则不合法（mode/weekdays/interval/截止日）时抛 [IllegalArgumentException]；
     * UI 应在保存前先校验并提示。
     */
    suspend fun save(
        task: Task,
        now: Long = System.currentTimeMillis(),
        zone: ZoneId = ZoneId.systemDefault()
    ): Long = tx {
        // D1：日程必须有具体时刻；缺失时按创建时间 +1h 取整点补齐（历史/导入/同步入口的兜底）。
        val scheduled = TaskSchedule.withDue(task, now, zone)
        // D2：结束时间必须严格晚于开始时间（UI 与 MCP 之外的服务层最后一道校验）。
        TaskSchedule.requireValidRange(scheduled)
        val existing = if (task.id != 0L) dao.getTask(task.id) else null
        val today = RepeatRules.epochDayOf(now, zone)

        // 写端归一（ToA §2.1）：非生效字段复位为默认；NONE 全部复位。
        // 生效字段不修正，越界由 validationError 拒绝整次保存。
        var normalized = RepeatRules.normalizedForSave(scheduled)
        val stopping = normalized.repeatMode == RepeatRule.MODE_NONE &&
            existing != null && existing.repeatMode != RepeatRule.MODE_NONE

        if (normalized.repeatMode != RepeatRule.MODE_NONE) {
            val rulesTouched = existing == null ||
                existing.repeatMode != normalized.repeatMode ||
                existing.repeatWeekdays != normalized.repeatWeekdays ||
                existing.repeatIntervalDays != normalized.repeatIntervalDays ||
                existing.repeatEndEpochDay != normalized.repeatEndEpochDay ||
                normalized.repeatEffectiveEpochDay == null ||
                existing.repeatEffectiveEpochDay == null ||
                existing.dueAt != normalized.dueAt ||
                existing.startAt != normalized.startAt ||
                existing.endAt != normalized.endAt
            normalized = normalized.copy(
                repeatEffectiveEpochDay = if (rulesTouched) today else normalized.repeatEffectiveEpochDay
            )
            val anchor = RepeatRules.anchorEpochDay(normalized, zone) ?: today
            // 先校验再写（ToA §2.5）：改期撞到已完成/已跳过的历史日时整次拒绝，不动库。
            validateRescheduleLocked(normalized, existing, zone)
            RepeatRules.validationError(normalized, anchor)?.let { throw IllegalArgumentException(it) }
        } else if (stopping) {
            validateStopRescheduleLocked(normalized, existing!!, zone)
        } else {
            validateRescheduleLocked(normalized, existing, zone)
        }

        if (stopping) {
            // 关闭重复 = 停止重复（保留最早 PENDING，其余积压跳过，历史不删）。
            // 同一次保存还可能改期：先停止，再把保留下来的当前期按 §2.5 移动/合并，
            // 这样镜像一定指向移动后的保留期，不会把用户的改期覆盖回旧日期。
            val merged = normalized.copy(id = existing!!.id)
            val hasPending = dao.occurrencesOf(existing.id)
                .any { it.status == TaskOccurrence.STATUS_PENDING }
            stopRepeatLocked(existing, now, zone)
            dao.upsertTask(merged)
            if (hasPending) {
                ensureCurrentOccurrenceLocked(merged, existing, now, zone)
                mirrorActiveLocked(existing.id, zone)
            }
            return@tx existing.id
        }

        val id = dao.upsertTask(normalized)
        // 触发器在插入时补 uuid；重新读一次，occurrence 才能带上跨端 id
        val saved = dao.getTask(if (normalized.id == 0L) id else normalized.id)
            ?: normalized.copy(id = id)

        if (RepeatRules.isRepeating(saved)) {
            ensureCurrentOccurrenceLocked(saved, existing, now, zone)
            // 保存/编辑触发的对账绝不自动跳过旧积压（ToA §2.4）：只有日期推进类对账才允许。
            reconcileTaskLocked(saved.id, now, zone, allowAutoSkip = false)
        } else if (existing != null && dao.occurrencesOf(saved.id).isNotEmpty()) {
            // 已停止的任务仍保留一个当前 PENDING：按普通任务编辑时移动/更新它，再镜像。
            ensureCurrentOccurrenceLocked(saved, existing, now, zone)
            mirrorActiveLocked(saved.id, zone)
        } else {
            mirrorActiveLocked(saved.id, zone)
        }
        saved.id
    }

    /**
     * 改期预检（必须在写 task 之前）：若把当前活动期改到已存在 **DONE/SKIPPED** 的日期，整次保存拒绝。
     *
     * 目标已存在 PENDING 不拒绝：稍后合并到该行（ToA §2.5）。
     */
    private suspend fun validateRescheduleLocked(task: Task, existing: Task?, zone: ZoneId) {
        if (existing == null) return
        val scheduleChanged = existing.dueAt != task.dueAt ||
            existing.startAt != task.startAt ||
            existing.endAt != task.endAt
        if (!scheduleChanged) return
        val active = RepeatRules.activeOccurrence(dao.occurrencesOf(existing.id)) ?: return
        val newDay = RepeatRules.anchorEpochDay(task, zone) ?: active.epochDay
        if (newDay == active.epochDay) return
        val target = dao.occurrence(existing.id, newDay) ?: return
        if (target.status != TaskOccurrence.STATUS_PENDING) {
            throw IllegalArgumentException(
                "目标日期已有已完成/已跳过的重复记录，请先撤销该次或选择其它日期"
            )
        }
    }

    /**
     * 「同一次保存里停止重复 + 改期」的预检：停止会保留最早 PENDING、把其余 PENDING 全部标 SKIPPED。
     *
     * 因此按停止后的**投影状态**判断目标日期：目标为将被跳过的期、或已是 DONE/SKIPPED 时整次拒绝；
     * 目标不存在（或就是保留期本身）才允许移动。校验仍在写 task / 改 occurrence 之前完成。
     */
    private suspend fun validateStopRescheduleLocked(task: Task, existing: Task, zone: ZoneId) {
        val scheduleChanged = existing.dueAt != task.dueAt ||
            existing.startAt != task.startAt ||
            existing.endAt != task.endAt
        if (!scheduleChanged) return
        val occurrences = dao.occurrencesOf(existing.id)
        val kept = occurrences
            .filter { it.status == TaskOccurrence.STATUS_PENDING }
            .minByOrNull { it.epochDay } ?: return
        val newDay = RepeatRules.anchorEpochDay(task, zone) ?: kept.epochDay
        if (newDay == kept.epochDay) return
        val target = dao.occurrence(existing.id, newDay) ?: return
        val projectedStatus = when {
            target.id == kept.id -> TaskOccurrence.STATUS_PENDING
            target.status == TaskOccurrence.STATUS_PENDING -> TaskOccurrence.STATUS_SKIPPED
            else -> target.status
        }
        if (projectedStatus != TaskOccurrence.STATUS_PENDING) {
            throw IllegalArgumentException(
                "目标日期已有已完成/已跳过的重复记录，请先撤销该次或选择其它日期"
            )
        }
    }

    /**
     * 保证「当前这一期」存在：
     * - 没有历史：按任务到期日建一条（已完成的旧任务建成 DONE）；
     * - 改了日期/时间：更新最早 PENDING 的 epochDay/scheduledAt（换日则删旧行建新行）。
     */
    private suspend fun ensureCurrentOccurrenceLocked(
        task: Task,
        existing: Task?,
        now: Long,
        zone: ZoneId
    ) {
        val today = RepeatRules.epochDayOf(now, zone)
        var occurrences = dao.occurrencesOf(task.id)
        if (occurrences.isEmpty()) {
            val anchor = RepeatRules.anchorEpochDay(task, zone) ?: today
            dao.insertOccurrence(
                TaskOccurrence(
                    taskId = task.id,
                    taskUuid = task.uuid,
                    epochDay = anchor,
                    scheduledAt = RepeatRules.scheduledAt(anchor, task, zone),
                    status = if (task.done) TaskOccurrence.STATUS_DONE else TaskOccurrence.STATUS_PENDING,
                    doneAt = if (task.done) task.doneAt ?: now else null
                )
            )
            return
        }
        if (existing == null) return
        val scheduleChanged = existing.dueAt != task.dueAt ||
            existing.startAt != task.startAt ||
            existing.endAt != task.endAt
        if (!scheduleChanged) return

        val active = RepeatRules.activeOccurrence(occurrences) ?: return
        val newDay = RepeatRules.anchorEpochDay(task, zone) ?: active.epochDay
        val scheduled = RepeatRules.scheduledAt(newDay, task, zone)
        if (newDay == active.epochDay) {
            if (active.scheduledAt != scheduled) dao.updateOccurrenceSchedule(active.id, scheduled)
            return
        }
        val target = dao.occurrence(task.id, newDay)
        if (target == null) {
            // 换日：旧活动行删除、新日期插入（保留状态/doneAt/skippedAt；触发器发旧 delete + 新 upsert）
            dao.deleteOccurrence(active.id)
            dao.insertOccurrence(
                active.copy(id = 0, epochDay = newDay, scheduledAt = scheduled)
            )
        } else {
            // 撞期合并：目标行保留自己的状态，只更新到期时间；调用方已预检过它不是终态。
            if (target.status != TaskOccurrence.STATUS_PENDING) return
            dao.deleteOccurrence(active.id)
            if (target.scheduledAt != scheduled) {
                dao.updateOccurrenceSchedule(target.id, scheduled)
            }
        }
    }

    // ---------------- 对账 ----------------

    /** 对全部重复/有 occurrence 历史的任务对账（App 启动、回前台、跨天、规则变化后调用）。 */
    suspend fun reconcileRecurring(
        nowMillis: Long = System.currentTimeMillis(),
        zone: ZoneId = ZoneId.systemDefault()
    ): RepeatReconcileResult = tx {
        var generated = 0
        var skipped = 0
        var updated = 0
        dao.tasksWithRepeatHistory().forEach { task ->
            val result = reconcileTaskLocked(task.id, nowMillis, zone)
            generated += result.generated
            skipped += result.skipped
            updated += result.updatedTasks
        }
        RepeatReconcileResult(generated, skipped, updated)
    }

    /** 对单个任务对账（幂等）。 */
    suspend fun reconcileTask(
        taskId: Long,
        nowMillis: Long = System.currentTimeMillis(),
        zone: ZoneId = ZoneId.systemDefault()
    ): RepeatReconcileResult = tx { reconcileTaskLocked(taskId, nowMillis, zone) }

    /**
     * 对账核心（调用方负责事务）：
     * 1. 从已有最大 epochDay 之后生成所有 `<= 今天` 的候选；
     * 2. 仅**日期推进类对账**（[allowAutoSkip]）且本次确实生成了 `<= 今天` 的新日期时，
     *    以所有 `<= 今天` 的行中最大日期为基准，把更早的 PENDING 标 SKIPPED（未来行不参与）；
     * 3. 任务行镜像到最早 PENDING。
     *
     * 保存/编辑/打开开关等触发的对账必须传 `allowAutoSkip = false`（ToA §2.4）。
     */
    private suspend fun reconcileTaskLocked(
        taskId: Long,
        nowMillis: Long,
        zone: ZoneId,
        allowAutoSkip: Boolean = true
    ): RepeatReconcileResult {
        val task = dao.getTask(taskId) ?: return RepeatReconcileResult.NONE
        val today = RepeatRules.epochDayOf(nowMillis, zone)
        var generated = 0
        var skipped = 0

        if (RepeatRules.isRepeating(task)) {
            var occurrences = dao.occurrencesOf(taskId)
            if (occurrences.isEmpty()) {
                // 兜底：没有历史时先补当前期（不计入 autoSkip 的「新日期」）
                val anchor = RepeatRules.anchorEpochDay(task, zone) ?: today
                dao.insertOccurrence(
                    TaskOccurrence(
                        taskId = task.id,
                        taskUuid = task.uuid,
                        epochDay = anchor,
                        scheduledAt = RepeatRules.scheduledAt(anchor, task, zone),
                        status = if (task.done) TaskOccurrence.STATUS_DONE else TaskOccurrence.STATUS_PENDING,
                        doneAt = if (task.done) task.doneAt else null
                    )
                )
                occurrences = dao.occurrencesOf(taskId)
            }
            // 只从「<= 今天」的最大期往后生成：未来锚点/未来提前完成的行不阻塞今天及以前补齐，
            // 也不会成为自动跳过的基准（ToA §2.4）。
            val last = occurrences.filter { it.epochDay <= today }.maxOfOrNull { it.epochDay }
            if (last != null) {
                RepeatRules.epochDaysThrough(last, task, today).forEach { day ->
                    if (dao.occurrence(taskId, day) == null) {
                        dao.insertOccurrence(
                            TaskOccurrence(
                                taskId = taskId,
                                taskUuid = task.uuid,
                                epochDay = day,
                                scheduledAt = RepeatRules.scheduledAt(day, task, zone),
                                status = TaskOccurrence.STATUS_PENDING
                            )
                        )
                        generated++
                    }
                }
            }
            if (allowAutoSkip && generated > 0 && task.repeatAutoSkipOverdue) {
                val all = dao.occurrencesOf(taskId)
                // 基准只看 <= 今天：未来锚点/未来提前完成的行不参与，也不影响清理。
                val latest = all.filter { it.epochDay <= today }.maxOfOrNull { it.epochDay }
                if (latest != null) {
                    all.filter {
                        it.status == TaskOccurrence.STATUS_PENDING && it.epochDay < latest
                    }.forEach {
                        dao.setOccurrenceStatus(it.id, TaskOccurrence.STATUS_SKIPPED, null, nowMillis)
                        skipped++
                    }
                }
            }
        }

        val mirrored = mirrorActiveLocked(taskId, zone)
        return RepeatReconcileResult(generated, skipped, if (mirrored) 1 else 0)
    }

    /**
     * 把任务行镜像到最早 PENDING（done=false/doneAt=null/dueAt/startAt/endAt）。
     *
     * 没有 PENDING 时**不动**任务行：保留最近完成态（done=true）或原本的未完成状态，
     * 等下一期日期生成新 PENDING 时再重置。
     *
     * @return 是否真的写了任务行（值没变就不写，避免每次对账都产生一条同步 op）
     */
    private suspend fun mirrorActiveLocked(taskId: Long, zone: ZoneId): Boolean {
        val task = dao.getTask(taskId) ?: return false
        val active = RepeatRules.activeOccurrence(dao.occurrencesOf(taskId)) ?: return false
        val dueAt = active.scheduledAt
        val startAt = if (task.dueAt != null) RepeatRules.startAtFor(dueAt, task) else task.startAt
        val endAt = if (task.dueAt != null) RepeatRules.endAtFor(dueAt, task) else task.endAt
        if (!task.done && task.doneAt == null && task.dueAt == dueAt &&
            task.startAt == startAt && task.endAt == endAt
        ) {
            return false
        }
        dao.updateTaskMirror(taskId, done = false, doneAt = null, dueAt = dueAt, startAt = startAt, endAt = endAt)
        return true
    }

    // ---------------- 完成 / 撤销 ----------------

    /**
     * 完成或撤销任务。
     *
     * - `done=true`：作用于最早 PENDING；返回的 [TaskCompletionOutcome.overdueOthers] 供 UI 弹窗；
     *   [backlogAction] = SKIP 时把其余逾期 PENDING 标 SKIPPED（不记完成）。
     * - `done=false`：只撤销最近 DONE 的一期（改回 PENDING），已跳过项不复活。
     * - 普通任务（没有 occurrence）沿用原来的 done/doneAt 逻辑。
     */
    suspend fun completeTask(
        taskId: Long,
        done: Boolean,
        backlogAction: RepeatBacklogAction = RepeatBacklogAction.KEEP,
        nowMillis: Long = System.currentTimeMillis(),
        zone: ZoneId = ZoneId.systemDefault()
    ): TaskCompletionOutcome? = tx {
        completeTaskLocked(taskId, done, backlogAction, nowMillis, zone)
    }

    private suspend fun completeTaskLocked(
        taskId: Long,
        done: Boolean,
        backlogAction: RepeatBacklogAction,
        nowMillis: Long,
        zone: ZoneId
    ): TaskCompletionOutcome? {
        val task = dao.getTask(taskId) ?: return null
        val occurrences = dao.occurrencesOf(taskId)

        if (occurrences.isEmpty()) {
            dao.setDone(taskId, done, if (done) nowMillis else null)
            val updated = dao.getTask(taskId)
            return TaskCompletionOutcome(updated, null, 0, 0, 0, null)
        }

        val today = RepeatRules.epochDayOf(nowMillis, zone)

        if (!done) {
            val target = RepeatRules.latestDoneOccurrence(occurrences)
            if (target != null) {
                dao.setOccurrenceStatus(target.id, TaskOccurrence.STATUS_PENDING, null, null)
                dao.setDone(taskId, false, null)
                mirrorActiveLocked(taskId, zone)
            } else {
                // 没有 DONE 期：幂等不改库（不复活 SKIPPED，也不动任务行）。
                return TaskCompletionOutcome(
                    task = task,
                    completedOccurrence = null,
                    overdueOthers = 0,
                    skipped = 0,
                    pendingCount = RepeatRules.pendingCount(occurrences),
                    activeOccurrence = RepeatRules.activeOccurrence(occurrences)
                )
            }
            val remaining = dao.occurrencesOf(taskId)
            return TaskCompletionOutcome(
                task = dao.getTask(taskId),
                completedOccurrence = target,
                overdueOthers = 0,
                skipped = 0,
                pendingCount = RepeatRules.pendingCount(remaining),
                activeOccurrence = RepeatRules.activeOccurrence(remaining)
            )
        }

        val active = RepeatRules.activeOccurrence(occurrences)
            ?: return TaskCompletionOutcome(
                task = dao.getTask(taskId),
                completedOccurrence = null,
                overdueOthers = 0,
                skipped = 0,
                pendingCount = RepeatRules.pendingCount(occurrences),
                activeOccurrence = null
            )

        dao.setOccurrenceStatus(active.id, TaskOccurrence.STATUS_DONE, nowMillis, null)
        val overdue = occurrences.filter {
            it.id != active.id &&
                it.status == TaskOccurrence.STATUS_PENDING &&
                it.epochDay < today
        }
        var skipped = 0
        if (backlogAction == RepeatBacklogAction.SKIP) {
            overdue.forEach {
                dao.setOccurrenceStatus(it.id, TaskOccurrence.STATUS_SKIPPED, null, nowMillis)
                skipped++
            }
        }

        val remaining = dao.occurrencesOf(taskId)
        val nextActive = RepeatRules.activeOccurrence(remaining)
        if (nextActive == null) {
            // 最后一期完成：任务保持已完成，直到下一期日期生成新 PENDING
            dao.setDone(taskId, true, nowMillis)
        } else {
            mirrorActiveLocked(taskId, zone)
        }

        return TaskCompletionOutcome(
            task = dao.getTask(taskId),
            completedOccurrence = active.copy(status = TaskOccurrence.STATUS_DONE, doneAt = nowMillis),
            overdueOthers = overdue.size,
            skipped = skipped,
            pendingCount = RepeatRules.pendingCount(remaining),
            activeOccurrence = nextActive
        )
    }

    // ---------------- 停止重复 ----------------

    /**
     * 把某任务所有「逾期未完成」的 occurrence 标为 SKIPPED（弹窗里用户选「全部跳过」时调用）。
     *
     * 只跳过 `epochDay < 今天` 的 PENDING；今天/未来的 PENDING 保留。
     * @return 跳过的条数
     */
    suspend fun skipOverdueBacklog(
        taskId: Long,
        nowMillis: Long = System.currentTimeMillis(),
        zone: ZoneId = ZoneId.systemDefault()
    ): Int = tx {
        val today = RepeatRules.epochDayOf(nowMillis, zone)
        var skipped = 0
        dao.occurrencesOf(taskId)
            .filter { it.status == TaskOccurrence.STATUS_PENDING && it.epochDay < today }
            .forEach {
                dao.setOccurrenceStatus(it.id, TaskOccurrence.STATUS_SKIPPED, null, nowMillis)
                skipped++
            }
        if (skipped > 0) mirrorActiveLocked(taskId, zone)
        skipped
    }

    /**
     * 停止重复：清规则、保留最早 PENDING、其余 PENDING → SKIPPED，不再生成。
     * 任务不是重复状态时返回 null。
     */
    suspend fun stopRepeat(
        taskId: Long,
        nowMillis: Long = System.currentTimeMillis(),
        zone: ZoneId = ZoneId.systemDefault()
    ): RepeatStopResult? = tx {
        val task = dao.getTask(taskId) ?: return@tx null
        if (task.repeatMode == RepeatRule.MODE_NONE) return@tx null
        stopRepeatLocked(task, nowMillis, zone)
    }

    private suspend fun stopRepeatLocked(
        task: Task,
        nowMillis: Long,
        zone: ZoneId
    ): RepeatStopResult {
        val today = RepeatRules.epochDayOf(nowMillis, zone)
        val pending = dao.occurrencesOf(task.id)
            .filter { it.status == TaskOccurrence.STATUS_PENDING }
            .sortedBy { it.epochDay }
        /*
         * 最小改法（用户已确认）：保留今天及已经物化存在的未来 PENDING，不额外物化未来；
         * 早于今天的多余逾期积压仍跳过，只保留最早期（与历史行为一致）。
         */
        val overdue = pending.filter { it.epochDay < today }
        val keepOverdue = overdue.firstOrNull()
        val toSkip = overdue.drop(1)
        val keep = keepOverdue ?: pending.firstOrNull()
        var skipped = 0
        toSkip.forEach {
            dao.setOccurrenceStatus(it.id, TaskOccurrence.STATUS_SKIPPED, null, nowMillis)
            skipped++
        }
        dao.upsertTask(RepeatRules.cleared(task))
        if (keep != null) mirrorActiveLocked(task.id, zone)
        return RepeatStopResult(
            task = dao.getTask(task.id) ?: RepeatRules.cleared(task),
            skipped = skipped,
            keptOccurrence = keep
        )
    }

    // ---------------- 删除 ----------------

    /**
     * 删除整个重复系列：先把完整快照（任务 + 全部子任务 + 全部 occurrence）写进本机回收站，
     * 再删 occurrence（产生同步删除 op）与任务（子任务等靠外键级联）。
     *
     * @return 回收站条目 id（没有回收站时 null）
     */
    suspend fun delete(task: Task): Long? {
        var trashId: Long? = null
        tx {
            trashId = snapshotToTrashLocked(task)
            dao.deleteOccurrencesOf(task.id)
            dao.deleteTask(task.id)
        }
        return trashId
    }

    /** 批量删除：每条先入回收站，再整批硬删；返回回收站条目 id（供即时撤销）。 */
    suspend fun deleteTasksBatch(ids: List<Long>): List<Long> {
        if (ids.isEmpty()) return emptyList()
        return tx {
            val trashIds = ArrayList<Long>(ids.size)
            dao.tasksByIds(ids).forEach { task ->
                snapshotToTrashLocked(task)?.let { trashIds += it }
            }
            dao.deleteOccurrencesOfTasks(ids)
            dao.deleteTasksBatch(ids)
            trashIds
        }
    }

    /** 删除前保存完整快照；返回回收站条目 id。没有数据库句柄时返回 null。 */
    private suspend fun snapshotToTrashLocked(task: Task): Long? {
        val trash = trashDao ?: return null
        val snapshot = TrashSnapshot(
            task = task,
            subtasks = dao.subtasksOf(task.id),
            occurrences = dao.occurrencesOf(task.id)
        )
        val now = System.currentTimeMillis()
        return trash.insert(
            TrashEntry(
                taskUuid = task.uuid.ifBlank { "local-${task.id}" },
                title = task.title,
                listName = task.listName,
                dueAt = task.dueAt,
                repeatMode = task.repeatMode,
                subtaskCount = snapshot.subtasks.size,
                deletedAt = now,
                expiresAt = now + TrashEntry.RETENTION_MILLIS,
                payload = TrashCodec.encode(snapshot)
            )
        )
    }

    // ---------------- 本机持久回收站（D4 方案 B） ----------------

    val trash: Flow<List<TrashEntry>>?
        get() = trashDao?.observeAll()

    suspend fun trashCount(): Int = trashDao?.count() ?: 0

    /** 到期清理：默认 30 天，由 App 启动 / 打开回收站时触发。 */
    suspend fun purgeExpiredTrash(now: Long = System.currentTimeMillis()): Int =
        trashDao?.deleteExpired(now) ?: 0

    /** 彻底删除回收站条目（不可恢复；业务数据早已硬删，墓碑仍在）。 */
    suspend fun deleteTrashPermanently(ids: List<Long>) {
        if (ids.isEmpty()) return
        trashDao?.deleteByIds(ids.distinct())
    }

    suspend fun clearTrash() = trashDao?.clear()

    /**
     * 从回收站恢复一条：原 UUID + 全字段写回（hlc/fieldHlc 清空，由同步层生成新 HLC），
     * 子任务与全部 occurrence 一起带回；成功后删掉回收站条目。
     *
     * 冲突：同 uuid 的任务已存在（另一设备改过/恢复过），或同步墓碑显示另一端在快照之后
     * 又删除了它，默认拒绝；[force] 才覆盖。已过 30 天保留期拒绝恢复。
     * 原清单已不存在时回退收件箱；仍存在时使用清单的当前名字。
     */
    suspend fun restoreTrash(id: Long, force: Boolean = false): TrashRestoreResult? =
        tx { restoreTrashLocked(id, force) }

    /** 批量恢复：整批一个事务，要么全部按各自结果处理，要么整体回滚。 */
    suspend fun restoreTrashBatch(ids: List<Long>): List<TrashRestoreResult?> = tx {
        ids.distinct().map { restoreTrashLocked(it, force = false) }
    }

    private suspend fun restoreTrashLocked(id: Long, force: Boolean): TrashRestoreResult? {
        val trash = trashDao ?: return null
        val entry = trash.get(id) ?: return null
        if (entry.expiresAt <= System.currentTimeMillis()) {
            return TrashRestoreResult(
                restoredTaskId = null,
                conflict = false,
                listFallback = false,
                title = entry.title,
                expired = true
            )
        }
        val snapshot = try {
            TrashCodec.decode(entry.payload)
        } catch (e: IllegalArgumentException) {
            return TrashRestoreResult(
                restoredTaskId = null,
                conflict = false,
                listFallback = false,
                title = entry.title,
                corrupted = true
            )
        }
        val existing = dao.taskByUuid(entry.taskUuid)
        /*
         * 墓碑冲突：另一端在快照之后又永久删除过它（墓碑时间明显晚于本条删除时间）。
         * 本机刚删除产生的墓碑与 entry.deletedAt 接近，用 5 秒窗口排除，避免正常撤销被误判。
         */
        val tombstoneAt = taskTombstoneDeletedAt(entry.taskUuid)
        val remoteDeleted = tombstoneAt != null && tombstoneAt > entry.deletedAt + 5_000L
        if ((existing != null || remoteDeleted) && !force) {
            return TrashRestoreResult(
                restoredTaskId = null,
                conflict = true,
                listFallback = false,
                title = entry.title
            )
        }
        if (existing != null) {
            // 用户确认用回收站版本覆盖：先按正常删除清掉当前行（含子任务/occurrence）。
            dao.deleteOccurrencesOf(existing.id)
            dao.deleteTask(existing.id)
        }
        val originalListId = snapshot.task.listId
        val originalList = originalListId?.let { dao.listById(it) }
        val listExists = originalListId == null || originalList != null
        val restoredListId = if (listExists) originalListId else null
        // 清单还在就用当前名字（快照里的名字可能已被改名）。
        val restoredListName = originalList?.name ?: "收件箱"
        val newId = dao.upsertTask(
            snapshot.task.copy(
                id = 0L,
                listId = restoredListId,
                listName = restoredListName,
                hlc = "",
                origin = "",
                fieldHlc = ""
            )
        )
        snapshot.subtasks.forEach {
            dao.upsertSubtask(
                it.copy(id = 0L, taskId = newId, taskUuid = entry.taskUuid, hlc = "", origin = "")
            )
        }
        snapshot.occurrences.forEach {
            dao.insertOccurrence(
                it.copy(id = 0L, taskId = newId, taskUuid = entry.taskUuid, hlc = "", origin = "")
            )
        }
        trash.delete(id)
        return TrashRestoreResult(
            restoredTaskId = newId,
            conflict = false,
            listFallback = !listExists,
            title = entry.title
        )
    }

    /** 撤销一次批量完成/移清单/移象限：把操作前的任务行与 occurrence 快照写回。 */
    suspend fun restoreBatchUndo(snapshot: BatchUndoSnapshot) = tx {
        val ids = snapshot.tasks.map { it.id }
        if (ids.isEmpty()) return@tx
        if (snapshot.restoreOccurrences) {
            dao.deleteOccurrencesOfTasks(ids)
            snapshot.occurrences.forEach { dao.insertOccurrence(it.copy(id = 0L)) }
        }
        snapshot.tasks.forEach { dao.upsertTask(it) }
    }

    /**
     * 同步墓碑的删除时间（sync_tombstone 不是 Room 实体，只能走原生查询）。
     *
     * 用于恢复冲突判断：另一端在快照之后又永久删除了同一任务时不能静默恢复。
     */
    private fun taskTombstoneDeletedAt(uuid: String): Long? {
        val database = db ?: return null
        return database.query(
            "SELECT `deletedAt` FROM `sync_tombstone` WHERE `type` = 'task' AND `id` = ? LIMIT 1",
            arrayOf(uuid)
        ).use { c -> if (c.moveToFirst()) c.getLong(0) else null }
    }

    /**
     * 已删除任务的 uuid 集合（同步墓碑）。
     *
     * 番茄统计的最近记录用它区分「原日程已删除」和「日程未同步」：
     * 有墓碑 = 确实删过；没有墓碑又查不到任务 = 还没同步到本机。
     */
    fun taskTombstoneUuids(): Set<String> {
        val database = db ?: return emptySet()
        return database.query(
            "SELECT `id` FROM `sync_tombstone` WHERE `type` = 'task'",
            emptyArray()
        ).use { c ->
            buildSet {
                while (c.moveToNext()) add(c.getString(0))
            }
        }
    }

    /**
     * 已配对设备名：deviceId → name（`sync_peer` 不是 Room 实体，只能原生查询）。
     *
     * 番茄最近记录用 origin 对照它显示设备标签；名字为空时由 UI 回退到 origin 前 4 位。
     */
    fun peerDeviceNames(): Map<String, String> {
        val database = db ?: return emptyMap()
        return database.query(
            "SELECT `deviceId`, `name` FROM `sync_peer`",
            emptyArray()
        ).use { c ->
            buildMap {
                while (c.moveToNext()) {
                    val id = c.getString(0)?.trim()?.lowercase().orEmpty()
                    val name = c.getString(1)?.trim().orEmpty()
                    if (id.isNotEmpty() && name.isNotEmpty()) put(id, name)
                }
            }
        }
    }

    // ---------------- 批量完成 ----------------

    /**
     * 批量完成/取消：重复任务按 occurrence 语义（每任务只完成当前活动期，不自动跳过积压），
     * 普通任务保持原来的 done/doneAt 写法；整批在一个事务里。
     */
    suspend fun setDoneBatch(
        ids: List<Long>,
        done: Boolean,
        doneAt: Long?,
        backlogAction: RepeatBacklogAction = RepeatBacklogAction.KEEP,
        nowMillis: Long = doneAt ?: System.currentTimeMillis(),
        zone: ZoneId = ZoneId.systemDefault()
    ): BatchDoneResult {
        val list = ids.distinct()
        if (list.isEmpty()) return BatchDoneResult(0, 0, 0)
        return tx {
            val changedIds = mutableListOf<Long>()
            var skipped = 0
            list.forEach { id ->
                val task = dao.getTask(id)
                if (task == null || task.done == done) {
                    skipped++
                    return@forEach
                }
                if (dao.occurrencesOf(id).isEmpty()) {
                    // DAO 的条件更新再兜一层：已完成项绝不重写 doneAt。
                    dao.setDoneBatch(listOf(id), done, doneAt)
                    changedIds += id
                } else {
                    val outcome = completeTaskLocked(id, done, backlogAction, nowMillis, zone)
                    if (outcome?.completedOccurrence != null) changedIds += id else skipped++
                }
            }
            BatchDoneResult(
                requested = list.size,
                changed = changedIds.size,
                skipped = skipped,
                changedIds = changedIds
            )
        }
    }

    /** 兼容旧签名：内部走 [completeTask]（重复任务不再绕过 occurrence）。 */
    suspend fun setDone(task: Task, done: Boolean) {
        completeTask(task.id, done)
    }

    suspend fun occurrencesOf(taskId: Long): List<TaskOccurrence> = dao.occurrencesOf(taskId)

    /** 全部 occurrence（提醒/小组件等一次性读取）。 */
    suspend fun allOccurrences(): List<TaskOccurrence> = dao.allOccurrences()

    /**
     * 通知栏等入口按「指定日期的那一期」完成。
     *
     * 只有该 `taskId + epochDay` 的行仍为 PENDING 时才标 DONE（doneAt=now），并维护任务行镜像
     * （有下一个最早 PENDING 就指向它，否则保留完成态）；**不会**自动跳过任何积压。
     * 若该期已是 DONE/SKIPPED 或不存在：幂等不改库，返回当前状态且
     * [TaskCompletionOutcome.completedOccurrence] = null（调用方据此判断"本次是否真的完成"）。
     * 任务不存在时返回 null。
     */
    suspend fun completeOccurrence(
        taskId: Long,
        epochDay: Long,
        nowMillis: Long = System.currentTimeMillis(),
        zone: ZoneId = ZoneId.systemDefault()
    ): TaskCompletionOutcome? = tx {
        val task = dao.getTask(taskId) ?: return@tx null
        val occurrences = dao.occurrencesOf(taskId)
        val target = occurrences.firstOrNull { it.epochDay == epochDay }
        if (target == null || target.status != TaskOccurrence.STATUS_PENDING) {
            return@tx TaskCompletionOutcome(
                task = task,
                completedOccurrence = null,
                overdueOthers = 0,
                skipped = 0,
                pendingCount = RepeatRules.pendingCount(occurrences),
                activeOccurrence = RepeatRules.activeOccurrence(occurrences)
            )
        }
        dao.setOccurrenceStatus(target.id, TaskOccurrence.STATUS_DONE, nowMillis, null)
        val remaining = dao.occurrencesOf(taskId)
        val nextActive = RepeatRules.activeOccurrence(remaining)
        if (nextActive == null) {
            dao.setDone(taskId, true, nowMillis)
        } else {
            mirrorActiveLocked(taskId, zone)
        }
        TaskCompletionOutcome(
            task = dao.getTask(taskId),
            completedOccurrence = target.copy(
                status = TaskOccurrence.STATUS_DONE,
                doneAt = nowMillis
            ),
            overdueOthers = 0,
            skipped = 0,
            pendingCount = RepeatRules.pendingCount(remaining),
            activeOccurrence = nextActive
        )
    }

    /**
     * 动作时确保某一期存在（提醒到点/通知完成用，ToA §3）。
     *
     * - task 不存在 → null；该期已有行 → 原样返回（不改状态，PENDING/DONE/SKIPPED 都由调用方判断）。
     * - 无行且 `epochDay > 今天`、任务为有效重复、且是按规则的有效预测期 → 插入 PENDING 行
     *   （`scheduledAt` 按规则算；走 DAO/触发器产生 outbox），返回该行。
     * - 若任务当前 done=true 且没有更早 PENDING，则把任务行镜像到这条新 PENDING。
     * - 其余情况（无行且 `epochDay <= 今天`、非有效重复、非预测期）→ null，不落库。
     *
     * **不会**自动跳过任何其它期；也不生成历史。
     */
    suspend fun ensureOccurrence(
        taskId: Long,
        epochDay: Long,
        nowMillis: Long = System.currentTimeMillis(),
        zone: ZoneId = ZoneId.systemDefault()
    ): TaskOccurrence? = tx {
        val task = dao.getTask(taskId) ?: return@tx null
        val existing = dao.occurrence(taskId, epochDay)
        if (existing != null) return@tx existing
        val today = RepeatRules.epochDayOf(nowMillis, zone)
        if (epochDay <= today) return@tx null
        if (!RepeatRules.isEffectivelyRepeating(task)) return@tx null
        val existingDays = dao.occurrencesOf(taskId).mapTo(HashSet()) { it.epochDay }
        if (!RepeatRules.isValidPredictedOccurrence(task, existingDays, epochDay, today, zone)) {
            return@tx null
        }
        dao.insertOccurrence(
            TaskOccurrence(
                taskId = task.id,
                taskUuid = task.uuid,
                epochDay = epochDay,
                scheduledAt = RepeatRules.scheduledAt(epochDay, task, zone),
                status = TaskOccurrence.STATUS_PENDING
            )
        )
        val created = dao.occurrence(taskId, epochDay) ?: return@tx null
        if (task.done) {
            val active = RepeatRules.activeOccurrence(dao.occurrencesOf(taskId))
            if (active?.id == created.id) mirrorActiveLocked(taskId, zone)
        }
        created
    }

    // ---------------- 多选批量（调用方负责事务与提醒对账） ----------------

    suspend fun removeDismissBatch(ids: List<Long>) = dao.removeDismissBatch(ids)

    suspend fun moveListBatch(ids: List<Long>, listId: Long?, listName: String) =
        dao.moveTasksToListBatch(ids, listId, listName)

    suspend fun setQuadrantBatch(ids: List<Long>, important: Boolean, urgent: Boolean) =
        dao.setQuadrantBatch(ids, important, urgent)

    suspend fun saveSubtask(subtask: Subtask): Long = dao.upsertSubtask(subtask)

    suspend fun deleteSubtask(id: Long) = dao.deleteSubtask(id)

    suspend fun setSubtaskDone(id: Long, done: Boolean) = dao.setSubtaskDone(id, done)

    suspend fun countPomodoroSince(since: Long): Int = dao.countSessionsSince(since)

    /** 统计用的番茄记录流（全部历史）。 */
    val sessions: Flow<List<PomodoroSession>> = dao.observeSessions()

    /** 新建清单；重名直接返回 -1，不报错。 */
    suspend fun createList(name: String, note: String, color: Int, sortOrder: Int): Long {
        val trimmed = name.trim()
        if (trimmed.isEmpty()) return -1L
        val existing = dao.countListByName(trimmed)
        if (existing > 0) return -1L
        return dao.insertList(
            TaskList(name = trimmed, note = note.trim(), color = color, sortOrder = sortOrder)
        )
    }

    suspend fun renameList(listId: Long, newName: String) {
        val trimmed = newName.trim()
        if (trimmed.isEmpty()) return
        dao.renameListRow(listId, trimmed)
        dao.renameListOnTasks(listId, trimmed)
    }

    /**
     * 编辑清单（标题/备注/颜色）。
     *
     * 标题变了才同步任务行里冗余的 [Task.listName]；备注和颜色只动 lists 行。
     * 调用方负责放进事务与重名校验。
     */
    suspend fun updateList(list: TaskList, name: String, note: String, color: Int) {
        val trimmed = name.trim()
        if (trimmed.isEmpty()) return
        dao.updateListRow(list.id, trimmed, note.trim(), color)
        if (trimmed != list.name) {
            dao.renameListOnTasks(list.id, trimmed)
        }
    }

    /**
     * 删除清单（D5，对齐 Desktop 口径）：只允许删空清单。
     *
     * 非空时直接拒绝，任务与清单都不动；返回是否删除成功。
     */
    suspend fun deleteList(listId: Long): Boolean = tx {
        if (dao.countTasksInList(listId) > 0) return@tx false
        dao.deleteList(listId)
        true
    }

    suspend fun setListColor(listId: Long, color: Int) = dao.updateListColor(listId, color)

    suspend fun promote(taskId: Long, day: String) =
        dao.addPromotion(Promotion(taskId = taskId, day = day))

    suspend fun removePromotion(taskId: Long, day: String) =
        dao.removePromotion(taskId, day)

    /** 移出我的一天：清掉当天的 promotion，并记住以后别再自动回到我的一天。 */
    suspend fun dismissFromMyDay(taskId: Long, day: String) {
        dao.removePromotion(taskId, day)
        dao.addDismiss(MyDayDismiss(taskId = taskId))
    }

    /** 用户重新拉进我的一天 / 改期到今天以后 / 完成时，清掉"别再自动进来"的标记。 */
    suspend fun undismiss(taskId: Long) = dao.removeDismiss(taskId)

    // ---------------- 课表 ----------------

    val courses: Flow<List<Course>> = dao.observeCourses()

    suspend fun saveCourse(course: Course): Long =
        dao.upsertCourse(app.quipo.domain.CourseRules.sanitize(course))

    suspend fun deleteCourse(id: Long) = dao.deleteCourse(id)

    suspend fun clearCourses() = dao.clearCourses()

    /** F06：归档 + 清空课程一个事务，失败整体回滚。 */
    suspend fun archiveAndClearCourses(archive: TimetableArchive?) =
        dao.archiveAndClearCourses(archive)

    suspend fun coursesOfDay(weekday: Int): List<Course> = dao.coursesOfDay(weekday)

    val archives: Flow<List<TimetableArchive>> = dao.observeArchives()

    suspend fun saveArchive(archive: TimetableArchive): Long = dao.insertArchive(archive)

    suspend fun deleteArchive(id: Long) = dao.deleteArchive(id)
}
