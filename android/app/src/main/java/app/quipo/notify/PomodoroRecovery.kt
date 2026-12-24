package app.quipo.notify

import android.content.Context

/**
 * 系统级事件后的番茄钟恢复（开机 / 覆盖安装 / 改时间 / 改时区 / 精确闹钟权限变化）。
 *
 * 闹钟不跨重启存活，而 [PomodoroRunStore] 的快照还在：
 * - 本轮**已经到点**但没结算（关机期间到点 / 闹钟被系统清掉）→ 立刻补结算：落库、提醒、排下一段（休息）；
 * - 本轮**还没到点** → 按快照里的 endAt 重新挂精确闹钟，到点由闹钟拉起 [PomodoroAlarmHandler]。
 *
 * 之前开机只重排普通提醒，番茄 run 没人管：重启后这一轮既不会到点落库也不会提醒。
 */
object PomodoroRecovery {

    /** 返回是否处理了一个未完成的番茄 run。 */
    suspend fun onSystemEvent(context: Context): Boolean {
        val run = PomodoroRunStore.load(context) ?: return false
        if (run.handled) return false
        // 暂停态：不挂闹钟、不自动结算/推进；等用户在 App 里继续或重置
        if (run.paused) return false
        return if (run.endAt <= System.currentTimeMillis() + 2_000L) {
            PomodoroAlarmHandler.handle(context, run.token)
        } else {
            ReminderScheduler.schedulePomodoro(context, run.endAt, run.token)
            true
        }
    }
}
