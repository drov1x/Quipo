package app.quipo.mcp.host

import app.quipo.sync.Json
import java.io.File
import java.io.IOException

/**
 * MCP 本地设置（`<dataDir>/mcp-settings.json`，不同步）。
 *
 * [mode] 取值见 [McpModes]；[port] 为 0 表示由系统分配临时端口（测试/默认端口被占用时的回退）。
 *
 * 默认值面向"开箱即用"：启用 MCP、读写模式、固定端口、允许桥接拉起 GUI。
 * 用户已有的设置文件里显式的 `enabled=false` / `read_only` 仍然优先。
 */
data class McpSettings(
    val enabled: Boolean = true,
    val mode: String = McpModes.READ_WRITE,
    val port: Int = 45873,
    val autoStartGui: Boolean = true
)

/**
 * 权限模式常量。
 *
 * - [READ_ONLY]：只暴露 `readOnlyHint=true` 的工具。
 * - [READ_WRITE]：所有工具可用（含 `destructiveHint=true` 的删除；删除本身仍需工具层两步 + 桌面确认）。
 * - [FULL]：与 [READ_WRITE] 等价的兼容别名（旧设置文件可能仍是 `full`）。
 */
object McpModes {
    const val READ_ONLY = "read_only"
    const val READ_WRITE = "read_write"
    const val FULL = "full"
    val ALL: Set<String> = setOf(READ_ONLY, READ_WRITE, FULL)

    fun isValid(mode: String): Boolean = mode in ALL
}

/**
 * `mcp-settings.json` 读写。
 *
 * 读取规则：文件不存在/不是合法 JSON 对象/读取失败 → 全部默认值；
 * 单个字段缺失或类型非法 → 该字段回退默认值（`enabled=true`、`mode=read_write`、
 * `port=45873`、`autoStartGui=true`）。未知字段忽略。
 *
 * 写入前必须通过 [validate]；非法值抛 [IllegalArgumentException]，写盘失败抛 [IOException]。
 */
class McpSettingsStore(private val file: File) {

    companion object {
        const val DEFAULT_PORT: Int = 45873
        const val FILE_NAME: String = "mcp-settings.json"
    }

    fun load(): McpSettings {
        val obj = McpFileSupport.readJsonObjectOrNull(file) ?: return McpSettings()
        return McpSettings(
            enabled = obj["enabled"] as? Boolean ?: true,
            mode = (obj["mode"] as? String)?.takeIf(McpModes::isValid) ?: McpModes.READ_WRITE,
            port = parsePort(obj["port"]) ?: DEFAULT_PORT,
            autoStartGui = obj["autoStartGui"] as? Boolean ?: true
        )
    }

    /** 返回 null 表示合法，否则返回给用户看的中文原因。 */
    fun validate(settings: McpSettings): String? {
        if (!McpModes.isValid(settings.mode)) {
            return "非法的权限模式：${settings.mode}（允许 ${McpModes.ALL.sorted().joinToString()}）"
        }
        if (settings.port !in 0..65535) {
            return "非法端口：${settings.port}（允许 0..65535，0 表示自动分配）"
        }
        return null
    }

    fun save(settings: McpSettings) {
        validate(settings)?.let { throw IllegalArgumentException(it) }
        val map = linkedMapOf<String, Any?>(
            "enabled" to settings.enabled,
            "mode" to settings.mode,
            "port" to settings.port,
            "autoStartGui" to settings.autoStartGui
        )
        if (!McpFileSupport.atomicWriteText(file, Json.write(map) + "\n")) {
            throw IOException("无法写入 MCP 设置文件")
        }
    }

    private fun parsePort(value: Any?): Int? {
        val number = value as? Number ?: return null
        val asDouble = number.toDouble()
        if (asDouble != asDouble.toLong().toDouble()) return null
        val port = number.toLong()
        return if (port in 0..65535) port.toInt() else null
    }
}
