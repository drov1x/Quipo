package app.quipo.desktop

import app.quipo.core.Merger
import java.time.LocalDate

/**
 * 四象限看板的任务集：**全部未完成**任务，不受左栏当前清单/范围或顶部搜索词裁剪。
 *
 * 排序只做一件事：当前清单/范围内的成员（[priorityIds]）在各象限内排前，其余未完成随后仍全部保留；
 * 两组内部都保持传入顺序（Store.tasks() 的确定性顺序：dueAt 升序、无到期最后、同值保持原顺序）。
 * 纯显示层排序，不改任何任务字段。
 */
fun quadrantBoardTasks(
    tasks: List<Merger.Entity>,
    priorityIds: Set<String>
): List<Merger.Entity> {
    val pending = tasks.filter { !isDone(it) }
    if (priorityIds.isEmpty()) return pending
    val (priority, rest) = pending.partition { it.id in priorityIds }
    return priority + rest
}

/**
 * 当前清单/范围对应的优先成员 id。
 *
 * - “全部日程”没有额外优先差异 → 空集合；
 * - 其它范围复用 [filterByScope]（清单=该清单成员，我的一天=真正 MyDay 规则成员，收件箱/未来七天等同理）。
 * 只用于看板排序，不用于过滤或计数。
 */
fun quadrantPriorityIds(
    tasks: List<Merger.Entity>,
    scope: Scope,
    marks: MyDayMarks = MyDayMarks(),
    today: LocalDate = LocalDate.now()
): Set<String> {
    if (scope == Scope.All) return emptySet()
    return filterByScope(tasks, scope, marks, today).mapTo(LinkedHashSet()) { it.id }
}

/**
 * 看板选择状态：以**全部任务**解析 [selectedIds]（含中栏选中的已完成项），
 * 保证“顶部已选 N 项”、看板 armed 状态与操作条可操作集合一致，不会静默丢按钮。
 */
data class QuadrantSelection(
    /** 选中且仍存在的任务（含已完成）。 */
    val tasks: List<Merger.Entity>,
    val pending: List<Merger.Entity>,
    val done: List<Merger.Entity>
) {
    /** 只有未完成目标才能被看板归类；done 仍保留供批量取消完成。 */
    val armed: Boolean get() = pending.isNotEmpty()
}

fun quadrantSelection(allTasks: List<Merger.Entity>, selectedIds: Set<String>): QuadrantSelection {
    val selected = allTasks.filter { it.id in selectedIds }
    return QuadrantSelection(
        tasks = selected,
        pending = selected.filter { !isDone(it) },
        done = selected.filter { isDone(it) }
    )
}

/** 归类目标：done 不写库（不自动取消完成），missing 只用于如实提示。 */
data class QuadrantAssignTargets(
    val pending: List<Merger.Entity>,
    val done: List<Merger.Entity>,
    val missingIds: Set<String>
) {
    val doneCount: Int get() = done.size
    val hasOnlyDone: Boolean get() = pending.isEmpty() && done.isNotEmpty()
}

fun quadrantAssignTargets(
    ids: Collection<String>,
    allTasks: List<Merger.Entity>
): QuadrantAssignTargets {
    val byId = allTasks.associateBy { it.id }
    val distinct = ids.distinct()
    val found = distinct.mapNotNull { byId[it] }
    return QuadrantAssignTargets(
        pending = found.filter { !isDone(it) },
        done = found.filter { isDone(it) },
        missingIds = distinct.filterTo(LinkedHashSet()) { it !in byId }
    )
}

/**
 * 归类结果提示：保留 changed/failed/原象限语义，并如实说明 done 未归入。
 * done-only 由调用方使用专门文案，不进本函数。
 */
fun quadrantAssignToast(changed: Int, failed: Int, doneSkipped: Int): String {
    val base = when {
        changed == 0 && failed == 0 -> "仍在原象限"
        failed > 0 && changed > 0 -> "已归类 $changed 项，失败 $failed 项（Ctrl+Z 撤销成功项）"
        failed > 0 -> "归类失败 $failed 项"
        else -> "已归类 $changed 项（Ctrl+Z 撤销）"
    }
    return if (doneSkipped > 0) {
        "$base；$doneSkipped 项已完成未归入（需先取消完成）"
    } else {
        base
    }
}

/** 看板格头/移动菜单共用的罗马数字徽标；越界也返回可显示值，不让 UI 崩。 */
fun quadrantNumeral(index: Int): String =
    listOf("Ⅰ", "Ⅱ", "Ⅲ", "Ⅳ").getOrElse(index) { "?" }

/** 移动象限选项的统一名称与行动提示（与编辑页 2×2 卡同源）。 */
fun quadrantHint(index: Int): String =
    listOf("马上做", "计划做", "尽快处理", "有空再说").getOrElse(index) { "" }

/**
 * 普通点击的语义（桌面三栏）：
 * - 已在显式多选态：切换该条；
 * - Ctrl/Shift：进入多选并切换该条；
 * - 否则：打开只读详情，不隐式选中。
 */
enum class QuadrantClickAction { OPEN_DETAIL, TOGGLE_SELECTION }

fun quadrantClickAction(selectionMode: Boolean, additive: Boolean): QuadrantClickAction =
    if (selectionMode || additive) QuadrantClickAction.TOGGLE_SELECTION else QuadrantClickAction.OPEN_DETAIL

/** 四象限页右栏实际应显示的面板（B3：Detail 不能再被看板分支静默忽略）。 */
enum class QuadrantRightPane { BOARD, EDITOR, DETAIL, TRASH }

fun quadrantRightPane(right: RightPanel): QuadrantRightPane = when (right) {
    is RightPanel.Editor -> QuadrantRightPane.EDITOR
    is RightPanel.Detail -> QuadrantRightPane.DETAIL
    RightPanel.Trash -> QuadrantRightPane.TRASH
    RightPanel.Stats -> QuadrantRightPane.BOARD
    // 课程详情只可能出现在日程页；四象限页按看板处理，不新增面板。
    is RightPanel.CourseDetail -> QuadrantRightPane.BOARD
}
