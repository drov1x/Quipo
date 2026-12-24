package app.quipo.ui.memo

/** 备忘页多选的目标类型：习惯与备忘录互斥，同一时间只选一种。 */
enum class MemoSelectKind { HABIT, MEMO }

/**
 * 备忘页多选状态（纯数据，可单测）：
 *
 * - [kind] 为 null 表示不在多选态；
 * - [ids] 是该类型下已选中的 id；
 * - 两种多选互斥：进入另一种类型时整体替换（旧的清掉）；
 * - 取消最后一个选中项时退出多选态（与日程页「选择集非空即多选态」一致）。
 */
data class MemoSelection(
    val kind: MemoSelectKind? = null,
    val ids: Set<Long> = emptySet()
) {
    val active: Boolean get() = kind != null

    /** 长按进入多选并选中 [id]；已在同类型多选中则只追加。 */
    fun start(kind: MemoSelectKind, id: Long): MemoSelection =
        if (this.kind == kind) copy(ids = ids + id) else MemoSelection(kind, setOf(id))

    /** 多选态下点条目切换选中；点掉最后一个就退出多选。 */
    fun toggle(kind: MemoSelectKind, id: Long): MemoSelection {
        if (this.kind != kind) return MemoSelection(kind, setOf(id))
        val next = if (id in ids) ids - id else ids + id
        return if (next.isEmpty()) MemoSelection() else copy(ids = next)
    }

    /** 全选 [all]；空集合等于退出多选。 */
    fun selectAll(kind: MemoSelectKind, all: Collection<Long>): MemoSelection {
        val target = all.toSet()
        return if (target.isEmpty()) MemoSelection() else MemoSelection(kind, target)
    }

    fun clear(): MemoSelection = MemoSelection()

    /** 某一类型的选中集合；不是当前类型时为空。 */
    fun idsOf(kind: MemoSelectKind): Set<Long> = if (this.kind == kind) ids else emptySet()
}

/**
 * 选中的习惯在 [epochDay] 是否全部已打卡（决定底部条文案「完成」还是「取消完成」）。
 *
 * [doneKeys] 是 (habitId, epochDay) 的打卡集合；没选中任何习惯时为 false。
 */
fun habitsAllDone(
    selectedIds: Set<Long>,
    doneKeys: Set<Pair<Long, Long>>,
    epochDay: Long
): Boolean = selectedIds.isNotEmpty() && selectedIds.all { id -> (id to epochDay) in doneKeys }
