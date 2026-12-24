package app.quipo.data

import android.content.Context
import android.database.Cursor
import android.util.Log
import androidx.sqlite.db.SupportSQLiteDatabase
import app.quipo.BuildConfig
import app.quipo.widget.WidgetUpdater
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * 本地备份/恢复（MVP）的数据层实现：读当前库 + 课表设置 → [BackupData]；把 [BackupData] 恢复到空库。
 *
 * 公开 API（给 UI / VM 用）：
 * - [readBackup]：纯读，导出用；返回 [BackupData]（配合 [BackupCodec.encode] 写文件）。
 * - [restore]：校验 + 空库限制 + 事务写入 + 返回 [RestoreResult]。
 * - [exportJson] / [restoreJson]：把「读库+编码」「解码+恢复」包一层的便捷函数（UI 选文件后直接调）。
 *
 * 恢复规则（MVP，见 [restore] 注释）：
 * - 只允许**用户数据为空**的本机库恢复（12 张用户表全 0；或仅有一条全新安装预置的「默认」清单，其余全 0），
 *   否则返回 [RestoreError.NOT_EMPTY] 且**不改任何数据**；
 * - 事务内：置 `sync_state.applying=1` 抑制 outbox 触发器 → 清空用户表 → 按依赖顺序写回（保留 id/uuid/hlc）→
 *   清除 `applying` 与 `rebased`/`log_backfilled` 基线标记 → 提交；
 * - 同时清理本机旧的同步派生数据（sync_outbox/sync_op/sync_tombstone/sync_row_state/sync_pending/sync_alias/
 *   sync_extra，空库通常本来就没有；若存在则清理并在 [RestoreResult.warnings] 里注明），确保后续同步按恢复后的
 *   数据重建基线；
 * - **不碰**配对签名/密钥等 `sync.xml` 偏好（配对关系保留；同步基线会在下次同步时重建）；
 * - **不负责**提醒/通知重建（调用方在恢复成功后做 `ReminderScheduler.reconcileAsync` 等对账），也不做 UI。
 */
object BackupManager {

    private const val TAG = "BackupManager"

    /** 12 张用户表（备份/恢复/空库判定都按这份清单）。 */
    private val USER_TABLES = listOf(
        "tasks", "subtasks", "lists", "promotions", "myday_dismissed",
        "habits", "habit_logs", "memos", "courses", "timetable_archives", "pomodoro_sessions",
        "pomodoro_contributions", "task_occurrences"
    )

    /** 清空顺序：子表 → 父表（避免外键报错；触发器已被 applying=1 压住，不会产生 outbox）。 */
    private val DELETE_ORDER = listOf(
        "pomodoro_contributions", "pomodoro_sessions", "timetable_archives", "courses", "memos", "habit_logs", "habits",
        "myday_dismissed", "promotions", "subtasks", "task_occurrences", "tasks", "lists"
    )

    /** 同步派生表（可重建；恢复时若存在旧数据就清掉，并记入 warnings）。 */
    private val DERIVED_SYNC_TABLES = listOf(
        "sync_outbox", "sync_op", "sync_tombstone", "sync_row_state", "sync_pending", "sync_alias", "sync_extra"
    )

    /** 恢复时会被清掉的 sync_state 键（applying 必须清；rebased/log_backfilled 清掉让同步重建基线）。 */
    private val RESET_SYNC_STATE_KEYS = listOf("applying", "rebased", "log_backfilled")

    // ======================= 公开 API =======================

    /**
     * 读当前数据库 + 课表设置，生成备份数据（纯读，不改库/不改偏好）。
     *
     * 行按主键排序，保证同一份数据导出的顺序稳定；`exportedAt` 取当前时间，`appVersion` 取
     * `BuildConfig.VERSION_NAME`。`AppDatabase.get(context)` 会确保全新安装的库/同步表已初始化。
     */
    suspend fun readBackup(context: Context): BackupData = withContext(Dispatchers.IO) {
        val db = AppDatabase.get(context)
        val sqlite = db.openHelper.readableDatabase
        // F06：课表设置行的同步元数据随备份导出（旧读取器忽略未知键）
        val timetableMeta = runCatching { TimetablePrefs.currentRowMeta(context) }.getOrDefault(emptyMap())
        // F08：只有当前确有主题色行时才导出；先做一次幂等迁移，保证用户保存过的旧值不丢。
        runCatching { AppearancePrefs.ensureMigrated(context) }
        val appearance = runCatching { AppearancePrefs.currentBackup(context) }.getOrNull()
        BackupData(
            exportedAt = System.currentTimeMillis(),
            appVersion = BuildConfig.VERSION_NAME,
            tasks = sqlite.readRows("SELECT * FROM `tasks` ORDER BY `id`") { it.toTask() },
            subtasks = sqlite.readRows("SELECT * FROM `subtasks` ORDER BY `id`") { it.toSubtask() },
            lists = sqlite.readRows("SELECT * FROM `lists` ORDER BY `id`") { it.toTaskList() },
            promotions = sqlite.readRows("SELECT * FROM `promotions` ORDER BY `taskId`, `day`") { it.toPromotion() },
            mydayDismissed = sqlite.readRows("SELECT * FROM `myday_dismissed` ORDER BY `taskId`") { it.toMyDayDismiss() },
            habits = sqlite.readRows("SELECT * FROM `habits` ORDER BY `id`") { it.toHabit() },
            habitLogs = sqlite.readRows("SELECT * FROM `habit_logs` ORDER BY `habitId`, `epochDay`") { it.toHabitLog() },
            memos = sqlite.readRows("SELECT * FROM `memos` ORDER BY `id`") { it.toMemo() },
            courses = sqlite.readRows("SELECT * FROM `courses` ORDER BY `id`") { it.toCourse() },
            timetableArchives = sqlite.readRows("SELECT * FROM `timetable_archives` ORDER BY `id`") { it.toTimetableArchive() },
            pomodoroSessions = sqlite.readRows("SELECT * FROM `pomodoro_sessions` ORDER BY `id`") { it.toPomodoroSession() },
            pomodoroContributions = sqlite.readRows(
                "SELECT * FROM `pomodoro_contributions` ORDER BY `id`"
            ) { it.toPomodoroContribution() },
            taskOccurrences = sqlite.readRows(
                "SELECT * FROM `task_occurrences` ORDER BY `taskId`, `epochDay`"
            ) { it.toTaskOccurrence() },
            timetableSettings = TimetablePrefs.load(context),
            timetableSettingsUuid = timetableMeta["uuid"] as? String ?: "main",
            timetableSettingsHlc = timetableMeta["hlc"] as? String ?: "",
            timetableSettingsOrigin = timetableMeta["origin"] as? String ?: "",
            timetableSettingsVersion = (timetableMeta["settingsVersion"] as? Number)?.toInt() ?: 1,
            appearance = appearance
        )
    }

    /**
     * 恢复备份到当前设备（MVP 只允许空库；非空返回失败且不改任何数据）。
     *
     * @return [RestoreResult]：`success` / `message`（可直接展示）/ `counts`（各表写入行数 +
     *   `timetableSettings`）/ `warnings`（清理旧同步缓存、清除基线标记等说明）/ `error`（失败原因码）。
     */
    suspend fun restore(context: Context, data: BackupData): RestoreResult = withContext(Dispatchers.IO) {
        // 1) 先校验备份内容（手改/损坏/版本不符/引用坏了 —— 在动库之前安全失败）
        try {
            BackupCodec.validate(data)
        } catch (e: BackupException) {
            return@withContext RestoreResult(
                success = false,
                message = "备份内容校验失败：${e.message}",
                error = RestoreError.INVALID_BACKUP
            )
        }

        val db = AppDatabase.get(context)
        val sqlite = db.openHelper.writableDatabase
        var warnings = emptyList<String>()
        var result: RestoreResult? = null

        try {
            sqlite.beginTransaction()
            try {
                // 2) 空库限制（在事务内再查一次，避免检查后到写入前被别的写入插队）
                val nonEmpty = nonEmptyUserTables(sqlite)
                if (nonEmpty.isNotEmpty()) {
                    val detail = nonEmpty.entries.joinToString("、") { "${it.key} ${it.value} 条" }
                    result = RestoreResult(
                        success = false,
                        message = "本机已有用户数据（$detail），MVP 只支持空库恢复，未覆盖任何数据；" +
                            "请先手动清空本机数据或换一台设备后再导入。",
                        error = RestoreError.NOT_EMPTY
                    )
                } else {
                    val notes = ArrayList<String>()
                    val deviceId = SyncPrefs.deviceId(context)
                    val timetableHlc = data.timetableSettingsHlc.takeIf { it.isNotBlank() }
                        ?: app.quipo.sync.Hlc.format(data.exportedAt.coerceAtLeast(0L), 0, deviceId)
                    val timetableOrigin = data.timetableSettingsOrigin.ifBlank { deviceId }
                    val appearanceHlc = data.appearance?.hlc?.takeIf { it.isNotBlank() }
                        ?: app.quipo.sync.Hlc.format(data.exportedAt.coerceAtLeast(0L), 0, deviceId)
                    val appearanceOrigin = data.appearance?.origin?.ifBlank { deviceId } ?: deviceId
                    result = restoreInTransaction(
                        sqlite, data, notes,
                        // 新备份保留原行 HLC/origin；旧备份没有时用导出时刻 + 本机设备号造合法值，
                        // 同步下次按行 HLC 重建基线（与设计 §4 一致）。
                        timetableHlc = timetableHlc,
                        timetableOrigin = timetableOrigin,
                        appearanceHlc = appearanceHlc,
                        appearanceOrigin = appearanceOrigin
                    )
                    warnings = notes
                    sqlite.setTransactionSuccessful()
                }
            } finally {
                sqlite.endTransaction()
            }
        } catch (e: Exception) {
            Log.e(TAG, "恢复备份失败，事务已回滚", e)
            return@withContext RestoreResult(
                success = false,
                message = "恢复失败，数据库已回滚（${e.message ?: e.javaClass.simpleName}）",
                error = RestoreError.WRITE_FAILED
            )
        }

        val done = result ?: return@withContext RestoreResult(
            success = false,
            message = "恢复失败：未知原因",
            error = RestoreError.WRITE_FAILED
        )
        if (!done.success) return@withContext done

        // 3) DB 已提交：课表设置行已随事务写入，这里只刷新门面缓存/监听器 + 通知 Room 观察者刷新
        var finalResult = done.copy(warnings = warnings)
        runCatching { TimetablePrefs.onExternalChanged(context) }
            .onFailure { e ->
                Log.e(TAG, "课表设置刷新失败", e)
                finalResult = finalResult.copy(
                    message = finalResult.message + "（注意：课表设置刷新失败：${e.message ?: e.javaClass.simpleName}）",
                    warnings = finalResult.warnings + "课表设置刷新失败：${e.message ?: e.javaClass.simpleName}"
                )
            }
        runCatching { AppearancePrefs.onExternalChanged(context) }
            .onFailure { e ->
                Log.e(TAG, "主题色刷新失败", e)
                finalResult = finalResult.copy(
                    message = finalResult.message + "（注意：主题色刷新失败：${e.message ?: e.javaClass.simpleName}）",
                    warnings = finalResult.warnings + "主题色刷新失败：${e.message ?: e.javaClass.simpleName}"
                )
            }
        // raw SQL 写入不会触发 Room 的 InvalidationTracker；主动刷新一次，正在观察的 Flow 会重新查询。
        runCatching { db.invalidationTracker.refreshVersionsAsync() }
        // 备份恢复后任务/番茄数据整体变了：刷新主屏幕小组件
        runCatching { WidgetUpdater.refreshAll(context) }
        finalResult
    }

    /**
     * 便捷函数：读库并编码成备份 JSON 文本（导出文件内容）。
     *
     * 等价于 `BackupCodec.encode(readBackup(context))`；校验失败会抛 [BackupException]。
     */
    suspend fun exportJson(context: Context): String = BackupCodec.encode(readBackup(context))

    /**
     * 便捷函数：解析备份 JSON 文本并恢复。
     *
     * 解码/校验失败统一转成 `success=false, error=INVALID_BACKUP`（不抛异常），方便 UI 直接展示 message。
     */
    suspend fun restoreJson(context: Context, json: String): RestoreResult {
        val data = try {
            BackupCodec.decode(json)
        } catch (e: BackupException) {
            return RestoreResult(
                success = false,
                message = "备份文件无效：${e.message}",
                error = RestoreError.INVALID_BACKUP
            )
        }
        return restore(context, data)
    }

    // ======================= 空库判定 =======================

    /**
     * 返回「非空的用户表 → 行数」；返回空 Map 表示本机用户数据为空、允许恢复。
     *
     * 允许两种“空”：
     * 1. 12 张用户表全 0（例如迁移测试里用 Room 直接建的库）；
     * 2. **仅** `lists` 里有 1 条全新安装预置的「默认」清单（`uuid = SyncSchema.BUILTIN_DEFAULT_LIST_UUID`，
     *    由 `AppDatabase.get()` 的 `onCreate` 写入），其余 11 张表全 0。
     *    真实 App 全新安装就是这个状态；若严格按「11 表全 0」判定，用户首次安装后将永远无法导入备份。
     *    如果用户改过/新建过清单（uuid 不是内置值，或多于 1 条），都算已有用户数据、拒绝恢复。
     */
    private fun nonEmptyUserTables(sqlite: SupportSQLiteDatabase): Map<String, Int> {
        val counts = LinkedHashMap<String, Int>()
        USER_TABLES.forEach { table ->
            val n = countRows(sqlite, table)
            if (n > 0) counts[table] = n
        }
        if (counts.isEmpty()) return emptyMap()
        if (counts.size == 1 && counts["lists"] == 1) {
            val uuid = try {
                sqlite.query("SELECT `uuid` FROM `lists` LIMIT 1").use { c ->
                    if (c.moveToFirst() && !c.isNull(0)) c.getString(0) else null
                }
            } catch (e: Exception) {
                null
            }
            if (uuid == SyncSchema.BUILTIN_DEFAULT_LIST_UUID) return emptyMap()
        }
        return counts
    }

    // ======================= 事务内恢复 =======================

    /**
     * 在调用方开启的事务里执行恢复（失败抛异常，由调用方回滚）。
     *
     * 顺序：确保同步表/触发器存在 → applying=1 → 清旧同步派生数据 → 清空用户表（子→父）→
     * 按依赖顺序写回（lists → tasks → subtasks → promotions → myday_dismissed → habits → habit_logs →
     * memos → courses → timetable_archives → pomodoro_sessions → task_occurrences）→ 校验行数 →
     * 删 applying/rebased/log_backfilled。
     */
    private fun restoreInTransaction(
        sqlite: SupportSQLiteDatabase,
        data: BackupData,
        warnings: MutableList<String>,
        timetableHlc: String,
        timetableOrigin: String,
        appearanceHlc: String,
        appearanceOrigin: String
    ): RestoreResult {
        // 同步表/触发器幂等补建（正常库已有；若库是 Room 直接建的、没有同步地基，也能安全恢复并抑制 outbox）
        SyncSchema.setupStatements().forEach { sqlite.execSQL(it) }

        // 1) 压住 outbox 触发器：恢复写入不应被当成“本机新修改”排进 outbox
        sqlite.execSQL("INSERT OR REPLACE INTO `sync_state` (`k`,`v`) VALUES ('applying','1')")

        // 2) 清掉旧的同步派生数据（空库通常为空；若存在，留着会污染重建后的基线）
        val clearedSync = clearDerivedSyncState(sqlite)
        if (clearedSync.isNotEmpty()) {
            warnings += "已清理旧同步缓存：${clearedSync.joinToString("、")}（后续同步会按恢复后的数据重建基线）"
        }

        // 3) 清空用户表（子表 → 父表）
        DELETE_ORDER.forEach { sqlite.execSQL("DELETE FROM `$it`") }

        // 4) 按依赖顺序写回（保留 id / uuid / hlc / origin / fieldHlc 与关系）
        data.lists.forEach { insertList(sqlite, it) }
        data.tasks.forEach { insertTask(sqlite, it) }
        data.subtasks.forEach { insertSubtask(sqlite, it) }
        data.taskOccurrences.forEach { insertTaskOccurrence(sqlite, it) }
        data.promotions.forEach { insertPromotion(sqlite, it) }
        data.mydayDismissed.forEach { insertMyDayDismiss(sqlite, it) }
        data.habits.forEach { insertHabit(sqlite, it) }
        data.habitLogs.forEach { insertHabitLog(sqlite, it) }
        data.memos.forEach { insertMemo(sqlite, it) }
        data.courses.forEach { insertCourse(sqlite, it) }
        data.timetableArchives.forEach { insertTimetableArchive(sqlite, it) }
        // 课表设置（F06）：写同步表单例行。事务内 applying=1，触发器不排 outbox，恢复不重复产 op。
        TimetablePrefs.writeRestoredRow(sqlite, data.timetableSettings, timetableHlc, timetableOrigin)
        // 主题色（F08）：同样在事务内写行，不产 op；旧备份没有该键时不写不删。
        val appearance = data.appearance
        if (appearance != null) {
            AppearancePrefs.writeRestoredRow(
                sqlite, appearance.settingsVersion, appearance.baseColor, appearanceHlc, appearanceOrigin
            )
        } else {
            warnings += "备份不含外观主题色，未改动本机主题色"
        }
        data.pomodoroSessions.forEach { insertPomodoroSession(sqlite, it) }
        data.pomodoroContributions.forEach { insertPomodoroContribution(sqlite, it) }

        // 5) 行数核对（不一致就抛异常回滚；正常不会发生）
        val counts = LinkedHashMap<String, Int>()
        USER_TABLES.forEach { table ->
            val expected = expectedCount(data, table)
            val actual = countRows(sqlite, table)
            if (actual != expected) {
                error("写入后 $table 行数不一致：期望 $expected，实际 $actual")
            }
            counts[table] = actual
        }
        counts["timetableSettings"] = 1
        if (appearance != null) counts["appearanceSettings"] = 1

        // 6) 清 applying（让触发器恢复工作）+ 清 rebased/log_backfilled（让下次同步按恢复后的数据重建基线）
        val existingFlags = sqlite.query(
            "SELECT `k` FROM `sync_state` WHERE `k` IN ('rebased','log_backfilled')"
        ).use { c ->
            buildList { while (c.moveToNext()) add(c.getString(0)) }
        }
        if (existingFlags.isNotEmpty()) {
            warnings += "已清除同步基线标记：${existingFlags.joinToString("、")}（下次同步会按恢复后的数据重建基线）"
        }
        sqlite.execSQL(
            "DELETE FROM `sync_state` WHERE `k` IN (${RESET_SYNC_STATE_KEYS.joinToString(",") { "'$it'" }})"
        )

        val total = counts.filterKeys { it != "timetableSettings" && it != "appearanceSettings" }.values.sum()
        return RestoreResult(
            success = true,
            message = "恢复成功：共 $total 条用户数据 + 课表设置（配对/同步偏好未改动）",
            counts = counts,
            warnings = emptyList(),
            error = null
        )
    }

    private fun expectedCount(data: BackupData, table: String): Int = when (table) {
        "tasks" -> data.tasks.size
        "subtasks" -> data.subtasks.size
        "lists" -> data.lists.size
        "promotions" -> data.promotions.size
        "myday_dismissed" -> data.mydayDismissed.size
        "habits" -> data.habits.size
        "habit_logs" -> data.habitLogs.size
        "memos" -> data.memos.size
        "courses" -> data.courses.size
        "timetable_archives" -> data.timetableArchives.size
        "pomodoro_sessions" -> data.pomodoroSessions.size
        "pomodoro_contributions" -> data.pomodoroContributions.size
        "task_occurrences" -> data.taskOccurrences.size
        else -> 0
    }

    /** 清理同步派生表；返回「表名 行数」列表（仅非空的）。 */
    private fun clearDerivedSyncState(sqlite: SupportSQLiteDatabase): List<String> {
        val cleared = ArrayList<String>()
        DERIVED_SYNC_TABLES.forEach { table ->
            if (!tableExists(sqlite, table)) return@forEach
            val n = countRows(sqlite, table)
            if (n > 0) {
                sqlite.execSQL("DELETE FROM `$table`")
                cleared += "$table $n 条"
            }
        }
        return cleared
    }

    // ======================= 写入（显式 id/元数据） =======================

    private fun insertList(sqlite: SupportSQLiteDatabase, r: TaskList) {
        sqlite.execSQL(
            "INSERT INTO `lists` (`id`,`name`,`note`,`color`,`sortOrder`,`createdAt`,`uuid`,`hlc`,`origin`) " +
                "VALUES (?,?,?,?,?,?,?,?,?)",
            arrayOf<Any?>(r.id, r.name, r.note, r.color, r.sortOrder, r.createdAt, r.uuid, r.hlc, r.origin)
        )
    }

    private fun insertTask(sqlite: SupportSQLiteDatabase, r: Task) {
        // D1：旧备份可能没有到期时间，导入时统一补成「创建时间 +1h 整点」，不把无时间日程写进库。
        val row = TaskSchedule.withDue(r)
        sqlite.execSQL(
            "INSERT INTO `tasks` (`id`,`title`,`notes`,`dueAt`,`startAt`,`endAt`,`durationMinutes`," +
                "`important`,`urgent`,`listName`,`listId`,`done`,`doneAt`,`pomodoroPlanned`,`pomodoroDone`," +
                "`reminderMinutes`,`createdAt`,`uuid`,`hlc`,`origin`,`fieldHlc`," +
                "`repeatMode`,`repeatWeekdays`,`repeatIntervalDays`,`repeatEndEpochDay`," +
                "`repeatEffectiveEpochDay`,`repeatAutoSkipOverdue`) " +
                "VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
            arrayOf<Any?>(
                row.id, row.title, row.notes, row.dueAt, row.startAt, row.endAt, row.durationMinutes,
                if (row.important) 1 else 0, if (row.urgent) 1 else 0, row.listName, row.listId,
                if (row.done) 1 else 0, row.doneAt, row.pomodoroPlanned, row.pomodoroDone,
                row.reminderMinutes, row.createdAt, row.uuid, row.hlc, row.origin, row.fieldHlc,
                row.repeatMode, row.repeatWeekdays, row.repeatIntervalDays, row.repeatEndEpochDay,
                row.repeatEffectiveEpochDay, if (row.repeatAutoSkipOverdue) 1 else 0
            )
        )
    }

    private fun insertSubtask(sqlite: SupportSQLiteDatabase, r: Subtask) {
        sqlite.execSQL(
            "INSERT INTO `subtasks` (`id`,`taskId`,`title`,`done`,`sortOrder`,`uuid`,`hlc`,`origin`,`taskUuid`) " +
                "VALUES (?,?,?,?,?,?,?,?,?)",
            arrayOf<Any?>(
                r.id, r.taskId, r.title, if (r.done) 1 else 0, r.sortOrder,
                r.uuid, r.hlc, r.origin, r.taskUuid
            )
        )
    }

    private fun insertPromotion(sqlite: SupportSQLiteDatabase, r: Promotion) {
        sqlite.execSQL(
            "INSERT INTO `promotions` (`taskId`,`day`) VALUES (?,?)",
            arrayOf<Any?>(r.taskId, r.day)
        )
    }

    private fun insertMyDayDismiss(sqlite: SupportSQLiteDatabase, r: MyDayDismiss) {
        sqlite.execSQL(
            "INSERT INTO `myday_dismissed` (`taskId`,`createdAt`) VALUES (?,?)",
            arrayOf<Any?>(r.taskId, r.createdAt)
        )
    }

    private fun insertHabit(sqlite: SupportSQLiteDatabase, r: Habit) {
        sqlite.execSQL(
            "INSERT INTO `habits` (`id`,`name`,`colorIndex`,`remindMinute`,`repeatType`,`weekdays`," +
                "`intervalDays`,`startEpochDay`,`archived`,`createdAt`,`uuid`,`hlc`,`origin`,`note`) " +
                "VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
            arrayOf<Any?>(
                r.id, r.name, r.colorIndex, r.remindMinute, r.repeatType, r.weekdays,
                r.intervalDays, r.startEpochDay, if (r.archived) 1 else 0, r.createdAt,
                r.uuid, r.hlc, r.origin, r.note
            )
        )
    }

    private fun insertHabitLog(sqlite: SupportSQLiteDatabase, r: HabitLog) {
        sqlite.execSQL(
            "INSERT INTO `habit_logs` (`habitId`,`epochDay`,`uuid`,`hlc`,`origin`,`habitUuid`) VALUES (?,?,?,?,?,?)",
            arrayOf<Any?>(r.habitId, r.epochDay, r.uuid, r.hlc, r.origin, r.habitUuid)
        )
    }

    private fun insertMemo(sqlite: SupportSQLiteDatabase, r: Memo) {
        sqlite.execSQL(
            "INSERT INTO `memos` (`id`,`text`,`createdAt`,`updatedAt`,`remindAt`,`uuid`,`hlc`,`origin`,`title`) " +
                "VALUES (?,?,?,?,?,?,?,?,?)",
            arrayOf<Any?>(r.id, r.text, r.createdAt, r.updatedAt, r.remindAt, r.uuid, r.hlc, r.origin, r.title)
        )
    }

    private fun insertCourse(sqlite: SupportSQLiteDatabase, r: Course) {
        sqlite.execSQL(
            "INSERT INTO `courses` (`id`,`name`,`room`,`teacher`,`weekday`,`startPeriod`,`endPeriod`," +
                "`weeks`,`color`,`note`,`createdAt`,`uuid`,`hlc`,`origin`) " +
                "VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
            arrayOf<Any?>(
                r.id, r.name, r.room, r.teacher, r.weekday, r.startPeriod, r.endPeriod,
                r.weeks, r.color, r.note, r.createdAt, r.uuid, r.hlc, r.origin
            )
        )
    }

    private fun insertTimetableArchive(sqlite: SupportSQLiteDatabase, r: TimetableArchive) {
        sqlite.execSQL(
            "INSERT INTO `timetable_archives` (`id`,`name`,`payload`,`courseCount`,`createdAt`) VALUES (?,?,?,?,?)",
            arrayOf<Any?>(r.id, r.name, r.payload, r.courseCount, r.createdAt)
        )
    }

    private fun insertPomodoroSession(sqlite: SupportSQLiteDatabase, r: PomodoroSession) {
        sqlite.execSQL(
            "INSERT INTO `pomodoro_sessions` (`id`,`taskId`,`startedAt`,`minutes`,`runToken`,`origin`,`workUid`,`contributionId`) " +
                "VALUES (?,?,?,?,?,?,?,?)",
            arrayOf<Any?>(r.id, r.taskId, r.startedAt, r.minutes, r.runToken, r.origin, r.workUid, r.contributionId)
        )
    }

    private fun insertPomodoroContribution(sqlite: SupportSQLiteDatabase, r: PomodoroContribution) {
        sqlite.execSQL(
            "INSERT INTO `pomodoro_contributions` (`id`,`uuid`,`hlc`,`origin`,`v`,`startedAt`,`epochDay`," +
                "`minuteOfDay`,`tzOffsetMinutes`,`minutes`,`taskUuid`,`count`) VALUES (?,?,?,?,?,?,?,?,?,?,?,?)",
            arrayOf<Any?>(
                r.id, r.uuid, r.hlc, r.origin, r.v, r.startedAt, r.epochDay,
                r.minuteOfDay, r.tzOffsetMinutes, r.minutes, r.taskUuid, r.count
            )
        )
    }

    private fun insertTaskOccurrence(sqlite: SupportSQLiteDatabase, r: TaskOccurrence) {
        sqlite.execSQL(
            "INSERT INTO `task_occurrences` (`id`,`taskId`,`taskUuid`,`epochDay`,`scheduledAt`," +
                "`status`,`doneAt`,`skippedAt`,`hlc`,`origin`) VALUES (?,?,?,?,?,?,?,?,?,?)",
            arrayOf<Any?>(
                r.id, r.taskId, r.taskUuid, r.epochDay, r.scheduledAt,
                r.status, r.doneAt, r.skippedAt, r.hlc, r.origin
            )
        )
    }

    // ======================= 读库工具（Cursor → 实体） =======================

    private fun <T> SupportSQLiteDatabase.readRows(sql: String, map: (Cursor) -> T): List<T> =
        query(sql).use { c ->
            buildList { while (c.moveToNext()) add(map(c)) }
        }

    private fun Cursor.long(col: String): Long = getLong(getColumnIndexOrThrow(col))
    private fun Cursor.longOrNull(col: String): Long? {
        val i = getColumnIndexOrThrow(col)
        return if (isNull(i)) null else getLong(i)
    }
    private fun Cursor.int(col: String): Int = getInt(getColumnIndexOrThrow(col))
    private fun Cursor.intOrNull(col: String): Int? {
        val i = getColumnIndexOrThrow(col)
        return if (isNull(i)) null else getInt(i)
    }
    private fun Cursor.str(col: String): String = getString(getColumnIndexOrThrow(col)) ?: ""
    private fun Cursor.strOrNull(col: String): String? {
        val i = getColumnIndexOrThrow(col)
        return if (isNull(i)) null else getString(i)
    }
    private fun Cursor.bool(col: String): Boolean = getInt(getColumnIndexOrThrow(col)) != 0

    private fun Cursor.toTask(): Task = Task(
        id = long("id"),
        title = str("title"),
        notes = str("notes"),
        dueAt = longOrNull("dueAt"),
        startAt = longOrNull("startAt"),
        endAt = longOrNull("endAt"),
        durationMinutes = int("durationMinutes"),
        important = bool("important"),
        urgent = bool("urgent"),
        listName = str("listName"),
        listId = longOrNull("listId"),
        done = bool("done"),
        doneAt = longOrNull("doneAt"),
        pomodoroPlanned = int("pomodoroPlanned"),
        pomodoroDone = int("pomodoroDone"),
        reminderMinutes = int("reminderMinutes"),
        createdAt = long("createdAt"),
        uuid = str("uuid"),
        hlc = str("hlc"),
        origin = str("origin"),
        fieldHlc = str("fieldHlc"),
        repeatMode = str("repeatMode"),
        repeatWeekdays = int("repeatWeekdays"),
        repeatIntervalDays = int("repeatIntervalDays"),
        repeatEndEpochDay = longOrNull("repeatEndEpochDay"),
        repeatEffectiveEpochDay = longOrNull("repeatEffectiveEpochDay"),
        repeatAutoSkipOverdue = bool("repeatAutoSkipOverdue")
    )

    private fun Cursor.toSubtask(): Subtask = Subtask(
        id = long("id"),
        taskId = long("taskId"),
        title = str("title"),
        done = bool("done"),
        sortOrder = int("sortOrder"),
        uuid = str("uuid"),
        hlc = str("hlc"),
        origin = str("origin"),
        taskUuid = str("taskUuid")
    )

    private fun Cursor.toPomodoroSession(): PomodoroSession = PomodoroSession(
        id = long("id"),
        taskId = longOrNull("taskId"),
        startedAt = long("startedAt"),
        minutes = int("minutes"),
        runToken = strOrNull("runToken"),
        origin = str("origin"),
        workUid = strOrNull("workUid"),
        contributionId = strOrNull("contributionId")
    )

    private fun Cursor.toPomodoroContribution(): PomodoroContribution = PomodoroContribution(
        id = long("id"),
        uuid = str("uuid"),
        hlc = str("hlc"),
        origin = str("origin"),
        v = int("v"),
        startedAt = long("startedAt"),
        epochDay = long("epochDay"),
        minuteOfDay = int("minuteOfDay"),
        tzOffsetMinutes = int("tzOffsetMinutes"),
        minutes = int("minutes"),
        taskUuid = strOrNull("taskUuid"),
        count = int("count")
    )

    private fun Cursor.toTaskList(): TaskList = TaskList(
        id = long("id"),
        name = str("name"),
        note = str("note"),
        color = int("color"),
        sortOrder = int("sortOrder"),
        createdAt = long("createdAt"),
        uuid = str("uuid"),
        hlc = str("hlc"),
        origin = str("origin")
    )

    private fun Cursor.toPromotion(): Promotion = Promotion(
        taskId = long("taskId"),
        day = str("day")
    )

    private fun Cursor.toMyDayDismiss(): MyDayDismiss = MyDayDismiss(
        taskId = long("taskId"),
        createdAt = long("createdAt")
    )

    private fun Cursor.toCourse(): Course = Course(
        id = long("id"),
        name = str("name"),
        room = str("room"),
        teacher = str("teacher"),
        weekday = int("weekday"),
        startPeriod = int("startPeriod"),
        endPeriod = int("endPeriod"),
        weeks = str("weeks"),
        color = int("color"),
        note = str("note"),
        createdAt = long("createdAt"),
        uuid = str("uuid"),
        hlc = str("hlc"),
        origin = str("origin")
    )

    private fun Cursor.toTimetableArchive(): TimetableArchive = TimetableArchive(
        id = long("id"),
        name = str("name"),
        payload = str("payload"),
        courseCount = int("courseCount"),
        createdAt = long("createdAt")
    )

    private fun Cursor.toHabit(): Habit = Habit(
        id = long("id"),
        name = str("name"),
        colorIndex = int("colorIndex"),
        remindMinute = intOrNull("remindMinute"),
        repeatType = int("repeatType"),
        weekdays = int("weekdays"),
        intervalDays = int("intervalDays"),
        startEpochDay = long("startEpochDay"),
        archived = bool("archived"),
        createdAt = long("createdAt"),
        uuid = str("uuid"),
        hlc = str("hlc"),
        origin = str("origin"),
        note = str("note")
    )

    private fun Cursor.toHabitLog(): HabitLog = HabitLog(
        habitId = long("habitId"),
        epochDay = long("epochDay"),
        uuid = str("uuid"),
        hlc = str("hlc"),
        origin = str("origin"),
        habitUuid = str("habitUuid")
    )

    private fun Cursor.toTaskOccurrence(): TaskOccurrence = TaskOccurrence(
        id = long("id"),
        taskId = long("taskId"),
        taskUuid = str("taskUuid"),
        epochDay = long("epochDay"),
        scheduledAt = long("scheduledAt"),
        status = str("status"),
        doneAt = longOrNull("doneAt"),
        skippedAt = longOrNull("skippedAt"),
        hlc = str("hlc"),
        origin = str("origin")
    )

    private fun Cursor.toMemo(): Memo = Memo(
        id = long("id"),
        text = str("text"),
        createdAt = long("createdAt"),
        updatedAt = long("updatedAt"),
        remindAt = longOrNull("remindAt"),
        uuid = str("uuid"),
        hlc = str("hlc"),
        origin = str("origin"),
        title = str("title")
    )

    // ======================= SQLite 杂项 =======================

    private fun tableExists(sqlite: SupportSQLiteDatabase, table: String): Boolean =
        sqlite.query("SELECT 1 FROM `sqlite_master` WHERE `type` = 'table' AND `name` = ? LIMIT 1", arrayOf(table))
            .use { it.moveToFirst() }

    private fun countRows(sqlite: SupportSQLiteDatabase, table: String): Int =
        sqlite.query("SELECT COUNT(*) FROM `$table`").use { c -> if (c.moveToFirst()) c.getInt(0) else 0 }
}

/** 恢复失败的原因码（UI 可据此区分提示；详细原因看 [RestoreResult.message]）。 */
enum class RestoreError {
    /** 备份内容校验失败（格式/版本/缺字段/坏引用/约束冲突）；未动库。 */
    INVALID_BACKUP,

    /** 本机已有用户数据，MVP 不支持覆盖恢复；未动库。 */
    NOT_EMPTY,

    /** 写库/写设置过程失败；数据库事务已回滚。 */
    WRITE_FAILED
}

/**
 * 恢复结果。
 *
 * @property success 是否成功
 * @property message 可直接展示给用户的说明（成功/失败原因）
 * @property counts 成功时各表写入行数（键为表名）及 `timetableSettings` = 1
 * @property warnings 成功时的注意事项（清理了旧同步缓存、清除了同步基线标记、课表设置写入失败等）
 * @property error 失败原因码；成功为 null
 */
data class RestoreResult(
    val success: Boolean,
    val message: String,
    val counts: Map<String, Int> = emptyMap(),
    val warnings: List<String> = emptyList(),
    val error: RestoreError? = null
) {
    /** 成功时恢复的用户数据总行数（不含课表设置）。 */
    val totalRows: Int
        get() = counts.filterKeys { it != "timetableSettings" && it != "appearanceSettings" }.values.sum()
}
