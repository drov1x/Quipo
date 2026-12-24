package app.quipo.ai

import android.content.Context
import app.quipo.ai.agent.AgentRunner
import app.quipo.ai.agent.SystemPrompt
import app.quipo.ai.data.AndroidAiDataPort
import app.quipo.ai.data.AndroidAiDeletePort
import app.quipo.ai.data.AndroidAiWritePort
import app.quipo.ai.data.AiDataPort
import app.quipo.ai.data.AiWritePort
import app.quipo.ai.model.AiEntry
import app.quipo.ai.model.AiEntityRef
import app.quipo.ai.model.AiImageRef
import app.quipo.ai.model.AiPermission
import app.quipo.ai.model.AiProviderPreset
import app.quipo.ai.model.AiSession
import app.quipo.ai.model.AiSessionSummary
import app.quipo.ai.model.AiSettings
import app.quipo.ai.model.AiToolCall
import app.quipo.ai.model.AiTurnEvent
import app.quipo.ai.model.AiTurnListener
import app.quipo.ai.model.ConnectionTestResult
import app.quipo.ai.model.PendingImage
import app.quipo.ai.provider.AiImagePreparer
import app.quipo.ai.provider.AiProvider
import app.quipo.ai.provider.CancelFlag
import app.quipo.ai.provider.DeepSeekProvider
import app.quipo.ai.provider.ProviderException
import app.quipo.ai.security.AiAuditLog
import app.quipo.ai.security.AiRateLimitConfig
import app.quipo.ai.security.AiRateLimiter
import app.quipo.ai.store.AiCredentialStore
import app.quipo.ai.store.AiIdempotencyStore
import app.quipo.ai.store.AiSessionStore
import app.quipo.ai.store.AiSettingsStore
import app.quipo.ai.store.KeystoreCredentialStore
import app.quipo.ai.tool.AiToolContext
import app.quipo.ai.tool.AiToolPipeline
import app.quipo.ai.tool.PipelineAiToolExecutor
import app.quipo.ai.tools.DeleteConfirmRequest
import app.quipo.ai.tools.DeleteCoordinator
import app.quipo.ai.tools.DeleteDecision
import app.quipo.ai.tools.FinishDeleteResult
import app.quipo.ai.tools.TimetableStartConfirmRequest
import app.quipo.ai.tools.buildAiTools
import app.quipo.sync.Json
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.withContext
import java.io.File
import java.time.ZoneId
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicReference

/**
 * 内置 AI 助手的 Android 门面：设置、Key、会话、图片、工具与后台回合。
 *
 * UI 的 ViewModel 只需要：
 * - 观察 [state]（会话列表/当前会话/流式文本+思考/工具步骤/待确认删除/设置/连接测试/错误）；
 * - 调用动作方法（[send]、[stop]、[retry]、[newSession]、[selectSession]、[deleteSession]、
 *   [clearSessions]、[updatePermission]、[setDefaultThinking]、[saveApiKey]、[testConnection]）；
 * - 删除确认：有 UI 时调用 [attachDeleteUi]，弹窗期间观察 `state.pendingDelete`，用户选择后调用
 *   [respondToDelete]；没有 UI 时默认拒绝，一项都不删。
 *
 * 线程模型：所有回合在 [scope]（IO）里串行执行；[state] 是线程安全的 StateFlow，
 * 可从任意线程读写。工具层与 Compose/Activity 完全解耦。
 *
 * 单例风格与仓库现有 `SyncEngine.of` / `LanSync.shared` 一致（App 没有 Application 子类）。
 */
class AiRuntime private constructor(context: Context) : AutoCloseable {

    private val app: Context = context.applicationContext
    private val dataDir: File = File(app.filesDir, "ai")
    private val zoneProvider: () -> ZoneId = { ZoneId.systemDefault() }
    private val nowProvider: () -> Long = { System.currentTimeMillis() }

    private val provider: AiProvider = DeepSeekProvider()
    private val settingsStore = AiSettingsStore(File(dataDir, "settings.json"))
    private val sessionStore = AiSessionStore(dataDir)
    private val credentialStore: AiCredentialStore = KeystoreCredentialStore(File(dataDir, "credentials"))
    private val idempotencyStore = AiIdempotencyStore(File(dataDir, "idempotency.json"))
    private val auditLog = AiAuditLog(File(dataDir, "audit.jsonl"))
    private val rateLimiter = AiRateLimiter(AiRateLimitConfig(), nowProvider)
    private val imagePreparer = AiImagePreparer()

    private val dataPort: AndroidAiDataPort =
        AndroidAiDataPort(app, nowProvider = nowProvider, zoneProvider = zoneProvider)
    private val writePort: AiWritePort = AndroidAiWritePort(app, dataPort, nowProvider = nowProvider)

    private val deleteLock = Any()
    private val pendingDeleteDecision = AtomicReference<CompletableDeferred<DeleteDecision>?>(null)
    private val pendingTimetableStartDecision = AtomicReference<CompletableDeferred<DeleteDecision>?>(null)

    @Volatile
    private var deleteUiAttached = false

    private val deleteCoordinator = DeleteCoordinator(
        readPort = dataPort,
        deletePort = AndroidAiDeletePort(app, dataPort),
        confirm = { request -> awaitDeleteDecision(request) },
        isAllowed = { currentPermission() == AiPermission.READ_WRITE },
        nowProvider = nowProvider,
        maxPending = MAX_PENDING_DELETES,
        ttlMs = DELETE_TTL_MS,
        confirmTimeoutMs = DELETE_CONFIRM_TIMEOUT_MS,
        permissionMode = { currentPermission().wireValue }
    )

    private val pipeline = AiToolPipeline(
        tools = buildAiTools(
            readPort = dataPort,
            writePort = writePort,
            idempotencyStore = idempotencyStore,
            deleteCoordinator = deleteCoordinator,
            nowProvider = nowProvider,
            timetableConfirm = { request -> awaitTimetableStartDecision(request) },
            isAllowed = { currentPermission() == AiPermission.READ_WRITE }
        ),
        rateLimiter = rateLimiter,
        auditLog = auditLog,
        nowProvider = nowProvider
    )

    private val toolExecutor = PipelineAiToolExecutor(pipeline, nowProvider, zoneProvider)

    private val runner = AgentRunner(
        provider = provider,
        toolExecutor = toolExecutor,
        sessionStore = sessionStore,
        imageLoader = { ref -> sessionStore.imageFile(ref)?.let { runCatching { it.readBytes() }.getOrNull() } },
        nowProvider = nowProvider,
        zoneProvider = zoneProvider
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val turnMutex = Mutex()
    private val activeFlags = ConcurrentHashMap<String, CancelFlag>()

    /** 思考耗时（内存态）；只用于 UI 显示秒数，不落盘、不跨回合累计。 */
    @Volatile
    private var thinking = AiThinkingState()

    /** 视图代际：点「+」后递增，旧回合事件不能再改新对话视图。 */
    @Volatile
    private var viewGeneration = 0

    private val _state = MutableStateFlow(
        AiUiState(
            settings = settingsStore.load().copy(
                providerId = provider.preset.id,
                modelId = provider.preset.modelId
            ),
            hasApiKey = credentialStore.has(provider.preset.id),
            maskedApiKey = maskKey(credentialStore.load(provider.preset.id))
        )
    )

    /** UI 观察的唯一状态入口。 */
    val state: StateFlow<AiUiState> = _state.asStateFlow()

    /** V1 固定的服务商/模型描述（UI 只展示，不可修改）。 */
    val preset: AiProviderPreset get() = provider.preset

    /**
     * 会话里图片引用的本地文件（UI 显示缩略图用）；文件不存在时返回 null。
     *
     * 只暴露只读路径，图片仍由核心层加密/备份策略管理。
     */
    fun imageFile(ref: AiImageRef): File? = sessionStore.imageFile(ref)

    /**
     * 工具引用里的任务 uuid → 本地任务 id（UI 跳转用）；查不到返回 null。
     *
     * 会查 Room：必须在 IO 线程解析（UI 点击回调请用协程 + 本 suspend API），
     * 不能在主线程同步调用，也不能用 runBlocking 等它。
     */
    suspend fun localTaskId(ref: AiEntityRef): Long? = withContext(Dispatchers.IO) {
        dataPort.findTaskRow(ref.id)?.id
    }

    /** 工具引用里的清单 uuid → 本地清单 id（UI 跳转用）；查不到返回 null。同 [localTaskId]，必须在 IO 线程解析。 */
    suspend fun localListId(ref: AiEntityRef): Long? = withContext(Dispatchers.IO) {
        dataPort.findListRow(ref.id)?.id
    }

    init {
        scope.launch {
            refreshSessions()
            _state.update { it.copy(initialized = true) }
        }
    }

    // ------------------------------------------------------------------
    // 设置 / Key
    // ------------------------------------------------------------------

    fun updatePermission(permission: AiPermission) {
        if (permission != AiPermission.READ_WRITE) {
            cancelPendingDelete()
            cancelPendingTimetableStart()
        }
        updateSettings(_state.value.settings.copy(permission = permission))
    }

    fun setDefaultThinking(enabled: Boolean) {
        updateSettings(_state.value.settings.copy(defaultThinkingEnabled = enabled))
    }

    private fun updateSettings(newSettings: AiSettings) {
        val normalized = newSettings.copy(
            providerId = provider.preset.id,
            modelId = provider.preset.modelId
        )
        runCatching { settingsStore.save(normalized) }
            .onSuccess { _state.update { it.copy(settings = normalized) } }
            .onFailure { error -> setError(error.message ?: "保存设置失败") }
    }

    fun saveApiKey(raw: String) {
        val key = raw.trim()
        if (key.isEmpty()) {
            setError("API Key 不能为空")
            return
        }
        runCatching { credentialStore.save(provider.preset.id, key) }
            .onSuccess {
                _state.update {
                    it.copy(hasApiKey = true, maskedApiKey = maskKey(key), connectionTest = null)
                }
            }
            .onFailure { setError("无法安全保存 API Key") }
    }

    fun clearApiKey() {
        runCatching { credentialStore.clear(provider.preset.id) }
        _state.update { it.copy(hasApiKey = false, maskedApiKey = "", connectionTest = null) }
    }

    /** 用 `GET /models` + `GET /user/balance` 测试连接（不产生 token 费用）。 */
    fun testConnection(apiKeyOverride: String? = null) {
        scope.launch {
            _state.update { it.copy(testingConnection = true, connectionTest = null) }
            val key = apiKeyOverride?.trim()?.takeIf { it.isNotEmpty() }
                ?: credentialStore.load(provider.preset.id)
            val result = if (key == null) {
                ConnectionTestResult(ok = false, message = "请先填写 API Key")
            } else {
                try {
                    provider.testConnection(key)
                } catch (e: ProviderException) {
                    ConnectionTestResult(ok = false, message = e.userMessage)
                } catch (_: Exception) {
                    ConnectionTestResult(ok = false, message = "连接测试失败：发生未预期的错误，请稍后重试")
                }
            }
            _state.update { it.copy(testingConnection = false, connectionTest = result) }
        }
    }

    // ------------------------------------------------------------------
    // 会话
    // ------------------------------------------------------------------

    /**
     * 新建对话：只清空当前视图，**不立即落盘**。
     *
     * 会话在发送首条消息时才创建（与 Desktop 一致），避免反复点 `+` 积累空会话。
     * 旧版本已留下的空会话不自动删除（删除用户数据需要显式确认），可在会话列表里手动删除。
     */
    fun newSession() {
        viewGeneration = newChatGeneration(viewGeneration)
        thinking = thinking.clear()
        _state.update {
            it.copy(
                currentSessionId = null,
                currentSession = null,
                streaming = AiStreamingState(),
                toolSteps = emptyList(),
                thinkingSeconds = emptyMap(),
                lastError = null
            )
        }
    }

    fun selectSession(id: String) {
        scope.launch {
            val session = sessionStore.load(id) ?: return@launch
            _state.update {
                it.copy(
                    currentSessionId = session.id,
                    currentSession = session,
                    streaming = AiStreamingState(),
                    toolSteps = emptyList(),
                    lastError = null
                )
            }
        }
    }

    fun deleteSession(id: String) {
        scope.launch {
            thinking = thinking.clear()
            val current = _state.value.currentSessionId
            val wasCurrent = current == id
            // 被删会话自己的回合按既有取消方式停掉；其它会话的回合不受影响。
            activeFlags[id]?.cancel()
            sessionStore.delete(id)
            val remaining = sessionStore.list().map { it.id }
            refreshSessions(selectId = selectionAfterSessionDelete(id, current, remaining))
            _state.update {
                if (wasCurrent) {
                    it.copy(
                        thinkingSeconds = emptyMap(),
                        streaming = AiStreamingState(),
                        toolSteps = emptyList(),
                        lastError = null
                    )
                } else {
                    it.copy(thinkingSeconds = emptyMap())
                }
            }
        }
    }

    fun clearSessions() {
        scope.launch {
            thinking = thinking.clear()
            // 清空全部：正在跑的回合都属于被删的会话，按既有取消方式停掉。
            activeFlags.values.forEach { it.cancel() }
            sessionStore.clear()
            refreshSessions(selectId = null)
            _state.update {
                it.copy(
                    thinkingSeconds = emptyMap(),
                    streaming = AiStreamingState(),
                    toolSteps = emptyList(),
                    lastError = null
                )
            }
        }
    }

    private fun createSession(): AiSession {
        val now = nowProvider()
        val session = AiSession(
            id = UUID.randomUUID().toString(),
            title = "新对话",
            createdAt = now,
            updatedAt = now,
            entries = emptyList()
        )
        sessionStore.save(session)
        return session
    }

    private suspend fun refreshSessions(selectId: String? = _state.value.currentSessionId) {
        val summaries: List<AiSessionSummary> = sessionStore.list()
        val id = resolveSessionSelection(selectId, summaries.map { it.id })
        val session = id?.let { sessionStore.load(it) }
        _state.update {
            it.copy(
                sessions = summaries,
                currentSessionId = session?.id,
                currentSession = session
            )
        }
    }

    /** 只刷新会话列表，不动当前选中的会话/流式/错误（旧回合收尾用）。 */
    private suspend fun refreshSessionList() {
        val summaries = sessionStore.list()
        _state.update { it.copy(sessions = summaries) }
    }

    // ------------------------------------------------------------------
    // 回合
    // ------------------------------------------------------------------

    /**
     * 追加用户消息并开始一个后台回合。
     *
     * [permission]/[thinkingEnabled] 为 null 时使用当前设置。图片会先校验格式/大小并压缩，
     * 每条消息最多 [app.quipo.ai.provider.AiImageValidation.MAX_IMAGES_PER_MESSAGE] 张。
     */
    fun send(
        text: String,
        images: List<PendingImage> = emptyList(),
        permission: AiPermission? = null,
        thinkingEnabled: Boolean? = null
    ) {
        if (!validateInput(text, images)) return
        scope.launch {
            sendInto(_state.value.currentSessionId, text, images, permission, thinkingEnabled)
        }
    }

    /**
     * 新开一个会话并立即发送第一条消息。
     *
     * 底部快捷输入（右滑 dock 合并成 AI 输入框）用：先把新会话建好并选中，再发送，
     * 避免 [newSession] 与 [send] 两个协程竞争、把消息发进上一个会话或重复建会话。
     */
    fun newSessionAndSend(
        text: String,
        images: List<PendingImage> = emptyList(),
        permission: AiPermission? = null,
        thinkingEnabled: Boolean? = null
    ) {
        if (!validateInput(text, images)) return
        scope.launch {
            val created = createSession()
            refreshSessions(selectId = created.id)
            sendInto(created.id, text, images, permission, thinkingEnabled)
        }
    }

    private fun validateInput(text: String, images: List<PendingImage>): Boolean {
        if (text.isBlank() && images.isEmpty()) {
            setError("消息不能为空")
            return false
        }
        if (images.size > MAX_IMAGES_PER_MESSAGE) {
            setError("每条消息最多 $MAX_IMAGES_PER_MESSAGE 张图片")
            return false
        }
        return true
    }

    private suspend fun sendInto(
        sessionId: String?,
        text: String,
        images: List<PendingImage>,
        permission: AiPermission?,
        thinkingEnabled: Boolean?
    ) {
        // 先准备图片：失败时直接返回，不留下刚建的空会话。
        val refs = try {
            images.map { pending ->
                val prepared = imagePreparer.prepare(pending.bytes)
                sessionStore.saveImage(prepared.mediaType, prepared.bytes, prepared.width, prepared.height)
            }
        } catch (e: IllegalArgumentException) {
            setError(e.message ?: "图片无法使用")
            return
        }
        val session = sendTargetSessionId(sessionId)?.let { sessionStore.load(it) } ?: createSession()
        val now = nowProvider()
        val firstUser = session.entries.none { it is AiEntry.User }
        val entry = AiEntry.User(
            id = UUID.randomUUID().toString(),
            at = now,
            text = text,
            images = refs,
            timeContext = SystemPrompt.dynamic(now, zoneProvider())
        )
        val updated = session.copy(
            title = if (firstUser) titleFor(text, images.isNotEmpty()) else session.title,
            updatedAt = now,
            entries = session.entries + entry
        )
        sessionStore.save(updated)
        _state.update {
            it.copy(
                currentSessionId = updated.id,
                currentSession = updated,
                lastError = null,
                streaming = AiStreamingState(active = true),
                toolSteps = emptyList()
            )
        }
        startTurn(updated.id, permission, thinkingEnabled, retry = false)
    }

    /** 从当前已持久化历史继续（不追加上下文、不重放已有工具）。 */
    fun retry(permission: AiPermission? = null, thinkingEnabled: Boolean? = null) {
        val sessionId = _state.value.currentSessionId ?: run {
            setError("没有可重试的会话")
            return
        }
        _state.update { it.copy(lastError = null, streaming = AiStreamingState(active = true), toolSteps = emptyList()) }
        scope.launch { startTurn(sessionId, permission, thinkingEnabled, retry = true) }
    }

    /** 停止当前回合：已生成内容保留，不重放工具。 */
    fun stop() {
        thinking = thinking.cancel()
        activeFlags.values.forEach { it.cancel() }
        cancelPendingDelete()
        cancelPendingTimetableStart()
    }

    private suspend fun startTurn(
        sessionId: String,
        permission: AiPermission?,
        thinkingEnabled: Boolean?,
        retry: Boolean
    ) {
        thinking = thinking.cancel()
        val turnGeneration = viewGeneration
        val flag = CancelFlag()
        activeFlags.put(sessionId, flag)?.cancel()
        _state.update { it.copy(busy = true) }
        turnMutex.withLock {
            try {
                if (flag.isCancelled) return@withLock
                val key = credentialStore.load(provider.preset.id)
                if (key.isNullOrBlank()) {
                    appendMissingKeyError(turnGeneration, sessionId)
                    return@withLock
                }
                val effectivePermission = permission ?: _state.value.settings.permission
                val effectiveThinking = thinkingEnabled ?: _state.value.settings.defaultThinkingEnabled
                try {
                    runner.run(
                        sessionId = sessionId,
                        apiKey = key,
                        permission = effectivePermission,
                        thinkingEnabled = effectiveThinking,
                        cancel = flag,
                        listener = listenerFor(sessionId, turnGeneration),
                        retry = retry
                    )
                } catch (_: Exception) {
                    // AgentRunner 已处理可预期错误；这是最后一道防线，避免 UI 永远等不到结束事件。
                    finishUi(turnGeneration, sessionId, error = "AI 处理失败，请稍后重试")
                }
            } finally {
                // 在锁内收尾：避免下一个等待中的回合已经开始后，本回合的 finally 把它的状态清掉。
                activeFlags.remove(sessionId, flag)
                _state.update { it.copy(busy = false, streaming = it.streaming.copy(active = false)) }
            }
        }
    }

    private fun listenerFor(sessionId: String, turnGeneration: Int): AiTurnListener = AiTurnListener { event ->
        // 点「+」之后旧回合仍在后台跑：它只能写自己的会话，不能改当前新对话视图。
        fun accepted(eventSessionId: String): Boolean = acceptsTurnEvent(
            turnGeneration = turnGeneration,
            currentGeneration = viewGeneration,
            currentSessionId = _state.value.currentSessionId,
            eventSessionId = eventSessionId
        )

        when (event) {
            is AiTurnEvent.SessionOpened -> if (accepted(event.session.id)) {
                _state.update {
                    it.copy(currentSessionId = event.session.id, currentSession = event.session)
                }
            }

            is AiTurnEvent.ReasoningDelta -> {
                thinking = thinking.start(nowProvider())
                if (accepted(sessionId)) {
                    _state.update {
                        it.copy(streaming = it.streaming.copy(reasoning = it.streaming.reasoning + event.text))
                    }
                }
            }

            is AiTurnEvent.TextDelta -> if (accepted(sessionId)) {
                _state.update {
                    it.copy(streaming = it.streaming.copy(text = it.streaming.text + event.text))
                }
            }

            is AiTurnEvent.ToolStarted -> if (accepted(sessionId)) {
                _state.update {
                    it.copy(
                        toolSteps = it.toolSteps + AiToolStep(
                            callId = event.callId,
                            name = event.name,
                            label = event.label,
                            status = toolStatusOnStart(event.name)
                        )
                    )
                }
            }

            is AiTurnEvent.ToolFinished -> if (accepted(sessionId)) {
                val steps = _state.value.toolSteps.map { step ->
                    if (step.callId == event.callId) {
                        step.copy(
                            status = toolStatusOnFinish(event.name, event.ok, event.summary),
                            summary = event.summary,
                            refs = event.refs
                        )
                    } else {
                        step
                    }
                }
                _state.update { it.copy(toolSteps = steps) }
                if (event.name == "delete_finish") {
                    val finish = deleteCoordinator.lastFinishResult()
                    if (finish != null) _state.update { it.copy(lastDeleteResult = finish) }
                }
            }

            is AiTurnEvent.TurnFinished -> {
                val lastAssistantId = event.session.entries
                    .lastOrNull { it is AiEntry.Assistant && (!it.reasoning.isNullOrBlank() || it.text.isNotBlank()) }
                    ?.id
                // 成功/取消/异常都清起点；不足 1 秒不产生秒数。
                thinking = thinking.finish(nowProvider(), lastAssistantId)
                if (accepted(event.session.id)) {
                    _state.update {
                        it.copy(
                            currentSession = event.session,
                            streaming = it.streaming.copy(active = false),
                            thinkingSeconds = thinking.secondsByEntry,
                            lastError = if (event.error != null || event.stopped) {
                                AiTurnError(
                                    message = event.error ?: "已停止生成",
                                    retryable = event.retryable,
                                    stopped = event.stopped
                                )
                            } else null
                        )
                    }
                    scope.launch {
                        // 异步刷新真正执行时用户可能已经点 + / 删除/清空/切走：
                        // 只有视图仍属于本回合的会话才把选中项写回，否则只刷新列表。
                        if (keepsTurnSessionAfterRefresh(
                                turnGeneration,
                                viewGeneration,
                                _state.value.currentSessionId,
                                event.session.id
                            )
                        ) {
                            refreshSessions(selectId = event.session.id)
                        } else {
                            refreshSessionList()
                        }
                    }
                } else {
                    // 旧回合收尾：只刷新会话列表，不碰当前视图/流式/错误。
                    scope.launch { refreshSessionList() }
                }
            }
        }
    }

    private fun finishUi(turnGeneration: Int, sessionId: String, error: String?) {
        thinking = thinking.cancel()
        // 点 + / 删除/清空/切换会话之后，旧回合的异常不能写进当前视图。
        // 判定放在 update 内：与并发点 + 的写提交按同一份最新状态比较，避免 check-then-act。
        _state.update { state ->
            if (!acceptsTurnEvent(turnGeneration, viewGeneration, state.currentSessionId, sessionId)) {
                return@update state
            }
            state.copy(
                busy = false,
                streaming = state.streaming.copy(active = false),
                lastError = error?.let { message -> AiTurnError(message) }
            )
        }
    }

    private fun appendMissingKeyError(turnGeneration: Int, sessionId: String) {
        val session = sessionStore.load(sessionId) ?: return
        val now = nowProvider()
        val updated = session.copy(
            updatedAt = now,
            entries = session.entries + AiEntry.Assistant(
                id = UUID.randomUUID().toString(),
                at = now,
                text = "",
                finishReason = "error",
                error = "请先配置 DeepSeek API Key"
            )
        )
        sessionStore.save(updated)
        // 错误仍持久化在它自己的会话里（既有语义不丢）；只有当前视图仍属于该会话时才更新 UI。
        _state.update { state ->
            if (!acceptsTurnEvent(turnGeneration, viewGeneration, state.currentSessionId, sessionId)) {
                return@update state
            }
            state.copy(
                currentSession = updated,
                lastError = AiTurnError("请先配置 DeepSeek API Key"),
                busy = false,
                streaming = AiStreamingState()
            )
        }
    }

    // ------------------------------------------------------------------
    // 删除确认
    // ------------------------------------------------------------------

    /**
     * 标记「有 UI 可以处理删除确认」。
     *
     * 不调用时 [DeleteDecision.DENIED] 立即返回，一项都不删（无 UI 的安全默认）。
     */
    fun attachDeleteUi() {
        deleteUiAttached = true
    }

    /** 页面离开时解除「有 UI 处理删除确认」，之后没有 UI 的删除会立即拒绝（零删除）。 */
    fun detachDeleteUi() {
        cancelPendingDelete()
        cancelPendingTimetableStart()
        deleteUiAttached = false
    }

    /** UI 对当前待确认删除请求作出决定（approved/denied/timeout/cancelled）。 */
    fun respondToDelete(decision: DeleteDecision) {
        markConfirmSteps(decision == DeleteDecision.APPROVED)
        pendingDeleteDecision.get()?.complete(decision)
    }

    /** 取消当前待确认删除（等价于 [DeleteDecision.CANCELLED]）。 */
    fun cancelPendingDelete() {
        respondToDelete(DeleteDecision.CANCELLED)
    }

    /** UI 对当前待确认的「开始新课表」请求作出决定（approved/denied/timeout/cancelled）。 */
    fun respondToTimetableStart(decision: DeleteDecision) {
        markConfirmSteps(decision == DeleteDecision.APPROVED)
        pendingTimetableStartDecision.get()?.complete(decision)
    }

    /** 确认框选择后立即反映到工具卡：批准→执行中，拒绝/超时/取消→已取消。 */
    private fun markConfirmSteps(approved: Boolean) {
        _state.update { state ->
            state.copy(
                toolSteps = state.toolSteps.map { step ->
                    if (step.name in AI_CONFIRM_TOOL_NAMES &&
                        step.status == AiToolStepStatus.WAITING_CONFIRM
                    ) {
                        step.copy(status = toolStatusAfterDecision(approved))
                    } else {
                        step
                    }
                }
            )
        }
    }

    /** 取消当前待确认的「开始新课表」（等价于 [DeleteDecision.CANCELLED]）。 */
    fun cancelPendingTimetableStart() {
        respondToTimetableStart(DeleteDecision.CANCELLED)
    }

    private suspend fun awaitDeleteDecision(request: DeleteConfirmRequest): DeleteDecision {
        if (!deleteUiAttached) {
            _state.update { it.copy(pendingDelete = AiPendingDelete(request, request.expiresAt)) }
            _state.update { it.copy(pendingDelete = null) }
            return DeleteDecision.DENIED
        }
        val deferred = CompletableDeferred<DeleteDecision>()
        pendingDeleteDecision.set(deferred)
        _state.update { it.copy(pendingDelete = AiPendingDelete(request, request.expiresAt)) }
        return try {
            val remaining = (request.expiresAt - nowProvider()).coerceAtLeast(1L)
            withTimeoutOrNull(remaining) { deferred.await() } ?: DeleteDecision.TIMEOUT
        } finally {
            pendingDeleteDecision.set(null)
            _state.update { it.copy(pendingDelete = null) }
        }
    }

    /**
     * 「开始新课表」的独立确认通道：与删除确认互不覆盖（独立 deferred/state）。
     *
     * 无 UI attach 直接 DENIED；90 秒超时 TIMEOUT；取消/切只读/离开页面 CANCELLED。
     */
    private suspend fun awaitTimetableStartDecision(
        request: TimetableStartConfirmRequest
    ): DeleteDecision {
        if (!deleteUiAttached) return DeleteDecision.DENIED
        if (currentPermission() != AiPermission.READ_WRITE) return DeleteDecision.CANCELLED
        val normalized = request.copy(mode = currentPermission().wireValue)
        val deferred = CompletableDeferred<DeleteDecision>()
        pendingTimetableStartDecision.set(deferred)
        _state.update {
            it.copy(pendingTimetableStart = AiPendingTimetableStart(normalized, normalized.expiresAt))
        }
        return try {
            val remaining = (normalized.expiresAt - nowProvider()).coerceAtLeast(1L)
            withTimeoutOrNull(remaining) { deferred.await() } ?: DeleteDecision.TIMEOUT
        } finally {
            pendingTimetableStartDecision.set(null)
            _state.update { it.copy(pendingTimetableStart = null) }
        }
    }

    // ------------------------------------------------------------------
    // 生命周期
    // ------------------------------------------------------------------

    fun clearError() {
        _state.update { it.copy(lastError = null) }
    }

    override fun close() {
        stop()
        scope.cancel()
    }

    private fun currentPermission(): AiPermission = _state.value.settings.permission

    private fun setError(message: String) {
        _state.update { it.copy(lastError = AiTurnError(message)) }
    }

    private fun titleFor(text: String, hasImages: Boolean): String {
        val normalized = text.trim().replace(Regex("\\s+"), " ")
        if (normalized.isEmpty()) return if (hasImages) "图片对话" else "新对话"
        return if (normalized.length <= 20) normalized else normalized.take(20) + "…"
    }

    /** 形如 `sk-…abcd`；没有 Key 时为空串。绝不返回完整 Key。 */
    private fun maskKey(key: String?): String {
        if (key.isNullOrEmpty()) return ""
        if (key.length <= 4) return "…"
        val prefix = if (key.startsWith("sk-") && key.length > 8) key.take(3) else key.take(2)
        return "$prefix…${key.takeLast(4)}"
    }

    companion object {
        private const val MAX_IMAGES_PER_MESSAGE = 4
        private const val MAX_PENDING_DELETES = 60
        private const val DELETE_TTL_MS = 10 * 60_000L
        private const val DELETE_CONFIRM_TIMEOUT_MS = 90_000L

        @Volatile
        private var shared: AiRuntime? = null

        /** 全进程共用一个实例（与 `LanSync.shared` 同风格）。 */
        fun shared(context: Context): AiRuntime =
            shared ?: synchronized(this) {
                shared ?: AiRuntime(context.applicationContext).also { shared = it }
            }

        /** 仅测试：清掉单例。 */
        internal fun resetForTest() {
            synchronized(this) {
                shared?.close()
                shared = null
            }
        }
    }
}
