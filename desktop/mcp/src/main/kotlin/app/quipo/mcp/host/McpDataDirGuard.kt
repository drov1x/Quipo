package app.quipo.mcp.host

import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.nio.file.attribute.AclEntryPermission
import java.nio.file.attribute.AclEntryType
import java.nio.file.attribute.AclFileAttributeView
import java.util.Locale

/** 数据目录校验结果。[path] 永远是规范化后的绝对路径（即使不通过）。 */
data class DataDirValidation(
    val ok: Boolean,
    val reason: String? = null,
    val path: String
)

/**
 * 启用 MCP 前的数据目录校验：只允许当前用户私有的本地固定盘目录。
 *
 * 检查顺序：
 * 1. 规范化绝对路径，拒绝 UNC/网络路径（`\\server\share`、`//server/share`）；
 * 2. 拒绝路径段命中已知云同步/漫游目录（OneDrive、Dropbox、Google Drive、iCloud、
 *    坚果云、百度网盘、微云、Box、pCloud、MEGA、Creative Cloud 等）；`sync`/`roaming`
 *    只在用户主目录下才视为可疑，降低误伤；
 * 3. 目录不存在则创建；无法创建或不是目录 → 拒绝；
 * 4. Windows ACL：所有者必须是当前用户；任何非 owner、非 SYSTEM/Administrators 的主体
 *    对目录本身有写/删除权限 → 拒绝。不递归检查子项。
 *
 * 已知限制：Java 无法可靠区分固定盘/可移动盘/映射网络盘，也无法在非 Windows/
 * 无 ACL 文件系统上校验私有性；这些情况回退为路径规则。设计稿允许后续用 Windows API 加强。
 */
object McpDataDirGuard {

    private val CLOUD_SEGMENTS: Set<String> = setOf(
        "onedrive", "dropbox", "google drive", "googledrive", "icloud",
        "nutstore", "坚果云", "baidunetdisk", "百度网盘", "weiyun", "微云",
        "box", "pcloud", "mega", "creative cloud"
    )

    private val WRITE_PERMISSIONS: Set<AclEntryPermission> = setOf(
        AclEntryPermission.WRITE_DATA,
        AclEntryPermission.APPEND_DATA,
        AclEntryPermission.WRITE_NAMED_ATTRS,
        AclEntryPermission.WRITE_ATTRIBUTES,
        AclEntryPermission.WRITE_ACL,
        AclEntryPermission.WRITE_OWNER,
        AclEntryPermission.DELETE,
        AclEntryPermission.DELETE_CHILD
    )

    fun validate(dataDir: File): DataDirValidation {
        val path = dataDir.toPath().toAbsolutePath().normalize()
        val display = path.toString()

        if (isNetworkPath(dataDir.path) || isNetworkPath(display) || isNetworkPath(path.root?.toString().orEmpty())) {
            return DataDirValidation(false, "数据目录不能是 UNC/网络路径：$display", display)
        }

        val segments = path.map { it.toString().lowercase(Locale.ROOT) }
        CLOUD_SEGMENTS.firstOrNull { it in segments }?.let { segment ->
            return DataDirValidation(false, "数据目录位于云同步/漫游目录（$segment），MCP 拒绝启用：$display", display)
        }
        val home = userHome()
        if (home != null && path.startsWith(home)) {
            segments.firstOrNull { it == "sync" || it == "roaming" }?.let { segment ->
                return DataDirValidation(
                    false,
                    "数据目录位于用户漫游/同步目录（$segment），MCP 拒绝启用：$display",
                    display
                )
            }
        }

        try {
            if (!Files.exists(path)) Files.createDirectories(path)
        } catch (e: Exception) {
            return DataDirValidation(false, "无法创建数据目录（${e.javaClass.simpleName}）：$display", display)
        }
        if (!Files.isDirectory(path)) {
            return DataDirValidation(false, "数据目录不是目录：$display", display)
        }
        if (!Files.isWritable(path)) {
            return DataDirValidation(false, "当前用户对数据目录没有写权限：$display", display)
        }

        val aclView = try {
            Files.getFileAttributeView(path, AclFileAttributeView::class.java)
        } catch (_: Exception) {
            null
        } ?: return DataDirValidation(true, null, display) // 非 Windows/无 ACL：只做路径规则

        val userName = System.getProperty("user.name").orEmpty()
        val owner = try {
            aclView.owner
        } catch (_: Exception) {
            null
        }
        if (owner == null) {
            return DataDirValidation(false, "无法读取数据目录所有者：$display", display)
        }
        if (userName.isNotBlank() && !isCurrentUser(owner.name, userName)) {
            return DataDirValidation(false, "数据目录所有者不是当前用户（${owner.name}）：$display", display)
        }

        val acl = try {
            aclView.acl
        } catch (_: Exception) {
            return DataDirValidation(false, "无法读取数据目录 ACL：$display", display)
        }
        for (entry in acl) {
            if (entry.type() != AclEntryType.ALLOW) continue
            if (entry.permissions().none { it in WRITE_PERMISSIONS }) continue
            val principal = entry.principal().name
            if (isCurrentUser(principal, userName)) continue
            if (isPrivilegedPrincipal(principal)) continue
            return DataDirValidation(
                false,
                "数据目录对其他主体开放写/删除权限（$principal）：$display",
                display
            )
        }

        return DataDirValidation(true, null, display)
    }

    private fun isNetworkPath(value: String): Boolean =
        value.startsWith("\\\\") || value.startsWith("//")

    private fun userHome(): Path? = try {
        System.getProperty("user.home")?.takeIf { it.isNotBlank() }
            ?.let { Paths.get(it).toAbsolutePath().normalize() }
    } catch (_: Exception) {
        null
    }

    private fun localName(principal: String): String =
        principal.substringAfterLast('\\').substringAfterLast('/')

    private fun isCurrentUser(principal: String, userName: String): Boolean {
        if (userName.isBlank()) return false
        val local = localName(principal)
        return local.equals(userName, ignoreCase = true) ||
            local.substringBefore('@').equals(userName, ignoreCase = true)
    }

    private fun isPrivilegedPrincipal(principal: String): Boolean {
        val local = localName(principal).lowercase(Locale.ROOT)
        return local == "system" ||
            local == "administrators" ||
            local == "owner rights" ||
            local == "creator owner" ||
            local.startsWith("administrat")
    }
}
