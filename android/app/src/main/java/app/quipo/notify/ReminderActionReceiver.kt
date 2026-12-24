package app.quipo.notify

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking

/**
 * 通知上的按钮：完成 / 稍后 / 知道了。
 *
 * 广播里直接落库，不依赖 App 是否在前台。
 */
class ReminderActionReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val typeName = intent.getStringExtra(EXTRA_TYPE) ?: return
        val type = ReminderType.entries.firstOrNull { it.name == typeName } ?: return
        val refId = intent.getLongExtra(EXTRA_REF_ID, -1L)
        if (refId == -1L) return
        val action = intent.action ?: return
        val notificationId = intent.getIntExtra(EXTRA_NOTIFICATION_ID, -1)
        val occurrenceDay = intent.getLongExtra(EXTRA_OCCURRENCE_DAY, Long.MIN_VALUE)
            .takeIf { it != Long.MIN_VALUE }

        /*
         * 「稍后」只做偏好读写 + AlarmManager + 取消通知（不碰数据库），在 onReceive 里同步做完：
         * 1) 用户点了就立即生效，不依赖后台协程能否调度；
         * 2) 不把「已登记稍后、但闹钟还没排」的中间态暴露给并发对账/测试（之前 goAsync 的 IO
         *    协程和调用方存在竞态：测试偶发找不到刚排的稍后闹钟）。
         */
        if (action == ACTION_SNOOZE) {
            try {
                /*
                 * ToA §3.3：稍后只对仍合法的目标生效（有效 PENDING 行或有效未来预测期）。
                 * 规则已停/改期不匹配/已 DONE/SKIPPED/过期无行：静默丢弃，不排闹钟也不落库。
                 * 校验要读库（Room suspend），这里短暂阻塞广播线程，保持「点了立即生效」的旧语义。
                 */
                val stillValid = runCatching {
                    runBlocking {
                        ReminderActions.canSnooze(context, type, refId, occurrenceDay)
                    }
                }.getOrDefault(false)
                if (stillValid) {
                    ReminderScheduler.snooze(
                        context,
                        ReminderSpec(
                            type = type,
                            refId = refId,
                            triggerAt = System.currentTimeMillis(),
                            strength = ReminderPrefs.strength(context, type),
                            title = intent.getStringExtra(EXTRA_TITLE) ?: "提醒",
                            body = intent.getStringExtra(EXTRA_BODY).orEmpty(),
                            occurrenceDay = occurrenceDay,
                            occurrenceTaskUuid = intent.getStringExtra(EXTRA_OCCURRENCE_TASK_UUID).orEmpty()
                        )
                    )
                }
                if (notificationId >= 0) ReminderScheduler.cancelNotification(context, notificationId)
                if (type == ReminderType.POMODORO) {
                    ReminderScheduler.cancelNotification(context, ReminderScheduler.POMODORO_NOTIFICATION_ID)
                }
                ReminderSoundService.stop(context)
                AlarmRingingService.stop(context)
            } catch (t: Throwable) {
                Log.w(TAG, "处理稍后提醒失败", t)
            }
            return
        }

        val pendingResult = goAsync()
        CoroutineScope(Dispatchers.IO).launch {
            try {
                when (action) {
                    ACTION_DONE -> {
                        ReminderActions.done(context, type, refId, occurrenceDay)
                        ReminderScheduler.reconcile(context)
                    }

                    ACTION_DISMISS -> {
                        ReminderActions.silentDismiss(context, type, refId)
                        ReminderScheduler.reconcile(context)
                    }
                }
                if (notificationId >= 0) ReminderScheduler.cancelNotification(context, notificationId)
                // 番茄提醒的「知道了 / 稍后」：主通知固定 id，兜底地再取消一次
                if (type == ReminderType.POMODORO) {
                    ReminderScheduler.cancelNotification(context, ReminderScheduler.POMODORO_NOTIFICATION_ID)
                }
                // 任何动作（完成/稍后/关闭）都要先停声音：点"稍后"后还一直响是不对的
                ReminderSoundService.stop(context)
                AlarmRingingService.stop(context)
            } catch (t: Throwable) {
                Log.w(TAG, "处理提醒动作失败", t)
            } finally {
                pendingResult?.finish()
            }
        }
    }

    companion object {
        const val ACTION_DONE = "app.quipo.reminder.DONE"
        const val ACTION_SNOOZE = "app.quipo.reminder.SNOOZE"
        const val ACTION_DISMISS = "app.quipo.reminder.DISMISS"
        const val EXTRA_TYPE = "extra_reminder_type"
        const val EXTRA_REF_ID = "extra_reminder_ref_id"
        const val EXTRA_TITLE = "extra_reminder_title"
        const val EXTRA_BODY = "extra_reminder_body"
        const val EXTRA_NOTIFICATION_ID = "extra_reminder_notification_id"
        const val EXTRA_OCCURRENCE_DAY = "extra_occurrence_day"
        const val EXTRA_OCCURRENCE_TASK_UUID = "extra_occurrence_task_uuid"
        private const val TAG = "ReminderActionReceiver"
    }
}
