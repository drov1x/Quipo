package app.quipo.ai.store

import java.io.File
import java.nio.charset.StandardCharsets
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.UUID

internal fun ensureDirectory(dir: File): File {
    if (!dir.isDirectory && !dir.mkdirs() && !dir.isDirectory) {
        throw java.io.IOException("无法创建目录：${dir.name}")
    }
    return dir
}

/** 确保 [file] 的父目录存在；失败返回 false（调用方按写入失败处理）。 */
internal fun ensureParent(file: File): Boolean = try {
    ensureDirectory(file.absoluteFile.parentFile)
    true
} catch (_: Exception) {
    false
}

internal fun atomicWriteBytes(target: File, bytes: ByteArray) {
    ensureDirectory(target.parentFile)
    val temp = File(target.parentFile, ".${target.name}.tmp-${UUID.randomUUID()}")
    try {
        temp.writeBytes(bytes)
        moveReplace(temp.toPath(), target.toPath())
    } finally {
        if (temp.exists()) temp.delete()
    }
}

internal fun atomicWriteText(target: File, text: String) {
    atomicWriteBytes(target, text.toByteArray(StandardCharsets.UTF_8))
}

private fun moveReplace(from: java.nio.file.Path, to: java.nio.file.Path) {
    try {
        Files.move(from, to, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
    } catch (_: AtomicMoveNotSupportedException) {
        Files.move(from, to, StandardCopyOption.REPLACE_EXISTING)
    }
}

internal fun readTextOrNull(file: File): String? = try {
    if (file.isFile) file.readText(StandardCharsets.UTF_8) else null
} catch (_: Exception) {
    null
}

/** 文件名只允许字母、数字、点、下划线与连字符，避免路径穿越。 */
internal fun safeFileComponent(raw: String): String? {
    if (raw.isBlank() || raw.length > 128) return null
    if (!raw.all { it.isLetterOrDigit() || it == '.' || it == '_' || it == '-' }) return null
    if (raw == "." || raw == "..") return null
    return raw
}
