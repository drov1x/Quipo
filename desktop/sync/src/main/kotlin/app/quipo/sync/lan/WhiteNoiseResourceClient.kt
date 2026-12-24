package app.quipo.sync.lan

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URL
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.TimeUnit
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/** 资源接口调用的统一结果：失败时不抛异常，错误码/HTTP 状态给 UI 做提示。 */
data class ResourceResult<T>(
    val ok: Boolean,
    val data: T? = null,
    val message: String? = null,
    val errorCode: String? = null,
    val httpStatus: Int? = null,
)

/** 手机上的一个音频文件。 */
data class WhiteNoiseTrack(val name: String, val size: Long, val sha256: String, val modifiedAt: Long)

/** 手机上的场景封面；`source` 为 `local` / `asset` / `none`，`none` 时 `name`/`sha256` 为 null。 */
data class WhiteNoiseCover(val name: String?, val source: String, val sha256: String?)

/** 手机上的一个白噪音场景。 */
data class WhiteNoiseScene(val name: String, val tracks: List<WhiteNoiseTrack>, val cover: WhiteNoiseCover)

/** `GET /resources/v1/manifest` 的能力描述。 */
data class WhiteNoiseManifest(
    val api: Int,
    val audioExtensions: List<String>,
    val coverExtensions: List<String>,
    val maxAudioBytes: Long,
    val maxCoverBytes: Long,
)

/** `GET /hello` 暴露的资源能力；旧 Android 没有 `resourceApi`/`resources`。 */
data class WhiteNoiseCapability(
    val deviceId: String,
    val name: String,
    val address: String?,
    val resourceApi: Int?,
    val resources: List<String>,
)

/** 上传音轨的结果。 */
data class WhiteNoisePutResult(
    val scene: String,
    val track: String,
    val size: Long,
    val sha256: String,
    val created: Boolean,
    val overwritten: Boolean,
)

/** 上传封面的结果。 */
data class WhiteNoiseCoverPutResult(
    val scene: String,
    val cover: String,
    val size: Long,
    val sha256: String,
)

/** 下载音轨/封面的结果：落盘文件、实际字节数与实际 SHA-256。 */
data class WhiteNoiseDownloadResult(val file: java.io.File, val size: Long, val sha256: String)

/**
 * 白噪音资源接口（v1）的协议细节：V2 canonical/签名、路径逐段编码、长度校验。
 *
 * 契约见 `toPC.md` 对应的 ToA 评审约定 §2.2：
 * ```
 * v2
 * {METHOD}
 * {PATH_WITH_QUERY}
 * {X-Device-Id}
 * {X-Timestamp}
 * {X-Nonce}
 * {X-Content-SHA256}
 * {Content-Length}
 * ```
 * `Content-Length` 是**有效 body 长度**：PUT 为实际长度，GET/DELETE 恒为 0（不要求真的发送该头）。
 */
internal object WhiteNoiseV2 {

    const val API_VERSION: Int = 1
    const val MAX_SEGMENT_BYTES: Int = 160
    const val EMPTY_SHA256: String =
        "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855"

    const val MANIFEST_PATH: String = "/resources/v1/manifest"
    const val LIST_PATH: String = "/resources/v1/whitenoise"

    private const val HEX = "0123456789ABCDEF"

    /** canonical 串（无尾随换行，`\n` 连接）。 */
    fun canonical(
        method: String,
        pathWithQuery: String,
        deviceId: String,
        timestamp: Long,
        nonce: String,
        contentSha256: String,
        contentLength: Long,
    ): String = buildString {
        append("v2").append('\n')
        append(method.uppercase(Locale.ROOT)).append('\n')
        append(pathWithQuery).append('\n')
        append(deviceId).append('\n')
        append(timestamp).append('\n')
        append(nonce).append('\n')
        append(contentSha256).append('\n')
        append(contentLength)
    }

    /** `X-Signature-V2 = hex(HMAC-SHA256(secret, canonical))`；密钥损坏返回 null。 */
    fun signature(secretHex: String, canonical: String): String? =
        LanCrypto.hmacSha256Hex(secretHex, canonical.toByteArray(Charsets.US_ASCII))

    fun sha256Hex(bytes: ByteArray): String =
        LanCrypto.bytesToHex(MessageDigest.getInstance("SHA-256").digest(bytes))

    /** UTF-8 percent-encode 单个路径段：只保留 unreserved 字符，空格编码为 `%20`（不是 `+`）。 */
    fun encodeSegment(value: String): String {
        val bytes = value.toByteArray(Charsets.UTF_8)
        val sb = StringBuilder(bytes.size)
        for (b in bytes) {
            val v = b.toInt() and 0xFF
            val c = v.toChar()
            if (c in 'a'..'z' || c in 'A'..'Z' || c in '0'..'9' ||
                c == '-' || c == '_' || c == '.' || c == '~'
            ) {
                sb.append(c)
            } else {
                sb.append('%').append(HEX[v ushr 4]).append(HEX[v and 0x0F])
            }
        }
        return sb.toString()
    }

    /** 本地可提前拒绝的非法段；合法返回 null。 */
    fun invalidSegmentReason(value: String): String? {
        if (value.isEmpty()) return "不能为空"
        if (value == "." || value == "..") return "不能是 . 或 .."
        if (value.any { it == '/' || it == '\\' }) return "不能包含 / 或 \\"
        if (value.any { it.isISOControl() }) return "不能包含控制字符"
        val bytes = value.toByteArray(Charsets.UTF_8).size
        if (bytes > MAX_SEGMENT_BYTES) {
            return "UTF-8 长度不能超过 $MAX_SEGMENT_BYTES 字节（当前 $bytes）"
        }
        return null
    }

    fun trackPath(scene: String, fileName: String): String =
        "/resources/v1/whitenoise/tracks/${encodeSegment(scene)}/${encodeSegment(fileName)}"

    fun coverPath(scene: String): String =
        "/resources/v1/whitenoise/covers/${encodeSegment(scene)}"

    fun coverPutPath(scene: String, ext: String): String =
        "/resources/v1/whitenoise/covers/${encodeSegment(scene)}.${encodeSegment(ext)}"

    fun scenePath(scene: String): String =
        "/resources/v1/whitenoise/scenes/${encodeSegment(scene)}"
}

/**
 * PC → Android 白噪音资源客户端（v1，见 ToA §2）。
 *
 * 复用配对密钥/端口/同步服务，但不走 `/sync` bundle：每个资源操作是一个独立的
 * `/resources/v1` 下的 HTTP 请求，用 V2 签名认证。所有失败都转成 [ResourceResult]，
 * 不向 UI 抛异常；不自动重试。
 *
 * - 上传：`HttpURLConnection` + 固定长度流式写文件，边写边回报进度；
 * - 下载：流式写同目录 `.part`，边写边算 SHA-256 与 HMAC，校验签名/SHA 后原子 rename；
 * - `GET`/`DELETE` 的 canonical `Content-Length` 是 0，不手动发送该头。
 *
 * @param peerStore 已配对设备（deviceId → 地址 + 共享密钥）。
 * @param connectTimeoutMs TCP 连接超时，默认 4 秒。
 * @param requestTimeoutMs 单请求总超时，默认 20 分钟（大文件上传/下载）。
 * @param localDeviceId 本机在配对时的 deviceId（即 `SyncManager` 的 backend/host deviceId），
 *        用作 V2 的 `X-Device-Id`。生产代码由 `SyncManager.whiteNoiseClient()` 注入。
 * @param clock 当前时间（毫秒），测试可注入假时钟。
 * @param nonceGenerator 16 字节随机数的小写 hex，测试可注入固定值。
 * @param maxJsonResponseBytes JSON 响应体上限（二进制下载不受此限）。
 * @param socketReadTimeoutMs 单次 socket 读超时，默认 60 秒；总请求仍受 [requestTimeoutMs] 限制。
 */
class WhiteNoiseResourceClient(
    private val peerStore: LanPeerStore,
    private val connectTimeoutMs: Long = DEFAULT_CONNECT_TIMEOUT_MS,
    private val requestTimeoutMs: Long = DEFAULT_REQUEST_TIMEOUT_MS,
    private val localDeviceId: String = "",
    private val clock: () -> Long = { System.currentTimeMillis() },
    private val nonceGenerator: () -> String = { LanCrypto.bytesToHex(LanCrypto.randomBytes(16)) },
    private val maxJsonResponseBytes: Long = MAX_JSON_RESPONSE_BYTES,
    private val socketReadTimeoutMs: Long = DEFAULT_SOCKET_READ_TIMEOUT_MS,
) {

    init {
        require(connectTimeoutMs > 0L) { "connectTimeoutMs 必须 > 0" }
        require(requestTimeoutMs > 0L) { "requestTimeoutMs 必须 > 0" }
        require(maxJsonResponseBytes > 0L) { "maxJsonResponseBytes 必须 > 0" }
        require(socketReadTimeoutMs > 0L) { "socketReadTimeoutMs 必须 > 0" }
    }

    /** `/hello` 的解析复用 [LanSyncClient]；只用于能力探测，不参与资源认证。 */
    private val helloClient: LanSyncClient by lazy {
        LanSyncClient(
            peerStore = peerStore,
            connectTimeoutMs = connectTimeoutMs,
            requestTimeoutMs = requestTimeoutMs,
            helloTimeoutMs = minOf(requestTimeoutMs, HELLO_TIMEOUT_MS),
        )
    }

    // ---------------- 公开接口 ----------------

    /** `GET /hello`（无需签名）：解析 `resourceApi`/`resources`；网络失败返回 ok=false。 */
    fun probe(peerId: String): ResourceResult<WhiteNoiseCapability> = runResource {
        val id = peerId.trim()
        val peer = peerStore.peer(id)
            ?: throw ResourceFailure("本机没有与设备 $id 的配对记录，请先配对", "unpaired")
        val address = peer.address.takeIf { it.isNotBlank() }
            ?: throw ResourceFailure("已配对设备 ${peer.deviceId} 没有可用的局域网地址", "unreachable")
        val hello = helloClient.hello(address)
        if (!hello.ok) {
            return@runResource ResourceResult(
                ok = false,
                message = hello.message ?: "连不上手机",
                httpStatus = hello.httpStatus,
            )
        }
        val observed = hello.deviceId
        val capability = WhiteNoiseCapability(
            deviceId = observed ?: peer.deviceId,
            name = hello.name?.takeIf { it.isNotBlank() } ?: peer.name.ifBlank { peer.deviceId },
            address = address,
            resourceApi = hello.resourceApi,
            resources = hello.resources,
        )
        if (observed != null && observed != peer.deviceId) {
            return@runResource ResourceResult(
                ok = false,
                data = capability,
                message = "这个地址现在是另一台设备（$observed），请重新配对",
                errorCode = "peer_changed",
                httpStatus = hello.httpStatus,
            )
        }
        ResourceResult(ok = true, data = capability, httpStatus = hello.httpStatus)
    }

    /** `GET /resources/v1/manifest`（签名）。 */
    fun manifest(peerId: String): ResourceResult<WhiteNoiseManifest> = runResource {
        val target = target(peerId)
        val reply = executeJson(target, "GET", WhiteNoiseV2.MANIFEST_PATH)
        checkReply(reply, target)
        success(parseManifest(requireOk(jsonOf(reply), reply.status)))
    }

    /** `GET /resources/v1/whitenoise`（签名）；服务端若返回 `revision` 会被丢弃。 */
    fun list(peerId: String): ResourceResult<List<WhiteNoiseScene>> = runResource {
        val target = target(peerId)
        val reply = executeJson(target, "GET", WhiteNoiseV2.LIST_PATH)
        checkReply(reply, target)
        success(parseScenes(requireOk(jsonOf(reply), reply.status)))
    }

    /** `PUT /resources/v1/whitenoise/tracks/{scene}/{file}[?overwrite=1]`（固定长度流式上传）。 */
    fun putTrack(
        peerId: String,
        scene: String,
        fileName: String,
        source: java.io.File,
        overwrite: Boolean = false,
        onProgress: (sent: Long, total: Long) -> Unit = { _, _ -> },
    ): ResourceResult<WhiteNoisePutResult> = runResource {
        val target = target(peerId)
        validateSegment(scene, "场景名")
        validateSegment(fileName, "文件名")
        val size = requireReadableFile(source)
        val sha256 = sha256OfFile(source)
        val path = WhiteNoiseV2.trackPath(scene, fileName) + if (overwrite) "?overwrite=1" else ""
        val reply = upload(target, path, source, size, sha256, audioContentType(fileName), onProgress)
        checkReply(reply, target)
        val json = requireOk(jsonOf(reply), reply.status)
        success(
            WhiteNoisePutResult(
                scene = stringField(json["scene"]) ?: scene,
                track = stringField(json["track"]) ?: fileName,
                size = numberLong(json["size"]) ?: size,
                sha256 = shaField(json["sha256"]) ?: sha256,
                created = json["created"] as? Boolean ?: (reply.status == 201),
                overwritten = json["overwritten"] as? Boolean ?: overwrite,
            )
        )
    }

    /** `GET /resources/v1/whitenoise/tracks/{scene}/{file}`：流式下载到 [dest]。 */
    fun getTrack(
        peerId: String,
        scene: String,
        fileName: String,
        dest: java.io.File,
        onProgress: (sent: Long, total: Long) -> Unit = { _, _ -> },
    ): ResourceResult<WhiteNoiseDownloadResult> = runResource {
        val target = target(peerId)
        validateSegment(scene, "场景名")
        validateSegment(fileName, "文件名")
        success(download(target, WhiteNoiseV2.trackPath(scene, fileName), dest, onProgress))
    }

    /** `DELETE /resources/v1/whitenoise/tracks/{scene}/{file}`（204 空 body 也要验签）。 */
    fun deleteTrack(peerId: String, scene: String, fileName: String): ResourceResult<Unit> = runResource {
        val target = target(peerId)
        validateSegment(scene, "场景名")
        validateSegment(fileName, "文件名")
        success(delete(target, WhiteNoiseV2.trackPath(scene, fileName)))
    }

    /** `PUT /resources/v1/whitenoise/covers/{scene}.{ext}`。 */
    fun putCover(
        peerId: String,
        scene: String,
        source: java.io.File,
        ext: String,
        onProgress: (sent: Long, total: Long) -> Unit = { _, _ -> },
    ): ResourceResult<WhiteNoiseCoverPutResult> = runResource {
        val target = target(peerId)
        validateSegment(scene, "场景名")
        val cleanExt = validateExtension(ext)
        // 路由最后一段实际是 "{scene}.{ext}"，长度要按整段校验（ToA §1.7：单段 ≤160 字节）。
        WhiteNoiseV2.invalidSegmentReason("$scene.$cleanExt")?.let {
            throw ResourceFailure("封面文件名非法：$it（\"$scene.$cleanExt\"）", "bad_request")
        }
        val size = requireReadableFile(source)
        val sha256 = sha256OfFile(source)
        val path = WhiteNoiseV2.coverPutPath(scene, cleanExt)
        val reply = upload(target, path, source, size, sha256, imageContentType(cleanExt), onProgress)
        checkReply(reply, target)
        val json = requireOk(jsonOf(reply), reply.status)
        success(
            WhiteNoiseCoverPutResult(
                scene = stringField(json["scene"]) ?: scene,
                cover = stringField(json["cover"]) ?: "$scene.$cleanExt",
                size = numberLong(json["size"]) ?: size,
                sha256 = shaField(json["sha256"]) ?: sha256,
            )
        )
    }

    /** `GET /resources/v1/whitenoise/covers/{scene}`：本地封面优先，服务端可回退内置封面。 */
    fun getCover(
        peerId: String,
        scene: String,
        dest: java.io.File,
        onProgress: (sent: Long, total: Long) -> Unit = { _, _ -> },
    ): ResourceResult<WhiteNoiseDownloadResult> = runResource {
        val target = target(peerId)
        validateSegment(scene, "场景名")
        success(download(target, WhiteNoiseV2.coverPath(scene), dest, onProgress))
    }

    /** `DELETE /resources/v1/whitenoise/covers/{scene}`：只删手机本地封面。 */
    fun deleteCover(peerId: String, scene: String): ResourceResult<Unit> = runResource {
        val target = target(peerId)
        validateSegment(scene, "场景名")
        success(delete(target, WhiteNoiseV2.coverPath(scene)))
    }

    /** `DELETE /resources/v1/whitenoise/scenes/{scene}`：删该场景音轨 + 本地封面。 */
    fun deleteScene(peerId: String, scene: String): ResourceResult<Unit> = runResource {
        val target = target(peerId)
        validateSegment(scene, "场景名")
        success(delete(target, WhiteNoiseV2.scenePath(scene)))
    }

    // ---------------- 目标设备 ----------------

    private data class Target(
        val peer: LanPeerStore.Peer,
        val address: LanAddress.HostPort,
        val secret: String,
    )

    private fun target(peerId: String): Target {
        val id = peerId.trim()
        if (id.isEmpty()) throw ResourceFailure("没有指定设备", "bad_request")
        val peer = peerStore.peer(id)
            ?: throw ResourceFailure("本机没有与设备 $id 的配对记录，请先配对", "unpaired")
        val address = LanAddress.parse(peer.address)
            ?: throw ResourceFailure("已配对设备 ${peer.deviceId} 没有可用的局域网地址", "unreachable")
        if (!LanCrypto.isValidSecretHex(peer.secretHex)) {
            throw ResourceFailure("本机保存的密钥已损坏，请重新配对", "unpaired")
        }
        if (!LanCrypto.isValidDeviceId(localDeviceId)) {
            throw ResourceFailure("本机设备号缺失或非法，无法签名请求", "local_error")
        }
        return Target(peer, address, peer.secretHex)
    }

    // ---------------- 请求 ----------------

    private fun open(target: Target, method: String, pathWithQuery: String): HttpURLConnection {
        val url = try {
            URL("http://${LanAddress.format(target.address.host, target.address.port)}$pathWithQuery")
        } catch (_: Exception) {
            throw ResourceFailure("地址格式不对：${target.peer.address}", "bad_request")
        }
        val conn = url.openConnection() as HttpURLConnection
        conn.connectTimeout = connectTimeoutMs.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        // 单次读超时与总请求超时分开：手机掉线时不必等满 20 分钟。
        conn.readTimeout = socketReadTimeoutMs.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        conn.instanceFollowRedirects = false
        conn.useCaches = false
        conn.requestMethod = method
        return conn
    }

    /** 写 V2 认证头；`contentLength` 是**有效 body 长度**（GET/DELETE 传 0）。 */
    private fun signedHeaders(
        target: Target,
        method: String,
        pathWithQuery: String,
        contentSha256: String,
        contentLength: Long,
        conn: HttpURLConnection,
    ) {
        val timestamp = clock() / 1000L
        val nonce = nonceGenerator()
        val canonical = WhiteNoiseV2.canonical(
            method = method,
            pathWithQuery = pathWithQuery,
            deviceId = localDeviceId,
            timestamp = timestamp,
            nonce = nonce,
            contentSha256 = contentSha256,
            contentLength = contentLength,
        )
        val signature = WhiteNoiseV2.signature(target.secret, canonical)
            ?: throw ResourceFailure("本机保存的密钥已损坏，请重新配对", "unpaired")
        conn.setRequestProperty("X-Device-Id", localDeviceId)
        conn.setRequestProperty("X-Timestamp", timestamp.toString())
        conn.setRequestProperty("X-Nonce", nonce)
        conn.setRequestProperty("X-Content-SHA256", contentSha256)
        conn.setRequestProperty("X-Signature-V2", signature)
    }

    private data class Reply(
        val status: Int,
        val body: ByteArray,
        val signature: String?,
        val deviceId: String?,
        val contentSha256: String?,
        val contentType: String?,
    )

    private fun replyOf(conn: HttpURLConnection, status: Int, body: ByteArray): Reply = Reply(
        status = status,
        body = body,
        signature = conn.getHeaderField("X-Signature")?.trim()?.takeIf { it.isNotEmpty() },
        deviceId = conn.getHeaderField("X-Device-Id")?.trim()?.takeIf { it.isNotEmpty() },
        contentSha256 = conn.getHeaderField("X-Content-SHA256")?.trim()?.takeIf { it.isNotEmpty() },
        contentType = conn.getHeaderField("Content-Type"),
    )

    /** GET/DELETE：不设置 Content-Length（canonical 里恒为 0）。 */
    private fun executeJson(target: Target, method: String, pathWithQuery: String): Reply {
        val conn = open(target, method, pathWithQuery)
        val deadline = deadline()
        try {
            signedHeaders(target, method, pathWithQuery, WhiteNoiseV2.EMPTY_SHA256, 0L, conn)
            conn.setRequestProperty("Accept", "application/json")
            val status = conn.responseCode
            val stream = if (status >= 400) conn.errorStream else conn.inputStream
            val body = stream?.use { readLimited(it, maxJsonResponseBytes, deadline) } ?: ByteArray(0)
            return replyOf(conn, status, body)
        } finally {
            runCatching { conn.disconnect() }
        }
    }

    /** PUT：固定长度流式写文件；只有这里实际发送 `Content-Length`。 */
    private fun upload(
        target: Target,
        pathWithQuery: String,
        source: File,
        size: Long,
        sha256: String,
        contentType: String,
        onProgress: (Long, Long) -> Unit,
    ): Reply {
        val conn = open(target, "PUT", pathWithQuery)
        val deadline = deadline()
        try {
            conn.doOutput = true
            conn.setFixedLengthStreamingMode(size)
            conn.setRequestProperty("Content-Type", contentType)
            signedHeaders(target, "PUT", pathWithQuery, sha256, size, conn)
            // 服务端可能先认证再读 body：401 时提前关闭连接会让写入抛 IOException。
            // 先记住写入异常，仍然尝试读响应，这样能拿到 401/413 等真实错误码。
            var writeError: IOException? = null
            try {
                conn.outputStream.use { raw ->
                    val out = java.io.BufferedOutputStream(raw)
                    source.inputStream().use { input ->
                        val buffer = ByteArray(BUFFER_BYTES)
                        var sent = 0L
                        while (true) {
                            ensureNotTimedOut(deadline)
                            val n = input.read(buffer)
                            if (n < 0) break
                            out.write(buffer, 0, n)
                            sent += n
                            if (sent > size) throw ResourceFailure("文件在传输过程中变大了：$source", "local_error")
                            runCatching { onProgress(sent, size) }
                        }
                        if (sent != size) throw ResourceFailure("文件在传输过程中变小了：$source", "local_error")
                    }
                    out.flush()
                }
            } catch (e: IOException) {
                writeError = e
            }
            val status = try {
                conn.responseCode
            } catch (e: IOException) {
                throw writeError ?: e
            }
            if (writeError != null && status in 200..299) throw writeError
            val stream = if (status >= 400) conn.errorStream else conn.inputStream
            val body = stream?.use { readLimited(it, maxJsonResponseBytes, deadline) } ?: ByteArray(0)
            return replyOf(conn, status, body)
        } finally {
            runCatching { conn.disconnect() }
        }
    }

    // ---------------- 响应校验 ----------------

    /**
     * 401 只解析错误体、不验签；其余响应若带签名就验签（2xx 必须有签名），
     * 2xx 还要求 `X-Device-Id == 目标设备`。非 2xx 最终抛带错误码的 [ResourceFailure]。
     */
    private fun checkReply(reply: Reply, target: Target) {
        if (reply.status == 401) {
            val error = parseError(reply.body)
            // 不重试原请求；best-effort 问一次 /hello，区分「地址上换设备」和「密钥/时间戳问题」。
            val hello = runCatching {
                helloClient.hello(LanAddress.format(target.address.host, target.address.port))
            }.getOrNull()
            val observed = if (hello?.ok == true) hello.deviceId else null
            if (observed != null && observed != target.peer.deviceId) {
                throw ResourceFailure(
                    "这个地址现在是另一台设备（$observed），请重新配对",
                    "peer_changed",
                    401,
                )
            }
            throw ResourceFailure(
                error.message ?: "对方不认识本机（401），请重新配对",
                error.code ?: "unpaired",
                401,
            )
        }
        val signature = reply.signature
        if (!signature.isNullOrEmpty()) {
            if (!LanCrypto.verifyHmac(target.secret, reply.body, signature)) {
                throw ResourceFailure("对方返回的数据签名不对，请重新配对", "bad_signature", reply.status)
            }
        } else if (reply.status in 200..299) {
            throw ResourceFailure("对方响应没有签名，已拒绝", "bad_signature", reply.status)
        }
        if (reply.status in 200..299) {
            val deviceId = reply.deviceId
            if (deviceId.isNullOrEmpty()) {
                throw ResourceFailure("对方响应缺少 X-Device-Id，无法验证来源，已拒绝", "bad_signature", reply.status)
            }
            if (deviceId != target.peer.deviceId) {
                throw ResourceFailure(
                    "响应设备号（$deviceId）与已配对设备（${target.peer.deviceId}）不一致，已拒绝",
                    "peer_changed",
                    reply.status,
                )
            }
            return
        }
        val error = parseError(reply.body)
        throw ResourceFailure(
            error.message ?: "对方返回 HTTP ${reply.status}",
            error.code,
            reply.status,
        )
    }

    private fun requireOk(json: Map<String, Any?>, status: Int): Map<String, Any?> {
        if (json["ok"] != true) {
            val error = parseError(json)
            throw ResourceFailure(error.message ?: "对方返回了失败状态", error.code, status)
        }
        return json
    }

    private fun jsonOf(reply: Reply): Map<String, Any?> {
        if (reply.body.isEmpty()) throw ResourceFailure("对方返回了空响应", "bad_response", reply.status)
        return LanJson.parseObject(reply.body.toString(Charsets.UTF_8))
            ?: throw ResourceFailure("对方返回的内容无法解析", "bad_response", reply.status)
    }

    private fun parseError(body: ByteArray): ErrorBody {
        val json = LanJson.parseObject(body.toString(Charsets.UTF_8)) ?: return ErrorBody(null, null)
        return parseError(json)
    }

    private fun parseError(json: Map<String, Any?>): ErrorBody = ErrorBody(
        code = stringField(json["code"]),
        message = stringField(json["error"]) ?: stringField(json["message"]),
    )

    private data class ErrorBody(val code: String?, val message: String?)

    // ---------------- 下载 ----------------

    private fun download(
        target: Target,
        pathWithQuery: String,
        dest: File,
        onProgress: (Long, Long) -> Unit,
    ): WhiteNoiseDownloadResult {
        val file = dest.absoluteFile
        val parent = file.parentFile
        if (parent != null && !parent.exists() && !parent.mkdirs() && !parent.isDirectory) {
            throw ResourceFailure("无法创建下载目录：$parent", "local_error")
        }
        val part = File(parent ?: file, "${file.name}.part")
        runCatching { Files.deleteIfExists(part.toPath()) }
        val conn = open(target, "GET", pathWithQuery)
        val deadline = deadline()
        var moved = false
        try {
            signedHeaders(target, "GET", pathWithQuery, WhiteNoiseV2.EMPTY_SHA256, 0L, conn)
            conn.setRequestProperty("Accept", "*/*")
            val status = conn.responseCode
            if (status !in 200..299) {
                val body = conn.errorStream?.use { readLimited(it, maxJsonResponseBytes, deadline) }
                    ?: ByteArray(0)
                checkReply(replyOf(conn, status, body), target)
                throw ResourceFailure("对方返回 HTTP $status", null, status)
            }
            val deviceId = conn.getHeaderField("X-Device-Id")?.trim()
            if (deviceId.isNullOrEmpty()) {
                throw ResourceFailure("对方响应缺少 X-Device-Id，无法验证来源，已拒绝", "bad_signature", status)
            }
            if (deviceId != target.peer.deviceId) {
                throw ResourceFailure(
                    "响应设备号（$deviceId）与已配对设备（${target.peer.deviceId}）不一致，已拒绝",
                    "peer_changed",
                    status,
                )
            }
            val signature = conn.getHeaderField("X-Signature")?.trim()?.lowercase(Locale.ROOT)
            if (signature.isNullOrEmpty()) {
                throw ResourceFailure("对方响应没有签名，已拒绝", "bad_signature", status)
            }
            val expectedSha = conn.getHeaderField("X-Content-SHA256")
                ?.trim()?.lowercase(Locale.ROOT)?.takeIf { it.isNotEmpty() }
                ?: throw ResourceFailure(
                    "对方响应缺少 X-Content-SHA256，无法校验下载内容",
                    "missing_sha",
                    status,
                )
            val declaredLength = conn.getHeaderFieldLong("Content-Length", -1L)
            val total = if (declaredLength > 0L) declaredLength else 0L

            val digest = MessageDigest.getInstance("SHA-256")
            val mac = Mac.getInstance("HmacSHA256")
            val secretBytes = LanCrypto.hexToBytes(target.secret)
                ?: throw ResourceFailure("本机保存的密钥已损坏，请重新配对", "unpaired")
            mac.init(SecretKeySpec(secretBytes, "HmacSHA256"))

            var received = 0L
            conn.inputStream.use { raw ->
                java.io.BufferedOutputStream(java.io.FileOutputStream(part)).use { out ->
                    val buffer = ByteArray(BUFFER_BYTES)
                    while (true) {
                        ensureNotTimedOut(deadline)
                        val n = raw.read(buffer)
                        if (n < 0) break
                        out.write(buffer, 0, n)
                        digest.update(buffer, 0, n)
                        mac.update(buffer, 0, n)
                        received += n
                        runCatching { onProgress(received, total) }
                    }
                    out.flush()
                }
            }
            val actualSha = LanCrypto.bytesToHex(digest.digest())
            val actualSignature = LanCrypto.bytesToHex(mac.doFinal())
            if (!LanCrypto.constantTimeEquals(actualSignature, signature)) {
                throw ResourceFailure("对方返回的数据签名不对，请重新配对", "bad_signature", status)
            }
            if (!LanCrypto.constantTimeEquals(actualSha, expectedSha)) {
                throw ResourceFailure("下载内容校验失败（SHA-256 不一致）", "bad_hash", status)
            }
            try {
                Files.move(
                    part.toPath(),
                    file.toPath(),
                    StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING,
                )
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(part.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
            moved = true
            return WhiteNoiseDownloadResult(file, received, actualSha)
        } finally {
            if (!moved) runCatching { Files.deleteIfExists(part.toPath()) }
            runCatching { conn.disconnect() }
        }
    }

    // ---------------- 删除 ----------------

    private fun delete(target: Target, pathWithQuery: String) {
        val reply = executeJson(target, "DELETE", pathWithQuery)
        checkReply(reply, target)
        if (reply.body.isEmpty()) return
        val json = LanJson.parseObject(reply.body.toString(Charsets.UTF_8))
            ?: throw ResourceFailure("对方返回的内容无法解析", "bad_response", reply.status)
        requireOk(json, reply.status)
    }

    // ---------------- 解析 ----------------

    private fun parseManifest(json: Map<String, Any?>): WhiteNoiseManifest {
        val api = numberInt(json["api"]) ?: WhiteNoiseV2.API_VERSION
        val resources = (json["resources"] as? List<*>)
            ?.mapNotNull { it as? Map<*, *> }
            ?: throw ResourceFailure("manifest 里没有 resources", "bad_response")
        val entry = resources.firstOrNull { (it["kind"] as? String) == "whitenoise" }
            ?: resources.firstOrNull()
            ?: throw ResourceFailure("manifest 里没有 whitenoise 资源", "bad_response")
        return WhiteNoiseManifest(
            api = api,
            audioExtensions = stringList(entry["audioExtensions"]),
            coverExtensions = stringList(entry["coverExtensions"]),
            maxAudioBytes = numberLong(entry["maxAudioBytes"]) ?: 0L,
            maxCoverBytes = numberLong(entry["maxCoverBytes"]) ?: 0L,
        )
    }

    private fun parseScenes(json: Map<String, Any?>): List<WhiteNoiseScene> {
        // revision 是 v1 明确不需要的字段：不读取、不保存。
        val raw = json["scenes"] as? List<*>
            ?: throw ResourceFailure("列表缺少 scenes", "bad_response")
        return raw.mapNotNull { item ->
            val scene = item as? Map<*, *> ?: return@mapNotNull null
            val name = stringField(scene["name"]) ?: return@mapNotNull null
            val tracks = (scene["tracks"] as? List<*>).orEmpty().mapNotNull { rawTrack ->
                val track = rawTrack as? Map<*, *> ?: return@mapNotNull null
                val trackName = stringField(track["name"]) ?: return@mapNotNull null
                WhiteNoiseTrack(
                    name = trackName,
                    size = numberLong(track["size"]) ?: 0L,
                    sha256 = shaField(track["sha256"]) ?: "",
                    modifiedAt = numberLong(track["modifiedAt"]) ?: 0L,
                )
            }
            WhiteNoiseScene(name, tracks, parseCover(scene["cover"] as? Map<*, *>))
        }
    }

    private fun parseCover(raw: Map<*, *>?): WhiteNoiseCover {
        if (raw == null) return WhiteNoiseCover(null, "none", null)
        val source = stringField(raw["source"])?.lowercase(Locale.ROOT) ?: "none"
        if (source == "none") return WhiteNoiseCover(null, "none", null)
        return WhiteNoiseCover(
            name = stringField(raw["name"]),
            source = source,
            sha256 = shaField(raw["sha256"]),
        )
    }

    private fun stringList(value: Any?): List<String> =
        (value as? List<*>).orEmpty().mapNotNull { stringField(it) }

    private fun stringField(value: Any?): String? =
        (value as? String)?.trim()?.takeIf { it.isNotEmpty() }

    private fun shaField(value: Any?): String? =
        stringField(value)?.lowercase(Locale.ROOT)?.takeIf { it.length == 64 && it.all { c -> c in '0'..'9' || c in 'a'..'f' } }

    private fun numberLong(value: Any?): Long? = when (value) {
        is Number -> value.toLong()
        is String -> value.trim().toLongOrNull()
        else -> null
    }

    private fun numberInt(value: Any?): Int? = numberLong(value)?.let {
        if (it in Int.MIN_VALUE..Int.MAX_VALUE) it.toInt() else null
    }

    // ---------------- 工具 ----------------

    private fun validateSegment(value: String, label: String) {
        WhiteNoiseV2.invalidSegmentReason(value)?.let {
            throw ResourceFailure("$label 非法：$it（\"$value\"）", "bad_request")
        }
    }

    private fun validateExtension(ext: String): String {
        val clean = ext.trim().lowercase(Locale.ROOT).removePrefix(".")
        if (clean.isEmpty() || clean.length > 16 || !clean.all { it in 'a'..'z' || it in '0'..'9' }) {
            throw ResourceFailure("封面扩展名非法：$ext", "bad_request")
        }
        return clean
    }

    private fun requireReadableFile(source: File): Long {
        if (!source.isFile) throw ResourceFailure("文件不存在：${source.absolutePath}", "local_error")
        val size = source.length()
        if (size < 0L) throw ResourceFailure("无法读取文件大小：${source.absolutePath}", "local_error")
        return size
    }

    private fun sha256OfFile(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        try {
            file.inputStream().use { input ->
                val buffer = ByteArray(BUFFER_BYTES)
                while (true) {
                    val n = input.read(buffer)
                    if (n < 0) break
                    digest.update(buffer, 0, n)
                }
            }
        } catch (e: IOException) {
            throw ResourceFailure("读取文件失败：${e.message ?: e.javaClass.simpleName}", "local_error")
        }
        return LanCrypto.bytesToHex(digest.digest())
    }

    private fun audioContentType(fileName: String): String = when (fileName.substringAfterLast('.', "").lowercase(Locale.ROOT)) {
        "mp3" -> "audio/mpeg"
        "flac" -> "audio/flac"
        "ogg" -> "audio/ogg"
        "m4a" -> "audio/mp4"
        "wav" -> "audio/wav"
        "aac" -> "audio/aac"
        "opus" -> "audio/opus"
        else -> "application/octet-stream"
    }

    private fun imageContentType(ext: String): String = when (ext) {
        "jpg", "jpeg" -> "image/jpeg"
        "png" -> "image/png"
        "webp" -> "image/webp"
        else -> "application/octet-stream"
    }

    private fun deadline(): Long = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(requestTimeoutMs)

    private fun ensureNotTimedOut(deadline: Long) {
        if (System.nanoTime() - deadline > 0L) throw ResourceFailure("请求超时", "timeout")
    }

    private fun readLimited(input: InputStream, maxBytes: Long, deadline: Long): ByteArray {
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(16 * 1024)
        var total = 0L
        while (true) {
            ensureNotTimedOut(deadline)
            val n = input.read(buffer)
            if (n < 0) break
            total += n
            if (total > maxBytes) throw ResourceFailure("对方返回的内容太大，已拒绝", "too_large")
            out.write(buffer, 0, n)
        }
        return out.toByteArray()
    }

    private class ResourceFailure(
        message: String,
        val errorCode: String? = null,
        val httpStatus: Int? = null,
    ) : Exception(message)

    private fun <T> success(data: T): ResourceResult<T> = ResourceResult(ok = true, data = data)

    private inline fun <T> runResource(block: () -> ResourceResult<T>): ResourceResult<T> = try {
        block()
    } catch (e: ResourceFailure) {
        ResourceResult(false, message = e.message, errorCode = e.errorCode, httpStatus = e.httpStatus)
    } catch (e: InterruptedException) {
        Thread.currentThread().interrupt()
        ResourceResult(false, message = "请求被中断", errorCode = "interrupted")
    } catch (e: SocketTimeoutException) {
        ResourceResult(false, message = "连接或等待响应超时", errorCode = "timeout")
    } catch (e: IOException) {
        ResourceResult(false, message = "连不上对方：${e.message ?: e.javaClass.simpleName}", errorCode = "unreachable")
    } catch (e: Exception) {
        ResourceResult(false, message = "请求失败：${e.message ?: e.javaClass.simpleName}")
    }

    companion object {
        const val DEFAULT_CONNECT_TIMEOUT_MS: Long = 4_000L
        const val DEFAULT_REQUEST_TIMEOUT_MS: Long = 20L * 60 * 1000
        const val DEFAULT_SOCKET_READ_TIMEOUT_MS: Long = 60_000L

        /** JSON 响应（manifest/list/错误体/上传结果）的上限；二进制下载单独流式处理。 */
        const val MAX_JSON_RESPONSE_BYTES: Long = 1L * 1024 * 1024

        private const val HELLO_TIMEOUT_MS: Long = 5_000L
        private const val BUFFER_BYTES: Int = 64 * 1024
    }
}
