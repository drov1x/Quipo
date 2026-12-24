package app.quipo.ai.provider

import java.io.Closeable

/**
 * 一次 HTTP 请求（provider 只发 JSON / SSE）。
 *
 * [timeoutMs] 同时用于连接、读取与整体等待；流式响应的读取超时按「两次数据之间」计算。
 */
data class AiHttpRequest(
    val method: String,
    val url: String,
    val headers: Map<String, String> = emptyMap(),
    val body: String? = null,
    val timeoutMs: Long = 300_000L
)

/**
 * HTTP 响应。
 *
 * 调用方必须 [close]；[readLine] 用于 SSE 逐行读取（返回 null 表示流结束），
 * [readBodyText] 用于非流式响应（错误页、`/models`、`/user/balance`）。
 * 两者不混用：一个响应只读一次。
 */
interface AiHttpResponse : Closeable {
    val statusCode: Int
    val contentType: String?

    /** 读取响应体文本，最多 [maxBytes] 字节（超出部分丢弃）。 */
    fun readBodyText(maxBytes: Int = 64 * 1024): String

    /** 读取一行（不含行尾），流结束时返回 null。 */
    fun readLine(): String?
}

/**
 * HTTP 传输抽象。
 *
 * 生产实现是 [UrlConnectionAiHttpTransport]（`HttpURLConnection`，Android 与 JVM 都可用）；
 * 单测注入假实现即可完全离线地验证请求体、SSE 解析与错误映射。
 *
 * [execute] 是阻塞调用；实现必须在 [cancel] 上注册取消钩子（断开连接），
 * 使 UI 的「停止」能立刻中断在途请求。取消导致的异常由 provider 统一映射。
 */
interface AiHttpTransport {
    fun execute(request: AiHttpRequest, cancel: CancelFlag): AiHttpResponse
}
