package app.quipo.desktop

/**
 * 统一未保存守卫的纯逻辑（不依赖 Compose，可单测）。
 *
 * 设计口径：
 * - 同一时间只挂起一个“离开动作”，避免任务/课表/视图/备忘的确认框叠加；
 * - 确认（放弃或保存成功）后执行挂起动作；取消只清空，不执行；
 * - 各编辑器自己负责展示确认框，本类只负责排队与去重。
 */
internal enum class LeaveSource {
    TASK_EDITOR,
    TIMETABLE_EDITOR,
    VIEW_EDITOR,
    MEMO_EDITOR
}

internal class UnsavedLeaveCoordinator {
    private var pending: (() -> Unit)? = null

    var pendingSource: LeaveSource? = null
        private set

    val hasPending: Boolean get() = pending != null

    /** 挂起一个动作；已有待办时忽略新请求（确认框是模态的）。 */
    fun request(source: LeaveSource, action: () -> Unit): Boolean {
        if (pending != null) return false
        pending = action
        pendingSource = source
        return true
    }

    /** 用户确认放弃/保存成功：执行挂起动作。没有待办时返回 false。 */
    fun proceed(): Boolean {
        val action = pending ?: return false
        pending = null
        pendingSource = null
        action()
        return true
    }

    /** 用户取消：只清待办，不执行。 */
    fun cancel(): Boolean {
        if (pending == null) return false
        pending = null
        pendingSource = null
        return true
    }
}

/**
 * 一次性的延后动作：确认框是模态的，只保留最后一个动作；
 * [runOnce] 保证放弃/保存成功后只执行一次，[clear] 用于取消。
 */
internal class DeferredAction {
    private var action: (() -> Unit)? = null

    val hasPending: Boolean get() = action != null

    fun set(action: () -> Unit) {
        this.action = action
    }

    fun runOnce(): Boolean {
        val pending = action ?: return false
        action = null
        pending()
        return true
    }

    fun clear(): Boolean {
        if (action == null) return false
        action = null
        return true
    }
}

/**
 * 带“放弃代际”的延后动作：建立时记录当前的放弃计数。
 * 只有之后的明确放弃（计数变化）才能作废它，旧计数对应的过期回调不会误清新请求。
 */
internal data class GuardedProceed(val abortGeneration: Int, val action: () -> Unit) {
    fun isAborted(currentAbortGeneration: Int): Boolean =
        currentAbortGeneration != abortGeneration
}

/** 退出/关窗前各编辑器的脏状态快照。 */
internal data class UnsavedGuardState(
    val taskEditor: Boolean = false,
    val timetableEditor: Boolean = false,
    val viewEditor: Boolean = false,
    val memoEditor: Boolean = false
)

/**
 * 退出时按固定优先级找出第一个要确认的守卫；null 表示可以安全退出。
 * 任务 > 课表 > 视图 > 备忘：同一时间通常只有一个编辑器存在，优先级只用于异常叠态。
 */
internal fun firstUnsavedGuard(state: UnsavedGuardState): LeaveSource? = when {
    state.taskEditor -> LeaveSource.TASK_EDITOR
    state.timetableEditor -> LeaveSource.TIMETABLE_EDITOR
    state.viewEditor -> LeaveSource.VIEW_EDITOR
    state.memoEditor -> LeaveSource.MEMO_EDITOR
    else -> null
}

/**
 * 课表页内部面板（课程编辑 / 课表设置）向 Main 注册的离开守卫。
 *
 * 面板自己拥有确认框；Main 只决定“要离开”并在确认后继续。
 * owner 令牌防止旧面板 dispose 时把新面板的注册清掉。
 */
class TimetableLeaveGuard {
    var active: Boolean = false
        private set
    var dirty: Boolean = false
        private set
    var requestClose: (() -> Unit)? = null
        private set

    /** 面板真正关闭（放弃/保存成功/正常关闭）后回调；Main 用它继续挂起的离开动作。 */
    var onClosed: (() -> Unit)? = null

    /** 用户选择“继续编辑”后回调；Main 用它清掉挂起的离开动作。 */
    var onCancelled: (() -> Unit)? = null

    private var owner: Any? = null

    fun register(owner: Any, dirty: Boolean, requestClose: () -> Unit) {
        this.owner = owner
        active = true
        this.dirty = dirty
        this.requestClose = requestClose
    }

    fun unregister(owner: Any) {
        if (this.owner !== owner) return
        this.owner = null
        active = false
        dirty = false
        requestClose = null
    }

    /**
     * 面板已确认关闭（放弃/保存成功）：同步清掉脏标记，避免退出流程在
     * 组合尚未 dispose 时再次看到 dirty 而重复弹确认。
     */
    fun markClosed() {
        active = false
        dirty = false
        requestClose = null
    }
}
