package app.quipo.notify

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import app.quipo.domain.Today
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import java.time.ZoneId

/**
 * 系统状态变化后重新对账提醒。
 *
 * 闹钟不会跨重启/改时间/改时区/改精确闹钟权限存活，这些时机都要重排。
 * 统一走 [ReminderScheduler.reconcile]，不在这里各写一套。
 */
class BootReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action ?: return
        // 日期/时间/时区变化：跨天对账 + 重排提醒 + 刷新组件
        val dateSensitive = action == Intent.ACTION_BOOT_COMPLETED ||
            action == Intent.ACTION_MY_PACKAGE_REPLACED ||
            action == Intent.ACTION_TIME_CHANGED ||
            action == Intent.ACTION_TIMEZONE_CHANGED ||
            action == Intent.ACTION_DATE_CHANGED
        // 精确闹钟权限变化：只需重排提醒
        val exactAlarmChanged =
            action == "android.app.action.SCHEDULE_EXACT_ALARM_PERMISSION_STATE_CHANGED"
        if (!dateSensitive && !exactAlarmChanged) return

        val pendingResult = goAsync()
        CoroutineScope(Dispatchers.IO).launch {
            try {
                // 先刷新进程级「今天」，再对账；进程可能刚被广播拉起，Today 会按当前时间初始化。
                DailyRefresh.install(context)
                Today.refresh(System.currentTimeMillis(), ZoneId.systemDefault())
                Today.ensureTicking()
                NotificationChannels.ensure(context)
                if (dateSensitive) {
                    // 生成跨天 occurrence、自动跳过、任务行镜像 → 提醒 → 小组件（幂等）
                    DailyRefresh.reconcileAllNow(context)
                } else {
                    ReminderScheduler.reconcile(context)
                }
                if (action == Intent.ACTION_BOOT_COMPLETED) {
                    ReminderCatchUp.run(context)
                }
                // 番茄钟的 run 快照也要跟着系统事件恢复：到点的补结算、没到点的重挂闹钟
                PomodoroRecovery.onSystemEvent(context)
            } catch (t: Throwable) {
                Log.w(TAG, "恢复提醒失败", t)
            } finally {
                pendingResult.finish()
            }
        }
    }

    private companion object {
        const val TAG = "BootReceiver"
    }
}
