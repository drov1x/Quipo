package app.quipo.ai.store

import app.quipo.ai.model.AiPermission
import app.quipo.ai.model.AiSettings
import app.quipo.sync.Json
import java.io.File

/**
 * `<dataDir>/ai/settings.json` 的设置存储。
 *
 * 只保存权限、默认思考开关与服务商/模型 id，**绝不保存 API Key**。
 * 单个字段非法时回退默认值；文件损坏等同于默认设置；写入使用原子替换。
 */
class AiSettingsStore(private val file: File) {

    @Synchronized
    fun load(): AiSettings {
        val text = readTextOrNull(file) ?: return AiSettings()
        val map = runCatching { Json.parse(text) as? Map<*, *> }.getOrNull() ?: return AiSettings()
        val permission = (map["permission"] as? String)?.let { raw ->
            AiPermission.entries.firstOrNull { it.wireValue == raw }
        } ?: AiPermission.READ_WRITE
        val thinking = map["defaultThinkingEnabled"] as? Boolean ?: true
        val providerId = (map["providerId"] as? String)?.takeIf { it.isNotBlank() } ?: "deepseek"
        val modelId = (map["modelId"] as? String)?.takeIf { it.isNotBlank() } ?: "deepseek-flash"
        return AiSettings(
            permission = permission,
            defaultThinkingEnabled = thinking,
            providerId = providerId,
            modelId = modelId
        )
    }

    @Synchronized
    fun save(settings: AiSettings) {
        val map = linkedMapOf<String, Any?>(
            "permission" to settings.permission.wireValue,
            "defaultThinkingEnabled" to settings.defaultThinkingEnabled,
            "providerId" to settings.providerId,
            "modelId" to settings.modelId
        )
        atomicWriteText(file, Json.write(map))
    }
}
