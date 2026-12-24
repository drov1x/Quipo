package app.quipo.desktop

import app.quipo.ai.model.AiPermission
import app.quipo.core.FieldPatch
import app.quipo.core.ListFieldPatch
import app.quipo.core.ListDeleteStatus
import app.quipo.core.ListPatchStatus
import app.quipo.core.MemoFieldPatch
import app.quipo.core.Merger
import app.quipo.core.RepeatBacklogAction
import app.quipo.core.RepeatRule
import app.quipo.core.Store
import app.quipo.core.TaskFieldPatch
import app.quipo.core.TaskRepeatDraft
import app.quipo.core.TimetableSettings
import app.quipo.core.occurrenceEpochDay
import app.quipo.core.occurrenceStatus
import app.quipo.mcp.data.CourseCreateInput
import app.quipo.mcp.data.CourseCreateResult
import app.quipo.mcp.data.CoursePatch
import app.quipo.mcp.data.CourseUpdateOutcome
import app.quipo.mcp.data.FieldUpdate
import app.quipo.mcp.data.HabitCheckInOutcome
import app.quipo.mcp.data.ListCreateOutcome
import app.quipo.mcp.data.ListPatch
import app.quipo.mcp.data.ListUpdateOutcome
import app.quipo.mcp.data.ListUpdateStatus
import app.quipo.mcp.data.McpCounts
import app.quipo.mcp.data.McpDataPort
import app.quipo.mcp.data.McpPomodoroSession
import app.quipo.mcp.data.McpSyncStatus
import app.quipo.mcp.data.McpTimetableArchive
import app.quipo.mcp.data.McpWritePort
import app.quipo.mcp.data.MemoCreateInput
import app.quipo.mcp.data.MemoCreateResult
import app.quipo.mcp.data.MemoPatch
import app.quipo.mcp.data.MemoUpdateOutcome
import app.quipo.mcp.data.SyncTriggerOutcome
import app.quipo.mcp.data.SyncTriggerStatus
import app.quipo.mcp.data.TaskCreateInput
import app.quipo.mcp.data.TaskCreateResult
import app.quipo.mcp.data.TaskDoneOutcome
import app.quipo.mcp.data.TaskMoveOutcome
import app.quipo.mcp.data.TaskPatch
import app.quipo.mcp.data.TaskRepeatStopOutcome
import app.quipo.mcp.data.TaskUpdateOutcome
import app.quipo.mcp.data.TimetableStartNewOutcome
import app.quipo.mcp.host.McpModes
import app.quipo.mcp.host.McpSettings
import app.quipo.mcp.protocol.McpToolException
import app.quipo.mcp.protocol.ToolOrigin
import app.quipo.mcp.tools.DeleteItemOutcome
import app.quipo.mcp.tools.DeleteKind
import app.quipo.mcp.tools.McpDeletePort
import app.quipo.sync.engine.SyncManager
import java.util.concurrent.CancellationException
import java.util.concurrent.ExecutionException
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/**
 * 桌面主进程的 MCP 数据端口：只读（P0）+ 写入（P1）+ 删除（P2）。
 *
 * - 查询转发到 [Store] 的公共投影查询；同步状态只按白名单字段映射，
 *   地址、配对码、共享目录、deviceId、原始错误都不经过这里。
 * - 写入映射到 `:core` 的锁内 patch API，未提供字段保持不变，显式 null 才会清空。
 * - 删除是 coordinator 唯一的实际删除入口：先校验存在/墓碑，再调用 [Store.deleteEntity]。
 * - `sync_trigger` 在独立 daemon 线程执行，带超时；超时不会取消底层同步。
 */
class McpDesktopAdapter(
    private val store: Store,
    private val syncManager: SyncManager,
    /**
     * 本机数据被 MCP 写/删成功后调用，用于让桌面主界面刷新。
     * 默认空实现保持现有调用与测试兼容；回调在 Store 锁之外执行。
     */
    private val onLocalMutation: () -> Unit = {}
) : McpDataPort, McpWritePort, McpDeletePort {

    /** 同步动作专用线程：daemon，不阻塞调用线程，也不在 Store 锁内执行。 */
    private val syncExecutor: ExecutorService = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "mcp-sync-now").apply { isDaemon = true }
    }

    // ------------------------------------------------------------------
    // 只读端口
    // ------------------------------------------------------------------

    override fun tasks(): List<Merger.Entity> = store.tasks()

    override fun lists(): List<Merger.Entity> = store.lists()

    override fun memos(): List<Merger.Entity> = store.memos()

    override fun habits(): List<Merger.Entity> = store.habits()

    override fun courses(): List<Merger.Entity> = store.courses()

    override fun habitLogs(): List<Merger.Entity> = store.habitLogs()

    override fun entity(type: String, id: String): Merger.Entity? = store.entity(type, id)

    override fun tombstone(type: String, id: String): Merger.Entity? = store.tombstone(type, id)

    override fun subtasksOf(taskUuid: String): List<Merger.Entity> = store.subtasksOf(taskUuid)

    override fun allOccurrences(): List<Merger.Entity> = store.allOccurrences()

    override fun promotions(day: String): Set<String> = store.promotions(day)

    override fun dismissed(): Set<String> = store.dismissed()

    override fun pomodoroSessions(): List<McpPomodoroSession> =
        store.pomodoroContributions().sortedBy { it.startedAt }.map { session ->
            McpPomodoroSession(
                taskId = session.taskUuid,
                startedAt = session.startedAt,
                minutes = session.minutes,
                epochDay = session.epochDay,
                minuteOfDay = session.minuteOfDay,
                tzOffsetMinutes = session.tzOffsetMinutes,
                origin = session.origin,
                id = session.uuid
            )
        }

    override fun timetable(): TimetableSettings = store.timetableSettings()

    override fun timetableArchives(): List<McpTimetableArchive> =
        store.timetableArchives().map { record ->
            McpTimetableArchive(
                id = record.id,
                name = record.name,
                payload = record.payload,
                courseCount = record.courseCount,
                createdAt = record.createdAt
            )
        }

    override fun counts(): McpCounts {
        val counts = store.counts()
        return McpCounts(
            ops = counts.ops,
            entities = counts.entities,
            tombstones = counts.tombstones,
            pending = counts.pending
        )
    }

    override fun syncStatus(): McpSyncStatus {
        val status = syncManager.status()
        return McpSyncStatus(
            enabled = status.enabled,
            autoSync = status.autoSync,
            instantSync = status.instantSync,
            lanEnabled = status.lanEnabled,
            scopes = status.scopes,
            serverRunning = status.serverRunning,
            mdnsRunning = status.mdnsRunning,
            syncing = status.syncing,
            peerCount = status.peers.size,
            lastSyncAt = status.lastSyncAt,
            lastSyncOk = status.lastSyncAt > 0 && status.lastError.isBlank()
        )
    }

    // ------------------------------------------------------------------
    // 写入端口（P1）
    // ------------------------------------------------------------------

    override fun createTask(input: TaskCreateInput): TaskCreateResult {
        val repeat = if (input.repeatMode == RepeatRule.MODE_NONE) {
            null
        } else {
            TaskRepeatDraft(
                mode = input.repeatMode,
                weekdays = input.repeatWeekdays,
                intervalDays = input.repeatIntervalDays,
                endEpochDay = input.repeatEndEpochDay,
                autoSkipOverdue = input.repeatAutoSkipOverdue
            )
        }
        val id = store.createTask(
            title = input.title,
            dueAt = input.dueAt,
            important = input.important,
            urgent = input.urgent,
            listName = input.listName,
            notes = input.notes,
            listUuid = input.listUuid,
            reminderMinutes = input.reminderMinutes,
            startAt = input.startAt,
            endAt = input.endAt,
            repeat = repeat
        )
        val entity = store.entity("task", id)
            ?: throw IllegalStateException("任务已创建但无法回查")
        onLocalMutation()
        return TaskCreateResult(id = id, entity = entity)
    }

    override fun updateTask(id: String, patch: TaskPatch, undoLabel: String): TaskUpdateOutcome? {
        val outcome = withToolArguments("tasks_update") {
            val result = store.updateTaskFields(
                id = id,
                patch = TaskFieldPatch(
                    title = patch.title.toFieldPatch(),
                    notes = patch.notes.toFieldPatch(),
                    dueAt = patch.dueAt.toFieldPatch(),
                    startAt = patch.startAt.toFieldPatch(),
                    endAt = patch.endAt.toFieldPatch(),
                    important = patch.important.toFieldPatch(),
                    urgent = patch.urgent.toFieldPatch(),
                    reminderMinutes = patch.reminderMinutes.toFieldPatch(),
                    repeatMode = patch.repeatMode.toFieldPatch(),
                    repeatWeekdays = patch.repeatWeekdays.toFieldPatch(),
                    repeatIntervalDays = patch.repeatIntervalDays.toFieldPatch(),
                    repeatEndEpochDay = patch.repeatEndEpochDay.toFieldPatch(),
                    repeatAutoSkipOverdue = patch.repeatAutoSkipOverdue.toFieldPatch()
                ),
                undoLabel = undoLabel
            ) ?: return@withToolArguments null
            TaskUpdateOutcome(
                entity = result.entity,
                changed = result.changed,
                changedFields = result.changedFields.toSet()
            )
        }
        if (outcome != null) onLocalMutation()
        return outcome
    }

    override fun setTaskDone(
        id: String,
        done: Boolean,
        undoLabel: String,
        backlogAction: RepeatBacklogAction?
    ): TaskDoneOutcome? {
        val result = store.setTaskDone(
            id = id,
            done = done,
            undoLabel = undoLabel,
            backlogAction = backlogAction ?: RepeatBacklogAction.KEEP
        ) ?: return null
        val outcome = TaskDoneOutcome(
            entity = result.entity,
            done = result.done,
            doneAt = result.doneAt,
            changed = result.changed,
            completedOccurrence = result.completedOccurrence,
            overdueOthers = result.overdueOthers,
            skippedBacklog = result.skippedBacklog,
            pendingCount = result.pendingCount,
            activeOccurrence = result.activeOccurrence
        )
        onLocalMutation()
        return outcome
    }

    override fun stopRepeat(id: String, undoLabel: String): TaskRepeatStopOutcome? {
        val outcome = synchronized(store) {
            val current = store.entity("task", id)?.takeIf { !it.deleted } ?: return@synchronized null
            val result = store.stopRepeat(id, undoLabel)
            if (result != null) {
                TaskRepeatStopOutcome(
                    entity = result.entity,
                    skippedBacklog = result.skippedBacklog,
                    keptOccurrenceEpochDay = result.keptOccurrence?.occurrenceEpochDay(),
                    alreadyStopped = result.alreadyStopped
                )
            } else {
                // 非重复/已停止：幂等成功，不改库；保留期若存在也一并报告。
                TaskRepeatStopOutcome(
                    entity = current,
                    skippedBacklog = 0,
                    keptOccurrenceEpochDay = store.taskOccurrences(id)
                        .firstOrNull { it.occurrenceStatus() == RepeatRule.STATUS_PENDING }
                        ?.occurrenceEpochDay(),
                    alreadyStopped = true
                )
            }
        }
        if (outcome != null && !outcome.alreadyStopped) onLocalMutation()
        return outcome
    }

    override fun moveTaskToList(
        id: String,
        listUuid: String?,
        listName: String,
        undoLabel: String
    ): TaskMoveOutcome? {
        val result = store.moveTaskToSingleList(id, listUuid, listName, undoLabel) ?: return null
        val outcome = TaskMoveOutcome(entity = result.entity, changed = result.changed)
        onLocalMutation()
        return outcome
    }

    override fun createList(name: String, colorIndex: Int?, note: String): ListCreateOutcome {
        val outcome = withToolArguments("lists_create") {
            synchronized(store) {
                val trimmed = name.trim()
                // Store.createList 同名归并；先查一次以便区分「新建」与「复用」。
                val existing = store.lists().firstOrNull { (it.data["name"] as? String) == trimmed }
                if (existing != null) {
                    ListCreateOutcome(entity = existing, created = false)
                } else {
                    val id = store.createList(trimmed, colorIndex, note)
                    val entity = store.entity("list", id)
                        ?: throw IllegalStateException("清单已创建但无法回查")
                    ListCreateOutcome(entity = entity, created = true)
                }
            }
        }
        onLocalMutation()
        return outcome
    }

    override fun updateList(id: String, patch: ListPatch): ListUpdateOutcome {
        val result = withToolArguments("lists_update") {
            store.updateListFields(
                id = id,
                patch = ListFieldPatch(
                    name = patch.name.toFieldPatch(),
                    note = patch.note.toFieldPatch(),
                    colorIndex = patch.colorIndex.toFieldPatch()
                )
            )
        }
        if (result.status == ListPatchStatus.UPDATED && result.changed) onLocalMutation()
        return ListUpdateOutcome(
            status = when (result.status) {
                ListPatchStatus.UPDATED -> ListUpdateStatus.UPDATED
                ListPatchStatus.NOT_FOUND -> ListUpdateStatus.NOT_FOUND
                ListPatchStatus.NAME_CONFLICT -> ListUpdateStatus.NAME_CONFLICT
            },
            entity = result.entity,
            changed = result.changed,
            changedFields = result.changedFields.toSet()
        )
    }

    override fun createMemo(input: MemoCreateInput): MemoCreateResult {
        // MCP 写入同样落 canonical（与编辑器保存同一函数，幂等）；规范化后无内容则拒绝。
        val id = store.createMemo(canonicalMemoText(input.text), input.remindAt, input.title)
        val entity = store.entity("memo", id)
            ?: throw IllegalStateException("备忘已创建但无法回查")
        onLocalMutation()
        return MemoCreateResult(id = id, entity = entity)
    }

    override fun updateMemo(id: String, patch: MemoPatch): MemoUpdateOutcome? {
        val outcome = withToolArguments("memos_update") {
            val result = store.updateMemoFields(
                id = id,
                patch = MemoFieldPatch(
                    text = when (val textPatch = patch.text) {
                        is FieldUpdate.Set -> app.quipo.core.FieldPatch.Present(canonicalMemoText(textPatch.value))
                        FieldUpdate.Unchanged -> app.quipo.core.FieldPatch.Absent
                    },
                    remindAt = patch.remindAt.toFieldPatch(),
                    title = patch.title.toFieldPatch()
                )
            ) ?: return@withToolArguments null
            MemoUpdateOutcome(
                entity = result.entity,
                changed = result.changed,
                changedFields = result.changedFields.toSet()
            )
        }
        if (outcome != null) onLocalMutation()
        return outcome
    }

    override fun setHabitDone(habitUuid: String, epochDay: Long, done: Boolean): HabitCheckInOutcome? {
        val result = store.setHabitDone(habitUuid, epochDay, done) ?: return null
        val outcome = HabitCheckInOutcome(
            done = result.done,
            logId = if (result.done) result.habitLogId else null,
            epochDay = result.epochDay,
            changed = result.changed
        )
        onLocalMutation()
        return outcome
    }

    /**
     * MCP 备忘正文的共用入口：canonical 后必须非空。
     *
     * 原始入参长度仍由工具层按 20000 码点校验；canonical 只可能改变格式，若规范化后
     * 没有内容（如只有空代码块/空标题）则整条请求拒绝，不落库、不更新原记录、不推进 updatedAt。
     */
    private fun canonicalMemoText(raw: String): String {
        val canonical = canonicalMemoMarkdown(raw)
        if (canonical.isBlank()) {
            throw McpToolException(
                code = "INVALID_ARGUMENT",
                message = "text: 内容不能为空（规范化后无内容）",
                retryable = false
            )
        }
        return canonical
    }

    // ------------------------------------------------------------------
    // 课表 / 课程
    // ------------------------------------------------------------------

    override fun createCourse(input: CourseCreateInput): CourseCreateResult {
        val id = store.createCourse(
            name = input.name,
            room = input.room,
            teacher = input.teacher,
            weekday = input.weekday,
            startPeriod = input.startPeriod,
            endPeriod = input.endPeriod,
            weeks = input.weeks,
            colorIndex = input.colorIndex,
            note = input.note
        )
        val entity = store.entity("course", id)
            ?: throw IllegalStateException("课程已创建但无法回查")
        onLocalMutation()
        return CourseCreateResult(id = id, entity = entity)
    }

    override fun updateCourse(id: String, patch: CoursePatch): CourseUpdateOutcome? {
        val outcome = synchronized(store) {
            val current = store.entity("course", id)?.takeIf { !it.deleted } ?: return@synchronized null
            val oldName = current.data["name"]?.toString() ?: ""
            val oldRoom = current.data["room"]?.toString() ?: ""
            val oldTeacher = current.data["teacher"]?.toString() ?: ""
            val oldWeekday = (current.data["weekday"] as? Number)?.toInt() ?: 1
            val oldStart = (current.data["startPeriod"] as? Number)?.toInt() ?: 1
            val oldEnd = (current.data["endPeriod"] as? Number)?.toInt() ?: oldStart
            val oldWeeks = current.data["weeks"]?.toString() ?: ""
            val oldColor = (current.data["color"] as? Number)?.toInt() ?: 0
            val oldNote = current.data["note"]?.toString() ?: ""

            fun <T> merged(update: FieldUpdate<T>, old: T): T = when (update) {
                is FieldUpdate.Set -> update.value
                FieldUpdate.Unchanged -> old
            }

            val name = merged(patch.name, oldName)
            val room = merged(patch.room, oldRoom)
            val teacher = merged(patch.teacher, oldTeacher)
            val weekday = merged(patch.weekday, oldWeekday)
            val start = merged(patch.startPeriod, oldStart)
            val end = merged(patch.endPeriod, oldEnd)
            val weeks = merged(patch.weeks, oldWeeks)
            val color = merged(patch.colorIndex, oldColor)
            val note = merged(patch.note, oldNote)

            val changedFields = buildList {
                if (name != oldName) add("name")
                if (room != oldRoom) add("room")
                if (teacher != oldTeacher) add("teacher")
                if (weekday != oldWeekday) add("weekday")
                if (start != oldStart) add("startPeriod")
                if (end != oldEnd) add("endPeriod")
                if (weeks != oldWeeks) add("weeks")
                if (color != oldColor) add("colorIndex")
                if (note != oldNote) add("note")
            }
            if (changedFields.isNotEmpty()) {
                store.updateCourse(
                    course = current,
                    name = name,
                    room = room,
                    teacher = teacher,
                    weekday = weekday,
                    startPeriod = start,
                    endPeriod = end,
                    weeks = weeks,
                    colorIndex = color,
                    note = note
                )
            }
            CourseUpdateOutcome(
                entity = store.entity("course", id) ?: current,
                changed = changedFields.isNotEmpty(),
                changedFields = changedFields.toSet()
            )
        }
        if (outcome != null && outcome.changed) onLocalMutation()
        return outcome
    }

    override fun saveTimetable(settings: TimetableSettings) {
        store.saveTimetable(settings)
        onLocalMutation()
    }

    override fun addTimetableArchive(name: String, payload: String, courseCount: Int): Long {
        val id = store.addTimetableArchive(name, payload, courseCount)
        onLocalMutation()
        return id
    }

    override fun deleteTimetableArchive(id: Long): Boolean {
        val deleted = synchronized(store) {
            if (store.timetableArchives().none { it.id == id }) {
                false
            } else {
                store.deleteTimetableArchive(id)
                true
            }
        }
        if (deleted) onLocalMutation()
        return deleted
    }

    override fun startNewTimetable(
        archiveName: String,
        payload: String,
        courseCount: Int
    ): TimetableStartNewOutcome {
        val outcome = synchronized(store) {
            val (archiveId, deleted) = store.archiveAndClearCourses(archiveName, payload, courseCount)
            TimetableStartNewOutcome(
                archiveId = archiveId,
                archiveName = archiveName,
                courseCount = courseCount,
                deletedCount = deleted
            )
        }
        onLocalMutation()
        return outcome
    }

    // ------------------------------------------------------------------
    // 同步动作
    // ------------------------------------------------------------------

    override fun syncNow(timeoutMs: Long): SyncTriggerOutcome {
        val status = syncManager.status()
        syncPrecheckOutcome(status.enabled, status.syncing)?.let { return it }

        val future = try {
            syncExecutor.submit<SyncManager.Outcome> { syncManager.syncNow() }
        } catch (_: RejectedExecutionException) {
            return SyncTriggerOutcome(SyncTriggerStatus.SYNC_DISABLED, message = "同步未启用")
        }

        return try {
            mapSyncOutcome(future.get(timeoutMs.coerceAtLeast(1L), TimeUnit.MILLISECONDS))
        } catch (_: TimeoutException) {
            // 不取消底层同步：让它继续跑完，调用方只得到超时结果。
            SyncTriggerOutcome(SyncTriggerStatus.TIMEOUT, message = "同步未在限定时间内完成")
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            SyncTriggerOutcome(SyncTriggerStatus.TIMEOUT, message = "同步等待被中断")
        } catch (_: CancellationException) {
            SyncTriggerOutcome(SyncTriggerStatus.TIMEOUT, message = "同步已取消")
        } catch (_: ExecutionException) {
            // 不暴露原始异常文本。
            SyncTriggerOutcome(SyncTriggerStatus.OK, message = "同步失败")
        }
    }

    /** 应用退出/测试清理时停止同步线程池；不中断正在进行的同步（线程本身是 daemon）。 */
    fun close() {
        syncExecutor.shutdown()
    }

    // ------------------------------------------------------------------
    // 删除端口（P2）
    // ------------------------------------------------------------------

    override fun delete(kind: DeleteKind, id: String): DeleteItemOutcome {
        val outcome = synchronized(store) {
            try {
                when (kind) {
                    DeleteKind.TASK -> checkedDelete("task", id) { store.deleteEntity("task", id) }
                    DeleteKind.MEMO -> checkedDelete("memo", id) { store.deleteEntity("memo", id) }
                    DeleteKind.HABIT -> checkedDelete("habit", id) { store.deleteHabit(id) }
                    DeleteKind.COURSE -> {
                        val course = store.entity("course", id)
                        if (course != null) {
                            checkedDelete("course", id) { store.deleteCourse(course) }
                        } else {
                            presenceOutcome("course", id)
                        }
                    }

                    DeleteKind.LIST -> when (store.deleteList(id, allowOnlyEmpty = true).status) {
                        ListDeleteStatus.DELETED -> DeleteItemOutcome(DeleteItemOutcome.RESULT_DELETED)
                        ListDeleteStatus.NOT_FOUND ->
                            DeleteItemOutcome(DeleteItemOutcome.RESULT_NOT_FOUND, "NOT_FOUND")
                        ListDeleteStatus.ALREADY_DELETED ->
                            DeleteItemOutcome(DeleteItemOutcome.RESULT_ALREADY_DELETED, "ALREADY_DELETED")
                        ListDeleteStatus.NOT_EMPTY ->
                            DeleteItemOutcome(DeleteItemOutcome.RESULT_NOT_DELETED, "LIST_NOT_EMPTY")
                    }

                    DeleteKind.TIMETABLE_ARCHIVE -> {
                        val archiveId = id.trim().toLongOrNull()
                        if (archiveId != null && store.timetableArchives().any { it.id == archiveId }) {
                            store.deleteTimetableArchive(archiveId)
                            DeleteItemOutcome(DeleteItemOutcome.RESULT_DELETED)
                        } else {
                            DeleteItemOutcome(DeleteItemOutcome.RESULT_NOT_FOUND, "NOT_FOUND")
                        }
                    }
                }
            } catch (_: Exception) {
                // 绝不能把异常吞成「已删除」。
                DeleteItemOutcome(DeleteItemOutcome.RESULT_FAILED, "INTERNAL")
            }
        }
        if (outcome.result == DeleteItemOutcome.RESULT_DELETED) onLocalMutation()
        return outcome
    }

    /** 存在且无墓碑才执行删除，避免给不存在的 id 造墓碑；调用方必须持有 Store 锁。 */
    private fun checkedDelete(type: String, id: String, delete: () -> Unit): DeleteItemOutcome {
        val entity = store.entity(type, id)
        val tombstone = store.tombstone(type, id)
        return when {
            entity != null && tombstone == null -> {
                delete()
                DeleteItemOutcome(DeleteItemOutcome.RESULT_DELETED)
            }

            entity != null || tombstone != null ->
                DeleteItemOutcome(DeleteItemOutcome.RESULT_ALREADY_DELETED, "ALREADY_DELETED")

            else -> DeleteItemOutcome(DeleteItemOutcome.RESULT_NOT_FOUND, "NOT_FOUND")
        }
    }

    private fun presenceOutcome(type: String, id: String): DeleteItemOutcome =
        if (store.tombstone(type, id) != null) {
            DeleteItemOutcome(DeleteItemOutcome.RESULT_ALREADY_DELETED, "ALREADY_DELETED")
        } else {
            DeleteItemOutcome(DeleteItemOutcome.RESULT_NOT_FOUND, "NOT_FOUND")
        }
}

// ---------------------------------------------------------------------------
// 映射辅助（internal 便于单元测试）
// ---------------------------------------------------------------------------

/** MCP 的字段更新意图 → core 的锁内 patch 值；Unchanged 必须映射为 Absent。 */
private fun <T> FieldUpdate<T>.toFieldPatch(): FieldPatch<T> = when (this) {
    is FieldUpdate.Unchanged -> FieldPatch.Absent
    is FieldUpdate.Set -> FieldPatch.Present(value)
}

/**
 * 调用 Store 的 patch API，把参数校验异常转成工具层可识别的 [McpToolException]。
 *
 * `WriteTools` 不捕获端口异常；协议层只把 [McpToolException] 转成结构化工具错误，
 * 其它异常会变成 INTERNAL。这里只转换 [IllegalArgumentException]，消息只含字段名/范围。
 */
private inline fun <T> withToolArguments(operation: String, block: () -> T): T = try {
    block()
} catch (e: IllegalArgumentException) {
    val detail = e.message?.take(300)?.takeIf { it.isNotBlank() } ?: "参数无效"
    throw McpToolException(code = "INVALID_ARGUMENT", message = "$operation: $detail", retryable = false)
}

/** 同步前置检查：未启用 → SYNC_DISABLED；已在同步 → SYNC_BUSY；否则 null（可以真正触发）。 */
internal fun syncPrecheckOutcome(enabled: Boolean, syncing: Boolean): SyncTriggerOutcome? = when {
    !enabled -> SyncTriggerOutcome(SyncTriggerStatus.SYNC_DISABLED, message = "同步未启用")
    syncing -> SyncTriggerOutcome(SyncTriggerStatus.SYNC_BUSY, message = "已有同步在进行中")
    else -> null
}

/**
 * 删除确认的逐项权限复验：AI 页与外部 MCP 的权限互相独立，按队列项的入队来源判断。
 *
 * - AI：只有 AI 设置为 read_write 才允许；
 * - MCP：MCP 已启用且不是 read_only；
 * - 应用正在退出时一律拒绝。
 */
internal fun originAllowed(
    origin: ToolOrigin,
    shuttingDown: Boolean,
    aiPermission: AiPermission?,
    mcpSettings: McpSettings?
): Boolean {
    if (shuttingDown) return false
    return when (origin) {
        ToolOrigin.AI -> aiPermission == AiPermission.READ_WRITE
        ToolOrigin.MCP ->
            mcpSettings != null && mcpSettings.enabled && mcpSettings.mode != McpModes.READ_ONLY
    }
}

/**
 * 把 [SyncManager.Outcome] 映射成只含计数与安全摘要的 [SyncTriggerOutcome]。
 *
 * 竞态兜底：预检查之后另一线程可能刚好开始/关闭同步，此时 Outcome.message 是
 * `正在同步中` / `同步已关闭`，分别映射为 BUSY / DISABLED。绝不透传原始 message。
 */
internal fun mapSyncOutcome(outcome: SyncManager.Outcome): SyncTriggerOutcome = when {
    outcome.message == "正在同步中" ->
        SyncTriggerOutcome(SyncTriggerStatus.SYNC_BUSY, message = "已有同步在进行中")

    outcome.message == "同步已关闭" ->
        SyncTriggerOutcome(SyncTriggerStatus.SYNC_DISABLED, message = "同步未启用")

    else -> SyncTriggerOutcome(
        status = SyncTriggerStatus.OK,
        sentOps = outcome.sentOps,
        applied = outcome.applied,
        peersOk = outcome.peersOk,
        peersFailed = outcome.peersFailed,
        message = when {
            outcome.peersFailed > 0 -> "部分设备同步失败"
            !outcome.ok -> "同步未完全成功"
            else -> "同步完成"
        }
    )
}
