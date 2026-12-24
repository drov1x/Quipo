package app.quipo.ai.store

import app.quipo.ai.model.AiEntityRef
import app.quipo.ai.model.AiEntry
import app.quipo.ai.model.AiImageRef
import app.quipo.ai.model.AiSession
import app.quipo.ai.model.AiSessionSummary
import app.quipo.ai.model.AiToolCall
import app.quipo.ai.provider.TokenUsage
import app.quipo.sync.Json
import java.io.File
import java.security.SecureRandom

/**
 * 会话与图片的本地持久化。
 *
 * 目录结构（[aiDir] 通常是 `<dataDir>/ai`）：
 * - `sessions/<id>.json`：一个会话一个文件；
 * - `images/<imageId>.<ext>`：用户图片副本。
 *
 * 所有文件名先校验，拒绝路径分隔符与 `..`；会话文件原子写入；读取时单个坏文件
 * 只影响它自己（跳过/当作不存在），不破坏其他会话。会话不同步、不上传。
 */
class AiSessionStore(private val aiDir: File) {

    companion object {
        private val SAFE_ID = Regex("[A-Za-z0-9_-]{1,128}")
        private val IMAGE_EXT = mapOf(
            "image/png" to "png",
            "image/jpeg" to "jpg",
            "image/webp" to "webp"
        )
        private val random = SecureRandom()
    }

    private val sessionsDir = File(aiDir, "sessions")
    private val imagesDir = File(aiDir, "images")

    @Synchronized
    fun save(session: AiSession) {
        require(SAFE_ID.matches(session.id)) { "无效的会话 id" }
        ensureDirectory(sessionsDir)
        atomicWriteText(File(sessionsDir, "${session.id}.json"), Json.write(sessionToJson(session)))
    }

    @Synchronized
    fun load(id: String): AiSession? {
        if (!SAFE_ID.matches(id)) return null
        val file = File(sessionsDir, "$id.json")
        val text = readTextOrNull(file) ?: return null
        return runCatching { sessionFromJson(text, id) }.getOrNull()
    }

    @Synchronized
    fun list(): List<AiSessionSummary> {
        val files = sessionsDir.listFiles { f -> f.isFile && f.name.endsWith(".json") }.orEmpty()
        return files.mapNotNull { file ->
            val id = file.name.removeSuffix(".json")
            if (!SAFE_ID.matches(id)) return@mapNotNull null
            val text = readTextOrNull(file) ?: return@mapNotNull null
            val session = runCatching { sessionFromJson(text, id) }.getOrNull() ?: return@mapNotNull null
            AiSessionSummary(
                id = session.id,
                title = session.title,
                createdAt = session.createdAt,
                updatedAt = session.updatedAt,
                preview = previewOf(session)
            )
        }.sortedWith(compareByDescending<AiSessionSummary> { it.updatedAt }.thenByDescending { it.createdAt })
    }

    @Synchronized
    fun delete(id: String): Boolean {
        if (!SAFE_ID.matches(id)) return false
        val session = load(id)
        val deleted = runCatching { File(sessionsDir, "$id.json").delete() }.getOrDefault(false)
        session?.entries?.forEach { entry ->
            if (entry is AiEntry.User) entry.images.forEach(::deleteImage)
        }
        return deleted
    }

    @Synchronized
    fun clear(): Boolean {
        var ok = true
        sessionsDir.listFiles().orEmpty().forEach { file ->
            if (!runCatching { file.delete() }.getOrDefault(false)) ok = false
        }
        imagesDir.listFiles().orEmpty().forEach { file ->
            if (!runCatching { file.delete() }.getOrDefault(false)) ok = false
        }
        return ok
    }

    @Synchronized
    fun saveImage(
        mediaType: String,
        bytes: ByteArray,
        width: Int = 0,
        height: Int = 0
    ): AiImageRef {
        val ext = IMAGE_EXT[mediaType]
            ?: throw IllegalArgumentException("不支持的图片类型：$mediaType")
        ensureDirectory(imagesDir)
        val id = ByteArray(16).also(random::nextBytes)
            .joinToString("") { "%02x".format(it.toInt() and 0xFF) }
        atomicWriteBytes(File(imagesDir, "$id.$ext"), bytes)
        return AiImageRef(id, mediaType, width, height)
    }

    @Synchronized
    fun imageFile(ref: AiImageRef): File? {
        if (!SAFE_ID.matches(ref.id)) return null
        val ext = IMAGE_EXT[ref.mediaType] ?: return null
        val file = File(imagesDir, "${ref.id}.$ext")
        return if (file.isFile) file else null
    }

    private fun deleteImage(ref: AiImageRef) {
        runCatching { imageFile(ref)?.delete() }
    }

    private fun previewOf(session: AiSession): String {
        val text = session.entries.asReversed().firstNotNullOfOrNull { entry ->
            when (entry) {
                is AiEntry.User -> entry.text
                is AiEntry.Assistant -> entry.text.ifBlank { entry.error }
                is AiEntry.Tool -> entry.summary
            }?.takeIf { it.isNotBlank() }
        }.orEmpty()
        return normalize(text).take(80).ifBlank { "新对话" }
    }

    private fun normalize(text: String): String = text.trim().replace(Regex("\\s+"), " ")

    // ------------------------------------------------------------------
    // JSON 映射（手动，容忍字段缺失/旧版本）
    // ------------------------------------------------------------------

    private fun sessionToJson(session: AiSession): Map<String, Any?> = linkedMapOf(
        "id" to session.id,
        "title" to session.title,
        "createdAt" to session.createdAt,
        "updatedAt" to session.updatedAt,
        "entries" to session.entries.map(::entryToJson)
    )

    private fun entryToJson(entry: AiEntry): Map<String, Any?> = when (entry) {
        is AiEntry.User -> linkedMapOf<String, Any?>(
            "type" to "user",
            "id" to entry.id,
            "at" to entry.at,
            "text" to entry.text,
            "images" to entry.images.map {
                linkedMapOf("id" to it.id, "mediaType" to it.mediaType, "width" to it.width, "height" to it.height)
            },
            "timeContext" to entry.timeContext
        )

        is AiEntry.Assistant -> linkedMapOf<String, Any?>(
            "type" to "assistant",
            "id" to entry.id,
            "at" to entry.at,
            "text" to entry.text,
            "reasoning" to entry.reasoning,
            "toolCalls" to entry.toolCalls.map {
                linkedMapOf("id" to it.id, "name" to it.name, "argumentsJson" to it.argumentsJson)
            },
            "finishReason" to entry.finishReason,
            "usage" to entry.usage?.let(::usageToJson),
            "error" to entry.error,
            "stopped" to entry.stopped
        )

        is AiEntry.Tool -> linkedMapOf<String, Any?>(
            "type" to "tool",
            "id" to entry.id,
            "at" to entry.at,
            "callId" to entry.callId,
            "name" to entry.name,
            "argumentsJson" to entry.argumentsJson,
            "resultJson" to entry.resultJson,
            "ok" to entry.ok,
            "errorCode" to entry.errorCode,
            "label" to entry.label,
            "summary" to entry.summary,
            "refs" to entry.refs.map {
                linkedMapOf(
                    "type" to it.type,
                    "id" to it.id,
                    "title" to it.title,
                    "listId" to it.listId,
                    "listName" to it.listName
                )
            }
        )
    }

    private fun usageToJson(usage: TokenUsage): Map<String, Any?> = linkedMapOf(
        "promptTokens" to usage.promptTokens,
        "completionTokens" to usage.completionTokens,
        "totalTokens" to usage.totalTokens,
        "cacheHitTokens" to usage.cacheHitTokens,
        "cacheMissTokens" to usage.cacheMissTokens
    )

    private fun sessionFromJson(text: String, fallbackId: String): AiSession {
        val map = Json.parse(text) as? Map<*, *> ?: error("会话不是 JSON 对象")
        val id = (map["id"] as? String)?.takeIf { SAFE_ID.matches(it) } ?: fallbackId
        val entries = (map["entries"] as? List<*>).orEmpty().mapNotNull { entryFromJson(it) }
        return AiSession(
            id = id,
            title = (map["title"] as? String)?.takeIf { it.isNotBlank() } ?: "新对话",
            createdAt = long(map["createdAt"]),
            updatedAt = long(map["updatedAt"]),
            entries = entries
        )
    }

    private fun entryFromJson(value: Any?): AiEntry? {
        val map = value as? Map<*, *> ?: return null
        val type = map["type"] as? String ?: return null
        val id = (map["id"] as? String)?.takeIf { it.isNotBlank() } ?: return null
        val at = long(map["at"])
        return when (type) {
            "user" -> AiEntry.User(
                id = id,
                at = at,
                text = map["text"] as? String ?: "",
                images = (map["images"] as? List<*>).orEmpty().mapNotNull(::imageRefFromJson),
                timeContext = map["timeContext"] as? String
            )

            "assistant" -> AiEntry.Assistant(
                id = id,
                at = at,
                text = map["text"] as? String ?: "",
                reasoning = map["reasoning"] as? String,
                toolCalls = (map["toolCalls"] as? List<*>).orEmpty().mapNotNull(::toolCallFromJson),
                finishReason = map["finishReason"] as? String,
                usage = usageFromJson(map["usage"]),
                error = map["error"] as? String,
                stopped = map["stopped"] as? Boolean ?: false
            )

            "tool" -> AiEntry.Tool(
                id = id,
                at = at,
                callId = map["callId"] as? String ?: "",
                name = map["name"] as? String ?: "",
                argumentsJson = map["argumentsJson"] as? String ?: "{}",
                resultJson = map["resultJson"] as? String,
                ok = map["ok"] as? Boolean ?: true,
                errorCode = map["errorCode"] as? String,
                label = map["label"] as? String,
                summary = map["summary"] as? String,
                refs = (map["refs"] as? List<*>).orEmpty().mapNotNull(::entityRefFromJson)
            )

            else -> null
        }
    }

    private fun imageRefFromJson(value: Any?): AiImageRef? {
        val map = value as? Map<*, *> ?: return null
        val id = map["id"] as? String ?: return null
        if (!SAFE_ID.matches(id)) return null
        return AiImageRef(
            id = id,
            mediaType = map["mediaType"] as? String ?: return null,
            width = int(map["width"]),
            height = int(map["height"])
        )
    }

    private fun toolCallFromJson(value: Any?): AiToolCall? {
        val map = value as? Map<*, *> ?: return null
        return AiToolCall(
            id = map["id"] as? String ?: return null,
            name = map["name"] as? String ?: return null,
            argumentsJson = map["argumentsJson"] as? String ?: "{}"
        )
    }

    private fun entityRefFromJson(value: Any?): AiEntityRef? {
        val map = value as? Map<*, *> ?: return null
        return AiEntityRef(
            type = map["type"] as? String ?: return null,
            id = map["id"] as? String ?: return null,
            title = map["title"] as? String ?: "",
            listId = map["listId"] as? String,
            listName = map["listName"] as? String
        )
    }

    private fun usageFromJson(value: Any?): TokenUsage? {
        val map = value as? Map<*, *> ?: return null
        return TokenUsage(
            promptTokens = int(map["promptTokens"]),
            completionTokens = int(map["completionTokens"]),
            totalTokens = int(map["totalTokens"]),
            cacheHitTokens = int(map["cacheHitTokens"]),
            cacheMissTokens = int(map["cacheMissTokens"])
        )
    }

    private fun int(value: Any?): Int = (value as? Number)?.toInt() ?: 0
    private fun long(value: Any?): Long = (value as? Number)?.toLong() ?: 0L
}
