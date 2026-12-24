package app.quipo.data

import org.json.JSONArray
import org.json.JSONObject

/** 回收站快照：任务整行 + 全部子任务 + 全部 occurrence。 */
data class TrashSnapshot(
    val task: Task,
    val subtasks: List<Subtask>,
    val occurrences: List<TaskOccurrence>
)

/**
 * 回收站快照的 JSON 编解码。
 *
 * 所有字段显式写出（不依赖默认值），这样以后实体加字段时旧快照仍能按默认值恢复。
 * 解码遇到损坏/不认识的 payload 抛 [IllegalArgumentException]，由调用方决定提示并保留条目。
 */
object TrashCodec {

    fun encode(snapshot: TrashSnapshot): String = JSONObject().apply {
        put("version", 1)
        put("task", snapshot.task.toJson())
        put("subtasks", JSONArray().apply { snapshot.subtasks.forEach { put(it.toJson()) } })
        put("occurrences", JSONArray().apply { snapshot.occurrences.forEach { put(it.toJson()) } })
    }.toString()

    fun decode(payload: String): TrashSnapshot {
        val root = try {
            JSONObject(payload)
        } catch (e: Exception) {
            throw IllegalArgumentException("回收站快照已损坏", e)
        }
        val task = root.optJSONObject("task")?.toTask()
            ?: throw IllegalArgumentException("回收站快照缺少任务")
        val subtasksJson = root.optJSONArray("subtasks")
        val subtasks = ArrayList<Subtask>(subtasksJson?.length() ?: 0)
        if (subtasksJson != null) {
            for (i in 0 until subtasksJson.length()) subtasks += subtasksJson.getJSONObject(i).toSubtask()
        }
        val occurrencesJson = root.optJSONArray("occurrences")
        val occurrences = ArrayList<TaskOccurrence>(occurrencesJson?.length() ?: 0)
        if (occurrencesJson != null) {
            for (i in 0 until occurrencesJson.length()) {
                occurrences += occurrencesJson.getJSONObject(i).toOccurrence()
            }
        }
        return TrashSnapshot(task, subtasks, occurrences)
    }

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

    private fun JSONObject.toTask(): Task = Task(
        id = optLong("id", 0L),
        title = optString("title", ""),
        notes = optString("notes", ""),
        dueAt = optLongOrNull("dueAt"),
        startAt = optLongOrNull("startAt"),
        endAt = optLongOrNull("endAt"),
        durationMinutes = optInt("durationMinutes", 25),
        important = optBoolean("important", false),
        urgent = optBoolean("urgent", false),
        listName = optString("listName", "收件箱"),
        listId = optLongOrNull("listId"),
        done = optBoolean("done", false),
        doneAt = optLongOrNull("doneAt"),
        pomodoroPlanned = optInt("pomodoroPlanned", 1),
        pomodoroDone = optInt("pomodoroDone", 0),
        reminderMinutes = optInt("reminderMinutes", 10),
        createdAt = optLong("createdAt", 0L),
        uuid = optString("uuid", ""),
        hlc = optString("hlc", ""),
        origin = optString("origin", ""),
        fieldHlc = optString("fieldHlc", ""),
        repeatMode = optString("repeatMode", RepeatRule.MODE_NONE),
        repeatWeekdays = optInt("repeatWeekdays", RepeatRule.ALL_WEEKDAYS),
        repeatIntervalDays = optInt("repeatIntervalDays", 2),
        repeatEndEpochDay = optLongOrNull("repeatEndEpochDay"),
        repeatEffectiveEpochDay = optLongOrNull("repeatEffectiveEpochDay"),
        repeatAutoSkipOverdue = optBoolean("repeatAutoSkipOverdue", false)
    )

    private fun Subtask.toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("title", title)
        put("done", done)
        put("sortOrder", sortOrder)
        put("uuid", uuid)
        put("hlc", hlc)
        put("origin", origin)
        put("taskUuid", taskUuid)
    }

    private fun JSONObject.toSubtask(): Subtask = Subtask(
        taskId = 0L,
        title = optString("title", ""),
        done = optBoolean("done", false),
        sortOrder = optInt("sortOrder", 0),
        uuid = optString("uuid", ""),
        hlc = optString("hlc", ""),
        origin = optString("origin", ""),
        taskUuid = optString("taskUuid", "")
    )

    private fun TaskOccurrence.toJson(): JSONObject = JSONObject().apply {
        put("epochDay", epochDay)
        put("scheduledAt", scheduledAt)
        put("status", status)
        putN("doneAt", doneAt)
        putN("skippedAt", skippedAt)
        put("hlc", hlc)
        put("origin", origin)
        put("taskUuid", taskUuid)
    }

    private fun JSONObject.toOccurrence(): TaskOccurrence = TaskOccurrence(
        taskId = 0L,
        taskUuid = optString("taskUuid", ""),
        epochDay = optLong("epochDay", 0L),
        scheduledAt = optLong("scheduledAt", 0L),
        status = optString("status", TaskOccurrence.STATUS_PENDING),
        doneAt = optLongOrNull("doneAt"),
        skippedAt = optLongOrNull("skippedAt"),
        hlc = optString("hlc", ""),
        origin = optString("origin", "")
    )

    private fun JSONObject.putN(key: String, value: Long?) {
        if (value == null) put(key, JSONObject.NULL) else put(key, value)
    }

    private fun JSONObject.optLongOrNull(key: String): Long? =
        if (!has(key) || isNull(key)) null else optLong(key)

}
