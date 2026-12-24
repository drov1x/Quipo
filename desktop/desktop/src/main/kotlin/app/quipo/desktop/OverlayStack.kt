package app.quipo.desktop

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.focus.FocusRequester

/**
 * 浮层/模态/页面面板的层类别。数值越小越靠上；同层内后打开者优先。
 *
 * 系统原生文件框（AWT FileDialog / JFileChooser）不在这里登记：它由系统模态管理，
 * 应用既无法可靠拦截 Esc，也不应该在它下面继续关层。
 */
enum class OverlayKind(val priority: Int) {
    /** 应用模态：DialogScrim 及其内部的确认/未保存/MCP/AI 确认等。 */
    Modal(0),
    /** 弹出层：右键菜单、窗口系统菜单、日期/时间/番茄时长/批量下拉等。 */
    Popup(1),
    /** 页面内面板：右栏详情/编辑/回收站、视图左栏。 */
    PagePanel(2),
    /** 页面级选择态：多选、批量。 */
    Selection(3)
}

/** 窗口失焦时这一层如何处理。失败安全默认：只有明确无草稿的层才 DISMISS。 */
enum class BlurPolicy { DISMISS, KEEP }

internal fun defaultBlurPolicy(kind: OverlayKind): BlurPolicy = when (kind) {
    OverlayKind.Popup, OverlayKind.Selection -> BlurPolicy.DISMISS
    OverlayKind.PagePanel, OverlayKind.Modal -> BlurPolicy.KEEP
}

internal data class OverlayEntry(
    val id: Long,
    val kind: OverlayKind,
    val label: String,
    val blurPolicy: BlurPolicy,
    val onDismiss: (restoreFocus: Boolean) -> Unit
)

internal class OverlayLayerHandle(
    private val store: OverlayLayerStore,
    private val id: Long
) {
    private var disposed = false

    fun dispose() {
        if (disposed) return
        disposed = true
        store.unregister(id)
    }
}

/**
 * 不依赖 Compose 的纯层栈核心，便于单测优先级、Esc 逐层和窗口失焦批量关闭。
 * 所有回调都在锁外执行，允许回调更新 Compose 状态或注销自身。
 */
internal class OverlayLayerStore {
    private val lock = Any()
    private val entries = mutableListOf<OverlayEntry>()
    private var nextId = 1L
    private var nextSequence = 1L
    private val sequenceById = mutableMapOf<Long, Long>()

    fun register(
        kind: OverlayKind,
        label: String = kind.name,
        blurPolicy: BlurPolicy = defaultBlurPolicy(kind),
        onDismiss: (restoreFocus: Boolean) -> Unit
    ): OverlayLayerHandle {
        val id: Long
        synchronized(lock) {
            id = nextId++
            sequenceById[id] = nextSequence++
            entries += OverlayEntry(id, kind, label, blurPolicy, onDismiss)
        }
        return OverlayLayerHandle(this, id)
    }

    fun unregister(id: Long) {
        synchronized(lock) {
            entries.removeAll { it.id == id }
            sequenceById.remove(id)
        }
    }

    fun top(): OverlayEntry? = synchronized(lock) { topLocked() }

    fun topKind(): OverlayKind? = top()?.kind

    fun contains(kind: OverlayKind): Boolean = synchronized(lock) { entries.any { it.kind == kind } }

    fun size(): Int = synchronized(lock) { entries.size }

    /** 只关闭最上层一个；返回是否确实有层被请求关闭。 */
    fun dismissTop(restoreFocus: Boolean = true): Boolean {
        val entry = top() ?: return false
        entry.onDismiss(restoreFocus)
        return true
    }

    /** 关闭全部弹出层（窗口失焦用），返回请求关闭的数量；不触碰模态/页面面板/选择态。 */
    fun dismissPopups(restoreFocus: Boolean = true): Int {
        val popups = synchronized(lock) {
            entries.filter { it.kind == OverlayKind.Popup }
                .sortedWith(compareByDescending<OverlayEntry> { sequenceById[it.id] ?: 0L })
        }
        // 单个 Popup 回调异常不能阻断其余 Popup；Modal 语义保持不变（模态内下拉仍关）。
        popups.forEach { entry -> runCatching { entry.onDismiss(restoreFocus) } }
        return popups.size
    }

    /**
     * 窗口失焦时按栈顶顺序关闭可关的 PagePanel/Selection；
     * 遇到 KEEP 或 Modal 立即停止，不越过它们去关下层。
     *
     * 回调异常被隔离，后续层仍可处理；回调中登记的新层不在本次快照里。
     */
    fun dismissPageLayersForBlur(restoreFocus: Boolean = false): Int {
        val layers = synchronized(lock) {
            entries.sortedWith(compareBy<OverlayEntry> { it.kind.priority }
                .thenByDescending { sequenceById[it.id] ?: 0L })
        }
        var dismissed = 0
        for (entry in layers) {
            if (entry.kind == OverlayKind.Modal || entry.blurPolicy == BlurPolicy.KEEP) break
            if (entry.kind != OverlayKind.PagePanel && entry.kind != OverlayKind.Selection) continue
            dismissed++
            runCatching { entry.onDismiss(restoreFocus) }
        }
        return dismissed
    }

    /** 关闭所有登记的层（仅测试/彻底重置用；窗口失焦不用它）。 */
    fun dismissAll(restoreFocus: Boolean = true): Int {
        val all = synchronized(lock) {
            entries.sortedWith(compareBy<OverlayEntry> { it.kind.priority }
                .thenByDescending { sequenceById[it.id] ?: 0L })
        }
        all.forEach { it.onDismiss(restoreFocus) }
        return all.size
    }

    fun labelsInPriorityOrder(): List<String> = synchronized(lock) {
        entries.sortedWith(compareBy<OverlayEntry> { it.kind.priority }
            .thenByDescending { sequenceById[it.id] ?: 0L })
            .map { it.label }
    }

    private fun topLocked(): OverlayEntry? =
        entries.minWithOrNull(
            compareBy<OverlayEntry> { it.kind.priority }
                .thenByDescending { sequenceById[it.id] ?: 0L }
        )
}

/** 整个主窗口共享的层栈。只在 AWT/Compose 的 UI 线程读写。 */
internal object OverlayStack {
    private val store = OverlayLayerStore()

    fun register(
        kind: OverlayKind,
        label: String = kind.name,
        blurPolicy: BlurPolicy = defaultBlurPolicy(kind),
        onDismiss: (restoreFocus: Boolean) -> Unit
    ): OverlayLayerHandle =
        store.register(kind, label, blurPolicy, onDismiss)

    fun topKind(): OverlayKind? = store.topKind()

    fun contains(kind: OverlayKind): Boolean = store.contains(kind)

    fun dismissTop(restoreFocus: Boolean = true): Boolean = store.dismissTop(restoreFocus)

    fun dismissPopups(restoreFocus: Boolean = true): Int = store.dismissPopups(restoreFocus)

    fun dismissPageLayersForBlur(restoreFocus: Boolean = false): Int =
        store.dismissPageLayersForBlur(restoreFocus)

    fun size(): Int = store.size()
}

/**
 * 在可组合项存在期间登记一层。active=false 时不登记；状态变化会通过
 * DisposableEffect 自动注销，避免已关闭的弹层继续吃 Esc。
 */
@Composable
fun OverlayLayerEffect(
    key: Any?,
    kind: OverlayKind,
    active: Boolean = true,
    label: String = kind.name,
    blurPolicy: BlurPolicy = defaultBlurPolicy(kind),
    returnFocus: FocusRequester? = null,
    onDismiss: (restoreFocus: Boolean) -> Unit
) {
    val latestDismiss by rememberUpdatedState(onDismiss)
    DisposableEffect(key, kind, active, label, blurPolicy, returnFocus) {
        if (!active) {
            onDispose { }
        } else {
            val handle = OverlayStack.register(kind, label, blurPolicy) { restoreFocus ->
                // 只有失焦关闭才记待归还；用户主动 Esc/点遮罩保持原行为。
                if (!restoreFocus) FocusReturn.schedule(returnFocus)
                latestDismiss(restoreFocus)
            }
            onDispose { handle.dispose() }
        }
    }
}

/** 请求焦点，但 requester 已离开组合/无目标时静默失败，不让关闭路径中断。 */
internal fun FocusRequester?.requestFocusSafely() {
    if (this == null) return
    runCatching { requestFocus() }
}
