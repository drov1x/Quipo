package app.quipo.ai.agent

import app.quipo.ai.model.AiEntityRef
import app.quipo.ai.tool.AiToolResult
import app.quipo.sync.Json

/** 把工具调用/结果转成让人能看懂的中文标签、摘要与跳转引用。 */
internal object ToolPresentation {

    private val labels = mapOf(
        "context_today" to "读取今日上下文",
        "tasks_search" to "搜索日程",
        "entity_get" to "查看条目",
        "lists_list" to "查看清单",
        "memos_list" to "查看备忘",
        "habits_list" to "查看习惯",
        "sync_status" to "查看同步状态",
        "my_day_list" to "查看我的一天",
        "timetable_get" to "查看课表设置",
        "courses_list" to "查看课程",
        "timetable_archives_list" to "查看历史课表",
        "timetable_archive_get" to "查看历史课表详情",
        "stats_overview" to "查看统计",
        "quadrant_list" to "查看四象限",
        "tasks_create" to "创建日程",
        "tasks_update" to "更新日程",
        "tasks_set_done" to "标记完成",
        "tasks_repeat_stop" to "停止重复",
        "tasks_move_to_list" to "移动日程",
        "memos_create" to "创建备忘",
        "memos_update" to "更新备忘",
        "habits_check_in" to "习惯打卡",
        "sync_trigger" to "触发同步",
        "lists_create" to "创建清单",
        "lists_update" to "更新清单",
        "timetable_update" to "更新课表设置",
        "courses_create_batch" to "批量建课",
        "courses_update" to "更新课程",
        "tasks_delete" to "加入待删队列",
        "lists_delete" to "加入待删队列",
        "memos_delete" to "加入待删队列",
        "habits_delete" to "加入待删队列",
        "courses_delete" to "加入待删队列",
        "timetable_archive_delete" to "加入待删队列",
        "delete_finish" to "等待你确认删除…",
        // 旧会话历史里的工具卡仍显示旧名。
        "tasks_delete_finish" to "等待你确认删除…",
        "timetable_start_new" to "等待你确认开始新课表…"
    )

    /** 这些工具不把参数里的标题拼进 label（确认类/无实体标题）。 */
    private val plainLabels = setOf(
        "delete_finish", "tasks_delete_finish", "timetable_start_new"
    )

    /** 入队工具：只入队，不删除。 */
    private val enqueueTools = setOf(
        "tasks_delete", "lists_delete", "memos_delete", "habits_delete",
        "courses_delete", "timetable_archive_delete"
    )

    fun label(name: String, argumentsJson: String): String {
        val base = labels[name] ?: name
        if (name in plainLabels) return base
        val title = argumentTitle(argumentsJson) ?: return base
        return "$base「${title.take(30)}」"
    }

    private fun argumentTitle(argumentsJson: String): String? {
        val map = runCatching { Json.parse(argumentsJson) as? Map<*, *> }.getOrNull() ?: return null
        return (map["title"] as? String)?.takeIf { it.isNotBlank() }
            ?: (map["name"] as? String)?.takeIf { it.isNotBlank() }
            ?: (map["query"] as? String)?.takeIf { it.isNotBlank() }
    }

    fun summary(name: String, result: AiToolResult): String {
        if (!result.ok) {
            val reason = result.errorMessage?.takeIf { it.isNotBlank() }
                ?: result.errorCode?.takeIf { it.isNotBlank() }
                ?: "未知错误"
            val code = result.errorCode?.takeIf { it.isNotBlank() && it != reason }
            return if (code == null) {
                "失败：${reason.take(80)}"
            } else {
                "失败：${reason.take(80)}（$code）"
            }
        }
        val data = result.resultData
        val specific = when (name) {
            in enqueueTools -> "已加入待删队列（尚未删除）"
            "delete_finish", "tasks_delete_finish" -> deleteSummary(data)
            "timetable_start_new" -> timetableStartSummary(data)
            "lists_create" -> entityTitle(data, listOf("list", "data"))?.let { "已创建清单「${it.take(30)}」" }
            "lists_update" -> entityTitle(data, listOf("list", "data"))?.let { "已更新清单「${it.take(30)}」" }
                ?: "已更新清单"
            "tasks_create" -> {
                val count = countOf(data)
                entityTitle(data, listOf("task", "data"))?.let { "已创建日程「${it.take(30)}」" }
                    ?: if (count > 0) "已创建 $count 条日程" else "已创建日程"
            }

            "tasks_update" -> countOf(data).takeIf { it > 0 }?.let { "已更新 $it 条日程" } ?: "已更新日程"
            "tasks_set_done" -> {
                val skipped = number(data?.get("skippedBacklog")) ?: 0
                if (skipped > 0) "已标记完成（跳过 $skipped 条积压）" else "已标记完成"
            }

            "tasks_repeat_stop" -> {
                val skipped = number(data?.get("skippedBacklog")) ?: 0
                if (skipped > 0) "已停止重复（跳过 $skipped 条积压）" else "已停止重复"
            }
            "tasks_move_to_list" -> countOf(data).takeIf { it > 0 }?.let { "已移动 $it 条日程" } ?: "已移动日程"
            "memos_create" -> entityTitle(data, listOf("memo", "data"))?.let { "已创建备忘「${it.take(30)}」" }
                ?: "已创建备忘"

            "memos_update" -> "已更新备忘"
            "habits_check_in" -> "已打卡"
            "sync_trigger" -> "已触发同步"
            "context_today" -> "已读取今日上下文"
            "sync_status" -> "已读取同步状态"
            "entity_get" -> "已读取条目"
            "my_day_list" -> countOf(data).let { "已读取我的一天（$it 条）" }
            "timetable_get" -> "已读取课表设置"
            "timetable_update" -> "已更新课表设置"
            "courses_list" -> "已读取 ${countOf(data)} 门课程"
            "timetable_archives_list" -> "已读取 ${countOf(data)} 份历史课表"
            "timetable_archive_get" -> "已读取历史课表"
            "stats_overview" -> "已读取统计总览"
            "quadrant_list" -> "已读取四象限任务"
            "courses_create_batch" -> {
                val created = number(data?.get("created")) ?: 0
                val errors = number(data?.get("errors")) ?: 0
                if (errors > 0) "已创建 $created 门课程，$errors 门失败" else "已创建 $created 门课程"
            }

            "courses_update" -> entityTitle(data, listOf("course"))?.let { "已更新课程「${it.take(30)}」" }
                ?: "已更新课程"
            else -> null
        }
        if (specific != null) return specific
        val count = countOf(data)
        return when {
            count > 0 -> "读取到 $count 条数据"
            data != null && data.isNotEmpty() -> "已完成"
            else -> "已完成"
        }
    }

    private fun deleteSummary(data: Map<String, Any?>?): String {
        if (data == null) return "删除请求已处理"
        val status = data["status"] as? String
        if (status in setOf("denied", "timeout", "cancelled", "canceled")) return "未删除"
        val approved = data["approved"] as? Boolean
        val items = (data["items"] as? List<*>).orEmpty().mapNotNull { it as? Map<*, *> }
        val deleted = number(data["deletedCount"]) ?: number(data["deleted"])
            ?: (data["deleted"] as? List<*>)?.size
            ?: (data["deletedItems"] as? List<*>)?.size
            ?: items.count { it["result"] == "deleted" }
        val skipped = number(data["skippedCount"]) ?: number(data["skipped"])
            ?: (data["skipped"] as? List<*>)?.size
            ?: (data["notDeleted"] as? List<*>)?.size
            ?: items.count { it["result"] != null && it["result"] != "deleted" }
        if (approved == false || status in setOf("noop")) return "未删除"
        if (deleted == 0) return "未删除"
        if (skipped > 0) return "已删除 $deleted 项，$skipped 项未删除"
        if (deleted > 0) return "已删除 $deleted 项"
        return if (approved == true || status == "approved") "删除已处理" else "未删除"
    }

    private fun timetableStartSummary(data: Map<String, Any?>?): String {
        val status = data?.get("status") as? String
        val confirmed = data?.get("confirmed") as? Boolean ?: false
        val courseCount = number(data?.get("courseCount")) ?: 0
        return when (status) {
            "approved" -> if (confirmed) "已归档 $courseCount 门课程并清空课表" else "未执行"
            "denied" -> "未执行（用户拒绝）"
            "timeout" -> "未执行（确认超时）"
            "cancelled" -> "未执行（已取消）"
            "noop" -> "没有课程，无需归档清空"
            "failed" -> "归档失败，课表未清空"
            else -> "未执行"
        }
    }

    fun refs(name: String, result: AiToolResult): List<AiEntityRef> {
        if (!result.ok) return emptyList()
        // 删除结果里的条目已经不存在；课表/归档不是 UI 认识的引用类型。
        if (name == "delete_finish" || name == "tasks_delete_finish") return emptyList()
        if (name.startsWith("timetable_") || name.startsWith("courses_")) return emptyList()
        val out = mutableListOf<AiEntityRef>()
        collectRefs(result.resultData, hint = hintForTool(name), depth = 0, out = out)
        return out.distinctBy { it.type to it.id }.take(20)
    }

    private fun hintForTool(name: String): String? = when {
        name.startsWith("tasks_") -> "task"
        name.startsWith("lists_") -> "list"
        name.startsWith("memos_") -> "memo"
        name.startsWith("habits_") -> "habit"
        else -> null
    }

    private fun collectRefs(
        value: Any?,
        hint: String?,
        depth: Int,
        out: MutableList<AiEntityRef>
    ) {
        if (depth > 4 || out.size >= 20) return
        when (value) {
            is Map<*, *> -> {
                val map = value.entries.associate { it.key.toString() to it.value }
                val type = (map["type"] as? String)?.takeIf { it in setOf("task", "list", "memo", "habit") }
                    ?: hint
                    ?: inferType(map)
                val id = firstString(map, "id", "taskId", "listId", "memoId", "habitId", "uuid")
                val title = firstString(map, "title", "name", "subject")
                if (type != null && id != null && title != null) {
                    out += AiEntityRef(
                        type = type,
                        id = id,
                        title = title,
                        listId = firstString(map, "listId", "listUuid"),
                        listName = firstString(map, "listName")
                    )
                }
                map.forEach { (key, child) ->
                    if (child is Map<*, *> || child is List<*>) {
                        collectRefs(child, hintForField(key) ?: type, depth + 1, out)
                    }
                }
            }

            is List<*> -> value.forEach { collectRefs(it, hint, depth + 1, out) }
            else -> Unit
        }
    }

    private fun hintForField(key: String): String? = when (key.lowercase()) {
        "task", "tasks" -> "task"
        "list", "lists" -> "list"
        "memo", "memos" -> "memo"
        "habit", "habits" -> "habit"
        else -> null
    }

    private fun inferType(map: Map<String, Any?>): String? = when {
        map.containsKey("startAt") || map.containsKey("dueAt") || map.containsKey("done") -> "task"
        map.containsKey("sortOrder") && map.containsKey("name") -> "list"
        map.containsKey("habitUuid") || map.containsKey("epochDay") -> "habit"
        map.containsKey("body") -> "memo"
        else -> null
    }

    private fun firstString(map: Map<String, Any?>, vararg keys: String): String? {
        for (key in keys) {
            val value = map[key]
            if (value is String && value.isNotBlank()) return value
            if (value is Number) return value.toString()
        }
        return null
    }

    private fun entityTitle(data: Map<String, Any?>?, nestedKeys: List<String>): String? {
        if (data == null) return null
        firstString(data, "title", "name", "subject")?.let { return it }
        for (key in nestedKeys) {
            val child = data[key] as? Map<*, *> ?: continue
            val map = child.entries.associate { it.key.toString() to it.value }
            firstString(map, "title", "name", "subject")?.let { return it }
        }
        return null
    }

    private fun countOf(data: Map<String, Any?>?): Int {
        if (data == null) return 0
        number(data["count"])?.let { return it }
        for (key in listOf("items", "tasks", "lists", "memos", "habits", "created", "updated", "deleted")) {
            (data[key] as? List<*>)?.let { return it.size }
        }
        for (key in listOf("task", "list", "memo", "habit", "course")) {
            if (data[key] is Map<*, *>) return 1
        }
        return if (firstString(data, "id", "title", "name") != null) 1 else 0
    }

    private fun number(value: Any?): Int? = when (value) {
        is Number -> value.toInt()
        is String -> value.toIntOrNull()
        else -> null
    }
}
