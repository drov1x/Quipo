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
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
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
import app.quipo.mcp.tools.DeleteConfirmItem
import app.quipo.mcp.tools.DeleteConfirmRequest
import app.quipo.mcp.tools.DeleteDecision
import app.quipo.mcp.tools.DeleteKind
import app.quipo.mcp.protocol.ToolOrigin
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
 * 桌面确认框展示的删除项类型；与 MCP 统一删除队列的 kind 一一对应。
 *
 * UI 只消费桌面自己的展示模型（[DeleteConfirmView]），由 `DeleteConfirmRequest` 映射而来：
 * 后端 DTO 再变化也只改映射，不动弹窗/控制器/测试。
 */
enum class DeleteItemKind(val label: String, val icon: GlyphIcon) {
    TASK("任务", GlyphIcon.AGENDA),
    LIST("清单", GlyphIcon.TRAY),
    MEMO("备忘", GlyphIcon.MEMO),
    HABIT("习惯", GlyphIcon.CHECK_CIRCLE),
    COURSE("课程", GlyphIcon.TIMETABLE),
    TIMETABLE_ARCHIVE("历史课表", GlyphIcon.BACK7)
}

/** 确认框里的单项：类型 + 标题 + 副标题 + 来源，全部是可展示的白名单字段。 */
data class DeleteItemView(
    val id: String,
    val kind: DeleteItemKind,
    val title: String,
    val subtitle: String,
    val source: String? = null,
    val exists: Boolean = true,
    val missingReason: String? = null,
    /** 重复系列/有重复历史：确认框要提示“全部重复记录一并处理、可恢复”。 */
    val repeatHistory: Boolean = false,
    /** 任务的子任务数（0 不显示提示）。 */
    val subtaskCount: Int = 0
)

/** 一次确认请求的桌面展示模型。 */
data class DeleteConfirmView(
    val batchId: String,
    val items: List<DeleteItemView>,
    val requestedAt: Long,
    val expiresAt: Long,
    val mode: String? = null
) {
    val title: String get() = "删除 ${items.size} 项？"

    val approveLabel: String get() = "删除 ${items.size} 项"

    val missingCount: Int get() = items.count { !it.exists }

    /** 本批是否有重复系列任务（决定是否追加“全部重复记录一并删除”的警示）。 */
    val hasRepeatHistory: Boolean get() = items.any { it.exists && it.repeatHistory }

    /** 混合批次里不同来源去重展示；没有来源时按 AI 客户端处理。 */
    val sourceLabel: String
        get() = items.mapNotNull { it.source?.trim()?.takeIf(String::isNotEmpty) }
            .distinct()
            .joinToString("、")
            .ifEmpty { "AI 客户端" }
            .take(120)

    /** 按类型分组，顺序固定（任务→清单→备忘→习惯→课程→历史课表）。 */
    val groups: List<Pair<DeleteItemKind, List<DeleteItemView>>>
        get() = DeleteItemKind.values().mapNotNull { kind ->
            items.filter { it.kind == kind }.takeIf { it.isNotEmpty() }?.let { kind to it }
        }
}

/** 当前后端 DTO → 桌面展示模型。 */
fun DeleteConfirmItem.toView(): DeleteItemView {
    val kindLabel = when (kind) {
        DeleteKind.TASK -> DeleteItemKind.TASK
        DeleteKind.LIST -> DeleteItemKind.LIST
        DeleteKind.MEMO -> DeleteItemKind.MEMO
        DeleteKind.HABIT -> DeleteItemKind.HABIT
        DeleteKind.COURSE -> DeleteItemKind.COURSE
        DeleteKind.TIMETABLE_ARCHIVE -> DeleteItemKind.TIMETABLE_ARCHIVE
    }
    val subtitleText = when {
        // 清单以任务数为准：空清单可以删，非空会被拒绝。
        kind == DeleteKind.LIST && taskCount != null ->
            if (taskCount == 0) "空清单" else "仍有 $taskCount 个任务"

        else -> subtitle?.take(160)?.takeIf { it.isNotBlank() } ?: ""
    }
    return DeleteItemView(
        id = id,
        kind = kindLabel,
        title = title,
        subtitle = subtitleText,
        source = clientName?.trim()?.takeIf { it.isNotEmpty() }
            ?: when (origin) {
                ToolOrigin.AI -> "AI 助手"
                ToolOrigin.MCP -> "MCP 客户端"
            },
        exists = exists,
        missingReason = missingReason,
        subtaskCount = subtaskCount,
        repeatHistory = repeatHistory
    )
}

fun DeleteConfirmRequest.toView(): DeleteConfirmView = DeleteConfirmView(
    batchId = batchId,
    items = items.map { it.toView() },
    requestedAt = requestedAt,
    expiresAt = expiresAt,
    mode = mode
)

/**
 * 批量删除确认的桌面控制器：MCP 工作线程调用 [request] 后阻塞等待，
 * Compose 弹窗（[McpDeleteConfirmDialog]）读取 [pending] 并调用 [approve]/[deny]。
 *
 * 线程模型：
 * - [request] 来自 MCP HTTP 工作线程；它绝不持 Store 锁，也不直接改 Compose 状态。
 * - Compose 状态只通过 [post]（默认 `SwingUtilities.invokeLater`）更新。
 * - 同一时间只处理一个请求；coordinator 本身串行，若意外并发，后到者直接返回
 *   [DeleteDecision.CANCELLED]，不会排队堆积弹窗。
 *
 * 超时/取消：
 * - 按 [DeleteConfirmRequest.expiresAt] 调度超时（缺失/非法时用 [DEFAULT_TIMEOUT_MS]），
 *   到期返回 [DeleteDecision.TIMEOUT] 并清空弹窗。
 * - [cancelAll] 让当前请求返回 [DeleteDecision.CANCELLED]；在 [reset] 之前的新请求也直接
 *   CANCELLED（应用退出、关闭 MCP、切只读、重置 token 时使用）。
 * - 只有用户点击危险按钮才会返回 [DeleteDecision.APPROVED]；控制器自身不删除任何数据。
 */
class McpDeleteUiController(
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
            Thread(runnable, "mcp-delete-confirm").apply { isDaemon = true }
        }

    private val lock = Any()
    private var current: Waiter? = null
    private var cancelled = false
    private var closed = false
    private var lastCancelReason: String? = null

    // 只在 UI 线程（post 内）写；worker 线程只读不到它，也不会直接写。
    private val pendingState = mutableStateOf<DeleteConfirmView?>(null)

    /** 当前待确认请求；Compose 直接读它显示弹窗。 */
    val pending: State<DeleteConfirmView?> get() = pendingState

    private class Waiter(val request: DeleteConfirmRequest) {
        val latch = CountDownLatch(1)

        @Volatile
        var decision: DeleteDecision? = null

        @Volatile
        var timeoutFuture: ScheduledFuture<*>? = null
    }

    /**
     * 发布一个确认请求并阻塞，直到用户决定、超时或被 [cancelAll] 取消。
     *
     * 返回 APPROVED 只表示用户点了危险按钮；实际删除仍由 coordinator 的 deletePort 执行。
     */
    fun request(request: DeleteConfirmRequest): DeleteDecision {
        if (request.items.isEmpty()) return DeleteDecision.DENIED

        val waiter: Waiter
        synchronized(lock) {
            if (closed || cancelled) return DeleteDecision.CANCELLED
            if (current != null) return DeleteDecision.CANCELLED
            waiter = Waiter(request)
            current = waiter
        }

        val delayMs = timeoutDelayMs(request)
        waiter.timeoutFuture = runCatching {
            scheduler.schedule({ resolve(waiter, DeleteDecision.TIMEOUT) }, delayMs, TimeUnit.MILLISECONDS)
        }.getOrNull()
        if (waiter.timeoutFuture == null) {
            // 调度器不可用也不能永久挂起：立即按超时处理。
            resolve(waiter, DeleteDecision.TIMEOUT)
        }

        // 弹窗展示与置前都回到 UI 线程；取消后迟到的 post 不会再显示。
        post {
            val stillCurrent = synchronized(lock) { current === waiter }
            if (stillCurrent) {
            pendingState.value = request.toView()
                runCatching { raiseWindow() }
            }
        }

        return try {
            if (!waiter.latch.await(delayMs + AWAIT_GRACE_MS, TimeUnit.MILLISECONDS)) {
                resolve(waiter, DeleteDecision.TIMEOUT)
            }
            waiter.decision ?: DeleteDecision.TIMEOUT
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            resolve(waiter, DeleteDecision.CANCELLED)
            DeleteDecision.CANCELLED
        }
    }

    /** 用户点了「删除 N 项」；batchId 必须仍是当前弹窗，避免陈旧点击误批新请求。 */
    fun approve(batchId: String): Boolean =
        resolveCurrent(batchId, DeleteDecision.APPROVED)

    /** 用户点了取消/关闭/Esc/遮罩。 */
    fun deny(batchId: String): Boolean =
        resolveCurrent(batchId, DeleteDecision.DENIED)

    /**
     * 取消当前请求并让后续请求也保持取消状态（直到 [reset]）。
     *
     * @return 被唤醒的在途请求数（0 或 1）。
     */
    fun cancelAll(reason: String = "cancelled"): Int {
        synchronized(lock) {
            cancelled = true
            lastCancelReason = reason
        }
        val waiter = synchronized(lock) { current }
        val resolved = waiter != null && resolve(waiter, DeleteDecision.CANCELLED)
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

    /** 供测试/日志读取的最近取消原因（不参与授权）。 */
    fun lastCancelReason(): String? = synchronized(lock) { lastCancelReason }

    // ------------------------------------------------------------------
    // 内部
    // ------------------------------------------------------------------

    private fun resolveCurrent(batchId: String, decision: DeleteDecision): Boolean {
        val waiter = synchronized(lock) {
            current?.takeIf { it.request.batchId == batchId }
        } ?: return false
        return resolve(waiter, decision)
    }

    private fun resolve(waiter: Waiter, decision: DeleteDecision): Boolean {
        val future: ScheduledFuture<*>?
        synchronized(lock) {
            if (waiter.decision != null) return false
            waiter.decision = decision
            if (current === waiter) current = null
            future = waiter.timeoutFuture
        }
        future?.cancel(false)
        // 先清 UI 再唤醒等待线程，保证 request 返回时状态已一致；post 失败也必须唤醒。
        runCatching {
            post {
                if (pendingState.value?.batchId == waiter.request.batchId) pendingState.value = null
            }
        }
        waiter.latch.countDown()
        return true
    }

    private fun timeoutDelayMs(request: DeleteConfirmRequest): Long {
        val remaining = request.expiresAt - clock()
        return when {
            remaining > 0 -> remaining
            // expiresAt 在请求生成时就是 now+90s；已过期说明请求在队列里放久了，立即超时。
            request.expiresAt > request.requestedAt -> 0L
            else -> DEFAULT_TIMEOUT_MS
        }
    }

    companion object {
        const val DEFAULT_TIMEOUT_MS: Long = 90_000L

        /** 即使调度器失效，等待线程也会在超时后最多再等这么久就返回 TIMEOUT。 */
        const val AWAIT_GRACE_MS: Long = 5_000L
    }
}

// ---------------------------------------------------------------------------
// Compose 弹窗
// ---------------------------------------------------------------------------

/**
 * 批量删除确认弹窗（最上层全屏遮罩）。
 *
 * 只展示 [DeleteConfirmRequest] 的白名单字段；标题/清单名来自同步设备，是不可信文本，
 * 只作为只读引用展示，绝不进入按钮文案或确认逻辑。
 *
 * 默认焦点在「取消」：Enter 不会直接批准；Esc/点遮罩/右上角 X 都等于拒绝。
 */
@Composable
fun McpDeleteConfirmDialog(
    request: DeleteConfirmView,
    onApprove: () -> Unit,
    onDeny: () -> Unit
) {
    val cancelFocus = remember { FocusRequester() }
    val approveFocus = remember { FocusRequester() }
    val timeFormat = remember { SimpleDateFormat("HH:mm:ss", Locale.getDefault()) }
    val errorColor = MaterialTheme.colorScheme.error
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
            Modifier.width(700.dp).heightIn(max = 720.dp)
                .clip(RoundedCornerShape(24.dp))
                .background(Ink.surface).border(1.dp, Ink.outline, RoundedCornerShape(24.dp))
                .padding(24.dp)
                .verticalScroll(rememberScrollState())
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    request.title,
                    style = AppType.title,
                    color = Ink.ink
                )
                Spacer(Modifier.weight(1f))
                QIconButton(
                    onClick = onDeny,
                    modifier = Modifier.semantics { contentDescription = "关闭删除确认（不删除）" }
                ) { Glyph(GlyphIcon.CLOSE, Ink.muted, size = 14.dp) }
            }
            Spacer(Modifier.height(8.dp))

            val batchShort = request.batchId.take(8)
            Text(
                "来源：${request.sourceLabel} · 批次 $batchShort… · " +
                    "请求时间 ${timeFormat.format(Date(request.requestedAt))}",
                style = AppType.micro,
                color = Ink.faint,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis
            )

            Spacer(Modifier.height(12.dp))
            Box(
                Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp))
                    .background(Ink.surfaceHigh)
                    .border(1.dp, Ink.outline, RoundedCornerShape(12.dp))
                    .padding(12.dp)
            ) {
                Column {
                    deleteNoticeLines(request.items.map { it.kind }.toSet()).forEach { line ->
                        Text(line, style = AppType.micro, color = Ink.warning)
                    }
                    Spacer(Modifier.height(3.dp))
                    Text(
                        "请逐项确认后再点击「删除」。",
                        style = AppType.micro,
                        color = Ink.warning
                    )
                }
            }

            val missing = request.missingCount
            if (missing > 0) {
                Spacer(Modifier.height(8.dp))
                Text(
                    "其中 $missing 项已不存在或已删除，不会重复删除。",
                    style = AppType.micro,
                    color = Ink.muted
                )
            }

            Spacer(Modifier.height(12.dp))
            request.groups.forEach { (kind, items) ->
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Glyph(kind.icon, Ink.muted, size = 13.dp)
                    Spacer(Modifier.width(5.dp))
                    Text(
                        "${kind.label} · ${items.size} 项",
                        style = AppType.micro,
                        color = Ink.muted
                    )
                }
                Spacer(Modifier.height(4.dp))
                items.forEach { item ->
                    DeleteConfirmRow(item, errorColor)
                    Spacer(Modifier.height(8.dp))
                }
            }

            Spacer(Modifier.height(12.dp))
            Text(
                countdownLabel(seconds, hasDeadline),
                style = AppType.micro,
                color = if (hasDeadline && seconds <= 0) errorColor else Ink.muted
            )
            Spacer(Modifier.height(8.dp))
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End,
                verticalAlignment = Alignment.CenterVertically
            ) {
                QButton(
                    text = "全部不删 / 取消",
                    role = ButtonRole.Cancel,
                    modifier = Modifier.focusRequester(cancelFocus),
                    onClick = onDeny
                )
                Spacer(Modifier.width(10.dp))
                QButton(
                    text = request.approveLabel,
                    role = ButtonRole.DestructiveConfirm,
                    modifier = Modifier.focusRequester(approveFocus),
                    onClick = onApprove
                )
            }
            Spacer(Modifier.height(8.dp))
            Text(
                "只有鼠标点击「删除」才会执行；Esc、点遮罩或关闭都表示不删除。",
                style = AppType.micro,
                color = Ink.faint
            )
        }
    }
}

@Composable
private fun DeleteConfirmRow(
    item: DeleteItemView,
    errorColor: Color
) {
    Column(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp))
            .background(Ink.surfaceHigh)
            .border(1.dp, Ink.outline, RoundedCornerShape(12.dp))
            .padding(12.dp)
    ) {
        // 不可信标题：只读引用样式，不点击、不进入按钮文案。
        Text(
            "“${item.title.take(200)}${if (item.title.length > 200) "…" else ""}”",
            style = AppType.rowTitle,
            color = Ink.ink,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis
        )
        Spacer(Modifier.height(4.dp))
        Text(
            item.subtitle,
            style = AppType.micro,
            color = Ink.muted,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis
        )
        Spacer(Modifier.height(4.dp))
        if (item.exists) {
            Text("状态：正常（将删除）", style = AppType.micro, color = Ink.success)
            if (item.repeatHistory) {
                Text(
                    deleteRepeatItemText(),
                    style = AppType.micro,
                    color = errorColor
                )
            }
            if (item.subtaskCount > 0) {
                Text(
                    deleteSubtaskItemText(item.subtaskCount),
                    style = AppType.micro,
                    color = errorColor
                )
            }
            if (item.kind != DeleteItemKind.TASK) {
                Text(
                    deleteNonTaskItemText(item.kind),
                    style = AppType.micro,
                    color = errorColor
                )
            }
        } else {
            Text(
                when (item.missingReason) {
                    "already_deleted" -> "状态：已删除（不会重复删除）"
                    else -> "状态：已不存在（不会重复删除）"
                },
                style = AppType.micro,
                color = errorColor
            )
        }
    }
}
