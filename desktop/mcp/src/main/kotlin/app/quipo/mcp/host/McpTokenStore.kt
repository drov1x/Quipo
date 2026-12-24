package app.quipo.mcp.host

import java.io.File
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.attribute.AclEntry
import java.nio.file.attribute.AclEntryPermission
import java.nio.file.attribute.AclEntryType
import java.nio.file.attribute.AclFileAttributeView
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.EnumSet

/**
 * `<dataDir>/mcp-token` 的读写：32 随机字节的 Base64URL（无 padding，43 字符）。
 *
 * 安全约定：token 不写日志/错误/审计，也不出现在工具返回值中；文件位于已校验的私有目录。
 * 文件内容按 UTF-8 文本读取并 trim；空文件或格式不符视为损坏并重新生成。
 *
 * Windows 上会 best-effort 把文件 ACL 收紧为仅当前所有者，失败忽略（目录 ACL 才是安全边界）。
 */
class McpTokenStore(private val file: File) {

    companion object {
        const val TOKEN_LENGTH: Int = 43
        private const val TOKEN_BYTES: Int = 32
        private val ALPHABET: Set<Char> =
            (('A'..'Z') + ('a'..'z') + ('0'..'9') + listOf('-', '_')).toSet()
        private val SECURE_RANDOM = SecureRandom()
        private val LOCK = Any()

        fun constantTimeEquals(a: String?, b: String?): Boolean {
            if (a == null || b == null) return a == null && b == null
            return MessageDigest.isEqual(
                a.toByteArray(StandardCharsets.UTF_8),
                b.toByteArray(StandardCharsets.UTF_8)
            )
        }

        /** 默认掩码：保留首尾 4 字符；过短的 token 完全不显示。 */
        fun mask(token: String): String = when {
            token.isEmpty() -> ""
            token.length <= 12 -> "••••"
            else -> token.take(4) + "…" + token.takeLast(4)
        }
    }

    fun loadOrCreate(): String = synchronized(LOCK) {
        readOrNull() ?: reset()
    }

    fun reset(): String = synchronized(LOCK) {
        val token = generate()
        if (!McpFileSupport.atomicWriteText(file, token)) {
            throw IOException("无法写入 MCP token 文件")
        }
        tryRestrictAcl(file)
        token
    }

    fun exists(): Boolean = file.isFile

    /** 读取已有 token；不存在、空白或格式不符返回 null。 */
    fun readOrNull(): String? {
        val text = McpFileSupport.readTextOrNull(file)?.trim() ?: return null
        return text.takeIf(::isValidToken)
    }

    /** 纯生成，不落盘（测试/上层需要时使用）。 */
    fun generate(): String {
        val bytes = ByteArray(TOKEN_BYTES)
        SECURE_RANDOM.nextBytes(bytes)
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
    }

    private fun isValidToken(token: String): Boolean =
        token.length == TOKEN_LENGTH && token.all { it in ALPHABET }

    private fun tryRestrictAcl(target: File) {
        val os = System.getProperty("os.name").orEmpty().lowercase()
        if (!os.contains("win")) return
        try {
            val view = Files.getFileAttributeView(target.toPath(), AclFileAttributeView::class.java)
                ?: return
            val owner = view.owner ?: return
            val entry = AclEntry.newBuilder()
                .setType(AclEntryType.ALLOW)
                .setPrincipal(owner)
                .setPermissions(EnumSet.allOf(AclEntryPermission::class.java))
                .build()
            view.acl = listOf(entry)
        } catch (_: Exception) {
            // best effort：目录 ACL 已限制访问，ACL 收紧失败不影响功能。
        }
    }
}
