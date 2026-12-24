package app.quipo.ai.security

import app.quipo.sync.Json
import java.io.File
import java.io.RandomAccessFile
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.StandardOpenOption
import app.quipo.ai.store.ensureParent
import app.quipo.ai.store.readTextOrNull

/**
 * 审计记录（一行一个 JSON 对象）。
 *
 * 字段约定：调用方负责不传入 token、密钥、完整正文、原始异常或绝对路径；
 * [argsSummary] 应是脱敏摘要。日志层会剥离换行/控制字符并截断长度。
 */
data class AiAuditEntry(
    val ts: Long,
    val requestId: String? = null,
    val client: String? = null,
    val tool: String? = null,
    val mode: String? = null,
    val phase: String? = null,
    val status: String? = null,
    val durationMs: Long? = null,
    val errorCode: String? = null,
    val argsSummary: String? = null,
    val confirmed: Boolean = false
)

/**
 * `mcp-audit.jsonl` 的 JSONL 审计日志。
 *
 * - 追加写；超过 [maxFileBytes] 时轮转 `file -> file.1 -> ...`，最多保留 [maxBackups] 个备份，
 *   总容量约为 `maxFileBytes * (maxBackups + 1)`（单行超过上限时以整行为准）。
 * - 字符串字段清洗：CR/LF、U+2028/U+2029 与控制字符替换为空格，并按字段截断
 *   （argsSummary ≤ 300，其余 ≤ 128/64/32 等）。
 * - [recent] 只从文件尾部读取（有界），坏行跳过；返回按时间升序（旧 → 新）。
 * - 所有方法不抛异常；[record] 失败返回 false。
 * - [nowProvider] 只在条目的 `ts <= 0` 时用于补时间。
 */
class AiAuditLog(
    private val file: File,
    private val maxFileBytes: Long = 2L * 1024 * 1024,
    private val maxBackups: Int = 4,
    private val nowProvider: () -> Long = { System.currentTimeMillis() }
) {

    companion object {
        const val FILE_NAME: String = "mcp-audit.jsonl"
        const val MAX_ARGS_SUMMARY_LENGTH: Int = 300
        private const val MAX_REQUEST_ID_LENGTH = 128
        private const val MAX_CLIENT_LENGTH = 128
        private const val MAX_TOOL_LENGTH = 128
        private const val MAX_MODE_LENGTH = 32
        private const val MAX_PHASE_LENGTH = 16
        private const val MAX_STATUS_LENGTH = 32
        private const val MAX_ERROR_CODE_LENGTH = 64
        private const val INITIAL_TAIL_BYTES = 64L * 1024
        private const val MAX_TAIL_BYTES = 8L * 1024 * 1024
    }

    @Synchronized
    fun record(entry: AiAuditEntry): Boolean {
        return try {
            val map = linkedMapOf<String, Any?>(
                "ts" to if (entry.ts > 0) entry.ts else nowProvider(),
                "requestId" to sanitize(entry.requestId, MAX_REQUEST_ID_LENGTH),
                "client" to sanitize(entry.client, MAX_CLIENT_LENGTH),
                "tool" to sanitize(entry.tool, MAX_TOOL_LENGTH),
                "mode" to sanitize(entry.mode, MAX_MODE_LENGTH),
                "phase" to sanitize(entry.phase, MAX_PHASE_LENGTH),
                "status" to sanitize(entry.status, MAX_STATUS_LENGTH),
                "durationMs" to entry.durationMs,
                "errorCode" to sanitize(entry.errorCode, MAX_ERROR_CODE_LENGTH),
                "argsSummary" to sanitize(entry.argsSummary, MAX_ARGS_SUMMARY_LENGTH),
                "confirmed" to entry.confirmed
            )
            val bytes = (Json.write(map) + "\n").toByteArray(StandardCharsets.UTF_8)
            if (!ensureParent(file)) return false
            if (maxFileBytes > 0 && file.length() > 0 && file.length() + bytes.size > maxFileBytes) {
                rotate()
            }
            Files.write(
                file.toPath(),
                bytes,
                StandardOpenOption.CREATE,
                StandardOpenOption.WRITE,
                StandardOpenOption.APPEND
            )
            true
        } catch (_: Exception) {
            false
        }
    }

    /** 最近 [limit] 条（时间升序）；坏行跳过，不加载无限大文件。 */
    @Synchronized
    fun recent(limit: Int = 20): List<AiAuditEntry> {
        if (limit <= 0) return emptyList()
        val collected = ArrayList<AiAuditEntry>(limit)
        for (auditFile in auditFiles()) {
            if (collected.size >= limit) break
            for (line in tailLines(auditFile, limit - collected.size)) {
                val parsed = parseEntry(line) ?: continue
                collected.add(parsed)
                if (collected.size >= limit) break
            }
        }
        return collected.asReversed()
    }

    /** 删除当前及全部备份；全部删除成功返回 true。 */
    @Synchronized
    fun clear(): Boolean {
        var ok = true
        for (auditFile in auditFiles()) {
            try {
                Files.deleteIfExists(auditFile.toPath())
            } catch (_: Exception) {
                ok = false
            }
        }
        return ok
    }

    /** 当前文件与备份中可解析的条目总数。 */
    @Synchronized
    fun count(): Int = auditFiles().sumOf { auditFile ->
        (readTextOrNull(auditFile) ?: "")
            .lineSequence()
            .count { it.isNotBlank() && parseEntry(it) != null }
    }

    fun fileSize(): Long = try {
        if (file.isFile) file.length() else 0L
    } catch (_: Exception) {
        0L
    }

    private fun auditFiles(): List<File> {
        val list = ArrayList<File>(maxBackups.coerceAtLeast(0) + 1)
        list.add(file)
        for (i in 1..maxBackups.coerceAtLeast(0)) list.add(backup(i))
        return list
    }

    private fun backup(index: Int): File = File(file.absoluteFile.parentFile, file.name + ".$index")

    private fun rotate() {
        val backups = maxBackups.coerceAtLeast(0)
        if (backups == 0) {
            try {
                Files.deleteIfExists(file.toPath())
            } catch (_: Exception) {
            }
            return
        }
        try {
            Files.deleteIfExists(backup(backups).toPath())
        } catch (_: Exception) {
        }
        for (i in backups - 1 downTo 1) {
            val source = backup(i)
            if (!source.isFile) continue
            try {
                Files.move(
                    source.toPath(),
                    backup(i + 1).toPath(),
                    java.nio.file.StandardCopyOption.REPLACE_EXISTING
                )
            } catch (_: Exception) {
            }
        }
        try {
            Files.move(
                file.toPath(),
                backup(1).toPath(),
                java.nio.file.StandardCopyOption.REPLACE_EXISTING
            )
        } catch (_: Exception) {
        }
    }

    /**
     * 从文件尾部按块读取，返回非空行（新 → 旧）。最多读 [MAX_TAIL_BYTES]，
     * 不足以凑够 [wanted] 行时才会扩大读取块。
     */
    private fun tailLines(auditFile: File, wanted: Int): List<String> {
        if (wanted <= 0 || !auditFile.isFile) return emptyList()
        val length = auditFile.length()
        if (length <= 0L) return emptyList()
        val cap = minOf(length, maxOf(INITIAL_TAIL_BYTES, minOf(maxFileBytes, MAX_TAIL_BYTES)))
        var chunk = minOf(INITIAL_TAIL_BYTES, cap)
        while (true) {
            val from = length - chunk
            val text = try {
                RandomAccessFile(auditFile, "r").use { raf ->
                    raf.seek(from)
                    val buffer = ByteArray(chunk.toInt())
                    raf.readFully(buffer)
                    String(buffer, StandardCharsets.UTF_8)
                }
            } catch (_: Exception) {
                return emptyList()
            }
            var lines = text.split('\n').filter { it.isNotBlank() }
            if (from > 0L && lines.isNotEmpty() && !precededByNewline(auditFile, from)) {
                lines = lines.drop(1) // 第一段可能是半行
            }
            if (lines.size >= wanted || chunk >= cap) return lines.asReversed()
            chunk = minOf(chunk * 2, cap)
        }
    }

    private fun precededByNewline(auditFile: File, position: Long): Boolean = try {
        RandomAccessFile(auditFile, "r").use { raf ->
            raf.seek(position - 1)
            raf.read() == '\n'.code
        }
    } catch (_: Exception) {
        false
    }

    private fun parseEntry(line: String): AiAuditEntry? {
        val obj = try {
            Json.parse(line) as? Map<String, Any?>
        } catch (_: Exception) {
            null
        } ?: return null
        val ts = (obj["ts"] as? Number)?.toLong() ?: return null
        return AiAuditEntry(
            ts = ts,
            requestId = obj["requestId"] as? String,
            client = obj["client"] as? String,
            tool = obj["tool"] as? String,
            mode = obj["mode"] as? String,
            phase = obj["phase"] as? String,
            status = obj["status"] as? String,
            durationMs = (obj["durationMs"] as? Number)?.toLong(),
            errorCode = obj["errorCode"] as? String,
            argsSummary = obj["argsSummary"] as? String,
            confirmed = obj["confirmed"] as? Boolean ?: false
        )
    }

    private fun sanitize(value: String?, maxLength: Int): String? {
        if (value == null) return null
        val out = StringBuilder(minOf(value.length, maxLength))
        for (ch in value) {
            if (out.length >= maxLength) break
            out.append(
                when {
                    ch == '\r' || ch == '\n' || ch == '\u2028' || ch == '\u2029' -> ' '
                    ch.isISOControl() -> ' '
                    else -> ch
                }
            )
        }
        return out.toString()
    }
}
