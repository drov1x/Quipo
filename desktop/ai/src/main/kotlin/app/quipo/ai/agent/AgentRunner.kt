package app.quipo.ai.agent

import app.quipo.ai.model.AiEntry
import app.quipo.ai.model.AiImageRef
import app.quipo.ai.model.AiPermission
import app.quipo.ai.model.AiSession
import app.quipo.ai.model.AiToolCall
import app.quipo.ai.model.AiTurnEvent
import app.quipo.ai.model.AiTurnListener
import app.quipo.ai.provider.AiFinishReason
import app.quipo.ai.provider.AiProvider
import app.quipo.ai.provider.CancelFlag
import app.quipo.ai.provider.ChatDelta
import app.quipo.ai.provider.ChatRequest
import app.quipo.ai.provider.ChatResult
import app.quipo.ai.provider.ProviderException
import app.quipo.ai.store.AiSessionStore
import app.quipo.ai.tool.AiToolExecutor
import app.quipo.ai.tool.AiToolResult
import app.quipo.sync.Json
import java.time.ZoneId
import java.util.UUID

/** 单轮 Agent 循环的默认上限，同时用于系统提示中的额度说明。 */
internal object AgentLimits {
    const val MAX_ROUNDS = 120
    const val MAX_TOOL_CALLS = 60
}

/**
 * 单轮 Agent 循环：模型请求 → 工具执行 → 结果回填 → 再请求。
 *
 * 上限：最多 [maxRounds] 次模型往返、[maxToolCalls] 次工具调用。所有写入立即落盘，
 * 因此取消/失败/重试都不会回滚已经完成的工具操作；[run] 的 `retry=true` 只从已有
 * entries 继续请求模型，不重放任何工具。
 */
internal class AgentRunner(
    private val provider: AiProvider,
    private val toolExecutor: AiToolExecutor,
    private val sessionStore: AiSessionStore,
    private val imageLoader: (AiImageRef) -> ByteArray?,
    private val nowProvider: () -> Long,
    private val zoneProvider: () -> ZoneId,
    private val maxRounds: Int = AgentLimits.MAX_ROUNDS,
    private val maxToolCalls: Int = AgentLimits.MAX_TOOL_CALLS,
    private val maxUserTurns: Int = 20
) {

    fun run(
        sessionId: String,
        apiKey: String,
        permission: AiPermission,
        thinkingEnabled: Boolean,
        cancel: CancelFlag,
        listener: AiTurnListener,
        retry: Boolean = false
    ) {
        var session = sessionStore.load(sessionId)
        if (session == null) {
            return
        }
        emit(listener, AiTurnEvent.SessionOpened(session))
        if (retry) {
            val last = session.entries.lastOrNull()
            if (last == null) {
                finish(listener, session, error = "没有可重试的内容")
                return
            }
            if (last is AiEntry.Assistant && last.toolCalls.isEmpty() && last.error == null && !last.stopped) {
                finish(listener, session, error = "上一条回复已完成，无需重试")
                return
            }
        }

        var rounds = 0
        var toolCallsUsed = 0
        var lastFailureKey: String? = null
        var lastFailureCount = 0

        while (true) {
            if (cancel.isCancelled) {
                finish(listener, current(sessionId), stopped = true)
                return
            }
            if (rounds >= maxRounds) {
                finish(
                    listener,
                    current(sessionId),
                    error = "这轮操作较多，已暂停；可以点重试继续，或换个更具体的说法。",
                    retryable = true
                )
                return
            }
            rounds++
            session = current(sessionId)
            val messages = HistoryBuilder(maxUserTurns, imageLoader).build(session, permission)
            val tools = toolExecutor.tools(permission)
            val text = StringBuilder()
            val reasoning = StringBuilder()

            val result: ChatResult = try {
                provider.stream(
                    request = ChatRequest(
                        model = provider.preset.modelId,
                        messages = messages,
                        tools = tools,
                        thinkingEnabled = thinkingEnabled,
                        reasoningEffort = "high"
                    ),
                    apiKey = apiKey,
                    cancel = cancel
                ) { delta ->
                    when (delta) {
                        is ChatDelta.TextDelta -> {
                            text.append(delta.text)
                            emit(listener, AiTurnEvent.TextDelta(delta.text))
                        }

                        is ChatDelta.ReasoningDelta -> {
                            reasoning.append(delta.text)
                            emit(listener, AiTurnEvent.ReasoningDelta(delta.text))
                        }

                        is ChatDelta.ToolCallDelta -> Unit
                    }
                }
            } catch (e: ProviderException) {
                val stopped = e.errorCode == "cancelled"
                val entry = AiEntry.Assistant(
                    id = newId(),
                    at = nowProvider(),
                    text = text.toString(),
                    reasoning = reasoning.toString().takeIf { it.isNotEmpty() },
                    finishReason = if (stopped) "cancelled" else "error",
                    error = if (stopped) null else e.userMessage,
                    stopped = stopped
                )
                append(sessionId, entry)
                finish(
                    listener,
                    current(sessionId),
                    stopped = stopped,
                    error = if (stopped) null else e.userMessage,
                    retryable = e.retryable
                )
                return
            } catch (e: Exception) {
                val entry = AiEntry.Assistant(
                    id = newId(),
                    at = nowProvider(),
                    text = text.toString(),
                    reasoning = reasoning.toString().takeIf { it.isNotEmpty() },
                    finishReason = "error",
                    error = "AI 请求失败，请稍后重试",
                    stopped = false
                )
                append(sessionId, entry)
                finish(listener, current(sessionId), error = "AI 请求失败，请稍后重试")
                return
            }

            val assistant = AiEntry.Assistant(
                id = newId(),
                at = nowProvider(),
                text = result.content.ifEmpty { text.toString() },
                reasoning = result.reasoningContent ?: reasoning.toString().takeIf { it.isNotEmpty() },
                toolCalls = result.toolCalls,
                finishReason = result.rawFinishReason ?: result.finishReason.name.lowercase(),
                usage = result.usage
            )
            append(sessionId, assistant)

            if (result.toolCalls.isEmpty()) {
                when (result.finishReason) {
                    AiFinishReason.LENGTH -> finish(
                        listener, current(sessionId),
                        error = "回答较长已截断，可以重试或继续。", retryable = true
                    )

                    AiFinishReason.CONTENT_FILTER -> finish(
                        listener, current(sessionId),
                        error = "内容被安全策略拦截。", retryable = false
                    )

                    AiFinishReason.INSUFFICIENT_SYSTEM_RESOURCE -> finish(
                        listener, current(sessionId),
                        error = "DeepSeek 服务资源不足，请稍后重试。", retryable = true
                    )

                    AiFinishReason.ABORTED -> finish(
                        listener, current(sessionId),
                        error = "请求被中止，请重试。", retryable = true
                    )

                    AiFinishReason.CANCELLED -> finish(listener, current(sessionId), stopped = true)
                    AiFinishReason.ERROR -> finish(
                        listener, current(sessionId),
                        error = "DeepSeek 返回错误，请重试。", retryable = true
                    )

                    AiFinishReason.TOOL_CALLS -> finish(
                        listener, current(sessionId),
                        error = "模型返回了不完整的工具调用，请重试。", retryable = true
                    )

                    else -> finish(listener, current(sessionId))
                }
                return
            }

            val calls = result.toolCalls
            if (toolCallsUsed + calls.size > maxToolCalls) {
                calls.forEach { call ->
                    appendSyntheticTool(sessionId, call, "LIMIT_REACHED", "本轮工具调用过多，未执行", listener)
                }
                finish(
                    listener,
                    current(sessionId),
                    error = "本轮工具调用过多，已暂停；可以点重试继续。",
                    retryable = true
                )
                return
            }

            var stopAfterBatch = false
            for ((index, call) in calls.withIndex()) {
                if (cancel.isCancelled) {
                    for (remaining in calls.drop(index)) {
                        appendSyntheticTool(sessionId, remaining, "CANCELLED", "已取消", listener)
                    }
                    finish(listener, current(sessionId), stopped = true)
                    return
                }
                val label = ToolPresentation.label(call.name, call.argumentsJson)
                emit(listener, AiTurnEvent.ToolStarted(call.id, call.name, label))
                val toolResult = executeSafely(call, permission)
                toolCallsUsed++
                val summary = ToolPresentation.summary(call.name, toolResult)
                val refs = ToolPresentation.refs(call.name, toolResult)
                append(
                    sessionId,
                    AiEntry.Tool(
                        id = newId(),
                        at = nowProvider(),
                        callId = call.id,
                        name = call.name,
                        argumentsJson = call.argumentsJson,
                        resultJson = toolResult.contentForModel,
                        ok = toolResult.ok,
                        errorCode = toolResult.errorCode,
                        label = label,
                        summary = summary,
                        refs = refs
                    )
                )
                emit(
                    listener,
                    AiTurnEvent.ToolFinished(
                        callId = call.id,
                        name = call.name,
                        ok = toolResult.ok,
                        label = label,
                        summary = summary,
                        refs = refs,
                        resultJson = toolResult.contentForModel
                    )
                )

                if (!toolResult.ok) {
                    val key = "${call.name}\u0000${call.argumentsJson}"
                    if (key == lastFailureKey) {
                        lastFailureCount++
                    } else {
                        lastFailureKey = key
                        lastFailureCount = 1
                    }
                    if (lastFailureCount >= 2) {
                        for (remaining in calls.drop(index + 1)) {
                            appendSyntheticTool(
                                sessionId, remaining, "REPEATED_FAILURE", "相同调用连续失败，未执行", listener
                            )
                        }
                        stopAfterBatch = true
                    }
                } else {
                    lastFailureKey = null
                    lastFailureCount = 0
                }
            }
            if (stopAfterBatch) {
                finish(
                    listener,
                    current(sessionId),
                    error = "同一工具连续失败，已暂停；请调整说法或稍后重试。",
                    retryable = false
                )
                return
            }
        }
    }

    private fun executeSafely(call: AiToolCall, permission: AiPermission): AiToolResult = try {
        toolExecutor.execute(call, permission, requestId = "ai-${UUID.randomUUID()}")
    } catch (e: Exception) {
        AiToolResult(
            ok = false,
            contentForModel = errorJson("TOOL_INTERNAL", "工具执行失败，请稍后重试", false),
            errorCode = "TOOL_INTERNAL",
            errorMessage = "工具执行失败，请稍后重试",
            retryable = false
        )
    }

    private fun appendSyntheticTool(
        sessionId: String,
        call: AiToolCall,
        code: String,
        message: String,
        listener: AiTurnListener
    ) {
        val label = ToolPresentation.label(call.name, call.argumentsJson)
        emit(listener, AiTurnEvent.ToolStarted(call.id, call.name, label))
        val summary = "未执行：$message"
        append(
            sessionId,
            AiEntry.Tool(
                id = newId(),
                at = nowProvider(),
                callId = call.id,
                name = call.name,
                argumentsJson = call.argumentsJson,
                resultJson = errorJson(code, message, false),
                ok = false,
                errorCode = code,
                label = label,
                summary = summary
            )
        )
        emit(
            listener,
            AiTurnEvent.ToolFinished(
                callId = call.id,
                name = call.name,
                ok = false,
                label = label,
                summary = summary,
                resultJson = errorJson(code, message, false)
            )
        )
    }

    private fun errorJson(code: String, message: String, retryable: Boolean): String = Json.write(
        mapOf(
            "ok" to false,
            "error" to mapOf("code" to code, "message" to message, "retryable" to retryable)
        )
    )

    private fun append(sessionId: String, entry: AiEntry): AiSession {
        val session = current(sessionId)
        val updated = session.copy(entries = session.entries + entry, updatedAt = nowProvider())
        sessionStore.save(updated)
        return updated
    }

    private fun current(sessionId: String): AiSession =
        sessionStore.load(sessionId) ?: error("会话不存在")

    private fun finish(
        listener: AiTurnListener,
        session: AiSession,
        stopped: Boolean = false,
        error: String? = null,
        retryable: Boolean = false
    ) {
        emit(listener, AiTurnEvent.TurnFinished(session, stopped = stopped, error = error, retryable = retryable))
    }

    private fun emit(listener: AiTurnListener, event: AiTurnEvent) {
        runCatching { listener.onEvent(event) }
    }

    private fun newId(): String = UUID.randomUUID().toString()
}
