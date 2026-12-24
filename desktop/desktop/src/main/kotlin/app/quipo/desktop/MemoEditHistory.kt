package app.quipo.desktop

/**
 * 备忘编辑器的项目级整篇撤销/重做（纯逻辑，便于单测）。
 *
 * - 最多保留 [max] 个快照（默认 60），超出丢最旧；
 * - [record] 时若 [coalesce] 为 true 且距上次记录不超过 [mergeWindowMillis]（默认 1.2s），
 *   视为同一段连续输入，不新增快照；
 * - 新的编辑会清空重做栈；
 * - 只在内存里，不持久化草稿、不自动保存。
 */
class MemoEditHistory<T>(
    private val max: Int = 60,
    private val mergeWindowMillis: Long = 1200L
) {
    private val undoStack = ArrayDeque<List<T>>()
    private val redoStack = ArrayDeque<List<T>>()
    private var lastRecordedAt = 0L

    val canUndo: Boolean get() = undoStack.isNotEmpty()
    val canRedo: Boolean get() = redoStack.isNotEmpty()
    val undoSize: Int get() = undoStack.size
    val redoSize: Int get() = redoStack.size

    /** 记录编辑前的状态；[coalesce] = 结构未变（纯输入），可与上一段合并。 */
    fun record(previous: List<T>, coalesce: Boolean, now: Long) {
        if (!coalesce || now - lastRecordedAt > mergeWindowMillis) {
            undoStack.addLast(previous)
            while (undoStack.size > max) undoStack.removeFirst()
            redoStack.clear()
        }
        lastRecordedAt = now
    }

    /** 撤销：返回上一状态，并把当前状态压入重做栈；没有可撤销时返回 null。 */
    fun undo(current: List<T>): List<T>? {
        val previous = undoStack.removeLastOrNull() ?: return null
        redoStack.addLast(current)
        lastRecordedAt = 0L
        return previous
    }

    /** 重做：返回下一状态，并把当前状态压回撤销栈；没有可重做时返回 null。 */
    fun redo(current: List<T>): List<T>? {
        val next = redoStack.removeLastOrNull() ?: return null
        undoStack.addLast(current)
        lastRecordedAt = 0L
        return next
    }

    fun clear() {
        undoStack.clear()
        redoStack.clear()
        lastRecordedAt = 0L
    }
}
