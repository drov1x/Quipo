package app.quipo.desktop

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.quipo.mcp.protocol.ToolOrigin
import app.quipo.mcp.tools.TimetableStartNewDecision
import app.quipo.mcp.tools.TimetableStartNewRequest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import javax.swing.SwingUtilities
import kotlinx.coroutines.delay

/**
 * `timetable_start_new` 的桌面确认：MCP/AI 工作线程调用 [request] 后阻塞等待，
 * Compose 弹窗（[TimetableStartNewConfirmDialog]）读取 [pending] 并调用 [approve]/[deny]。
 *
 * 与批量删除确认（[McpDeleteUiController]）同一套线程模型：
 * - 请求来自工作线程，绝不持 Store 锁，也不直接改 Compose 状态；
 * - Compose 状态只通过 [post]（默认 `SwingUtilities.invokeLater`）更新；
 * - 默认安全选项是「取消」：拒绝/超时/取消/切只读都不归档、不清空课程；
 * - 同一时间只处理一个请求，后到者直接 [TimetableStartNewDecision.CANCELLED]。
 *
 * 控制器只负责「问用户」，真正的归档 + 清空课程由桌面适配器/Store 在用户批准后执行。
 */
class McpTimetableStartNewUiController(
    raiseWindow: () -> Unit = {},
    private val clock: () -> Long = { System.currentTimeMillis() },
    private val post: (() -> Unit) -> Unit = { SwingUtilities.invokeLater(it) },
    scheduler: ScheduledExecutorService? = null
) {

    /** 把主窗口从托盘/最小化带到前台；由 App 在组合作用域内绑定。 */
    @Volatile
    var raiseWindow: () -> Unit = raiseWindow

    private val ownsScheduler = scheduler == null
    private val scheduler: ScheduledExecutorService =
        scheduler ?: Executors.newSingleThreadScheduledExecutor { runnable ->
            Thread(runnable, "mcp-timetable-confirm").apply { isDaemon = true }
        }

    private val lock = Any()
    private var current: Waiter? = null
    private var cancelled = false
    private var closed = false
    private var lastCancelReason: String? = null

    // 只在 UI 线程（post 内）写。
    private val pendingState = mutableStateOf<TimetableStartNewRequest?>(null)

    /** 当前待确认请求；Compose 直接读它显示弹窗。 */
    val pending: State<TimetableStartNewRequest?> get() = pendingState

    private class Waiter(val request: TimetableStartNewRequest) {
        val latch = CountDownLatch(1)

        @Volatile
        var decision: TimetableStartNewDecision? = null

        @Volatile
        var timeoutFuture: ScheduledFuture<*>? = null
    }

    /**
     * 发布一个确认请求并阻塞，直到用户决定、超时或被 [cancelAll] 取消。
     *
     * 返回 APPROVED 只表示用户点了「归档并清空」；归档与清空仍由调用方在返回后执行。
     * [TimetableStartNewRequest.courseCount] 为 0 时不弹窗，直接 DENIED
     * （无课程时后端应返回 noop，不会走到这里；这里是防御）。
     */
    fun request(request: TimetableStartNewRequest): TimetableStartNewDecision {
        if (request.courseCount <= 0) return TimetableStartNewDecision.DENIED

        val waiter: Waiter
        synchronized(lock) {
            if (closed || cancelled) return TimetableStartNewDecision.CANCELLED
            if (current != null) return TimetableStartNewDecision.CANCELLED
            waiter = Waiter(request)
            current = waiter
        }

        val delayMs = timeoutDelayMs(request)
        waiter.timeoutFuture = runCatching {
            scheduler.schedule({ resolve(waiter, TimetableStartNewDecision.TIMEOUT) }, delayMs, TimeUnit.MILLISECONDS)
        }.getOrNull()
        if (waiter.timeoutFuture == null) {
            // 调度器不可用也不能永久挂起。
            resolve(waiter, TimetableStartNewDecision.TIMEOUT)
        }

        post {
            val stillCurrent = synchronized(lock) { current === waiter }
            if (stillCurrent) {
                pendingState.value = request
                runCatching { raiseWindow() }
            }
        }

        return try {
            if (!waiter.latch.await(delayMs + AWAIT_GRACE_MS, TimeUnit.MILLISECONDS)) {
                resolve(waiter, TimetableStartNewDecision.TIMEOUT)
            }
            waiter.decision ?: TimetableStartNewDecision.TIMEOUT
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            resolve(waiter, TimetableStartNewDecision.CANCELLED)
            TimetableStartNewDecision.CANCELLED
        }
    }

    /** 用户点了「归档并清空」；batchId 必须仍是当前弹窗。 */
    fun approve(batchId: String): Boolean =
        resolveCurrent(batchId, TimetableStartNewDecision.APPROVED)

    /** 用户点了取消/关闭/Esc/遮罩。 */
    fun deny(batchId: String): Boolean =
        resolveCurrent(batchId, TimetableStartNewDecision.DENIED)

    /** 取消当前请求并让后续请求保持取消（直到 [reset]）；返回被唤醒的在途请求数。 */
    fun cancelAll(reason: String = "cancelled"): Int {
        synchronized(lock) {
            cancelled = true
            lastCancelReason = reason
        }
        val waiter = synchronized(lock) { current }
        val resolved = waiter != null && resolve(waiter, TimetableStartNewDecision.CANCELLED)
        if (!resolved) post { pendingState.value = null }
        return if (resolved) 1 else 0
    }

    /** 清除 [cancelAll] 留下的取消状态；有在途请求时不生效。 */
    fun reset() {
        synchronized(lock) {
            if (current == null) cancelled = false
        }
    }

    /** 应用退出：取消在途请求、拒绝后续请求并关闭内部调度线程。 */
    fun close() {
        cancelAll("closed")
        synchronized(lock) { closed = true }
        if (ownsScheduler) scheduler.shutdownNow()
    }

    fun lastCancelReason(): String? = synchronized(lock) { lastCancelReason }

    private fun resolveCurrent(batchId: String, decision: TimetableStartNewDecision): Boolean {
        val waiter = synchronized(lock) {
            current?.takeIf { it.request.batchId == batchId }
        } ?: return false
        return resolve(waiter, decision)
    }

    private fun resolve(waiter: Waiter, decision: TimetableStartNewDecision): Boolean {
        val future: ScheduledFuture<*>?
        synchronized(lock) {
            if (waiter.decision != null) return false
            waiter.decision = decision
            if (current === waiter) current = null
            future = waiter.timeoutFuture
        }
        future?.cancel(false)
        runCatching {
            post {
                if (pendingState.value?.batchId == waiter.request.batchId) pendingState.value = null
            }
        }
        waiter.latch.countDown()
        return true
    }

    private fun timeoutDelayMs(request: TimetableStartNewRequest): Long {
        val remaining = request.expiresAt - clock()
        return when {
            remaining > 0 -> remaining
            request.expiresAt > request.requestedAt -> 0L
            else -> DEFAULT_TIMEOUT_MS
        }
    }

    companion object {
        const val DEFAULT_TIMEOUT_MS: Long = 90_000L
        const val AWAIT_GRACE_MS: Long = 5_000L
    }
}

// ---------------------------------------------------------------------------
// Compose 弹窗
// ---------------------------------------------------------------------------

/**
 * 「开始新课表（归档并清空）」确认弹窗：深色圆角卡片，默认焦点在「取消」。
 *
 * 明确说明：当前课程会归档到历史课表，然后清空全部课程；日程不受影响；
 * 归档只保存在本机，课程清空与课表设置会同步到已配对设备且设置不重置。
 * Esc/点遮罩/右上角 X 都等于取消。
 */
@Composable
fun TimetableStartNewConfirmDialog(
    request: TimetableStartNewRequest,
    onApprove: () -> Unit,
    onDeny: () -> Unit
) {
    val cancelFocus = remember { FocusRequester() }
    val approveFocus = remember { FocusRequester() }
    val timeFormat = remember { SimpleDateFormat("HH:mm:ss", Locale.getDefault()) }
    val source = request.clientName?.trim()?.takeIf { it.isNotEmpty() }
        ?: when (request.origin) {
            ToolOrigin.AI -> "AI 助手"
            ToolOrigin.MCP -> "MCP 客户端"
        }
    var now by remember { mutableStateOf(System.currentTimeMillis()) }
    val hasDeadline = hasValidDeadline(request.expiresAt, request.requestedAt)
    LaunchedEffect(request.expiresAt, hasDeadline) {
        if (!hasDeadline) return@LaunchedEffect
        while (now < request.expiresAt) {
            delay(1_000)
            now = System.currentTimeMillis()
        }
    }
    val seconds = remainingSeconds(request.expiresAt, now)

    DialogScrim(
        onClose = onDeny,
        initialFocus = cancelFocus,
        firstFocus = cancelFocus,
        lastFocus = approveFocus
    ) {
        Column(
            Modifier.width(560.dp)
                .clip(RoundedCornerShape(24.dp))
                .background(Ink.surface)
                .border(1.dp, Ink.outline, RoundedCornerShape(24.dp))
                .padding(24.dp)
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("开始新课表？", style = AppType.title, color = Ink.ink)
                Spacer(Modifier.weight(1f))
                QIconButton(
                    onClick = onDeny,
                    modifier = Modifier.semantics { contentDescription = "关闭开始新课表确认（不归档）" }
                ) { Glyph(GlyphIcon.CLOSE, Ink.muted, size = 14.dp) }
            }
            Spacer(Modifier.height(8.dp))
            Text(
                "来源：$source · 请求时间 ${timeFormat.format(Date(request.requestedAt))} · " +
                    "批次 ${request.batchId.take(8)}…",
                style = AppType.micro,
                color = Ink.faint,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis
            )
            Spacer(Modifier.height(14.dp))
            Text(
                timetableArchiveSummary(request.courseCount),
                style = AppType.meta,
                color = Ink.ink
            )
            Spacer(Modifier.height(8.dp))
            Box(
                Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp))
                    .background(Ink.surfaceHigh)
                    .border(1.dp, Ink.outline, RoundedCornerShape(12.dp))
                    .padding(12.dp)
            ) {
                Column {
                    timetableArchiveNoticeLines().forEach { line ->
                        Text(line, style = AppType.micro, color = Ink.warning)
                        Spacer(Modifier.height(2.dp))
                    }
                    request.archiveName.takeIf { it.isNotBlank() }?.let { label ->
                        Spacer(Modifier.height(4.dp))
                        Text("归档名称：$label", style = AppType.micro, color = Ink.muted)
                    }
                }
            }
            Spacer(Modifier.height(12.dp))
            Text(
                countdownLabel(seconds, hasDeadline),
                style = AppType.micro,
                color = if (hasDeadline && seconds <= 0) MaterialTheme.colorScheme.error else Ink.muted
            )
            Spacer(Modifier.height(8.dp))
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End,
                verticalAlignment = Alignment.CenterVertically
            ) {
                QButton(
                    text = "取消",
                    role = ButtonRole.Cancel,
                    modifier = Modifier.focusRequester(cancelFocus),
                    onClick = onDeny
                )
                Spacer(Modifier.width(10.dp))
                QButton(
                    text = TIMETABLE_APPROVE_LABEL,
                    role = ButtonRole.DestructiveConfirm,
                    modifier = Modifier.focusRequester(approveFocus),
                    onClick = onApprove
                )
            }
            Spacer(Modifier.height(8.dp))
            Text(
                "只有鼠标点击「$TIMETABLE_APPROVE_LABEL」才会执行；Esc、点遮罩或关闭都表示取消。",
                style = AppType.micro,
                color = Ink.faint
            )
        }
    }
}
