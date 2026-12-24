package app.quipo.ui

/**
 * 从返回栈（栈底 → 栈顶）判断当前页面所属的 dock tab 根路由。
 *
 * 详情、编辑、搜索、设置、深链等页面不在 dock 里，按它们下方最近的 dock 页归属；
 * 完全没有 dock 页（异常/独立栈）时返回 null，调用方保持原有切 tab 行为即可。
 */
fun owningDockTab(backStackRoutes: List<String>, dockRoutes: Collection<String>): String? {
    if (dockRoutes.isEmpty()) return null
    val dock = dockRoutes.toSet()
    return backStackRoutes.asReversed().firstOrNull { it in dock }
}

/**
 * dock 点击前需要先弹回的目标根页。
 *
 * 当前已在所属 tab 根页（或无法判断所属 tab）时返回 null；
 * 在详情/嵌套页时返回根路由，调用方用 `popBackStack(owner, inclusive = false)`
 * 归一（**不 saveState**），再走原有的 save/restore 切 tab。
 */
fun dockRootPopTarget(backStackRoutes: List<String>, dockRoutes: Collection<String>): String? {
    val owner = owningDockTab(backStackRoutes, dockRoutes) ?: return null
    return owner.takeIf { backStackRoutes.lastOrNull() != it }
}
