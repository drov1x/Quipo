package app.quipo.ai.provider

import java.io.BufferedReader
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL

/**
 * 基于 [HttpURLConnection] 的传输实现（Android 与 JVM 都可用）。
 *
 * - 连接超时固定 20s；读取超时取 [AiHttpRequest.timeoutMs]（夹到 Int 范围内）。
 *   流式 SSE 的读取超时按「两次数据之间」计算，因此长回答不会被整体超时打断。
 * - 不自动跟随重定向（与 PC 端 `HttpClient.Redirect.NEVER` 一致）。
 * - 在 [CancelFlag] 上注册钩子：取消时断开连接并关闭流，阻塞中的读取会立刻抛异常，
 *   由 provider 统一映射为「已停止生成」。
 *
 * 所有 IO 异常原样抛出（[IOException]、[java.net.SocketTimeoutException] 等）。
 */
class UrlConnectionAiHttpTransport : AiHttpTransport {

    override fun execute(request: AiHttpRequest, cancel: CancelFlag): AiHttpResponse {
        val connection = (URL(request.url).openConnection() as HttpURLConnection).apply {
            requestMethod = request.method
            connectTimeout = CONNECT_TIMEOUT_MS
            readTimeout = request.timeoutMs.coerceIn(1L, MAX_TIMEOUT_MS).toInt()
            instanceFollowRedirects = false
            useCaches = false
        }

        request.headers.forEach { (name, value) -> connection.setRequestProperty(name, value) }

        try {
            val body = request.body
            if (body != null) {
                connection.doOutput = true
                if (request.headers.keys.none { it.equals("Content-Type", ignoreCase = true) }) {
                    connection.setRequestProperty("Content-Type", "application/json; charset=utf-8")
                }
                val bytes = body.toByteArray(Charsets.UTF_8)
                connection.setFixedLengthStreamingMode(bytes.size)
                connection.outputStream.use { output -> output.write(bytes) }
            }

            // 先注册再取响应码：连接/等待响应头阶段被取消也能立刻 disconnect。
            cancel.onCancel { runCatching { connection.disconnect() } }

            val status = connection.responseCode
            val response = UrlConnectionAiHttpResponse(connection, status, connection.contentType)
            cancel.onCancel { runCatching { response.close() } }
            return response
        } catch (e: Throwable) {
            runCatching { connection.disconnect() }
            throw e
        }
    }

    private class UrlConnectionAiHttpResponse(
        private val connection: HttpURLConnection,
        override val statusCode: Int,
        override val contentType: String?
    ) : AiHttpResponse {

        private var stream: InputStream? = null
        private var reader: BufferedReader? = null
        private var closed = false

        /** 2xx 读 inputStream，其余读 errorStream；errorStream 可能为 null。 */
        private fun openStream(): InputStream? {
            stream?.let { return it }
            val opened = if (statusCode in 200..299) connection.inputStream else connection.errorStream
            stream = opened
            return opened
        }

        override fun readBodyText(maxBytes: Int): String {
            if (maxBytes <= 0) return ""
            val input = openStream() ?: return ""
            val out = ByteArrayOutputStream()
            val buffer = ByteArray(8 * 1024)
            var remaining = maxBytes
            while (remaining > 0) {
                val read = input.read(buffer, 0, minOf(buffer.size, remaining))
                if (read < 0) break
                out.write(buffer, 0, read)
                remaining -= read
            }
            return out.toString(Charsets.UTF_8.name())
        }

        override fun readLine(): String? {
            reader?.let { return it.readLine() }
            val input = openStream() ?: return null
            val created = BufferedReader(InputStreamReader(input, Charsets.UTF_8))
            reader = created
            return created.readLine()
        }

        override fun close() {
            if (closed) return
            closed = true
            runCatching { reader?.close() }
            runCatching { stream?.close() }
            runCatching { connection.disconnect() }
        }
    }

    private companion object {
        const val CONNECT_TIMEOUT_MS = 20_000
        const val MAX_TIMEOUT_MS = Int.MAX_VALUE.toLong()
    }
}
