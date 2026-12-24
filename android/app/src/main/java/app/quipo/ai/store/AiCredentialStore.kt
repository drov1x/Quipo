package app.quipo.ai.store

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.io.File
import java.nio.charset.StandardCharsets
import java.security.KeyStore
import java.util.concurrent.ConcurrentHashMap
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * 按服务商 id 存取 API Key。
 *
 * 约定：Key 只在内存里以字符串形式短暂存在，落盘必须是密文；[load] 在无 Key、
 * 文件损坏或解密失败时返回 null，**绝不抛异常**，也绝不记录 Key 或异常正文。
 */
interface AiCredentialStore {
    fun load(providerId: String): String?
    fun save(providerId: String, key: String)
    fun clear(providerId: String)
    fun has(providerId: String): Boolean
}

/** 测试或无 Keystore 环境（如纯 JVM）用的内存实现。 */
class InMemoryCredentialStore : AiCredentialStore {
    private val values = ConcurrentHashMap<String, String>()

    override fun load(providerId: String): String? = values[providerId]

    override fun save(providerId: String, key: String) {
        values[providerId] = key
    }

    override fun clear(providerId: String) {
        values.remove(providerId)
    }

    override fun has(providerId: String): Boolean = values.containsKey(providerId)
}

/**
 * 对称加解密抽象：`encrypt` 失败可抛异常；`decrypt` 失败必须返回 null。
 *
 * 生产实现是 [AndroidKeystoreCipher]；单元测试用 JVM 标准 `javax.crypto` 的 AES/GCM
 * 替身验证文件容器逻辑。
 */
interface AiSecretCipher {
    fun encrypt(plain: ByteArray): ByteArray
    fun decrypt(cipher: ByteArray): ByteArray?
}

/**
 * 纯 JVM 的文件凭据容器：每个服务商一个 `<dir>/<safeId>.bin`，内容是 [cipher] 产出的密文。
 *
 * - 文件名只允许安全字符（[safeFileComponent]），拒绝路径穿越；
 * - 写入走同目录临时文件 + 原子替换（[atomicWriteBytes]）；
 * - 读取时文件缺失、为空、损坏或解密失败一律视为「没有 Key」，不抛异常；
 * - 不记录 Key，也不记录异常正文。
 */
class AiCredentialFile(
    private val dir: File,
    private val cipher: AiSecretCipher
) : AiCredentialStore {

    @Synchronized
    override fun load(providerId: String): String? {
        val file = fileFor(providerId) ?: return null
        val encrypted = try {
            if (!file.isFile) return null
            file.readBytes()
        } catch (_: Exception) {
            return null
        }
        if (encrypted.isEmpty()) return null
        val plain = try {
            cipher.decrypt(encrypted)
        } catch (_: Exception) {
            null
        } ?: return null
        return try {
            String(plain, StandardCharsets.UTF_8).takeIf { it.isNotBlank() }
        } finally {
            plain.fill(0)
        }
    }

    @Synchronized
    override fun save(providerId: String, key: String) {
        require(key.isNotBlank()) { "API Key 不能为空" }
        val file = fileFor(providerId) ?: throw IllegalArgumentException("无效的服务商 id")
        val plain = key.toByteArray(StandardCharsets.UTF_8)
        val encrypted = try {
            cipher.encrypt(plain)
        } catch (e: Exception) {
            throw IllegalStateException("无法加密 API Key", e)
        } finally {
            plain.fill(0)
        }
        atomicWriteBytes(file, encrypted)
    }

    @Synchronized
    override fun clear(providerId: String) {
        fileFor(providerId)?.let { file ->
            runCatching { file.delete() }
        }
    }

    override fun has(providerId: String): Boolean = load(providerId) != null

    private fun fileFor(providerId: String): File? {
        val safe = safeFileComponent(providerId) ?: return null
        return File(dir, "$safe.bin")
    }
}

/**
 * Android Keystore 的 AES/GCM 实现。
 *
 * - provider：`AndroidKeyStore`，别名 [KEY_ALIAS]，AES 256 位，GCM/NoPadding；
 * - 首次使用时生成 Key（[KeyGenParameterSpec]），不做用户认证绑定；
 * - 输出格式：`[12 字节 IV][密文 + 16 字节 tag]`；
 * - 解密失败（错 Key、被篡改、别名不存在等）返回 null。
 *
 * 只在 Android 运行时可用，不参与 JVM 单元测试。
 */
class AndroidKeystoreCipher : AiSecretCipher {

    companion object {
        const val KEY_ALIAS: String = "quipo.ai.credential.v1"
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val IV_LENGTH = 12
        private const val TAG_LENGTH_BITS = 128
        private const val KEY_SIZE_BITS = 256
    }

    private val keyStore: KeyStore by lazy {
        KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
    }

    override fun encrypt(plain: ByteArray): ByteArray {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, secretKey())
        val iv = cipher.iv
        check(iv.size == IV_LENGTH) { "意外的 GCM IV 长度" }
        return iv + cipher.doFinal(plain)
    }

    override fun decrypt(cipherText: ByteArray): ByteArray? {
        if (cipherText.size <= IV_LENGTH) return null
        return try {
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(
                Cipher.DECRYPT_MODE,
                secretKey(),
                GCMParameterSpec(TAG_LENGTH_BITS, cipherText, 0, IV_LENGTH)
            )
            cipher.doFinal(cipherText, IV_LENGTH, cipherText.size - IV_LENGTH)
        } catch (_: Exception) {
            null
        }
    }

    private fun secretKey(): SecretKey = synchronized(this) {
        (keyStore.getKey(KEY_ALIAS, null) as? SecretKey) ?: generateSecretKey()
    }

    private fun generateSecretKey(): SecretKey {
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
        generator.init(
            KeyGenParameterSpec.Builder(
                KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(KEY_SIZE_BITS)
                .setUserAuthenticationRequired(false)
                .build()
        )
        return generator.generateKey()
    }
}

/** Android Keystore 凭据存储的便捷入口：文件容器 + [AndroidKeystoreCipher]。 */
class KeystoreCredentialStore(dir: File) :
    AiCredentialStore by AiCredentialFile(dir, AndroidKeystoreCipher())
