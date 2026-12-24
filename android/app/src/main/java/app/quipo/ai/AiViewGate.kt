package app.quipo.ai

/**
 * 视图代际/归属：点「+」新建对话或删除/清空会话后，旧回合的事件不得再改当前视图。
 *
 * 这些是纯函数，运行时（[AiRuntime]）直接调用，单测见 `AiViewGateTest`。
 */

/** 点「+」进入新对话视图：代际 +1。旧回合仍写入它自己的会话，只是不能再改视图。 */
fun newChatGeneration(current: Int): Int = current + 1

/**
 * 旧回合事件是否允许改当前视图。
 *
 * - 代际必须相同（点 + 之后的旧回合不匹配）；
 * - 当前必须正显示某个会话，且事件属于该会话。
 *
 * 「当前没有会话」不再放行：点 + 后、删除/清空正在显示的会话后（含删掉最后一个），
 * 旧回合的 delta/收尾都不能落进这个空视图。发送首条消息时运行时会先建会话并把
 * currentSessionId 写回视图，之后的事件才被接受。
 */
fun acceptsTurnEvent(
    turnGeneration: Int,
    currentGeneration: Int,
    currentSessionId: String?,
    eventSessionId: String
): Boolean = turnGeneration == currentGeneration &&
    currentSessionId != null &&
    currentSessionId == eventSessionId

/** 发送目标：当前视图没有会话时返回 null（由运行时新建），否则追加到该会话。 */
fun sendTargetSessionId(currentSessionId: String?): String? = currentSessionId

/** 列表刷新后的选中会话：显式选择仍存在就保留，否则回退到第一条（没有则空）。 */
fun resolveSessionSelection(selectId: String?, availableIds: List<String>): String? =
    selectId?.takeIf { candidate -> candidate in availableIds } ?: availableIds.firstOrNull()

/**
 * 删除一个会话后应选中的会话。
 *
 * 删的不是当前会话时不动当前视图；删的是当前会话时回退到剩余第一条（没有则空）。
 */
fun selectionAfterSessionDelete(
    deletedId: String,
    currentSessionId: String?,
    remainingIds: List<String>
): String? = if (currentSessionId == deletedId) {
    resolveSessionSelection(null, remainingIds)
} else {
    resolveSessionSelection(currentSessionId, remainingIds)
}

/**
 * 回合结束后的异步列表刷新是否还应把视图选回该回合的会话。
 *
 * 刷新协程真正执行时可能已经点了「+」、删除/清空或切到别的会话：此时只刷新列表，
 * 不能把用户已经离开的旧会话重新选回来。
 */
fun keepsTurnSessionAfterRefresh(
    turnGeneration: Int,
    currentGeneration: Int,
    currentSessionId: String?,
    turnSessionId: String
): Boolean = turnGeneration == currentGeneration && currentSessionId == turnSessionId
