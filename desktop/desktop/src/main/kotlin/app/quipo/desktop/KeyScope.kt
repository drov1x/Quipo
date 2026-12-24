package app.quipo.desktop

import java.awt.event.KeyEvent

/**
 * 全局 AWT 快捷键只有在事件确实属于主窗口时才处理。
 *
 * `activeWindow` 过滤 JFileChooser/托盘菜单/提醒卡等子窗口；事件源再过滤一次，
 * 防止 activeWindow 与事件来源短暂不一致时误操作主窗口。
 */
internal fun shouldHandleGlobalKey(
    activeWindowIsMain: Boolean,
    eventSourceIsMain: Boolean
): Boolean = activeWindowIsMain && eventSourceIsMain

/** 事件源必须是主窗口本身或它的子组件；JFileChooser/托盘 JWindow/提醒卡都返回 false。 */
internal fun keyEventSourceIsMainWindow(event: KeyEvent, mainWindow: java.awt.Window): Boolean {
    val source = event.source as? java.awt.Component ?: return false
    val sourceWindow = if (source is java.awt.Window) {
        source
    } else {
        javax.swing.SwingUtilities.getWindowAncestor(source)
    }
    return sourceWindow === mainWindow
}

/**
 * Space/Enter 是按钮、菜单项、开关等 Compose 控件的标准激活键。
 * 只要当前有可交互控件或文本输入持有焦点，AWT 全局快捷键就必须让路。
 */
internal fun shouldYieldSingleKeyToCompose(
    interactiveFocus: Boolean,
    textInputFocus: Boolean
): Boolean = interactiveFocus || textInputFocus

/** WindowStateListener 的 newState 是否表示最小化。 */
internal fun isIconifiedWindowState(newState: Int): Boolean =
    (newState and java.awt.Frame.ICONIFIED) != 0

/** 课表面板已登记进层栈时，不再走 Main 的 TIMETABLE 特殊 Esc 分支，避免双调用。 */
internal fun shouldUseTimetableEscFallback(
    handlerPresent: Boolean,
    overlayTop: OverlayKind?
): Boolean = handlerPresent && overlayTop == null

/**
 * 窗口失焦时日程右栏的保留策略：编辑器始终 KEEP；只读详情若正在输入子任务/
 * 备注也 KEEP（不丢半截文本）；其余只读面板 DISMISS。
 */
internal fun rightPanelBlurPolicy(
    isEditor: Boolean,
    isDetail: Boolean,
    textInputActive: Boolean
): BlurPolicy = if (isEditor || (isDetail && textInputActive)) {
    BlurPolicy.KEEP
} else {
    BlurPolicy.DISMISS
}

/**
 * Alt+Space 打开窗口菜单后，Space 的 key-up（以及按住产生的重复 key-down）
 * 会落到刚获得焦点的首项上。这个门闩把本次 Space 的剩余事件吞掉。
 */
internal class AltSpaceMenuGate {
    private var armed = false

    fun arm() {
        armed = true
    }

    fun disarm() {
        armed = false
    }

    fun isArmed(): Boolean = armed

    fun consume(keyCode: Int, eventId: Int): Boolean {
        if (!armed) return false
        if (keyCode != KeyEvent.VK_SPACE) {
            // 用户已经按了别的键：这次 Alt+Space 的手势结束，不再吞未来的 Space。
            if (eventId == KeyEvent.KEY_PRESSED) armed = false
            return false
        }
        return when (eventId) {
            KeyEvent.KEY_PRESSED -> true
            KeyEvent.KEY_RELEASED -> {
                armed = false
                true
            }
            else -> false
        }
    }
}

/** 失焦/隐藏时的最小清理策略：只收瞬态 UI，不丢输入、不关有草稿的页面面板。 */
internal data class WindowBlurPolicy(
    val dismissPopups: Boolean,
    val closePagePanels: Boolean,
    val hideRail: Boolean,
    val resetDrag: Boolean
)

internal fun windowBlurPolicy(): WindowBlurPolicy = WindowBlurPolicy(
    dismissPopups = true,
    closePagePanels = true,
    hideRail = true,
    resetDrag = true
)

/** 由 App 注册、窗口隐藏/退出前调用的瞬态清理钩子。 */
internal object WindowHideHooks {
    var onBeforeHide: (() -> Unit)? = null
}
