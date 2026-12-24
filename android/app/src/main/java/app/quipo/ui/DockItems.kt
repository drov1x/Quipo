package app.quipo.ui

/** 底栏最多 5 项：日程固定 + 最多再放 4 个（与设置页「底栏页面」一致）。 */
internal const val MAX_DOCK_ITEMS = 5

/** 允许出现在底栏的页面 id，顺序与设置页一致。 */
internal val ALL_DOCK_IDS = listOf(
    Routes.AGENDA,
    Routes.MONTH,
    Routes.QUADRANT,
    Routes.POMODORO,
    Routes.TIMETABLE,
    Routes.MEMO,
    Routes.AI
)

/**
 * 清洗底栏配置（偏好里的旧值/手改值可能越界）：
 * - 只保留已知页面 id，去重；
 * - 日程固定排第一（缺了补回来）——日程页挂着设置入口；
 * - 最多 [MAX_DOCK_ITEMS] 项，超出的从尾部丢弃（例如旧的 6 项配置）；
 * - 空输入返回空，调用方回退到默认底栏。
 */
internal fun sanitizeDockItems(raw: List<String>): List<String> {
    val picked = raw.map { it.trim() }.filter { it in ALL_DOCK_IDS }.distinct()
    if (picked.isEmpty()) return emptyList()
    val ordered = buildList {
        add(Routes.AGENDA)
        picked.forEach { if (it != Routes.AGENDA) add(it) }
    }
    return ordered.take(MAX_DOCK_ITEMS)
}
