package app.quipo.ai.data

import android.content.Context
import app.quipo.data.AppDatabase
import app.quipo.data.Course
import app.quipo.data.HabitLog
import app.quipo.data.Memo
import app.quipo.data.RepeatBacklogAction as CoreBacklogAction
import app.quipo.data.RepeatRule
import app.quipo.data.SyncPrefs
import app.quipo.data.Task
import app.quipo.data.TaskRepository
import app.quipo.data.TimetableArchive
import app.quipo.data.TimetablePrefs
import app.quipo.domain.DateLabels
import app.quipo.domain.PomodoroAutoPause
import app.quipo.domain.isCheckableOn
import app.quipo.domain.Today
import app.quipo.domain.markdown.canonicalMemoMarkdown
import app.quipo.domain.RepeatRules
import app.quipo.domain.TimetableCodec
import app.quipo.domain.TimetableSettings
import app.quipo.notify.ReminderScheduler
import app.quipo.sync.LanSync
import app.quipo.sync.SyncEngine
import app.quipo.widget.WidgetUpdater
import androidx.room.withTransaction
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.time.LocalDate
import java.time.ZoneId

/**
 * AI 工具的 Android 写端口。
 *
 * 关键约束：所有写操作都走**现有本地写入路径**（[TaskRepository] / Room DAO），因此
 * `sync_outbox` 触发器、字段级 HLC、墓碑、提醒对账与小组件刷新与手工操作完全一致；
 * 没有任何一条 SQL 绕过同步直接改业务表。
 *
 * 端口方法保持与 PC 相同的同步签名；内部用 [runBlocking] 调用现有的 suspend DAO。
 * AI 工具总在后台线程执行（见 `AiRuntime`），不会阻塞主线程。
 */
class AndroidAiWritePort(
    context: Context,
    private val data: AndroidAiDataPort,
    private val db: AppDatabase = AppDatabase.get(context),
    private val nowProvider: () -> Long = { System.currentTimeMillis() },
    /** 写库后的收尾（提醒对账 + 小组件刷新）；测试可注入空实现。 */
    private val afterWriteHook: (reconcileReminders: Boolean) -> Unit = { reconcileReminders ->
        if (reconcileReminders) ReminderScheduler.reconcileAsync(context.applicationContext)
        WidgetUpdater.refreshAll(context.applicationContext)
    }
) : AiWritePort {

    private val app: Context = context.applicationContext
    private val dao = db.aiDao()
    private val taskDao = db.taskDao()
    private val repo = TaskRepository(db.taskDao(), db)
    private val habitDao = db.habitDao()

    // ------------------------------------------------------------------
    // 任务
    // ------------------------------------------------------------------

    override fun createTask(input: TaskCreateInput): TaskCreateResult {
        val list = input.listUuid?.let { uuid ->
            data.findListRow(uuid) ?: throw IllegalArgumentException("清单不存在")
        }
        val repeatMode = input.repeatMode
        // 写端归一（ToA §2.1）：非生效字段复位（WEEKLY→interval=2、INTERVAL→weekdays=127、NONE→全默认）。
        val repeat = normalizeRepeatFields(
            repeatMode,
            input.repeatWeekdays,
            input.repeatIntervalDays,
            input.repeatEndEpochDay,
            input.repeatAutoSkipOverdue
        )
        val task = Task(
            title = input.title,
            notes = input.notes,
            dueAt = input.dueAt,
            startAt = input.startAt,
            endAt = input.endAt,
            important = input.important,
            urgent = input.urgent,
            listName = if (list == null) "收件箱" else list.name.ifBlank { "收件箱" },
            listId = list?.id,
            reminderMinutes = input.reminderMinutes,
            createdAt = nowProvider(),
            repeatMode = repeat.mode,
            repeatWeekdays = repeat.weekdays,
            repeatIntervalDays = repeat.intervalDays,
            repeatEndEpochDay = repeat.endEpochDay,
            repeatAutoSkipOverdue = repeat.autoSkip
        )
        // 重复规则由服务端（核心）写 effectiveEpochDay=今天并生成当前期；这里只传规则字段。
        val id = blocking { repo.save(task, nowProvider(), ZoneId.systemDefault()) }
        val saved = blocking { dao.taskById(id) } ?: error("任务已创建但无法回查")
        afterWrite(reconcileReminders = true)
        val entityId = saved.uuid.ifBlank { "local-$id" }
        return TaskCreateResult(
            id = entityId,
            entity = data.entity("task", entityId) ?: error("任务已创建但无法回查")
        )
    }

    override fun updateTask(id: String, patch: TaskPatch, undoLabel: String): TaskUpdateOutcome? {
        val row = data.findTaskRow(id) ?: return null
        val changedFields = linkedSetOf<String>()

        val (title, titleChanged) = patch.title.resolve(row.title)
        val (notes, notesChanged) = patch.notes.resolve(row.notes)
        val (dueAt, dueAtChanged) = patch.dueAt.resolve(row.dueAt)
        // D1：日程必须有日期+具体时刻，AI/MCP 也不能把到期时间清成 null。
        require(!(patch.dueAt.isProvided && dueAt == null)) {
            "dueAt 不能清除：日程必须有日期和具体时刻"
        }
        val (startAt, startAtChanged) = patch.startAt.resolve(row.startAt)
        val (endAt, endAtChanged) = patch.endAt.resolve(row.endAt)
        val (important, importantChanged) = patch.important.resolve(row.important)
        val (urgent, urgentChanged) = patch.urgent.resolve(row.urgent)
        val (reminderMinutes, reminderChanged) = patch.reminderMinutes.resolve(row.reminderMinutes)
        var (repeatMode, repeatModeChanged) = patch.repeatMode.resolve(row.repeatMode)
        var (repeatWeekdays, weekdaysChanged) = patch.repeatWeekdays.resolve(row.repeatWeekdays)
        var (repeatIntervalDays, intervalChanged) = patch.repeatIntervalDays.resolve(row.repeatIntervalDays)
        var (repeatEndEpochDay, endChanged) = patch.repeatEndEpochDay.resolve(row.repeatEndEpochDay)
        var (repeatAutoSkipOverdue, autoSkipChanged) =
            patch.repeatAutoSkipOverdue.resolve(row.repeatAutoSkipOverdue)

        // 只切换 autoSkip 不属于「规则变更」：不做归一，避免顺带改动 effective。
        val repeatPatchProvided = patch.repeatMode.isProvided || patch.repeatWeekdays.isProvided ||
            patch.repeatIntervalDays.isProvided || patch.repeatEndEpochDay.isProvided
        if (repeatPatchProvided) {
            // 写端归一（ToA §2.1）：按最终模式复位非生效字段，再据此重算 changed。
            val normalized = normalizeRepeatFields(
                repeatMode, repeatWeekdays, repeatIntervalDays, repeatEndEpochDay, repeatAutoSkipOverdue
            )
            repeatMode = normalized.mode
            repeatWeekdays = normalized.weekdays
            repeatIntervalDays = normalized.intervalDays
            repeatEndEpochDay = normalized.endEpochDay
            repeatAutoSkipOverdue = normalized.autoSkip
            repeatModeChanged = repeatMode != row.repeatMode
            weekdaysChanged = repeatWeekdays != row.repeatWeekdays
            intervalChanged = repeatIntervalDays != row.repeatIntervalDays
            endChanged = repeatEndEpochDay != row.repeatEndEpochDay
            autoSkipChanged = repeatAutoSkipOverdue != row.repeatAutoSkipOverdue
        }

        if (titleChanged) changedFields += "title"
        if (notesChanged) changedFields += "notes"
        if (dueAtChanged) changedFields += "dueAt"
        if (startAtChanged) changedFields += "startAt"
        if (endAtChanged) changedFields += "endAt"
        if (importantChanged) changedFields += "important"
        if (urgentChanged) changedFields += "urgent"
        if (reminderChanged) changedFields += "reminderMinutes"
        if (repeatModeChanged) changedFields += "repeatMode"
        if (weekdaysChanged) changedFields += "repeatWeekdays"
        if (intervalChanged) changedFields += "repeatIntervalDays"
        if (endChanged) changedFields += "repeatEndEpochDay"
        if (autoSkipChanged) changedFields += "repeatAutoSkipOverdue"

        if (changedFields.isNotEmpty()) {
            val updated = row.copy(
                title = title,
                notes = notes,
                dueAt = dueAt,
                startAt = startAt,
                endAt = endAt,
                important = important,
                urgent = urgent,
                reminderMinutes = reminderMinutes,
                repeatMode = repeatMode,
                repeatWeekdays = repeatWeekdays,
                repeatIntervalDays = repeatIntervalDays,
                repeatEndEpochDay = repeatEndEpochDay,
                repeatAutoSkipOverdue = repeatAutoSkipOverdue
            )
            // 核心 save 负责规则变更时的 effectiveEpochDay 刷新、当前期调整与对账。
            blocking { repo.save(updated, nowProvider(), ZoneId.systemDefault()) }
            // 与 ScheduleViewModel.saveTask 一致：改期到今天/以后时清掉「移出我的一天」标记。
            if (dueAtChanged && dueAt != null && !DateLabels.toDate(dueAt).isBefore(LocalDate.now())) {
                blocking { repo.undismiss(row.id) }
            }
            afterWrite(reconcileReminders = true)
        }

        val entity = data.entity("task", id) ?: return null
        return TaskUpdateOutcome(entity = entity, changed = changedFields.isNotEmpty(), changedFields = changedFields)
    }

    override fun setTaskDone(
        id: String,
        done: Boolean,
        backlogAction: RepeatBacklogAction?,
        undoLabel: String
    ): TaskDoneOutcome? {
        val row = data.findTaskRow(id) ?: return null
        val occurrences = blocking { repo.occurrencesOf(row.id) }
        val repeating = occurrences.isNotEmpty() || row.repeatMode != RepeatRule.MODE_NONE
        // 快速路径只用于普通任务：重复任务的完成/撤销由核心按 occurrence 状态机判断。
        if (!repeating && row.done == done) {
            return TaskDoneOutcome(
                entity = data.entity("task", id) ?: return null,
                done = row.done,
                doneAt = row.doneAt,
                changed = false
            )
        }
        val action = when (backlogAction) {
            RepeatBacklogAction.SKIP -> CoreBacklogAction.SKIP
            RepeatBacklogAction.KEEP, null -> CoreBacklogAction.KEEP
        }
        val expectedChange = if (done) {
            RepeatRules.activeOccurrence(occurrences) != null || !repeating
        } else {
            RepeatRules.latestDoneOccurrence(occurrences) != null || !repeating
        }
        val outcome = blocking {
            repo.completeTask(row.id, done, action, nowProvider(), ZoneId.systemDefault())
        }
        if (expectedChange) {
            blocking {
                // 与 toggleDone 一致：主动勾选会清掉「别再自动回来」的标记。
                repo.undismiss(row.id)
            }
            if (done) PomodoroAutoPause.onTaskCompleted(row.id)
            afterWrite(reconcileReminders = true)
        }
        val fresh = data.findTaskRow(id) ?: return null
        return TaskDoneOutcome(
            entity = data.entity("task", id) ?: return null,
            done = fresh.done,
            doneAt = fresh.doneAt,
            changed = expectedChange,
            overdueOthers = outcome?.overdueOthers ?: 0,
            skipped = outcome?.skipped ?: 0,
            pendingCount = outcome?.pendingCount ?: 0
        )
    }

    override fun stopRepeat(id: String, undoLabel: String): TaskRepeatStopOutcome? {
        val row = data.findTaskRow(id) ?: return null
        if (row.repeatMode == RepeatRule.MODE_NONE) {
            // 幂等：已经停止（或从未重复）不写 op，也不去动 occurrence 历史。
            return TaskRepeatStopOutcome(
                entity = data.entity("task", id) ?: return null,
                skippedBacklog = 0,
                keptOccurrenceEpochDay = null,
                alreadyStopped = true
            )
        }
        val result = blocking {
            repo.stopRepeat(row.id, nowProvider(), ZoneId.systemDefault())
        } ?: return null
        afterWrite(reconcileReminders = true)
        return TaskRepeatStopOutcome(
            entity = data.entity("task", id) ?: return null,
            skippedBacklog = result.skipped,
            keptOccurrenceEpochDay = result.keptOccurrence?.epochDay,
            alreadyStopped = false
        )
    }

    override fun moveTaskToList(
        id: String,
        listUuid: String?,
        listName: String,
        undoLabel: String
    ): TaskMoveOutcome? {
        val row = data.findTaskRow(id) ?: return null
        val target = listUuid?.let { uuid -> data.findListRow(uuid) ?: throw IllegalArgumentException("清单不存在") }
        val name = if (target == null) "收件箱" else target.name.ifBlank { listName.ifBlank { "收件箱" } }
        val changed = row.listId != target?.id || row.listName != name
        if (changed) {
            blocking { repo.moveListBatch(listOf(row.id), target?.id, name) }
            // 移动清单不影响提醒，只需刷新小组件（与 batchMoveList 一致）。
            refreshWidgets()
        }
        return TaskMoveOutcome(
            entity = data.entity("task", id) ?: return null,
            changed = changed
        )
    }

    // ------------------------------------------------------------------
    // 清单
    // ------------------------------------------------------------------

    override fun createList(name: String, colorIndex: Int?, note: String): ListCreateOutcome {
        val trimmed = name.trim()
        blocking { dao.listByName(trimmed) }?.let { existing ->
            return ListCreateOutcome(
                entity = data.entity("list", existing.uuid) ?: error("清单无法回查"),
                created = false
            )
        }
        val color = colorIndex ?: firstFreeListColor()
        val sortOrder = data.allListRows().size
        val id = blocking { repo.createList(trimmed, note, color, sortOrder) }
        val row = if (id > 0) {
            blocking { dao.listById(id) }
        } else {
            // 并发下可能刚被别的路径创建：按名字归并
            blocking { dao.listByName(trimmed) }
        } ?: error("清单已创建但无法回查")
        return ListCreateOutcome(
            entity = data.entity("list", row.uuid) ?: error("清单已创建但无法回查"),
            created = id > 0
        )
    }

    private fun firstFreeListColor(): Int {
        val used = data.allListRows().map { it.color }.toSet()
        return (LIST_COLOR_MIN..LIST_COLOR_MAX).firstOrNull { it !in used } ?: LIST_COLOR_MIN
    }

    override fun updateList(id: String, patch: ListPatch): ListUpdateOutcome? {
        val row = data.findListRow(id) ?: return null
        val changedFields = linkedSetOf<String>()
        val (name, nameChanged) = patch.name.resolve(row.name)
        val (note, noteChanged) = patch.note.resolve(row.note)
        val (color, colorChanged) = patch.colorIndex.resolve(row.color)
        if (nameChanged) changedFields += "name"
        if (noteChanged) changedFields += "note"
        if (colorChanged) changedFields += "colorIndex"
        if (changedFields.isNotEmpty()) {
            try {
                blocking {
                    db.withTransaction {
                        // 事务内复验重名（排除自身）：工具层的检查与这里之间可能有并发写入。
                        if (nameChanged) {
                            val duplicate = dao.listByName(name)
                            if (duplicate != null && duplicate.id != row.id) {
                                throw ListNameConflictException(name)
                            }
                        }
                        repo.updateList(row, name, note, color)
                    }
                }
            } catch (e: ListNameConflictException) {
                throw e
            } catch (e: android.database.sqlite.SQLiteConstraintException) {
                // 唯一索引兜底：并发插入同名清单时也给出明确冲突，而不是 INTERNAL。
                throw ListNameConflictException(name)
            }
        }
        val entity = data.entity("list", row.uuid) ?: return null
        return ListUpdateOutcome(
            entity = entity,
            changed = changedFields.isNotEmpty(),
            changedFields = changedFields
        )
    }

    // ------------------------------------------------------------------
    // 备忘
    // ------------------------------------------------------------------

    override fun createMemo(input: MemoCreateInput): MemoCreateResult {
        val now = nowProvider()
        val canonicalText = canonicalMemoMarkdown(input.text)
        require(canonicalText.isNotEmpty()) { "备忘内容规范化后不能为空" }
        val id = blocking {
            habitDao.upsertMemo(
                Memo(text = canonicalText, title = input.title, remindAt = input.remindAt, createdAt = now, updatedAt = now)
            )
        }
        val row = blocking { dao.memoById(id) } ?: error("备忘已创建但无法回查")
        afterWrite(reconcileReminders = true)
        val entityId = row.uuid.ifBlank { "local-$id" }
        return MemoCreateResult(
            id = entityId,
            entity = data.entity("memo", entityId) ?: error("备忘已创建但无法回查")
        )
    }

    override fun updateMemo(id: String, patch: MemoPatch): MemoUpdateOutcome? {
        val row = blocking { dao.memoByUuid(id) } ?: return null
        val changedFields = linkedSetOf<String>()
        val (rawText, textChanged) = patch.text.resolve(row.text)
        // 只有本次显式改正文才规范化；只改 title/remindAt 不触碰旧正文。
        val text = if (patch.text.isProvided) {
            canonicalMemoMarkdown(rawText).also {
                require(it.isNotEmpty()) { "备忘内容规范化后不能为空" }
            }
        } else {
            rawText
        }
        val (remindAt, remindChanged) = patch.remindAt.resolve(row.remindAt)
        val (title, titleChanged) = patch.title.resolve(row.title)
        if (textChanged) changedFields += "text"
        if (remindChanged) changedFields += "remindAt"
        if (titleChanged) changedFields += "title"
        if (changedFields.isNotEmpty()) {
            blocking {
                habitDao.upsertMemo(row.copy(text = text, title = title, remindAt = remindAt, updatedAt = nowProvider()))
            }
            afterWrite(reconcileReminders = true)
        }
        val entity = data.entity("memo", id) ?: return null
        return MemoUpdateOutcome(entity = entity, changed = changedFields.isNotEmpty(), changedFields = changedFields)
    }

    // ------------------------------------------------------------------
    // 习惯打卡
    // ------------------------------------------------------------------

    override fun setHabitDone(habitUuid: String, epochDay: Long, done: Boolean): HabitCheckInOutcome? {
        val habit = blocking { dao.habitByUuid(habitUuid) } ?: return null
        val date = java.time.LocalDate.ofEpochDay(epochDay)
        val today = Today.today.value
        if (!habit.isCheckableOn(date, today)) {
            val existingRejected = blocking { dao.habitLog(habitUuid, epochDay) } != null
            return HabitCheckInOutcome(
                done = existingRejected,
                logId = if (existingRejected) "$habitUuid@$epochDay" else null,
                epochDay = epochDay,
                changed = false,
                rejectedReason = "只能对未停用、开始日之后且不晚于今天、当天应做的习惯打卡或取消"
            )
        }
        val existing = blocking { dao.habitLog(habitUuid, epochDay) }
        val changed = when {
            done && existing == null -> {
                blocking {
                    habitDao.addLog(HabitLog(habitId = habit.id, epochDay = epochDay, habitUuid = habitUuid))
                }
                true
            }

            !done && existing != null -> {
                blocking { habitDao.removeLog(habit.id, epochDay) }
                true
            }

            else -> false
        }
        if (changed) afterWrite(reconcileReminders = true)
        val finalDone = blocking { dao.habitLog(habitUuid, epochDay) } != null
        return HabitCheckInOutcome(
            done = finalDone,
            logId = if (finalDone) "$habitUuid@$epochDay" else null,
            epochDay = epochDay,
            changed = changed
        )
    }

    // ------------------------------------------------------------------
    // 课表
    // ------------------------------------------------------------------

    override fun saveTimetable(settings: TimetableSettings): TimetableSettings {
        TimetablePrefs.save(app, settings)
        afterWrite(reconcileReminders = true)
        return TimetablePrefs.load(app)
    }

    override fun createCourse(input: CourseCreateInput): CourseWriteOutcome {
        val course = Course(
            name = input.name,
            room = input.room,
            teacher = input.teacher,
            weekday = input.weekday,
            startPeriod = input.startPeriod,
            endPeriod = input.endPeriod,
            weeks = input.weeks,
            color = input.colorIndex,
            note = input.note,
            createdAt = nowProvider()
        )
        val id = blocking { taskDao.upsertCourse(course) }
        val row = blocking { dao.courseById(id) } ?: error("课程已创建但无法回查")
        afterWrite(reconcileReminders = true)
        val entityId = row.uuid.ifBlank { "local-${row.id}" }
        return CourseWriteOutcome(
            entity = data.entity("course", entityId) ?: error("课程已创建但无法回查")
        )
    }

    override fun updateCourse(id: String, patch: CoursePatch): CourseUpdateOutcome? {
        val row = data.findCourseRow(id) ?: return null
        val changedFields = linkedSetOf<String>()
        val (name, nameChanged) = patch.name.resolve(row.name)
        val (room, roomChanged) = patch.room.resolve(row.room)
        val (teacher, teacherChanged) = patch.teacher.resolve(row.teacher)
        val (weekday, weekdayChanged) = patch.weekday.resolve(row.weekday)
        val (startPeriod, startChanged) = patch.startPeriod.resolve(row.startPeriod)
        val (endPeriod, endChanged) = patch.endPeriod.resolve(row.endPeriod)
        val (weeks, weeksChanged) = patch.weeks.resolve(row.weeks)
        val (color, colorChanged) = patch.colorIndex.resolve(row.color)
        val (note, noteChanged) = patch.note.resolve(row.note)
        if (nameChanged) changedFields += "name"
        if (roomChanged) changedFields += "room"
        if (teacherChanged) changedFields += "teacher"
        if (weekdayChanged) changedFields += "weekday"
        if (startChanged) changedFields += "startPeriod"
        if (endChanged) changedFields += "endPeriod"
        if (weeksChanged) changedFields += "weeks"
        if (colorChanged) changedFields += "colorIndex"
        if (noteChanged) changedFields += "note"
        if (changedFields.isNotEmpty()) {
            blocking {
                taskDao.upsertCourse(
                    row.copy(
                        name = name,
                        room = room,
                        teacher = teacher,
                        weekday = weekday,
                        startPeriod = startPeriod,
                        endPeriod = endPeriod,
                        weeks = weeks,
                        color = color,
                        note = note
                    )
                )
            }
            afterWrite(reconcileReminders = true)
        }
        val entity = data.entity("course", id) ?: return null
        return CourseUpdateOutcome(
            entity = entity,
            changed = changedFields.isNotEmpty(),
            changedFields = changedFields
        )
    }

    override fun archiveAndResetTimetable(): TimetableResetOutcome {
        val settings = TimetablePrefs.load(app)
        val courses = blocking { dao.allCourses() }
        val name = "%d 学期 · %d 周".format(settings.semesterMonday.year, settings.totalWeeks)
        val archiveId = try {
            blocking {
                db.withTransaction {
                    taskDao.insertArchive(
                        TimetableArchive(
                            name = name,
                            payload = TimetableCodec.encode(settings, courses),
                            courseCount = courses.size
                        )
                    )
                }
            }
        } catch (e: Exception) {
            return TimetableResetOutcome(
                archived = false,
                archiveId = null,
                archiveName = name,
                courseCount = courses.size,
                clearedCourses = 0,
                errorCode = "ARCHIVE_FAILED",
                errorMessage = "归档失败，课表未清空"
            )
        }
        // 归档已成功；清空失败必须如实返回失败（不能报 approved）。
        var cleared = 0
        var clearFailed = false
        try {
            blocking { db.withTransaction { taskDao.clearCourses() } }
            cleared = courses.size
        } catch (e: Exception) {
            clearFailed = true
            val remaining = runCatching { blocking { dao.allCourses().size } }.getOrDefault(courses.size)
            cleared = (courses.size - remaining).coerceAtLeast(0)
        }
        afterWrite(reconcileReminders = true)
        return TimetableResetOutcome(
            archived = true,
            archiveId = archiveId,
            archiveName = name,
            courseCount = courses.size,
            clearedCourses = cleared,
            errorCode = if (clearFailed) "CLEAR_FAILED" else null,
            errorMessage = if (clearFailed) {
                "已归档但清空课表失败（已清空 $cleared/${courses.size}）"
            } else {
                null
            }
        )
    }

    // ------------------------------------------------------------------
    // 同步动作
    // ------------------------------------------------------------------

    override fun syncNow(timeoutMs: Long): SyncTriggerOutcome {
        if (!SyncPrefs.enabled(app)) {
            return SyncTriggerOutcome(status = SyncTriggerStatus.SYNC_DISABLED)
        }
        if (!AiSyncState.syncing.compareAndSet(false, true)) {
            return SyncTriggerOutcome(status = SyncTriggerStatus.SYNC_BUSY)
        }
        return try {
            val pendingBefore = runCatching { SyncEngine.of(app).pendingCount() }.getOrDefault(0)
            val result = runBlocking {
                // 注意：withTimeoutOrNull 只能放弃等待，底层阻塞的网络调用无法被强杀；
                // 超时后调用返回 TIMEOUT，本轮同步可能仍在后台跑完（不重放已完成的写入）。
                withTimeoutOrNull(timeoutMs) {
                    withContext(Dispatchers.IO) {
                        runCatching { SyncEngine.of(app).syncNow(SyncEngine.shareDir(app)) }
                        LanSync.syncAllPaired(app)
                    }
                }
            }
            if (result == null) {
                SyncTriggerOutcome(
                    status = SyncTriggerStatus.TIMEOUT,
                    message = "同步在 ${timeoutMs}ms 内未完成，请稍后重试"
                )
            } else {
                val pendingAfter = runCatching { SyncEngine.of(app).pendingCount() }.getOrDefault(0)
                val message = sanitize(result.message)
                SyncPrefs.setLastSyncAt(app, nowProvider())
                SyncPrefs.setLastSyncMessage(app, message)
                SyncTriggerOutcome(
                    status = SyncTriggerStatus.OK,
                    sentOps = (pendingBefore - pendingAfter).coerceAtLeast(0),
                    applied = result.applied,
                    peersOk = result.ok,
                    peersFailed = (result.tried - result.ok).coerceAtLeast(0),
                    message = message
                )
            }
        } finally {
            AiSyncState.syncing.set(false)
        }
    }

    // ------------------------------------------------------------------
    // 内部
    // ------------------------------------------------------------------

    private fun <T> blocking(block: suspend () -> T): T = runBlocking { block() }

    /** 归一后的重复字段。 */
    private data class NormalizedRepeatFields(
        val mode: String,
        val weekdays: Int,
        val intervalDays: Int,
        val endEpochDay: Long?,
        val autoSkip: Boolean
    )

    /**
     * 写端归一（ToA §2.1）：只保留当前模式生效的字段，其它字段复位为默认值。
     *
     * 规则由核心 [RepeatRules.normalizedForSave] 单一实现，这里只做字段搬运；
     * 非法 mode 原样保留，交给核心 `save` 校验拒绝（不要在这里静默改成 NONE）。
     */
    private fun normalizeRepeatFields(
        mode: String,
        weekdays: Int,
        intervalDays: Int,
        endEpochDay: Long?,
        autoSkip: Boolean
    ): NormalizedRepeatFields {
        val normalized = RepeatRules.normalizedForSave(
            Task(
                title = "",
                repeatMode = mode,
                repeatWeekdays = weekdays,
                repeatIntervalDays = intervalDays,
                repeatEndEpochDay = endEpochDay,
                repeatAutoSkipOverdue = autoSkip
            )
        )
        return NormalizedRepeatFields(
            normalized.repeatMode,
            normalized.repeatWeekdays,
            normalized.repeatIntervalDays,
            normalized.repeatEndEpochDay,
            normalized.repeatAutoSkipOverdue
        )
    }

    /** 写库后的统一收尾：提醒对账 + 小组件刷新（与 ViewModel 的手工操作一致）。 */
    private fun afterWrite(reconcileReminders: Boolean) = afterWriteHook(reconcileReminders)

    private fun refreshWidgets() = afterWriteHook(false)

    private fun sanitize(raw: String?): String {
        if (raw.isNullOrBlank()) return "同步完成"
        return raw.map { if (it.isISOControl()) ' ' else it }
            .joinToString("")
            .replace(Regex("\\s+"), " ")
            .trim()
            .take(300)
    }

    private companion object {
        const val LIST_COLOR_MIN = 0
        const val LIST_COLOR_MAX = 18
    }
}
