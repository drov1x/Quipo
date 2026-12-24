package app.quipo.widget

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import app.quipo.data.AppDatabase
import app.quipo.data.TaskRepository
import app.quipo.domain.PomodoroAutoPause
import app.quipo.notify.ReminderScheduler
import app.quipo.sync.SyncWorker
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * 小组件里的交互动作（目前是「今日日程」每行的完成勾选）。
 *
 * 与 App 内 `ScheduleViewModel.toggleDone` 行为一致：
 * [TaskRepository.setDone] → 清「移出」标记 → 提醒对账 → 刷新小组件。
 * 同步由数据库触发器写入 outbox 负责，这里再确保 [SyncWorker] 已排期：
 * 进程只被 widget 点击拉起时也不会漏同步。
 *
 * `exported=false`：只接受本应用 PendingIntent 发来的广播。
 */
class WidgetActionReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ACTION_TOGGLE_DONE) return
        val taskId = intent.getLongExtra(EXTRA_TASK_ID, 0L)
        if (taskId <= 0L) return

        // 广播超时前必须 finish()：goAsync + IO 协程，和 WidgetProviderBase 同一套路。
        val pending = goAsync()
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            try {
                val app = context.applicationContext
                val dao = AppDatabase.get(app).taskDao()
                val task = dao.getTask(taskId)
                if (task != null) {
                    val repo = TaskRepository(dao)
                    val completing = !task.done
                    val now = System.currentTimeMillis()
                    val outcome = repo.completeTask(task.id, completing, nowMillis = now)
                    // 与 App 内完成口径一致：只有真正完成（普通任务置 done / 重复任务完成一期）才通知番茄暂停。
                    if (completing && outcome != null &&
                        (outcome.completedOccurrence != null || outcome.task?.doneAt == now)
                    ) {
                        PomodoroAutoPause.onTaskCompleted(task.id)
                    }
                    // 与 toggleDone 一致：主动勾选会清掉「别再自动回来」的标记
                    repo.undismiss(task.id)
                    ReminderScheduler.reconcile(app)
                    SyncWorker.schedule(app)
                    WidgetUpdater.refreshAll(app)
                }
            } catch (t: Throwable) {
                Log.w(TAG, "小组件勾完成失败 taskId=$taskId", t)
            } finally {
                pending.finish()
            }
        }
    }

    companion object {
        private const val TAG = "Widget"
        const val ACTION_TOGGLE_DONE = "app.quipo.widget.action.TOGGLE_DONE"
        const val EXTRA_TASK_ID = "task_id"
    }
}
