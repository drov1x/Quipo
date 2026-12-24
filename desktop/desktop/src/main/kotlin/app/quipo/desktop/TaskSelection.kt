package app.quipo.desktop

/**
 * 点击卡片/勾选框后新的选择集合（纯逻辑，便于单测）。
 *
 * - [additive]（Ctrl/Shift）或已经处于多选态 [multiActive]：切换该 id（加选 / 减选）；
 * - 否则：单选该 id。
 *
 * 这样「第一次点卡片 → 单选并进入多选态；再点另一张（或它的方形勾选框）→ 加选；
 * 再点已选项 → 取消」，不会出现勾第二个把第一个替换掉。
 */
fun nextSelection(
    current: Set<String>,
    id: String,
    additive: Boolean,
    multiActive: Boolean
): Set<String> = when {
    additive || multiActive -> if (id in current) current - id else current + id
    else -> setOf(id)
}

/**
 * 桌面选择态的原子快照：id 集合、范围锚点、是否处于显式选择模式。
 *
 * 「清空」和「完成一条」都必须显式收口 mode，避免停在“已选 0 项 + 整列方形框”。
 * 显式进入选择模式但尚未选任何项仍是合法初始态（active=true），不自动退出。
 */
data class SelectionUiState(
    val ids: Set<String> = emptySet(),
    val anchor: String? = null,
    val mode: Boolean = false
) {
    val active: Boolean get() = mode || ids.isNotEmpty()

    fun cleared(): SelectionUiState = SelectionUiState()

    /** 看板完成某条后：移除该 id、必要时清锚点，并退出显式选择模式。 */
    fun afterTaskCompleted(id: String): SelectionUiState = copy(
        ids = ids - id,
        anchor = anchor?.takeIf { it != id },
        mode = false
    )

    /**
     * 右键把单条任务移入别的清单后：从选择集合/锚点里移除它（它可能已不在当前清单视图里）；
     * 若因此一项不剩，同时退出显式选择模式，避免留下“已选 0 项 + 整列选择框”。
     * 该条未被选中时原样返回，不打断其它已选项及显式选择模式。
     */
    fun afterTaskMovedOut(id: String): SelectionUiState {
        if (id !in ids && anchor != id) return this
        val next = copy(ids = ids - id, anchor = anchor?.takeIf { it != id })
        return if (next.ids.isEmpty()) next.copy(mode = false) else next
    }
}

/** 拖动开始前的选择快照；只在实际起拖时建立。 */
data class DragSelectionSnapshot(
    val ids: Set<String>,
    val mode: Boolean
)

/** 一次“取消拖动”的恢复结果：null 表示该字段绝不能写回。 */
data class DragSelectionRestore(
    val state: DragSelectionRestoreState = DragSelectionRestoreState(),
    val ids: Set<String>? = null,
    val mode: Boolean? = null
)

/**
 * 拖动选择的恢复状态机。
 *
 * - [begin] 只在没有快照时记录，二次拖动不会覆盖最初快照；
 * - [consume] 仅在有快照时返回 ids/mode，并总是清空状态；
 * - [discard] 用于成功归类：丢弃快照，之后失焦/隐藏不得复活旧选择或旧模式。
 */
data class DragSelectionRestoreState(
    val snapshot: DragSelectionSnapshot? = null
) {
    fun begin(ids: Set<String>, mode: Boolean): DragSelectionRestoreState =
        if (snapshot == null) copy(snapshot = DragSelectionSnapshot(ids, mode)) else this

    fun consume(): DragSelectionRestore = DragSelectionRestore(
        state = DragSelectionRestoreState(),
        ids = snapshot?.ids,
        mode = snapshot?.mode
    )

    fun discard(): DragSelectionRestoreState = DragSelectionRestoreState()
}
