package app.quipo.sync

import android.annotation.SuppressLint
import android.content.Context
import android.net.wifi.WifiManager
import android.os.Handler
import android.os.Looper
import app.quipo.data.SyncPrefs
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URL
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Collections
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * 一次「我 → 对方」同步的结果。
 *
 * 以前只返回一个 Int（-1/0/N），把「连不上」「对方不认识我」「对方换了设备号」「HTTP 500」
 * 全压成同一个 -1，UI 只能猜，于是所有失败都被写成「密钥不匹配」。
 */
data class SyncResult(
    val status: Status,
    val applied: Int = 0,
    /** 对方报上来的真实设备号（/hello 或响应头），排查和自动清理都用它。 */
    val remoteDeviceId: String? = null,
    /** 给用户看的一句话。 */
    val message: String? = null
) {
    enum class Status {
        OK,
        /** 对方没有本机的密钥（或密钥对不上）：必须重新配对。 */
        UNPAIRED,
        /** 这个地址上现在是另一台设备（设备号变了）。 */
        PEER_CHANGED,
        /** 连不上：超时、拒绝连接、网络切换。 */
        UNREACHABLE,
        /** 对方返回的数据签名不对（可能被中间人改过）。 */
        BAD_SIGNATURE,
        /** 其它 HTTP 错误。 */
        HTTP_ERROR
    }

    val ok: Boolean get() = status == Status.OK
}

/** 和所有已配对设备跑一轮的结果。 */
data class SyncAllResult(
    val tried: Int = 0,
    val ok: Int = 0,
    val applied: Int = 0,
    /** 需要重新配对的设备（旧密钥已清掉）。 */
    val unpaired: List<String> = emptyList()
) {
    val message: String
        get() = when {
            tried == 0 -> "还没有已配对且有地址的设备"
            unpaired.isNotEmpty() -> "自动同步：$ok/$tried 台，应用 $applied 条；${unpaired.size} 台需重新配对"
            ok == 0 -> "自动同步：$tried 台都连不上"
            else -> "自动同步：$ok/$tried 台，应用 $applied 条"
        }
}

/**
 * 局域网直连同步。
 *
 * 三个动作：
 * 1. **广播/发现**：通过自实现 mDNS（纯 JDK，广播与发现共用 5353 socket）广播 `_dshsync._tcp`，
 *    同一 Wi-Fi 内互相看见（不再依赖系统 NsdManager）
 * 2. **配对**：A 显示 6 位码，B 提交码 → 双方换到同一把共享密钥，写进偏好
 * 3. **同步**：`POST /sync` 带自己的 bundle，响应体就是对方的 bundle（一次往返）
 *
 * 安全边界：配对码只负责"允许配对"，配对成功后所有请求都要带 HMAC 头，
 * 没有密钥的设备即使发现端口也拿不到数据。
 */
class LanSync(
    private val context: Context,
    /** 单个连接的读超时（毫秒）。生产默认 10 秒；测试可调小以验证超时行为。 */
    private val readTimeoutMs: Int = SOCKET_READ_TIMEOUT_MS
) {

    private val appContext: Context = context.applicationContext
    /** /pair 的「校验 + 记录失败 / 清零 + 存密钥」必须串行，否则并发请求会绕过失败计数。 */
    private val pairAttemptLock = Any()
    private val activeConnections = AtomicInteger(0)
    /** 大 body 请求的并发名额：即使连接数没到上限，也不让多个 32MB 请求同时进内存。 */
    private val largeBodyPermits = java.util.concurrent.Semaphore(MAX_CONCURRENT_LARGE_BODIES)

    // ---------------- 服务端 ----------------

    @Volatile private var serverSocket: ServerSocket? = null
    @Volatile private var serverStarted = false

    // ---------------- 广播 / 发现（自实现 mDNS，替代系统 NsdManager） ----------------

    /** 保护共享 mDNS 引擎的生命周期、广播开关与发现订阅计数。 */
    private val engineLock = Any()
    @Volatile private var mdnsEngine: MdnsService? = null
    /** 是否希望本机被搜到（且 HTTP 服务正在监听）。 */
    @Volatile private var broadcastWanted = false
    /** 当前活跃的发现会话数；> 0 时即使不广播也要保持引擎运行（纯发现模式）。 */
    private var discoveryDemand = 0
    /** 配对页在前台时持有服务：即使全局「启用同步」关着，也要能互相发现、配对和双向手动同步。 */
    @Volatile private var pairingHold = false
    /** 最近一次 mDNS 启动/运行错误，给 [ServingStatus.problem] 与日志用。 */
    @Volatile private var lastMdnsError: String? = null
    private var mdnsWatchdog: Thread? = null
    private var mdnsWatchdogRunning = false
    private var multicastLock: WifiManager.MulticastLock? = null

    /**
     * 仅测试用：覆盖 mDNS 组播组/端口/广播地址。
     * 线上用 224.0.0.251:5353；单测用私有组播组 + 127.0.0.1，避免占本机 5353 端口与其他 mDNS 软件。
     */
    @androidx.annotation.VisibleForTesting
    internal var mdnsConfigForTest: MdnsService.MdnsConfig? = null

    private val engine by lazy { SyncEngine.of(appContext) }

    /** 白噪音资源接口（/resources/v1/…）：与 /sync 完全独立的处理与限额。 */
    private val resourceApi by lazy { ResourceApi(appContext) }

    data class Peer(
        val deviceId: String,
        val name: String,
        val host: String,
        val port: Int,
        val paired: Boolean
    )

    /** 本机对外的服务状态，配对页要显示出来（以前失败是静默的）。 */
    data class ServingStatus(
        val server: Boolean,
        val broadcast: Boolean,
        val address: String?,
        val problem: String? = null
    )

    /**
     * 确保本机「能被别人连、也能被别人搜到」。
     *
     * 以前只有 App 冷启动那一刻、且「启用同步 + 自动同步」都开着才会起服务，
     * 用户后来在设置里打开开关并不会生效 → 一台能搜到另一台搜不到，主要就是这个。
     */
    fun ensureServing(): ServingStatus = ensureServingOn(PORT)

    /**
     * 配对页持有/释放局域网服务。
     *
     * 配对页打开时即使全局「启用同步」还没打开，也要监听端口并广播；否则 4 秒定时循环会把
     * 服务关掉，另一台设备只能等它主动连过来——表现为「A 能连 B、B 不能连 A」。服务是否
     * 继续保活由 [SyncCoordinator] 的 4 秒循环按 `enabled || isPairingHeld()` 判断。
     */
    fun setPairingHold(active: Boolean) {
        pairingHold = active
    }

    fun isPairingHeld(): Boolean = pairingHold

    /**
     * 只读状态：局域网 HTTP 服务是否在监听。
     *
     * 给 AI 的 `sync_status` 工具用；不启动/停止任何东西（与 [ensureServing] 不同）。
     */
    fun isServerRunning(): Boolean = serverStarted

    /** 只读状态：是否正在广播本机（供对方发现）。 */
    fun isBroadcasting(): Boolean = broadcastWanted

    /**
     * 在指定 HTTP 端口上确保「能连 + 能搜到」。线上固定用 [PORT]；临时端口只给单测验证
     * 「mDNS 启动失败时 HTTP 仍可用」这类分支（不改变线上行为）。
     */
    @androidx.annotation.VisibleForTesting
    internal fun ensureServingOn(port: Int): ServingStatus {
        val serverOk = startServerOn(port) != null
        val broadcastOk = startBroadcast()
        val address = localAddress()
        val problem = when {
            !serverOk -> "端口 $PORT 被占用或无法监听，本机不能被连接"
            !broadcastOk -> "局域网广播失败（${lastMdnsError ?: "mDNS 未启动"}），" +
                "对方可能搜不到本机；仍可用「按地址配对」"
            address == null -> "未找到可用的局域网 IPv4 地址，请连接 Wi-Fi 或热点；仍可用「按地址配对」"
            else -> null
        }
        return ServingStatus(server = serverOk, broadcast = broadcastOk, address = address, problem = problem)
    }

    /** 启动本地服务；端口固定，方便对端直连。返回是否监听成功。 */
    fun startServer(): Boolean = startServerOn(PORT) != null

    /**
     * 在指定端口启动服务（[port] = 0 让系统分配临时端口），返回实际监听端口；失败返回 null。
     *
     * 线上入口 [startServer] 固定用 [PORT]；临时端口只给单测做真实 socket 回归，不改变线上行为。
     */
    @androidx.annotation.VisibleForTesting
    @Synchronized
    internal fun startServerOn(port: Int): Int? {
        serverSocket?.let { return runCatching { it.localPort }.getOrNull() ?: PORT }
        val socket = runCatching {
            ServerSocket().apply {
                reuseAddress = true
                bind(InetSocketAddress(port))
            }
        }.getOrNull() ?: return null
        serverSocket = socket
        serverStarted = true
        Thread({
            while (serverStarted && !socket.isClosed) {
                val client = runCatching { socket.accept() }.getOrNull() ?: break
                // 连接数上限：超过就先回 503 立刻关掉，避免慢连接把线程耗尽
                if (activeConnections.incrementAndGet() > MAX_CONCURRENT_CONNECTIONS) {
                    activeConnections.decrementAndGet()
                    rejectBusy(client)
                    continue
                }
                Thread {
                    try {
                        runCatching { handle(client) }
                            .onFailure { android.util.Log.e("LanSync", "处理请求失败", it) }
                    } finally {
                        activeConnections.decrementAndGet()
                    }
                }.apply { isDaemon = true }.start()
            }
        }, "lan-sync-server").apply { isDaemon = true; start() }
        return socket.localPort
    }

    @Synchronized
    fun stopServer() {
        serverStarted = false
        runCatching { serverSocket?.close() }
        serverSocket = null
        // 服务端不在了就别继续广播一个连不上的端口（发现会话仍可保留引擎，只关 advertising）
        if (broadcastWanted) stopBroadcast()
    }

    /** 当前正在处理的连接数（单测用来验证并发上限/释放）。 */
    @androidx.annotation.VisibleForTesting
    internal fun activeConnectionCount(): Int = activeConnections.get()

    /** 剩余的大 body 并发名额（单测用来验证大 body 限流/释放）。 */
    @androidx.annotation.VisibleForTesting
    internal fun availableLargeBodyPermits(): Int = largeBodyPermits.availablePermits()

    /** 并发超过上限时快速回 503 并关闭；不读请求体。 */
    private fun rejectBusy(client: Socket) {
        runCatching {
            client.soTimeout = BUSY_REJECT_TIMEOUT_MS
            respondBusy(client.getOutputStream())
        }
        runCatching { client.close() }
    }

    /**
     * 开始广播自己（自实现 mDNS），其它设备就能在列表里看到我。
     *
     * 幂等：引擎已在跑时只打开 advertising，不重建 socket。返回是否成功对外广播；
     * 失败（如 5353 绑定失败）只返回 false 并记录 [lastMdnsError]，由 watchdog 每 5s 重试，
     * 不抛异常、不影响 HTTP 服务。
     */
    fun startBroadcast(): Boolean {
        // 没在监听端口时不要广播：否则对方能发现你、能配对，但连上来直接被拒
        if (serverSocket == null) {
            android.util.Log.w("LanSync", "服务器未启动，跳过 mDNS 广播")
            return false
        }
        return synchronized(engineLock) {
            if (serverSocket == null) {
                android.util.Log.w("LanSync", "服务器未启动，跳过 mDNS 广播")
                return@synchronized false
            }
            broadcastWanted = true
            val ok = ensureEngineLocked()
            if (!ok) {
                android.util.Log.w("LanSync", "mDNS 广播启动失败：${lastMdnsError ?: "未知错误"}")
            }
            ok
        }
    }

    /**
     * 停止对外广播。发现会话还在进行时只关 advertising、保留引擎（配对页搜索不中断）；
     * 广播与发现都不需要时才真正关闭 5353 socket。
     */
    fun stopBroadcast() {
        synchronized(engineLock) {
            broadcastWanted = false
            val engine = mdnsEngine
            if (engine != null && engine.isRunning) {
                if (discoveryDemand > 0) {
                    engine.setAdvertising(false)
                } else {
                    stopEngineLocked()
                }
            } else {
                stopEngineLocked()
            }
        }
    }

    // ---------------- mDNS 引擎生命周期（广播与发现共用） ----------------

    private fun engineWantedLocked(): Boolean = broadcastWanted || discoveryDemand > 0

    private fun shouldAdvertiseLocked(): Boolean = broadcastWanted && serverSocket != null

    /**
     * 当前网卡上应广播的 IPv4。网卡策略与 [localAddress] 共用 [MdnsNetwork]：
     * 优先 wlan/eth、跳过 tun/rmnet/VPN/蜂窝；没有可用局域网 IPv4 时兜底 127.0.0.1。
     */
    private fun currentAdvertiseAddresses(): List<String> =
        MdnsNetwork.advertiseIpv4Addresses().ifEmpty { listOf("127.0.0.1") }

    /**
     * 按需启动 / 复用 / 重建共享 mDNS 引擎。调用方必须持有 [engineLock]。
     * @return 引擎当前是否在运行
     */
    private fun ensureEngineLocked(): Boolean {
        // 服务端已停（stopServer 与 startBroadcast 并发时的收尾）：不再保留"想广播"的意图
        if (broadcastWanted && serverSocket == null) broadcastWanted = false
        if (!engineWantedLocked()) {
            stopEngineLocked()
            return false
        }
        val desiredAdvertise = shouldAdvertiseLocked()
        val addresses = mdnsConfigForTest?.advertiseAddresses?.takeIf { it.isNotEmpty() }
            ?: currentAdvertiseAddresses()
        val existing = mdnsEngine
        if (existing != null && existing.isRunning && existing.advertiseAddresses == addresses) {
            // 租约/锁可能在系统侧掉过（如 Wi-Fi 瞬断后恢复）：引擎还在也补一次 MulticastLock
            ensureMulticastLockLocked()
            existing.setAdvertising(desiredAdvertise)
            lastMdnsError = null
            return true
        }
        // 引擎挂了 / 本机 IPv4 变了（切 Wi-Fi、开热点、网络恢复）：重建 socket 并重新加入组播组
        stopEngineLocked()
        ensureMulticastLockLocked()
        val engine = MdnsService(
            deviceId = SyncPrefs.deviceId(appContext),
            deviceName = { SyncPrefs.deviceName(appContext) },
            port = PORT,
            config = mdnsConfigForTest?.copy(advertiseAddresses = addresses)
                ?: MdnsService.MdnsConfig(advertiseAddresses = addresses),
            advertise = desiredAdvertise
        )
        if (!engine.start()) {
            lastMdnsError = engine.lastError ?: "mDNS 启动失败"
            runCatching { engine.stop() }
            releaseMulticastLockLocked()
            // 首次启动失败（如 5353 暂时被占 / 网卡还没就绪）也要有 watchdog 定时重试
            ensureWatchdogLocked()
            return false
        }
        mdnsEngine = engine
        lastMdnsError = null
        ensureWatchdogLocked()
        return true
    }

    private fun stopEngineLocked() {
        val engine = mdnsEngine
        mdnsEngine = null
        runCatching { engine?.stop() }
        releaseMulticastLockLocked()
    }

    private fun ensureWatchdogLocked() {
        if (mdnsWatchdogRunning) return
        mdnsWatchdogRunning = true
        mdnsWatchdog = Thread({ watchdogLoop() }, "lan-mdns-watchdog").apply {
            isDaemon = true
            start()
        }
    }

    /**
     * mDNS 看门狗：网络切换 / 组播 socket 异常退出 / 5353 启动失败后自动重建（每 5 秒）。
     * 广播和发现都不需要时自动退出，不常驻耗电。所有引擎生命周期操作都在 [engineLock] 内，
     * 不会和 start/stop 抢跑。
     */
    private fun watchdogLoop() {
        while (true) {
            runCatching { Thread.sleep(MDNS_WATCHDOG_INTERVAL_MS) }
            val keepGoing = synchronized(engineLock) {
                if (!engineWantedLocked()) {
                    mdnsWatchdogRunning = false
                    mdnsWatchdog = null
                    false
                } else {
                    runCatching { ensureEngineLocked() }
                    true
                }
            }
            if (!keepGoing) break
        }
    }

    // ---------------- 发现 ----------------

    /** 扫一遍局域网，返回看得见的设备（自己与非 IPv4 已在策略/引擎里过滤）。主要给测试/兜底用。 */
    fun discover(timeoutMs: Int = 4000): List<Peer> {
        val found = Collections.synchronizedMap(LinkedHashMap<String, Peer>())
        val session = DiscoverySession(
            onPeer = { peer -> found[peer.deviceId] = peer },
            onStatus = {}
        )
        session.start()
        try {
            runCatching { Thread.sleep(timeoutMs.toLong()) }
        } finally {
            session.stop()
        }
        return synchronized(found) { found.values.toList() }
    }

    /**
     * 持续发现：页面一打开就开始搜，直到 [stop]。
     *
     * 公开 API 与旧 NsdManager 版一致，数据改为来自共享 mDNS 引擎的发现缓存：
     * 1. 新会话立刻回放引擎里已有的设备 → 修复「刷新搜索后旧 Android 设备消失」；
     * 2. 广播与发现共用单个 5353 socket，会话只增减订阅计数（纯发现也能拉起引擎）；
     * 3. 后台线程每 ~300ms 轮询缓存，只在新增/变化时回调 onPeer（切回主线程）；
     * 4. start/stop 幂等，stop 后旧会话不再回调；sleep 已包在 runCatching 里，interrupt 不会崩进程。
     */
    inner class DiscoverySession(
        private val onPeer: (Peer) -> Unit,
        private val onStatus: (String) -> Unit
    ) {
        private val running = AtomicBoolean(false)
        private var worker: Thread? = null
        private val main = Handler(Looper.getMainLooper())

        fun start() {
            if (!running.compareAndSet(false, true)) return
            synchronized(engineLock) { discoveryDemand++ }
            // 引擎启动（bind/joinGroup/枚举网卡）放到 worker：配对页在 Compose 主线程调用 start()，不能阻塞主线程
            worker = Thread({ discoveryLoop() }, "lan-mdns-discovery").apply {
                isDaemon = true
                start()
            }
        }

        private fun discoveryLoop() {
            if (!running.get()) return
            val startedOk = synchronized(engineLock) { ensureEngineLocked() }
            if (!running.get()) return
            if (startedOk) {
                postStatus("正在搜索附近设备…")
            } else {
                postStatus("搜索启动失败（${lastMdnsError ?: "mDNS 未启动"}），可以用下面的「按地址配对」")
            }
            val emitted = HashMap<String, Peer>()
            var engineReportedUp = startedOk
            while (running.get()) {
                if (!engineReportedUp) {
                    // 首次启动失败（如 5353 暂时被占）：watchdog 重建成功后恢复状态文案
                    val up = synchronized(engineLock) { mdnsEngine?.isRunning == true }
                    if (up) {
                        engineReportedUp = true
                        postStatus("正在搜索附近设备…")
                    }
                }
                val current = runCatching { currentDiscoveredPeers() }.getOrDefault(emptyList())
                if (!running.get()) break
                current.forEach { peer ->
                    if (emitted[peer.deviceId] != peer) {
                        emitted[peer.deviceId] = peer
                        postPeer(peer)
                    }
                }
                runCatching { Thread.sleep(DISCOVERY_POLL_MS) }
            }
        }

        fun stop() {
            if (!running.compareAndSet(true, false)) return
            val t = worker
            worker = null
            runCatching { t?.interrupt() }
            runCatching { t?.join(800) }
            synchronized(engineLock) {
                discoveryDemand = (discoveryDemand - 1).coerceAtLeast(0)
                if (!engineWantedLocked()) {
                    stopEngineLocked()
                } else {
                    // 广播仍需要引擎：恢复 advertising 状态（stopServer 可能刚把服务端关掉）
                    mdnsEngine?.takeIf { it.isRunning }?.setAdvertising(shouldAdvertiseLocked())
                }
            }
        }

        private fun postStatus(text: String) {
            if (!running.get()) return
            main.post { if (running.get()) runCatching { onStatus(text) } }
        }

        private fun postPeer(peer: Peer) {
            if (!running.get()) return
            main.post { if (running.get()) runCatching { onPeer(peer) } }
        }
    }

    /**
     * 引擎缓存 → UI Peer。已配对设备绝不从 mDNS 覆盖/写入地址：
     * 已有保存地址就用保存地址；没有或无法解析时才展示发现地址，且不落盘（见 [PeerDiscoveryPolicy]）。
     */
    private fun currentDiscoveredPeers(): List<Peer> {
        val engine = synchronized(engineLock) { mdnsEngine } ?: return emptyList()
        val discovered = runCatching { engine.discovered() }.getOrDefault(emptyList())
        if (discovered.isEmpty()) return emptyList()
        val selfId = runCatching { SyncPrefs.deviceId(appContext) }.getOrNull() ?: return emptyList()
        return discovered.mapNotNull { d ->
            val paired = runCatching { SyncPrefs.pairSecret(appContext, d.deviceId) != null }.getOrDefault(false)
            val stored = if (paired) {
                runCatching { SyncPrefs.peerAddress(appContext, d.deviceId) }.getOrNull()
            } else {
                null
            }
            PeerDiscoveryPolicy.toPeer(
                deviceId = d.deviceId,
                name = d.name,
                address = d.address,
                selfDeviceId = selfId,
                paired = paired,
                storedAddress = stored
            )
        }
    }

    private fun ensureMulticastLockLocked() {
        if (multicastLock?.isHeld == true) return
        multicastLock = acquireMulticastLock()
    }

    private fun releaseMulticastLockLocked() {
        val lock = multicastLock
        multicastLock = null
        runCatching { if (lock?.isHeld == true) lock?.release() }
    }

    /** 不收组播包等于搜不到 → 引擎运行期间持有 WifiManager.MulticastLock（tag：dshsync-mdns）。 */
    private fun acquireMulticastLock(): WifiManager.MulticastLock? = runCatching {
        val wifi = appContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
        wifi.createMulticastLock("dshsync-mdns").apply {
            setReferenceCounted(false)
            acquire()
        }
    }.getOrNull()

    // ---------------- 服务端处理 ----------------

    private fun handle(client: Socket) {
        client.use { socket ->
            val output = runCatching { socket.getOutputStream() }.getOrNull() ?: return
            try {
                // 每个连接都必须有读超时：没有超时的慢连接会把线程一直占住
                runCatching { socket.soTimeout = readTimeoutMs }
                val input = BufferedInputStream(socket.getInputStream())
                val deadline = System.currentTimeMillis() + REQUEST_DEADLINE_MS
                // 只读到请求头：body 是否读、读多少由路由按认证结果与上限决定
                val head = readHead(input, deadline)
                if (head == null) {
                    respondJson(output, 400, mapOf("ok" to false, "error" to "请求格式不对"))
                    return
                }
                // 资源接口（/resources/v1/…）独立处理：认证在读 body 前完成、PUT 流式落盘、
                // GET 流式下载，不复用 /sync 的 readBody/deadline/32MB 限额。
                if (ResourceProtocol.isResourcePath(head.path)) {
                    resourceApi.handle(
                        ResourceRequest(
                            method = head.method,
                            rawTarget = head.path,
                            headers = head.headers,
                            contentLength = head.contentLength,
                            hasContentLengthHeader = head.header("Content-Length") != null,
                            input = input,
                            output = output,
                            socket = socket,
                            deadlineMs = System.currentTimeMillis() + ResourceApi.REQUEST_DEADLINE_MS,
                            duplicateHeaders = head.duplicateHeaders
                        )
                    )
                    return
                }
                when (head.path) {
                    "/hello" -> respondJson(output, 200, helloJson())

                    "/pair" -> handlePairRoute(head, input, output, socket, deadline)

                    "/sync" -> handleSyncRoute(head, input, output, socket, deadline)

                    else -> respondJson(output, 404, mapOf("ok" to false, "error" to "not found"))
                }
            } catch (t: Throwable) {
                android.util.Log.e("LanSync", "请求处理异常", t)
                runCatching {
                    respondJson(
                        output,
                        500,
                        mapOf(
                            "ok" to false,
                            "code" to "server_error",
                            "deviceId" to SyncPrefs.deviceId(appContext),
                            "error" to (t.message ?: t.javaClass.simpleName)
                        )
                    )
                }
            }
        }
    }

    /**
     * /pair 路由：限流与 body 上限都在读 body **之前**检查。
     *
     * - 被限流：不读 body，直接 429（附 Retry-After）；
     * - body 超过 [PAIR_MAX_BODY_BYTES]：不读 body，直接 413；
     * - 正常：最多读 8KB，校验配对码。
     */
    private fun handlePairRoute(
        head: RequestHead,
        input: BufferedInputStream,
        output: OutputStream,
        socket: Socket,
        deadline: Long
    ) {
        val lockedMs = pairLockRemainingMs()
        if (lockedMs > 0) {
            drainAfterReject(socket, input, head.contentLength)
            respondPairLocked(output, lockedMs)
            return
        }
        if (head.contentLength > PAIR_MAX_BODY_BYTES) {
            respondPayloadTooLarge(output, "配对请求太大")
            return
        }
        val body = readBody(input, head.contentLength.toInt(), deadline)
        if (body == null) {
            respondJson(output, 400, mapOf("ok" to false, "error" to "请求格式不对"))
            return
        }
        handlePair(head.toRequest(body), output, socket.inetAddress?.hostAddress)
    }

    private sealed class PairOutcome {
        data class Locked(val remainingMs: Long) : PairOutcome()
        object BadCode : PairOutcome()
        data class Success(val secret: String) : PairOutcome()
    }

    private fun handlePair(request: Request, output: OutputStream, remoteIp: String?) {
        // 读 body 期间可能已有并发失败把限流打开了：进锁前先再看一眼
        val lockedBeforeParse = pairLockRemainingMs()
        if (lockedBeforeParse > 0) {
            respondPairLocked(output, lockedBeforeParse)
            return
        }
        val json = runCatching {
            Json.parseObject(request.body.toString(Charsets.UTF_8))
        }.getOrNull()
        val code = (json?.get("code") as? String)?.trim()
        val peerId = (json?.get("deviceId") as? String)?.trim()
        // 设备号会作为 SharedPreferences 的 key 后缀，限制成短标识符，避免异常 key
        if (peerId != null && peerId.isNotEmpty() && !isValidPeerId(peerId)) {
            respondJson(
                output,
                400,
                mapOf(
                    "ok" to false,
                    "code" to "bad_request",
                    "deviceId" to SyncPrefs.deviceId(appContext),
                    "error" to "设备号格式不对"
                )
            )
            return
        }
        // 校验 + 记录失败/清零 + 存密钥放进同一个锁：并发猜码不会因为读到同一个旧计数而多试几次
        val outcome = synchronized(pairAttemptLock) {
            val locked = pairLockRemainingMs()
            if (locked > 0) {
                PairOutcome.Locked(locked)
            } else {
                val expected = SyncPrefs.currentPairCode(appContext)
                val codeOk = code != null && expected != null && constantTimeEquals(code, expected)
                if (!codeOk || peerId == null || peerId.isEmpty()) {
                    recordPairFailure()
                    PairOutcome.BadCode
                } else {
                    clearPairFailures()
                    val secret = randomSecret()
                    // 对方给了可达地址就记下来；同时清掉同一地址下别的旧设备号，避免幽灵条目
                    // 对方自报的地址优先（模拟器 NAT 下只有它是对的）；没报就用这次连接的真实来源 IP
                    val address = (json?.get("selfAddress") as? String)?.trim()?.takeIf { it.contains(":") }
                        ?: remoteIp?.takeIf { it.isNotBlank() }?.let { "$it:$PORT" }
                    // 密钥 + 地址 + 清同地址旧设备号一次原子落盘：配对页每 1.5s 轮询，
                    // 不能让它看到「有 secret 还没 addr」的中间态（否则「同步」按钮一直停在待连接）
                    SyncPrefs.savePeerPairing(appContext, peerId, secret, address, commit = true)
                    PairOutcome.Success(secret)
                }
            }
        }
        when (outcome) {
            is PairOutcome.Locked -> respondPairLocked(output, outcome.remainingMs)

            PairOutcome.BadCode -> respondJson(
                output,
                401,
                mapOf(
                    "ok" to false,
                    "code" to "bad_pair_code",
                    "deviceId" to SyncPrefs.deviceId(appContext),
                    "error" to "配对码无效或已过期"
                )
            )

            is PairOutcome.Success -> respondJson(
                output,
                200,
                mapOf(
                    "ok" to true,
                    "deviceId" to SyncPrefs.deviceId(appContext),
                    "name" to SyncPrefs.deviceName(appContext),
                    "secret" to outcome.secret
                )
            )
        }
    }

    /**
     * /sync 路由：认证头预检在**读 body 之前**。
     *
     * 以前是先把 ≤32MB 的 body 读完再进 handleSync 验签：未配对/伪造设备号也能让服务端分配并读完
     * 32MB。现在未知设备号、缺签名、签名头不是 64 位 hex 的请求直接 401，不读不缓存 body；
     * 已配对设备的 body 仍按原有协议最多 32MB，读完后照旧做 HMAC-SHA256 校验。
     */
    private fun handleSyncRoute(
        head: RequestHead,
        input: BufferedInputStream,
        output: OutputStream,
        socket: Socket,
        deadline: Long
    ) {
        val peerId = head.header("X-Device-Id").orEmpty().trim()
        val signature = head.header("X-Signature").orEmpty().trim()
        val secret = if (peerId.isEmpty()) null else SyncPrefs.pairSecret(appContext, peerId)
        if (peerId.isEmpty() || secret == null || !isHmacHex(signature)) {
            drainAfterReject(socket, input, head.contentLength)
            respondUnpaired(output)
            return
        }
        if (head.contentLength > MAX_BODY_BYTES) {
            respondPayloadTooLarge(output, "请求体太大")
            return
        }
        // 大 body 并发限流：设备号可被 mDNS 发现，不能让多个 32MB 请求同时进内存。
        // 普通小请求不受名额影响；名额被占满时快速 503，客户端下轮重试即可。
        val largeBody = head.contentLength > LARGE_BODY_THRESHOLD_BYTES
        if (largeBody && !largeBodyPermits.tryAcquire()) {
            respondBusy(output)
            return
        }
        try {
            val body = readBody(input, head.contentLength.toInt(), deadline)
            if (body == null) {
                respondJson(output, 400, mapOf("ok" to false, "error" to "请求格式不对"))
                return
            }
            handleSync(head.toRequest(body), output, socket.inetAddress?.hostAddress)
        } finally {
            if (largeBody) largeBodyPermits.release()
        }
    }

    private fun handleSync(request: Request, output: OutputStream, remoteIp: String?) {
        val peerId = request.header("X-Device-Id").orEmpty().trim()
        val signature = request.header("X-Signature").orEmpty().trim()
        val secret = SyncPrefs.pairSecret(appContext, peerId)
        if (peerId.isEmpty() || secret == null || !verify(secret, request.body, signature)) {
            // 带上自己的设备号：对端据此判断是"身份变了"还是"密钥对不上"
            respondUnpaired(output)
            return
        }
        // 请求已通过 HMAC 验证，说明对方确实持有共享密钥：可以信任它自报的地址。
        // 每次都刷新（不再只在没地址时学）：A→B 同步一次后 B 自动记下 A 当前可达地址，
        // 网络切换/热点改变后反向同步能自愈。X-Address 必须是合法 IPv4:port，否则退回连接来源 IP。
        val learned = parseValidIpv4Endpoint(request.header("X-Address"))
            ?: remoteIp?.takeIf { it.isNotBlank() }?.let { "$it:$PORT" }
        if (learned != null) SyncPrefs.setPeerAddress(appContext, peerId, learned)

        // 空 body 是合法的（对方没有变更）：不要拿它去解包
        var applied = 0
        if (request.body.isNotEmpty()) {
            val inbox = File(appContext.cacheDir, "sync-in").apply { mkdirs() }
            val file = File(inbox, "in-${System.currentTimeMillis()}-${Thread.currentThread().id}.zip")
            try {
                file.writeBytes(request.body)
                applied = engine.applyBundleFile(file)
            } finally {
                runCatching { file.delete() }
            }
        }
        android.util.Log.d("LanSync", "handleSync peer=$peerId body=${request.body.size} applied=$applied")

        val outgoing = engine.buildOutgoingBundle()
        if (outgoing == null) {
            respondJson(
                output,
                200,
                mapOf(
                    "ok" to true,
                    "applied" to applied,
                    "empty" to true,
                    "deviceId" to SyncPrefs.deviceId(appContext)
                )
            )
            return
        }
        val bytes = try {
            outgoing.readBytes()
        } finally {
            runCatching { outgoing.delete() }
        }
        respondBytes(output, bytes, sign(secret, bytes).orEmpty())
    }

    private fun respondUnpaired(output: OutputStream) {
        respondJson(
            output,
            401,
            mapOf(
                "ok" to false,
                "code" to "unpaired",
                "deviceId" to SyncPrefs.deviceId(appContext),
                "error" to "未配对或签名无效"
            )
        )
    }

    private fun respondPairLocked(output: OutputStream, remainingMs: Long) {
        val retryAfter = ((remainingMs + 999L) / 1000L).coerceAtLeast(1L)
        respondJson(
            output,
            429,
            mapOf(
                "ok" to false,
                "code" to "paired_too_many",
                "deviceId" to SyncPrefs.deviceId(appContext),
                "retryAfter" to retryAfter,
                "error" to "配对尝试次数太多，请 $retryAfter 秒后再试"
            ),
            extraHeaders = mapOf("Retry-After" to retryAfter.toString())
        )
    }

    private fun respondPayloadTooLarge(output: OutputStream, message: String) {
        respondJson(
            output,
            413,
            mapOf(
                "ok" to false,
                "code" to "payload_too_large",
                "deviceId" to SyncPrefs.deviceId(appContext),
                "error" to message
            )
        )
    }

    private fun respondBusy(output: OutputStream) {
        respondJson(
            output,
            503,
            mapOf(
                "ok" to false,
                "code" to "server_busy",
                "deviceId" to SyncPrefs.deviceId(appContext),
                "error" to "服务繁忙，请稍后再试"
            )
        )
    }

    private fun helloJson(): Map<String, Any?> = mapOf(
        "ok" to true,
        "deviceId" to SyncPrefs.deviceId(appContext),
        "name" to SyncPrefs.deviceName(appContext),
        "address" to localAddress(),
        "port" to PORT,
        // 资源接口能力声明：旧版没有这两个字段，PC 据此置灰入口
        "resourceApi" to ResourceApi.API_VERSION,
        "resources" to listOf("whitenoise")
    )

    // ---------------- 客户端 ----------------

    /** 向某台设备发起一次完整同步。 */
    fun syncWith(peer: Peer): SyncResult = syncWithAddress(peer.host, peer.port, peer.deviceId)

    /** 一轮 `syncAllPaired` 开始：让本轮第一次实际出站包认领此前本地 op（见 SyncEngine.beginOutgoingRound）。 */
    internal fun beginOutgoingRound() = engine.beginOutgoingRound()

    /**
     * 直连同步（发现不到时按地址连、自动同步也走这里）。
     *
     * 返回值能区分：成功 / 对方不认识我 / 对方换了设备号 / 连不上 / 签名不对。
     *
     * @param acknowledgeDrained 本次出站包是否认领「入站兜底 drain 的本地 op」代际。
     *   单台同步（手工/服务端应答）为 true；`syncAllPaired` 多台轮次传 false，
     *   由轮次开始统一认领，避免 B 回包期间新改的 op 被随后 C 的构建误认领而漏发 B。
     */
    fun syncWithAddress(
        host: String,
        port: Int,
        peerDeviceId: String,
        acknowledgeDrained: Boolean = true
    ): SyncResult {
        var targetId = peerDeviceId
        var secret = SyncPrefs.pairSecret(appContext, targetId)

        // 本机没有这台设备的密钥：先问 /hello，可能是对方换了设备号但地址没变
        if (secret == null) {
            val hello = fetchHello(host, port)
                ?: return SyncResult(SyncResult.Status.UNREACHABLE, message = "连不上对方")
            val realId = hello.deviceId
            if (realId.isNullOrBlank()) {
                return SyncResult(SyncResult.Status.UNPAIRED, message = "对方没有返回设备号")
            }
            if (realId != targetId) {
                val alt = SyncPrefs.pairSecret(appContext, realId)
                if (alt != null) {
                    targetId = realId
                    secret = alt
                } else {
                    return SyncResult(
                        SyncResult.Status.PEER_CHANGED,
                        remoteDeviceId = realId,
                        message = "这个地址现在是另一台设备（$realId），请重新配对"
                    )
                }
            } else {
                return SyncResult(
                    SyncResult.Status.UNPAIRED,
                    remoteDeviceId = realId,
                    message = "本机没有和对方配对的记录，请先配对"
                )
            }
        }
        val actualSecret = secret
        if (actualSecret == null) {
            return SyncResult(SyncResult.Status.UNPAIRED, message = "本机没有和对方配对的记录，请先配对")
        }

        val outgoing = engine.buildOutgoingBundle(acknowledgeDrained)
        val body = if (outgoing == null) {
            ByteArray(0)
        } else {
            try {
                outgoing.readBytes()
            } catch (t: Throwable) {
                return SyncResult(SyncResult.Status.UNREACHABLE, message = "准备数据失败：${t.message}")
            } finally {
                runCatching { outgoing.delete() }
            }
        }
        val signature = sign(actualSecret, body)
            ?: return SyncResult(SyncResult.Status.UNPAIRED, message = "本机保存的密钥已损坏，请重新配对")

        val reply = try {
            postSync(host, port, targetId, signature, body)
        } catch (t: Throwable) {
            android.util.Log.w("LanSync", "sync request failed target=$targetId", t)
            return SyncResult(SyncResult.Status.UNREACHABLE, message = "连不上对方：${t.message}")
        }

        if (reply.code == 200) {
            when (val decision = interpretSyncReply(reply, actualSecret)) {
                is SyncReply.Ack ->
                    return SyncResult(
                        SyncResult.Status.OK,
                        applied = 0,
                        remoteDeviceId = decision.remoteDeviceId
                    )

                is SyncReply.Failure ->
                    return SyncResult(
                        decision.status,
                        remoteDeviceId = decision.remoteDeviceId,
                        message = decision.message
                    )

                is SyncReply.Bundle -> {
                    val applied = runCatching {
                        val inbox = File(appContext.cacheDir, "sync-in").apply { mkdirs() }
                        val file = File(inbox, "reply-${System.currentTimeMillis()}-${Thread.currentThread().id}.zip")
                        try {
                            file.writeBytes(reply.body)
                            engine.applyBundleFile(file)
                        } finally {
                            runCatching { file.delete() }
                        }
                    }.getOrElse {
                        return SyncResult(
                            SyncResult.Status.UNREACHABLE,
                            remoteDeviceId = decision.remoteDeviceId,
                            message = "保存对方数据失败：${it.message}"
                        )
                    }
                    return SyncResult(
                        SyncResult.Status.OK,
                        applied = applied,
                        remoteDeviceId = decision.remoteDeviceId
                    )
                }
            }
        }

        if (reply.code == 401) {
            // 对方不认识本机：为了给出可操作提示，问一下对方到底是谁
            val hello = fetchHello(host, port)
            val realId = hello?.deviceId ?: reply.deviceId
            return if (realId != null && realId != targetId) {
                SyncResult(
                    SyncResult.Status.PEER_CHANGED,
                    remoteDeviceId = realId,
                    message = "这个地址现在是另一台设备（$realId），请重新配对"
                )
            } else {
                SyncResult(
                    SyncResult.Status.UNPAIRED,
                    remoteDeviceId = realId,
                    message = "对方不认识这台设备（密钥不匹配），请重新配对"
                )
            }
        }

        val serverMessage = runCatching {
            Json.parseObject(reply.body.toString(Charsets.UTF_8))["error"] as? String
        }.getOrNull()
        return SyncResult(
            SyncResult.Status.HTTP_ERROR,
            remoteDeviceId = reply.deviceId,
            message = serverMessage ?: "对方返回 HTTP ${reply.code}"
        )
    }

    internal data class HttpReply(
        val code: Int,
        val body: ByteArray,
        val signature: String?,
        val deviceId: String?,
        val contentType: String? = null
    )

    /** 客户端对 200 响应的判定结果（不落库；落库由 [syncWithAddress] 做）。 */
    internal sealed class SyncReply {
        data class Ack(val remoteDeviceId: String?) : SyncReply()
        data class Bundle(val remoteDeviceId: String?) : SyncReply()
        data class Failure(
            val status: SyncResult.Status,
            val message: String,
            val remoteDeviceId: String?
        ) : SyncReply()
    }

    /**
     * 200 响应判定（安全加固核心）：
     *
     * - **空响应不再当成功**：直接算失败（对方没给出可验证的结果）；
     * - **带 X-Signature 头就验签**，不再因为 body < 100 字节跳过（以前短响应/空响应直接当成功）；
     * - **非 JSON（bundle）没有签名或验签失败一律拒绝**；
     * - 兼容旧行为：不带签名的 `{"ok":true,...}` 是既有服务端（含 PC 端）"没有新数据"的应答，
     *   仍然接受；这类空应答无法防中间人伪造，已在跨端协议硬化提案里要求后续加签名。
     */
    internal fun interpretSyncReply(reply: HttpReply, secret: String): SyncReply {
        val remoteId = reply.deviceId
        if (reply.body.isEmpty()) {
            return SyncReply.Failure(
                SyncResult.Status.HTTP_ERROR,
                "对方返回了空响应，本次同步未完成",
                remoteId
            )
        }
        val signature = reply.signature?.trim().orEmpty()
        // 只要响应带签名头，无论响应体多小都必须验签
        if (signature.isNotEmpty() && !verify(secret, reply.body, signature)) {
            return SyncReply.Failure(
                SyncResult.Status.BAD_SIGNATURE,
                "对方返回的数据签名不对，请重新配对",
                remoteId
            )
        }
        if (isJsonBody(reply.contentType, reply.body)) {
            val json = runCatching { Json.parseObject(reply.body.toString(Charsets.UTF_8)) }.getOrNull()
                ?: return SyncReply.Failure(
                    SyncResult.Status.HTTP_ERROR,
                    "对方返回的内容无法解析",
                    remoteId
                )
            if (json["ok"] != true) {
                val err = (json["error"] as? String)?.takeIf { it.isNotBlank() }
                return SyncReply.Failure(
                    SyncResult.Status.HTTP_ERROR,
                    err ?: "对方返回了失败状态",
                    remoteId
                )
            }
            return SyncReply.Ack(remoteId)
        }
        if (signature.isEmpty()) {
            return SyncReply.Failure(
                SyncResult.Status.BAD_SIGNATURE,
                "对方返回的数据没有签名，已拒绝",
                remoteId
            )
        }
        return SyncReply.Bundle(remoteId)
    }

    private fun isJsonBody(contentType: String?, body: ByteArray): Boolean {
        if (contentType?.contains("json", ignoreCase = true) == true) return true
        val first = body.firstOrNull { b ->
            b != ' '.code.toByte() && b != '\t'.code.toByte() &&
                b != '\r'.code.toByte() && b != '\n'.code.toByte()
        }
        return first == '{'.code.toByte()
    }

    private fun postSync(
        host: String,
        port: Int,
        deviceId: String,
        signature: String,
        body: ByteArray
    ): HttpReply {
        val conn = (URL("http", host, port, "/sync").openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            doOutput = true
            connectTimeout = 4000
            readTimeout = 20000
            // 固定长度：避免大 body 被当成 chunked 发出去（服务端只认 Content-Length）
            setFixedLengthStreamingMode(body.size)
            setRequestProperty("Content-Type", "application/zip")
            setRequestProperty("X-Device-Id", SyncPrefs.deviceId(appContext))
            setRequestProperty("X-Signature", signature)
            // 顺带告诉对方"怎么连我"，对方下次就能主动发起
            localAddress()?.let { setRequestProperty("X-Address", it) }
        }
        try {
            conn.outputStream.use { it.write(body) }
            val code = conn.responseCode
            val stream = if (code == 200) conn.inputStream else conn.errorStream
            val bytes = stream?.use { it.readBytes() } ?: ByteArray(0)
            return HttpReply(
                code = code,
                body = bytes,
                signature = conn.getHeaderField("X-Signature"),
                deviceId = conn.getHeaderField("X-Device-Id"),
                contentType = conn.getHeaderField("Content-Type")
            )
        } finally {
            runCatching { conn.disconnect() }
        }
    }

    private data class HelloInfo(val deviceId: String?, val name: String?, val address: String?)

    private fun fetchHello(host: String, port: Int): HelloInfo? = runCatching {
        val conn = (URL("http", host, port, "/hello").openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 2500
            readTimeout = 2500
        }
        try {
            if (conn.responseCode != 200) return@runCatching null
            val text = conn.inputStream.use { it.readBytes().toString(Charsets.UTF_8) }
            val json = Json.parseObject(text)
            HelloInfo(
                deviceId = json["deviceId"] as? String,
                name = json["name"] as? String,
                address = json["address"] as? String
            )
        } finally {
            runCatching { conn.disconnect() }
        }
    }.getOrNull()

    /** 只问对方设备号/名字，给「按地址同步」「重新配对」用。 */
    fun probe(host: String, port: Int): Peer? {
        val hello = fetchHello(host, port) ?: return null
        val id = hello.deviceId ?: return null
        return Peer(
            deviceId = id,
            name = hello.name ?: id,
            host = host,
            port = port,
            paired = SyncPrefs.pairSecret(appContext, id) != null
        )
    }

    /**
     * 按地址配对（模拟器、跨网段、或者发现不稳定的兜底）。
     *
     * 语义和扫码配对完全一样：对方校验配对码，通过后双方各存一把共享密钥。
     */
    fun pairWithAddress(host: String, port: Int, code: String): Pair<String, String> {
        val body = Json.write(
            mapOf(
                "code" to code,
                "deviceId" to SyncPrefs.deviceId(appContext),
                // 告诉对方"怎么连我"，配对完成后双方都能发起同步
                "selfAddress" to localAddress()
            )
        ).toByteArray(Charsets.UTF_8)
        val conn = (URL("http", host, port, "/pair").openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            doOutput = true
            connectTimeout = 4000
            readTimeout = 10000
            setFixedLengthStreamingMode(body.size)
            setRequestProperty("Content-Type", "application/json")
        }
        val code2: Int
        val text: String
        try {
            conn.outputStream.use { it.write(body) }
            code2 = conn.responseCode
            text = if (code2 == 200) {
                conn.inputStream.use { it.readBytes().toString(Charsets.UTF_8) }
            } else {
                conn.errorStream?.use { it.readBytes().toString(Charsets.UTF_8) } ?: ""
            }
        } finally {
            runCatching { conn.disconnect() }
        }
        if (code2 != 200) {
            val reason = runCatching {
                Json.parseObject(text)["error"] as? String
            }.getOrNull()
            throw IllegalStateException(reason ?: "HTTP $code2")
        }
        val json = runCatching { Json.parseObject(text) }.getOrNull()
            ?: throw IllegalStateException("对方返回的内容无法解析")
        val secret = json["secret"] as? String
            ?: throw IllegalStateException("对方没有返回密钥")
        val peerId = json["deviceId"] as? String ?: throw IllegalStateException("对方没有返回设备号")
        if (peerId == SyncPrefs.deviceId(appContext)) {
            throw IllegalStateException("这是本机自己的地址")
        }
        // 配对成功：密钥 + 地址 + 清同一地址下别的旧设备号一次原子落盘（与 /pair 服务端一致）
        SyncPrefs.savePeerPairing(appContext, peerId, secret, "$host:$port", commit = true)
        return peerId to secret
    }

    // ---------------- 协议细节 ----------------

    private data class Request(
        val method: String,
        val path: String,
        val headers: Map<String, String>,
        val body: ByteArray
    ) {
        fun header(name: String): String? =
            headers.entries.firstOrNull { it.key.equals(name, ignoreCase = true) }?.value
    }

    private data class RequestHead(
        val method: String,
        val path: String,
        val headers: Map<String, String>,
        val contentLength: Long,
        /** 重复出现过的头名（小写）；资源接口对关键头重复直接 400。 */
        val duplicateHeaders: Set<String> = emptySet()
    ) {
        fun header(name: String): String? =
            headers.entries.firstOrNull { it.key.equals(name, ignoreCase = true) }?.value

        fun toRequest(body: ByteArray) = Request(method, path, headers, body)
    }

    /**
     * 只读到请求头为止。body 由调用方按路由上限与认证结果决定读不读、读多少：
     * 未认证的 /sync 调用绝不会在这里先把 32MB body 缓冲进内存。
     * 读头同时受总时限与 socket SO_TIMEOUT 约束，慢速逐字节发送会被断开。
     */
    private fun readHead(input: BufferedInputStream, deadlineMs: Long): RequestHead? {
        val head = ByteArrayOutputStream()
        var last4 = 0
        while (true) {
            if (System.currentTimeMillis() > deadlineMs) return null
            val b = runCatching { input.read() }.getOrElse { return null }
            if (b < 0) return null
            head.write(b)
            last4 = (last4 shl 8) or b
            if (last4 == 0x0D0A0D0A) break // \r\n\r\n
            if (head.size() > MAX_HEADER_BYTES) return null
        }
        val headText = head.toString("ISO-8859-1")
        val lines = headText.split("\r\n")
        val requestLine = lines.firstOrNull()?.split(" ") ?: return null
        if (requestLine.size < 2) return null
        val headers = LinkedHashMap<String, String>()
        val seenHeaderNames = HashSet<String>()
        val duplicateHeaders = LinkedHashSet<String>()
        lines.drop(1).forEach { line ->
            val idx = line.indexOf(':')
            if (idx > 0) {
                val name = line.substring(0, idx).trim()
                val lower = name.lowercase()
                if (!seenHeaderNames.add(lower)) duplicateHeaders += lower
                headers[name] = line.substring(idx + 1).trim()
            }
        }
        // 缺 Content-Length 时：没有 body 就当 0，声明了 chunked 就拒绝（我们不发 chunked）
        val chunked = headers.entries.any {
            it.key.equals("Transfer-Encoding", true) && it.value.contains("chunked", true)
        }
        if (chunked) return null
        val lengthHeader = headers.entries.firstOrNull { it.key.equals("Content-Length", true) }?.value
        val length = if (lengthHeader == null) 0L else (lengthHeader.trim().toLongOrNull() ?: return null)
        if (length < 0L) return null
        return RequestHead(requestLine[0], requestLine[1], headers, length, duplicateHeaders)
    }

    /** 按精确 Content-Length 读满 body；半截/超时都当请求损坏，不拿不完整的数据去验签或解析。 */
    private fun readBody(input: BufferedInputStream, length: Int, deadlineMs: Long): ByteArray? {
        if (length == 0) return ByteArray(0)
        val body = ByteArray(length)
        var read = 0
        while (read < length) {
            if (System.currentTimeMillis() > deadlineMs) return null
            val n = runCatching { input.read(body, read, length - read) }.getOrElse { return null }
            if (n <= 0) return null
            read += n
        }
        return body
    }

    /**
     * 提前拒绝（401/429）时，如果对端声明的是一个小请求体，就把剩余字节读掉再关连接：
     * 只丢弃、不缓存，目的是让仍在发送小 body 的正常对端能收到 401/429 而不是被 TCP RST 打断。
     * 声明长度超过上限的请求直接返回、不读——未认证请求不会让服务端分配或读取大 body。
     */
    private fun drainAfterReject(socket: Socket, input: BufferedInputStream, declaredLength: Long) {
        if (declaredLength <= 0L || declaredLength > MAX_AUTH_REJECT_DRAIN_BYTES) return
        val previous = runCatching { socket.soTimeout }.getOrDefault(readTimeoutMs)
        try {
            runCatching { socket.soTimeout = DRAIN_TIMEOUT_MS }
            val buf = ByteArray(8 * 1024)
            var left = declaredLength
            val deadline = System.currentTimeMillis() + DRAIN_BUDGET_MS
            while (left > 0 && System.currentTimeMillis() < deadline) {
                val n = runCatching {
                    input.read(buf, 0, minOf(buf.size.toLong(), left).toInt())
                }.getOrElse { -1 }
                if (n <= 0) break
                left -= n
            }
        } finally {
            runCatching { socket.soTimeout = previous }
        }
    }

    private fun respondJson(
        out: OutputStream,
        code: Int,
        payload: Map<String, Any?>,
        extraHeaders: Map<String, String> = emptyMap()
    ) {
        val body = Json.write(payload).toByteArray(Charsets.UTF_8)
        val extra = extraHeaders.entries.joinToString("") { "${it.key}: ${it.value}\r\n" }
        val header = "HTTP/1.1 $code ${if (code == 200) "OK" else "Error"}\r\n" +
            "Content-Type: application/json; charset=utf-8\r\n" +
            extra +
            "X-Device-Id: ${SyncPrefs.deviceId(appContext)}\r\n" +
            "Connection: close\r\n" +
            "Content-Length: ${body.size}\r\n\r\n"
        out.write(header.toByteArray(Charsets.US_ASCII))
        out.write(body)
        out.flush()
    }

    private fun respondBytes(out: OutputStream, body: ByteArray, signature: String) {
        val header = "HTTP/1.1 200 OK\r\n" +
            "Content-Type: application/zip\r\n" +
            "X-Signature: $signature\r\n" +
            "X-Device-Id: ${SyncPrefs.deviceId(appContext)}\r\n" +
            "Connection: close\r\n" +
            "Content-Length: ${body.size}\r\n\r\n"
        out.write(header.toByteArray(Charsets.US_ASCII))
        out.write(body)
        out.flush()
    }

    private fun randomSecret(): String {
        val bytes = ByteArray(32)
        secureRandom.nextBytes(bytes)
        return bytes.joinToString("") { "%02x".format(it) }
    }

    /** 校验并解析 hex 密钥；坏 key 直接当不存在，不再让 HMAC 抛异常把连接打断。 */
    private fun hexToBytes(hex: String): ByteArray? {
        if (hex.length != 64) return null
        if (!hex.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }) return null
        return ByteArray(hex.length / 2) { i ->
            hex.substring(i * 2, i * 2 + 2).toInt(16).toByte()
        }
    }

    /** HMAC-SHA256(secret, body) → 小写 hex；secret/签名格式不合法返回 null。 */
    internal fun sign(secret: String, body: ByteArray): String? = runCatching {
        val key = hexToBytes(secret) ?: return null
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key, "HmacSHA256"))
        mac.doFinal(body).joinToString("") { "%02x".format(it) }
    }.getOrNull()

    /** 常量时间校验 HMAC-SHA256(secret, body)；大小写 hex 都接受（服务端/PC 端兼容）。 */
    internal fun verify(secret: String, body: ByteArray, signature: String): Boolean {
        val given = signature.trim().lowercase()
        if (given.isEmpty()) return false
        val expected = sign(secret, body) ?: return false
        // 常量时间比较，避免按字节泄露信息
        return MessageDigest.isEqual(
            expected.toByteArray(Charsets.US_ASCII),
            given.toByteArray(Charsets.US_ASCII)
        )
    }

    /** 签名头必须是 64 位 hex，否则不读 body 直接 401（提前挡掉畸形/伪造头）。 */
    private fun isHmacHex(signature: String): Boolean =
        signature.length == 64 && signature.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }

    /** 常量时间比较，避免按字符提前返回泄露配对码前缀。 */
    private fun constantTimeEquals(a: String, b: String): Boolean =
        MessageDigest.isEqual(a.toByteArray(Charsets.UTF_8), b.toByteArray(Charsets.UTF_8))

    /** 设备号会作为 SharedPreferences key 后缀 / 配对记录标识，限制为 1–64 位安全字符。 */
    private fun isValidPeerId(id: String): Boolean =
        id.length in 1..64 && id.all {
            it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it == '-' || it == '_'
        }

    /**
     * 严格解析 `IPv4:port`（X-Address 头用；端口必须显式且合法，不能用 [parseAddress] 的缺省端口）。
     * 非法/缺失返回 null；不接受 0.0.0.0。
     */
    private fun parseValidIpv4Endpoint(text: String?): String? {
        val raw = text?.trim().orEmpty()
        if (raw.isEmpty() || raw.length > 300) return null
        if (raw.count { it == ':' } != 1) return null
        val host = raw.substringBefore(':')
        val port = raw.substringAfter(':').toIntOrNull() ?: return null
        if (port !in 1..65535) return null
        if (host == "0.0.0.0") return null
        val parts = host.split('.')
        if (parts.size != 4) return null
        if (parts.any { it.isEmpty() || it.length > 3 || !it.all { c -> c in '0'..'9' } || it.toInt() !in 0..255 }) {
            return null
        }
        return "$host:$port"
    }

    private fun pairLockRemainingMs(): Long = SyncPrefs.pairLockRemainingMs(appContext)

    private fun recordPairFailure() = SyncPrefs.recordPairFailure(appContext)

    private fun clearPairFailures() = SyncPrefs.clearPairFailures(appContext)

    companion object {
        const val PORT = 45871
        /** 单个请求体上限 32MB（一个 bundle 通常几十 KB）。 */
        const val MAX_BODY_BYTES = 32 * 1024 * 1024
        /** /pair 的请求体上限：正常配对 JSON 只有一两百字节，8KB 足够，且未配对也能安全拒绝。 */
        const val PAIR_MAX_BODY_BYTES = 8 * 1024
        /** 读请求头/请求体的 socket 读超时（毫秒），防慢连接长期占用线程。 */
        const val SOCKET_READ_TIMEOUT_MS = 10_000
        /** 单个连接从开始读头到读完 body 的总时限（毫秒）。 */
        const val REQUEST_DEADLINE_MS = 30_000
        /** 同时处理的连接数上限，超过直接 503，避免一连接一线程被耗尽。 */
        const val MAX_CONCURRENT_CONNECTIONS = 8
        /** 超过该大小视为「大 body」：单独限流，避免多个 32MB 请求同时进内存。 */
        const val LARGE_BODY_THRESHOLD_BYTES = 2 * 1024 * 1024
        /** 同时读取大 body 的请求数上限；普通小请求不受影响。 */
        const val MAX_CONCURRENT_LARGE_BODIES = 2

        private const val MAX_HEADER_BYTES = 64 * 1024
        /** 提前拒绝时最多顺手丢弃多少字节的请求体（只丢弃不缓存）；超过就不读直接关。 */
        private const val MAX_AUTH_REJECT_DRAIN_BYTES = 4L * 1024 * 1024
        private const val DRAIN_TIMEOUT_MS = 200
        private const val DRAIN_BUDGET_MS = 500
        private const val BUSY_REJECT_TIMEOUT_MS = 1_000

        private val secureRandom: SecureRandom by lazy { SecureRandom() }
        const val SERVICE_TYPE = "_dshsync._tcp."
        /** mDNS 看门狗检查间隔：重建异常退出的引擎 / 检测本机 IPv4 变化（切 Wi-Fi、开热点、网络恢复）。 */
        private const val MDNS_WATCHDOG_INTERVAL_MS = 5_000L
        /** 发现会话轮询引擎缓存的间隔（只读内存，开销很小）。 */
        private const val DISCOVERY_POLL_MS = 300L

        /** 全进程共用一个实例：端口、mDNS 引擎、配对/发现状态都只该有一份。 */
        @SuppressLint("StaticFieldLeak") // 单例只持有 applicationContext（shared() 传入），不会泄漏 Activity
        @Volatile
        private var shared: LanSync? = null

        fun shared(context: Context): LanSync =
            shared ?: synchronized(this) {
                shared ?: LanSync(context.applicationContext).also { shared = it }
            }

        /** "192.168.1.5:45871" → host + port。 */
        fun parseAddress(address: String): Pair<String, Int>? {
            val host = address.substringBefore(":")
            if (host.isBlank()) return null
            val port = address.substringAfter(":", PORT.toString()).toIntOrNull() ?: PORT
            return host to port
        }

        /** 本机在局域网里的地址，形如 192.168.1.106:45871；拿不到返回 null。 */
        fun localAddress(): String? = runCatching {
            // 与 mDNS 广播同一套网卡策略：优先 wlan/eth/热点，跳过 loopback/VPN/蜂窝(tun/rmnet)/虚拟网卡，仅 IPv4
            MdnsNetwork.localIpv4Address()?.let { "$it:$PORT" }
        }.getOrNull()

        /**
         * 和所有「已配对且有地址」的设备各同步一次。
         *
         * 遇到「对方不认识本机」会**顺手清掉陈旧配对**（旧设备号重装后留下的幽灵条目），
         * 并在结果里列出需要重新配对的设备。
         */
        fun syncAllPaired(context: Context): SyncAllResult {
            val lan = shared(context)
            val peers = SyncPrefs.pairedPeers(context)
                .mapNotNull { id -> SyncPrefs.peerAddress(context, id)?.let { id to it } }
            if (peers.isEmpty()) return SyncAllResult()
            // 本轮第一次实际构建的出站包认领当时已有的本地 op（含它自己 drain 的 outbox）；
            // 本轮后续对端的构建（acknowledgeDrained=false）不认领新产生的 op（例如 B 回包
            // 兜底 drain 出的操作 2，或 B、C 之间新写入的 outbox）。轮末 pendingCount 仍 >0，
            // 即时循环会再跑一整轮，保证已经同步过的 B 也能收到。
            lan.beginOutgoingRound()

            var ok = 0
            var applied = 0
            val unpaired = mutableListOf<String>()
            peers.forEach { (id, address) ->
                val (host, port) = parseAddress(address) ?: return@forEach
                val result = lan.syncWithAddress(host, port, id, acknowledgeDrained = false)
                if (result.ok) {
                    ok++
                    applied += result.applied
                    return@forEach
                }
                when (result.status) {
                    SyncResult.Status.UNPAIRED, SyncResult.Status.PEER_CHANGED -> {
                        unpaired += id
                        // 旧记录已经没用了，删掉；如果这个地址上现在是另一台已配对的设备，把地址挪过去
                        val remote = result.remoteDeviceId
                        SyncPrefs.removePeer(context, id)
                        if (remote != null && remote != id &&
                            SyncPrefs.pairSecret(context, remote) != null
                        ) {
                            SyncPrefs.setPeerAddress(context, remote, address)
                        }
                    }

                    else -> Unit
                }
            }
            return SyncAllResult(
                tried = peers.size,
                ok = ok,
                applied = applied,
                unpaired = unpaired
            )
        }

    }
}
