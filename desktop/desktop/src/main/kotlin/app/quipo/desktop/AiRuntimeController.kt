package app.quipo.desktop

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import app.quipo.ai.AiRuntime
import app.quipo.ai.model.AiEntry
import app.quipo.ai.model.AiImageRef
import app.quipo.ai.model.AiPermission
import app.quipo.ai.model.AiSession
import app.quipo.ai.model.AiSettings
import app.quipo.ai.model.AiTurnEvent
import app.quipo.ai.model.AiTurnListener
import app.quipo.ai.model.PendingImage
import app.quipo.ai.provider.AiImagePreparer
import app.quipo.ai.provider.TokenUsage
import java.io.File
import javax.swing.SwingUtilities

/**
 * 把 [AiRuntime] 的状态映射成 AI 页的 Compose 状态。
 *
 * 线程模型：
 * - 构造与所有公开方法都在 UI（EDT/AWT）线程调用；
 * - [AiTurnListener] 的回调来自 :ai 的后台回合线程，统一经 [post] 切回 UI 线程再写状态；
 * - 同一时间只展示一个会话的流式内容：切换会话会递增 `turnToken`，旧回合的增量被忽略，
 *   但它的 [AiTurnEvent.TurnFinished] 仍会刷新左侧会话列表。
 */
class AiRuntimeController(
    private val runtime: AiRuntime,
    private val post: (() -> Unit) -> Unit = { SwingUtilities.invokeLater(it) },
    /** 切到只读时通知 Main 取消待确认删除、清空删除队列。 */
    private val onReadOnly: () -> Unit = {},
    /** 切回读写时通知 Main 解除删除确认控制器的取消状态。 */
    private val onReadWrite: () -> Unit = {}
) : AiUiController {

    private val imagePreparer = AiImagePreparer()

    // ---------------- Compose 状态 ----------------
    private var hasKey by mutableStateOf(runtime.hasApiKey())
    private var maskedKey by mutableStateOf(runtime.maskedApiKey().takeIf { it.isNotBlank() })
    private var settingsState by mutableStateOf(runtime.settings().toUi())
    private var sessionsState by mutableStateOf<List<AiSessionUi>>(emptyList())
    private var currentId by mutableStateOf<String?>(null)
    private var messagesState by mutableStateOf<List<AiChatMessageUi>>(emptyList())
    private var streamingState by mutableStateOf(false)
    private var awaitingDelete by mutableStateOf(false)
    private var connectionTestState by mutableStateOf<AiConnectionTestUi?>(null)
    private var testingState by mutableStateOf(false)
    private var pendingImagesState by mutableStateOf<List<AiPendingImageUi>>(emptyList())
    private var imageErrorState by mutableStateOf<String?>(null)
    private var dragHoverState by mutableStateOf(false)
    private var usageState by mutableStateOf(AiUsageUi())
    private var toolCallsState by mutableStateOf(0)
    private var writesState by mutableStateOf(0)
    private var composerThinking by mutableStateOf(runtime.settings().defaultThinkingEnabled)

    // ---------------- 非 Compose 的回合内部状态 ----------------
    private var turnToken = 0
    private var reasoningStartedAt: Long? = null
    private val pendingPrepared = mutableListOf<PendingImage>()
    private val pendingTempFiles = mutableListOf<File>()

    init {
        refreshSessions()
    }

    // ---------------- AiUiController: 状态 ----------------
    override val hasApiKey: Boolean get() = hasKey
    override val maskedApiKey: String? get() = maskedKey
    override val settings: AiSettingsUi get() = settingsState
    override val sessions: List<AiSessionUi> get() = sessionsState
    override val currentSessionId: String? get() = currentId
    override val messages: List<AiChatMessageUi> get() = messagesState
    override val streaming: Boolean get() = streamingState
    override val awaitingDeleteConfirm: Boolean get() = awaitingDelete
    override val connectionTest: AiConnectionTestUi? get() = connectionTestState
    override val testingConnection: Boolean get() = testingState
    override val pendingImages: List<AiPendingImageUi> get() = pendingImagesState
    override val imageError: String? get() = imageErrorState
    override val dragHover: Boolean get() = dragHoverState
    override val usage: AiUsageUi get() = usageState
    override val toolCallCount: Int get() = toolCallsState
    override val writeCount: Int get() = writesState

    // ---------------- 会话 ----------------
    override fun newChat() {
        turnToken++
        currentId = null
        messagesState = emptyList()
        streamingState = false
        awaitingDelete = false
        usageState = AiUsageUi()
        toolCallsState = 0
        writesState = 0
        reasoningStartedAt = null
    }

    override fun openSession(id: String) {
        if (id == currentId) return
        turnToken++
        currentId = id
        streamingState = false
        awaitingDelete = false
        val session = runtime.loadSession(id)
        messagesState = session?.let { buildMessages(it) } ?: emptyList()
        usageState = usageOf(session)
        val (calls, writes) = countsOf(session)
        toolCallsState = calls
        writesState = writes
        reasoningStartedAt = null
    }

    override fun deleteSession(id: String) {
        runtime.deleteSession(id)
        if (id == currentId) newChat()
        refreshSessions()
    }

    override fun clearSessions() {
        runtime.clearSessions()
        newChat()
        refreshSessions()
    }

    // ---------------- 发送 / 停止 / 重试 ----------------
    override fun send(text: String) {
        val images = pendingPrepared.toList()
        if (text.isBlank() && images.isEmpty()) return
        if (streamingState) return
        val token = ++turnToken
        reasoningStartedAt = null
        val localUser = AiChatMessageUi(
            key = "local-user-$token",
            role = AiRole.USER,
            text = text,
            images = pendingImagesState.map { AiChatImageUi(it.path) }
        )
        val placeholder = AiChatMessageUi(
            key = turnKey(token),
            role = AiRole.ASSISTANT,
            streaming = true
        )
        messagesState = messagesState + localUser + placeholder
        streamingState = true
        try {
            runtime.sendMessage(
                sessionId = currentId,
                userText = text,
                images = images,
                permission = settingsState.permission.toAi(),
                thinkingEnabled = composerThinking,
                listener = listener(token)
            )
            clearPendingImages()
        } catch (e: Exception) {
            streamingState = false
            updatePlaceholder(token) {
                it.copy(streaming = false, error = e.message ?: "发送失败", retryable = false)
            }
        }
    }

    override fun stop() {
        currentId?.let { runtime.cancel(it) }
    }

    override fun retry() {
        val id = currentId ?: return
        if (streamingState) return
        val token = ++turnToken
        reasoningStartedAt = null
        messagesState = messagesState + AiChatMessageUi(
            key = turnKey(token),
            role = AiRole.ASSISTANT,
            streaming = true
        )
        streamingState = true
        try {
            runtime.retry(
                sessionId = id,
                permission = settingsState.permission.toAi(),
                thinkingEnabled = composerThinking,
                listener = listener(token)
            )
        } catch (e: Exception) {
            streamingState = false
            updatePlaceholder(token) {
                it.copy(streaming = false, error = e.message ?: "重试失败", retryable = false)
            }
        }
    }

    // ---------------- 图片 ----------------
    override fun attachImages(files: List<File>) {
        if (files.isEmpty()) return
        val errors = mutableListOf<String>()
        files.forEach { file ->
            if (pendingPrepared.size >= MAX_IMAGES) {
                errors += "每条消息最多 $MAX_IMAGES 张图片"
                return@forEach
            }
            runCatching {
                val prepared = imagePreparer.prepare(file.readBytes())
                val ext = when (prepared.mediaType) {
                    "image/png" -> "png"
                    "image/jpeg" -> "jpg"
                    else -> "webp"
                }
                val temp = File.createTempFile("sm-ai-thumb-", ".$ext")
                temp.deleteOnExit()
                temp.writeBytes(prepared.bytes)
                pendingPrepared += PendingImage(
                    mediaType = prepared.mediaType,
                    bytes = prepared.bytes,
                    detail = "original",
                    width = prepared.width,
                    height = prepared.height
                )
                pendingTempFiles += temp
                pendingImagesState = pendingImagesState + AiPendingImageUi(temp.absolutePath, file.name)
            }.onFailure {
                errors += "${file.name}：${it.message ?: "无法读取图片"}"
            }
        }
        imageErrorState = errors.joinToString("；").ifEmpty { null }
    }

    override fun attachDroppedFiles(files: List<File>) {
        if (files.isEmpty()) return
        val summary = classifyDroppedFiles(files, pendingPrepared.size)
        if (summary.accepted.isNotEmpty()) attachImages(summary.accepted)
        val merged = listOfNotNull(summary.errorText, imageErrorState)
            .joinToString("；")
            .ifEmpty { null }
        imageErrorState = merged
    }

    override fun removePendingImage(index: Int) {
        if (index !in pendingPrepared.indices) return
        pendingPrepared.removeAt(index)
        val temp = pendingTempFiles.removeAt(index)
        runCatching { temp.delete() }
        pendingImagesState = pendingImagesState.filterIndexed { i, _ -> i != index }
    }

    override fun dismissImageError() {
        imageErrorState = null
    }

    override fun setDragHover(active: Boolean) {
        dragHoverState = active
    }

    // ---------------- 配置 ----------------
    override fun saveApiKey(raw: String): Result<Unit> {
        val result = runtime.saveApiKey(raw)
        result.onSuccess {
            hasKey = true
            maskedKey = runtime.maskedApiKey().takeIf { it.isNotBlank() }
        }
        return result
    }

    override fun clearApiKey() {
        runtime.clearApiKey()
        hasKey = runtime.hasApiKey()
        maskedKey = null
        connectionTestState = null
    }

    override fun testConnection(apiKeyOverride: String?) {
        if (testingState) return
        testingState = true
        connectionTestState = null
        Thread {
            val result = runCatching { runtime.testConnection(apiKeyOverride) }
            post {
                testingState = false
                connectionTestState = result.fold(
                    onSuccess = { AiConnectionTestUi(it.ok, it.message, it.balanceText) },
                    onFailure = {
                        AiConnectionTestUi(false, "连接测试失败：发生未预期的错误，请稍后重试")
                    }
                )
            }
        }.apply { isDaemon = true; name = "ai-connection-test" }.start()
    }

    override fun setPermission(permission: AiPermissionUi) {
        if (settingsState.permission == permission) return
        if (permissionRevokesAccess(permission)) {
            awaitingDelete = false
            onReadOnly()
        } else if (settingsState.permission == AiPermissionUi.READ_ONLY) {
            onReadWrite()
        }
        applySettings(runtime.settings().copy(permission = permission.toAi()))
    }

    override fun setDefaultThinking(enabled: Boolean) {
        composerThinking = enabled
        applySettings(runtime.settings().copy(defaultThinkingEnabled = enabled))
    }

    override fun setThinking(enabled: Boolean) {
        composerThinking = enabled
        // 只影响本次/当前会话的临时选择；默认值只在设置/配置里显式修改（Q10、M-U07-25）。
    }

    override fun thinkingForComposer(): Boolean = composerThinking

    // ---------------- 回合事件 ----------------
    private fun listener(token: Int): AiTurnListener = AiTurnListener { event ->
        post { handleEvent(token, event) }
    }

    private fun handleEvent(token: Int, event: AiTurnEvent) {
        when (event) {
            is AiTurnEvent.SessionOpened -> {
                refreshSessions()
                if (token != turnToken) return
                currentId = event.session.id
                val placeholder = messagesState.lastOrNull()
                    ?.takeIf { it.key == turnKey(token) }
                    ?: AiChatMessageUi(key = turnKey(token), role = AiRole.ASSISTANT, streaming = true)
                messagesState = buildMessages(event.session) + placeholder
            }
            is AiTurnEvent.ReasoningDelta -> {
                if (token != turnToken) return
                if (reasoningStartedAt == null) reasoningStartedAt = System.currentTimeMillis()
                updatePlaceholder(token) {
                    it.copy(reasoning = it.reasoning + event.text, streaming = true)
                }
            }
            is AiTurnEvent.TextDelta -> {
                if (token != turnToken) return
                updatePlaceholder(token) {
                    it.copy(
                        text = it.text + event.text,
                        thinkingSeconds = it.thinkingSeconds ?: elapsedThinkingSeconds(),
                        streaming = true
                    )
                }
            }
            is AiTurnEvent.ToolStarted -> {
                if (token != turnToken) return
                if (isDeleteFinish(event.name)) awaitingDelete = true
                updatePlaceholder(token) { message ->
                    message.copy(
                        tools = message.tools + AiToolStepUi(
                            callId = event.callId,
                            name = event.name,
                            label = event.label,
                            status = if (isDeleteFinish(event.name)) {
                                AiToolStatus.WAITING_CONFIRM
                            } else {
                                AiToolStatus.RUNNING
                            }
                        )
                    )
                }
            }
            is AiTurnEvent.ToolFinished -> {
                if (token != turnToken) return
                if (isDeleteFinish(event.name)) awaitingDelete = false
                toolCallsState += 1
                if (event.ok && event.name in WRITE_TOOLS) writesState += 1
                updatePlaceholder(token) { message ->
                    message.copy(
                        tools = message.tools.map { step ->
                            if (step.callId == event.callId) {
                                step.copy(
                                    label = event.label,
                                    summary = event.summary.takeIf { it.isNotBlank() },
                                    status = when {
                                        !event.ok -> AiToolStatus.FAILED
                                        isDeleteFinish(event.name) &&
                                            event.summary.contains("未删除") &&
                                            !event.summary.contains("已删除") -> AiToolStatus.CANCELLED
                                        else -> AiToolStatus.OK
                                    },
                                    refs = event.refs.map { ref ->
                                        AiEntityRefUi(ref.type, ref.id, ref.title)
                                    },
                                    resultJson = event.resultJson
                                )
                            } else {
                                step
                            }
                        }
                    )
                }
            }
            is AiTurnEvent.TurnFinished -> {
                refreshSessions()
                if (token != turnToken) return
                val seconds = reasoningStartedAt?.let {
                    ((System.currentTimeMillis() - it) / 1000).toInt().coerceAtLeast(1)
                }
                streamingState = false
                awaitingDelete = false
                reasoningStartedAt = null
                val rebuilt = buildMessages(event.session)
                val lastAssistant = rebuilt.indexOfLast { it.role == AiRole.ASSISTANT }
                val withStatus = if (lastAssistant >= 0) {
                    rebuilt.toMutableList().also { list ->
                        val base = list[lastAssistant]
                        list[lastAssistant] = base.copy(
                            thinkingSeconds = seconds ?: base.thinkingSeconds,
                            error = event.error ?: base.error,
                            errorAction = classifyAiError(event.error ?: base.error),
                            retryable = event.retryable,
                            stopped = base.stopped || event.stopped
                        )
                    }
                } else if (event.error != null) {
                    rebuilt + AiChatMessageUi(
                        key = "turn-error-$token",
                        role = AiRole.ASSISTANT,
                        error = event.error,
                        errorAction = classifyAiError(event.error),
                        retryable = event.retryable
                    )
                } else {
                    rebuilt
                }
                messagesState = withStatus
                usageState = usageOf(event.session)
                val (calls, writes) = countsOf(event.session)
                toolCallsState = calls
                writesState = writes
            }
        }
    }

    // ---------------- 内部 ----------------
    private fun turnKey(token: Int): String = "turn-$token"

    private fun elapsedThinkingSeconds(): Int? = reasoningStartedAt?.let {
        ((System.currentTimeMillis() - it) / 1000).toInt().coerceAtLeast(1)
    }

    private fun updatePlaceholder(token: Int, transform: (AiChatMessageUi) -> AiChatMessageUi) {
        val key = turnKey(token)
        val list = messagesState.toMutableList()
        val index = list.indexOfLast { it.key == key }
        if (index >= 0) list[index] = transform(list[index])
        messagesState = list
    }

    private fun refreshSessions() {
        runCatching {
            sessionsState = runtime.listSessions().map { AiSessionUi(it.id, it.title, it.updatedAt) }
        }
    }

    private fun applySettings(next: AiSettings) {
        runtime.updateSettings(next).onSuccess { saved ->
            settingsState = saved.toUi()
        }
    }

    private fun clearPendingImages() {
        pendingPrepared.clear()
        pendingTempFiles.forEach { runCatching { it.delete() } }
        pendingTempFiles.clear()
        pendingImagesState = emptyList()
    }

    private fun buildMessages(session: AiSession): List<AiChatMessageUi> {
        val toolsByCallId = session.entries.filterIsInstance<AiEntry.Tool>().associateBy { it.callId }
        val result = mutableListOf<AiChatMessageUi>()
        session.entries.forEach { entry ->
            when (entry) {
                is AiEntry.User -> result += AiChatMessageUi(
                    key = entry.id,
                    role = AiRole.USER,
                    text = entry.text,
                    images = entry.images.mapNotNull { ref -> imagePath(ref) }
                )
                is AiEntry.Assistant -> {
                    val steps = entry.toolCalls.map { call ->
                        val tool = toolsByCallId[call.id]
                        if (tool == null) {
                            AiToolStepUi(
                                callId = call.id,
                                name = call.name,
                                label = call.name,
                                status = AiToolStatus.RUNNING
                            )
                        } else {
                            AiToolStepUi(
                                callId = call.id,
                                name = call.name,
                                label = tool.label ?: call.name,
                                summary = tool.summary,
                                status = toolStepStatus(tool),
                                refs = tool.refs.map { AiEntityRefUi(it.type, it.id, it.title) },
                                detail = tool.errorCode?.takeIf { !tool.ok },
                                resultJson = tool.resultJson
                            )
                        }
                    }
                    result += AiChatMessageUi(
                        key = entry.id,
                        role = AiRole.ASSISTANT,
                        text = entry.text,
                        reasoning = entry.reasoning.orEmpty(),
                        usage = entry.usage?.toUiUsage()?.takeIf { it.hasData },
                        tools = steps,
                        error = entry.error,
                        errorAction = classifyAiError(entry.error),
                        stopped = entry.stopped
                    )
                }
                is AiEntry.Tool -> Unit
            }
        }
        return result
    }

    private fun imagePath(ref: AiImageRef): AiChatImageUi? =
        runtime.imageFile(ref)?.absolutePath?.let { AiChatImageUi(it) }

    private fun usageOf(session: AiSession?): AiUsageUi {
        val usage: TokenUsage = session?.entries
            ?.filterIsInstance<AiEntry.Assistant>()
            ?.lastOrNull { it.usage != null }
            ?.usage
            ?: return AiUsageUi()
        return usage.toUiUsage()
    }

    private fun countsOf(session: AiSession?): Pair<Int, Int> {
        val tools = session?.entries?.filterIsInstance<AiEntry.Tool>() ?: return 0 to 0
        // 「已写入」只统计真正改数据的工具；删除（即使已确认）与 sync_trigger 不算写入。
        return tools.size to tools.count { it.ok && it.name in WRITE_TOOLS }
    }

    private fun toolStepStatus(tool: AiEntry.Tool): AiToolStatus {
        if (tool.errorCode.equals("CANCELLED", ignoreCase = true)) return AiToolStatus.CANCELLED
        if (!tool.ok) return AiToolStatus.FAILED
        // 删除确认被拒绝/超时/取消时，工具调用本身成功（有结构化结果），但实际未删除；
        // 历史回放不显示成绿色成功。
        if (isDeleteFinish(tool.name)) {
            val summary = tool.summary.orEmpty()
            if (summary.contains("未删除") && !summary.contains("已删除")) return AiToolStatus.CANCELLED
        }
        return AiToolStatus.OK
    }

    /** `delete_finish` 为新名；`tasks_delete_finish` 仅用于旧会话历史回放兼容。 */
    private fun isDeleteFinish(name: String): Boolean =
        name == "delete_finish" || name == "tasks_delete_finish"

    companion object {
        const val MAX_IMAGES = 4

        /** 真正写入数据的工具；只用于右栏「已写入」统计。 */
        val WRITE_TOOLS = setOf(
            "tasks_create",
            "tasks_update",
            "tasks_set_done",
            "tasks_repeat_stop",
            "tasks_move_to_list",
            "lists_create",
            "lists_update",
            "memos_create",
            "memos_update",
            "habits_check_in",
            "timetable_update",
            "courses_create_batch",
            "courses_update"
        )
    }
}

// ---------------------------------------------------------------------------
// 映射辅助
// ---------------------------------------------------------------------------

internal fun AiSettings.toUi(): AiSettingsUi = AiSettingsUi(
    permission = permission.toUi(),
    defaultThinkingEnabled = defaultThinkingEnabled,
    providerName = "DeepSeek",
    modelName = "DeepSeek Flash",
    modelId = modelId
)

internal fun AiPermission.toUi(): AiPermissionUi =
    if (this == AiPermission.READ_ONLY) AiPermissionUi.READ_ONLY else AiPermissionUi.READ_WRITE

internal fun AiPermissionUi.toAi(): AiPermission =
    if (this == AiPermissionUi.READ_ONLY) AiPermission.READ_ONLY else AiPermission.READ_WRITE

/** :ai 的 TokenUsage → UI 用量；字段名与 Android 对齐（输入/缓存命中/输出/合计）。 */
internal fun TokenUsage.toUiUsage(): AiUsageUi = AiUsageUi(
    promptTokens = promptTokens,
    cachedTokens = cacheHitTokens,
    completionTokens = completionTokens,
    totalTokens = totalTokens
)

/**
 * 这个错误是否应该给「检查 Key」入口。
 *
 * 只按错误文案做粗分类，且不匹配裸 “key”（避免把 “monkey” 之类误判）；
 * 覆盖 401/403/Unauthorized/Forbidden/api key/api_key/apikey/密钥/鉴权/认证。
 * 不改变错误合同本身。
 */
internal fun errorNeedsKeyCheck(message: String): Boolean {
    val lower = message.lowercase()
    return "401" in lower ||
        "403" in lower ||
        "unauthorized" in lower ||
        "forbidden" in lower ||
        "api key" in lower ||
        "api_key" in lower ||
        "apikey" in lower ||
        "密钥" in message ||
        "鉴权" in message ||
        "认证" in message
}

/** 可操作的中文错误分类：Key/鉴权类检查 Key，余额类充值，其余可重试的稍后再试。 */
internal fun classifyAiError(error: String?): AiErrorAction? {
    if (error.isNullOrBlank()) return null
    val text = error.lowercase()
    return when {
        errorNeedsKeyCheck(error) -> AiErrorAction.CHECK_KEY
        "余额" in text || "402" in text || "充值" in text || "balance" in text ->
            AiErrorAction.TOP_UP
        "429" in text || "503" in text || "500" in text || "超时" in text ||
            "网络" in text || "繁忙" in text || "稍后" in text ||
            "证书" in text || "tls" in text ->
            AiErrorAction.RETRY_LATER
        else -> null
    }
}
