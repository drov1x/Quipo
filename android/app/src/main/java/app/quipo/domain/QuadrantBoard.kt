package app.quipo.domain

import app.quipo.data.Task

/**
 * 四象限看板的纯显示规则（不写库、不改任务字段）。
 *
 * - 看板只收未完成任务；已完成仍可在日程列表/搜索/统计里看到。
 * - 每格内部先放「我的一天」成员，再放其余未完成；两组各自沿用 DAO 的确定性顺序
 *   （到期升序、无到期最后、同时间创建时间倒序）。
 * - 优先只影响排序，不影响象限归属或计数。
 */
data class QuadrantBoardState(
    val groups: Map<Quadrant, List<Task>>,
    val pendingCount: Int
) {
    fun pendingIn(quadrant: Quadrant): List<Task> = groups[quadrant].orEmpty()
    fun pendingIdsIn(quadrant: Quadrant): List<Long> = pendingIn(quadrant).map { it.id }
}

object QuadrantBoard {

    /** 先按我的一天成员优先，再沿用主列表的既有排序。Comparator 是稳定排序。 */
    private fun displayOrder(myDayIds: Set<Long>): Comparator<Task> =
        compareBy<Task> { it.id !in myDayIds }
            .thenBy { if (it.dueAt == null) 1 else 0 }
            .thenBy { it.dueAt ?: Long.MAX_VALUE }
            .thenByDescending { it.createdAt }

    fun build(tasks: List<Task>, myDayIds: Set<Long> = emptySet()): QuadrantBoardState {
        val pending = tasks.filter { !it.done }
        val order = displayOrder(myDayIds)
        return QuadrantBoardState(
            groups = Quadrant.entries.associateWith { quadrant ->
                pending.filter { it.quadrant() == quadrant }.sortedWith(order)
            },
            pendingCount = pending.size
        )
    }
}
