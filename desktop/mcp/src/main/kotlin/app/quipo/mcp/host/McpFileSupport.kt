package app.quipo.mcp.host

import app.quipo.sync.Json
import java.io.File
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/**
 * 宿主组件的内部文件工具：原子写、容错读取。
 *
 * 不对外暴露；所有 MCP 私有文件都位于已校验的私有数据目录。
 */
internal object McpFileSupport {

    /** 确保父目录存在；父路径为空、不可创建或不是目录时返回 false。 */
    fun ensureParent(file: File): Boolean {
        val parent = file.absoluteFile.parentFile ?: return false
        return parent.isDirectory || parent.mkdirs() || parent.isDirectory
    }

    /**
     * 原子写文本（临时文件 + move）。Windows 文件系统不支持原子替换时退化为普通 move，
     * 再失败时退化为直接覆盖。失败返回 false，不抛异常。
     */
    fun atomicWriteText(file: File, text: String): Boolean {
        if (!ensureParent(file)) return false
        val target = file.absoluteFile
        val temp = File(target.parentFile, target.name + ".tmp")
        return try {
            temp.writeText(text, StandardCharsets.UTF_8)
            try {
                Files.move(
                    temp.toPath(),
                    target.toPath(),
                    StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING
                )
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(temp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
            } catch (_: IOException) {
                Files.move(temp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
            true
        } catch (_: Exception) {
            try {
                target.writeText(text, StandardCharsets.UTF_8)
                true
            } catch (_: Exception) {
                false
            }
        } finally {
            temp.delete()
        }
    }

    /** 读取 UTF-8 文本；文件不存在或读取失败返回 null。 */
    fun readTextOrNull(file: File): String? = try {
        if (file.isFile) file.readText(StandardCharsets.UTF_8) else null
    } catch (_: Exception) {
        null
    }

    /** 读取 JSON 对象；不存在、损坏或根不是对象时返回 null。 */
    fun readJsonObjectOrNull(file: File): Map<String, Any?>? {
        val text = readTextOrNull(file) ?: return null
        return try {
            Json.parse(text) as? Map<String, Any?>
        } catch (_: Exception) {
            null
        }
    }
}
