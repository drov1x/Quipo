package app.quipo.ai

import app.quipo.ai.model.AiEntityRef
import app.quipo.ai.model.AiPermission
import app.quipo.ai.model.AiSession
import app.quipo.ai.model.AiSessionSummary
import app.quipo.ai.model.AiSettings
import app.quipo.ai.model.ConnectionTestResult
import app.quipo.ai.provider.TokenUsage
import app.quipo.ai.tools.DeleteConfirmRequest
import app.quipo.ai.tools.DeleteDecision
import app.quipo.ai.tools.FinishDeleteResult
import app.quipo.ai.tools.TimetableStartConfirmRequest

/** 一个工具步骤在 UI 上的状态。 */
enum class AiToolStepStatus { RUNNING, WAITING_CONFIRM, OK, FAILED, CANCELLED }

/** 这些工具会阻塞在用户确认上：UI 显示「等待你确认…」而不是一直转圈。 */
val AI_CONFIRM_TOOL_NAMES = setOf(
    "delete_finish", "tasks_delete_finish", "timetable_start_new"
)

/** 工具刚开始时的状态：确认类工具进入等待确认。 */
fun toolStatusOnStart(name: String): AiToolStepStatus =
    if (name in AI_CONFIRM_TOOL_NAMES) AiToolStepStatus.WAITING_CONFIRM
    else AiToolStepStatus.RUNNING

/**
 * 工具结束时的状态。
 *
 * 确认类工具被拒绝/超时/取消时结果仍是 ok=true（零删除），不能显示成成功；
 * 这里只按既有 summary 语义映射，不改确认协议。
 */
fun toolStatusOnFinish(name: String, ok: Boolean, summary: String): AiToolStepStatus = when {
    !ok -> AiToolStepStatus.FAILED
    name in setOf("delete_finish", "tasks_delete_finish") &&
        summary.contains("未删除") && !summary.contains("已删除") -> AiToolStepStatus.CANCELLED
    name == "timetable_start_new" &&
        (summary.contains("未执行") || summary.contains("没有课程")) -> AiToolStepStatus.CANCELLED
    else -> AiToolStepStatus.OK
}

/** 用户在确认框里做出选择后，等待中的工具步骤立即反映：批准→执行中，拒绝/取消→已取消。 */
fun toolStatusAfterDecision(approved: Boolean): AiToolStepStatus =
    if (approved) AiToolStepStatus.RUNNING else AiToolStepStatus.CANCELLED

/** UI 展示用的工具步骤（由流式事件累积，不参与模型上下文）。 */
data class AiToolStep(
    val callId: String,
    val name: String,
    val label: String,
    val status: AiToolStepStatus = AiToolStepStatus.RUNNING,
    val summary: String? = null,
    val refs: List<AiEntityRef> = emptyList()
)

/** 流式输出中的文本/思考（每回合结束清空，最终内容在会话条目里）。 */
data class AiStreamingState(
    val text: String = "",
    val reasoning: String = "",
    val active: Boolean = false,
    val usage: TokenUsage? = null
)

/** 待用户确认的删除请求（UI 弹窗用）。 */
data class AiPendingDelete(
    val request: DeleteConfirmRequest,
    val expiresAt: Long
)

/** 待用户确认的「开始新课表（归档并清空）」请求（UI 弹窗用）。 */
data class AiPendingTimetableStart(
    val request: TimetableStartConfirmRequest,
    val expiresAt: Long
)

/** 回合结束时的错误/停止信息。 */
data class AiTurnError(
    val message: String,
    val retryable: Boolean = false,
    val stopped: Boolean = false
)

/**
 * AI 助手的完整可观察状态。
 *
 * UI 的 ViewModel 直接 `collectAsState` 这个对象即可渲染：
 * - 会话列表/当前会话（含 reasoning、tool_calls、工具结果、usage、错误、结束原因）；
 * - 流式文本与思考；
 * - 工具步骤（含跳转引用）；
 * - 待确认删除与最近一次删除结果；
 * - 设置/Key 掩码/连接测试/错误。
 */
data class AiUiState(
    val initialized: Boolean = false,
    val sessions: List<AiSessionSummary> = emptyList(),
    val currentSessionId: String? = null,
    val currentSession: AiSession? = null,
    val streaming: AiStreamingState = AiStreamingState(),
    val toolSteps: List<AiToolStep> = emptyList(),
    /**
     * 最近一次回合的思考秒数（assistant 条目 id → 秒）。
     *
     * 只在内存里：会话文件不记录思考耗时，重新打开会话后不再显示秒数，绝不编造。
     */
    val thinkingSeconds: Map<String, Int> = emptyMap(),
    val pendingDelete: AiPendingDelete? = null,
    val pendingTimetableStart: AiPendingTimetableStart? = null,
    val lastDeleteResult: FinishDeleteResult? = null,
    val busy: Boolean = false,
    val settings: AiSettings = AiSettings(),
    val hasApiKey: Boolean = false,
    val maskedApiKey: String = "",
    val connectionTest: ConnectionTestResult? = null,
    val testingConnection: Boolean = false,
    val lastError: AiTurnError? = null
) {
    val permission: AiPermission get() = settings.permission
    val canSend: Boolean get() = !busy && hasApiKey
}
