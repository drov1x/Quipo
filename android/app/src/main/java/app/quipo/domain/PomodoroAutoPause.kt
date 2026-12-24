package app.quipo.domain

import java.util.concurrent.CopyOnWriteArrayList

/**
 * 进程级「任务已完成」信号。
 *
 * 小组件、通知动作、AI 等入口绕过 [app.quipo.ScheduleViewModel] 直接写任务库；
 * 它们在**真正完成成功**后调用 [onTaskCompleted]，由存活的 ViewModel 在同一把
 * [app.quipo.notify.PomodoroRunStore.settleMutex] 下暂停绑定的工作轮。
 *
 * 没有存活的 ViewModel（进程只被广播/通知拉起）时是空操作：这里不推进番茄状态机，
 * 也不改 run 快照，避免在没有完整状态时误结算。
 */
object PomodoroAutoPause {

    private val listeners = CopyOnWriteArrayList<(Long) -> Unit>()

    fun register(listener: (Long) -> Unit) {
        if (listener !in listeners) listeners += listener
    }

    fun unregister(listener: (Long) -> Unit) {
        listeners -= listener
    }

    fun onTaskCompleted(taskId: Long) {
        if (taskId <= 0L) return
        listeners.toList().forEach { it(taskId) }
    }
}
