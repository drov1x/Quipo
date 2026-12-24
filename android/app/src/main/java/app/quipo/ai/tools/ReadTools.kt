package app.quipo.ai.tools

import app.quipo.ai.data.*

import app.quipo.ai.data.AiDataPort
import app.quipo.ai.tool.AiTool

/**
 * 14 个只读工具。
 *
 * 桌面适配器只需要依赖 `ReadTools(port).tools`；工具名固定，顺序任意
 * （协议层 `tools/list` 按 name 排序）。
 */
class ReadTools(private val port: AiDataPort) {

    val tools: List<AiTool> = listOf(
        ContextTodayTool(port),
        TasksSearchTool(port),
        EntityGetTool(port),
        ListsListTool(port),
        MemosListTool(port),
        HabitsListTool(port),
        SyncStatusTool(port),
        MyDayListTool(port),
        TimetableGetTool(port),
        CoursesListTool(port),
        TimetableArchivesListTool(port),
        TimetableArchiveGetTool(port),
        StatsOverviewTool(port),
        QuadrantListTool(port)
    )

    companion object {
        val TOOL_NAMES: Set<String> = linkedSetOf(
            "context_today",
            "tasks_search",
            "entity_get",
            "lists_list",
            "memos_list",
            "habits_list",
            "sync_status",
            "my_day_list",
            "timetable_get",
            "courses_list",
            "timetable_archives_list",
            "timetable_archive_get",
            "stats_overview",
            "quadrant_list"
        )
    }
}
