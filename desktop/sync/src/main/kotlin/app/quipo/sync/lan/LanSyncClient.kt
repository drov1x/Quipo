package app.quipo.sync.lan

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpHeaders
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.net.http.HttpTimeoutException
import java.time.Duration
import java.util.Locale

/**
 * 一次「本机 → 对端」局域网同步的结果。
 *
 * 与 Android 的 `SyncResult` 对齐，但把传输层关心的事实都单独列出来：
 * - [applied]：本次从对端 bundle **本机**实际应用的 op 数（`host.applyIncomingBundle` 的返回值）；
 * - [received]：是否收到并**接受**了对端 bundle（zip，且通过验签与设备号校验）；
 *   `false` 且成功表示对端没有数据（JSON ack）；被拒绝的响应一律为 `false`；
 * - [sent] / [sentBytes]：本机是否发了非空 bundle、发了多少字节（空 body 表示本机没有变更）；
 * - [peerApplied]：对端在 JSON ack 里报告的“它应用了本机多少条”（仅 JSON ack 时可得；zip 响应没有该字段）；
 * - [status]/[httpStatus]/[errorCode]/[retryAfterSeconds]：失败时给 UI/重试策略用。
 */
data class LanSyncResult(
    val status: Status,
    val applied: Int = 0,
    val received: Boolean = false,
    val sent: Boolean = false,
    val sentBytes: Int = 0,
    val receivedBytes: Int = 0,
    val peerApplied: Int? = null,
    val remoteDeviceId: String? = null,
    val message: String? = null,
    val httpStatus: Int? = null,
    val errorCode: String? = null,
    val retryAfterSeconds: Int? = null,
) {
    val ok: Boolean get() = status == Status.OK

    enum class Status {
        /** 传输成功：zip 已验签并应用，或对端 JSON ack 表示它没有数据。 */
        OK,
        /** 本机没有该设备的密钥，或对端 401（对方不认识本机）：需要（重新）配对，不要无限重试。 */
        UNPAIRED,
        /** 这个地址上现在是另一台设备（deviceId 变了）；需要重新配对。 */
        PEER_CHANGED,
        /** 连不上：连接拒绝、超时、网络中断；下一轮可重试。 */
        UNREACHABLE,
        /** 对端响应签名不对、bundle 没签名，或响应缺少可验证的 X-Device-Id；已拒绝应用。 */
        BAD_SIGNATURE,
        /** 非 200 HTTP（429/413/503/500/400 等），或 200 但响应无法解析/为空。 */
        HTTP_ERROR,
        /** 对端 bundle 验签通过，但本机 `applyIncomingBundle` 抛异常（数据被拒绝）。 */
        APPLY_FAILED,
        /** 本机侧问题：地址格式不对、未配置 LanSyncHost、本机 bundle 生成失败、密钥损坏。 */
        LOCAL_ERROR,
    }
}

/** `GET /hello` 的结果。 */
data class LanHelloResult(
    val ok: Boolean,
    val deviceId: String? = null,
    val name: String? = null,
    /** 对端自报的 `ip:port`（可能是局域网地址）；解析失败/未提供为 null。 */
    val address: String? = null,
    val port: Int? = null,
    val message: String? = null,
    val httpStatus: Int? = null,
    /** 资源接口版本（`/hello` 的可选 `resourceApi`）；旧 Android 没有该字段时为 null。 */
    val resourceApi: Int? = null,
    /** 支持的资源类型（`/hello` 的可选 `resources`，例如 `whitenoise`）；旧 Android 为空。 */
    val resources: List<String> = emptyList(),
)

/** `POST /pair` 的结果；成功时 [peer] 已写入 [LanPeerStore]（含 secret 与地址）。 */
data class LanPairResult(
    val ok: Boolean,
    val peer: LanPeerStore.Peer? = null,
    val remoteDeviceId: String? = null,
    val message: String? = null,
    val errorCode: String? = null,
    val httpStatus: Int? = null,
    val retryAfterSeconds: Int? = null,
) {
    val deviceId: String? get() = peer?.deviceId ?: remoteDeviceId
    val secretHex: String? get() = peer?.secretHex
}

/**
 * 局域网同步客户端（toPC §10.3）：`hello` / `pair` / `sync`。
 *
 * 只依赖 JDK `java.net.http.HttpClient`，与 [LanSyncServer] 共用同一套地址解析、HMAC 与 JSON 工具。
 *
 * 行为要点：
 * - `sync(address)` 先用 `地址 → 已配对设备` 找密钥；找不到时 `GET /hello`，按真实 deviceId
 *   找本机是否已保存该设备的密钥（地址变了但设备没变）。都没有 → `UNPAIRED`，不会盲目 POST；
 * - 发送固定 `Content-Length`（不用 chunked），带 `X-Device-Id`、`X-Signature`、可选 `X-Address`；
 * - 200 响应：空 body → 失败；JSON → 带签名必须验签，`ok:true` 视为对端无数据；
 *   zip → **必须**带合法签名且 `X-Device-Id` 必须与已配对设备一致，才交给 host 应用；
 * - 401 → 再 `GET /hello` 区分 `PEER_CHANGED` / `UNPAIRED`，只诊断，不自动无限重试；
 * - 所有网络失败都转成结构化结果，不向 UI 抛异常（本地参数错误除外，也转成 `LOCAL_ERROR`）。
 *
 * @param peerStore 已配对设备与本地名称的持久化存储。
 * @param host 同步引擎适配器；`hello` 不需要它，`pair`/`sync` 需要本机 deviceId 和 bundle 能力。
 *        也可以在 `pair`/`sync` 调用时临时传入覆盖，方便上层把 host 延迟创建。
 * @param localAddress 本机对外地址（`ip:port`）；用于配对 body 的 `selfAddress` 和 `/sync` 的
 *        `X-Address`。null 时自动探测本机局域网 IPv4 + [localPort]。
 * @param localPort 自动探测本机地址时使用的端口；默认协议端口 45871。本机服务端用了别的端口时传真实端口。
 * @param defaultPort `address` 参数没写端口时使用的缺省端口；默认 45871。
 * @param connectTimeoutMs TCP 连接超时；默认 4 秒。
 * @param requestTimeoutMs `/sync` 请求总超时；默认 30 秒。
 * @param helloTimeoutMs `/hello` 超时；默认 min(requestTimeoutMs, 5 秒)。
 * @param pairTimeoutMs `/pair` 超时；默认 min(requestTimeoutMs, 10 秒)。
 * @param maxSyncResponseBytes 接受的 `/sync` 响应体上限；默认 32 MiB，超过按失败处理（避免被超大响应打爆内存）。
 */
class LanSyncClient(
    private val peerStore: LanPeerStore,
    private val host: LanSyncHost? = null,
    private val localAddress: String? = null,
    private val localPort: Int = LanAddress.DEFAULT_PORT,
    private val defaultPort: Int = LanAddress.DEFAULT_PORT,
    private val connectTimeoutMs: Long = DEFAULT_CONNECT_TIMEOUT_MS,
    private val requestTimeoutMs: Long = DEFAULT_REQUEST_TIMEOUT_MS,
    private val helloTimeoutMs: Long = minOf(requestTimeoutMs, DEFAULT_HELLO_TIMEOUT_MS),
    private val pairTimeoutMs: Long = minOf(requestTimeoutMs, DEFAULT_PAIR_TIMEOUT_MS),
    private val maxSyncResponseBytes: Long = MAX_SYNC_RESPONSE_BYTES,
    private val maxHelloResponseBytes: Long = MAX_HELLO_RESPONSE_BYTES,
    private val maxPairResponseBytes: Long = MAX_PAIR_RESPONSE_BYTES,
) {

    init {
        require(localPort in 1..65535) { "localPort 必须在 1..65535" }
        require(defaultPort in 1..65535) { "defaultPort 必须在 1..65535" }
        require(connectTimeoutMs > 0L) { "connectTimeoutMs 必须 > 0" }
        require(requestTimeoutMs > 0L) { "requestTimeoutMs 必须 > 0" }
        require(helloTimeoutMs > 0L) { "helloTimeoutMs 必须 > 0" }
        require(pairTimeoutMs > 0L) { "pairTimeoutMs 必须 > 0" }
        require(maxSyncResponseBytes > 0L) { "maxSyncResponseBytes 必须 > 0" }
        require(maxHelloResponseBytes > 0L) { "maxHelloResponseBytes 必须 > 0" }
        require(maxPairResponseBytes > 0L) { "maxPairResponseBytes 必须 > 0" }
    }

    private val http: HttpClient by lazy {
        HttpClient.newBuilder()
            // 服务端是 HTTP/1.1（JDK HttpServer 不支持 h2c）；明确禁用 HTTP/2 升级尝试。
            .version(HttpClient.Version.HTTP_1_1)
            .connectTimeout(Duration.ofMillis(connectTimeoutMs))
            .followRedirects(HttpClient.Redirect.NEVER)
            .build()
    }

    // ---------------- hello ----------------

    /**
     * `GET /hello`（无需配对）。失败也返回结构化结果，不抛异常。
     */
    fun hello(address: String): LanHelloResult {
        val hp = LanAddress.parse(address, defaultPort)
            ?: return LanHelloResult(ok = false, message = "地址格式不对：$address")
        val uri = uriFor(hp, "/hello")
            ?: return LanHelloResult(ok = false, message = "地址格式不对：$address")
        val request = HttpRequest.newBuilder(uri)
            .GET()
            .timeout(Duration.ofMillis(helloTimeoutMs))
            .header("Accept", "application/json")
            .build()
        val reply = try {
            execute(request, maxHelloResponseBytes)
        } catch (e: Exception) {
            return LanHelloResult(ok = false, message = failureMessage(e))
        }
        val error = parseError(reply.body)
        if (reply.status != 200) {
            return LanHelloResult(
                ok = false,
                message = error.message ?: "对方返回 HTTP ${reply.status}",
                httpStatus = reply.status,
            )
        }
        val json = LanJson.parseObject(reply.body.toString(Charsets.UTF_8))
            ?: return LanHelloResult(ok = false, message = "对方返回的内容无法解析", httpStatus = 200)
        if (json["ok"] != true) {
            return LanHelloResult(
                ok = false,
                message = error.message ?: "对方返回了失败状态",
                httpStatus = 200,
            )
        }
        val deviceId = (json["deviceId"] as? String)?.trim()
        if (deviceId.isNullOrEmpty() || !LanCrypto.isValidDeviceId(deviceId)) {
            return LanHelloResult(ok = false, message = "对方没有返回合法设备号", httpStatus = 200)
        }
        val name = (json["name"] as? String)?.trim()?.takeIf { it.isNotEmpty() }
        val advertised = (json["address"] as? String)?.trim()?.takeIf { it.isNotEmpty() }
        val port = (json["port"] as? Number)?.toInt()?.takeIf { it in 1..65535 } ?: hp.port
        // 可选资源能力字段：旧 Android 不返回，保持 null/空列表。
        val resourceApi = (json["resourceApi"] as? Number)?.toInt()?.takeIf { it >= 0 }
        val resources = (json["resources"] as? List<*>)
            ?.mapNotNull { (it as? String)?.trim()?.takeIf(String::isNotEmpty) }
            ?: emptyList()
        return LanHelloResult(
            ok = true,
            deviceId = deviceId,
            name = name,
            address = advertised,
            port = port,
            httpStatus = 200,
            resourceApi = resourceApi,
            resources = resources,
        )
    }

    // ---------------- pair ----------------

    /**
     * 向 `address` 发起配对：`POST /pair {code, deviceId, selfAddress}`。
     *
     * 成功（200 且 `ok:true`、secret 为 64 位 hex、deviceId 合法）时把对端 secret 与地址写入
     * [peerStore]（同一地址的上一个设备号会被清掉），并返回 [LanPairResult.peer]。
     * 失败（401 配对码错误、429 限流、413 太大、网络错误等）返回 `ok=false` 与 `errorCode`/`httpStatus`。
     *
     * @param selfAddress 本机可达地址；null/空串时自动探测（见构造函数说明）。
     * @param host 临时覆盖构造时的 host（`pair` 需要本机 deviceId）。
     */
    fun pair(
        address: String,
        code: String,
        selfAddress: String? = null,
        host: LanSyncHost? = null,
    ): LanPairResult {
        val h = host ?: this.host
            ?: return LanPairResult(ok = false, message = "未配置 LanSyncHost，无法配对")
        val hp = LanAddress.parse(address, defaultPort)
            ?: return LanPairResult(ok = false, message = "地址格式不对：$address")
        val uri = uriFor(hp, "/pair")
            ?: return LanPairResult(ok = false, message = "地址格式不对：$address")
        val ownId = h.deviceId()
        val payload = linkedMapOf<String, Any?>(
            "code" to code.trim(),
            "deviceId" to ownId,
            "selfAddress" to resolvedSelfAddress(selfAddress),
        )
        // 可选扩展字段：Android 的 /pair 解析只读 code/deviceId/selfAddress，会忽略多余字段；
        // PC↔PC 配对时借此把对端展示名带过去。
        val name = localName(h)
        if (name.isNotEmpty()) payload["name"] = name
        val body = LanJson.write(payload).toByteArray(Charsets.UTF_8)
        val request = HttpRequest.newBuilder(uri)
            .timeout(Duration.ofMillis(pairTimeoutMs))
            .header("Content-Type", "application/json; charset=utf-8")
            .POST(HttpRequest.BodyPublishers.ofByteArray(body))
            .build()
        val reply = try {
            execute(request, maxPairResponseBytes)
        } catch (e: Exception) {
            return LanPairResult(ok = false, message = failureMessage(e))
        }
        val responseDeviceId = headerDeviceId(reply)
        val error = parseError(reply.body)
        if (reply.status != 200) {
            return LanPairResult(
                ok = false,
                remoteDeviceId = responseDeviceId,
                message = error.message ?: "对方返回 HTTP ${reply.status}",
                errorCode = error.code,
                httpStatus = reply.status,
                retryAfterSeconds = retryAfterSeconds(reply, error),
            )
        }
        val json = LanJson.parseObject(reply.body.toString(Charsets.UTF_8))
            ?: return LanPairResult(ok = false, message = "对方返回的内容无法解析", httpStatus = 200)
        if (json["ok"] != true) {
            return LanPairResult(
                ok = false,
                remoteDeviceId = responseDeviceId,
                message = error.message ?: "对方返回了失败状态",
                errorCode = error.code,
                httpStatus = 200,
            )
        }
        val peerId = (json["deviceId"] as? String)?.trim().orEmpty()
        if (!LanCrypto.isValidDeviceId(peerId)) {
            return LanPairResult(ok = false, message = "对方没有返回合法设备号", httpStatus = 200)
        }
        if (responseDeviceId != null && responseDeviceId != peerId) {
            return LanPairResult(
                ok = false,
                remoteDeviceId = peerId,
                message = "对方响应头与响应体里的设备号不一致，已拒绝",
                httpStatus = 200,
            )
        }
        val secret = (json["secret"] as? String)?.trim()?.lowercase(Locale.ROOT).orEmpty()
        if (!LanCrypto.isValidSecretHex(secret)) {
            return LanPairResult(ok = false, remoteDeviceId = peerId, message = "对方没有返回合法密钥", httpStatus = 200)
        }
        if (peerId == ownId) {
            return LanPairResult(ok = false, remoteDeviceId = peerId, message = "这是本机自己的地址，不能和自己配对", httpStatus = 200)
        }
        val remoteName = (json["name"] as? String)?.trim()?.takeIf { it.isNotEmpty() } ?: peerId
        val targetAddress = LanAddress.format(hp.host, hp.port)
        val peer = try {
            peerStore.upsertPeer(
                deviceId = peerId,
                name = remoteName,
                address = targetAddress,
                secretHex = secret,
                pruneSameAddress = true,
            )
        } catch (e: Exception) {
            return LanPairResult(
                ok = false,
                remoteDeviceId = peerId,
                message = "保存配对信息失败：${e.message ?: e.javaClass.simpleName}",
                httpStatus = 200,
            )
        }
        return LanPairResult(ok = true, peer = peer, remoteDeviceId = peerId, httpStatus = 200)
    }

    // ---------------- sync ----------------

    /** 向 `peer.address` 发起同步；等价于 `sync(peer.address, host)`。 */
    fun sync(peer: LanPeerStore.Peer, host: LanSyncHost? = null): LanSyncResult =
        sync(peer.address, host)

    /**
     * 向地址发起一次完整同步（一次往返交换双方 bundle）：
     *
     * 1. 地址 → 本机已配对设备（找不到就 `GET /hello`，按 deviceId 找已知密钥）；
     * 2. 生成/发送本机 bundle（没有就发空 body）；
     * 3. 处理 200：JSON ack（验签）或 zip（必须验签 + deviceId 匹配后才应用）；
     * 4. 401：`GET /hello` 区分换设备/密钥不匹配，返回错误（不自动重试）。
     *
     * @param host 临时覆盖构造时的 host。
     */
    fun sync(address: String, host: LanSyncHost? = null): LanSyncResult {
        val h = host ?: this.host
            ?: return LanSyncResult(
                status = LanSyncResult.Status.LOCAL_ERROR,
                message = "未配置 LanSyncHost，无法同步",
            )
        val hp = LanAddress.parse(address, defaultPort)
            ?: return LanSyncResult(
                status = LanSyncResult.Status.LOCAL_ERROR,
                message = "地址格式不对：$address",
            )
        val targetAddress = LanAddress.format(hp.host, hp.port)

        var peer = peerStore.peerForAddress(targetAddress, defaultPort)
        if (peer == null) {
            // 本地没有这个地址的配对记录：先 /hello，可能是地址没变但设备号变了/我们按 deviceId 存过。
            val hello = hello(targetAddress)
            if (!hello.ok) {
                return LanSyncResult(
                    status = LanSyncResult.Status.UNREACHABLE,
                    remoteDeviceId = hello.deviceId,
                    message = hello.message ?: "连不上对方",
                    httpStatus = hello.httpStatus,
                )
            }
            val realId = hello.deviceId
                ?: return LanSyncResult(LanSyncResult.Status.UNPAIRED, message = "对方没有返回设备号")
            val known = peerStore.peer(realId)
                ?: return LanSyncResult(
                    status = LanSyncResult.Status.UNPAIRED,
                    remoteDeviceId = realId,
                    message = "本机没有和对方（$realId）配对的记录，请先配对",
                )
            peer = known
        }
        val targetPeer = peer
        val result = exchangeSync(hp, targetAddress, targetPeer, h)
        if (result.ok && !LanAddress.sameEndpoint(targetPeer.address, targetAddress, defaultPort)) {
            // 通过 /hello 按 deviceId 命中的旧记录：把地址更新到这次可达的地址，下次直接命中。
            runCatching { peerStore.setPeerAddress(targetPeer.deviceId, targetAddress) }
        }
        return result
    }

    /**
     * 已配对设备换了局域网地址后的自动恢复（mDNS 只提供候选，可信与否由本方法认证）。
     *
     * mDNS 未鉴权：同一广播域的攻击者可以伪造已配对设备号广播任意地址。因此**不能**只凭
     * [discoveredAddress] 改写地址，而是：
     *
     * 1. 候选与当前地址相同 → 直接走正常 [sync]；
     * 2. 向候选地址发一次**空 body** 的 `/sync` 探测（复用 [exchangeSync]，但绝不调用
     *    `buildOutgoingBundle`，所以不会把真实 bundle 发给未认证地址）。响应必须 200、
     *    带合法 `X-Signature`（用本 peer 的 secret 验 HMAC）且 `X-Device-Id == peer.deviceId`；
     *    若响应是 zip bundle，也照常验签后应用，避免丢掉对端已在探测响应里发出的数据；
     * 3. 探测通过才把 [LanPeerStore] 里的地址更新成规范化后的候选地址，然后做一次正常完整同步。
     *
     * 任何一步失败都**不改地址**；若地址在探测期间被用户手动改走/设备被解除，不覆盖。
     * `/hello` 不参与认证：它未鉴权，只能说明“对方自称是谁”。
     *
     * @return 成功时 ok=true（applied 含探测阶段已应用的对端数据）；失败时状态/消息来自探测或后续同步。
     */
    fun syncViaDiscovered(
        peer: LanPeerStore.Peer,
        discoveredAddress: String,
        host: LanSyncHost? = null,
    ): LanSyncResult {
        val h = host ?: this.host
            ?: return LanSyncResult(
                status = LanSyncResult.Status.LOCAL_ERROR,
                message = "未配置 LanSyncHost，无法同步",
            )
        val hp = LanAddress.parse(discoveredAddress, defaultPort)
            ?: return LanSyncResult(
                status = LanSyncResult.Status.LOCAL_ERROR,
                message = "地址格式不对：$discoveredAddress",
            )
        val targetAddress = LanAddress.format(hp.host, hp.port)
        val current = peerStore.peer(peer.deviceId)
            ?: return LanSyncResult(
                status = LanSyncResult.Status.UNPAIRED,
                remoteDeviceId = peer.deviceId,
                message = "本机已没有该设备的配对记录，请重新配对",
            )
        if (LanAddress.sameEndpoint(current.address, targetAddress, defaultPort)) {
            return sync(current, h)
        }
        if (!sameAddress(current.address, peer.address)) {
            // 调用方拿到的旧快照已经过期（用户手动确认了新地址，或另一轮已恢复）：以当前记录为准。
            return LanSyncResult(
                status = LanSyncResult.Status.LOCAL_ERROR,
                remoteDeviceId = peer.deviceId,
                message = "地址已被更新为 ${current.address}，本次不再覆盖",
            )
        }

        // 第一阶段：空 body 探测。只证明“候选地址上确实是持有该 secret 的已配对设备”。
        val probe = exchangeSync(
            hp = hp,
            targetAddress = targetAddress,
            peer = current,
            h = h,
            forceEmptyOutgoing = true,
            requireResponseSignature = true,
        )
        if (!probe.ok) return probe

        // 第二阶段：写地址前再读一次，避免覆盖探测期间用户的手动操作。
        val still = peerStore.peer(peer.deviceId)
        if (still == null) {
            return probe.copy(message = "探测成功但设备已被解除配对，地址未保存")
        }
        val alreadyNew = LanAddress.sameEndpoint(still.address, targetAddress, defaultPort)
        if (!alreadyNew && !LanAddress.sameEndpoint(still.address, current.address, defaultPort)) {
            return probe.copy(message = "探测成功但地址已被更新为 ${still.address}，本次不再覆盖")
        }
        val saved = runCatching { peerStore.setPeerAddress(peer.deviceId, targetAddress) }.getOrDefault(false)
        // 已认证该地址属于本 peer：清掉同地址的旧幽灵记录（重装/换设备号留下的条目）。
        runCatching { peerStore.prunePeersByAddress(peer.deviceId, targetAddress, defaultPort) }
        val refreshed = peerStore.peer(peer.deviceId)
        if (refreshed == null) {
            return probe.copy(message = "探测成功但设备已被解除配对，地址未保存")
        }
        if (!saved) {
            // 落盘失败：仍按已认证地址完成本次同步，下一轮会重新探测。
            return exchangeSync(hp, targetAddress, refreshed, h).let { full ->
                full.copy(
                    applied = probe.applied + full.applied,
                    received = probe.received || full.received,
                    message = "${full.message ?: full.status.name}（地址未能保存，下一轮会重试）",
                )
            }
        }

        // 第三阶段：正常完整同步（发本机 bundle、处理响应）。
        val full = exchangeSync(hp, targetAddress, refreshed, h)
        return if (full.ok) {
            full.copy(
                applied = probe.applied + full.applied,
                received = probe.received || full.received,
                message = "已自动更新局域网地址为 $targetAddress",
            )
        } else {
            full.copy(
                applied = probe.applied,
                received = probe.received,
                message = "${full.message ?: full.status.name}（地址已自动更新为 $targetAddress）",
            )
        }
    }

    /** 地址比较：两边都为空视为相同（尚未记录过地址的设备也能走恢复）。 */
    private fun sameAddress(a: String?, b: String?): Boolean =
        if (a.isNullOrBlank() && b.isNullOrBlank()) true else LanAddress.sameEndpoint(a, b, defaultPort)

    private fun exchangeSync(
        hp: LanAddress.HostPort,
        targetAddress: String,
        peer: LanPeerStore.Peer,
        h: LanSyncHost,
        forceEmptyOutgoing: Boolean = false,
        requireResponseSignature: Boolean = false,
    ): LanSyncResult {
        val outgoing = if (forceEmptyOutgoing) {
            // 地址探测：绝不生成/发送真实 bundle（mDNS 候选地址尚未认证）。
            null
        } else {
            try {
                h.buildOutgoingBundle()
            } catch (e: Exception) {
                return LanSyncResult(
                    status = LanSyncResult.Status.LOCAL_ERROR,
                    message = "准备本机数据失败：${e.message ?: e.javaClass.simpleName}",
                )
            }
        }
        val body = outgoing ?: ByteArray(0)
        val sent = body.isNotEmpty()
        val sentBytes = body.size
        val secret = peer.secretHex
        val signature = LanCrypto.hmacSha256Hex(secret, body)
            ?: return LanSyncResult(
                status = LanSyncResult.Status.LOCAL_ERROR,
                sent = sent,
                sentBytes = sentBytes,
                message = "本机保存的密钥已损坏，请重新配对",
            )
        val uri = uriFor(hp, "/sync")
            ?: return LanSyncResult(
                status = LanSyncResult.Status.LOCAL_ERROR,
                message = "地址格式不对：$targetAddress",
            )
        val builder = HttpRequest.newBuilder(uri)
            .timeout(Duration.ofMillis(requestTimeoutMs))
            .header("Content-Type", "application/zip")
            .header("X-Device-Id", h.deviceId())
            .header("X-Signature", signature)
            .POST(HttpRequest.BodyPublishers.ofByteArray(body))
        val selfAddress = resolvedSelfAddress(null)
        if (selfAddress.isNotEmpty()) builder.header("X-Address", selfAddress)

        val reply = try {
            execute(builder.build(), maxSyncResponseBytes)
        } catch (e: ResponseTooLargeException) {
            return LanSyncResult(
                status = LanSyncResult.Status.HTTP_ERROR,
                sent = sent,
                sentBytes = sentBytes,
                message = "对方返回的数据太大，已拒绝",
            )
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            return LanSyncResult(
                status = LanSyncResult.Status.UNREACHABLE,
                sent = sent,
                sentBytes = sentBytes,
                message = "请求被中断",
            )
        } catch (e: Exception) {
            return LanSyncResult(
                status = LanSyncResult.Status.UNREACHABLE,
                sent = sent,
                sentBytes = sentBytes,
                message = failureMessage(e),
            )
        }

        if (reply.status == 200) {
            return handleSyncOk(reply, peer, secret, h, sent, sentBytes, requireResponseSignature)
        }

        val replyDeviceId = headerDeviceId(reply)
        if (reply.status == 401) {
            // 对方不认识本机：再问一次 /hello 区分“地址上换设备了”还是“密钥不匹配”；只诊断，不重试。
            val hello = hello(targetAddress)
            val observed = hello.deviceId ?: replyDeviceId
            return if (observed != null && observed != peer.deviceId) {
                LanSyncResult(
                    status = LanSyncResult.Status.PEER_CHANGED,
                    sent = sent,
                    sentBytes = sentBytes,
                    receivedBytes = reply.body.size,
                    remoteDeviceId = observed,
                    httpStatus = 401,
                    message = "这个地址现在是另一台设备（$observed），请重新配对",
                )
            } else {
                LanSyncResult(
                    status = LanSyncResult.Status.UNPAIRED,
                    sent = sent,
                    sentBytes = sentBytes,
                    receivedBytes = reply.body.size,
                    remoteDeviceId = observed ?: peer.deviceId,
                    httpStatus = 401,
                    message = "对方不认识本机（密钥不匹配），请重新配对",
                )
            }
        }

        val error = parseError(reply.body)
        return LanSyncResult(
            status = LanSyncResult.Status.HTTP_ERROR,
            sent = sent,
            sentBytes = sentBytes,
            receivedBytes = reply.body.size,
            remoteDeviceId = replyDeviceId,
            message = error.message ?: "对方返回 HTTP ${reply.status}",
            httpStatus = reply.status,
            errorCode = error.code,
            retryAfterSeconds = retryAfterSeconds(reply, error),
        )
    }

    /**
     * 处理 `/sync` 的 200 响应。安全判定顺序：
     * 1. 空 body → 失败（Android 新版把空 200 当失败；协议也禁止 200 空 body）；
     * 2. 判断 JSON 还是 bundle（content-type 或首字节 `{`）；
     * 3. 带 `X-Signature` 就必须验签（JSON 的旧版无签名 ack 仍接受，兼容 Android 旧服务端）；
     * 4. bundle 必须带签名；
     * 5. `X-Device-Id` 必须存在且等于已配对设备号；
     * 6. JSON `ok:true` → 对端无数据；bundle → 交给 host 应用。
     */
    private fun handleSyncOk(
        reply: RawReply,
        peer: LanPeerStore.Peer,
        secret: String,
        h: LanSyncHost,
        sent: Boolean,
        sentBytes: Int,
        requireSignature: Boolean = false,
    ): LanSyncResult {
        val remoteId = headerDeviceId(reply)
        val receivedBytes = reply.body.size
        fun failure(
            status: LanSyncResult.Status,
            message: String,
            errorCode: String? = null,
            received: Boolean = false,
            applied: Int = 0,
        ) = LanSyncResult(
            status = status,
            applied = applied,
            received = received,
            sent = sent,
            sentBytes = sentBytes,
            receivedBytes = receivedBytes,
            remoteDeviceId = remoteId,
            message = message,
            httpStatus = 200,
            errorCode = errorCode,
        )

        if (reply.body.isEmpty()) {
            return failure(
                LanSyncResult.Status.HTTP_ERROR,
                "对方返回了空响应，本次同步未完成",
            )
        }
        val contentType = reply.headers.firstValue("Content-Type").orElse(null)
        val signature = reply.headers.firstValue("X-Signature").orElse(null)?.trim()
        val isJson = isJsonBody(contentType, reply.body)

        if (isJson) {
            if (signature.isNullOrEmpty()) {
                // 旧版服务端（如旧 Android）的 JSON ack 不带签名；普通同步仍兼容，
                // 但地址探测必须要求签名，否则伪造地址可以回一个无签名 ok 骗过认证。
                if (requireSignature) {
                    return failure(LanSyncResult.Status.BAD_SIGNATURE, "对方响应没有签名，无法验证来源，已拒绝")
                }
            } else if (!LanCrypto.verifyHmac(secret, reply.body, signature)) {
                return failure(LanSyncResult.Status.BAD_SIGNATURE, "对方返回的数据签名不对，请重新配对")
            }
            if (remoteId == null) {
                return failure(LanSyncResult.Status.BAD_SIGNATURE, "对方响应缺少 X-Device-Id，无法验证来源，已拒绝")
            }
            if (remoteId != peer.deviceId) {
                return failure(
                    LanSyncResult.Status.PEER_CHANGED,
                    "响应设备号（$remoteId）与已配对设备（${peer.deviceId}）不一致，已拒绝",
                )
            }
            val json = LanJson.parseObject(reply.body.toString(Charsets.UTF_8))
                ?: return failure(LanSyncResult.Status.HTTP_ERROR, "对方返回的内容无法解析")
            if (json["ok"] != true) {
                val error = parseError(reply.body)
                return failure(
                    LanSyncResult.Status.HTTP_ERROR,
                    error.message ?: "对方返回了失败状态",
                    errorCode = error.code,
                )
            }
            val peerApplied = (json["applied"] as? Number)?.toInt()
            return LanSyncResult(
                status = LanSyncResult.Status.OK,
                applied = 0,
                received = false,
                sent = sent,
                sentBytes = sentBytes,
                receivedBytes = receivedBytes,
                peerApplied = peerApplied,
                remoteDeviceId = remoteId,
                httpStatus = 200,
            )
        }

        // bundle：没有签名一律拒绝
        if (signature.isNullOrEmpty()) {
            return failure(LanSyncResult.Status.BAD_SIGNATURE, "对方返回的数据没有签名，已拒绝")
        }
        if (!LanCrypto.verifyHmac(secret, reply.body, signature)) {
            return failure(LanSyncResult.Status.BAD_SIGNATURE, "对方返回的数据签名不对，请重新配对")
        }
        if (remoteId == null) {
            return failure(LanSyncResult.Status.BAD_SIGNATURE, "对方响应缺少 X-Device-Id，无法验证来源，已拒绝")
        }
        if (remoteId != peer.deviceId) {
            return failure(
                LanSyncResult.Status.PEER_CHANGED,
                "响应设备号（$remoteId）与已配对设备（${peer.deviceId}）不一致，已拒绝",
            )
        }
        val applied = try {
            h.applyIncomingBundle(reply.body)
        } catch (e: Exception) {
            return failure(
                LanSyncResult.Status.APPLY_FAILED,
                "应用对方数据失败：${e.message ?: e.javaClass.simpleName}",
                received = true,
            )
        }
        runCatching { h.onApplied(applied, peer.deviceId) }
        return LanSyncResult(
            status = LanSyncResult.Status.OK,
            applied = applied,
            received = true,
            sent = sent,
            sentBytes = sentBytes,
            receivedBytes = receivedBytes,
            remoteDeviceId = remoteId,
            httpStatus = 200,
        )
    }

    // ---------------- HTTP 细节 ----------------

    private data class RawReply(
        val status: Int,
        val headers: HttpHeaders,
        val body: ByteArray,
    )

    private class ResponseTooLargeException(limit: Long) : IOException("响应超过上限 $limit 字节")

    private fun execute(request: HttpRequest, maxBodyBytes: Long): RawReply {
        val response = http.send(request, HttpResponse.BodyHandlers.ofInputStream())
        val body = response.body().use { readLimited(it, maxBodyBytes) }
        return RawReply(response.statusCode(), response.headers(), body)
    }

    /** 有上限地读完响应体；超过上限立即抛 [ResponseTooLargeException] 并关闭流（不把超大响应读进内存）。 */
    private fun readLimited(input: InputStream, maxBodyBytes: Long): ByteArray {
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(16 * 1024)
        var total = 0L
        while (true) {
            val n = input.read(buffer)
            if (n < 0) break
            total += n
            if (total > maxBodyBytes) throw ResponseTooLargeException(maxBodyBytes)
            out.write(buffer, 0, n)
        }
        return out.toByteArray()
    }

    private fun uriFor(hp: LanAddress.HostPort, path: String): URI? = try {
        URI("http", null, hp.host, hp.port, path, null, null)
    } catch (_: Exception) {
        null
    }

    private fun headerDeviceId(reply: RawReply): String? =
        reply.headers.firstValue("X-Device-Id").orElse(null)?.trim()?.takeIf { it.isNotEmpty() }

    private data class ErrorBody(
        val code: String?,
        val message: String?,
        val retryAfter: Int?,
    )

    private fun parseError(body: ByteArray): ErrorBody {
        val json = LanJson.parseObject(body.toString(Charsets.UTF_8)) ?: return ErrorBody(null, null, null)
        return ErrorBody(
            code = (json["code"] as? String)?.trim()?.takeIf { it.isNotEmpty() },
            message = (json["error"] as? String)?.trim()?.takeIf { it.isNotEmpty() },
            retryAfter = (json["retryAfter"] as? Number)?.toInt()?.takeIf { it >= 1 },
        )
    }

    private fun retryAfterSeconds(reply: RawReply, error: ErrorBody): Int? {
        val header = reply.headers.firstValue("Retry-After").orElse(null)?.trim()?.toIntOrNull()
        return (header ?: error.retryAfter)?.takeIf { it >= 1 }
    }

    private fun isJsonBody(contentType: String?, body: ByteArray): Boolean {
        if (contentType?.contains("json", ignoreCase = true) == true) return true
        val first = body.firstOrNull { b ->
            b != ' '.code.toByte() && b != '\t'.code.toByte() &&
                b != '\r'.code.toByte() && b != '\n'.code.toByte()
        }
        return first == '{'.code.toByte()
    }

    private fun failureMessage(t: Throwable): String = when (t) {
        is ResponseTooLargeException -> "对方返回的内容太大，已拒绝"
        is HttpTimeoutException -> "连接或等待响应超时"
        is InterruptedException -> {
            Thread.currentThread().interrupt()
            "请求被中断"
        }
        is IOException -> "连不上对方：${t.message ?: t.javaClass.simpleName}"
        else -> "请求失败：${t.message ?: t.javaClass.simpleName}"
    }

    // ---------------- 本机身份/地址 ----------------

    private fun localName(h: LanSyncHost): String =
        peerStore.localDeviceName().trim().ifBlank { h.deviceName().trim() }

    private fun resolvedSelfAddress(explicit: String?): String {
        val chosen = explicit?.trim()?.takeIf { it.isNotEmpty() }
            ?: localAddress?.trim()?.takeIf { it.isNotEmpty() }
            ?: LanAddress.defaultLocalAddress(localPort)
        return LanAddress.canonical(chosen, localPort) ?: chosen
    }

    companion object {
        const val DEFAULT_CONNECT_TIMEOUT_MS: Long = 4_000L
        const val DEFAULT_REQUEST_TIMEOUT_MS: Long = 30_000L
        const val DEFAULT_HELLO_TIMEOUT_MS: Long = 5_000L
        const val DEFAULT_PAIR_TIMEOUT_MS: Long = 10_000L

        /** 客户端接受的 `/sync` 响应体上限（与协议请求上限一致）；防止恶意/异常的超大响应。 */
        const val MAX_SYNC_RESPONSE_BYTES: Long = 32L * 1024 * 1024
        const val MAX_HELLO_RESPONSE_BYTES: Long = 64L * 1024
        const val MAX_PAIR_RESPONSE_BYTES: Long = 64L * 1024
    }
}
