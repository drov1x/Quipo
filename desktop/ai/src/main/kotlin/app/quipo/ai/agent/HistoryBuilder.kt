package app.quipo.ai.agent

import app.quipo.ai.model.AiContentPart
import app.quipo.ai.model.AiEntry
import app.quipo.ai.model.AiImageRef
import app.quipo.ai.model.AiMessage
import app.quipo.ai.model.AiPermission
import app.quipo.ai.model.AiRole
import app.quipo.ai.model.AiSession
import app.quipo.ai.model.AiToolCall
import app.quipo.sync.Json

/**
 * 把持久化 entries 还原成 provider 消息。
 *
 * - 稳定 system 永远在最前；每个用户轮的动态时间 system 紧贴该 user 消息之前；
 * - 所有历史 assistant 的 reasoningContent 原样回放（带 tools 时 DeepSeek 强制要求）；
 * - 按完整用户轮裁剪，保留最近 [maxUserTurns] 轮，不拆散 tool_calls/tool 配对；
 * - 对损坏/缺失的 tool 结果补一条安全错误消息，避免整个请求 400。
 */
internal class HistoryBuilder(
    private val maxUserTurns: Int = 20,
    private val imageLoader: (AiImageRef) -> ByteArray?
) {

    fun build(session: AiSession, permission: AiPermission): List<AiMessage> {
        val messages = mutableListOf<AiMessage>()
        messages += AiMessage(
            role = AiRole.SYSTEM,
            content = listOf(AiContentPart.Text(SystemPrompt.stable(permission)))
        )
        var pendingCalls = mutableListOf<AiToolCall>()
        for (entry in trim(session.entries)) {
            when (entry) {
                is AiEntry.User -> {
                    flushPending(messages, pendingCalls)
                    pendingCalls = mutableListOf()
                    entry.timeContext?.takeIf { it.isNotBlank() }?.let {
                        messages += AiMessage(AiRole.SYSTEM, listOf(AiContentPart.Text(it)))
                    }
                    val parts = mutableListOf<AiContentPart>()
                    if (entry.text.isNotEmpty()) parts += AiContentPart.Text(entry.text)
                    entry.images.forEach { ref ->
                        val bytes = imageLoader(ref)
                        if (bytes != null) {
                            parts += AiContentPart.Image(ref.mediaType, bytes)
                        } else {
                            parts += AiContentPart.Text("[图片已删除]")
                        }
                    }
                    messages += AiMessage(AiRole.USER, parts)
                }

                is AiEntry.Assistant -> {
                    flushPending(messages, pendingCalls)
                    pendingCalls = entry.toolCalls.toMutableList()
                    messages += AiMessage(
                        role = AiRole.ASSISTANT,
                        content = listOf(AiContentPart.Text(entry.text)),
                        toolCalls = entry.toolCalls,
                        reasoningContent = entry.reasoning
                    )
                }

                is AiEntry.Tool -> {
                    pendingCalls.removeAll { it.id == entry.callId }
                    messages += AiMessage(
                        role = AiRole.TOOL,
                        content = listOf(AiContentPart.Text(entry.resultJson ?: errorContent(entry.errorCode))),
                        toolCallId = entry.callId,
                        toolName = entry.name
                    )
                }
            }
        }
        flushPending(messages, pendingCalls)
        return messages
    }

    private fun flushPending(messages: MutableList<AiMessage>, pending: List<AiToolCall>) {
        pending.forEach { call ->
            messages += AiMessage(
                role = AiRole.TOOL,
                content = listOf(
                    AiContentPart.Text(
                        Json.write(
                            mapOf(
                                "ok" to false,
                                "error" to mapOf(
                                    "code" to "MISSING_TOOL_RESULT",
                                    "message" to "工具结果缺失，请重新尝试。",
                                    "retryable" to true
                                )
                            )
                        )
                    )
                ),
                toolCallId = call.id,
                toolName = call.name
            )
        }
    }

    private fun errorContent(errorCode: String?): String = Json.write(
        mapOf(
            "ok" to false,
            "error" to mapOf(
                "code" to (errorCode ?: "TOOL_ERROR"),
                "message" to "工具执行失败。",
                "retryable" to false
            )
        )
    )

    /** 从最近的用户轮开始保留；丢弃点一定落在 user 条目上，避免拆散工具链。 */
    internal fun trim(entries: List<AiEntry>): List<AiEntry> {
        val userIndices = entries.indices.filter { entries[it] is AiEntry.User }
        if (userIndices.size <= maxUserTurns) return entries
        val start = userIndices[userIndices.size - maxUserTurns]
        return entries.drop(start)
    }
}
