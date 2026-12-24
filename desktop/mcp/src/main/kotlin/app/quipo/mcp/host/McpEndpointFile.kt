package app.quipo.mcp.host

import app.quipo.sync.Json
import java.io.File
import java.io.IOException
import java.nio.file.Files

/**
 * `<dataDir>/mcp-endpoint.json` 的内容：仅 MCP 运行中且启用时存在。
 *
 * [instanceNonce] 由 HMAC 挑战绑定证明其可信性，不能仅凭文件内容信任；
 * [protocolVersions] 为本次监听支持的协议版本（如 `2026-07-28`、`2025-11-25`）。
 */
data class McpEndpoint(
    val pid: Long,
    val port: Int,
    val protocolVersions: List<String>,
    val startedAt: Long,
    val instanceNonce: String
)

/**
 * 端点文件的原子读写与按归属清理。
 *
 * 读取对缺失字段/损坏内容返回 null；[deleteIfOwned] 只在 pid 与 instanceNonce 都匹配时删除，
 * 避免把新实例刚写的端点文件删掉。
 */
class McpEndpointFile(private val file: File) {

    companion object {
        const val FILE_NAME: String = "mcp-endpoint.json"
    }

    fun write(endpoint: McpEndpoint) {
        require(endpoint.port in 0..65535) { "非法端口：${endpoint.port}" }
        require(endpoint.instanceNonce.isNotBlank()) { "instanceNonce 不能为空" }
        val map = linkedMapOf<String, Any?>(
            "pid" to endpoint.pid,
            "port" to endpoint.port,
            "protocolVersions" to endpoint.protocolVersions,
            "startedAt" to endpoint.startedAt,
            "instanceNonce" to endpoint.instanceNonce
        )
        if (!McpFileSupport.atomicWriteText(file, Json.write(map) + "\n")) {
            throw IOException("无法写入 MCP 端点文件")
        }
    }

    /** 不存在、损坏或缺字段返回 null。 */
    fun read(): McpEndpoint? {
        val obj = McpFileSupport.readJsonObjectOrNull(file) ?: return null
        val pid = (obj["pid"] as? Number)?.toLong() ?: return null
        val port = (obj["port"] as? Number)?.toLong()?.takeIf { it in 0..65535 }?.toInt() ?: return null
        val versions = (obj["protocolVersions"] as? List<*>)
            ?.mapNotNull { it as? String }
            ?: return null
        val startedAt = (obj["startedAt"] as? Number)?.toLong() ?: return null
        val nonce = (obj["instanceNonce"] as? String)?.takeIf { it.isNotBlank() } ?: return null
        return McpEndpoint(pid, port, versions, startedAt, nonce)
    }

    /** 仅当文件中的 pid 与 instanceNonce 都匹配时删除；返回是否删除。 */
    fun deleteIfOwned(pid: Long, instanceNonce: String): Boolean {
        val endpoint = read() ?: return false
        if (endpoint.pid != pid || endpoint.instanceNonce != instanceNonce) return false
        return try {
            Files.deleteIfExists(file.toPath())
        } catch (_: Exception) {
            false
        }
    }

    fun exists(): Boolean = file.isFile
}
