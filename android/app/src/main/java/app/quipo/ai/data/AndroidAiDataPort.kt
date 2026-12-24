package app.quipo.ai.data

import android.content.Context
import app.quipo.data.AppDatabase
import app.quipo.data.Course
import app.quipo.data.Habit
import app.quipo.data.HabitLog
import app.quipo.data.Memo
import app.quipo.data.Subtask
import app.quipo.data.SyncPrefs
import app.quipo.data.Task
import app.quipo.data.TaskList
import app.quipo.data.TaskOccurrence
import app.quipo.data.TimetableArchive
import app.quipo.data.TimetablePrefs
import app.quipo.domain.TimetableSettings
import app.quipo.sync.LanSync
import java.time.Instant
import java.time.ZoneId
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 进程内「同步正在运行」标记。
 *
 * Android 的 LanSync 没有暴露运行中状态，AI 的 `sync_status`/`sync_trigger` 需要它：
 * 触发时置位、结束（含超时）复位。只影响状态展示与并发保护，不参与同步算法本身。
 */
object AiSyncState {
    val syncing: AtomicBoolean = AtomicBoolean(false)
}

/**
 * AI 工具的 Android 只读数据端口。
 *
 * - 业务表通过 Room 的 [AiDao] 读取；同步内部表（`sync_alias`/`sync_tombstone`/
 *   `sync_op`/`sync_outbox`）用 [androidx.sqlite.db.SupportSQLiteDatabase] 直接查询，
 *   与 SyncEngine 的既有做法一致（这些表不是 Room 实体）。
 * - 实体 id 统一用跨端稳定 id（`uuid`；habit_log 为 `habitUuid@epochDay`），
 *   清单 id 会按 `sync_alias` 归一到 canonical uuid（与 SyncEngine 同规则，最多 8 跳防环）。
 * - 端口只读：不写库、不触发同步、不改提醒。
 */
class AndroidAiDataPort(
    context: Context,
    private val db: AppDatabase = AppDatabase.get(context),
    private val nowProvider: () -> Long = { System.currentTimeMillis() },
    private val zoneProvider: () -> ZoneId = { ZoneId.systemDefault() }
) : AiDataPort {

    private val app: Context = context.applicationContext
    private val dao = db.aiDao()
    private val sql = db.openHelper.writableDatabase

    // ------------------------------------------------------------------
    // 读取
    // ------------------------------------------------------------------

    override fun tasks(): List<AiEntity> {
        val lists = dao.allLists()
        val byId = lists.associateBy { it.id }
        val canonicalByUuid = lists.associate { it.uuid to (canonicalListUuid(it.uuid) ?: it.uuid) }
        val pomodoroCounts = dao.allPomodoroContributions()
            .groupBy { it.taskUuid }
            .mapValues { (_, rows) -> rows.sumOf { it.count } }
        return dao.allTasks().map { task ->
            taskEntity(task, byId, canonicalByUuid, pomodoroCounts[task.uuid] ?: 0)
        }
    }

    override fun taskOccurrences(): List<AiEntity> = dao.allOccurrences().map { occurrenceEntity(it) }

    override fun lists(): List<AiEntity> = dao.allLists().map { listEntity(it) }

    override fun memos(): List<AiEntity> = dao.allMemos().map { memoEntity(it) }

    override fun habits(): List<AiEntity> = dao.allHabits().map { habitEntity(it) }

    override fun habitLogs(): List<AiEntity> {
        // 一次构建 habitId→uuid 映射：旧日志 habitUuid 为空时不再逐条全表查习惯。
        val uuidById = dao.allHabits().associate { it.id to it.uuid }
        return dao.allHabitLogs().map { logEntity(it, uuidById) }
    }

    override fun courses(): List<AiEntity> = dao.allCourses().map { courseEntity(it) }

    override fun timetableArchives(): List<AiEntity> = dao.allArchives().map { archiveEntity(it) }

    override fun timetable(): TimetableSettings = TimetablePrefs.load(app)

    /**
     * 番茄统计的唯一来源：同步贡献（本地 + 各设备），不暴露原始会话表。
     *
     * 这里只投影统计需要的字段（时间、分钟、任务），不含 runToken/备注等内部字段。
     */
    override fun pomodoroSessions(): List<AiPomodoroSession> =
        dao.allPomodoroContributions().map {
            AiPomodoroSession(
                startedAt = it.startedAt,
                minutes = it.minutes,
                epochDay = it.epochDay,
                minuteOfDay = it.minuteOfDay,
                tzOffsetMinutes = it.tzOffsetMinutes,
                taskUuid = it.taskUuid
            )
        }

    override fun entity(type: String, id: String): AiEntity? = when (type) {
        "task" -> findTask(id)?.let { task ->
            val lists = dao.allLists()
            taskEntity(
                task,
                lists.associateBy { it.id },
                lists.associate { it.uuid to (canonicalListUuid(it.uuid) ?: it.uuid) },
                // 番茄统计按贡献聚合，不展示兼容字段 pomodoroDone。
                dao.allPomodoroContributions().filter { it.taskUuid == task.uuid }.sumOf { it.count }
            )
        }

        "list" -> {
            val canonical = canonicalListUuid(id) ?: id
            (dao.listByUuid(canonical) ?: dao.listByUuid(id))?.let { listEntity(it) }
        }

        "memo" -> dao.memoByUuid(id)?.let { memoEntity(it) }
        "habit" -> dao.habitByUuid(id)?.let { habitEntity(it) }
        "subtask" -> dao.subtaskByUuid(id)?.let { subtaskEntity(it) }
        "course" -> dao.courseByUuid(id)?.let { courseEntity(it) }
        "timetable_archive" -> id.toLongOrNull()?.let { dao.archiveById(it) }?.let { archiveEntity(it) }
        "task_occurrence" -> {
            val taskUuid = id.substringBefore('@')
            val epochDay = id.substringAfter('@', "").toLongOrNull()
            if (taskUuid.isBlank() || epochDay == null) null
            else dao.occurrencesOfTask(taskUuid).firstOrNull { it.epochDay == epochDay }
                ?.let { occurrenceEntity(it) }
        }

        "habit_log" -> {
            val habitUuid = id.substringBefore('@')
            val epochDay = id.substringAfter('@', "").toLongOrNull()
            if (habitUuid.isBlank() || epochDay == null) null
            else dao.habitLog(habitUuid, epochDay)?.let { logEntity(it) }
        }

        else -> null
    }

    override fun tombstone(type: String, id: String): AiEntity? {
        val key = if (type == "list") canonicalListUuid(id) ?: id else id
        var found: AiEntity? = null
        sql.query(
            "SELECT `type`, `id`, `hlc`, `origin`, `deletedAt` FROM `sync_tombstone` " +
                "WHERE `type` = ? AND `id` = ? LIMIT 1",
            arrayOf(type, key)
        ).use { cursor ->
            if (cursor.moveToFirst()) {
                found = AiEntity(
                    type = cursor.getString(0),
                    id = cursor.getString(1),
                    data = linkedMapOf(
                        "hlc" to cursor.getString(2),
                        "origin" to cursor.getString(3),
                        "deletedAt" to cursor.getLong(4)
                    )
                )
            }
        }
        return found
    }

    override fun subtasksOf(taskId: String): List<AiEntity> =
        dao.subtasksOfTask(taskId).map { subtaskEntity(it) }

    override fun promotions(day: String): Set<String> = dao.promotedTaskUuids(day).toHashSet()

    override fun dismissed(): Set<String> = dao.dismissedTaskUuids().toHashSet()

    override fun counts(): AiCounts = AiCounts(
        ops = countOf("sync_op"),
        entities = ENTITY_TABLES.sumOf { countOf(it) },
        tombstones = countOf("sync_tombstone"),
        pending = countOf("sync_outbox")
    )

    override fun syncStatus(): AiSyncStatus {
        val lan = runCatching { LanSync.shared(app) }.getOrNull()
        val lastSyncAt = SyncPrefs.lastSyncAt(app)
        val lastMessage = SyncPrefs.lastSyncMessage(app)
        return AiSyncStatus(
            enabled = SyncPrefs.enabled(app),
            autoSync = SyncPrefs.autoSync(app),
            // Android 没有独立的「即时同步」开关：自动同步开启时前台会即时推送。
            instantSync = SyncPrefs.autoSync(app),
            lanEnabled = SyncPrefs.enabled(app),
            scopes = SCOPE_KEYS.filter { SyncPrefs.scope(app, it) }.toSet(),
            serverRunning = lan?.isServerRunning() == true,
            mdnsRunning = lan?.isBroadcasting() == true,
            syncing = AiSyncState.syncing.get(),
            peerCount = SyncPrefs.pairedPeers(app).size,
            lastSyncAt = lastSyncAt,
            // Android 只有一份最近同步文案：按「有同步时间且文案不像失败」推导，与 PC 适配器同义。
            lastSyncOk = lastSyncAt > 0L &&
                !lastMessage.contains("失败") &&
                !lastMessage.contains("连不上")
        )
    }

    // ------------------------------------------------------------------
    // 供写端口/删除端口复用的行定位
    // ------------------------------------------------------------------

    fun findTaskRow(id: String): Task? {
        localIdOf(id)?.let { local -> dao.taskById(local)?.let { return it } }
        return dao.taskByUuid(id)
    }

    fun findListRow(id: String): TaskList? {
        val canonical = canonicalListUuid(id) ?: id
        return dao.listByUuid(canonical) ?: dao.listByUuid(id)
    }

    fun findCourseRow(id: String): Course? {
        localIdOf(id)?.let { local -> dao.courseById(local)?.let { return it } }
        return dao.courseByUuid(id)
    }

    fun findArchiveRow(id: String): TimetableArchive? = id.toLongOrNull()?.let { dao.archiveById(it) }

    fun allListRows(): List<TaskList> = dao.allLists()

    fun canonicalListUuid(raw: String?): String? {
        if (raw == null) return null
        var cur = raw
        repeat(MAX_ALIAS_HOPS) {
            val next = sql.query(
                "SELECT `target` FROM `sync_alias` WHERE `type` = 'list' AND `uuid` = ?",
                arrayOf(cur)
            ).use { if (it.moveToFirst()) it.getString(0) else null } ?: return cur
            if (next == cur) return cur
            cur = next
        }
        return cur
    }

    /** `local-<自增 id>` 是 uuid 缺失时的兜底 id（理论上不会出现，触发器会回填）。 */
    private fun localIdOf(id: String): Long? =
        id.removePrefix("local-").takeIf { id.startsWith("local-") }?.toLongOrNull()

    // ------------------------------------------------------------------
    // 映射
    // ------------------------------------------------------------------

    private fun taskEntity(
        task: Task,
        listById: Map<Long, TaskList>,
        canonicalByUuid: Map<String, String>,
        pomodoroContributionCount: Int = 0
    ): AiEntity {
        val listRow = task.listId?.let { listById[it] }
        val rawListUuid = listRow?.uuid
        val listUuid = if (task.listId == null) null else canonicalByUuid[rawListUuid] ?: rawListUuid
        val listName = if (task.listId == null) {
            "收件箱"
        } else {
            task.listName.ifBlank { listRow?.name ?: "收件箱" }.ifBlank { "收件箱" }
        }
        return AiEntity(
            type = "task",
            id = idOf(task.uuid, task.id),
            data = linkedMapOf(
                "id" to idOf(task.uuid, task.id),
                "title" to task.title,
                "notes" to task.notes,
                "done" to task.done,
                "doneAt" to task.doneAt,
                "dueAt" to task.dueAt,
                "startAt" to task.startAt,
                "endAt" to task.endAt,
                "durationMinutes" to task.durationMinutes,
                "important" to task.important,
                "urgent" to task.urgent,
                "listUuid" to listUuid,
                "listName" to listName,
                "reminderMinutes" to task.reminderMinutes,
                "createdAt" to task.createdAt,
                "pomodoroPlanned" to task.pomodoroPlanned,
                "pomodoroDone" to pomodoroContributionCount,
                "repeatMode" to task.repeatMode,
                "repeatWeekdays" to task.repeatWeekdays,
                "repeatIntervalDays" to task.repeatIntervalDays,
                "repeatEndEpochDay" to task.repeatEndEpochDay,
                "repeatEffectiveEpochDay" to task.repeatEffectiveEpochDay,
                "repeatAutoSkipOverdue" to task.repeatAutoSkipOverdue,
                "localId" to task.id
            )
        )
    }

    private fun occurrenceEntity(row: TaskOccurrence): AiEntity = AiEntity(
        type = "task_occurrence",
        id = "${row.taskUuid}@${row.epochDay}",
        data = linkedMapOf(
            "taskUuid" to row.taskUuid,
            "epochDay" to row.epochDay,
            "scheduledAt" to row.scheduledAt,
            "status" to row.status,
            "doneAt" to row.doneAt,
            "skippedAt" to row.skippedAt,
            "hlc" to row.hlc,
            "origin" to row.origin,
            "localId" to row.id
        )
    )

    private fun listEntity(list: TaskList): AiEntity = AiEntity(
        type = "list",
        id = idOf(list.uuid, list.id),
        data = linkedMapOf(
            "id" to idOf(list.uuid, list.id),
            "name" to list.name,
            "note" to list.note,
            "color" to list.color,
            "sortOrder" to list.sortOrder,
            "createdAt" to list.createdAt,
            "localId" to list.id
        )
    )

    private fun memoEntity(memo: Memo): AiEntity = AiEntity(
        type = "memo",
        id = idOf(memo.uuid, memo.id),
        data = linkedMapOf(
            "id" to idOf(memo.uuid, memo.id),
            "text" to memo.text,
            "title" to memo.title,
            "remindAt" to memo.remindAt,
            "createdAt" to memo.createdAt,
            "updatedAt" to memo.updatedAt,
            "localId" to memo.id
        )
    )

    private fun habitEntity(habit: Habit): AiEntity = AiEntity(
        type = "habit",
        id = idOf(habit.uuid, habit.id),
        data = linkedMapOf(
            "id" to idOf(habit.uuid, habit.id),
            "name" to habit.name,
            "colorIndex" to habit.colorIndex,
            "remindMinute" to habit.remindMinute,
            "repeatType" to habit.repeatType,
            "weekdays" to habit.weekdays,
            "intervalDays" to habit.intervalDays,
            "startEpochDay" to habit.startEpochDay,
            "archived" to habit.archived,
            "note" to habit.note,
            "createdAt" to habit.createdAt,
            "localId" to habit.id
        )
    )

    private fun logEntity(log: HabitLog, uuidById: Map<Long, String>? = null): AiEntity {
        val habitUuid = log.habitUuid.ifBlank {
            uuidById?.get(log.habitId)
                ?: runCatching { dao.allHabits().firstOrNull { it.id == log.habitId }?.uuid }.getOrNull()
                    .orEmpty()
        }
        return AiEntity(
            type = "habit_log",
            id = "$habitUuid@${log.epochDay}",
            data = linkedMapOf(
                "habitUuid" to habitUuid,
                "epochDay" to log.epochDay,
                "done" to true
            )
        )
    }

    private fun subtaskEntity(subtask: Subtask): AiEntity = AiEntity(
        type = "subtask",
        id = idOf(subtask.uuid, subtask.id),
        data = linkedMapOf(
            "id" to idOf(subtask.uuid, subtask.id),
            "taskUuid" to subtask.taskUuid,
            "title" to subtask.title,
            "done" to subtask.done,
            "sortOrder" to subtask.sortOrder,
            "localId" to subtask.id
        )
    )

    private fun courseEntity(course: Course): AiEntity = AiEntity(
        type = "course",
        id = idOf(course.uuid, course.id),
        data = linkedMapOf(
            "id" to idOf(course.uuid, course.id),
            "name" to course.name,
            "room" to course.room,
            "teacher" to course.teacher,
            "weekday" to course.weekday,
            "startPeriod" to course.startPeriod,
            "endPeriod" to course.endPeriod,
            "weeks" to course.weeks,
            "color" to course.color,
            "note" to course.note,
            "localId" to course.id
        )
    )

    private fun archiveEntity(archive: TimetableArchive): AiEntity = AiEntity(
        type = "timetable_archive",
        id = archive.id.toString(),
        data = linkedMapOf(
            "id" to archive.id.toString(),
            "name" to archive.name,
            "payload" to archive.payload,
            "courseCount" to archive.courseCount,
            "createdAt" to archive.createdAt
        )
    )

    private fun findTask(id: String): Task? = findTaskRow(id)

    private fun idOf(uuid: String, localId: Long): String =
        uuid.ifBlank { "local-$localId" }

    private fun countOf(table: String): Int =
        sql.query("SELECT COUNT(*) FROM `$table`").use { if (it.moveToFirst()) it.getInt(0) else 0 }

    /** 工具输出里 `now` 的当前时刻（保持可注入，便于测试）。 */
    fun now(): Long = nowProvider()

    /** 当前时区（工具上下文由调用方构造）。 */
    fun zone(): ZoneId = zoneProvider()

    private fun isoOf(millis: Long?): String? =
        millis?.let { Instant.ofEpochMilli(it).atZone(zoneProvider()).toString() }

    private companion object {
        const val MAX_ALIAS_HOPS = 8

        val ENTITY_TABLES = listOf(
            "tasks", "lists", "courses", "habits", "memos", "subtasks", "habit_logs"
        )

        val SCOPE_KEYS = listOf("tasks", "habits", "memos", "courses", "settings")
    }
}
