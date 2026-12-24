package app.quipo.data

import app.quipo.domain.PeriodTime
import app.quipo.domain.TimetableSettings
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import org.json.JSONTokener
import java.time.LocalDate

/**
 * 备份文件解析/校验/编码失败（坏 JSON、版本不符、缺字段、类型错、唯一/外键冲突、设置越界等）。
 *
 * [message] 是面向用户的说明（可直接展示），不带堆栈细节；解码/恢复失败时不会产生半截数据。
 */
class BackupException(message: String) : Exception(message)

/**
 * 本地备份/恢复（MVP）的 JSON 编解码。
 *
 * 设计目标：给用户一个**不依赖局域网同步**的数据出口——导出成一份带版本号的 JSON 文件，
 * 换机/卸载重装后可完整恢复用户数据（任务、子任务、清单、我的一天标记、习惯/打卡、备忘、
 * 课表/归档、番茄记录，以及课表设置如学期周一/总周数/节次）。
 *
 * 格式（顶层字段）：
 * ```
 * {
 *   "format": "quipo-backup",
 *   "formatVersion": 1,
 *   "schemaVersion": 15,          // 与 AppDatabase @Database(version = 15) 对齐
 *   "exportedAt": 1765782400000,  // epoch 毫秒
 *   "appVersion": "0.8.1.2",  // BuildConfig.VERSION_NAME
 *   "tasks": [ { "id": 1, "uuid": "...", "hlc": "...", "origin": "...", "fieldHlc": "...", ... } ],
 *   "subtasks": [ ... ], "lists": [ ... ], "promotions": [ ... ], "myday_dismissed": [ ... ],
 *   "habits": [ ... ], "habit_logs": [ ... ], "memos": [ ... ], "courses": [ ... ],
 *   "timetable_archives": [ ... ], "pomodoro_sessions": [ ... ],
 *   "timetableSettings": { "semesterMonday": "2026-09-07", "totalWeeks": 20, ... }
 * }
 * ```
 *
 * 约定：
 * - 行保留**本地 id**与同步元数据 `uuid`/`hlc`/`origin`/`fieldHlc`，以及 `taskId`/`listId`/`habitId` 等关系；
 *   恢复后引用与导出前一致（不重新分配 id，不重算 uuid/hlc）。
 * - 解码严格：JSON 不合法、顶层/表/行字段缺失、类型不对、版本不符、主键/唯一约束冲突、
 *   Room 外键引用缺失、明显越界的枚举值，都会抛 [BackupException]，不会返回半截数据。
 * - 软引用（`tasks.listId`、`pomodoro_sessions.taskId`、`habit_logs.habitId`/`habitUuid`、
 *   `subtasks.taskUuid`）**按原样保留、不要求父行存在**：真实数据里番茄记录/打卡可能指向已删除的任务/习惯
 *   （它们没有 Room 外键），备份应忠实保留，而不是因此拒绝整份文件。
 * - 未知的额外字段/表会被忽略（便于小版本向前兼容；真正不兼容由 `schemaVersion` 拦截）。
 *
 * 注意：`SCHEMA_VERSION` 是常量，数据库版本递增时（`AppDatabase` + `app/schemas/`）要同步 +1；
 * `BackupManagerTest` 会读 `app/schemas/` 最高版本校验，防止忘了改。
 */
object BackupCodec {

    const val FORMAT = "quipo-backup"
    const val FORMAT_VERSION = 1

    /** 与 `AppDatabase` 的 `@Database(version = 20)` 对齐。 */
    const val SCHEMA_VERSION = 20

    /** 可导入的最旧备份 schema：v15 与 v16 表结构一致，只差 D1 的补时间规则。 */
    const val MIN_SCHEMA_VERSION = 15

    private const val ROOT = "备份"
    private const val SETTINGS = "timetableSettings"
    private const val APPEARANCE = "appearanceSettings"

    // ======================= 对外：编码 / 解码 / 校验 =======================

    /**
     * 把 [data] 编码成带缩进的 JSON 文本（UTF-8 字符串）。
     *
     * 编码前会跑一遍 [validate]，保证导出的文件一定能被同版本 App 恢复；
     * 若本机数据本身已违反唯一/外键约束，会抛 [BackupException] 而不是写出坏备份。
     */
    fun encode(data: BackupData): String {
        validate(data)
        val root = JSONObject()
        root.put("format", data.format)
        root.put("formatVersion", data.formatVersion)
        root.put("schemaVersion", data.schemaVersion)
        root.put("exportedAt", data.exportedAt)
        root.put("appVersion", data.appVersion)
        root.put("tasks", JSONArray().apply { data.tasks.forEach { put(it.toJson()) } })
        root.put("subtasks", JSONArray().apply { data.subtasks.forEach { put(it.toJson()) } })
        root.put("lists", JSONArray().apply { data.lists.forEach { put(it.toJson()) } })
        root.put("promotions", JSONArray().apply { data.promotions.forEach { put(it.toJson()) } })
        root.put("myday_dismissed", JSONArray().apply { data.mydayDismissed.forEach { put(it.toJson()) } })
        root.put("habits", JSONArray().apply { data.habits.forEach { put(it.toJson()) } })
        root.put("habit_logs", JSONArray().apply { data.habitLogs.forEach { put(it.toJson()) } })
        root.put("memos", JSONArray().apply { data.memos.forEach { put(it.toJson()) } })
        root.put("courses", JSONArray().apply { data.courses.forEach { put(it.toJson()) } })
        root.put("timetable_archives", JSONArray().apply { data.timetableArchives.forEach { put(it.toJson()) } })
        root.put("pomodoro_sessions", JSONArray().apply { data.pomodoroSessions.forEach { put(it.toJson()) } })
        root.put("pomodoro_contributions", JSONArray().apply { data.pomodoroContributions.forEach { put(it.toJson()) } })
        root.put("task_occurrences", JSONArray().apply { data.taskOccurrences.forEach { put(it.toJson()) } })
        root.put(SETTINGS, data.timetableSettings.toJson().apply {
            // F06 可选同步元数据：新导出写出；旧读取器忽略未知键
            put("uuid", data.timetableSettingsUuid)
            put("hlc", data.timetableSettingsHlc)
            put("origin", data.timetableSettingsOrigin)
            put("settingsVersion", data.timetableSettingsVersion)
        })
        // F08：只有当前确实存在主题色行时才写出（旧备份没有该键）。
        data.appearance?.let { appearance ->
            root.put(APPEARANCE, appearance.toJson())
        }
        return root.toString(2)
    }

    /**
     * 解析并校验 JSON 文本。任何问题都抛 [BackupException]（安全失败，不返回部分数据）。
     */
    fun decode(json: String): BackupData {
        val text = json.trim()
        if (text.isEmpty()) fail("备份文件为空")
        val root = try {
            val tokener = JSONTokener(text)
            val value = tokener.nextValue()
            if (value !is JSONObject) fail("备份文件顶层应为 JSON 对象")
            if (tokener.nextClean() != '\u0000') fail("备份文件 JSON 尾部有多余内容")
            value
        } catch (e: BackupException) {
            throw e
        } catch (e: JSONException) {
            fail("备份文件不是合法 JSON：${e.message ?: e.javaClass.simpleName}")
        } catch (e: RuntimeException) {
            // 某些实现会抛非 JSONException 的解析错误（如数字溢出）
            fail("备份文件不是合法 JSON：${e.message ?: e.javaClass.simpleName}")
        }

        val format = root.reqStr("format", ROOT)
        if (format != FORMAT) fail("不是 Quipo 备份文件：format=$format（期望 $FORMAT）")
        val formatVersion = root.reqInt("formatVersion", ROOT)
        if (formatVersion != FORMAT_VERSION) {
            fail("不支持的备份格式版本：formatVersion=$formatVersion（仅支持 $FORMAT_VERSION）")
        }
        val schemaVersion = root.reqInt("schemaVersion", ROOT)
        if (schemaVersion !in MIN_SCHEMA_VERSION..SCHEMA_VERSION) {
            fail(
                "备份的数据库版本不兼容：schemaVersion=$schemaVersion" +
                    "（支持 $MIN_SCHEMA_VERSION–$SCHEMA_VERSION）"
            )
        }
        val exportedAt = root.reqLong("exportedAt", ROOT)
        val appVersion = root.reqStr("appVersion", ROOT)

        // 贡献表是 v17 新增：旧备份没有这个键，缺省为空数组（旧文件仍可恢复）
        val pomodoroContributions = if (root.has("pomodoro_contributions")) {
            decodeRows(root, "pomodoro_contributions") { o, p -> o.toPomodoroContribution(p) }
        } else {
            emptyList()
        }
        val appearanceObj = if (root.has(APPEARANCE) && !root.isNull(APPEARANCE)) {
            root.reqObj(APPEARANCE, ROOT)
        } else {
            null
        }
        val data = BackupData(
            format = format,
            formatVersion = formatVersion,
            schemaVersion = schemaVersion,
            exportedAt = exportedAt,
            appVersion = appVersion,
            tasks = decodeRows(root, "tasks") { o, p -> o.toTask(p) },
            subtasks = decodeRows(root, "subtasks") { o, p -> o.toSubtask(p) },
            lists = decodeRows(root, "lists") { o, p -> o.toTaskList(p) },
            promotions = decodeRows(root, "promotions") { o, p -> o.toPromotion(p) },
            mydayDismissed = decodeRows(root, "myday_dismissed") { o, p -> o.toMyDayDismiss(p) },
            habits = decodeRows(root, "habits") { o, p -> o.toHabit(p) },
            habitLogs = decodeRows(root, "habit_logs") { o, p -> o.toHabitLog(p) },
            memos = decodeRows(root, "memos") { o, p -> o.toMemo(p) },
            courses = decodeRows(root, "courses") { o, p -> o.toCourse(p) },
            timetableArchives = decodeRows(root, "timetable_archives") { o, p -> o.toTimetableArchive(p) },
            pomodoroSessions = decodeRows(root, "pomodoro_sessions") { o, p -> o.toPomodoroSession(p) },
            pomodoroContributions = pomodoroContributions,
            taskOccurrences = decodeRows(root, "task_occurrences") { o, p -> o.toTaskOccurrence(p) },
            timetableSettings = root.reqObj(SETTINGS, ROOT).toTimetableSettings("$ROOT.$SETTINGS"),
            timetableSettingsUuid = root.reqObj(SETTINGS, ROOT).optStringCompat("uuid", "main"),
            timetableSettingsHlc = root.reqObj(SETTINGS, ROOT).optStringCompat("hlc", ""),
            timetableSettingsOrigin = root.reqObj(SETTINGS, ROOT).optStringCompat("origin", ""),
            timetableSettingsVersion = root.reqObj(SETTINGS, ROOT).optIntCompat("settingsVersion", 1),
            appearance = appearanceObj?.toAppearanceBackup("$ROOT.$APPEARANCE")
        )
        validate(data)
        return data
    }

    /**
     * 校验备份数据（[decode] 与 [BackupManager.restore] 共用；[encode] 也会调用）。
     *
     * 校验范围见文件头注释：版本/必填字段、主键与唯一约束、Room 外键、枚举范围、课表设置。
     * 不通过抛 [BackupException]（message 可直接展示给用户）。
     */
    fun validate(data: BackupData) {
        if (data.format != FORMAT) fail("不是 Quipo 备份：format=${data.format}")
        if (data.formatVersion != FORMAT_VERSION) {
            fail("不支持的备份格式版本：formatVersion=${data.formatVersion}（仅支持 $FORMAT_VERSION）")
        }
        if (data.schemaVersion !in MIN_SCHEMA_VERSION..SCHEMA_VERSION) {
            fail(
                "备份的数据库版本不兼容：schemaVersion=${data.schemaVersion}" +
                    "（支持 $MIN_SCHEMA_VERSION–$SCHEMA_VERSION）"
            )
        }
        if (data.exportedAt <= 0L) fail("exportedAt 无效：${data.exportedAt}")
        if (data.appVersion.isBlank()) fail("appVersion 缺失")

        validateTables(data)
        validateTimetableSettings(data.timetableSettings)
        validateAppearance(data.appearance)
    }

    // ======================= 表校验 =======================

    private fun validateTables(data: BackupData) {
        // ---- 主键 / 唯一键（与 SQLite/Room 约束一致，外加同步 uuid 唯一） ----
        validateIds("tasks", data.tasks) { it.id }
        validateIds("subtasks", data.subtasks) { it.id }
        validateIds("lists", data.lists) { it.id }
        validateIds("habits", data.habits) { it.id }
        validateIds("memos", data.memos) { it.id }
        validateIds("courses", data.courses) { it.id }
        validateIds("timetable_archives", data.timetableArchives) { it.id }
        validateIds("pomodoro_sessions", data.pomodoroSessions) { it.id }
        validateIds("pomodoro_contributions", data.pomodoroContributions) { it.id }
        validateIds("task_occurrences", data.taskOccurrences) { it.id }

        validateUuids("tasks", data.tasks) { it.uuid }
        validateUuids("subtasks", data.subtasks) { it.uuid }
        validateUuids("lists", data.lists) { it.uuid }
        validateUuids("habits", data.habits) { it.uuid }
        validateUuids("pomodoro_contributions", data.pomodoroContributions) { it.uuid }
        validateUuids("habit_logs", data.habitLogs) { it.uuid }
        validateUuids("memos", data.memos) { it.uuid }
        validateUuids("courses", data.courses) { it.uuid }
        // occurrence 没有独立 uuid 列：同步身份是 taskUuid@epochDay，下面单独校验唯一性

        // lists.name 唯一索引
        val listNames = HashSet<String>()
        data.lists.forEachIndexed { i, list ->
            if (!listNames.add(list.name)) fail("lists[$i].name 重复：「${list.name}」")
        }

        // promotions 主键 (taskId, day) + day 格式
        val promos = HashSet<Pair<Long, String>>()
        data.promotions.forEachIndexed { i, p ->
            val key = p.taskId to p.day
            if (!promos.add(key)) fail("promotions[$i] 重复：taskId=${p.taskId}, day=${p.day}")
            try {
                LocalDate.parse(p.day)
            } catch (e: Exception) {
                fail("promotions[$i].day 不是 yyyy-MM-dd：${p.day}")
            }
        }

        // myday_dismissed 主键 taskId
        val dismissIds = HashSet<Long>()
        data.mydayDismissed.forEachIndexed { i, d ->
            if (!dismissIds.add(d.taskId)) fail("myday_dismissed[$i].taskId 重复：${d.taskId}")
        }

        // habit_logs 主键 (habitId, epochDay)
        val habitLogKeys = HashSet<Pair<Long, Long>>()
        data.habitLogs.forEachIndexed { i, l ->
            val key = l.habitId to l.epochDay
            if (!habitLogKeys.add(key)) fail("habit_logs[$i] 重复：habitId=${l.habitId}, epochDay=${l.epochDay}")
        }

        // pomodoro_sessions.runToken 唯一索引（可空、多个 NULL 允许）
        val tokens = HashSet<String>()
        data.pomodoroSessions.forEachIndexed { i, s ->
            val token = s.runToken
            if (token != null && !tokens.add(token)) fail("pomodoro_sessions[$i].runToken 重复：$token")
            if (s.minutes <= 0) fail("pomodoro_sessions[$i].minutes 无效：${s.minutes}")
            if (s.startedAt < 0L) fail("pomodoro_sessions[$i].startedAt 无效：${s.startedAt}")
        }

        // ---- Room 外键（SQLite 真会拒绝的引用）：子项 → 父项必须存在 ----
        val taskIds = data.tasks.map { it.id }.toSet()
        data.subtasks.forEachIndexed { i, s ->
            if (s.taskId !in taskIds) fail("subtasks[$i].taskId=${s.taskId} 指向不存在的任务")
        }
        data.promotions.forEachIndexed { i, p ->
            if (p.taskId !in taskIds) fail("promotions[$i].taskId=${p.taskId} 指向不存在的任务")
        }
        data.mydayDismissed.forEachIndexed { i, d ->
            if (d.taskId !in taskIds) fail("myday_dismissed[$i].taskId=${d.taskId} 指向不存在的任务")
        }
        data.taskOccurrences.forEachIndexed { i, o ->
            if (o.taskId !in taskIds) fail("task_occurrences[$i].taskId=${o.taskId} 指向不存在的任务")
        }

        // task_occurrences：同一任务同一天只能一行（本地 taskId 与跨端 taskUuid 两个口径都查）
        val occurrenceKeys = HashSet<Pair<Long, Long>>()
        val occurrenceSyncKeys = HashSet<Pair<String, Long>>()
        data.taskOccurrences.forEachIndexed { i, o ->
            val key = o.taskId to o.epochDay
            if (!occurrenceKeys.add(key)) {
                fail("task_occurrences[$i] 重复：taskId=${o.taskId}, epochDay=${o.epochDay}")
            }
            if (o.taskUuid.isNotEmpty()) {
                val syncKey = o.taskUuid to o.epochDay
                if (!occurrenceSyncKeys.add(syncKey)) {
                    fail("task_occurrences[$i] 重复：taskUuid=${o.taskUuid}, epochDay=${o.epochDay}")
                }
            }
            if (o.status !in TaskOccurrence.STATUSES) {
                fail("task_occurrences[$i].status 无效：${o.status}")
            }
            if (o.status == TaskOccurrence.STATUS_DONE && o.doneAt == null) {
                fail("task_occurrences[$i] 是 DONE 但没有 doneAt")
            }
            if (o.status == TaskOccurrence.STATUS_SKIPPED && o.skippedAt == null) {
                fail("task_occurrences[$i] 是 SKIPPED 但没有 skippedAt")
            }
        }

        // ---- 枚举/范围校验（明显越界的数据会让 UI/统计/提醒算错，安全失败） ----
        data.habits.forEachIndexed { i, h ->
            val remind = h.remindMinute
            if (remind != null && remind !in 0..1439) fail("habits[$i].remindMinute 越界：$remind")
            if (h.repeatType != Habit.REPEAT_WEEKLY && h.repeatType != Habit.REPEAT_INTERVAL) {
                fail("habits[$i].repeatType 无效：${h.repeatType}")
            }
            if (h.weekdays !in 0..Habit.ALL_WEEKDAYS) fail("habits[$i].weekdays 越界：${h.weekdays}")
            if (h.intervalDays < 1) fail("habits[$i].intervalDays 无效：${h.intervalDays}")
            if (h.note.codePointCount(0, h.note.length) > 1000) fail("habits[$i].note 过长")
        }
        data.memos.forEachIndexed { i, m ->
            if (m.title.codePointCount(0, m.title.length) > 200) fail("memos[$i].title 过长")
            if (m.title.any { it == '\n' || it == '\r' || it.isISOControl() }) fail("memos[$i].title 含换行/控制字符")
        }
        data.courses.forEachIndexed { i, c ->
            if (c.weekday !in 1..7) fail("courses[$i].weekday 越界：${c.weekday}")
            if (c.startPeriod < 1) fail("courses[$i].startPeriod 无效：${c.startPeriod}")
            if (c.endPeriod < c.startPeriod) {
                fail("courses[$i] 节次区间无效：${c.startPeriod}..${c.endPeriod}")
            }
        }
        data.timetableArchives.forEachIndexed { i, a ->
            if (a.courseCount < 0) fail("timetable_archives[$i].courseCount 无效：${a.courseCount}")
        }
        // 重复字段只容错不拒收（ToA §2.1）：缺省按默认值解释，非生效字段忽略，
        // 生效字段非法时由 RepeatRules.effectiveMode 在计算/提醒/统计路径降级为 NONE；
        // 原始数据保留，不因为一台旧设备的一条坏字段拒绝整包备份。
    }

    private fun <T> validateIds(table: String, items: List<T>, id: (T) -> Long) {
        val seen = HashSet<Long>()
        items.forEachIndexed { i, item ->
            val v = id(item)
            if (v <= 0L) fail("$table[$i].id 无效：$v")
            if (!seen.add(v)) fail("$table[$i].id 重复：$v")
        }
    }

    /** 非空 uuid 在同一张表内必须唯一（空串保留旧数据原样，不强制）。 */
    private fun <T> validateUuids(table: String, items: List<T>, uuid: (T) -> String) {
        val seen = HashSet<String>()
        items.forEachIndexed { i, item ->
            val u = uuid(item)
            if (u.isNotEmpty() && !seen.add(u)) fail("$table[$i].uuid 重复：$u")
        }
    }

    // ======================= 实体 → JSON =======================

    private fun Task.toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("title", title)
        put("notes", notes)
        putN("dueAt", dueAt)
        putN("startAt", startAt)
        putN("endAt", endAt)
        put("durationMinutes", durationMinutes)
        put("important", important)
        put("urgent", urgent)
        put("listName", listName)
        putN("listId", listId)
        put("done", done)
        putN("doneAt", doneAt)
        put("pomodoroPlanned", pomodoroPlanned)
        put("pomodoroDone", pomodoroDone)
        put("reminderMinutes", reminderMinutes)
        put("createdAt", createdAt)
        put("uuid", uuid)
        put("hlc", hlc)
        put("origin", origin)
        put("fieldHlc", fieldHlc)
        put("repeatMode", repeatMode)
        put("repeatWeekdays", repeatWeekdays)
        put("repeatIntervalDays", repeatIntervalDays)
        putN("repeatEndEpochDay", repeatEndEpochDay)
        putN("repeatEffectiveEpochDay", repeatEffectiveEpochDay)
        put("repeatAutoSkipOverdue", repeatAutoSkipOverdue)
    }

    private fun Subtask.toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("taskId", taskId)
        put("title", title)
        put("done", done)
        put("sortOrder", sortOrder)
        put("uuid", uuid)
        put("hlc", hlc)
        put("origin", origin)
        put("taskUuid", taskUuid)
    }

    private fun PomodoroSession.toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        putN("taskId", taskId)
        put("startedAt", startedAt)
        put("minutes", minutes)
        putN("runToken", runToken)
        put("origin", origin)
        putN("workUid", workUid)
        putN("contributionId", contributionId)
    }

    private fun PomodoroContribution.toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("uuid", uuid)
        put("hlc", hlc)
        put("origin", origin)
        put("v", v)
        put("startedAt", startedAt)
        put("epochDay", epochDay)
        put("minuteOfDay", minuteOfDay)
        put("tzOffsetMinutes", tzOffsetMinutes)
        put("minutes", minutes)
        putN("taskUuid", taskUuid)
        put("count", count)
    }

    private fun TaskOccurrence.toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("taskId", taskId)
        put("taskUuid", taskUuid)
        put("epochDay", epochDay)
        put("scheduledAt", scheduledAt)
        put("status", status)
        putN("doneAt", doneAt)
        putN("skippedAt", skippedAt)
        put("hlc", hlc)
        put("origin", origin)
    }

    private fun TaskList.toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("name", name)
        put("note", note)
        put("color", color)
        put("sortOrder", sortOrder)
        put("createdAt", createdAt)
        put("uuid", uuid)
        put("hlc", hlc)
        put("origin", origin)
    }

    private fun Promotion.toJson(): JSONObject = JSONObject().apply {
        put("taskId", taskId)
        put("day", day)
    }

    private fun MyDayDismiss.toJson(): JSONObject = JSONObject().apply {
        put("taskId", taskId)
        put("createdAt", createdAt)
    }

    private fun Course.toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("name", name)
        put("room", room)
        put("teacher", teacher)
        put("weekday", weekday)
        put("startPeriod", startPeriod)
        put("endPeriod", endPeriod)
        put("weeks", weeks)
        put("color", color)
        put("note", note)
        put("createdAt", createdAt)
        put("uuid", uuid)
        put("hlc", hlc)
        put("origin", origin)
    }

    private fun TimetableArchive.toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("name", name)
        put("payload", payload)
        put("courseCount", courseCount)
        put("createdAt", createdAt)
    }

    private fun Habit.toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("name", name)
        put("colorIndex", colorIndex)
        putN("remindMinute", remindMinute)
        put("repeatType", repeatType)
        put("weekdays", weekdays)
        put("intervalDays", intervalDays)
        put("startEpochDay", startEpochDay)
        put("archived", archived)
        put("note", note)
        put("createdAt", createdAt)
        put("uuid", uuid)
        put("hlc", hlc)
        put("origin", origin)
    }

    private fun HabitLog.toJson(): JSONObject = JSONObject().apply {
        put("habitId", habitId)
        put("epochDay", epochDay)
        put("uuid", uuid)
        put("hlc", hlc)
        put("origin", origin)
        put("habitUuid", habitUuid)
    }

    private fun Memo.toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("text", text)
        put("title", title)
        put("createdAt", createdAt)
        put("updatedAt", updatedAt)
        putN("remindAt", remindAt)
        put("uuid", uuid)
        put("hlc", hlc)
        put("origin", origin)
    }

    private fun TimetableSettings.toJson(): JSONObject = JSONObject().apply {
        put("semesterMonday", semesterMonday.toString())
        put("totalWeeks", totalWeeks)
        put("showWeekends", showWeekends)
        put("showInactiveCourses", showInactiveCourses)
        put("morningCount", morningCount)
        put("afternoonCount", afternoonCount)
        put("eveningCount", eveningCount)
        put("periodMinutes", periodMinutes)
        put("breakMinutes", breakMinutes)
        put("periods", JSONArray().apply {
            periods.forEach { p ->
                put(JSONObject().apply {
                    put("startMinute", p.startMinute)
                    put("endMinute", p.endMinute)
                })
            }
        })
    }

    private fun AppearanceBackup.toJson(): JSONObject = JSONObject().apply {
        put("settingsVersion", settingsVersion)
        put("baseColor", baseColor)
        put("uuid", uuid)
        put("hlc", hlc)
        put("origin", origin)
    }

    /** null 要显式写成 JSON null（直接 `put(key, null)` 会删掉 key，导致缺字段）。 */
    private fun JSONObject.putN(key: String, value: Any?) {
        put(key, value ?: JSONObject.NULL)
    }

    // ======================= JSON → 实体 =======================

    private fun <T> decodeRows(root: JSONObject, key: String, parse: (JSONObject, String) -> T): List<T> {
        val arr = root.reqArr(key, ROOT)
        val out = ArrayList<T>(arr.length())
        for (i in 0 until arr.length()) {
            val path = "$key[$i]"
            val value = arr.get(i)
            if (value !is JSONObject) fail("$path 应为对象")
            out += parse(value, path)
        }
        return out
    }

    private fun JSONObject.toTask(p: String): Task {
        val important = reqBool("important", p)
        val urgent = reqBool("urgent", p)
        val done = reqBool("done", p)
        return TaskSchedule.withDue(Task(
            id = reqLong("id", p),
            title = reqStr("title", p),
            notes = reqStr("notes", p),
            dueAt = reqLongOrNull("dueAt", p),
            startAt = reqLongOrNull("startAt", p),
            endAt = reqLongOrNull("endAt", p),
            durationMinutes = reqInt("durationMinutes", p),
            important = important,
            urgent = urgent,
            listName = reqStr("listName", p),
            listId = reqLongOrNull("listId", p),
            done = done,
            doneAt = reqLongOrNull("doneAt", p),
            pomodoroPlanned = reqInt("pomodoroPlanned", p),
            pomodoroDone = reqInt("pomodoroDone", p),
            reminderMinutes = reqInt("reminderMinutes", p),
            createdAt = reqLong("createdAt", p),
            uuid = reqStr("uuid", p),
            hlc = reqStr("hlc", p),
            origin = reqStr("origin", p),
            fieldHlc = reqStr("fieldHlc", p),
            repeatMode = optStrOr("repeatMode", RepeatRule.MODE_NONE),
            repeatWeekdays = optIntOr("repeatWeekdays", RepeatRule.ALL_WEEKDAYS),
            repeatIntervalDays = optIntOr("repeatIntervalDays", 2),
            repeatEndEpochDay = optLongOrNull("repeatEndEpochDay"),
            repeatEffectiveEpochDay = optLongOrNull("repeatEffectiveEpochDay"),
            repeatAutoSkipOverdue = optBoolOr("repeatAutoSkipOverdue", false)
        ))
    }

    private fun JSONObject.toSubtask(p: String): Subtask = Subtask(
        id = reqLong("id", p),
        taskId = reqLong("taskId", p),
        title = reqStr("title", p),
        done = reqBool("done", p),
        sortOrder = reqInt("sortOrder", p),
        uuid = reqStr("uuid", p),
        hlc = reqStr("hlc", p),
        origin = reqStr("origin", p),
        taskUuid = reqStr("taskUuid", p)
    )

    private fun JSONObject.toPomodoroSession(p: String): PomodoroSession = PomodoroSession(
        id = reqLong("id", p),
        taskId = reqLongOrNull("taskId", p),
        startedAt = reqLong("startedAt", p),
        minutes = reqInt("minutes", p),
        runToken = reqStrOrNull("runToken", p),
        // v17 新列：旧备份没有，用默认值
        origin = optStrOr("origin", ""),
        workUid = if (has("workUid") && !isNull("workUid")) getString("workUid") else null,
        contributionId = if (has("contributionId") && !isNull("contributionId")) getString("contributionId") else null
    )

    private fun JSONObject.toPomodoroContribution(p: String): PomodoroContribution = PomodoroContribution(
        id = reqLong("id", p),
        uuid = reqStr("uuid", p),
        hlc = optStrOr("hlc", ""),
        origin = optStrOr("origin", ""),
        v = optIntOr("v", 1),
        startedAt = reqLong("startedAt", p),
        epochDay = reqLong("epochDay", p),
        minuteOfDay = reqInt("minuteOfDay", p),
        tzOffsetMinutes = optIntOr("tzOffsetMinutes", 0),
        minutes = reqInt("minutes", p),
        taskUuid = if (has("taskUuid") && !isNull("taskUuid")) getString("taskUuid") else null,
        count = optIntOr("count", 1)
    )

    private fun JSONObject.toTaskOccurrence(p: String): TaskOccurrence = TaskOccurrence(
        id = reqLong("id", p),
        taskId = reqLong("taskId", p),
        taskUuid = reqStr("taskUuid", p),
        epochDay = reqLong("epochDay", p),
        scheduledAt = reqLong("scheduledAt", p),
        status = reqStr("status", p),
        doneAt = reqLongOrNull("doneAt", p),
        skippedAt = reqLongOrNull("skippedAt", p),
        hlc = reqStr("hlc", p),
        origin = reqStr("origin", p)
    )

    private fun JSONObject.toTaskList(p: String): TaskList = TaskList(
        id = reqLong("id", p),
        name = reqStr("name", p),
        note = reqStr("note", p),
        color = reqInt("color", p),
        sortOrder = reqInt("sortOrder", p),
        createdAt = reqLong("createdAt", p),
        uuid = reqStr("uuid", p),
        hlc = reqStr("hlc", p),
        origin = reqStr("origin", p)
    )

    private fun JSONObject.toPromotion(p: String): Promotion = Promotion(
        taskId = reqLong("taskId", p),
        day = reqStr("day", p)
    )

    private fun JSONObject.toMyDayDismiss(p: String): MyDayDismiss = MyDayDismiss(
        taskId = reqLong("taskId", p),
        createdAt = reqLong("createdAt", p)
    )

    private fun JSONObject.toCourse(p: String): Course = Course(
        id = reqLong("id", p),
        name = reqStr("name", p),
        room = reqStr("room", p),
        teacher = reqStr("teacher", p),
        weekday = reqInt("weekday", p),
        startPeriod = reqInt("startPeriod", p),
        endPeriod = reqInt("endPeriod", p),
        weeks = reqStr("weeks", p),
        color = reqInt("color", p),
        note = reqStr("note", p),
        createdAt = reqLong("createdAt", p),
        uuid = reqStr("uuid", p),
        hlc = reqStr("hlc", p),
        origin = reqStr("origin", p)
    )

    private fun JSONObject.toTimetableArchive(p: String): TimetableArchive = TimetableArchive(
        id = reqLong("id", p),
        name = reqStr("name", p),
        payload = reqStr("payload", p),
        courseCount = reqInt("courseCount", p),
        createdAt = reqLong("createdAt", p)
    )

    private fun JSONObject.toHabit(p: String): Habit = Habit(
        id = reqLong("id", p),
        name = reqStr("name", p),
        colorIndex = reqInt("colorIndex", p),
        remindMinute = reqIntOrNull("remindMinute", p),
        repeatType = reqInt("repeatType", p),
        weekdays = reqInt("weekdays", p),
        intervalDays = reqInt("intervalDays", p),
        startEpochDay = reqLong("startEpochDay", p),
        archived = reqBool("archived", p),
        note = optStrOr("note", ""),
        createdAt = reqLong("createdAt", p),
        uuid = reqStr("uuid", p),
        hlc = reqStr("hlc", p),
        origin = reqStr("origin", p)
    )

    private fun JSONObject.toHabitLog(p: String): HabitLog = HabitLog(
        habitId = reqLong("habitId", p),
        epochDay = reqLong("epochDay", p),
        uuid = reqStr("uuid", p),
        hlc = reqStr("hlc", p),
        origin = reqStr("origin", p),
        habitUuid = reqStr("habitUuid", p)
    )

    private fun JSONObject.toMemo(p: String): Memo = Memo(
        id = reqLong("id", p),
        text = reqStr("text", p),
        title = optStrOr("title", ""),
        createdAt = reqLong("createdAt", p),
        updatedAt = reqLong("updatedAt", p),
        remindAt = reqLongOrNull("remindAt", p),
        uuid = reqStr("uuid", p),
        hlc = reqStr("hlc", p),
        origin = reqStr("origin", p)
    )

    private fun JSONObject.toTimetableSettings(p: String): TimetableSettings {
        val semesterMonday = reqStr("semesterMonday", p)
        val date = try {
            LocalDate.parse(semesterMonday)
        } catch (e: Exception) {
            fail("$p.semesterMonday 不是 yyyy-MM-dd：$semesterMonday")
        }
        val periodsArr = reqArr("periods", p)
        val periods = ArrayList<PeriodTime>(periodsArr.length())
        for (i in 0 until periodsArr.length()) {
            val pp = "$p.periods[$i]"
            val obj = periodsArr.get(i)
            if (obj !is JSONObject) fail("$pp 应为对象")
            periods += PeriodTime(
                startMinute = obj.reqInt("startMinute", pp),
                endMinute = obj.reqInt("endMinute", pp)
            )
        }
        return TimetableSettings(
            semesterMonday = date,
            totalWeeks = reqInt("totalWeeks", p),
            showWeekends = reqBool("showWeekends", p),
            showInactiveCourses = reqBool("showInactiveCourses", p),
            morningCount = reqInt("morningCount", p),
            afternoonCount = reqInt("afternoonCount", p),
            eveningCount = reqInt("eveningCount", p),
            periodMinutes = reqInt("periodMinutes", p),
            breakMinutes = reqInt("breakMinutes", p),
            periods = periods
        )
    }

    /** F08 可选主题色对象：旧备份没有该键时上层传 null，不制造默认行。 */
    private fun JSONObject.toAppearanceBackup(p: String): AppearanceBackup = AppearanceBackup(
        settingsVersion = optIntCompat("settingsVersion", 1),
        // 缺字段按默认 5；类型/范围在 validateAppearance 里拒绝（备份是用户数据，不静默夹取）。
        baseColor = optIntCompat("baseColor", AppearancePrefs.DEFAULT_BASE_COLOR),
        uuid = optStringCompat("uuid", AppearancePrefs.ID).ifBlank { AppearancePrefs.ID },
        hlc = optStringCompat("hlc", ""),
        origin = optStringCompat("origin", "")
    )

    /** 可选字符串：旧备份没有该键时用默认值。 */
    private fun JSONObject.optStringCompat(key: String, fallback: String): String {
        if (!has(key) || isNull(key)) return fallback
        return get(key) as? String ?: fallback
    }

    private fun JSONObject.optIntCompat(key: String, fallback: Int): Int {
        if (!has(key) || isNull(key)) return fallback
        return (get(key) as? Number)?.toInt() ?: fallback
    }

    // ======================= 课表设置校验 =======================

    private fun validateTimetableSettings(s: TimetableSettings) {
        validateTimetableSettings(s, SETTINGS)
    }

    private fun validateAppearance(a: AppearanceBackup?) {
        if (a == null) return
        if (a.settingsVersion < 1) fail("$APPEARANCE.settingsVersion 无效：${a.settingsVersion}")
        if (a.baseColor !in AppearancePrefs.MIN_BASE_COLOR..AppearancePrefs.MAX_BASE_COLOR) {
            fail(
                "$APPEARANCE.baseColor 越界：${a.baseColor}" +
                    "（应为 ${AppearancePrefs.MIN_BASE_COLOR}..${AppearancePrefs.MAX_BASE_COLOR}）"
            )
        }
    }

    private fun validateTimetableSettings(s: TimetableSettings, p: String) {
        if (s.totalWeeks !in 1..100) fail("$p.totalWeeks 越界：${s.totalWeeks}（应为 1..100）")
        if (s.morningCount < 0 || s.afternoonCount < 0 || s.eveningCount < 0) {
            fail("$p 上午/下午/晚上节数不能为负：${s.morningCount}/${s.afternoonCount}/${s.eveningCount}")
        }
        if (s.periodMinutes !in 1..720) fail("$p.periodMinutes 越界：${s.periodMinutes}")
        if (s.breakMinutes !in 0..720) fail("$p.breakMinutes 越界：${s.breakMinutes}")
        if (s.periods.isEmpty()) fail("$p.periods 不能为空（至少 1 节）")
        val expectedSize = s.morningCount + s.afternoonCount + s.eveningCount
        if (s.periods.size != expectedSize) {
            fail("$p.periods 数量（${s.periods.size}）与上午+下午+晚上节数（$expectedSize）不一致")
        }
        s.periods.forEachIndexed { i, period ->
            if (period.startMinute < 0 || period.endMinute > 24 * 60 || period.endMinute <= period.startMinute) {
                fail("$p.periods[$i] 时间无效：${period.startMinute}..${period.endMinute}")
            }
        }
    }

    // ======================= JSON 严格读取工具 =======================

    private fun fail(message: String): Nothing = throw BackupException(message)

    // ---- 容错读取（重复规则字段：缺省/类型异常按默认值，不拒收整包，ToA §2.1） ----

    private fun JSONObject.optStrOr(key: String, default: String): String {
        if (!has(key) || isNull(key)) return default
        return get(key) as? String ?: default
    }

    private fun JSONObject.optIntOr(key: String, default: Int): Int {
        if (!has(key) || isNull(key)) return default
        return when (val v = get(key)) {
            is Int -> v
            is Long -> if (v in Int.MIN_VALUE..Int.MAX_VALUE) v.toInt() else default
            else -> default
        }
    }

    private fun JSONObject.optLongOrNull(key: String): Long? {
        if (!has(key) || isNull(key)) return null
        return when (val v = get(key)) {
            is Int -> v.toLong()
            is Long -> v
            else -> null
        }
    }

    /** Boolean 或 0/1 数字都接受（PC 端可能按 wire 数字写）。 */
    private fun JSONObject.optBoolOr(key: String, default: Boolean): Boolean {
        if (!has(key) || isNull(key)) return default
        return when (val v = get(key)) {
            is Boolean -> v
            is Number -> v.toLong() != 0L
            else -> default
        }
    }

    private fun JSONObject.reqObj(key: String, path: String): JSONObject {
        if (!has(key) || isNull(key)) fail("$path.$key 缺失")
        val v = get(key)
        if (v !is JSONObject) fail("$path.$key 应为对象")
        return v
    }

    private fun JSONObject.reqArr(key: String, path: String): JSONArray {
        if (!has(key) || isNull(key)) fail("$path.$key 缺失")
        val v = get(key)
        if (v !is JSONArray) fail("$path.$key 应为数组")
        return v
    }

    private fun JSONObject.reqStr(key: String, path: String): String {
        if (!has(key) || isNull(key)) fail("$path.$key 缺失")
        val v = get(key)
        if (v !is String) fail("$path.$key 应为字符串")
        return v
    }

    private fun JSONObject.reqStrOrNull(key: String, path: String): String? {
        if (!has(key)) fail("$path.$key 缺失（可为 null，但字段必须存在）")
        if (isNull(key)) return null
        val v = get(key)
        if (v !is String) fail("$path.$key 应为字符串或 null")
        return v
    }

    private fun JSONObject.reqLong(key: String, path: String): Long {
        if (!has(key) || isNull(key)) fail("$path.$key 缺失")
        return asLong(get(key), "$path.$key")
    }

    private fun JSONObject.reqLongOrNull(key: String, path: String): Long? {
        if (!has(key)) fail("$path.$key 缺失（可为 null，但字段必须存在）")
        if (isNull(key)) return null
        return asLong(get(key), "$path.$key")
    }

    private fun JSONObject.reqInt(key: String, path: String): Int {
        if (!has(key) || isNull(key)) fail("$path.$key 缺失")
        return asInt(get(key), "$path.$key")
    }

    private fun JSONObject.reqIntOrNull(key: String, path: String): Int? {
        if (!has(key)) fail("$path.$key 缺失（可为 null，但字段必须存在）")
        if (isNull(key)) return null
        return asInt(get(key), "$path.$key")
    }

    private fun JSONObject.reqBool(key: String, path: String): Boolean {
        if (!has(key) || isNull(key)) fail("$path.$key 缺失")
        val v = get(key)
        if (v !is Boolean) fail("$path.$key 应为 true/false")
        return v
    }

    private fun asLong(v: Any?, path: String): Long = when (v) {
        is Int -> v.toLong()
        is Long -> v
        else -> fail("$path 应为整数")
    }

    private fun asInt(v: Any?, path: String): Int {
        val l = asLong(v, path)
        if (l < Int.MIN_VALUE || l > Int.MAX_VALUE) fail("$path 超出 Int 范围：$l")
        return l.toInt()
    }
}

/**
 * 本地备份的完整内容（`BackupCodec` 编解码与 `BackupManager` 恢复共用）。
 *
 * 各字段与数据库表一一对应（JSON 里用表名）；行对象是 Room 实体，保留 id 与同步元数据。
 */
data class BackupData(
    val format: String = BackupCodec.FORMAT,
    val formatVersion: Int = BackupCodec.FORMAT_VERSION,
    val schemaVersion: Int = BackupCodec.SCHEMA_VERSION,
    val exportedAt: Long = 0L,
    val appVersion: String = "",
    val tasks: List<Task> = emptyList(),
    val subtasks: List<Subtask> = emptyList(),
    val lists: List<TaskList> = emptyList(),
    val promotions: List<Promotion> = emptyList(),
    val mydayDismissed: List<MyDayDismiss> = emptyList(),
    val habits: List<Habit> = emptyList(),
    val habitLogs: List<HabitLog> = emptyList(),
    val memos: List<Memo> = emptyList(),
    val courses: List<Course> = emptyList(),
    val timetableArchives: List<TimetableArchive> = emptyList(),
    val pomodoroSessions: List<PomodoroSession> = emptyList(),
    val pomodoroContributions: List<PomodoroContribution> = emptyList(),
    val taskOccurrences: List<TaskOccurrence> = emptyList(),
    val timetableSettings: TimetableSettings = TimetableSettings(),
    /** F06 课表设置行的同步元数据（可选；旧备份没有时为空/默认）。 */
    val timetableSettingsUuid: String = "main",
    val timetableSettingsHlc: String = "",
    val timetableSettingsOrigin: String = "",
    val timetableSettingsVersion: Int = 1,
    /** F08 全局主题色行（可选；旧备份没有时为 null，恢复不改本机主题色）。 */
    val appearance: AppearanceBackup? = null
)

/** F08 主题色同步行的备份形态（只含主题色，不含其它外观偏好）。 */
data class AppearanceBackup(
    val settingsVersion: Int = 1,
    val baseColor: Int = 5,
    val uuid: String = "main",
    val hlc: String = "",
    val origin: String = ""
)
