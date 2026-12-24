package app.quipo.mcp.bridge

import java.io.File
import kotlin.system.exitProcess

/**
 * 独立运行 stdio 桥的开发/测试入口（`quipo-mcp.bat`）。
 *
 * 打包版 AI 宿主仍应使用 `Quipo.exe --mcp-stdio`（同一份 [McpStdioBridge] 逻辑）。
 * 数据目录解析与桌面端一致：位置参数 > `QUIPO_DATA_DIR` > `%LOCALAPPDATA%\Quipo`。
 */
fun main(args: Array<String>) {
    val explicit = args.firstOrNull { !it.startsWith("-") }?.trim()?.takeIf { it.isNotEmpty() }
    val env = System.getenv("QUIPO_DATA_DIR")?.trim()?.takeIf { it.isNotEmpty() }
    val dataDir = when {
        explicit != null -> File(explicit)
        env != null -> File(env)
        else -> defaultDataDir()
    }
    exitProcess(McpStdioBridge.run(dataDir))
}

private fun defaultDataDir(): File {
    val local = System.getenv("LOCALAPPDATA")
    return if (local.isNullOrBlank()) {
        File(System.getProperty("user.home"), ".quipo")
    } else {
        File(local, "Quipo")
    }
}
