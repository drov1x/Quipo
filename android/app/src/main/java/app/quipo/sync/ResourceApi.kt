package app.quipo.sync

import android.content.Context
import app.quipo.data.SyncPrefs
import app.quipo.data.WhiteNoiseController
import app.quipo.domain.WhiteNoiseCatalog
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.BasicFileAttributes
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Semaphore
import java.util.concurrent.locks.ReentrantLock

/**
 * 资源接口的一次请求（由 [LanSync] 在读完请求头后构造）。
 *
 * body 不由这里预先读取：是否读、读多少由 [ResourceApi] 在认证/限额检查通过后决定。
 */
class ResourceRequest(
    val method: String,
    /** 原始 request-target（含查询串与 percent 编码）：V2 签名用它，路由再逐段解码。 */
    val rawTarget: String,
    val headers: Map<String, String>,
    /** [LanSync] 解析出的 Content-Length；缺头时为 0。 */
    val contentLength: Long,
    /** 请求里是否真的带了 Content-Length 头（PUT 必须带，GET/DELETE 不要求）。 */
    val hasContentLengthHeader: Boolean,
    val input: InputStream,
    val output: OutputStream,
    val socket: Socket? = null,
    /** 单请求总时限（毫秒，绝对时间）。 */
    val deadlineMs: Long = Long.MAX_VALUE,
    /**
     * 请求头里重复出现过的头名（小写）。重复的关键认证/长度头有歧义（请求走私风险），
     * 资源接口在认证后直接 400，不读 body。
     */
    val duplicateHeaders: Set<String> = emptySet()
) {
    fun header(name: String): String? =
        headers.entries.firstOrNull { it.key.equals(name, ignoreCase = true) }?.value
}

/**
 * 白噪音资源接口（`/resources/v1/…`，ToA v1）。
 *
 * 设计要点：
 * - **认证在读 body 之前**：未配对/头格式/时间戳/nonce/签名任一失败，直接回 401，绝不读大 body；
 * - 401（unpaired/bad_auth）不签名；其余响应（含 204 空 body、400/404/409/413/415/503/507 错误 JSON）
 *   一律 `X-Signature = HMAC-SHA256(secret, responseBody)` 并带 `X-Device-Id`；
 * - PUT 流式写同目录 `.part`，边写边算 SHA-256，长度与 `X-Content-SHA256` 都对上才原子 rename；
 * - 下载不整文件进内存：先流式算 SHA-256/HMAC，再发头 + 流式写 body（两次读取，O(1) 内存）。
 *
 * 路由见 [handle]；纯协议细节（canonical、路径解码、HMAC）在 [ResourceProtocol]。
 */
class ResourceApi(
    context: Context,
    private val clock: () -> Long = { System.currentTimeMillis() },
    /** 磁盘可用空间（测试可注入，用于 507）。 */
    private val usableSpace: (File) -> Long = { it.usableSpace },
    private val maxAudioBytes: Long = MAX_AUDIO_BYTES,
    private val maxCoverBytes: Long = MAX_COVER_BYTES,
    /** 并发大上传名额；测试注入 `Semaphore(0)` 可直接验证 503 busy。 */
    private val uploadPermits: Semaphore = Semaphore(MAX_CONCURRENT_UPLOADS),
    private val nonceWindowMs: Long = ResourceProtocol.NONCE_WINDOW_MS
) {

    private val appContext: Context = context.applicationContext
    private val assets = appContext.assets
    private val replayGuard = ReplayGuard(nonceWindowMs)
    private val sceneLocks = ConcurrentHashMap<String, ReentrantLock>()
    private val trackShaCache = ConcurrentHashMap<String, CachedSha>()

    // ---------------- 入口 ----------------

    fun handle(request: ResourceRequest) {
        request.socket?.let { socket ->
            runCatching { socket.soTimeout = SOCKET_READ_TIMEOUT_MS }
        }
        val auth = authenticate(request)
        if (auth is Auth.Denied) {
            drainAfterReject(request)
            // 401 不签名，但必须带 X-Device-Id（PC 据此区分「换设备」还是「密钥不对」）
            sendError(request.output, 401, auth.code, auth.message, secret = null, signed = false)
            return
        }
        val secret = (auth as Auth.Ok).secret
        val duplicated = request.duplicateHeaders.filter { it in CRITICAL_HEADERS }.sorted()
        if (duplicated.isNotEmpty()) {
            return sendError(
                request.output, 400, "bad_request",
                "关键请求头重复：${duplicated.joinToString()}", secret, signed = true
            )
        }
        try {
            val target = when (val parsed = ResourceProtocol.parseTarget(request.rawTarget)) {
                is ResourceProtocol.TargetResult.Ok -> parsed.target
                is ResourceProtocol.TargetResult.Invalid -> {
                    sendError(request.output, 400, parsed.code, parsed.message, secret, signed = true)
                    return
                }
            }
            val isPut = request.method.equals("PUT", ignoreCase = true)
            if (!isPut) {
                // GET/DELETE：canonical 恒 0；不要求发头，带了必须是 0
                if (request.hasContentLengthHeader && request.contentLength != 0L) {
                    sendError(request.output, 400, "bad_request", "GET/DELETE 不应带请求体", secret, true)
                    return
                }
            } else if (!request.hasContentLengthHeader) {
                sendError(request.output, 400, "bad_request", "PUT 必须带 Content-Length", secret, true)
                return
            }
            route(request, target, secret)
        } catch (t: Throwable) {
            android.util.Log.e("ResourceApi", "资源请求处理异常", t)
            runCatching {
                sendError(
                    request.output,
                    500,
                    "server_error",
                    t.message ?: t.javaClass.simpleName,
                    secret,
                    signed = true
                )
            }
        }
    }

    // ---------------- 认证（V2） ----------------

    private sealed interface Auth {
        data class Ok(val secret: String, val peerId: String) : Auth
        data class Denied(val code: String, val message: String) : Auth
    }

    /**
     * 校验顺序（ToA §2.2）：设备已配对 → 头格式 → 时间戳（±300s）→ nonce（10 分钟窗口）
     * → 验签。全部通过才返回 [Auth.Ok]；调用方在此之前不得读取 body。
     */
    private fun authenticate(request: ResourceRequest): Auth {
        val deviceId = request.header(ResourceProtocol.HEADER_DEVICE_ID)?.trim().orEmpty()
        if (!ResourceProtocol.isValidDeviceId(deviceId)) {
            return Auth.Denied("unpaired", "未配对或设备号无效")
        }
        val secret = SyncPrefs.pairSecret(appContext, deviceId)
            ?: return Auth.Denied("unpaired", "未配对")
        // canonical 用头里的原始字符串（只去 OWS）；freshness 用解析出的 Long。
        val rawTimestamp = request.header(ResourceProtocol.HEADER_TIMESTAMP)?.trim().orEmpty()
        val timestamp = ResourceProtocol.parseTimestamp(rawTimestamp)
            ?: return Auth.Denied("bad_auth", "X-Timestamp 格式不对")
        val nonce = request.header(ResourceProtocol.HEADER_NONCE)?.trim().orEmpty()
        if (!ResourceProtocol.isValidNonce(nonce)) {
            return Auth.Denied("bad_auth", "X-Nonce 格式不对")
        }
        val contentSha = request.header(ResourceProtocol.HEADER_CONTENT_SHA256)?.trim().orEmpty()
        if (!ResourceProtocol.isHex64(contentSha)) {
            return Auth.Denied("bad_auth", "X-Content-SHA256 缺失或格式不对")
        }
        // GET/DELETE 等非 PUT 请求没有 body：必须用空 body 的 SHA-256（ToA §2.2）。
        if (!request.method.equals("PUT", ignoreCase = true) &&
            !ResourceProtocol.constantTimeEqualsHex(ResourceProtocol.EMPTY_BODY_SHA256, contentSha)
        ) {
            return Auth.Denied("bad_auth", "非 PUT 请求的 X-Content-SHA256 必须是空 body 的 SHA-256")
        }
        val signature = request.header(ResourceProtocol.HEADER_SIGNATURE_V2)?.trim().orEmpty()
        if (!ResourceProtocol.isHex64(signature)) {
            return Auth.Denied("bad_auth", "X-Signature-V2 缺失或格式不对")
        }
        val nowMs = clock()
        if (!ResourceProtocol.isTimestampFresh(timestamp, nowMs / 1000L)) {
            return Auth.Denied("bad_auth", "时间戳偏差过大")
        }
        val canonical = ResourceProtocol.canonical(
            method = request.method,
            pathWithQuery = request.rawTarget,
            deviceId = deviceId,
            timestamp = rawTimestamp,
            nonce = nonce,
            contentSha256 = contentSha,
            contentLength = ResourceProtocol.canonicalContentLength(request.method, request.contentLength)
        )
        val expected = ResourceProtocol.hmacSha256Hex(secret, canonical.toByteArray(Charsets.UTF_8))
        val outcome = replayGuard.accept(nonce.lowercase(), nowMs) {
            expected != null && ResourceProtocol.constantTimeEqualsHex(expected, signature)
        }
        return when (outcome) {
            ReplayGuard.Result.ACCEPTED -> Auth.Ok(secret, deviceId)
            ReplayGuard.Result.REPLAYED -> Auth.Denied("bad_auth", "X-Nonce 已使用（重放）")
            // 认到头但验签失败：按 ToA「密钥不匹配」归为 unpaired
            ReplayGuard.Result.BAD_SIGNATURE -> Auth.Denied("unpaired", "签名无效或密钥不匹配")
        }
    }

    // ---------------- 路由 ----------------

    private fun route(request: ResourceRequest, target: ResourceProtocol.Target, secret: String) {
        val segments = target.segments
        if (segments.size < 3 || segments[0] != "resources" || segments[1] != "v1") {
            return sendError(request.output, 404, "not_found", "接口不存在", secret, true)
        }
        val rest = segments.drop(2)
        val method = request.method.uppercase()
        when (rest[0]) {
            "manifest" -> {
                if (rest.size != 1 || method != "GET") return notFound(request, secret)
                if (target.query.isNotEmpty()) {
                    return sendError(request.output, 400, "bad_request", "该接口不接受查询参数", secret, true)
                }
                sendManifest(request, secret)
            }

            "whitenoise" -> {
                // manifest 不受迁移限制；白噪音数据接口必须先完成旧外部目录迁移
                if (!WhiteNoiseCatalog.ensureMigrated(appContext)) {
                    return sendError(
                        request.output, 503, "migration_pending",
                        "手机正在迁移旧素材，请稍后重试", secret, true
                    )
                }
                routeWhiteNoise(request, target, rest.drop(1), secret)
            }

            else -> notFound(request, secret)
        }
    }

    private fun routeWhiteNoise(
        request: ResourceRequest,
        target: ResourceProtocol.Target,
        rest: List<String>,
        secret: String
    ) {
        val method = request.method.uppercase()
        when {
            rest.isEmpty() -> {
                if (method != "GET") return notFound(request, secret)
                if (target.query.isNotEmpty()) return badQuery(request, secret)
                listScenes(request, secret)
            }

            rest[0] == "tracks" && rest.size == 3 -> {
                val scene = rest[1]
                val file = rest[2]
                when (method) {
                    "GET" -> {
                        if (target.query.isNotEmpty()) return badQuery(request, secret)
                        getTrack(request, scene, file, secret)
                    }

                    "PUT" -> putTrack(request, scene, file, target, secret)
                    "DELETE" -> {
                        if (target.query.isNotEmpty()) return badQuery(request, secret)
                        deleteTrack(request, scene, file, secret)
                    }

                    else -> notFound(request, secret)
                }
            }

            rest[0] == "covers" && rest.size == 2 -> {
                when (method) {
                    "GET" -> {
                        if (target.query.isNotEmpty()) return badQuery(request, secret)
                        getCover(request, rest[1], secret)
                    }

                    "PUT" -> {
                        if (target.query.isNotEmpty()) return badQuery(request, secret)
                        putCover(request, rest[1], secret)
                    }
                    "DELETE" -> {
                        if (target.query.isNotEmpty()) return badQuery(request, secret)
                        deleteCover(request, rest[1], secret)
                    }

                    else -> notFound(request, secret)
                }
            }

            rest[0] == "scenes" && rest.size == 2 && method == "DELETE" -> {
                if (target.query.isNotEmpty()) return badQuery(request, secret)
                deleteScene(request, rest[1], secret)
            }

            else -> notFound(request, secret)
        }
    }

    private fun notFound(request: ResourceRequest, secret: String) =
        sendError(request.output, 404, "not_found", "接口不存在", secret, true)

    private fun badQuery(request: ResourceRequest, secret: String) =
        sendError(request.output, 400, "bad_request", "该接口不接受查询参数", secret, true)

    // ---------------- manifest / 列表 ----------------

    private fun sendManifest(request: ResourceRequest, secret: String) {
        val resources = listOf(
            linkedMapOf<String, Any?>(
                "kind" to "whitenoise",
                "audioExtensions" to WhiteNoiseCatalog.audioExtensions.sorted(),
                "coverExtensions" to WhiteNoiseCatalog.coverExtensions,
                "maxAudioBytes" to maxAudioBytes,
                "maxCoverBytes" to maxCoverBytes
            )
        )
        sendJson(
            request.output, 200,
            linkedMapOf("ok" to true, "api" to API_VERSION, "resources" to resources),
            secret
        )
    }

    private fun listScenes(request: ResourceRequest, secret: String) {
        val scenes = WhiteNoiseCatalog.load(appContext).map { scene ->
            val cover = WhiteNoiseCatalog.coverInfo(appContext, scene.id)
            linkedMapOf<String, Any?>(
                "name" to scene.id,
                "tracks" to scene.tracks.map { path ->
                    val file = File(path)
                    linkedMapOf<String, Any?>(
                        "name" to file.name,
                        "size" to file.length(),
                        "sha256" to trackSha256(file),
                        "modifiedAt" to file.lastModified()
                    )
                },
                "cover" to linkedMapOf<String, Any?>(
                    "name" to cover.name,
                    "source" to cover.source,
                    "sha256" to cover.sha256
                )
            )
        }
        sendJson(request.output, 200, linkedMapOf("ok" to true, "scenes" to scenes), secret)
    }

    // ---------------- 下载 ----------------

    private fun getTrack(request: ResourceRequest, scene: String, fileName: String, secret: String) {
        // 只允许真正的音轨：排除隐藏文件、上传中的 .part 与非音频扩展名。
        val extension = fileName.substringAfterLast('.', "").lowercase()
        if (fileName.startsWith(".") || extension.isEmpty() ||
            extension !in WhiteNoiseCatalog.audioExtensions
        ) {
            return sendError(request.output, 404, "not_found", "音轨不存在", secret, true)
        }
        val root = WhiteNoiseCatalog.audioRoot(appContext)
        val file = File(File(root, scene), fileName)
        if (!isInside(root, file) || !file.isFile) {
            return sendError(request.output, 404, "not_found", "音轨不存在", secret, true)
        }
        sendFile(request.output, file, secret)
    }

    private fun getCover(request: ResourceRequest, scene: String, secret: String) {
        val local = WhiteNoiseCatalog.localCoverFile(appContext, scene)?.takeIf { it.isFile }
        if (local != null) return sendFile(request.output, local, secret)
        val asset = WhiteNoiseCatalog.assetCoverPath(appContext, scene)
        if (asset != null) return sendAsset(request.output, asset, secret)
        sendError(request.output, 404, "not_found", "封面不存在", secret, true)
    }

    /**
     * 流式返回文件：**一次打开、同一个 fd 读两遍**。
     *
     * 第一遍算 SHA-256/HMAC 并发头，第二遍 `position(0)` 后写 body。API 的写路径用原子 rename
     * 替换目录项，不会改变已打开 fd 指向的 inode；即使文件在这期间被替换/删除，两遍读到的
     * 仍是同一份内容，头和 body 不会不一致。第一次打开失败（文件恰好被删）按 404 处理。
     */
    private fun sendFile(out: OutputStream, file: File, secret: String) {
        val handle = runCatching {
            FileChannel.open(file.toPath(), StandardOpenOption.READ)
        }.getOrNull()
            ?: return sendError(out, 404, "not_found", "文件不存在", secret, true)
        try {
            val digest = runCatching { digestHandle(secret, handle) }.getOrNull()
            if (digest == null) {
                return sendError(out, 500, "server_error", "读取文件失败", secret, true)
            }
            writeHead(
                out, 200, ResourceProtocol.contentTypeFor(file.name), digest.size,
                linkedMapOf(
                    "X-Content-SHA256" to digest.sha256,
                    "X-Signature" to digest.signature
                )
            )
            runCatching {
                handle.position(0)
                copyExactly(handle, out, digest.size)
            }
            runCatching { out.flush() }
        } finally {
            runCatching { handle.close() }
        }
    }

    /** 流式返回 APK 内置封面（assets）：与 [sendFile] 同法，两遍读取。 */
    private fun sendAsset(out: OutputStream, assetPath: String, secret: String) {
        val digest = runCatching {
            assets.open(assetPath).use { digestStream(secret, it) }
        }.getOrNull() ?: return sendError(out, 404, "not_found", "封面不存在", secret, true)
        writeHead(
            out, 200, ResourceProtocol.contentTypeFor(assetPath), digest.size,
            linkedMapOf(
                "X-Content-SHA256" to digest.sha256,
                "X-Signature" to digest.signature
            )
        )
        runCatching {
            assets.open(assetPath).use { copyExactly(it, out, digest.size) }
        }
        runCatching { out.flush() }
    }

    private data class StreamDigest(val size: Long, val sha256: String, val signature: String)

    private fun digestHandle(secret: String, handle: FileChannel): StreamDigest? =
        digest(secret) { buffer -> handle.read(ByteBuffer.wrap(buffer)) }

    private fun digestStream(secret: String, input: InputStream): StreamDigest? =
        digest(secret) { buffer -> input.read(buffer) }

    /** 流式摘要：内存 O(1)，每块同时喂 SHA-256 与 HMAC。 */
    private fun digest(secret: String, readChunk: (ByteArray) -> Int): StreamDigest? {
        val sha = ResourceProtocol.newSha256()
        val mac = ResourceProtocol.newHmac(secret) ?: return null
        val buffer = ByteArray(STREAM_BUFFER_BYTES)
        var total = 0L
        while (true) {
            val n = readChunk(buffer)
            if (n < 0) break
            if (n == 0) continue
            sha.update(buffer, 0, n)
            mac.update(buffer, 0, n)
            total += n
        }
        return StreamDigest(total, ResourceProtocol.hex(sha.digest()), ResourceProtocol.hmacHex(mac))
    }

    // ---------------- 上传 ----------------

    private fun putTrack(
        request: ResourceRequest,
        scene: String,
        fileName: String,
        target: ResourceProtocol.Target,
        secret: String
    ) {
        val extension = fileName.substringAfterLast('.', "").lowercase()
        if (extension.isEmpty() || extension !in WhiteNoiseCatalog.audioExtensions) {
            return sendEarlyError(
                request, 415, "unsupported_media",
                "不支持的音频格式：${extension.ifEmpty { "(无扩展名)" }}", secret
            )
        }
        val declared = request.contentLength
        if (declared <= 0) {
            return sendEarlyError(request, 400, "bad_request", "音频不能为空", secret)
        }
        if (declared > maxAudioBytes) {
            return sendEarlyError(
                request, 413, "too_large", "音频超过上限 $maxAudioBytes 字节", secret
            )
        }
        val root = WhiteNoiseCatalog.audioRoot(appContext)
        val dir = File(root, scene)
        val file = File(dir, fileName)
        if (!isInside(root, file)) {
            return sendError(request.output, 400, "bad_request", "路径不合法", secret, true)
        }
        val lock = sceneLock(scene)
        lock.lock()
        try {
            if (file.isFile && !target.overwrite) {
                return sendError(request.output, 409, "conflict", "同名音轨已存在（需 overwrite=1）", secret, true)
            }
            if (!dir.isDirectory && !dir.mkdirs()) {
                return sendError(request.output, 500, "server_error", "无法创建场景目录", secret, true)
            }
            if (usableSpace(dir) < declared + DISK_SAFETY_MARGIN_BYTES) {
                return sendError(request.output, 507, "no_space", "手机存储空间不足", secret, true)
            }
            if (!uploadPermits.tryAcquire()) {
                return sendError(request.output, 503, "busy", "有其它上传正在进行，请稍后重试", secret, true)
            }
            try {
                val part = File(dir, "$fileName.part")
                runCatching { part.delete() }
                val received = receiveToPart(request, part, declared)
                if (received is Receive.Failed) {
                    runCatching { part.delete() }
                    return sendError(request.output, 400, received.code, received.message, secret, true)
                }
                received as Receive.Ok
                val expected = request.header(ResourceProtocol.HEADER_CONTENT_SHA256)!!.trim().lowercase()
                if (!ResourceProtocol.constantTimeEqualsHex(expected, received.sha256)) {
                    runCatching { part.delete() }
                    return sendError(
                        request.output, 400, "bad_hash",
                        "请求体 SHA-256 与 X-Content-SHA256 不一致", secret, true
                    )
                }
                val existed = file.isFile
                if (!atomicReplace(part, file)) {
                    runCatching { part.delete() }
                    return sendError(request.output, 500, "server_error", "保存文件失败", secret, true)
                }
                trackShaCache.remove(file.absolutePath)
                WhiteNoiseController.notifyResourceChanged(scene, affectsPlayback = true)
                sendJson(
                    request.output, if (existed) 200 else 201,
                    linkedMapOf(
                        "ok" to true,
                        "scene" to scene,
                        "track" to fileName,
                        "size" to received.size,
                        "sha256" to received.sha256,
                        "created" to !existed,
                        "overwritten" to existed
                    ),
                    secret
                )
            } finally {
                uploadPermits.release()
            }
        } finally {
            lock.unlock()
        }
    }

    private fun putCover(request: ResourceRequest, coverSegment: String, secret: String) {
        val dot = coverSegment.lastIndexOf('.')
        if (dot <= 0 || dot == coverSegment.length - 1) {
            return sendError(request.output, 400, "bad_request", "封面路径应为 {scene}.{ext}", secret, true)
        }
        val scene = coverSegment.substring(0, dot)
        val extension = coverSegment.substring(dot + 1).lowercase()
        if (!ResourceProtocol.isValidSegment(scene)) {
            return sendError(request.output, 400, "bad_request", "场景名不合法", secret, true)
        }
        if (extension !in WhiteNoiseCatalog.coverExtensions) {
            return sendError(
                request.output, 415, "unsupported_media",
                "不支持的封面格式：$extension", secret, true
            )
        }
        val declared = request.contentLength
        if (declared <= 0) {
            return sendEarlyError(request, 400, "bad_request", "封面不能为空", secret)
        }
        if (declared > maxCoverBytes) {
            return sendEarlyError(
                request, 413, "too_large", "封面超过上限 $maxCoverBytes 字节", secret
            )
        }
        val root = WhiteNoiseCatalog.coverRoot(appContext)
        val file = File(root, "$scene.$extension")
        if (!isInside(root, file)) {
            return sendError(request.output, 400, "bad_request", "路径不合法", secret, true)
        }
        val lock = sceneLock(scene)
        lock.lock()
        try {
            if (!root.isDirectory && !root.mkdirs()) {
                return sendError(request.output, 500, "server_error", "无法创建封面目录", secret, true)
            }
            if (usableSpace(root) < declared + DISK_SAFETY_MARGIN_BYTES) {
                return sendError(request.output, 507, "no_space", "手机存储空间不足", secret, true)
            }
            val part = File(root, "$scene.$extension.part")
            runCatching { part.delete() }
            val received = receiveToPart(request, part, declared, keepHead = IMAGE_SNIFF_BYTES)
            if (received is Receive.Failed) {
                runCatching { part.delete() }
                return sendError(request.output, 400, received.code, received.message, secret, true)
            }
            received as Receive.Ok
            val expected = request.header(ResourceProtocol.HEADER_CONTENT_SHA256)!!.trim().lowercase()
            if (!ResourceProtocol.constantTimeEqualsHex(expected, received.sha256)) {
                runCatching { part.delete() }
                return sendError(
                    request.output, 400, "bad_hash",
                    "请求体 SHA-256 与 X-Content-SHA256 不一致", secret, true
                )
            }
            val sniffed = ResourceProtocol.sniffImageExtension(received.head)
            if (sniffed == null || !ResourceProtocol.imageExtensionsCompatible(extension, sniffed)) {
                runCatching { part.delete() }
                return sendError(
                    request.output, 415, "unsupported_media",
                    "封面内容不是 JPEG/PNG/WEBP 或与扩展名不符", secret, true
                )
            }
            // 同一场景只保留一个本地封面：先删其它扩展名的旧封面，再落盘新文件
            // 同一场景只保留一个本地封面：落盘新封面后再删其它扩展名的旧封面
            val previousCover = WhiteNoiseCatalog.localCoverFile(appContext, scene)
                ?.takeIf { it.absolutePath != file.absolutePath }
            if (!atomicReplace(part, file)) {
                runCatching { part.delete() }
                return sendError(request.output, 500, "server_error", "保存封面失败", secret, true)
            }
            runCatching { previousCover?.delete() }
            WhiteNoiseController.notifyResourceChanged(scene, affectsPlayback = false)
            sendJson(
                request.output, 200,
                linkedMapOf(
                    "ok" to true,
                    "scene" to scene,
                    "cover" to file.name,
                    "size" to received.size,
                    "sha256" to received.sha256
                ),
                secret
            )
        } finally {
            lock.unlock()
        }
    }

    private sealed interface Receive {
        data class Ok(val size: Long, val sha256: String, val head: ByteArray) : Receive
        data class Failed(val code: String, val message: String) : Receive
    }

    /**
     * 把声明的 [declared] 字节从 socket 流式写进 [part]（64KiB 缓冲），同时算 SHA-256。
     * 绝不整块分配 body；中断/超时/短 body 返回 [Receive.Failed]，由调用方删 `.part`。
     */
    private fun receiveToPart(
        request: ResourceRequest,
        part: File,
        declared: Long,
        keepHead: Int = 0
    ): Receive {
        val sha = ResourceProtocol.newSha256()
        val head = ByteArrayOutputStream()
        var total = 0L
        try {
            FileOutputStream(part).use { out ->
                val buffer = ByteArray(UPLOAD_BUFFER_BYTES)
                while (total < declared) {
                    if (clock() > request.deadlineMs) {
                        return Receive.Failed("bad_hash", "上传超时")
                    }
                    val want = minOf(buffer.size.toLong(), declared - total).toInt()
                    val n = try {
                        request.input.read(buffer, 0, want)
                    } catch (e: IOException) {
                        return Receive.Failed("bad_hash", "上传中断：${e.message ?: "IO 错误"}")
                    }
                    if (n <= 0) return Receive.Failed("bad_hash", "上传不完整")
                    out.write(buffer, 0, n)
                    sha.update(buffer, 0, n)
                    total += n
                    if (keepHead > 0 && head.size() < keepHead) {
                        head.write(buffer, 0, minOf(n, keepHead - head.size()))
                    }
                }
                out.flush()
                runCatching { out.fd.sync() }
            }
        } catch (e: IOException) {
            return Receive.Failed("bad_hash", "写入文件失败：${e.message ?: "IO 错误"}")
        }
        return Receive.Ok(total, ResourceProtocol.hex(sha.digest()), head.toByteArray())
    }

    // ---------------- 删除 ----------------

    private fun deleteTrack(request: ResourceRequest, scene: String, fileName: String, secret: String) {
        val root = WhiteNoiseCatalog.audioRoot(appContext)
        val file = File(File(root, scene), fileName)
        val lock = sceneLock(scene)
        lock.lock()
        try {
            if (!isInside(root, file) || !file.isFile) {
                return sendError(request.output, 404, "not_found", "音轨不存在", secret, true)
            }
            if (!file.delete()) {
                return sendError(request.output, 500, "server_error", "删除音轨失败", secret, true)
            }
            trackShaCache.remove(file.absolutePath)
            WhiteNoiseController.notifyResourceChanged(scene, affectsPlayback = true)
            sendEmpty(request.output, 204, secret)
        } finally {
            lock.unlock()
        }
    }

    private fun deleteCover(request: ResourceRequest, scene: String, secret: String) {
        val lock = sceneLock(scene)
        lock.lock()
        try {
            val local = WhiteNoiseCatalog.localCoverFile(appContext, scene)?.takeIf { it.isFile }
                ?: return sendError(request.output, 404, "not_found", "本地封面不存在", secret, true)
            if (!local.delete()) {
                return sendError(request.output, 500, "server_error", "删除封面失败", secret, true)
            }
            WhiteNoiseController.notifyResourceChanged(scene, affectsPlayback = false)
            sendEmpty(request.output, 204, secret)
        } finally {
            lock.unlock()
        }
    }

    private fun deleteScene(request: ResourceRequest, scene: String, secret: String) {
        val root = WhiteNoiseCatalog.audioRoot(appContext)
        val dir = File(root, scene)
        val lock = sceneLock(scene)
        lock.lock()
        try {
            // 只允许 audioRoot 的直接子目录本身：canonical 校验防 .. / 符号链接逃逸。
            if (!isDirectChild(root, dir) || Files.isSymbolicLink(dir.toPath()) ||
                (dir.exists() && !dir.isDirectory)
            ) {
                return sendError(request.output, 404, "not_found", "场景不存在", secret, true)
            }
            val cover = WhiteNoiseCatalog.localCoverFile(appContext, scene)?.takeIf { it.isFile }
            val hasTracks = dir.isDirectory && dir.listFiles()?.any { it.isFile } == true
            if (!hasTracks && cover == null) {
                return sendError(request.output, 404, "not_found", "场景不存在", secret, true)
            }
            if (dir.exists() && !deleteTreeNoFollow(dir)) {
                return sendError(request.output, 500, "server_error", "删除场景失败", secret, true)
            }
            runCatching { cover?.delete() }
            val prefix = dir.absolutePath + File.separator
            trackShaCache.keys.filter { it.startsWith(prefix) }.forEach { trackShaCache.remove(it) }
            WhiteNoiseController.notifyResourceChanged(scene, affectsPlayback = true)
            sendEmpty(request.output, 204, secret)
        } finally {
            lock.unlock()
        }
    }

    // ---------------- 响应 ----------------

    private fun sendJson(
        out: OutputStream,
        status: Int,
        payload: Map<String, Any?>,
        secret: String
    ) {
        val body = Json.write(payload).toByteArray(Charsets.UTF_8)
        writeHead(
            out, status, JSON_CONTENT_TYPE, body.size.toLong(),
            linkedMapOf("X-Signature" to signature(secret, body))
        )
        runCatching {
            out.write(body)
            out.flush()
        }
    }

    private fun sendError(
        out: OutputStream,
        status: Int,
        code: String,
        message: String,
        secret: String?,
        signed: Boolean
    ) {
        val payload = linkedMapOf<String, Any?>(
            "ok" to false,
            "code" to code,
            "error" to message,
            "deviceId" to SyncPrefs.deviceId(appContext)
        )
        val body = Json.write(payload).toByteArray(Charsets.UTF_8)
        val extras = LinkedHashMap<String, String>()
        if (signed && secret != null) extras["X-Signature"] = signature(secret, body)
        writeHead(out, status, JSON_CONTENT_TYPE, body.size.toLong(), extras)
        runCatching {
            out.write(body)
            out.flush()
        }
    }

    /** 204：无 body，但仍签空 body 并带设备号。 */
    private fun sendEmpty(out: OutputStream, status: Int, secret: String) {
        writeHead(
            out, status, null, 0L,
            linkedMapOf("X-Signature" to signature(secret, ByteArray(0)))
        )
        runCatching { out.flush() }
    }

    private fun signature(secret: String, body: ByteArray): String =
        ResourceProtocol.hmacSha256Hex(secret, body).orEmpty()

    private fun writeHead(
        out: OutputStream,
        status: Int,
        contentType: String?,
        contentLength: Long,
        extraHeaders: Map<String, String>
    ) {
        val builder = StringBuilder()
        builder.append("HTTP/1.1 ").append(status).append(' ')
            .append(REASON.getOrElse(status) { "Unknown" }).append("\r\n")
        if (contentType != null) builder.append("Content-Type: ").append(contentType).append("\r\n")
        extraHeaders.forEach { (key, value) ->
            builder.append(key).append(": ").append(value).append("\r\n")
        }
        builder.append("X-Device-Id: ").append(SyncPrefs.deviceId(appContext)).append("\r\n")
        builder.append("Connection: close\r\n")
        // RFC 9110 §8.6：204 响应不能带 Content-Length（body 仍签空 body 的 HMAC）。
        if (status != 204) {
            builder.append("Content-Length: ").append(contentLength).append("\r\n")
        }
        builder.append("\r\n")
        out.write(builder.toString().toByteArray(Charsets.US_ASCII))
    }

    /** 提前拒绝（认证后、读 body 前）：小 body 先丢弃再响应，避免对端只看到 TCP RST。 */
    private fun sendEarlyError(
        request: ResourceRequest,
        status: Int,
        code: String,
        message: String,
        secret: String
    ) {
        drainAfterReject(request)
        sendError(request.output, status, code, message, secret, signed = true)
    }

    /**
     * 丢弃声明长度不大的请求体（只丢弃、不缓存），让仍在发送小 body 的对端能收到错误响应。
     * 超过 [MAX_REJECT_DRAIN_BYTES] 的大 body 不读；没有真实 socket（单测）时也不读。
     */
    private fun drainAfterReject(request: ResourceRequest) {
        val socket = request.socket ?: return
        val declared = request.contentLength
        if (declared <= 0L || declared > MAX_REJECT_DRAIN_BYTES) return
        val previous = runCatching { socket.soTimeout }.getOrDefault(SOCKET_READ_TIMEOUT_MS)
        try {
            runCatching { socket.soTimeout = DRAIN_TIMEOUT_MS }
            val buffer = ByteArray(8 * 1024)
            var left = declared
            val deadline = System.currentTimeMillis() + DRAIN_BUDGET_MS
            while (left > 0 && System.currentTimeMillis() < deadline) {
                val n = runCatching {
                    request.input.read(buffer, 0, minOf(buffer.size.toLong(), left).toInt())
                }.getOrDefault(-1)
                if (n <= 0) break
                left -= n
            }
        } finally {
            runCatching { socket.soTimeout = previous }
        }
    }

    // ---------------- 文件工具 ----------------

    /**
     * 解析真实路径：存在的文件用 `toRealPath()`（会解开 symlink/junction），不存在的文件
     * 先解析父目录再拼文件名，避免通过 junction 写到根外。
     */
    private fun resolvedPath(file: File): Path {
        if (file.exists()) return file.toPath().toRealPath()
        val canonical = file.canonicalFile
        val parent = canonical.parentFile
        return if (parent != null && parent.exists()) {
            parent.toPath().toRealPath().resolve(canonical.name)
        } else {
            canonical.toPath()
        }
    }

    /** 保证 [file] 规范化后位于 [root] 内（拒绝 `..` / 符号链接/junction 逃逸）。 */
    private fun isInside(root: File, file: File): Boolean = runCatching {
        val rootPath = resolvedPath(root)
        val filePath = resolvedPath(file)
        filePath != rootPath && filePath.startsWith(rootPath)
    }.getOrDefault(false)

    /** [file] 规范化后是否是 [root] 的直接子项（不跟随符号链接逃逸到别处）。 */
    private fun isDirectChild(root: File, file: File): Boolean = runCatching {
        val rootPath = resolvedPath(root)
        val filePath = resolvedPath(file)
        filePath != rootPath && filePath.parent == rootPath
    }.getOrDefault(false)

    /**
     * 不用 ATOMIC_MOVE 的退化路径：优先 `Files.move(REPLACE_EXISTING)`，**绝不先删目标**。
     * 两者都失败时保留旧文件并返回 false，由调用方删 `.part` 并报错。
     */
    private fun atomicReplace(source: File, target: File): Boolean {
        try {
            Files.move(
                source.toPath(), target.toPath(),
                StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE
            )
            return true
        } catch (_: Exception) {
            // 某些文件系统不支持 ATOMIC_MOVE：退化为非原子 move（同一目录仍是 rename）
        }
        return runCatching {
            Files.move(source.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
            true
        }.getOrDefault(false)
    }

    /**
     * 删除目录树，但不跟随符号链接：`walkFileTree` 默认把链接当文件删掉，
     * 不会像 `File.deleteRecursively` 那样递归进链接目标。
     */
    private fun deleteTreeNoFollow(dir: File): Boolean = runCatching {
        Files.walkFileTree(
            dir.toPath(),
            object : SimpleFileVisitor<Path>() {
                override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                    Files.delete(file)
                    return FileVisitResult.CONTINUE
                }

                override fun postVisitDirectory(dir: Path, exc: IOException?): FileVisitResult {
                    if (exc != null) throw exc
                    Files.delete(dir)
                    return FileVisitResult.CONTINUE
                }
            }
        )
        true
    }.getOrDefault(false)

    private fun copyExactly(input: FileChannel, out: OutputStream, length: Long) {
        val buffer = ByteArray(STREAM_BUFFER_BYTES)
        val byteBuffer = ByteBuffer.wrap(buffer)
        var left = length
        while (left > 0) {
            byteBuffer.clear()
            byteBuffer.limit(minOf(buffer.size.toLong(), left).toInt())
            val n = input.read(byteBuffer)
            if (n < 0) break
            if (n == 0) continue
            out.write(buffer, 0, n)
            left -= n
        }
    }

    private fun copyExactly(input: InputStream, out: OutputStream, length: Long) {
        val buffer = ByteArray(STREAM_BUFFER_BYTES)
        var left = length
        while (left > 0) {
            val n = input.read(buffer, 0, minOf(buffer.size.toLong(), left).toInt())
            if (n < 0) break
            if (n == 0) continue
            out.write(buffer, 0, n)
            left -= n
        }
    }

    private fun sceneLock(scene: String): ReentrantLock =
        sceneLocks.computeIfAbsent(scene) { ReentrantLock() }

    private data class CachedSha(val size: Long, val modifiedAt: Long, val sha256: String)

    /**
     * 列表用的 track SHA-256：按 `path + size + mtime` 缓存，避免大库每次列表都重读全部文件。
     * 写/删成功后主动失效对应条目。
     */
    private fun trackSha256(file: File): String {
        val size = file.length()
        val modifiedAt = file.lastModified()
        val cached = trackShaCache[file.absolutePath]
        if (cached != null && cached.size == size && cached.modifiedAt == modifiedAt) {
            return cached.sha256
        }
        val digest = runCatching {
            val sha = ResourceProtocol.newSha256()
            file.inputStream().use { input ->
                val buffer = ByteArray(STREAM_BUFFER_BYTES)
                while (true) {
                    val n = input.read(buffer)
                    if (n < 0) break
                    if (n > 0) sha.update(buffer, 0, n)
                }
            }
            ResourceProtocol.hex(sha.digest())
        }.getOrElse { return "" }
        trackShaCache[file.absolutePath] = CachedSha(size, modifiedAt, digest)
        return digest
    }

    /**
     * nonce 防重放：10 分钟窗口、并发安全。
     *
     * 「查重 → 验签 → 记录」在同一把锁内完成：并发的同 nonce 请求不会两个都通过；
     * 验签失败不记录 nonce（否则伪造请求可以烧掉合法请求的 nonce）。
     */
    internal class ReplayGuard(private val windowMs: Long) {
        enum class Result { ACCEPTED, REPLAYED, BAD_SIGNATURE }

        private val lock = Any()
        private val seen = HashMap<String, Long>()

        fun accept(nonce: String, now: Long, verify: () -> Boolean): Result {
            synchronized(lock) {
                prune(now)
                if (seen.containsKey(nonce)) return Result.REPLAYED
                if (!verify()) return Result.BAD_SIGNATURE
                seen[nonce] = now
                return Result.ACCEPTED
            }
        }

        fun size(): Int = synchronized(lock) { seen.size }

        private fun prune(now: Long) {
            val iterator = seen.entries.iterator()
            while (iterator.hasNext()) {
                if (iterator.next().value <= now - windowMs) iterator.remove()
            }
        }
    }

    companion object {
        const val API_VERSION = 1
        /** 音频单文件上限 200 MiB（ToA §1.4）。 */
        const val MAX_AUDIO_BYTES = 209_715_200L
        /** 封面单文件上限 10 MiB。 */
        const val MAX_COVER_BYTES = 10_485_760L
        /** PUT 期间 socket 读超时：等待数据 30 秒。 */
        const val SOCKET_READ_TIMEOUT_MS = 30_000
        /** 单请求总时限：15 分钟（200 MiB 在慢 Wi-Fi 上也够）。 */
        const val REQUEST_DEADLINE_MS = 15 * 60 * 1000L
        /** 流式读写缓冲。 */
        const val UPLOAD_BUFFER_BYTES = 64 * 1024
        const val STREAM_BUFFER_BYTES = 64 * 1024
        /** 磁盘剩余空间的保留余量：不足时提前 507，避免写到一半把系统盘塞满。 */
        const val DISK_SAFETY_MARGIN_BYTES = 32L * 1024 * 1024
        /** 同时进行的大上传数。 */
        const val MAX_CONCURRENT_UPLOADS = 2
        /** 提前拒绝时最多丢弃多少已声明的 body（不读大 body）。 */
        private const val MAX_REJECT_DRAIN_BYTES = 4L * 1024 * 1024
        private const val DRAIN_TIMEOUT_MS = 2_000
        private const val DRAIN_BUDGET_MS = 3_000
        /** 重复出现即有歧义（请求走私/认证绕过）的请求头（小写）。 */
        private val CRITICAL_HEADERS = setOf(
            "content-length",
            "x-device-id",
            "x-signature-v2",
            "x-content-sha256",
            "x-timestamp",
            "x-nonce"
        )
        private const val IMAGE_SNIFF_BYTES = 12
        private const val JSON_CONTENT_TYPE = "application/json; charset=utf-8"

        private val REASON = mapOf(
            200 to "OK",
            201 to "Created",
            204 to "No Content",
            400 to "Bad Request",
            401 to "Unauthorized",
            404 to "Not Found",
            409 to "Conflict",
            413 to "Payload Too Large",
            415 to "Unsupported Media Type",
            500 to "Internal Server Error",
            503 to "Service Unavailable",
            507 to "Insufficient Storage"
        )
    }
}
