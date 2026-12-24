package app.quipo.ui.month

import app.quipo.data.Task
import app.quipo.domain.DateLabels
import java.time.LocalDate

/**
 * 按 `dueAt` 的本地自然日归组。
 *
 * 跨天任务的次日剩余段只是时间轴上的视觉溢出（Q1），**不进入这个映射**：
 * 一个任务只属于它 dueAt 的那一天，所以周/日列表、计数与统计都不会重复。
 */
fun tasksByDueDay(tasks: List<Task>): Map<LocalDate, List<Task>> =
    tasks.mapNotNull { task -> task.dueAt?.let { DateLabels.toDate(it) to task } }
        .groupBy({ it.first }, { it.second })

/** 周列表（整周）：按周窗口顺序拼接每天的任务，每个任务只在 dueAt 日出现一次。 */
fun weekTasksOf(
    weekDates: List<LocalDate>,
    byDay: Map<LocalDate, List<Task>>
): List<Task> = weekDates.flatMap { byDay[it].orEmpty() }
