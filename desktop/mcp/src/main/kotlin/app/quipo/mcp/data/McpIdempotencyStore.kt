package app.quipo.mcp.data

import app.quipo.sync.Json
import java.io.File
import java.nio.charset.StandardCharsets
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest

/**
 * 创建类工具（`tasks_create` / `memos_create`）的幂等缓存。
 *
 * 键为 `(tool, clientRequestId)`；值只保存参数哈希、实体 id 和创建时刻，
 * **不保存任务/备忘正文**。同一键 + 相同参数哈希在 [ttlMillis] 内重试会返回原实体 id；
 * 不同参数哈希由工具层报 `CONFLICT`。
 *
 * - 可选持久化到 [file]（UTF-8 JSON，临时文件 + move 原子替换）；文件不存在、损坏或
 *   根不是对象时按空缓存处理，不抛异常。
 * - 条数上限 [maxEntries]、文件大小上限 [maxFileBytes]；超出时丢弃最旧条目。
 * - [clock] 可注入，测试用；生产默认系统时钟。
 * - 线程安全：所有公开方法 `@Synchronized`。
 *
 * 本类不做权限判断；宿主应在 token/权限变化时换用不同文件或调用 [clear]。
 */
class McpIdempotencyStore(
    private val file: File? = null,
    private val clock: () -> Long = { System.currentTimeMillis() },
    private val ttlMillis: Long = DEFAULT_TTL_MILLIS,
    private val maxEntries: Int = DEFAULT_MAX_ENTRIES,
    private val maxFileBytes: Long = DEFAULT_MAX_FILE_BYTES
) {
    init {
        require(ttlMillis > 0) { "ttlMillis must be positive" }
        require(maxEntries > 0) { "maxEntries must be positive" }
        require(maxFileBytes > 0) { "maxFileBytes must be positive" }
    }

    data class Entry(
        val tool: String,
        val clientRequestId: String,
        val argsHash: String,
        val entityId: String,
        val createdAt: Long
    )

    private val entries = LinkedHashMap<String, Entry>()
    private var loaded = false

    /** 读取未过期条目；过期条目会被移除。 */
    @Synchronized
    fun get(tool: String, clientRequestId: String): Entry? {
        ensureLoaded()
        val key = keyOf(tool, clientRequestId)
        val entry = entries[key] ?: return null
        if (isExpired(entry, clock())) {
            entries.remove(key)
            persist()
            return null
        }
        return entry
    }

    /** 记录一次成功创建；同键旧条目被覆盖。 */
    @Synchronized
    fun record(tool: String, clientRequestId: String, argsHash: String, entityId: String): Entry {
        ensureLoaded()
        val now = clock()
        pruneLocked(now)
        val entry = Entry(tool, clientRequestId, argsHash, entityId, now)
        entries[keyOf(tool, clientRequestId)] = entry
        trimToLimitsLocked()
        persist()
        return entry
    }

    @Synchronized
    fun remove(tool: String, clientRequestId: String): Boolean {
        ensureLoaded()
        val removed = entries.remove(keyOf(tool, clientRequestId)) != null
        if (removed) persist()
        return removed
    }

    @Synchronized
    fun clear() {
        entries.clear()
        loaded = true
        persist()
    }

    /** 当前未过期条目数（会先清理过期项）。 */
    @Synchronized
    fun size(): Int {
        ensureLoaded()
        pruneLocked(clock())
        return entries.size
    }

    /** 当前未过期条目的快照（按创建时间、tool、clientRequestId 排序）。 */
    @Synchronized
    fun entriesSnapshot(): List<Entry> {
        ensureLoaded()
        pruneLocked(clock())
        return sortedEntries()
    }

    // ------------------------------------------------------------------
    // 内部
    // ------------------------------------------------------------------

    private fun ensureLoaded() {
        if (loaded) return
        loaded = true
        val source = file ?: return
        if (!source.isFile) return
        // 超过上限两倍的文件视为损坏/被篡改，避免一次性读入巨大内容。
        if (source.length() > maxFileBytes * 2) return
        val text = try {
            source.readText(StandardCharsets.UTF_8)
        } catch (_: Exception) {
            return
        }
        val root = try {
            Json.parse(text) as? Map<*, *>
        } catch (_: Exception) {
            null
        } ?: return
        val rawEntries = root["entries"] as? List<*> ?: return
        rawEntries.forEach { raw ->
            val map = raw as? Map<*, *> ?: return@forEach
            val tool = map["tool"] as? String ?: return@forEach
            val clientRequestId = map["clientRequestId"] as? String ?: return@forEach
            val argsHash = map["argsHash"] as? String ?: return@forEach
            val entityId = map["entityId"] as? String ?: return@forEach
            val createdAt = (map["createdAt"] as? Number)?.toLong() ?: return@forEach
            if (tool.isEmpty() || clientRequestId.isEmpty() || argsHash.isEmpty() || entityId.isEmpty()) {
                return@forEach
            }
            if (clientRequestId.length > MAX_CLIENT_REQUEST_ID_LENGTH) return@forEach
            entries[keyOf(tool, clientRequestId)] =
                Entry(tool, clientRequestId, argsHash, entityId, createdAt)
        }
        pruneLocked(clock())
    }

    private fun isExpired(entry: Entry, now: Long): Boolean =
        now - entry.createdAt > ttlMillis

    private fun pruneLocked(now: Long) {
        entries.values.removeIf { isExpired(it, now) }
    }

    private fun trimToLimitsLocked() {
        while (entries.size > maxEntries) {
            removeOldestLocked()
        }
    }

    private fun removeOldestLocked() {
        val oldest = entries.values.minWithOrNull(
            compareBy<Entry>({ it.createdAt }, { it.tool }, { it.clientRequestId })
        ) ?: return
        entries.remove(keyOf(oldest.tool, oldest.clientRequestId))
    }

    private fun sortedEntries(): List<Entry> = entries.values.sortedWith(
        compareBy<Entry>({ it.createdAt }, { it.tool }, { it.clientRequestId })
    )

    /** 原子写：临时文件 + move；失败时保持内存状态，不抛异常。 */
    private fun persist() {
        val target = file?.absoluteFile ?: return
        trimToLimitsLocked()
        var text = serialize()
        while (text.toByteArray(StandardCharsets.UTF_8).size > maxFileBytes && entries.isNotEmpty()) {
            removeOldestLocked()
            text = serialize()
        }
        if (text.toByteArray(StandardCharsets.UTF_8).size > maxFileBytes) return
        val parent = target.parentFile
        if (parent != null && !parent.isDirectory && !parent.mkdirs() && !parent.isDirectory) return
        val temp = File(target.parentFile, target.name + ".tmp")
        try {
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
            }
        } catch (_: Exception) {
            // 持久化失败不影响本次调用的内存幂等；下次写入会再试。
        } finally {
            temp.delete()
        }
    }

    private fun serialize(): String {
        val payload = linkedMapOf<String, Any?>(
            "version" to FORMAT_VERSION,
            "entries" to sortedEntries().map { entry ->
                linkedMapOf<String, Any?>(
                    "tool" to entry.tool,
                    "clientRequestId" to entry.clientRequestId,
                    "argsHash" to entry.argsHash,
                    "entityId" to entry.entityId,
                    "createdAt" to entry.createdAt
                )
            }
        )
        return Json.write(payload)
    }

    companion object {
        const val FORMAT_VERSION: Long = 1L
        const val DEFAULT_TTL_MILLIS: Long = 24 * 60 * 60 * 1000L
        const val DEFAULT_MAX_ENTRIES: Int = 256
        const val DEFAULT_MAX_FILE_BYTES: Long = 256 * 1024
        const val MAX_CLIENT_REQUEST_ID_LENGTH: Int = 128

        /** 复合键；使用 NUL 分隔，避免 tool/id 拼接歧义。 */
        fun keyOf(tool: String, clientRequestId: String): String = "$tool\u0000$clientRequestId"
    }
}

/**
 * 参数指纹：对参数做规范化（对象键排序、整数值统一为 Long）后取 SHA-256。
 *
 * - 不包含调用方传入的 `clientRequestId` 本身（它已作为缓存键的一部分）。
 * - 相同语义的 JSON（如 `10` 与 `10L`）得到相同指纹。
 * - 输出 64 位小写十六进制；不含任何正文。
 */
fun canonicalArgumentsHash(arguments: Map<String, Any?>): String {
    val text = Json.write(normalizeForHash(arguments))
    val digest = MessageDigest.getInstance("SHA-256")
        .digest(text.toByteArray(StandardCharsets.UTF_8))
    return digest.joinToString("") { "%02x".format(it) }
}

private fun normalizeForHash(value: Any?): Any? = when (value) {
    null -> null
    is Map<*, *> -> {
        val result = LinkedHashMap<String, Any?>()
        value.entries
            .map { (key, item) -> key.toString() to item }
            .sortedBy { it.first }
            .forEach { (key, item) -> result[key] = normalizeForHash(item) }
        result
    }

    is Iterable<*> -> value.map { normalizeForHash(it) }
    is Double -> if (value.isFinite() && value % 1.0 == 0.0) value.toLong() else value
    is Float -> if (value.isFinite() && value % 1f == 0f) value.toLong() else value.toDouble()
    is Number -> value.toLong()
    else -> value
}
