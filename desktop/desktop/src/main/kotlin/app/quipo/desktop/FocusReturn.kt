package app.quipo.desktop

import androidx.compose.ui.focus.FocusRequester

/**
 * 失焦关闭页面面板后的“一次性焦点归还”状态。
 *
 * 只在窗口重新获得焦点、且没有 Compose 焦点/文本输入时归还；用户回来后已经点了
 * 别处就丢弃待归还，绝不抢焦点。
 */
internal class FocusReturnState {
    private var pending: FocusRequester? = null

    /** schedule(null) 是无效操作，不清掉已有待归还。 */
    fun schedule(anchor: FocusRequester?) {
        if (anchor != null) pending = anchor
    }

    fun clear() {
        pending = null
    }

    fun consumeIfNoFocus(hasComposeFocus: Boolean, textInputActive: Boolean): FocusRequester? {
        val anchor = pending ?: return null
        pending = null
        return if (!hasComposeFocus && !textInputActive) anchor else null
    }
}

/** 全局单例：失焦关闭时登记，窗口重新激活后由 Compose 侧调用归还。 */
internal object FocusReturn {
    private val state = FocusReturnState()

    fun schedule(anchor: FocusRequester?) = state.schedule(anchor)

    fun clear() = state.clear()

    /** 返回是否真的请求了焦点。requester 已 detach 时 requestFocus 静默失败。 */
    fun restoreIfNoFocus(): Boolean {
        val anchor = state.consumeIfNoFocus(
            hasComposeFocus = InteractiveFocus.rootHasFocus,
            textInputActive = TextInputFocus.active
        ) ?: return false
        runCatching { anchor.requestFocus() }
        return true
    }
}
