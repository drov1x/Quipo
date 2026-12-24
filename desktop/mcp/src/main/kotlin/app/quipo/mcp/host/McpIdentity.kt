package app.quipo.mcp.host

import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * 桥与宿主之间的端点身份校验（设计稿 §4.5）。
 *
 * 约定：`instanceNonce` 与响应都是 32 字节随机数的 Base64URL（无 padding，43 字符）。
 * 挑战值：
 *
 * ```
 * HMAC-SHA256(key = token 的 UTF-8 字节, message = (nonce + instanceNonce) 的 UTF-8 字节)
 * 结果为 Base64URL（无 padding）
 * ```
 *
 * `nonce` 由桥每次连接随机生成，`instanceNonce` 来自端点文件；两者直接拼接，无分隔符。
 * 桥与宿主必须使用完全相同的约定。
 */
object McpIdentity {

    const val NONCE_MIN_LENGTH: Int = 16
    const val NONCE_MAX_LENGTH: Int = 128

    private const val NONCE_BYTES = 32
    private const val HMAC_ALGORITHM = "HmacSHA256"
    private val SECURE_RANDOM = SecureRandom()
    private val URL_ENCODER: Base64.Encoder = Base64.getUrlEncoder().withoutPadding()
    private val URL_DECODER: Base64.Decoder = Base64.getUrlDecoder()
    private val NONCE_ALPHABET: Set<Char> =
        (('A'..'Z') + ('a'..'z') + ('0'..'9') + listOf('-', '_')).toSet()

    /** 32 随机字节的 Base64URL（无 padding）。 */
    fun newInstanceNonce(): String {
        val bytes = ByteArray(NONCE_BYTES)
        SECURE_RANDOM.nextBytes(bytes)
        return URL_ENCODER.encodeToString(bytes)
    }

    /** 长度 16..128 且只含 URL-safe 字符 `[A-Za-z0-9_-]`。 */
    fun validNonce(nonce: String): Boolean =
        nonce.length in NONCE_MIN_LENGTH..NONCE_MAX_LENGTH && nonce.all { it in NONCE_ALPHABET }

    fun challenge(nonce: String, instanceNonce: String, token: String): String {
        val mac = Mac.getInstance(HMAC_ALGORITHM)
        mac.init(SecretKeySpec(token.toByteArray(Charsets.UTF_8), HMAC_ALGORITHM))
        val digest = mac.doFinal((nonce + instanceNonce).toByteArray(Charsets.UTF_8))
        return URL_ENCODER.encodeToString(digest)
    }

    /** 常量时间比较；[hmac] 非法 Base64URL 时返回 false。 */
    fun verify(nonce: String, instanceNonce: String, token: String, hmac: String): Boolean {
        val provided = try {
            URL_DECODER.decode(hmac)
        } catch (_: IllegalArgumentException) {
            return false
        }
        val mac = Mac.getInstance(HMAC_ALGORITHM)
        mac.init(SecretKeySpec(token.toByteArray(Charsets.UTF_8), HMAC_ALGORITHM))
        val expected = mac.doFinal((nonce + instanceNonce).toByteArray(Charsets.UTF_8))
        return MessageDigest.isEqual(expected, provided)
    }
}
