package app.quipo.ai

import app.quipo.ai.agent.AgentRunner
import app.quipo.ai.agent.SystemPrompt
import app.quipo.ai.model.AiEntry
import app.quipo.ai.model.AiImageRef
import app.quipo.ai.model.AiPermission
import app.quipo.ai.model.AiProviderPreset
import app.quipo.ai.model.AiSession
import app.quipo.ai.model.AiSessionSummary
import app.quipo.ai.model.AiSettings
import app.quipo.ai.model.AiTurnEvent
import app.quipo.ai.model.AiTurnHandle
import app.quipo.ai.model.AiTurnListener
import app.quipo.ai.model.ConnectionTestResult
import app.quipo.ai.model.PendingImage
import app.quipo.ai.provider.AiImagePreparer
import app.quipo.ai.provider.AiProvider
import app.quipo.ai.provider.CancelFlag
import app.quipo.ai.provider.DeepSeekProvider
import app.quipo.ai.provider.ProviderException
import app.quipo.ai.store.AiCredentialStore
import app.quipo.ai.store.AiSessionStore
import app.quipo.ai.store.AiSettingsStore
import app.quipo.ai.store.DpapiCredentialStore
import app.quipo.ai.tool.AiToolExecutor
import java.io.File
import java.time.ZoneId
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * 内置 AI 助手的后端门面：设置、Key、会话、图片与后台回合。
 *
 * 线程模型：
 * - [sendMessage]/[retry] 立即返回 [AiTurnHandle]，回合在单线程 executor 中串行执行；
 * - [AiTurnListener] 的所有回调都在该后台线程触发，UI 需自行切回主线程；
 * - [cancel] 可从任意线程调用，[close] 取消所有在途请求并关闭 executor。
 *
 * 桌面端最小用法：
 * ```
 * val runtime = AiRuntime(dataDir, McpHostAiToolExecutor(mcpHost))
 * ```
 */
class AiRuntime(
    dataDir: File,
    private val toolExecutor: AiToolExecutor,
    private val provider: AiProvider = DeepSeekProvider(),
    private val credentialStore: AiCredentialStore =
        DpapiCredentialStore(File(dataDir, "ai/credentials")),
    private val sessionStore: AiSessionStore = AiSessionStore(File(dataDir, "ai")),
    private val settingsStore: AiSettingsStore = AiSettingsStore(File(dataDir, "ai/settings.json")),
    private val nowProvider: () -> Long = { System.currentTimeMillis() },
    private val zoneProvider: () -> ZoneId = { ZoneId.systemDefault() }
) : AutoCloseable {

    /** V1 固定的服务商/模型描述。 */
    val preset: AiProviderPreset get() = provider.preset

    private val lock = Any()
    private var settings: AiSettings = settingsStore.load().copy(
        providerId = provider.preset.id,
        modelId = provider.preset.modelId
    )
    private val imagePreparer = AiImagePreparer()
    private val active = ConcurrentHashMap<String, CancelFlag>()
    private val threadIndex = AtomicInteger()

    @Volatile
    private var closed = false

    private val executor: ExecutorService = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "ai-turn-${threadIndex.incrementAndGet()}").apply { isDaemon = true }
    }

    private val runner = AgentRunner(
        provider = provider,
        toolExecutor = toolExecutor,
        sessionStore = sessionStore,
        imageLoader = { ref -> sessionStore.imageFile(ref)?.let { runCatching { it.readBytes() }.getOrNull() } },
        nowProvider = nowProvider,
        zoneProvider = zoneProvider
    )

    // ------------------------------------------------------------------
    // 设置 / Key
    // ------------------------------------------------------------------

    fun settings(): AiSettings = synchronized(lock) { settings }

    /**
     * 保存设置并立即生效于之后的新回合。
     *
     * V1 服务商与模型固定，传入的 [AiSettings.providerId]/[AiSettings.modelId] 会被
     * 归一化为当前 preset，避免 UI 误改。
     */
    fun updateSettings(newSettings: AiSettings): Result<AiSettings> {
        checkOpen()
        val normalized = newSettings.copy(
            providerId = preset.id,
            modelId = preset.modelId
        )
        return try {
            settingsStore.save(normalized)
            synchronized(lock) { settings = normalized }
            Result.success(normalized)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    fun hasApiKey(): Boolean = credentialStore.has(preset.id)

    /** 形如 `sk-…abcd`；没有 Key 时为空串。绝不返回完整 Key。 */
    fun maskedApiKey(): String {
        val key = credentialStore.load(preset.id) ?: return ""
        if (key.length <= 4) return "…"
        val prefix = if (key.startsWith("sk-") && key.length > 8) key.take(3) else key.take(2)
        return "$prefix…${key.takeLast(4)}"
    }

    fun saveApiKey(raw: String): Result<Unit> {
        checkOpen()
        val key = raw.trim()
        if (key.isEmpty()) {
            return Result.failure(IllegalArgumentException("API Key 不能为空"))
        }
        return try {
            credentialStore.save(preset.id, key)
            Result.success(Unit)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    fun clearApiKey(): Result<Unit> = try {
        credentialStore.clear(preset.id)
        Result.success(Unit)
    } catch (e: Exception) {
        Result.failure(e)
    }

    /**
     * 用 `GET /models` + `GET /user/balance` 测试连接（不产生 token 费用）。
     * [apiKeyOverride] 用于配置页尚未保存的 Key。
     */
    fun testConnection(apiKeyOverride: String? = null): ConnectionTestResult {
        val key = apiKeyOverride?.trim()?.takeIf { it.isNotEmpty() }
            ?: credentialStore.load(preset.id)
            ?: return ConnectionTestResult(false, "请先填写 API Key")
        return try {
            provider.testConnection(key)
        } catch (e: ProviderException) {
            ConnectionTestResult(false, e.userMessage)
        } catch (_: Exception) {
            ConnectionTestResult(false, "连接测试失败：发生未预期的错误，请稍后重试")
        }
    }

    // ------------------------------------------------------------------
    // 会话
    // ------------------------------------------------------------------

    fun listSessions(): List<AiSessionSummary> = sessionStore.list()

    fun loadSession(id: String): AiSession? = sessionStore.load(id)

    fun deleteSession(id: String): Boolean = sessionStore.delete(id)

    fun clearSessions(): Boolean = sessionStore.clear()

    fun createSession(): AiSession {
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

    fun imageFile(ref: AiImageRef): File? = sessionStore.imageFile(ref)

    // ------------------------------------------------------------------
    // 回合
    // ------------------------------------------------------------------

    /**
     * 追加用户消息并开始一个后台回合。
     *
     * [permission]/[thinkingEnabled] 为 null 时使用当前设置。图片在进入会话前会校验
     * 格式/大小并压缩；每消息最多 4 张。返回的句柄可随时 [AiTurnHandle.cancel]。
     */
    fun sendMessage(
        sessionId: String?,
        userText: String,
        images: List<PendingImage> = emptyList(),
        permission: AiPermission? = null,
        thinkingEnabled: Boolean? = null,
        listener: AiTurnListener
    ): AiTurnHandle {
        checkOpen()
        if (userText.isBlank() && images.isEmpty()) {
            throw IllegalArgumentException("消息不能为空")
        }
        if (images.size > 4) throw IllegalArgumentException("每条消息最多 4 张图片")
        val session = if (sessionId == null) {
            createSession()
        } else {
            sessionStore.load(sessionId) ?: throw IllegalArgumentException("会话不存在")
        }
        val prepared = images.map { imagePreparer.prepare(it.bytes) }
        val refs = prepared.map {
            sessionStore.saveImage(it.mediaType, it.bytes, it.width, it.height)
        }
        val now = nowProvider()
        val firstUser = session.entries.none { it is AiEntry.User }
        val entry = AiEntry.User(
            id = UUID.randomUUID().toString(),
            at = now,
            text = userText,
            images = refs,
            timeContext = SystemPrompt.dynamic(now, zoneProvider())
        )
        val updated = session.copy(
            title = if (firstUser) titleFor(userText, images.isNotEmpty()) else session.title,
            updatedAt = now,
            entries = session.entries + entry
        )
        sessionStore.save(updated)
        val effectivePermission = permission ?: settings().permission
        val effectiveThinking = thinkingEnabled ?: settings().defaultThinkingEnabled
        return startTurn(updated.id, effectivePermission, effectiveThinking, listener, retry = false)
    }

    /**
     * 从当前已持久化的 entries 继续（不追加用户消息、不重放已记录工具）。
     * 若最后一条是完整 assistant，则回合只返回「无需重试」。
     */
    fun retry(
        sessionId: String,
        permission: AiPermission? = null,
        thinkingEnabled: Boolean? = null,
        listener: AiTurnListener
    ): AiTurnHandle {
        checkOpen()
        val session = sessionStore.load(sessionId) ?: throw IllegalArgumentException("会话不存在")
        val effectivePermission = permission ?: settings().permission
        val effectiveThinking = thinkingEnabled ?: settings().defaultThinkingEnabled
        return startTurn(session.id, effectivePermission, effectiveThinking, listener, retry = true)
    }

    /** 取消指定会话的在途回合；没有在途回合时返回 false。 */
    fun cancel(sessionId: String): Boolean {
        val flag = active[sessionId] ?: return false
        flag.cancel()
        return true
    }

    override fun close() {
        if (closed) return
        closed = true
        active.values.forEach { it.cancel() }
        executor.shutdownNow()
        runCatching { executor.awaitTermination(2, TimeUnit.SECONDS) }
    }

    // ------------------------------------------------------------------
    // 内部
    // ------------------------------------------------------------------

    private fun startTurn(
        sessionId: String,
        permission: AiPermission,
        thinkingEnabled: Boolean,
        listener: AiTurnListener,
        retry: Boolean
    ): AiTurnHandle {
        checkOpen()
        val flag = CancelFlag()
        val previous = active.putIfAbsent(sessionId, flag)
        if (previous != null) {
            // 同一会话同时只允许一个回合；旧回合先取消，新回合继续。
            previous.cancel()
            active[sessionId] = flag
        }
        val handle = AiTurnHandle { flag.cancel() }
        try {
            executor.execute {
                try {
                    val key = credentialStore.load(preset.id)
                    if (key.isNullOrBlank()) {
                        val session = sessionStore.load(sessionId) ?: return@execute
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
                        emit(listener, AiTurnEvent.SessionOpened(updated))
                        emit(
                            listener,
                            AiTurnEvent.TurnFinished(
                                session = updated,
                                error = "请先配置 DeepSeek API Key",
                                retryable = false
                            )
                        )
                    } else {
                        try {
                            runner.run(
                                sessionId = sessionId,
                                apiKey = key,
                                permission = permission,
                                thinkingEnabled = thinkingEnabled,
                                cancel = flag,
                                listener = listener,
                                retry = retry
                            )
                        } catch (_: Exception) {
                            // AgentRunner 已处理可预期错误；这里是最后一道防线，避免 UI 永远等不到结束事件。
                            sessionStore.load(sessionId)?.let { session ->
                                emit(
                                    listener,
                                    AiTurnEvent.TurnFinished(
                                        session = session,
                                        error = "AI 处理失败，请稍后重试"
                                    )
                                )
                            }
                        }
                    }
                } finally {
                    active.remove(sessionId, flag)
                }
            }
        } catch (e: Exception) {
            active.remove(sessionId, flag)
            throw e
        }
        return handle
    }

    private fun emit(listener: AiTurnListener, event: AiTurnEvent) {
        runCatching { listener.onEvent(event) }
    }

    private fun titleFor(text: String, hasImages: Boolean): String {
        val normalized = text.trim().replace(Regex("\\s+"), " ")
        if (normalized.isEmpty()) return if (hasImages) "图片对话" else "新对话"
        return if (normalized.length <= 20) normalized else normalized.take(20) + "…"
    }

    private fun checkOpen() {
        check(!closed) { "AI 运行时已关闭" }
    }
}
