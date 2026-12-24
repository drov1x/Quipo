package app.quipo.ai.model

import app.quipo.ai.provider.TokenUsage

/** 内置 AI 助手本次对话可使用的工具权限。 */
enum class AiPermission(val wireValue: String) {
    READ_ONLY("read_only"),
    READ_WRITE("read_write")
}

/** 可持久化的 AI 偏好设置；不包含 API Key。 */
data class AiSettings(
    val permission: AiPermission = AiPermission.READ_WRITE,
    val defaultThinkingEnabled: Boolean = true,
    val providerId: String = "deepseek",
    val modelId: String = "deepseek-flash"
)

/** 当前固定模型对外声明的能力，UI 据此决定图片/思考/工具入口。 */
data class ModelCapabilities(
    val supportsTools: Boolean = true,
    val supportsVision: Boolean = true,
    val supportsReasoning: Boolean = true,
    val contextWindow: Int = 1_000_000,
    val maxOutputTokens: Int = 384_000
)

/** V1 唯一服务商（DeepSeek）的静态描述；模型与 Base URL 均不可由 UI 修改。 */
data class AiProviderPreset(
    val id: String = "deepseek",
    val displayName: String = "DeepSeek",
    val protocol: String = "openai-chat",
    val baseUrl: String = "https://api.deepseek.com",
    val modelId: String = "deepseek-flash",
    val modelDisplayName: String = "DeepSeek Flash",
    val capabilities: ModelCapabilities = ModelCapabilities(),
    val docsUrl: String = "https://api-docs.deepseek.com/"
)

/** 「测试连接」结果；[balanceText] 只包含可展示的余额摘要。 */
data class ConnectionTestResult(
    val ok: Boolean,
    val message: String,
    val balanceText: String? = null,
    val modelAvailable: Boolean = true
)

/** 发给模型的工具声明（来自 MCP 工具目录，不重复维护）。 */
data class AiToolSpec(
    val name: String,
    val description: String,
    val inputSchema: Map<String, Any?>
)

/** 模型返回的一次工具调用；[argumentsJson] 是模型生成的原始 JSON 字符串。 */
data class AiToolCall(
    val id: String,
    val name: String,
    val argumentsJson: String
)

enum class AiRole { SYSTEM, USER, ASSISTANT, TOOL }

/** 与具体服务商协议无关的消息内容块。 */
sealed interface AiContentPart {
    data class Text(val text: String) : AiContentPart

    data class Image(
        val mediaType: String,
        val bytes: ByteArray,
        val detail: String = "original"
    ) : AiContentPart
}

/** 构造 provider 请求用的标准消息。 */
data class AiMessage(
    val role: AiRole,
    val content: List<AiContentPart> = emptyList(),
    val toolCalls: List<AiToolCall> = emptyList(),
    val toolCallId: String? = null,
    val toolName: String? = null,
    val reasoningContent: String? = null
)

/** UI 选中、尚未落盘的图片。 */
data class PendingImage(
    val mediaType: String,
    val bytes: ByteArray,
    val detail: String = "original",
    val width: Int = 0,
    val height: Int = 0
)

/** 会话里对已落盘图片的引用。 */
data class AiImageRef(
    val id: String,
    val mediaType: String,
    val width: Int = 0,
    val height: Int = 0
)

/** 工具结果中可跳转的实体引用。 */
data class AiEntityRef(
    val type: String,
    val id: String,
    val title: String,
    val listId: String? = null,
    val listName: String? = null
)

data class AiSession(
    val id: String,
    val title: String,
    val createdAt: Long,
    val updatedAt: Long,
    val entries: List<AiEntry>
)

data class AiSessionSummary(
    val id: String,
    val title: String,
    val createdAt: Long,
    val updatedAt: Long,
    val preview: String
)

/** 会话中的一条持久化记录：用户消息、模型回复或工具结果。 */
sealed interface AiEntry {
    val id: String
    val at: Long

    data class User(
        override val id: String,
        override val at: Long,
        val text: String,
        val images: List<AiImageRef>,
        val timeContext: String? = null
    ) : AiEntry

    data class Assistant(
        override val id: String,
        override val at: Long,
        val text: String,
        val reasoning: String? = null,
        val toolCalls: List<AiToolCall> = emptyList(),
        val finishReason: String? = null,
        val usage: TokenUsage? = null,
        val error: String? = null,
        val stopped: Boolean = false
    ) : AiEntry

    data class Tool(
        override val id: String,
        override val at: Long,
        val callId: String,
        val name: String,
        val argumentsJson: String,
        val resultJson: String? = null,
        val ok: Boolean = true,
        val errorCode: String? = null,
        val label: String? = null,
        val summary: String? = null,
        val refs: List<AiEntityRef> = emptyList()
    ) : AiEntry
}

/** Agent 在后台线程推给 UI 的流式事件。 */
sealed interface AiTurnEvent {
    data class SessionOpened(val session: AiSession) : AiTurnEvent
    data class ReasoningDelta(val text: String) : AiTurnEvent
    data class TextDelta(val text: String) : AiTurnEvent
    data class ToolStarted(val callId: String, val name: String, val label: String) : AiTurnEvent
    data class ToolFinished(
        val callId: String,
        val name: String,
        val ok: Boolean,
        val label: String,
        val summary: String,
        val refs: List<AiEntityRef> = emptyList(),
        /** 工具返回给模型的 JSON；只用于 UI 详情展示，不会再次发给模型。 */
        val resultJson: String? = null
    ) : AiTurnEvent

    data class TurnFinished(
        val session: AiSession,
        val stopped: Boolean = false,
        val error: String? = null,
        val retryable: Boolean = false
    ) : AiTurnEvent
}

fun interface AiTurnListener {
    fun onEvent(event: AiTurnEvent)
}

/** 一次在途回合的句柄；[cancel] 幂等，可从任意线程调用。 */
class AiTurnHandle internal constructor(
    private val onCancel: () -> Unit
) {
    fun cancel() {
        onCancel()
    }
}
