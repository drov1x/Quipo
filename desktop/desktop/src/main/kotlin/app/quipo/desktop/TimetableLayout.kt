package app.quipo.desktop

import app.quipo.core.CourseLike
import app.quipo.core.coversWeek

/**
 * 课表里要画的一块：课程 + 实际要画的节次区间。
 * [ghost] = 非本周课程（中性灰、垫在本周课程下面）。
 */
data class CoursePlacement(
    val course: CourseLike,
    val startPeriod: Int,
    val endPeriod: Int,
    val ghost: Boolean
)

/**
 * 一天的绘制分层。
 *
 * 图层语义：[ghosts] 在 [active] 下面。Compose 的 Box 里后声明的子节点画在上面，
 * 所以绘制顺序是 [drawOrder]：先 ghost，再 active。
 */
data class TimetableDayLayout(
    val ghosts: List<CoursePlacement>,
    val active: List<CoursePlacement>
) {
    /** 从下到上的绘制顺序：ghost 先画，active 后画并盖住它。 */
    val drawOrder: List<CoursePlacement> get() = ghosts + active
}

/** 节次越界（改过节数、课程跨过总节数）时夹回可视范围。 */
fun CourseLike.toPlacement(periodCount: Int, ghost: Boolean): CoursePlacement {
    val last = periodCount.coerceAtLeast(1)
    val start = startPeriod.coerceIn(1, last)
    val end = endPeriod.coerceIn(start, last)
    return CoursePlacement(this, start, end, ghost)
}

/**
 * 把 [startPeriod]..[endPeriod] 里被本周课程占住的节次挖掉，只留下需要灰色显示的连续片段。
 *
 * 例：课 A 本周占第 3-4 节、课 B 非本周占第 3-5 节 → B 只该在第 5 节露出灰色。
 */
fun uncoveredRuns(startPeriod: Int, endPeriod: Int, covered: Set<Int>): List<IntRange> {
    if (startPeriod > endPeriod) return emptyList()
    val runs = mutableListOf<IntRange>()
    var runStart = -1
    for (period in startPeriod..endPeriod) {
        val visible = period !in covered
        if (visible && runStart < 0) runStart = period
        if (!visible && runStart >= 0) {
            runs += runStart..(period - 1)
            runStart = -1
        }
    }
    if (runStart >= 0) runs += runStart..endPeriod
    return runs
}

/**
 * 一天的课表布局。
 *
 * - 本周课程 → [TimetableDayLayout.active]（原样整块画，正常课程色）。
 * - 非本周课程 → [TimetableDayLayout.ghosts]（只有当 [showInactiveCourses] 打开时），
 *   且只保留没被本周课程盖住的连续片段：被盖住的部分不画，露出来的部分才显示灰色。
 *
 * 用户示例（周一 1-2 节/1-10 周课程 1，周一 1-5 节/11-20 周课程 2）：
 * 第 5 周 → active=课程 1(1-2)，ghost=课程 2(3-5)；第 15 周 → active=课程 2(1-5)，无 ghost。
 */
fun layoutDay(
    dayCourses: List<CourseLike>,
    week: Int,
    periodCount: Int,
    showInactiveCourses: Boolean
): TimetableDayLayout {
    val active = dayCourses
        .filter { coversWeek(it.weeks, week) }
        .map { it.toPlacement(periodCount, ghost = false) }
    if (!showInactiveCourses) return TimetableDayLayout(ghosts = emptyList(), active = active)

    val covered = active.flatMap { (it.startPeriod..it.endPeriod).toList() }.toSet()
    val ghosts = dayCourses
        .filterNot { coversWeek(it.weeks, week) }
        .map { it.toPlacement(periodCount, ghost = true) }
        .flatMap { placement ->
            uncoveredRuns(placement.startPeriod, placement.endPeriod, covered).map { run ->
                placement.copy(startPeriod = run.first, endPeriod = run.last)
            }
        }
    return TimetableDayLayout(ghosts = ghosts, active = active)
}
