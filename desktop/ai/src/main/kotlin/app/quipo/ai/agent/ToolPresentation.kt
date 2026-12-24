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
        "timetable_get" to "读取课表设置",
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
        "courses_create_batch" to "批量创建课程",
        "courses_update" to "更新课程",
        "timetable_start_new" to "开始新课表",
        "tasks_delete" to "加入待删队列",
        "lists_delete" to "加入待删队列",
        "memos_delete" to "加入待删队列",
        "habits_delete" to "加入待删队列",
        "courses_delete" to "加入待删队列",
        "timetable_archive_delete" to "加入待删队列",
        "delete_finish" to "等待你确认删除…",
        // 旧会话历史兼容：新工具列表不再出现这个名字。
        "tasks_delete_finish" to "等待你确认删除…"
    )

    fun label(name: String, argumentsJson: String): String {
        val base = labels[name] ?: name
        if (name == "delete_finish" || name == "tasks_delete_finish") return base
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
            "tasks_delete", "lists_delete", "memos_delete", "habits_delete",
            "courses_delete", "timetable_archive_delete" -> "已加入待删队列（尚未删除）"

            "delete_finish", "tasks_delete_finish" -> deleteSummary(data)
            "lists_create" -> entityTitle(data, listOf("list", "data"))?.let { "已创建清单「${it.take(30)}」" }
            "lists_update" -> entityTitle(data, listOf("list", "data"))?.let { "已更新清单「${it.take(30)}」" }
            "tasks_create" -> {
                val count = countOf(data)
                entityTitle(data, listOf("task", "data"))?.let { "已创建日程「${it.take(30)}」" }
                    ?: if (count > 0) "已创建 $count 条日程" else "已创建日程"
            }

            "tasks_update" -> countOf(data).takeIf { it > 0 }?.let { "已更新 $it 条日程" } ?: "已更新日程"
            "tasks_set_done" -> doneSummary(data)
            "tasks_repeat_stop" -> repeatStopSummary(data)
            "tasks_move_to_list" -> countOf(data).takeIf { it > 0 }?.let { "已移动 $it 条日程" } ?: "已移动日程"
            "memos_create" -> entityTitle(data, listOf("memo", "data"))?.let { "已创建备忘「${it.take(30)}」" }
                ?: "已创建备忘"

            "memos_update" -> "已更新备忘"
            "habits_check_in" -> "已打卡"
            "sync_trigger" -> "已触发同步"
            "timetable_update" -> "已更新课表设置"
            "courses_create_batch" -> number(data?.get("created"))?.let { "已创建 $it 门课程" } ?: "已处理批量建课"
            "courses_update" -> "已更新课程"
            "timetable_start_new" -> when (data?.get("status")) {
                "approved" -> "已归档并清空课表"
                "noop" -> "没有课程，无需归档"
                "denied", "timeout", "cancelled" -> "未改动课表"
                else -> "课表操作已处理"
            }

            "context_today" -> "已读取今日上下文"
            "sync_status" -> "已读取同步状态"
            "entity_get" -> "已读取条目"
            "my_day_list" -> "已读取我的一天"
            "timetable_get" -> "已读取课表设置"
            "courses_list" -> "已读取课程列表"
            "timetable_archives_list" -> "已读取历史课表"
            "timetable_archive_get" -> "已读取历史课表详情"
            "stats_overview" -> statsSummary(data)
            "quadrant_list" -> quadrantSummary(data)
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

    /**
     * 重复任务完成的摘要：区分撤销、只完成本次、以及跳过积压。
     * 有逾期未处理时只提示数量，不声称已跳过；失败路径不会走到这里。
     */
    private fun doneSummary(data: Map<String, Any?>?): String {
        if (data == null) return "已标记完成"
        val task = (data["task"] as? Map<*, *>)?.let { map -> map.entries.associate { it.key.toString() to it.value } }
        val done = when (val raw = data["done"] ?: task?.get("done")) {
            is Boolean -> raw
            is Number -> raw.toInt() != 0
            else -> null
        }
        if (done == false) return "已取消完成"
        val skipped = number(data["skippedBacklog"]) ?: 0
        val overdueOthers = number(data["overdueOthers"]) ?: 0
        return when {
            skipped > 0 -> "已标记完成，跳过 $skipped 条逾期"
            overdueOthers > 0 -> "已标记完成，另有 $overdueOthers 条逾期未处理"
            else -> "已标记完成"
        }
    }

    /** 停止重复的摘要：已停止时说明幂等；有跳过时给出实际条数。 */
    private fun repeatStopSummary(data: Map<String, Any?>?): String {
        if (data == null) return "已停止重复"
        val skipped = number(data["skippedBacklog"]) ?: 0
        val alreadyStopped = data["alreadyStopped"] as? Boolean == true
        return when {
            skipped > 0 -> "已停止重复，跳过 $skipped 条待办"
            alreadyStopped -> "重复已停止（此前已停止）"
            else -> "已停止重复"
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

    private fun statsSummary(data: Map<String, Any?>?): String {
        if (data == null) return "已读取统计"
        val today = data["today"] as? Map<*, *>
        val overdue = data["overdue"] as? Map<*, *>
        val quadrants = data["quadrants"] as? Map<*, *>
        val parts = mutableListOf<String>()
        val rate = number(today?.get("rate"))
        parts += if (rate == null) "今日无到期" else "今日完成率 $rate%"
        number(overdue?.get("count"))?.let { parts += "逾期 $it" }
        number(quadrants?.get("total"))?.let { parts += "四象限 $it" }
        return parts.joinToString(" · ")
    }

    private fun quadrantSummary(data: Map<String, Any?>?): String {
        val counts = data?.get("counts") as? Map<*, *> ?: return "已读取四象限"
        return listOf("q1", "q2", "q3", "q4")
            .joinToString(" · ") { key -> "$key ${number(counts[key]) ?: 0}" }
    }

    fun refs(name: String, result: AiToolResult): List<AiEntityRef> {
        if (!result.ok) return emptyList()
        val out = mutableListOf<AiEntityRef>()
        collectRefs(result.resultData, hint = hintForTool(name), depth = 0, out = out)
        return out.distinctBy { it.type to it.id }.take(20)
    }

    private fun hintForTool(name: String): String? = when {
        name.startsWith("tasks_") -> "task"
        name.startsWith("lists_") -> "list"
        name.startsWith("memos_") -> "memo"
        name.startsWith("habits_") -> "habit"
        name.startsWith("courses_") -> "course"
        name == "quadrant_list" -> "task"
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
                val kindType = when (map["kind"] as? String) {
                    "task" -> "task"
                    "list" -> "list"
                    "memo" -> "memo"
                    "habit" -> "habit"
                    "course" -> "course"
                    else -> null
                }
                val type = (map["type"] as? String)?.takeIf { it in setOf("task", "list", "memo", "habit") }
                    ?: kindType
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
        for (key in listOf("task", "list", "memo", "habit")) {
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
