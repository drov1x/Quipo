package app.quipo.sync.lan

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import java.io.IOException
import java.net.InetSocketAddress
import java.util.Locale
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.Semaphore
import java.util.concurrent.ThreadFactory
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.logging.Level
import java.util.logging.Logger

/**
 * 局域网同步服务端（toPC §10.2）：`GET /hello`、`POST /pair`、`POST /sync`。
 *
 * 只依赖 JDK 自带的 `com.sun.net.httpserver.HttpServer`，不引第三方库；传输层不碰
 * 合并/数据库，所有 bundle 处理都通过 [LanSyncHost]。
 *
 * 安全与资源边界（与 Android 实现对齐并做了 JDK 侧适配）：
 * - `/sync` 先看 `X-Device-Id`/密钥/`X-Signature` 格式，未知设备或畸形签名头在**读 body 之前**
 *   就 401；声明的 `Content-Length > maxSyncBodyBytes`（默认 32 MiB）直接 413，不分配/不读取大 body；
 * - 合法设备读完 body 后做 HMAC-SHA256（secret 是 64 位 hex 解码后的 32 字节，不是 ASCII）常量时间校验；
 * - 大 body 请求（默认 > 2 MiB）单独用信号量限制并发（默认 4），满了快速回 503；
 * - 小 body 的提前拒绝（401/413/429/503）会顺手把已声明的小 body 读掉（只丢弃不缓存），
 *   避免对端还在写 body 时被 TCP RST 打断而收不到错误响应；超过 64 KiB 的声明 body 一律不读；
 * - 固定线程池（默认 8 线程）+ 有界信号量，慢连接/大请求不会无限占线程；
 * - 200 永不为空：有出站 bundle → `application/zip` + `X-Signature`/`X-Device-Id`；
 *   没有 → 签名后的 JSON `{"ok":true,"applied":N,"empty":true,"deviceId":"..."}`。
 *
 * 超时说明（JDK HttpServer 的限制）：
 * `sun.net.httpserver` 不提供按连接/按读取设置 `SO_TIMEOUT` 的公开 API。本类在构造时若发现
 * 对应系统属性未设置，会设置 JVM 级默认值：`sun.net.httpserver.maxReqTime=30`（秒，整个请求
 * 含 body 的总时限）、`sun.net.httpserver.maxRspTime=30`、`sun.net.httpserver.idleInterval=10`
 * （秒，空闲连接）。如果应用/JVM 启动参数已显式设置这些属性，则尊重现有值；若此前已有别的
 * `HttpServer` 先用过，JDK 的全局配置已加载，属性不会再生效。处理器内部还会用
 * [requestTimeoutMs] 检查读 body 的累计耗时，超时回 400。即：慢速逐字节请求有总时限兜底，
 * 但不是严格的“单次 read 10 秒超时”。
 *
 * 典型用法（PC 展示配对码，Android 来配对；之后双向同步）：
 * ```
 * val store = LanPeerStore(File(dataDir, "lan-pair.json"))
 * val server = LanSyncServer(host, store)      // port 默认 45871，监听所有网卡
 * server.start()
 * val code = server.newPairCode()              // 展示给用户；5 分钟有效
 * ...
 * server.stop()
 * ```
 *
 * @param host 引擎适配器；实现需线程安全（服务端可并发处理多个 `/sync`）。
 * @param peerStore 配对关系/配对码/限流状态的持久化存储。
 * @param port 监听端口；传 `0` 让系统分配临时端口（测试用），启动后用 [port] 读取实际端口。
 * @param bindHost 绑定地址；默认 `0.0.0.0` 监听所有网卡，测试可传 `127.0.0.1`。
 * @param advertisedAddress 写入 `/hello` 的对外地址（`ip:port`，缺省端口时用实际监听端口）；
 *        默认 null 自动探测本机局域网 IPv4。NAT/多网卡/测试需要固定地址时显式传入。
 * @param pairRateLimit `/pair` 失败限流阈值；默认协议值（5 次/5 分钟，锁 60s 起，封顶 15 分钟）。
 * @param maxSyncBodyBytes `/sync` 请求体上限；默认 32 MiB（协议值，测试可调小）。
 * @param maxPairBodyBytes `/pair` 请求体上限；默认 8 KiB（协议值，测试可调小）。
 * @param largeBodyThresholdBytes 超过该大小的 body 才占用大 body 并发名额；默认 2 MiB。
 *        大于 [maxSyncBodyBytes] 时等价于不启用大 body 限流（所有合法 body 都按小请求处理）。
 * @param maxConcurrentLargeBodies 同时处理大 body 的上限；默认 4，满则 503。
 * @param executorThreads HTTP 工作线程数；默认 8。
 * @param requestTimeoutMs 处理器内部读 body 的累计时限；默认 30 秒。
 */
class LanSyncServer(
    private val host: LanSyncHost,
    private val peerStore: LanPeerStore,
    port: Int = DEFAULT_PORT,
    val bindHost: String = "0.0.0.0",
    private val advertisedAddress: String? = null,
    private val pairRateLimit: LanPairRateLimit = LanPairRateLimit(),
    private val maxSyncBodyBytes: Long = MAX_SYNC_BODY_BYTES,
    private val maxPairBodyBytes: Long = MAX_PAIR_BODY_BYTES,
    private val largeBodyThresholdBytes: Long = LARGE_BODY_THRESHOLD_BYTES,
    private val maxConcurrentLargeBodies: Int = MAX_CONCURRENT_LARGE_BODIES,
    private val executorThreads: Int = DEFAULT_EXECUTOR_THREADS,
    private val requestTimeoutMs: Long = REQUEST_DEADLINE_MS,
) {

    private val requestedPort: Int = port
    private var actualPort: Int = port
    private val startLock = Any()
    private val largeBodyPermits = Semaphore(maxConcurrentLargeBodies)
    private val logger: Logger = Logger.getLogger(LanSyncServer::class.java.name)

    @Volatile
    private var httpServer: HttpServer? = null

    @Volatile
    private var workerPool: ExecutorService? = null

    init {
        require(bindHost.isNotBlank()) { "bindHost 不能为空" }
        require(requestedPort in 0..65535) { "port 必须在 0..65535" }
        require(maxSyncBodyBytes in 1..MAX_SYNC_BODY_BYTES) {
            "maxSyncBodyBytes 必须在 1..${MAX_SYNC_BODY_BYTES}（协议上限 32 MiB）"
        }
        require(maxPairBodyBytes in 1..MAX_PAIR_BODY_BYTES) {
            "maxPairBodyBytes 必须在 1..${MAX_PAIR_BODY_BYTES}（协议上限 8 KiB）"
        }
        require(largeBodyThresholdBytes >= 0L) { "largeBodyThresholdBytes 必须 >= 0" }
        require(maxConcurrentLargeBodies >= 1) { "maxConcurrentLargeBodies 必须 >= 1" }
        require(executorThreads >= 1) { "executorThreads 必须 >= 1" }
        require(requestTimeoutMs in 1..MAX_REQUEST_TIMEOUT_MS) {
            "requestTimeoutMs 必须在 1..$MAX_REQUEST_TIMEOUT_MS"
        }
        ensureHttpServerTimeouts()
    }

    /** 实际监听端口。启动后是系统分配的真实端口（`port = 0` 时尤其有用）；未启动时为构造参数值。 */
    val port: Int get() = actualPort

    /** 是否正在监听。 */
    val isRunning: Boolean get() = httpServer != null

    // ---------------- 配对码（委托给持久化的 peerStore，供 UI 展示/生成） ----------------

    /** 生成并安装一个新的 6 位配对码（5 分钟有效），同时清零失败记录/限流。 */
    fun newPairCode(): String = peerStore.newPairCode()

    /** [newPairCode] 的别名：生成并安装一个新配对码。 */
    fun generatePairCode(): String = peerStore.newPairCode()

    /** 当前有效配对码；没有生成或已过期返回 null。 */
    fun currentPairCode(): String? = peerStore.currentPairCode()

    /** 当前配对码过期时间戳（毫秒）；没有有效码返回 null。 */
    fun pairCodeExpiresAt(): Long? = peerStore.pairCodeExpiresAt()

    /** 当前配对码剩余毫秒数（0 = 没有或已过期）。 */
    fun pairCodeRemainingMs(): Long = peerStore.pairCodeRemainingMs()

    /** 距离解除 `/pair` 限流还剩多少毫秒（0 = 可以尝试配对）；UI 可据此提示“请 N 秒后再试”。 */
    fun pairLockRemainingMs(): Long = peerStore.pairLockRemainingMs(rateLimit = pairRateLimit)

    /** 作废当前配对码。 */
    fun clearPairCode() = peerStore.clearPairCode()

    // ---------------- 生命周期 ----------------

    /**
     * 启动监听。重复调用是幂等的。
     *
     * @throws IOException 端口被占用/无法绑定，或 `LanSyncHost.deviceId()` 非法。
     */
    fun start() {
        synchronized(startLock) {
            if (httpServer != null) return
            val ownId = host.deviceId()
            require(LanCrypto.isValidDeviceId(ownId)) {
                "LanSyncHost.deviceId() 必须是 1–64 位 [A-Za-z0-9_-]，当前为: $ownId"
            }
            ensureHttpServerTimeouts()
            val server = HttpServer.create(InetSocketAddress(bindHost, requestedPort), 0)
            val workers = Executors.newFixedThreadPool(executorThreads, WorkerThreadFactory())
            try {
                server.executor = workers
                server.createContext("/") { exchange -> handle(exchange) }
                server.start()
            } catch (t: Throwable) {
                runCatching { server.stop(0) }
                runCatching { workers.shutdownNow() }
                throw t
            }
            httpServer = server
            workerPool = workers
            actualPort = server.address.port
        }
    }

    /** 停止监听并释放线程；可重复调用，之后可再次 [start]（`port = 0` 时可能换新端口）。 */
    fun stop() {
        val server: HttpServer?
        val workers: ExecutorService?
        synchronized(startLock) {
            server = httpServer
            workers = workerPool
            httpServer = null
            workerPool = null
        }
        if (server != null) runCatching { server.stop(0) }
        if (workers != null) {
            workers.shutdownNow()
            runCatching { workers.awaitTermination(STOP_WAIT_MS, TimeUnit.MILLISECONDS) }
        }
    }

    // ---------------- 请求分发 ----------------

    private fun handle(exchange: HttpExchange) {
        val ctx = ExchangeContext(exchange, System.currentTimeMillis() + requestTimeoutMs)
        try {
            route(ctx)
        } catch (t: Throwable) {
            if (!ctx.committed) {
                runCatching { sendError(ctx, 500, "server_error", "服务端异常") }
            }
            if (t !is IOException) {
                logger.log(Level.WARNING, "局域网同步请求处理异常: ${exchange.requestURI}", t)
            }
        } finally {
            runCatching { exchange.close() }
        }
    }

    private fun route(ctx: ExchangeContext) {
        val exchange = ctx.exchange
        val method = exchange.requestMethod?.uppercase(Locale.ROOT).orEmpty()
        val path = exchange.requestURI?.path.orEmpty()
        when (path) {
            "/hello" -> if (method == "GET") handleHello(ctx) else methodNotAllowed(ctx, "GET")
            "/pair" -> if (method == "POST") handlePair(ctx) else methodNotAllowed(ctx, "POST")
            "/sync" -> if (method == "POST") handleSync(ctx) else methodNotAllowed(ctx, "POST")
            else -> sendError(ctx, 404, "not_found", "路径不存在")
        }
    }

    // ---------------- GET /hello ----------------

    private fun handleHello(ctx: ExchangeContext) {
        val advertised = advertisedHostPort()
        val address = advertised?.let { LanAddress.format(it.host, it.port) }
        val helloPort = advertised?.port ?: actualPort
        sendJson(
            ctx,
            status = 200,
            payload = linkedMapOf(
                "ok" to true,
                "deviceId" to host.deviceId(),
                "name" to localName(),
                "address" to address,
                "port" to helloPort,
            ),
        )
    }

    // ---------------- POST /pair ----------------

    private fun handlePair(ctx: ExchangeContext) {
        val exchange = ctx.exchange
        // 限流检查在读 body 之前；被锁时顺手丢弃小 body，让对端能收到 429 而不是 RST。
        val lockedBefore = peerStore.pairLockRemainingMs(rateLimit = pairRateLimit)
        if (lockedBefore > 0L) {
            drainRejectBody(ctx)
            sendRateLimited(ctx, lockedBefore)
            return
        }

        val declared = declaredLength(exchange)
        if (declared !is DeclaredLength.Length) {
            sendBadRequest(
                ctx,
                if (declared is DeclaredLength.Chunked) "配对请求必须带 Content-Length（不支持 chunked）"
                else "Content-Length 非法",
            )
            return
        }
        if (declared.value > maxPairBodyBytes) {
            if (declared.value <= REJECT_DRAIN_LIMIT_BYTES) {
                drainExactBody(exchange, declared.value, REJECT_DRAIN_BUDGET_MS)
            }
            sendError(ctx, 413, "payload_too_large", "配对请求太大")
            return
        }
        val body = readExactBody(exchange, declared.value, ctx.deadlineMs)
        if (body == null) {
            sendBadRequest(ctx, "配对请求体读取失败或超时")
            return
        }
        val json = LanJson.parseObject(body.toString(Charsets.UTF_8))
        if (json == null) {
            sendBadRequest(ctx, "请求体不是合法 JSON")
            return
        }

        val code = (json["code"] as? String)?.trim()
        val peerId = (json["deviceId"] as? String)?.trim()
        if (peerId != null && peerId.isNotEmpty() && !LanCrypto.isValidDeviceId(peerId)) {
            sendBadRequest(ctx, "设备号格式不对")
            return
        }
        // 可选扩展字段：PC↔PC 配对时带上对端展示名；Android 不发送，忽略即可。
        val name = ((json["name"] as? String) ?: (json["selfName"] as? String))?.trim().orEmpty()
        val selfAddress = (json["selfAddress"] as? String)?.trim()?.takeIf { it.isNotEmpty() }
        val address = selfAddress?.let { LanAddress.canonical(it, LanAddress.DEFAULT_PORT) }
            ?: remoteFallbackAddress(exchange)
        val outcome = peerStore.attemptPair(
            code = code,
            peerId = peerId.orEmpty(),
            name = name,
            address = address.orEmpty(),
            rateLimit = pairRateLimit,
        )
        when (outcome) {
            is LanPeerStore.PairAttemptResult.Locked -> sendRateLimited(ctx, outcome.remainingMs)
            LanPeerStore.PairAttemptResult.BadCode -> sendError(
                ctx, 401, "bad_pair_code", "配对码无效或已过期",
            )
            is LanPeerStore.PairAttemptResult.Success -> sendJson(
                ctx,
                status = 200,
                payload = linkedMapOf(
                    "ok" to true,
                    "deviceId" to host.deviceId(),
                    "name" to localName(),
                    "secret" to outcome.peer.secretHex,
                ),
            )
        }
    }

    // ---------------- POST /sync ----------------

    private fun handleSync(ctx: ExchangeContext) {
        val exchange = ctx.exchange
        val peerId = exchange.requestHeaders.getFirst("X-Device-Id")?.trim().orEmpty()
        val signature = exchange.requestHeaders.getFirst("X-Signature")?.trim().orEmpty()
        val secret = if (peerId.isEmpty()) null else peerStore.secret(peerId)
        // 认证头预检：未知设备 / 缺密钥 / 签名头不是 64 位 hex → 401，不读大 body。
        if (peerId.isEmpty() || secret == null || !LanCrypto.isHmacHex(signature)) {
            drainRejectBody(ctx)
            sendError(ctx, 401, "unpaired", "未配对或签名无效")
            return
        }

        val declared = declaredLength(exchange)
        if (declared !is DeclaredLength.Length) {
            sendBadRequest(
                ctx,
                if (declared is DeclaredLength.Chunked) "请求必须带 Content-Length（不支持 chunked）"
                else "Content-Length 非法",
            )
            return
        }
        val length = declared.value
        if (length > maxSyncBodyBytes) {
            if (length <= REJECT_DRAIN_LIMIT_BYTES) {
                drainExactBody(exchange, length, REJECT_DRAIN_BUDGET_MS)
            }
            sendError(ctx, 413, "payload_too_large", "请求体太大")
            return
        }

        val large = length > largeBodyThresholdBytes
        if (large && !largeBodyPermits.tryAcquire()) {
            if (length <= REJECT_DRAIN_LIMIT_BYTES) {
                drainExactBody(exchange, length, REJECT_DRAIN_BUDGET_MS)
            }
            sendBusy(ctx)
            return
        }
        try {
            val body = readExactBody(exchange, length, ctx.deadlineMs)
            if (body == null) {
                sendBadRequest(ctx, "请求体读取失败或超时")
                return
            }
            if (!LanCrypto.verifyHmac(secret, body, signature)) {
                sendError(ctx, 401, "unpaired", "未配对或签名无效")
                return
            }
            // 成功验签后按 X-Address / 连接来源刷新对端地址（与 Android 对齐）。
            // mDNS 仍只提示、不自动改写；这里已通过 HMAC 认证，持有共享密钥的对端才可能触发。
            learnPeerAddress(exchange, peerId)

            var applied = 0
            if (body.isNotEmpty()) {
                applied = try {
                    host.applyIncomingBundle(body)
                } catch (t: Throwable) {
                    logger.log(Level.WARNING, "应用对端 bundle 失败 peer=$peerId", t)
                    sendError(ctx, 500, "server_error", "服务端处理失败")
                    return
                }
                runCatching { host.onApplied(applied, peerId) }
            }

            val outgoing = try {
                host.buildOutgoingBundle()
            } catch (t: Throwable) {
                logger.log(Level.WARNING, "生成本机 bundle 失败 peer=$peerId", t)
                sendError(ctx, 500, "server_error", "服务端处理失败")
                return
            }
            if (outgoing == null || outgoing.isEmpty()) {
                // 协议要求“无内容”也必须回 200 JSON，不能回空 body；JSON 也签名。
                val payload = linkedMapOf<String, Any?>(
                    "ok" to true,
                    "applied" to applied,
                    "empty" to true,
                    "deviceId" to host.deviceId(),
                )
                val payloadBytes = LanJson.write(payload).toByteArray(Charsets.UTF_8)
                val responseSignature = LanCrypto.hmacSha256Hex(secret, payloadBytes)
                if (responseSignature == null) {
                    sendError(ctx, 500, "server_error", "服务端处理失败")
                    return
                }
                sendJson(ctx, status = 200, payload = payload, signature = responseSignature)
            } else {
                val responseSignature = LanCrypto.hmacSha256Hex(secret, outgoing)
                if (responseSignature == null) {
                    sendError(ctx, 500, "server_error", "服务端处理失败")
                    return
                }
                sendZip(ctx, outgoing, responseSignature)
            }
        } finally {
            if (large) largeBodyPermits.release()
        }
    }

    // ---------------- 响应发送 ----------------

    private fun sendJson(
        ctx: ExchangeContext,
        status: Int,
        payload: Map<String, Any?>,
        extraHeaders: Map<String, String> = emptyMap(),
        signature: String? = null,
    ) {
        val exchange = ctx.exchange
        val body = LanJson.write(payload).toByteArray(Charsets.UTF_8)
        val headers = exchange.responseHeaders
        headers.set("Content-Type", "application/json; charset=utf-8")
        headers.set("X-Device-Id", host.deviceId())
        headers.set("Cache-Control", "no-store")
        if (signature != null) headers.set("X-Signature", signature)
        extraHeaders.forEach { (key, value) -> headers.set(key, value) }
        exchange.sendResponseHeaders(status, body.size.toLong())
        ctx.committed = true
        exchange.responseBody.use { it.write(body) }
    }

    private fun sendZip(ctx: ExchangeContext, bytes: ByteArray, signature: String) {
        val exchange = ctx.exchange
        val headers = exchange.responseHeaders
        headers.set("Content-Type", "application/zip")
        headers.set("X-Signature", signature)
        headers.set("X-Device-Id", host.deviceId())
        headers.set("Cache-Control", "no-store")
        exchange.sendResponseHeaders(200, bytes.size.toLong())
        ctx.committed = true
        exchange.responseBody.use { it.write(bytes) }
    }

    private fun sendError(
        ctx: ExchangeContext,
        status: Int,
        code: String,
        message: String,
        extraHeaders: Map<String, String> = emptyMap(),
        extraFields: Map<String, Any?> = emptyMap(),
    ) {
        val payload = linkedMapOf<String, Any?>(
            "ok" to false,
            "code" to code,
            "deviceId" to runCatching { host.deviceId() }.getOrDefault(""),
            "error" to message,
        )
        payload.putAll(extraFields)
        sendJson(ctx, status = status, payload = payload, extraHeaders = extraHeaders)
    }

    private fun sendBadRequest(ctx: ExchangeContext, message: String) {
        sendError(ctx, 400, "bad_request", message)
    }

    private fun sendRateLimited(ctx: ExchangeContext, remainingMs: Long) {
        val retryAfter = ((remainingMs + 999L) / 1000L).coerceAtLeast(1L)
        sendError(
            ctx,
            status = 429,
            code = "paired_too_many",
            message = "配对尝试次数太多，请 $retryAfter 秒后再试",
            extraHeaders = mapOf("Retry-After" to retryAfter.toString()),
            extraFields = mapOf("retryAfter" to retryAfter.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()),
        )
    }

    private fun sendBusy(ctx: ExchangeContext) {
        sendError(
            ctx,
            status = 503,
            code = "server_busy",
            message = "服务繁忙，请稍后再试",
            extraHeaders = mapOf("Retry-After" to "1"),
        )
    }

    private fun methodNotAllowed(ctx: ExchangeContext, allow: String) {
        sendError(
            ctx,
            status = 405,
            code = "method_not_allowed",
            message = "不支持的请求方法（该路径只支持 $allow）",
            extraHeaders = mapOf("Allow" to allow),
        )
    }

    // ---------------- 请求体读取与上限 ----------------

    private sealed class DeclaredLength {
        data class Length(val value: Long) : DeclaredLength()
        object Chunked : DeclaredLength()
        object Invalid : DeclaredLength()
    }

    /**
     * 解析声明的 body 长度（只看头，不读 body）。
     * 缺 `Content-Length` 且没有 `Transfer-Encoding` 时按 0 处理（POST 空 body 合法）。
     * `Transfer-Encoding: chunked` 直接拒绝：协议要求固定 Content-Length，服务端也只接受定长 body。
     */
    private fun declaredLength(exchange: HttpExchange): DeclaredLength {
        val transferEncoding = exchange.requestHeaders.getFirst("Transfer-Encoding")
        if (!transferEncoding.isNullOrBlank()) {
            if (transferEncoding.contains("chunked", ignoreCase = true)) return DeclaredLength.Chunked
            if (!transferEncoding.equals("identity", ignoreCase = true)) return DeclaredLength.Invalid
        }
        val rawValues = exchange.requestHeaders["Content-Length"] ?: emptyList()
        if (rawValues.isEmpty()) return DeclaredLength.Length(0L)
        val parsed = rawValues.map { raw ->
            raw.trim().toLongOrNull() ?: return DeclaredLength.Invalid
        }
        if (parsed.distinct().size != 1) return DeclaredLength.Invalid
        val value = parsed.first()
        if (value < 0L) return DeclaredLength.Invalid
        return DeclaredLength.Length(value)
    }

    /**
     * 按声明的长度读满 body；EOF 提前到达或超过请求截止时间返回 null。
     * 不会读取超过声明的字节数。
     */
    private fun readExactBody(exchange: HttpExchange, length: Long, deadlineMs: Long): ByteArray? {
        if (length == 0L) return ByteArray(0)
        if (length < 0L || length > Int.MAX_VALUE.toLong()) return null
        val body = ByteArray(length.toInt())
        val input = exchange.requestBody
        var offset = 0
        while (offset < body.size) {
            if (System.currentTimeMillis() > deadlineMs) return null
            val n = try {
                input.read(body, offset, body.size - offset)
            } catch (_: IOException) {
                return null
            }
            if (n < 0) return null
            if (n > 0) offset += n
        }
        return body
    }

    /** 提前拒绝时最多顺手丢弃这么多字节（只丢弃不缓存）；超过就不读、直接回错误并关连接。 */
    private fun drainRejectBody(ctx: ExchangeContext) {
        val declared = declaredLength(ctx.exchange)
        if (declared is DeclaredLength.Length && declared.value > 0L && declared.value <= REJECT_DRAIN_LIMIT_BYTES) {
            drainExactBody(ctx.exchange, declared.value, REJECT_DRAIN_BUDGET_MS)
        }
    }

    private fun drainExactBody(exchange: HttpExchange, length: Long, budgetMs: Long) {
        if (length <= 0L || length > REJECT_DRAIN_LIMIT_BYTES) return
        val input = exchange.requestBody
        val buffer = ByteArray(minOf(8 * 1024L, length).toInt())
        var left = length
        val deadline = System.currentTimeMillis() + budgetMs
        try {
            while (left > 0L && System.currentTimeMillis() < deadline) {
                val toRead = minOf(buffer.size.toLong(), left).toInt()
                val n = input.read(buffer, 0, toRead)
                if (n <= 0) break
                left -= n
            }
        } catch (_: IOException) {
            // 对端已断开；无需处理。
        }
    }

    // ---------------- 地址与名称 ----------------

    private fun advertisedHostPort(): LanAddress.HostPort? {
        val fallbackPort = if (actualPort in 1..65535) actualPort else LanAddress.DEFAULT_PORT
        val configured = advertisedAddress?.trim().orEmpty()
        if (configured.isNotEmpty()) {
            LanAddress.parse(configured, fallbackPort)?.let { return it }
        }
        return LanAddress.parse(LanAddress.defaultLocalAddress(fallbackPort), LanAddress.DEFAULT_PORT)
    }

    /** 对端没给可达地址时的兜底：本次连接来源 IP + 本机监听端口。 */
    private fun remoteFallbackAddress(exchange: HttpExchange): String? {
        val ip = exchange.remoteAddress?.address?.hostAddress?.substringBefore('%')?.takeIf { it.isNotBlank() }
            ?: return null
        val port = if (actualPort in 1..65535) actualPort else LanAddress.DEFAULT_PORT
        return LanAddress.format(ip, port)
    }

    private fun learnPeerAddress(exchange: HttpExchange, peerId: String) {
        val peer = peerStore.peer(peerId) ?: return
        val fromHeader = exchange.requestHeaders.getFirst("X-Address")
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?.let { LanAddress.canonical(it, LanAddress.DEFAULT_PORT) }
        val learned = fromHeader ?: remoteFallbackAddress(exchange) ?: return
        if (peer.address.isNotBlank() && LanAddress.sameEndpoint(peer.address, learned)) return
        runCatching { peerStore.setPeerAddress(peerId, learned) }
    }

    /**
     * 本机展示名：优先 peerStore 里持久化的 localName（非空时覆盖 host），否则 host.deviceName()，
     * 再空则退回 deviceId。这样上层既可以直接 `setLocalDeviceName`，也可以让 host 自己管名字。
     */
    private fun localName(): String =
        peerStore.localDeviceName().trim()
            .ifBlank { host.deviceName().trim() }
            .ifBlank { host.deviceId() }

    // ---------------- 内部类型 ----------------

    private class ExchangeContext(val exchange: HttpExchange, val deadlineMs: Long) {
        /** 是否已开始发送响应（sendResponseHeaders 之后不能再改成 500）。 */
        var committed: Boolean = false
    }

    private class WorkerThreadFactory : ThreadFactory {
        private val counter = AtomicInteger(1)
        override fun newThread(r: Runnable): Thread =
            Thread(r, "sync-lan-http-${counter.getAndIncrement()}").apply { isDaemon = true }
    }

    companion object {
        const val DEFAULT_PORT: Int = LanAddress.DEFAULT_PORT

        /** `/sync` 请求体上限：32 MiB（协议值）。 */
        const val MAX_SYNC_BODY_BYTES: Long = 32L * 1024 * 1024

        /** `/pair` 请求体上限：8 KiB（协议值）。 */
        const val MAX_PAIR_BODY_BYTES: Long = 8L * 1024

        /** 超过该大小视为“大 body”，单独占用并发名额；默认 2 MiB（对齐 Android）。 */
        const val LARGE_BODY_THRESHOLD_BYTES: Long = 2L * 1024 * 1024

        /** 同时读取大 body 的上限；超出回 503。 */
        const val MAX_CONCURRENT_LARGE_BODIES: Int = 4

        /** 单请求总时限（毫秒）。 */
        const val REQUEST_DEADLINE_MS: Long = 30_000L

        /** 空闲连接/读取的期望上限（秒）；JDK HttpServer 用全局 idleInterval 近似。 */
        const val SOCKET_READ_TIMEOUT_MS: Int = 10_000

        const val DEFAULT_EXECUTOR_THREADS: Int = 8

        /** 提前拒绝时允许顺手丢弃的 body 上限。 */
        const val REJECT_DRAIN_LIMIT_BYTES: Long = 64L * 1024

        private const val REJECT_DRAIN_BUDGET_MS: Long = 500L
        private const val MAX_REQUEST_TIMEOUT_MS: Long = 10 * 60 * 1000L
        private const val STOP_WAIT_MS: Long = 2_000L

        /**
         * JDK HttpServer 的请求/响应/空闲超时是 JVM 级系统属性，只在 `ServerConfig` 首次加载时读取。
         * 这里只在属性为空时设置默认值（30s / 30s / 10s），不覆盖应用显式配置。
         */
        @Synchronized
        private fun ensureHttpServerTimeouts() {
            setIfAbsent("sun.net.httpserver.maxReqTime", "30")
            setIfAbsent("sun.net.httpserver.maxRspTime", "30")
            setIfAbsent("sun.net.httpserver.idleInterval", "10")
        }

        private fun setIfAbsent(key: String, value: String) {
            if (System.getProperty(key) == null) {
                runCatching { System.setProperty(key, value) }
            }
        }
    }
}
