package app.quipo.ai.agent

import app.quipo.ai.model.AiPermission
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/**
 * 系统提示分两段（正文来自 `contracts/ai/v1` 的机械同步资源，见 [CanonicalPrompt]）：
 * - 稳定段：身份、工具规则、同步口径、色表、权限；同一权限下逐字节不变，利于上下文缓存；
 * - 动态段：当前时间/时区，作为每个用户轮次前的尾部 system 消息写入历史。
 */
internal object SystemPrompt {
    private val TIME_FORMAT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")

    private val stableCache = HashMap<AiPermission, String>()

    /** 同一权限下逐字节不变；内容只来自 canonical 模板与 permissions.json。 */
    @Synchronized
    fun stable(permission: AiPermission): String = stableCache.getOrPut(permission) {
        val rendered = CanonicalPrompt.template.replace(
            "{{PERMISSION}}",
            CanonicalPrompt.permissionText(permission)
        )
        check(!rendered.contains("{{")) { "系统提示模板仍有未替换占位符" }
        rendered
    }

    fun dynamic(nowMillis: Long, zone: ZoneId): String {
        val time = Instant.ofEpochMilli(nowMillis).atZone(zone).format(TIME_FORMAT)
        return CanonicalPrompt.dynamicTimeTemplate
            .replace("{{NOW}}", time)
            .replace("{{TIMEZONE}}", zone.id)
    }
}
