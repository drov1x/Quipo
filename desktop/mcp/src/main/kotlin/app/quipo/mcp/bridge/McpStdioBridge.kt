package app.quipo.mcp.bridge

import app.quipo.mcp.host.McpEndpoint
import app.quipo.mcp.host.McpEndpointFile
import app.quipo.mcp.host.McpIdentity
import app.quipo.mcp.host.McpSettings
import app.quipo.mcp.host.McpSettingsStore
import app.quipo.mcp.host.McpTokenStore
import app.quipo.mcp.protocol.McpProtocol
import app.quipo.sync.Json
import java.io.BufferedReader
import java.io.File
import java.io.FileDescriptor
import java.io.FileOutputStream
import java.io.InputStream
import java.io.InputStreamReader
import java.io.OutputStream
import java.io.PrintStream
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.charset.StandardCharsets
import java.time.Duration
import java.util.concurrent.TimeUnit

/**
 * `Quipo --mcp-stdio` 的薄桥接进程。
 *
 * 只做三件事：
 * 1. 读数据目录里的 `mcp-settings.json` / `mcp-endpoint.json` / `mcp-token`，必要时按
 *    `jpackage.app-path` 拉起打包版桌面端；
 * 2. 发业务请求前先调用 `GET /mcp/identity?nonce=...` 做 HMAC 挑战校验，校验通过后才发送
 *    Bearer token（端点文件本身不可信，mDNS/文件被替换时不能把 token 交出去）；
 * 3. 把 stdin 的 JSON-RPC 行转发到桌面主进程的环回 `/mcp`，把响应写回 stdout。
 *
 * 约束：
 * - **stdout 只允许出现 JSON-RPC 响应行**；日志/提示全部写 stderr。
 * - 不打开 SQLite、不创建 Store/SyncManager、不拿 DesktopInstance 单实例锁。
 * - 遇到 401 时重读 token 并重做身份校验，只重试原请求一次。
 * - 连接失败/主进程退出时不无限重连：给当前请求回一条 JSON-RPC 错误后退出。
 * - 不实现 SSE/GET、OAuth、日志轮转；P0 只转发请求。
 */
class McpStdioBridge(
    private val dataDir: File,
    private val stdin: InputStream = System.`in`,
    private val stdout: OutputStream = FileOutputStream(FileDescriptor.out),
    private val stderr: PrintStream = System.err,
    /**
     * 测试注入：替代真实 autoStart 逻辑。返回 true 表示“已触发拉起，进入等待端点”；
     * 返回 false 表示无法拉起。null 时使用真实的 `jpackage.app-path` 逻辑。
     */
    private val autoStartGui: ((McpSettings) -> Boolean)? = null,
    /** 注入 autoStartGui 时，拉起后等待端点就绪的最长时间。 */
    private val autoStartWaitMs: Long = 30_000L,
    /** 真实拉起桌面端后等待端点就绪的最长时间。 */
    private val startTimeoutMs: Long = 30_000L
) {

    private val http: HttpClient = HttpClient.newBuilder()
        .version(HttpClient.Version.HTTP_1_1)
        .connectTimeout(Duration.ofSeconds(5))
        .followRedirects(HttpClient.Redirect.NEVER)
        .build()

    private val settingsFile = File(dataDir, McpSettingsStore.FILE_NAME)
    private val endpointFile = McpEndpointFile(File(dataDir, McpEndpointFile.FILE_NAME))
    private val tokenFile = File(dataDir, "mcp-token")

    @Volatile
    private var endpoint: McpEndpoint? = null

    @Volatile
    private var token: String? = null

    private class LineTooLongException : RuntimeException()

    /**
     * 运行到 stdin EOF 或不可恢复错误。
     *
     * 返回码：0 = stdin EOF 正常退出；2 = MCP 未启用/桌面端未运行且无法拉起；
     * 3 = 端点身份校验失败或 token 失效；4 = 输入行过长；1 = 其它内部错误。
     */
    fun run(): Int {
        // stdout 是 MCP 协议通道：运行期间任何 println/日志都必须去 stderr。
        val originalOut = System.out
        System.setOut(stderr)
        try {
            return runInternal()
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            log("被中断")
            return 1
        } catch (t: Throwable) {
            log("桥接内部错误：${t.javaClass.simpleName}")
            return 1
        } finally {
            System.setOut(originalOut)
        }
    }

    private fun runInternal(): Int {
        val settings = McpSettingsStore(settingsFile).load()
        if (!settings.enabled) {
            log("MCP 未开启。请在 Quipo 设置 → AI 连接（MCP）中启用后重试/重启 AI 客户端。")
            return 2
        }
        if (!prepareConnection(settings)) return 2

        val reader = BufferedReader(InputStreamReader(stdin, StandardCharsets.UTF_8))
        while (true) {
            val line = try {
                readLineLimited(reader)
            } catch (_: LineTooLongException) {
                log("输入行超过 $MAX_LINE_CHARS 字符上限，已退出")
                return 4
            } ?: return 0
            if (line.isBlank()) continue
            val code = handleLine(line)
            if (code != 0) return code
        }
    }

    // ---------------- 连接准备与身份校验 ----------------

    private fun prepareConnection(settings: McpSettings): Boolean {
        if (connectIfPossible()) return true
        if (!settings.autoStartGui) {
            log("桌面端未运行（未找到可用的 MCP 端点）。请先启动 Quipo 后重试。")
            return false
        }
        log("桌面端未运行，尝试自动拉起…")
        val started = tryStartGui(settings)
        if (!started) return false
        val waitMs = if (autoStartGui != null) autoStartWaitMs else startTimeoutMs
        log("等待桌面端 MCP 端点就绪（最多 ${waitMs / 1000} 秒）…")
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(waitMs)
        while (System.nanoTime() < deadline) {
            Thread.sleep(200)
            if (connectIfPossible()) return true
        }
        log("等待桌面端 MCP 端点超时。请确认 Quipo 已启动并已开启 MCP。")
        return false
    }

    /** 读端点文件 + token 并做一次身份挑战；通过才缓存连接信息。 */
    private fun connectIfPossible(): Boolean {
        val ep = endpointFile.read() ?: return false
        val freshToken = McpTokenStore(tokenFile).readOrNull() ?: return false
        if (!verifyEndpoint(ep, freshToken)) return false
        endpoint = ep
        token = freshToken
        return true
    }

    /** 401/token 轮换后重读端点与 token 并重新验签；失败不覆盖已有连接信息。 */
    private fun refreshConnection(): Boolean {
        val ep = endpointFile.read() ?: return false
        val freshToken = McpTokenStore(tokenFile).readOrNull() ?: return false
        if (!verifyEndpoint(ep, freshToken)) return false
        endpoint = ep
        token = freshToken
        return true
    }

    /**
     * 端点身份挑战：以随机 nonce 请求 `/mcp/identity`，核对 pid/instanceNonce，并用 token
     * 验证响应 HMAC。**通过前绝不发送 Bearer token。**
     */
    private fun verifyEndpoint(ep: McpEndpoint, tokenValue: String): Boolean {
        if (ep.port !in 1..65535) return false
        val nonce = McpIdentity.newInstanceNonce()
        return try {
            val uri = URI.create(
                "http://127.0.0.1:${ep.port}/mcp/identity?nonce=" +
                    URLEncoder.encode(nonce, StandardCharsets.UTF_8)
            )
            val request = HttpRequest.newBuilder(uri)
                .timeout(Duration.ofSeconds(5))
                .header("Accept", "application/json")
                .GET()
                .build()
            val reply = http.send(request, HttpResponse.BodyHandlers.ofByteArray())
            if (reply.statusCode() != 200) return false
            val obj = runCatching {
                Json.parseObject(reply.body().toString(StandardCharsets.UTF_8))
            }.getOrNull() ?: return false
            val pid = (obj["pid"] as? Number)?.toLong() ?: return false
            val instanceNonce = obj["instanceNonce"] as? String ?: return false
            val hmac = obj["hmac"] as? String ?: return false
            if (pid != ep.pid || instanceNonce != ep.instanceNonce) return false
            McpIdentity.verify(nonce, instanceNonce, tokenValue, hmac)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        } catch (_: Exception) {
            false
        }
    }

    /**
     * 真实自动拉起：只认 `jpackage.app-path`（打包后的 `Quipo.exe`）。
     * 开发环境没有稳定路径，不猜测命令；不继承 AI 宿主的环境注入。
     */
    private fun tryStartGui(settings: McpSettings): Boolean {
        val injected = autoStartGui
        if (injected != null) return runCatching { injected(settings) }.getOrDefault(false)

        val appPath = System.getProperty("jpackage.app-path")?.trim().orEmpty()
        val exe = appPath.takeIf { it.isNotEmpty() }?.let { File(it) }
        if (exe == null || !exe.isFile) {
            log("未找到打包版启动器（jpackage.app-path）。开发环境请先启动桌面端（:desktop:run），再重试 AI 客户端。")
            return false
        }
        return runCatching {
            val logs = File(dataDir, "logs").apply { mkdirs() }
            val logFile = File(logs, "mcp-bridge.log")
            val pb = ProcessBuilder(exe.absolutePath, "--background")
            pb.directory(exe.parentFile ?: dataDir)
            val env = pb.environment()
            env.remove("JAVA_TOOL_OPTIONS")
            env.remove("_JAVA_OPTIONS")
            env.remove("JDK_JAVA_OPTIONS")
            env.remove("CLASSPATH")
            env.keys.filter { it.startsWith("QUIPO_") }.forEach { env.remove(it) }
            env["QUIPO_DATA_DIR"] = dataDir.absolutePath
            pb.redirectOutput(ProcessBuilder.Redirect.appendTo(logFile))
            pb.redirectError(ProcessBuilder.Redirect.appendTo(logFile))
            pb.redirectInput(ProcessBuilder.Redirect.from(File("NUL")))
            pb.start()
            true
        }.getOrElse {
            log("自动拉起桌面端失败：${it.javaClass.simpleName}")
            false
        }
    }

    // ---------------- 转发 ----------------

    private fun handleLine(rawLine: String): Int {
        val obj: Map<String, Any?>? = runCatching { Json.parseObject(rawLine) }.getOrNull()
        val hasId = obj != null && obj.containsKey("id")
        val notification = obj != null && !hasId
        val id = obj?.get("id")
        val headers = headersFor(obj)

        var reply = send(rawLine, headers)
        if (reply == null) {
            log("无法连接桌面端（可能已退出）")
            if (!notification) writeError(id, -32000, "Quipo is not running or connection lost")
            return 5
        }

        if (reply.statusCode() == 401) {
            if (!refreshConnection()) {
                log("token 已失效且重新验签失败；请确认桌面端仍在运行并已开启 MCP。")
                if (!notification) writeError(id, -32000, "Authentication failed; restart the MCP bridge")
                return 3
            }
            reply = send(rawLine, headersFor(obj))
            if (reply == null) {
                log("重试时无法连接桌面端")
                if (!notification) writeError(id, -32000, "Quipo is not running or connection lost")
                return 5
            }
            if (reply.statusCode() == 401) {
                log("重新验签后 token 仍被拒绝")
                if (!notification) writeError(id, -32000, "Authentication failed; restart the MCP bridge")
                return 3
            }
        }

        val status = reply.statusCode()
        val body = reply.body()
        if (notification) {
            // 通知按 JSON-RPC 无响应：stdout 不输出任何内容（即使服务端异常带 body）。
            if (status >= 400 && status != 401 && status != 202) {
                log("通知请求返回 HTTP $status")
            }
            return 0
        }

        if (body.isEmpty()) {
            writeError(id, -32603, "Empty response from Quipo (HTTP $status)")
            return 0
        }

        val text = body.toString(StandardCharsets.UTF_8)
        val parsed = runCatching { Json.parse(text) }.getOrNull()
        if (parsed != null) {
            // 保证一条响应只占 stdout 一行（服务端本身应返回紧凑 JSON）。
            writeLine(Json.write(parsed))
            return 0
        }

        log("桌面端返回了非 JSON 响应（HTTP $status）")
        writeError(id, -32603, "Invalid response from Quipo (HTTP $status)")
        return 0
    }

    /**
     * 从 JSON-RPC body 推导 2026 所需的 HTTP 头；2025 请求（无 `_meta`）不加这些头。
     * 只从 body 推导，避免桥“猜”协议版本。
     */
    private fun headersFor(obj: Map<String, Any?>?): Map<String, String> {
        if (obj == null) return emptyMap()
        val params = obj["params"] as? Map<*, *> ?: return emptyMap()
        val meta = params["_meta"] as? Map<*, *> ?: return emptyMap()
        val version = meta[McpProtocol.META_PROTOCOL_VERSION] as? String
        if (version.isNullOrBlank() || !isSafeHeaderValue(version)) return emptyMap()
        val out = LinkedHashMap<String, String>()
        out[McpProtocol.HEADER_PROTOCOL_VERSION] = version
        val method = obj["method"] as? String
        if (method != null && isSafeHeaderValue(method)) out[McpProtocol.HEADER_METHOD] = method
        val name = (params["name"] as? String) ?: (params["uri"] as? String)
        if (name != null && isSafeHeaderValue(name)) out[McpProtocol.HEADER_NAME] = name
        return out
    }

    private fun isSafeHeaderValue(value: String): Boolean =
        value.length <= 256 && value.all { it.code in 0x20..0x7e }

    private fun send(line: String, extraHeaders: Map<String, String>): HttpResponse<ByteArray>? {
        val ep = endpoint ?: return null
        val tokenValue = token ?: return null
        return try {
            val builder = HttpRequest.newBuilder(URI.create("http://127.0.0.1:${ep.port}/mcp"))
                .timeout(Duration.ofSeconds(REQUEST_TIMEOUT_SECONDS))
                .header("Authorization", "Bearer $tokenValue")
                .header("Content-Type", "application/json")
                .header("Accept", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(line, StandardCharsets.UTF_8))
            extraHeaders.forEach { (k, v) -> builder.header(k, v) }
            http.send(builder.build(), HttpResponse.BodyHandlers.ofByteArray())
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            null
        } catch (_: Exception) {
            null
        }
    }

    // ---------------- I/O ----------------

    private fun readLineLimited(reader: BufferedReader): String? {
        val sb = StringBuilder()
        var sawAny = false
        while (true) {
            val c = reader.read()
            if (c == -1) return if (sawAny) sb.toString() else null
            sawAny = true
            when (c) {
                '\n'.code -> return sb.toString()
                '\r'.code -> {
                    // 兼容 CRLF / CR 行尾：CR 后若紧跟 LF 则消费；否则回退。
                    reader.mark(1)
                    val next = reader.read()
                    if (next != '\n'.code && next != -1) reader.reset()
                    return sb.toString()
                }
                else -> {
                    if (sb.length >= MAX_LINE_CHARS) throw LineTooLongException()
                    sb.append(c.toChar())
                }
            }
        }
    }

    private fun writeLine(line: String) {
        stdout.write((line + "\n").toByteArray(StandardCharsets.UTF_8))
        stdout.flush()
    }

    private fun writeError(id: Any?, code: Int, message: String) {
        val payload = linkedMapOf<String, Any?>(
            "jsonrpc" to "2.0",
            "id" to id,
            "error" to linkedMapOf<String, Any?>(
                "code" to code,
                "message" to message
            )
        )
        writeLine(Json.write(payload))
    }

    private fun log(message: String) {
        stderr.println("[mcp-bridge] $message")
    }

    companion object {
        const val MAX_LINE_CHARS: Int = 1024 * 1024
        const val REQUEST_TIMEOUT_SECONDS: Long = 90L

        /** 桌面 `--mcp-stdio` 分支调用：标准输入/输出 + 真实拉起逻辑。 */
        fun run(dataDir: File): Int = McpStdioBridge(dataDir).run()
    }
}
