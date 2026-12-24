package app.quipo.domain

/**
 * 日程页当前看的是哪一"栏"。
 *
 * - [MyDay]：某一天的并集视图（截止落在那天的 + 被拉进那天的）
 * - [All]：所有日程
 * - [Inbox]：未归清单的日程（`listId == null`，行内显示为「收件箱」）
 * - [List]：某个普通清单
 */
sealed interface AgendaScope {
    data object MyDay : AgendaScope
    data object All : AgendaScope
    data object Inbox : AgendaScope
    data class List(val listId: Long) : AgendaScope
}
