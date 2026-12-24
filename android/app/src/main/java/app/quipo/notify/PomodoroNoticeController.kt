package app.quipo.notify

import android.os.SystemClock
import android.util.Log
import app.quipo.domain.DateLabels
import app.quipo.domain.PomodoroPhase
import app.quipo.domain.PomodoroLogic

/**
 * 番茄钟常驻倒计时通知的进程内控制器（单例）。
 *
 * 分工：
 * - [ScheduleViewModel] 是倒计时数据的唯一来源：运行中每秒把最新状态推进来（[update]），并注册通知按钮的回调；
 * - [PomodoroCountdownService] 负责让通知以「前台服务」的形式常驻，在状态变化时刷新通知，并把按钮动作转回来；
 * - 按钮动作不需要拉起 Activity：PendingIntent → 动态注册的 BroadcastReceiver → 这里的 [dispatch] → ViewModel 回调，
 *   所以 App 退到后台时也能暂停/继续/结束。
 *
 * ViewModel 销毁（例如按返回键离开页面）后回调被注销，此时按钮动作会被安全忽略；
 * 服务仍可按最后一次快照里的截止时刻 [Snapshot.endAtElapsed] 把倒计时走完。
 */
object PomodoroNoticeController {

    /** 通知上的按钮动作。 */
    enum class Action { PAUSE, RESUME, STOP }

    /** ViewModel 注册的回调；ViewModel 销毁后置空。 */
    interface Callbacks {
        fun onPause()
        fun onResume()
        fun onStop()
    }

    /**
     * 通知展示所需的快照。
     *
     * 倒计时秒数直接取 ViewModel 的 `remainingSeconds`（与页面完全一致）；
     * 同时带上按当前时刻推算的截止时刻，供 ViewModel 不再 tick 时兜底使用。
     */
    data class Snapshot(
        val phase: PomodoroPhase = PomodoroPhase.IDLE,
        val remainingSeconds: Int = 0,
        val running: Boolean = false,
        val taskId: Long? = null,
        val taskTitle: String? = null,
        /** 本阶段预计结束时刻（[SystemClock.elapsedRealtime]）；非运行态为 0。 */
        val endAtElapsed: Long = 0L
    ) {
        /** 是否应显示常驻倒计时：只有专注/休息运行中才显示。 */
        val active: Boolean get() = running && phase != PomodoroPhase.IDLE

        /** 通知标题，如「专注中 · 24:59」「短休息 · 04:30」「长休息 · 14:30」。 */
        val title: String
            get() {
                val time = DateLabels.timerText(remainingSeconds)
                if (phase == PomodoroPhase.IDLE) return "番茄钟"
                // 与页面共用同一阶段文案，避免暂停时一处写「已暂停」、一处仍写「专注中」。
                return PomodoroLogic.phaseText(phase, running) + " · " + time
            }

        /** 通知正文：带关联任务标题；取不到（未关联 / 任务已被删）时用简短说明。 */
        val body: String
            get() {
                val task = taskTitle?.takeIf { it.isNotBlank() }
                // 暂停态（正常路径下通知会被收掉，这里保证即便保留通知文案也说得通）
                if (!running && phase != PomodoroPhase.IDLE) {
                    return if (task != null) "已暂停：$task" else "已暂停，点按继续"
                }
                return when (phase) {
                    PomodoroPhase.WORK ->
                        if (task != null) "正在专注：$task" else "专注进行中，保持节奏"
                    PomodoroPhase.SHORT_BREAK ->
                        if (task != null) "休息一下，稍后继续：$task" else "休息一下，稍后继续下一个番茄"
                    PomodoroPhase.LONG_BREAK ->
                        if (task != null) "长休息，好好放松；稍后继续：$task" else "长休息，好好放松；稍后继续下一个番茄"
                    PomodoroPhase.IDLE -> "点击打开番茄钟"
                }
            }

        /** 暂停/继续按钮文案随 running 切换。 */
        val toggleLabel: String get() = if (running) "暂停" else "继续"
    }

    @Volatile
    var snapshot: Snapshot = Snapshot()
        private set

    /** 最近一次 ViewModel 推状态的时刻（elapsedRealtime）；服务据此判断 ViewModel 是否还在 tick。 */
    @Volatile
    var lastUpdateAtElapsed: Long = 0L
        private set

    /** 前台服务是否在运行（由服务维护）；ViewModel 据此判断还要不要启动服务。 */
    @Volatile
    var serviceRunning: Boolean = false
        private set

    @Volatile
    private var callbacks: Callbacks? = null

    @Volatile
    private var refresher: (() -> Unit)? = null

    fun registerCallbacks(callbacks: Callbacks) {
        this.callbacks = callbacks
    }

    fun unregisterCallbacks(callbacks: Callbacks) {
        if (this.callbacks === callbacks) this.callbacks = null
    }

    /** 服务启动时登记刷新器，并返回当前快照用于首帧通知。 */
    fun attachService(refresh: () -> Unit): Snapshot {
        refresher = refresh
        serviceRunning = true
        return snapshot
    }

    fun detachService() {
        refresher = null
        serviceRunning = false
    }

    /** ViewModel 每次状态变化（运行中每秒一次）调用：更新快照，并让运行中的服务刷新通知。 */
    fun update(snapshot: Snapshot) {
        this.snapshot = snapshot
        lastUpdateAtElapsed = SystemClock.elapsedRealtime()
        // 只有运行态才刷新：暂停/重置/结束时 ViewModel 会立刻停掉服务，不必先闪一下“已暂停”
        if (snapshot.active) runCatching { refresher?.invoke() }
    }

    /** 通知按钮动作入口。返回 false 表示 ViewModel 已销毁，调用方安全忽略即可。 */
    fun dispatch(action: Action): Boolean {
        val target = callbacks ?: return false
        return runCatching {
            when (action) {
                Action.PAUSE -> target.onPause()
                Action.RESUME -> target.onResume()
                Action.STOP -> target.onStop()
            }
            true
        }.getOrElse {
            Log.w(TAG, "处理番茄钟通知动作失败：$action", it)
            false
        }
    }

    private const val TAG = "PomodoroNotice"
}
