package app.quipo.sync

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.security.MessageDigest
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * 白噪音资源接口（`/resources/v1/…`，ToA v1）的纯协议部分：
 * V2 canonical、HMAC-SHA256、SHA-256、请求目标/路径/查询串解析与校验。
 *
 * 这里全部是无状态纯函数（不做 IO、不碰 Android API），便于单测逐字节对拍 ToA §2.4
 * 的共享测试向量，也方便 PC 端用同一套规则实现。
 */
object ResourceProtocol {

    /** V2 canonical 的第一行。 */
    const val CANONICAL_VERSION = "v2"

    /** 空 body 的 SHA-256（GET/DELETE 的 `X-Content-SHA256`）。 */
    const val EMPTY_BODY_SHA256 =
        "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855"

    /** scene / file 单段解码后 UTF-8 字节上限。 */
    const val MAX_SEGMENT_BYTES = 160

    /** 允许的时间戳偏差（秒）。 */
    const val MAX_TIMESTAMP_SKEW_SECONDS = 300L

    /** nonce 防重放窗口（毫秒）。 */
    const val NONCE_WINDOW_MS = 10 * 60 * 1000L

    /** 认证头名字（取值大小写不敏感由调用方处理）。 */
    const val HEADER_DEVICE_ID = "X-Device-Id"
    const val HEADER_TIMESTAMP = "X-Timestamp"
    const val HEADER_NONCE = "X-Nonce"
    const val HEADER_CONTENT_SHA256 = "X-Content-SHA256"
    const val HEADER_SIGNATURE_V2 = "X-Signature-V2"
    const val HEADER_SIGNATURE = "X-Signature"

    /** `/resources/v1` 前缀（不含查询串）。 */
    const val PREFIX = "/resources/v1"

    // ---------------- 请求目标（原始 request-target） ----------------

    /** 解析后的请求目标：保留原始串（签名用），路径已逐段解码并校验。 */
    data class Target(
        val rawTarget: String,
        val rawPath: String,
        val rawQuery: String?,
        /** 解码后的路径段，例如 ["resources","v1","whitenoise"]。 */
        val segments: List<String>,
        val query: Map<String, String>
    ) {
        /** 只有 `overwrite=1` 有意义。 */
        val overwrite: Boolean get() = query["overwrite"] == "1"
    }

    sealed interface TargetResult {
        data class Ok(val target: Target) : TargetResult
        data class Invalid(val code: String, val message: String) : TargetResult
    }

    /**
     * 按**原始 request-target** 解析（ToA §1.7）：先按 `?` 拆 raw path/query，
     * 再对 path 逐段做一次 UTF-8 percent-decode。签名用原始串，路由用解码后的段。
     *
     * 拒绝：非 `/` 开头、空段（尾斜杠/双斜杠）、非法 `%`、非法 UTF-8、
     * 解码后为空/`.`/`..`/含 `/`、`\`/控制字符/超过 160 字节的段；
     * query 只接受 `overwrite=1`（可重复出现同名参数视为错误）。
     */
    fun parseTarget(rawTarget: String): TargetResult {
        val qIndex = rawTarget.indexOf('?')
        val rawPath = if (qIndex >= 0) rawTarget.substring(0, qIndex) else rawTarget
        val rawQuery = if (qIndex >= 0) rawTarget.substring(qIndex + 1) else null
        if (!rawPath.startsWith("/")) {
            return TargetResult.Invalid("bad_request", "请求路径必须以 / 开头")
        }
        if (rawPath.length > MAX_RAW_PATH_CHARS) {
            return TargetResult.Invalid("bad_request", "请求路径过长")
        }
        val rawSegments = rawPath.split('/').drop(1)
        if (rawSegments.isEmpty()) {
            return TargetResult.Invalid("bad_request", "请求路径为空")
        }
        val segments = ArrayList<String>(rawSegments.size)
        for (raw in rawSegments) {
            if (raw.isEmpty()) {
                return TargetResult.Invalid("bad_request", "请求路径包含空段（尾斜杠或双斜杠）")
            }
            val decoded = percentDecode(raw)
                ?: return TargetResult.Invalid("bad_request", "路径段编码非法")
            if (!isValidSegment(decoded)) {
                return TargetResult.Invalid("bad_request", "路径段不合法")
            }
            segments += decoded
        }
        val query = LinkedHashMap<String, String>()
        if (!rawQuery.isNullOrEmpty()) {
            for (part in rawQuery.split('&')) {
                if (part.isEmpty()) {
                    return TargetResult.Invalid("bad_request", "查询串格式不对")
                }
                val eq = part.indexOf('=')
                val rawKey = if (eq >= 0) part.substring(0, eq) else part
                val rawValue = if (eq >= 0) part.substring(eq + 1) else ""
                val key = percentDecode(rawKey)
                    ?: return TargetResult.Invalid("bad_request", "查询参数编码非法")
                val value = percentDecode(rawValue)
                    ?: return TargetResult.Invalid("bad_request", "查询参数编码非法")
                if (query.put(key, value) != null) {
                    return TargetResult.Invalid("bad_request", "查询参数重复：$key")
                }
            }
            val unsupported = query.keys.filter { it != "overwrite" }
            if (unsupported.isNotEmpty()) {
                return TargetResult.Invalid("bad_request", "不支持的查询参数：${unsupported.first()}")
            }
            if (query["overwrite"] != null && query["overwrite"] != "1") {
                return TargetResult.Invalid("bad_request", "overwrite 只支持 1")
            }
        }
        return TargetResult.Ok(Target(rawTarget, rawPath, rawQuery, segments, query))
    }

    /** 路径是否落在资源域（用于 LanSync 分发）。只看 raw path，不看查询串。 */
    fun isResourcePath(rawTarget: String): Boolean {
        val path = rawTarget.substringBefore('?')
        return path == PREFIX || path.startsWith("$PREFIX/")
    }

    /**
     * 对单段做一次 percent-decode（严格 UTF-8）：
     * - `%XX` 按字节解，其余字符取其 ISO-8859-1 字节（HTTP 头就按 latin1 读入）；
     * - `+` 保持字面量（ToA：空格用 `%20`，不按表单编码）；
     * - 非法 `%` 序列 / 非法 UTF-8 返回 null。
     */
    fun percentDecode(raw: String): String? {
        val out = ByteArrayOutputStream(raw.length)
        var i = 0
        while (i < raw.length) {
            val c = raw[i]
            if (c == '%') {
                if (i + 2 >= raw.length) return null
                val hi = hexValue(raw[i + 1])
                val lo = hexValue(raw[i + 2])
                if (hi < 0 || lo < 0) return null
                out.write((hi shl 4) or lo)
                i += 3
            } else {
                if (c.code > 0xFF) return null
                out.write(c.code)
                i++
            }
        }
        return strictUtf8(out.toByteArray())
    }

    /** 解码后的单段是否可安全用作场景/文件名。 */
    fun isValidSegment(segment: String): Boolean {
        if (segment.isEmpty()) return false
        if (segment == "." || segment == "..") return false
        if (segment.any { it == '/' || it == '\\' }) return false
        if (segment.any { it < ' ' || it == '\u007f' }) return false
        if (segment.toByteArray(Charsets.UTF_8).size > MAX_SEGMENT_BYTES) return false
        return true
    }

    // ---------------- canonical / 签名 / 摘要 ----------------

    /**
     * V2 canonical（无尾随换行，`\n` 连接）：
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
     * `Content-Length`：PUT 为实际 body 长度；GET/DELETE 恒为 `0`（不要求实际发送该头）。
     *
     * `timestamp` 传 `X-Timestamp` 头的**原始值**（仅去掉可选空白）：canonical 直接按发送的
     * 字符串拼接，不做 Long 规范化。这样前导零等写法只要两端用同一字符串签就能对上；
     * ToA §2.4 的向量时间戳本身没有前导零，输出不变。
     */
    fun canonical(
        method: String,
        pathWithQuery: String,
        deviceId: String,
        timestamp: String,
        nonce: String,
        contentSha256: String,
        contentLength: Long
    ): String = buildString {
        append(CANONICAL_VERSION).append('\n')
        append(method.uppercase()).append('\n')
        append(pathWithQuery).append('\n')
        append(deviceId).append('\n')
        append(timestamp).append('\n')
        append(nonce).append('\n')
        append(contentSha256).append('\n')
        append(contentLength)
    }

    /** canonical 里 `{Content-Length}` 的取值规则（ToA §1.1）。 */
    fun canonicalContentLength(method: String, actualContentLength: Long): Long =
        if (method.equals("PUT", ignoreCase = true)) actualContentLength else 0L

    /** `X-Device-Id` 格式：1–64 位 `[A-Za-z0-9_-]`。 */
    fun isValidDeviceId(id: String): Boolean =
        id.length in 1..64 && id.all {
            it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it == '-' || it == '_'
        }

    /** `X-Timestamp`：纯十进制 Unix 秒。 */
    fun parseTimestamp(raw: String?): Long? {
        val text = raw?.trim().orEmpty()
        if (text.isEmpty() || text.length > 19) return null
        if (!text.all { it in '0'..'9' }) return null
        return text.toLongOrNull()
    }

    /** 时间戳偏差（秒）是否在允许范围内。 */
    fun isTimestampFresh(timestampSeconds: Long, nowSeconds: Long): Boolean =
        kotlin.math.abs(nowSeconds - timestampSeconds) <= MAX_TIMESTAMP_SKEW_SECONDS

    /** `X-Nonce`：16 字节随机数的 hex（32 位，大小写都接受，重放判定统一转小写）。 */
    fun isValidNonce(raw: String?): Boolean {
        val text = raw?.trim().orEmpty()
        return text.length == 32 && text.all { hexValue(it) >= 0 }
    }

    /** 64 位 hex（签名、body SHA-256）。 */
    fun isHex64(raw: String?): Boolean {
        val text = raw?.trim().orEmpty()
        return text.length == 64 && text.all { hexValue(it) >= 0 }
    }

    fun hex(bytes: ByteArray): String {
        val chars = CharArray(bytes.size * 2)
        val digits = "0123456789abcdef"
        bytes.forEachIndexed { i, b ->
            val v = b.toInt() and 0xff
            chars[i * 2] = digits[v ushr 4]
            chars[i * 2 + 1] = digits[v and 0x0f]
        }
        return String(chars)
    }

    /** 解析 hex；奇数长度或非法字符返回 null。 */
    fun hexToBytes(hex: String): ByteArray? {
        if (hex.length % 2 != 0) return null
        val out = ByteArray(hex.length / 2)
        for (i in out.indices) {
            val hi = hexValue(hex[i * 2])
            val lo = hexValue(hex[i * 2 + 1])
            if (hi < 0 || lo < 0) return null
            out[i] = ((hi shl 4) or lo).toByte()
        }
        return out
    }

    /** 共享密钥固定为 64 位 hex（32 字节）；格式坏返回 null。 */
    fun secretKey(secretHex: String): ByteArray? {
        if (secretHex.length != 64) return null
        return hexToBytes(secretHex)
    }

    fun newSha256(): MessageDigest = MessageDigest.getInstance("SHA-256")

    /** 用共享密钥初始化 HMAC-SHA256；密钥格式坏返回 null。 */
    fun newHmac(secretHex: String): Mac? {
        val key = secretKey(secretHex) ?: return null
        return runCatching {
            Mac.getInstance("HmacSHA256").apply {
                init(SecretKeySpec(key, "HmacSHA256"))
            }
        }.getOrNull()
    }

    fun hmacHex(mac: Mac): String = hex(mac.doFinal())

    fun sha256Hex(data: ByteArray): String = hex(newSha256().digest(data))

    fun hmacSha256Hex(secretHex: String, data: ByteArray): String? {
        val mac = newHmac(secretHex) ?: return null
        mac.update(data)
        return hmacHex(mac)
    }

    /** 常量时间比较两个 hex 串（大小写不敏感）。 */
    fun constantTimeEqualsHex(expectedHex: String, givenHex: String): Boolean =
        MessageDigest.isEqual(
            expectedHex.lowercase().toByteArray(Charsets.US_ASCII),
            givenHex.trim().lowercase().toByteArray(Charsets.US_ASCII)
        )

    // ---------------- 内容类型 / 魔数 ----------------

    /** 按扩展名给 Content-Type；未知扩展名回落 octet-stream。 */
    fun contentTypeFor(fileName: String): String =
        when (fileName.substringAfterLast('.', "").lowercase()) {
            "mp3" -> "audio/mpeg"
            "flac" -> "audio/flac"
            "ogg" -> "audio/ogg"
            "m4a" -> "audio/mp4"
            "wav" -> "audio/wav"
            "aac" -> "audio/aac"
            "opus" -> "audio/opus"
            "jpg", "jpeg" -> "image/jpeg"
            "png" -> "image/png"
            "webp" -> "image/webp"
            else -> "application/octet-stream"
        }

    /** 封面魔数识别：jpg / png / webp；不认识返回 null。 */
    fun sniffImageExtension(head: ByteArray): String? {
        if (head.size >= 3 && head[0] == 0xFF.toByte() && head[1] == 0xD8.toByte() && head[2] == 0xFF.toByte()) {
            return "jpg"
        }
        if (head.size >= 8 && head[0] == 0x89.toByte() && head[1] == 'P'.code.toByte() &&
            head[2] == 'N'.code.toByte() && head[3] == 'G'.code.toByte() &&
            head[4] == 0x0D.toByte() && head[5] == 0x0A.toByte() &&
            head[6] == 0x1A.toByte() && head[7] == 0x0A.toByte()
        ) {
            return "png"
        }
        if (head.size >= 12 && head[0] == 'R'.code.toByte() && head[1] == 'I'.code.toByte() &&
            head[2] == 'F'.code.toByte() && head[3] == 'F'.code.toByte() &&
            head[8] == 'W'.code.toByte() && head[9] == 'E'.code.toByte() &&
            head[10] == 'B'.code.toByte() && head[11] == 'P'.code.toByte()
        ) {
            return "webp"
        }
        return null
    }

    /** 同一张图片的不同扩展名视为等价（jpg/jpeg）。 */
    fun imageExtensionsCompatible(declared: String, sniffed: String): Boolean {
        val a = if (declared == "jpeg") "jpg" else declared
        val b = if (sniffed == "jpeg") "jpg" else sniffed
        return a == b
    }

    // ---------------- 内部工具 ----------------

    /** 原始路径最多个字符数（远超正常请求，避免解析大串）。 */
    private const val MAX_RAW_PATH_CHARS = 64 * 1024

    private fun hexValue(c: Char): Int = when (c) {
        in '0'..'9' -> c - '0'
        in 'a'..'f' -> c - 'a' + 10
        in 'A'..'F' -> c - 'A' + 10
        else -> -1
    }

    private fun strictUtf8(bytes: ByteArray): String? = runCatching {
        Charsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
            .decode(ByteBuffer.wrap(bytes))
            .toString()
    }.getOrElse { e -> if (e is CharacterCodingException) null else throw e }
}
