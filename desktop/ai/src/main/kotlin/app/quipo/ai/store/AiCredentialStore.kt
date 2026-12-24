package app.quipo.ai.store

import com.sun.jna.platform.win32.Crypt32Util
import java.io.File
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.attribute.AclEntry
import java.nio.file.attribute.AclEntryPermission
import java.nio.file.attribute.AclEntryType
import java.nio.file.attribute.AclFileAttributeView
import java.util.concurrent.ConcurrentHashMap

/** 按服务商 id 存取 API Key；[load] 无 Key/损坏时返回 null。 */
interface AiCredentialStore {
    fun load(providerId: String): String?
    fun save(providerId: String, key: String)
    fun clear(providerId: String)
    fun has(providerId: String): Boolean
}

/** 测试/内存实现。 */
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
 * Windows DPAPI 凭据存储。
 *
 * 每个服务商一个文件 `<dir>/<providerId>.bin`，内容为 `CryptProtectData` 加密后的
 * UTF-8 Key；写入走同目录临时文件 + 原子替换，并尽力把 ACL 收紧到当前用户。
 * 空文件、解密失败或非 Windows 环境一律视为「没有 Key」，绝不记录 Key 或异常正文。
 */
class DpapiCredentialStore(private val dir: File) : AiCredentialStore {

    override fun load(providerId: String): String? {
        val file = fileFor(providerId) ?: return null
        val encrypted = try {
            if (!file.isFile) return null
            file.readBytes()
        } catch (_: Exception) {
            return null
        }
        if (encrypted.isEmpty()) return null
        return try {
            String(Crypt32Util.cryptUnprotectData(encrypted), StandardCharsets.UTF_8)
                .takeIf { it.isNotBlank() }
        } catch (_: Throwable) {
            null
        }
    }

    override fun save(providerId: String, key: String) {
        require(key.isNotBlank()) { "API Key 不能为空" }
        val file = fileFor(providerId) ?: throw IllegalArgumentException("无效的服务商 id")
        val encrypted = try {
            Crypt32Util.cryptProtectData(key.toByteArray(StandardCharsets.UTF_8))
        } catch (e: Throwable) {
            throw IllegalStateException("无法使用 Windows DPAPI 保存 API Key", e)
        }
        ensureDirectory(dir)
        atomicWriteBytes(file, encrypted)
        tightenAcl(file)
    }

    override fun clear(providerId: String) {
        fileFor(providerId)?.let { file ->
            runCatching { Files.deleteIfExists(file.toPath()) }
        }
    }

    override fun has(providerId: String): Boolean = load(providerId) != null

    private fun fileFor(providerId: String): File? {
        val safe = safeFileComponent(providerId) ?: return null
        return File(dir, "$safe.bin")
    }

    private fun tightenAcl(file: File) {
        try {
            val view = Files.getFileAttributeView(file.toPath(), AclFileAttributeView::class.java) ?: return
            val owner = view.owner ?: return
            val entry = AclEntry.newBuilder()
                .setType(AclEntryType.ALLOW)
                .setPrincipal(owner)
                // 必须是完整的 owner 权限（含 SYNCHRONIZE/READ_ACL），否则后续读取会被拒绝。
                .setPermissions(AclEntryPermission.entries.toSet())
                .build()
            view.acl = listOf(entry)
        } catch (_: Exception) {
            // ACL 是纵深防御；失败不阻断 Key 保存。
        }
    }
}
