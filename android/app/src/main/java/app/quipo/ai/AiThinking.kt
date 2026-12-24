package app.quipo.ai

/**
 * 思考耗时（内存态，不落盘）。
 *
 * 只记录「首次 reasoning → 回合结束」的真实经过时间，作为思考条秒数的上限参考；
 * 该时间包含工具执行与正文生成，不对外宣称是纯思考耗时。没有数据时 UI 不显示秒数。
 */
data class AiThinkingState(
    val startedAt: Long? = null,
    val secondsByEntry: Map<String, Int> = emptyMap()
) {
    /** 第一次 reasoning 时开始计时；后续 reasoning 不重置起点。 */
    fun start(now: Long): AiThinkingState =
        if (startedAt == null) copy(startedAt = now) else this

    /** 回合结束：算一次秒数并挂到最后一条助手条目；无论成功/取消/异常都清掉起点。 */
    fun finish(now: Long, assistantEntryId: String?): AiThinkingState {
        val seconds = secondsBetween(startedAt, now)
        val next = if (seconds != null && assistantEntryId != null) {
            secondsByEntry + (assistantEntryId to seconds)
        } else {
            secondsByEntry
        }
        return copy(startedAt = null, secondsByEntry = next)
    }

    /** 取消/异常收尾：只清起点，不产生秒数。 */
    fun cancel(): AiThinkingState = copy(startedAt = null)

    /** 新建/清空/删除会话时释放内存。 */
    fun clear(): AiThinkingState = AiThinkingState()

    /** 删除某个会话的条目时精确释放（条目 id 集合）。 */
    fun forget(entryIds: Collection<String>): AiThinkingState =
        copy(secondsByEntry = secondsByEntry - entryIds.toSet())

    fun secondsFor(entryId: String): Int? = secondsByEntry[entryId]
}

/** 经过秒数；无起点或不足 1 秒返回 null（不把短思考显示成 1 秒）。 */
fun secondsBetween(startedAt: Long?, now: Long): Int? {
    if (startedAt == null) return null
    val elapsed = now - startedAt
    if (elapsed < 1000L) return null
    return (elapsed / 1000).toInt()
}
