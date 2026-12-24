package app.quipo.sync.lan

import java.security.GeneralSecurityException
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Locale
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * 局域网协议用到的密码学/校验小工具，全部是 JDK 标准库实现。
 *
 * 关键约定（toPC §1、§10.2）：
 * - 共享密钥是 32 字节随机数的 64 位小写 hex；
 * - HMAC-SHA256 的 key 是这 32 字节原始数据，不是 64 位 hex 的 ASCII；
 * - 签名是 64 位小写 hex；验签接受大小写，用常量时间比较；
 * - 配对码是 6 位数字（100000–999999），用 [SecureRandom] 生成。
 */
internal object LanCrypto {

    private val secureRandom: SecureRandom by lazy { SecureRandom() }
    private val HEX = "0123456789abcdef".toCharArray()

    fun bytesToHex(bytes: ByteArray): String {
        val out = CharArray(bytes.size * 2)
        for (i in bytes.indices) {
            val v = bytes[i].toInt() and 0xFF
            out[i * 2] = HEX[v ushr 4]
            out[i * 2 + 1] = HEX[v and 0x0F]
        }
        return String(out)
    }

    /** 解析偶数长度 hex；含非法字符或奇数长度返回 null。 */
    fun hexToBytes(hex: String): ByteArray? {
        if (hex.isEmpty() || hex.length % 2 != 0) return null
        val out = ByteArray(hex.length / 2)
        for (i in out.indices) {
            val hi = hexDigit(hex[i * 2]) ?: return null
            val lo = hexDigit(hex[i * 2 + 1]) ?: return null
            out[i] = ((hi shl 4) or lo).toByte()
        }
        return out
    }

    fun randomBytes(size: Int): ByteArray = ByteArray(size).also { secureRandom.nextBytes(it) }

    /** 32 字节随机 secret → 64 位小写 hex。 */
    fun randomSecretHex(): String = bytesToHex(randomBytes(32))

    /** 6 位配对码（100000–999999）。 */
    fun randomPairCode(): String = (secureRandom.nextInt(900_000) + 100_000).toString()

    /**
     * HMAC-SHA256(secretBytes, body) → 64 位小写 hex。
     * secret 不是 64 位合法 hex（32 字节）时返回 null。
     */
    fun hmacSha256Hex(secretHex: String, body: ByteArray): String? {
        val key = hexToBytes(secretHex) ?: return null
        if (key.size != 32) return null
        return try {
            val mac = Mac.getInstance("HmacSHA256")
            mac.init(SecretKeySpec(key, "HmacSHA256"))
            bytesToHex(mac.doFinal(body))
        } catch (_: GeneralSecurityException) {
            null
        } catch (_: IllegalArgumentException) {
            null
        }
    }

    /**
     * 常量时间校验 HMAC-SHA256(secret, body)。
     * 签名头大小写 hex 都接受；格式非法、secret 损坏或签名不匹配都返回 false。
     */
    fun verifyHmac(secretHex: String, body: ByteArray, signature: String?): Boolean {
        val given = signature?.trim()?.lowercase(Locale.ROOT) ?: return false
        if (!isHmacHex(given)) return false
        val expected = hmacSha256Hex(secretHex, body) ?: return false
        return MessageDigest.isEqual(
            expected.toByteArray(Charsets.US_ASCII),
            given.toByteArray(Charsets.US_ASCII)
        )
    }

    /** X-Signature 必须是 64 位 hex（大小写均可）。 */
    fun isHmacHex(signature: String?): Boolean {
        if (signature == null || signature.length != 64) return false
        return signature.all { isHexChar(it) }
    }

    /** 设备号：1–64 位 `[A-Za-z0-9_-]`（toPC §10.2）。 */
    fun isValidDeviceId(id: String?): Boolean {
        if (id == null || id.length !in 1..64) return false
        return id.all { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it == '-' || it == '_' }
    }

    /** 共享密钥：32 字节随机数的 64 位 hex。 */
    fun isValidSecretHex(hex: String?): Boolean {
        if (hex == null || hex.length != 64) return false
        return hex.all { isHexChar(it) }
    }

    /** 配对码比较用常量时间比较，避免按字符提前返回泄露前缀。 */
    fun constantTimeEquals(a: String, b: String): Boolean =
        MessageDigest.isEqual(a.toByteArray(Charsets.UTF_8), b.toByteArray(Charsets.UTF_8))

    private fun isHexChar(c: Char): Boolean =
        c in '0'..'9' || c in 'a'..'f' || c in 'A'..'F'

    private fun hexDigit(c: Char): Int? = when (c) {
        in '0'..'9' -> c - '0'
        in 'a'..'f' -> c - 'a' + 10
        in 'A'..'F' -> c - 'A' + 10
        else -> null
    }
}
