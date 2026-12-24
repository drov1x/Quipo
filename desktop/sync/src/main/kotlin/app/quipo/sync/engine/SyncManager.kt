package app.quipo.sync.engine

import app.quipo.sync.lan.LanAddress
import app.quipo.sync.lan.LanPairResult
import app.quipo.sync.lan.LanPeerStore
import app.quipo.sync.lan.LanSyncClient
import app.quipo.sync.lan.LanSyncHost
import app.quipo.sync.lan.LanSyncServer
import app.quipo.sync.lan.MdnsService
import app.quipo.sync.lan.WhiteNoiseResourceClient
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

/**
 * 同步的总门面：把「设置 / 共享目录 / 局域网服务端 / 已配对设备 / 定时循环 / 最近结果」
 * 收在一个对象里，UI 和 CLI 只跟它打交道，不直接碰引擎、存储或传输细节。
 *
 * 生命周期：`start()` 启动局域网监听与定时循环（如果启用）；`close()` 停止。
 * 所有状态通过 [status] 快照读取，UI 轮询即可，不依赖协程/StateFlow。
 */
class SyncManager(
    private val backend: SyncBackend,
    private val engine: SyncEngine,
    private val dataDir: File,
    private val lanPort: Int = LAN_PORT,
    private val mdnsConfig: MdnsService.MdnsConfig = MdnsService.MdnsConfig(),
    /** 自动同步全量轮次间隔；测试用大间隔可保留「自动同步开启」语义但排除 15 秒轮次干扰。 */
    private val autoIntervalMs: Long = DEFAULT_INTERVAL_MS,
    /**
     * mDNS 发现来源；null 时读真实 [mdns]。测试可注入固定列表来验证自动恢复，
     * 不必依赖真实组播/多网卡。
     */
    private val discoveredPeerProvider: (() -> List<MdnsService.DiscoveredPeer>)? = null
) : AutoCloseable {

    companion object {
        const val STATE_ENABLED = "sync_enabled"
        const val STATE_AUTO = "sync_auto"
        const val STATE_INSTANT = "sync_instant"
        const val STATE_LAN = "sync_lan_enabled"
        const val STATE_SHARED_DIR = "sync_shared_dir"
        const val STATE_SCOPE_PREFIX = "sync_scope_"
        /** settings 范围历史上无实体却被默认关闭；只规范化一次，之后尊重内部显式值。 */
        const val STATE_SCOPE_DEFAULTS_NORMALIZED = "sync_scope_defaults_normalized_v2"
        const val STATE_LAST_AT = "sync_last_at"
        const val STATE_LAST_MSG = "sync_last_msg"
        const val STATE_LAST_ERR = "sync_last_err"
        const val STATE_MDNS_ERR = "sync_mdns_err"
        const val DEFAULT_INTERVAL_MS = 15_000L
        const val INITIAL_SYNC_DELAY_MS = 800L
        const val INSTANT_DEBOUNCE_MS = 700L
        /** 收到其它设备的新远端 op 后，多久发起一轮中转（合并同批到达的多个请求）。 */
        const val RELAY_DEBOUNCE_MS = 120L
        const val INSTANT_RETRY_MS = 300L
        const val LAN_PORT = 45871
    }

    data class PeerView(
        val deviceId: String,
        val name: String,
        val address: String
    )

    data class Status(
        val enabled: Boolean,
        val autoSync: Boolean,
        val instantSync: Boolean,
        val lanEnabled: Boolean,
        val scopes: Set<String>,
        val sharedDir: String,
        val deviceId: String,
        val deviceName: String,
        val port: Int,
        val addresses: List<String>,
        val mdnsRunning: Boolean,
        val mdnsError: String,
        val nearby: List<PeerView>,
        /**
         * 已配对设备在 mDNS 里以「不同地址」出现时的提示（自动恢复尚未完成：没试过或探测失败）。
         *
         * 地址不会仅凭 mDNS 改写：自动恢复要先通过空 body `/sync` 的 HMAC 认证探测；
         * 探测失败时这里提示，用户可在 UI 手动确认（兜底）；恢复成功后地址一致，提示自然消失。
         */
        val peerAddressHints: List<PeerView>,
        val pairCode: String?,
        val pairCodeRemainingMs: Long,
        /** 配对码到期时间（毫秒）；UI 用它做本地倒计时，避免整页每 400ms 重组。 */
        val pairCodeExpiresAt: Long?,
        val peers: List<PeerView>,
        val syncing: Boolean,
        val serverRunning: Boolean,
        val lastSyncAt: Long,
        val lastMessage: String,
        val lastError: String
    )

    data class Outcome(
        val ok: Boolean,
        val message: String,
        val sentOps: Int = 0,
        val applied: Int = 0,
        val rejected: Int = 0,
        val peersOk: Int = 0,
        val peersFailed: Int = 0
    )

    private val lock = Any()
    private val peerFile = File(dataDir, "lan-pair.json")
    private val peerStore = LanPeerStore(peerFile)
    private val sharedDirFile = File(dataDir, "syncshare")
    private val sharedDir = SharedDirSync(engine, backend) { scopes() }

    /**
     * 白噪音资源客户端（PC → 手机素材管理）。懒创建、绑定同一个 [peerStore]；
     * 不参与现有同步的初始化顺序，也不改变同步行为。
     */
    private val whiteNoiseClientLazy: WhiteNoiseResourceClient by lazy {
        WhiteNoiseResourceClient(peerStore = peerStore, localDeviceId = backend.deviceId)
    }

    private var server: LanSyncServer? = null
    private var client: LanSyncClient? = null
    private var mdns: MdnsService? = null
    private var scheduler: ScheduledExecutorService? = null
    private var instantExecutor: ScheduledExecutorService? = null
    private val instantLock = Any()
    private var instantPending = false
    /** 本机改动待发：必须发给所有已配对设备。 */
    private var pendingLocal = false
    /** 中转来源未知/多来源：不确定谁已拥有新 op，广播给所有已配对设备最稳。 */
    private var pendingRelayAll = false
    /** 本轮中转需要排除的单来源设备号；仅一个来源时排除它（它刚发来 bundle，无需回推）。 */
    private val pendingRelayOrigins = LinkedHashSet<String>()
    private var localHookInstalled = false
    @Volatile
    private var syncing = false
    @Volatile
    private var started = false

    init {
        // 旧版本 settings 范围没有任何实体，历史 false 不代表有效用户意图：升级时一次性改 true。
        // 标记之后不再覆盖，避免把未来的显式配置反复改回去。
        synchronized(lock) {
            if (backend.getState(STATE_SCOPE_DEFAULTS_NORMALIZED) != "1") {
                val key = STATE_SCOPE_PREFIX + SyncScopes.SETTINGS
                if (backend.getState(key) == "0") backend.setState(key, "1")
                backend.setState(STATE_SCOPE_DEFAULTS_NORMALIZED, "1")
            }
        }
    }

    /** 远端数据被应用后回调（UI 用来刷新列表）；可能从同步线程/局域网线程触发。 */
    @Volatile
    var onDataChanged: (() -> Unit)? = null

    private val host = object : LanSyncHost {
        override fun deviceId(): String = backend.deviceId

        override fun deviceName(): String = backend.deviceName

        override fun applyIncomingBundle(zip: ByteArray): Int {
            val r = try {
                engine.applyBundleBytes(zip)
            } catch (e: IllegalArgumentException) {
                // 包本身非法（坏 zip / 高版本 / CHECKSUM 不符）：跳过并正常应答，和 Android 行为一致
                backend.setState(STATE_LAST_ERR, "忽略非法同步包：${e.message ?: "解析失败"}")
                return 0
            } catch (e: java.io.IOException) {
                backend.setState(STATE_LAST_ERR, "忽略无法读取的同步包：${e.message ?: "IO 错误"}")
                return 0
            }
            // 收到远端包后（尤其对端刚做过快照、历史变短时）先做一次「强阈值」压实，
            // 让紧接着的回包不再带着 PC 旧历史，避免把对端刚删掉的旧 op 灌回去。
            runCatching { engine.snapshotIfNeeded(force = true) }
            if (r.applied > 0) {
                backend.setState(SharedDirSync.STATE_RELAY_PENDING, "1")
                runCatching { onDataChanged?.invoke() }
            }
            return r.applied
        }

        override fun buildOutgoingBundle(): ByteArray? {
            runCatching { engine.rebaselineMissing(scopes()) }
            return engine.buildOutgoingBytes(scopes())
        }

        override fun onApplied(applied: Int, originDeviceId: String?) {
            if (applied > 0) {
                backend.setState(SharedDirSync.STATE_RELAY_PENDING, "1")
                runCatching { onDataChanged?.invoke() }
                // PC 是 A/B 之间的共同节点：应用了对端的新 op 后立刻中转给其它已配对设备，
                // 不能等 15 秒全量轮次。服务端来源=请求方，客户端来源=响应方。
                onRemoteApplied(originDeviceId)
            }
        }
    }

    // ---------------- 设置 ----------------

    private fun boolState(key: String, default: Boolean): Boolean {
        val raw = backend.getState(key) ?: return default
        return raw == "1"
    }

    // 默认关闭：首次使用由用户在「同步设置」里明确开启（开启后会监听 45871 并写共享目录）；
    // 自动同步与局域网监听在启用后默认打开，可分别关闭。
    fun isEnabled(): Boolean = boolState(STATE_ENABLED, false)

    fun isAutoSync(): Boolean = boolState(STATE_AUTO, true)

    /** 即时同步：本机改动后约 0.7 秒推送到已配对局域网设备（不读共享目录）。默认开。 */
    fun isInstantSync(): Boolean = boolState(STATE_INSTANT, true)

    fun isLanEnabled(): Boolean = boolState(STATE_LAN, true)

    fun scopes(): Set<String> {
        val out = LinkedHashSet<String>()
        SyncScopes.ALL.forEach { scope ->
            if (boolState(STATE_SCOPE_PREFIX + scope, true)) out += scope
        }
        return out
    }

    fun sharedDirPath(): String =
        backend.getState(STATE_SHARED_DIR)?.takeIf { it.isNotBlank() }?.let { File(it).absolutePath }
            ?: sharedDirFile.absolutePath

    fun setEnabled(on: Boolean) = synchronized(lock) {
        backend.setState(STATE_ENABLED, if (on) "1" else "0")
        if (on) {
            if (started) {
                installLocalHook()
                if (isLanEnabled()) startServerLocked()
                if (isAutoSync()) scheduleLocked()
            }
        } else {
            uninstallLocalHook()
            clearInstantPending()
            stopNetworkLocked()
        }
        Unit
    }

    fun setAutoSync(on: Boolean) = synchronized(lock) {
        backend.setState(STATE_AUTO, if (on) "1" else "0")
        if (!on) clearInstantPending()
        if (started && on) scheduleLocked() else stopSchedulerLocked()
        Unit
    }

    fun setInstantSync(on: Boolean) = synchronized(lock) {
        backend.setState(STATE_INSTANT, if (on) "1" else "0")
        if (!on) clearInstantPending()
        Unit
    }

    fun setLanEnabled(on: Boolean) = synchronized(lock) {
        backend.setState(STATE_LAN, if (on) "1" else "0")
        if (!on) clearInstantPending()
        if (started) {
            if (on && isEnabled()) startServerLocked() else stopServerLocked()
            client = null
        }
        Unit
    }

    fun setScope(scope: String, on: Boolean) {
        if (scope !in SyncScopes.ALL) return
        synchronized(lock) { backend.setState(STATE_SCOPE_PREFIX + scope, if (on) "1" else "0") }
    }

    fun setSharedDir(path: String) = synchronized(lock) {
        val cleaned = path.trim()
        backend.setState(STATE_SHARED_DIR, cleaned)
        if (cleaned.isNotEmpty()) runCatching { File(cleaned).mkdirs() }
        Unit
    }

    fun setDeviceName(name: String): String {
        val trimmed = name.trim().take(20)
        if (trimmed.isNotEmpty()) {
            backend.setDeviceName(trimmed)
            peerStore.setLocalDeviceName(trimmed)
        }
        return trimmed.ifEmpty { backend.deviceName }
    }

    // ---------------- 生命周期 ----------------

    fun start() = synchronized(lock) {
        if (started) return
        started = true
        ensureInstantExecutor()
        peerStore.setLocalDeviceName(backend.deviceName)
        if (isEnabled()) {
            installLocalHook()
            if (isLanEnabled()) startServerLocked()
            if (isAutoSync()) scheduleLocked()
        }
    }

    private fun startServerLocked() {
        if (server?.isRunning == true) return
        runCatching {
            val s = LanSyncServer(host = host, peerStore = peerStore, port = lanPort)
            s.start()
            server = s
            peerStore.setLocalDeviceName(backend.deviceName)
            client = LanSyncClient(
                peerStore = peerStore,
                host = host,
                localPort = s.port
            )
            startMdnsLocked(s.port)
            backend.setState(STATE_LAST_ERR, "")
        }.onFailure { e ->
            runCatching { mdns?.stop() }
            mdns = null
            server = null
            client = null
            backend.setState(STATE_LAST_ERR, "局域网监听启动失败：${e.message ?: e.javaClass.simpleName}")
        }
    }

    private fun stopServerLocked() {
        runCatching { mdns?.stop() }
        mdns = null
        runCatching { server?.stop() }
        server = null
        client = null
    }

    private fun startMdnsLocked(serverPort: Int) {
        runCatching { mdns?.stop() }
        mdns = null
        backend.setState(STATE_MDNS_ERR, "")
        runCatching {
            val service = MdnsService(
                deviceId = backend.deviceId,
                deviceName = { backend.deviceName },
                port = serverPort,
                config = mdnsConfig,
                onPeer = { peer ->
                    // 注意：mDNS 未鉴权，绝不在这里自动改写已配对设备地址。
                    // 新地址只在同步失败时作为候选，交给 LanSyncClient.syncViaDiscovered()：
                    // 先发空 body 的 /sync 做 HMAC + 设备号认证，通过后才更新地址并正式同步。
                    // 认证失败则保留原地址，只通过 status().peerAddressHints 提示，
                    // 由用户在 UI 明确确认后调用 confirmPeerAddress() 兜底。
                    // 这里保留回调只是为了未来做审计/日志。
                }
            )
            if (service.start()) {
                mdns = service
            } else {
                backend.setState(STATE_MDNS_ERR, "mDNS 广播启动失败：${service.lastError ?: "未知错误"}")
            }
        }.onFailure { e ->
            backend.setState(STATE_MDNS_ERR, "mDNS 广播启动失败：${e.message ?: e.javaClass.simpleName}")
        }
    }

    private fun stopNetworkLocked() {
        stopSchedulerLocked()
        stopServerLocked()
        clearInstantPending()
    }

    private fun scheduleLocked() {
        stopSchedulerLocked()
        val exec = Executors.newSingleThreadScheduledExecutor { r ->
            Thread(r, "quipo-sync").apply { isDaemon = true }
        }
        scheduler = exec
        exec.scheduleWithFixedDelay(
            { runCatching { syncNow() } },
            INITIAL_SYNC_DELAY_MS,
            autoIntervalMs,
            TimeUnit.MILLISECONDS
        )
    }

    private fun stopSchedulerLocked() {
        runCatching { scheduler?.shutdownNow() }
        scheduler = null
    }

    override fun close() {
        started = false
        synchronized(lock) {
            uninstallLocalHook()
            stopNetworkLocked()
            runCatching { instantExecutor?.shutdownNow() }
            instantExecutor = null
        }
    }

    // ---------------- 即时同步（本地改动 → 约 0.7s 推送到已配对局域网设备） ----------------

    private fun ensureInstantExecutor() {
        if (instantExecutor?.isShutdown == true) instantExecutor = null
        if (instantExecutor == null) {
            instantExecutor = Executors.newSingleThreadScheduledExecutor { r ->
                Thread(r, "quipo-sync-instant").apply { isDaemon = true }
            }
        }
    }

    private fun installLocalHook() {
        if (localHookInstalled) return
        engine.onLocalChange = { onLocalDataChanged() }
        localHookInstalled = true
    }

    private fun uninstallLocalHook() {
        if (!localHookInstalled) return
        engine.onLocalChange = null
        localHookInstalled = false
    }

    private fun clearInstantPending() {
        synchronized(instantLock) {
            instantPending = false
            pendingLocal = false
            pendingRelayAll = false
            pendingRelayOrigins.clear()
        }
    }

    private fun instantAllowed(): Boolean =
        isEnabled() && isAutoSync() && isInstantSync() && isLanEnabled()

    private data class InstantRequest(
        val local: Boolean,
        val hadRelay: Boolean,
        val relayAll: Boolean,
        val origins: Set<String>
    )

    /**
     * 本机改动：约 700ms 防抖后推给所有已配对设备。
     * 若已有中转/即时轮次排在前面，把「本地改动」并进那一轮；该轮会发给所有设备。
     */
    private fun onLocalDataChanged() {
        if (!instantAllowed()) return
        if (peerStore.peers().isEmpty()) return
        synchronized(instantLock) {
            pendingLocal = true
            if (instantPending) return
            instantPending = true
        }
        scheduleInstant(INSTANT_DEBOUNCE_MS)
    }

    /**
     * 收到其它设备的新远端 op：约 120ms 后中转给其它已配对设备（不读共享目录）。
     *
     * - 单来源：排除来源设备（它刚发来/回过 bundle，已拥有这些 op）；只有它一台时无需回推。
     * - 多个来源在防抖窗口内同时到达，或来源未知：广播给全部已配对设备——宁可多一次空同步，
     *   也不能因为同时互推而漏掉交叉数据。
     * - 和本地改动共用同一把 `instantPending` 与 `syncing` 串行；忙则 300ms 后重试。
     */
    private fun onRemoteApplied(originDeviceId: String?) {
        if (!instantAllowed()) return
        if (peerStore.peers().isEmpty()) return
        synchronized(instantLock) {
            if (originDeviceId == null) pendingRelayAll = true else pendingRelayOrigins += originDeviceId
            if (instantPending) return
            instantPending = true
        }
        scheduleInstant(RELAY_DEBOUNCE_MS)
    }

    private fun scheduleInstant(delayMs: Long) {
        val exec = instantExecutor ?: return
        if (exec.isShutdown) return
        runCatching { exec.schedule({ runInstantRound() }, delayMs, TimeUnit.MILLISECONDS) }
    }

    /**
     * 即时/中转轮次：只走已配对局域网设备，不读共享目录。
     *
     * - 本地改动 700ms 防抖、远端中转 120ms 防抖；同批请求合并；
     * - 本地改动轮次发给所有设备；纯中转单来源时排除来源，多来源/未知来源时全发；
     * - 只尝试一次：失败后不自动重试，靠下一次改动/中转 / 15 秒全量轮次 / 对端主动请求补发；
     * - 若刚好有其它同步在跑（`syncing`），说明这一轮还没真正发出，保留需求并 300ms 后重试；
     * - 该轮若拉到对端新 op，`applied > 0` 走 `onDataChanged` 刷新界面，并再次触发中转传播。
     */
    private fun runInstantRound() {
        val req = synchronized(instantLock) {
            if (!instantPending && !pendingLocal && !pendingRelayAll && pendingRelayOrigins.isEmpty()) {
                return
            }
            val local = pendingLocal
            val hadRelay = pendingRelayAll || pendingRelayOrigins.isNotEmpty()
            val relayAll = pendingRelayAll || pendingRelayOrigins.size > 1
            val origins = pendingRelayOrigins.toSet()
            instantPending = false
            pendingLocal = false
            pendingRelayAll = false
            pendingRelayOrigins.clear()
            InstantRequest(local, hadRelay, relayAll, origins)
        }
        if (!instantAllowed()) return
        val peers = peerStore.peers()
        if (peers.isEmpty()) return
        val onlyPeerIds: Set<String>? = when {
            req.local -> null // 本机改动要所有人看到
            !req.hadRelay -> null
            req.relayAll -> null
            req.origins.size > 1 -> null
            else -> peers.map { it.deviceId }.filter { it !in req.origins }.toSet()
        }
        // 纯中转且只有来源这一台设备：来源刚发来/回过 bundle，已经是最新，不需要回推
        if (onlyPeerIds != null && onlyPeerIds.isEmpty()) return
        val outcome = runSync(includeSharedDir = false, onlyPeerIds = onlyPeerIds)
        if (outcome == null) {
            // 被占用：这一轮没有真正执行，恢复需求稍后重试（新触发会合并进来）
            synchronized(instantLock) {
                if (req.local) pendingLocal = true
                if (req.hadRelay) {
                    if (req.relayAll) pendingRelayAll = true
                    pendingRelayOrigins += req.origins
                }
                instantPending = true
            }
            scheduleInstant(INSTANT_RETRY_MS)
        }
    }

    // ---------------- 状态 ----------------

    fun status(): Status {
        val srv = synchronized(lock) { server }
        val mdnsSvc = synchronized(lock) { mdns }
        val port = srv?.port ?: lanPort
        val allAddresses = runCatching {
            LanAddress.localIpv4Addresses().map { "${it}:$port" }
        }.getOrDefault(emptyList())
        // 169.254 是链路本地地址，基本不可达；有局域网地址时优先展示/广播它们
        val addresses = allAddresses
            .filter { !it.startsWith("169.254.") && !it.startsWith("127.") }
            .ifEmpty { allAddresses }
        val discovered = runCatching { mdnsSvc?.discovered().orEmpty() }.getOrDefault(emptyList())
        val peerViews = peerStore.peers().map { PeerView(it.deviceId, it.name.ifBlank { it.deviceId }, it.address) }
        val pairedIds = peerViews.map { it.deviceId }.toSet()
        val discoveredById = discovered.associateBy { it.deviceId }
        val addressHints = peerViews.mapNotNull { peer ->
            val seen = discoveredById[peer.deviceId] ?: return@mapNotNull null
            if (LanAddress.sameEndpoint(seen.address, peer.address)) null
            else PeerView(peer.deviceId, seen.name.ifBlank { peer.name }, seen.address)
        }
        return Status(
            enabled = isEnabled(),
            autoSync = isAutoSync(),
            instantSync = isInstantSync(),
            lanEnabled = isLanEnabled(),
            scopes = scopes(),
            sharedDir = sharedDirPath(),
            deviceId = backend.deviceId,
            deviceName = backend.deviceName,
            port = port,
            addresses = addresses,
            mdnsRunning = mdnsSvc?.isRunning == true,
            mdnsError = backend.getState(STATE_MDNS_ERR).orEmpty(),
            nearby = discovered.filter { it.deviceId !in pairedIds }
                .map { PeerView(it.deviceId, it.name.ifBlank { it.deviceId }, it.address) },
            peerAddressHints = addressHints,
            pairCode = srv?.currentPairCode(),
            pairCodeRemainingMs = srv?.pairCodeRemainingMs() ?: 0L,
            pairCodeExpiresAt = srv?.pairCodeExpiresAt(),
            peers = peerViews,
            syncing = syncing,
            serverRunning = srv?.isRunning == true,
            lastSyncAt = backend.getState(STATE_LAST_AT)?.toLongOrNull() ?: 0L,
            lastMessage = backend.getState(STATE_LAST_MSG).orEmpty(),
            lastError = backend.getState(STATE_LAST_ERR).orEmpty()
        )
    }

    // ---------------- 同步 ----------------

    /**
     * 同步一次：共享目录 + 所有已配对设备。同步执行（CLI/测试/按钮都可用）。
     *
     * 若已有同步在跑，返回 `正在同步中`；即时同步用 [runSync] 的 null 返回值区分「被占用」。
     */
    fun syncNow(): Outcome =
        runSync(includeSharedDir = true) ?: Outcome(ok = false, message = "正在同步中")

    /** 当前 mDNS 发现列表；测试可注入 [discoveredPeerProvider]。只在锁内取服务引用，网络调用在锁外。 */
    private fun discoveredPeers(): List<MdnsService.DiscoveredPeer> =
        runCatching {
            discoveredPeerProvider?.invoke()
                ?: synchronized(lock) { mdns }?.discovered().orEmpty()
        }.getOrDefault(emptyList())

    /**
     * 真正执行一轮同步。`includeSharedDir=false` 用于即时同步（只走已配对局域网设备）。
     * @param onlyPeerIds 非 null 时只同步这些设备（中转时用于排除单一来源）；null 表示全部已配对设备。
     * @return null 表示已有同步在跑、本轮未执行；其它情况返回 Outcome（含失败）。
     */
    private fun runSync(includeSharedDir: Boolean, onlyPeerIds: Set<String>? = null): Outcome? {
        if (!isEnabled()) return Outcome(ok = false, message = "同步已关闭")
        synchronized(lock) {
            if (syncing) return null
            syncing = true
        }
        return try {
            var sent = 0
            var applied = 0
            var rejected = 0
            var sharedFailed = false
            val messages = ArrayList<String>()
            runCatching { engine.rebaselineMissing(scopes()) }
            // 每天首次检查 + 历史达到当前状态 2 倍时的强阈值压实：全量/即时/中转轮次前先压实，
            // 既控制本机日志，也让本轮发出的全量包不带旧历史。
            runCatching { engine.snapshotIfNeeded(force = true) }

            // 共享目录（即时同步不读共享目录，和 Android 的即时推送一致）
            if (includeSharedDir) {
                val dir = File(sharedDirPath())
                runCatching { sharedDir.sync(dir) }
                    .onSuccess {
                        sent += it.sentOps
                        applied += it.applied
                        rejected += it.rejected
                        if (it.message != "没有需要交换的内容") messages += it.message
                    }
                    .onFailure {
                        sharedFailed = true
                        messages += "共享目录失败：${it.message}"
                    }
            }

            // 已配对设备
            var peersOk = 0
            var peersFailed = 0
            val cl = synchronized(lock) { client }
            if (cl != null) {
                val peers = peerStore.peers().let { all ->
                    if (onlyPeerIds == null) all else all.filter { it.deviceId in onlyPeerIds }
                }
                peers.forEach { peer ->
                    var r = cl.sync(peer)
                    var recoveredAddress: String? = null
                    if (!r.ok) {
                        // 旧地址不可达时，用 mDNS 发现到的同设备号新地址尝试一次自动恢复。
                        // mDNS 未鉴权，候选地址只有通过空 body /sync 的 HMAC 认证后才会被采用；
                        // 多个候选只试最新的一个，避免攻击者注入大量条目导致重试风暴。
                        val candidate = discoveredPeers()
                            .filter { it.deviceId == peer.deviceId && !LanAddress.sameEndpoint(it.address, peer.address) }
                            .maxByOrNull { it.lastSeen }
                        if (candidate != null) {
                            val firstFailure = r
                            val recovery = cl.syncViaDiscovered(peer, candidate.address)
                            if (recovery.ok) {
                                r = recovery
                                recoveredAddress = candidate.address
                            } else {
                                r = firstFailure.copy(
                                    message = "${firstFailure.message ?: firstFailure.status.name}；" +
                                        "新地址 ${candidate.address} 自动恢复失败：${recovery.message ?: recovery.status.name}"
                                )
                            }
                        }
                    }
                    if (r.ok) {
                        peersOk++
                        applied += r.applied
                        if (recoveredAddress != null) {
                            messages += "${peer.name.ifBlank { peer.deviceId }} 已自动更新局域网地址为 $recoveredAddress"
                        }
                        if (r.applied > 0) {
                            backend.setState(SharedDirSync.STATE_RELAY_PENDING, "1")
                            messages += "${peer.name.ifBlank { peer.deviceId }} 应用 ${r.applied} 条"
                        }
                    } else {
                        peersFailed++
                        messages += "${peer.name.ifBlank { peer.deviceId }} 失败：${r.message ?: r.status.name}"
                    }
                }
            }
            val message = messages.joinToString("；").ifEmpty { "没有需要交换的内容" }
            val ok = !sharedFailed && peersFailed == 0
            val now = System.currentTimeMillis()
            backend.setState(STATE_LAST_AT, now.toString())
            backend.setState(STATE_LAST_MSG, message)
            backend.setState(STATE_LAST_ERR, if (ok) "" else message)
            if (applied > 0) runCatching { onDataChanged?.invoke() }
            return Outcome(
                ok = ok,
                message = message,
                sentOps = sent,
                applied = applied,
                rejected = rejected,
                peersOk = peersOk,
                peersFailed = peersFailed
            )
        } catch (t: Throwable) {
            val msg = t.message ?: t.javaClass.simpleName
            backend.setState(STATE_LAST_ERR, msg)
            backend.setState(STATE_LAST_MSG, "同步失败：$msg")
            Outcome(ok = false, message = "同步失败：$msg")
        } finally {
            syncing = false
        }
    }

    /** 异步触发一次同步（UI 按钮用）；不阻塞点击。 */
    fun triggerSync() {
        if (!isEnabled()) return
        Thread({ runCatching { syncNow() } }, "quipo-sync-now").apply { isDaemon = true }.start()
    }

    // ---------------- 配对 ----------------

    /** 生成新的 6 位配对码（5 分钟有效）；返回 null 表示局域网监听没起来。 */
    fun generatePairCode(): String? {
        val srv = synchronized(lock) { server }
        return srv?.newPairCode()
    }

    fun pairWith(address: String, code: String, autoSyncAfterPair: Boolean = true): LanPairResult {
        val cl = synchronized(lock) { client }
            ?: return LanPairResult(ok = false, message = "同步未启用或局域网监听未启动")
        val r = cl.pair(address.trim(), code.trim())
        if (r.ok) {
            backend.setState(STATE_LAST_ERR, "")
            // 配对成功后立刻拉一次，省得用户再点
            if (autoSyncAfterPair) {
                Thread({ runCatching { syncNow() } }, "quipo-sync-pair").apply { isDaemon = true }.start()
            }
        }
        return r
    }

    fun removePeer(deviceId: String): Boolean = peerStore.removePeer(deviceId)

    /**
     * 手机白噪音资源客户端：已配对设备用 [Status.peers] 选择，`peerId` 就是设备的 deviceId。
     * 未配对/地址缺失/网络失败都由客户端返回 `ok=false` 的结构化结果，不抛异常。
     */
    fun whiteNoiseClient(): WhiteNoiseResourceClient = whiteNoiseClientLazy

    /**
     * 手动兜底：用户在 UI 明确确认后，把已配对设备的地址切到当前 mDNS 发现到的新地址。
     *
     * 正常流程是自动恢复（[LanSyncClient.syncViaDiscovered] 的空 body HMAC 认证探测）；
     * 只有自动恢复失败、用户看到提示并确认时才走这里。
     * 只接受「此刻确实被 mDNS 发现、且与发现地址一致」的地址，避免接口被当成任意地址改写；
     * mDNS 本身不鉴权，这里只能保证用户知情，不能替代后续的 TLS/PSK 认证。
     */
    fun confirmPeerAddress(deviceId: String, address: String): Boolean {
        val peer = peerStore.peer(deviceId) ?: return false
        val canonical = LanAddress.canonical(address) ?: return false
        val seen = synchronized(lock) { mdns }?.discovered()
            ?.firstOrNull { it.deviceId == deviceId } ?: return false
        if (!LanAddress.sameEndpoint(seen.address, canonical)) return false
        if (LanAddress.sameEndpoint(peer.address, seen.address)) return true
        return peerStore.setPeerAddress(deviceId, seen.address)
    }
}
