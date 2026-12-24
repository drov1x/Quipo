package app.quipo.domain

import app.quipo.data.Task

/**
 * 列表的「未完成 / 已完成」两段。
 *
 * 视图页的日、周、月列表和日程页共用同一套口径：
 * - 未完成在前，按到期时间升序，没有到期时间的垫底；
 * - 已完成在后，按完成时间倒序（最近完成的在上）。
 */
data class TaskSections(
    val pending: List<Task>,
    val completed: List<Task>
)

/** 把一批任务拆成未完成 / 已完成两段；不修改传入列表。 */
fun splitPendingDone(tasks: List<Task>): TaskSections {
    val pending = tasks
        .filter { !it.done }
        .sortedBy { it.dueAt ?: Long.MAX_VALUE }
    val completed = tasks
        .filter { it.done }
        .sortedByDescending { it.doneAt ?: 0L }
    return TaskSections(pending = pending, completed = completed)
}
