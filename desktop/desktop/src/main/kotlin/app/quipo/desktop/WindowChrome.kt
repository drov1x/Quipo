package app.quipo.desktop

import androidx.compose.foundation.background
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.TooltipArea
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.ui.draw.clip
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.awt.ComposeWindow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import app.quipo.core.Store
import java.awt.Cursor
import java.awt.Frame
import java.awt.GraphicsEnvironment
import java.awt.MouseInfo
import java.awt.Point
import java.awt.Rectangle
import java.awt.event.WindowEvent
import kotlin.math.roundToInt

/**
 * 无系统标题栏窗口的“窗口能力”：拖动、最大化/还原、最小化、关闭。
 * 由 App 创建一次，标题区拖动和右上角窗口按钮共用。
 */
class WindowChromeController(val window: ComposeWindow) {
    var maximized by mutableStateOf(false)
        private set
    private var restoreBounds: Rectangle? = null
    private var snapRestoreBounds: Rectangle? = null
    private var suppressPersist = false

    /** 由 App 注入；用于窗口状态的持久化。 */
    var persistentStore: Store? = null

    fun saveState() {
        if (suppressPersist) return
        val store = persistentStore ?: return
        if (maximized) {
            store.setMeta("window_max", "1")
            restoreBounds?.let {
                store.setMeta("window_bounds", "${it.x},${it.y},${it.width},${it.height}")
            }
        } else {
            store.setMeta("window_max", "0")
            val b = window.bounds
            store.setMeta("window_bounds", "${b.x},${b.y},${b.width},${b.height}")
        }
    }

    /** 启动时恢复上次的位置/大小/最大化；位置不可见时夹回可见屏幕。 */
    fun restoreState() {
        val store = persistentStore ?: return
        val saved = store.getMeta("window_bounds")?.split(",")
            ?.mapNotNull { it.trim().toIntOrNull() }
        if (saved?.size == 4) {
            val rect = clampToScreens(
                Rectangle(saved[0], saved[1], saved[2].coerceAtLeast(640), saved[3].coerceAtLeast(480))
            )
            suppressPersist = true
            runCatching { window.setBounds(rect) }
            suppressPersist = false
        }
        if (store.getMeta("window_max") == "1") maximize()
    }

    private fun clampToScreens(r: Rectangle): Rectangle {
        val env = GraphicsEnvironment.getLocalGraphicsEnvironment()
        val screens = env.screenDevices.map { it.defaultConfiguration.bounds }
        val union = screens.reduceOrNull { a, b -> a.union(b) } ?: return r
        val w = r.width.coerceAtMost(union.width)
        val h = r.height.coerceAtMost(union.height)
        val x = r.x.coerceIn(union.x, union.x + union.width - w)
        // 至少留 80px 标题区可见，避免窗口跑到屏幕上方拖不回来
        val y = r.y.coerceIn(union.y, union.y + union.height - 80)
        return Rectangle(x, y, w, h)
    }

    private fun workAreaAt(point: Point): Rectangle {
        val env = GraphicsEnvironment.getLocalGraphicsEnvironment()
        val device = env.screenDevices.firstOrNull {
            it.defaultConfiguration.bounds.contains(point)
        } ?: env.defaultScreenDevice
        val bounds = device.defaultConfiguration.bounds
        val insets = java.awt.Toolkit.getDefaultToolkit().getScreenInsets(device.defaultConfiguration)
        return Rectangle(
            bounds.x + insets.left,
            bounds.y + insets.top,
            bounds.width - insets.left - insets.right,
            bounds.height - insets.top - insets.bottom
        )
    }

    fun toggle() {
        if (maximized) restore() else maximize()
    }

    fun maximize(target: Rectangle? = null) {
        if (maximized) return
        restoreBounds = window.bounds
        // 用系统可用区域（自动避开任务栏），而不是整块屏幕
        val area = target ?: GraphicsEnvironment.getLocalGraphicsEnvironment().maximumWindowBounds
        suppressPersist = true
        window.setBounds(area)
        suppressPersist = false
        maximized = true
        snapRestoreBounds = null
        saveState()
    }

    fun restore() {
        restoreBounds?.let {
            suppressPersist = true
            window.setBounds(it)
            suppressPersist = false
        }
        maximized = false
        restoreBounds = null
        saveState()
    }

    /**
     * 最大化窗口拖动时：先还原到之前大小，并让指针落在标题栏的相对位置，
     * 这样窗口不会先跳到旧位置再跟鼠标。
     */
    fun restoreFollowingMouse(pointer: Point, ratioX: Float) {
        if (!maximized) return
        val target = restoreBounds
        val w = target?.width ?: window.width
        val h = target?.height ?: window.height
        suppressPersist = true
        window.setBounds(pointer.x - (w * ratioX).roundToInt(), pointer.y - 18, w, h)
        suppressPersist = false
        maximized = false
        restoreBounds = null
        saveState()
    }

    /** 拖到屏幕左/右边缘贴半边，顶部边缘最大化。 */
    fun snapIfNearEdge() {
        val pointer = MouseInfo.getPointerInfo()?.location ?: return
        val area = workAreaAt(pointer)
        val edge = 10
        when {
            pointer.y <= area.y + edge -> if (!maximized) maximize(area)
            pointer.x <= area.x + edge -> {
                suppressPersist = true
                window.setBounds(area.x, area.y, area.width / 2, area.height)
                suppressPersist = false
                if (maximized) { maximized = false; restoreBounds = null }
                snapRestoreBounds = Rectangle(area.x, area.y, area.width / 2, area.height)
                saveState()
            }
            pointer.x >= area.x + area.width - 1 - edge -> {
                suppressPersist = true
                window.setBounds(area.x + area.width / 2, area.y, area.width / 2, area.height)
                suppressPersist = false
                if (maximized) { maximized = false; restoreBounds = null }
                snapRestoreBounds = Rectangle(area.x + area.width / 2, area.y, area.width / 2, area.height)
                saveState()
            }
        }
    }

    fun snapLeft() = snapHalf(left = true)

    fun snapRight() = snapHalf(left = false)

    private fun snapHalf(left: Boolean) {
        val center = Point(window.x + window.width / 2, window.y + window.height / 2)
        val area = workAreaAt(center)
        val w = area.width / 2
        suppressPersist = true
        window.setBounds(if (left) area.x else area.x + w, area.y, w, area.height)
        suppressPersist = false
        if (maximized) { maximized = false; restoreBounds = null }
        saveState()
    }

    fun maximizeCurrentScreen() {
        val center = Point(window.x + window.width / 2, window.y + window.height / 2)
        val area = workAreaAt(center)
        if (maximized) restore() else maximize(area)
    }

    fun minimize() {
        // 先显式收层，再隐藏窗口；不依赖 WINDOW_LOST_FOCUS/ICONIFIED 的派发时机。
        WindowHideHooks.onBeforeHide?.invoke()
        window.isVisible = false
        window.setExtendedState(Frame.ICONIFIED)
        window.isVisible = true
    }

    fun close() {
        window.dispatchEvent(WindowEvent(window, WindowEvent.WINDOW_CLOSING))
    }
}

/** 给标题区加“按住拖动窗口 + 双击最大化”，不占布局。 */
fun Modifier.windowDrag(chrome: WindowChromeController): Modifier = this
    .pointerHoverIcon(PointerIcon(Cursor(Cursor.DEFAULT_CURSOR)))
    .pointerInput(Unit) {
        var lastScreen: Point? = null
        detectDragGestures(
            onDragStart = {
                val now = MouseInfo.getPointerInfo()?.location
                if (now != null && chrome.maximized) {
                    val ratio = ((now.x - chrome.window.x).toFloat() / chrome.window.width.coerceAtLeast(1))
                        .coerceIn(0f, 1f)
                    chrome.restoreFollowingMouse(now, ratio)
                }
                lastScreen = MouseInfo.getPointerInfo()?.location
            },
            onDrag = { change, _ ->
                change.consume()
                val now = MouseInfo.getPointerInfo()?.location ?: return@detectDragGestures
                val last = lastScreen ?: now
                chrome.window.setLocation(
                    chrome.window.x + (now.x - last.x),
                    chrome.window.y + (now.y - last.y)
                )
                lastScreen = now
            },
            onDragEnd = {
                lastScreen = null
                chrome.snapIfNearEdge()
                chrome.saveState()
            },
            onDragCancel = { lastScreen = null }
        )
    }
    .pointerInput(Unit) {
        detectTapGestures(onDoubleTap = { chrome.toggle() })
    }

/**
 * 右上角的窗口按钮组：设置 + 最小化 + 最大化/还原 + 关闭。
 * 设置放在最小化左边，和系统习惯一致。
 */
@Composable
fun WindowControls(
    chrome: WindowChromeController,
    onSettings: () -> Unit,
    modifier: Modifier = Modifier
) {
    Row(
        modifier,
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(2.dp)
    ) {
        ChromeButton(GlyphIcon.GEAR, "设置", onClick = onSettings)
        ChromeButton(GlyphIcon.MINIMIZE, "最小化", onClick = chrome::minimize)
        ChromeButton(
            if (chrome.maximized) GlyphIcon.RESTORE else GlyphIcon.MAXIMIZE,
            if (chrome.maximized) "还原" else "最大化",
            onClick = chrome::toggle
        )
        ChromeButton(GlyphIcon.CLOSE, "关闭", danger = true, onClick = chrome::close)
    }
}

@Composable
@OptIn(ExperimentalFoundationApi::class)
private fun ChromeButton(
    icon: GlyphIcon,
    label: String,
    danger: Boolean = false,
    onClick: () -> Unit
) {
    val source = remember { MutableInteractionSource() }
    val hovered by source.collectIsHoveredAsState()
    val focused by source.collectIsFocusedAsState()
    val metrics = ButtonTokens.metrics(ButtonRole.WindowChrome)
    TooltipArea(
        tooltip = {
            Box(
                Modifier.background(Ink.surfaceHigh, RoundedCornerShape(6.dp))
                    .border(1.dp, Ink.outline, RoundedCornerShape(6.dp))
                    .padding(horizontal = 8.dp, vertical = 4.dp)
            ) { Text(label, style = AppType.micro, color = Ink.ink) }
        },
        delayMillis = 450
    ) {
        Box(
            Modifier.width(metrics.width ?: 44.dp).height(metrics.height)
                .focusRing(
                    focused,
                    MaterialTheme.colorScheme.primary,
                    metrics.radius,
                    1.dp,
                    1.dp
                )
                .clip(RoundedCornerShape(metrics.radius))
                .background(
                    when {
                        hovered && danger -> Ink.danger
                        hovered -> Ink.ink.copy(alpha = 0.08f)
                        else -> Color.Transparent
                    }
                )
                .hoverable(source)
                .semantics {
                    contentDescription = label
                    role = Role.Button
                }
                .trackInteractiveFocus()
                .clickable(interactionSource = source, indication = null, onClick = onClick),
            contentAlignment = Alignment.Center
        ) {
            Glyph(
                icon,
                when {
                    hovered && danger -> readableTextOn(Ink.danger)
                    hovered -> Ink.ink
                    else -> Ink.muted
                },
                size = 13.dp,
                strokeWidth = 1.4.dp
            )
        }
    }
}

/**
 * 无边框窗口的缩放热区：四条边 + 四个角。
 * 拖动时按增量调用 setBounds，并保证不小于最小尺寸。
 */
@Composable
fun WindowResizeFrame(window: java.awt.Window) {
    Box(Modifier.fillMaxSize()) {
        ResizeHandle(window, Alignment.TopCenter, Modifier.fillMaxWidth().height(8.dp), Cursor.N_RESIZE_CURSOR, 0, -1)
        ResizeHandle(window, Alignment.BottomCenter, Modifier.fillMaxWidth().height(8.dp), Cursor.S_RESIZE_CURSOR, 0, 1)
        ResizeHandle(window, Alignment.CenterStart, Modifier.fillMaxHeight().width(8.dp), Cursor.W_RESIZE_CURSOR, -1, 0)
        ResizeHandle(window, Alignment.CenterEnd, Modifier.fillMaxHeight().width(8.dp), Cursor.E_RESIZE_CURSOR, 1, 0)
        ResizeHandle(window, Alignment.TopStart, Modifier.size(14.dp), Cursor.NW_RESIZE_CURSOR, -1, -1)
        ResizeHandle(window, Alignment.TopEnd, Modifier.size(14.dp), Cursor.NE_RESIZE_CURSOR, 1, -1)
        ResizeHandle(window, Alignment.BottomStart, Modifier.size(14.dp), Cursor.SW_RESIZE_CURSOR, -1, 1)
        ResizeHandle(window, Alignment.BottomEnd, Modifier.size(14.dp), Cursor.SE_RESIZE_CURSOR, 1, 1)
    }
}

@Composable
private fun BoxScope.ResizeHandle(
    window: java.awt.Window,
    alignment: Alignment,
    modifier: Modifier,
    cursor: Int,
    ax: Int,
    ay: Int
) {
    Box(
        modifier.align(alignment)
            .pointerHoverIcon(PointerIcon(Cursor(cursor)))
            .pointerInput(ax, ay) {
                detectDragGestures { change, drag ->
                    change.consume()
                    resizeBy(window, ax, ay, drag.x.roundToInt(), drag.y.roundToInt())
                }
            }
    )
}

private fun resizeBy(window: java.awt.Window, ax: Int, ay: Int, dx: Int, dy: Int) {
    if (dx == 0 && dy == 0) return
    val minW = window.minimumSize.width.coerceAtLeast(640)
    val minH = window.minimumSize.height.coerceAtLeast(480)
    var x = window.x
    var y = window.y
    var w = window.width
    var h = window.height
    if (ax < 0) {
        val nw = (w - dx).coerceAtLeast(minW)
        x += w - nw
        w = nw
    } else if (ax > 0) {
        w = (w + dx).coerceAtLeast(minW)
    }
    if (ay < 0) {
        val nh = (h - dy).coerceAtLeast(minH)
        y += h - nh
        h = nh
    } else if (ay > 0) {
        h = (h + dy).coerceAtLeast(minH)
    }
    window.setBounds(x, y, w, h)
}
