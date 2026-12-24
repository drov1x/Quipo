package app.quipo.ai.provider

import app.quipo.ai.model.AiToolCall
import app.quipo.sync.Json
import java.util.TreeMap

/**
 * OpenAI 兼容的 SSE 流解析器（纯逻辑，逐行读取函数可注入，便于离线单测）。
 *
 * 解析约定与 DeepSeek 文档一致：
 * - 忽略空行、`:` 注释（keep-alive）与非 `data:` 行；
 * - `data: [DONE]` 表示流正常结束；
 * - 每个 data JSON chunk 里读取 `usage`、`choices[*].finish_reason`、`delta.content`、
 *   `delta.reasoning_content` 与 `delta.tool_calls`（按 index 聚合分片）；
 * - 未见到 `[DONE]` 且没有任何 finish_reason → 视为连接中断；
 * - 取消优先：取消后抛「已停止生成」，而不是继续读或报网络错误。
 */
class AiSseParser(
    private val cancel: CancelFlag = CancelFlag(),
    private val onDelta: (ChatDelta) -> Unit = {}
) {

    /**
     * 消费整个流并返回聚合结果。
     *
     * [readLine] 返回 null 表示流结束；它抛出的 IO 异常由调用方（provider）映射。
     */
    fun parse(readLine: () -> String?): ChatResult {
        val content = StringBuilder()
        val reasoning = StringBuilder()
        val toolCalls = TreeMap<Int, ToolCallAccumulator>()
        var rawFinish: String? = null
        var usage: TokenUsage? = null
        var sawDone = false

        while (true) {
            if (cancel.isCancelled) throw cancelledProviderException()
            val line = readLine() ?: break
            if (line.isBlank() || line.startsWith(":")) continue
            if (!line.startsWith("data:")) continue
            val payload = line.substringAfter("data:").trim()
            if (payload.isEmpty()) continue
            if (payload == "[DONE]") {
                sawDone = true
                break
            }
            val chunk = runCatching { Json.parse(payload) as? Map<*, *> }.getOrNull() ?: continue
            (chunk["usage"] as? Map<*, *>)?.let { usage = parseUsage(it) }
            val choices = (chunk["choices"] as? List<*>).orEmpty()
            for (choiceAny in choices) {
                val choice = choiceAny as? Map<*, *> ?: continue
                val finish = choice["finish_reason"] as? String
                if (!finish.isNullOrBlank()) rawFinish = finish
                val delta = choice["delta"] as? Map<*, *> ?: continue
                (delta["reasoning_content"] as? String)?.takeIf { it.isNotEmpty() }?.let {
                    reasoning.append(it)
                    onDelta(ChatDelta.ReasoningDelta(it))
                }
                (delta["content"] as? String)?.takeIf { it.isNotEmpty() }?.let {
                    content.append(it)
                    onDelta(ChatDelta.TextDelta(it))
                }
                val calls = (delta["tool_calls"] as? List<*>).orEmpty()
                for (callAny in calls) {
                    val call = callAny as? Map<*, *> ?: continue
                    val index = (call["index"] as? Number)?.toInt() ?: toolCalls.size
                    val acc = toolCalls.getOrPut(index) { ToolCallAccumulator() }
                    val id = call["id"] as? String
                    val function = call["function"] as? Map<*, *>
                    val name = function?.get("name") as? String
                    val arguments = function?.get("arguments") as? String
                    if (!id.isNullOrBlank()) acc.id = id
                    if (!name.isNullOrBlank()) acc.name = name
                    if (!arguments.isNullOrEmpty()) acc.arguments.append(arguments)
                    onDelta(
                        ChatDelta.ToolCallDelta(
                            index = index,
                            callId = id,
                            name = name,
                            argumentsDelta = arguments
                        )
                    )
                }
            }
        }

        if (cancel.isCancelled) throw cancelledProviderException()
        if (!sawDone && rawFinish == null) throw streamIncompleteProviderException()

        val calls = toolCalls.map { (index, acc) ->
            AiToolCall(
                id = acc.id?.takeIf { it.isNotBlank() } ?: "call_$index",
                name = acc.name.orEmpty(),
                argumentsJson = acc.arguments.toString().ifBlank { "{}" }
            )
        }.filter { it.name.isNotBlank() }

        return ChatResult(
            content = content.toString(),
            reasoningContent = reasoning.toString().takeIf { it.isNotEmpty() },
            toolCalls = calls,
            finishReason = mapFinishReason(rawFinish, calls.isNotEmpty()),
            rawFinishReason = rawFinish,
            usage = usage
        )
    }

    private class ToolCallAccumulator {
        var id: String? = null
        var name: String? = null
        val arguments = StringBuilder()
    }

    companion object {
        fun parseUsage(map: Map<*, *>): TokenUsage = TokenUsage(
            promptTokens = intValue(map["prompt_tokens"]),
            completionTokens = intValue(map["completion_tokens"]),
            totalTokens = intValue(map["total_tokens"]),
            cacheHitTokens = intValue(map["prompt_cache_hit_tokens"]),
            cacheMissTokens = intValue(map["prompt_cache_miss_tokens"])
        )

        private fun intValue(value: Any?): Int = (value as? Number)?.toInt() ?: 0

        /** finish_reason 原始字符串 → 枚举；未知值归入 [AiFinishReason.OTHER]。 */
        fun mapFinishReason(raw: String?, hasToolCalls: Boolean): AiFinishReason = when (raw) {
            "stop" -> AiFinishReason.STOP
            "length" -> AiFinishReason.LENGTH
            "tool_calls" -> AiFinishReason.TOOL_CALLS
            "content_filter" -> AiFinishReason.CONTENT_FILTER
            "insufficient_system_resource" -> AiFinishReason.INSUFFICIENT_SYSTEM_RESOURCE
            "aborted" -> AiFinishReason.ABORTED
            "cancelled", "canceled" -> AiFinishReason.CANCELLED
            "error" -> AiFinishReason.ERROR
            null -> if (hasToolCalls) AiFinishReason.TOOL_CALLS else AiFinishReason.STOP
            else -> AiFinishReason.OTHER
        }
    }
}

/** 用户点了「停止」；不可重试。 */
internal fun cancelledProviderException(): ProviderException = ProviderException(
    errorCode = "cancelled",
    retryable = false,
    userMessage = "已停止生成"
)

/** 流在 [DONE]/finish_reason 之前结束；可重试。 */
internal fun streamIncompleteProviderException(): ProviderException = ProviderException(
    errorCode = "stream_incomplete",
    retryable = true,
    userMessage = "连接中断，回答可能不完整，请重试"
)
