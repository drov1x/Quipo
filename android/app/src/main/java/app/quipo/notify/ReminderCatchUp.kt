package app.quipo.notify

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat
import app.quipo.MainActivity
import app.quipo.R
import app.quipo.data.AppDatabase
import app.quipo.domain.DateLabels
import app.quipo.domain.RepeatRules
import app.quipo.domain.isDueOn
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.time.LocalDate
import java.time.LocalTime

/**
 * 错过补齐（catch-up）。
 *
 * 不管哪家 ROM 把进程杀了、闹钟拦了，只要用户再打开 App，就把"该提醒但没提醒"的补一条出来。
 * 这是与厂商无关的最后一道保险：最坏情况是"晚看到"，而不是"永远看不到"。
 */
object ReminderCatchUp {

    /** 只补最近 6 小时的（再久的多半已经自己处理了，补发只会变成噪音）。 */
    private const val LOOKBACK_MILLIS = 6 * 60 * 60 * 1000L

    suspend fun run(context: Context): Int = withContext(Dispatchers.IO) {
        if (!ReminderPrefs.enabled(context) || !ReminderScheduler.canPost(context)) return@withContext 0
        val now = System.currentTimeMillis()
        val today = LocalDate.now()
        val db = AppDatabase.get(context)
        val lines = mutableListOf<String>()

        /*
         * 首轮只记账、不补发：功能刚上线/刚重装时，库里的历史数据会一次性凑出十几条
         * "错过提醒"，那不是用户想要的。初始化之后才开始真正补发。
         */
        val firstRun = !ReminderPrefs.catchUpReady(context)

        // 日程
        if (ReminderPrefs.typeEnabled(context, ReminderType.TASK)) {
            val tasks = runCatching { db.taskDao().allTasks() }.getOrDefault(emptyList())
            val occurrences = runCatching { db.taskDao().allOccurrences() }.getOrDefault(emptyList())
            val taskById = tasks.associateBy { it.id }
            val occurrenceTaskIds = occurrences.map { it.taskId }.toHashSet()

            /*
             * 重复任务：只补「今天这一期」的错过提醒。
             * 更早的 PENDING 是积压，不在提醒通道里反复打扰（toPC §4.1）；DONE/SKIPPED 不补。
             */
            occurrences
                .filter {
                    it.taskId in taskById &&
                        it.status == app.quipo.data.TaskOccurrence.STATUS_PENDING &&
                        it.epochDay == today.toEpochDay()
                }
                .forEach { occurrence ->
                    val task = taskById[occurrence.taskId] ?: return@forEach
                    if (task.reminderMinutes < 0) return@forEach
                    val triggerAt = occurrence.scheduledAt - task.reminderMinutes * 60_000L
                    if (triggerAt > now || now - triggerAt > LOOKBACK_MILLIS) return@forEach
                    val key = "${ReminderType.TASK.name}:${task.id}:o${occurrence.epochDay}"
                    // 用户已经点了「稍后」：这条提醒被明确延后了，不能再补一条「你错过了」。
                    if (ReminderPrefs.hasPendingSnooze(
                            context, ReminderType.TASK, task.id, now, occurrence.epochDay
                        )
                    ) return@forEach
                    if (ReminderPrefs.firedValue(context, key) == triggerAt.toString()) return@forEach
                    ReminderPrefs.markFired(context, key, triggerAt.toString())
                    if (!firstRun) lines += "「${task.title}」${DateLabels.time(occurrence.scheduledAt)} 开始"
                }

            // 普通任务（非重复且没有 occurrence 历史）沿用旧逻辑；
            // 重复任务的错过补齐只看今天已落库的那一期，绝不把预测期当成「已错过」（ToA §3.5）。
            tasks.filter {
                !it.done && it.id !in occurrenceTaskIds &&
                    !RepeatRules.isEffectivelyRepeating(it)
            }.forEach { task ->
                val dueAt = task.dueAt ?: return@forEach
                if (task.reminderMinutes < 0) return@forEach
                val triggerAt = dueAt - task.reminderMinutes * 60_000L
                if (triggerAt > now || now - triggerAt > LOOKBACK_MILLIS) return@forEach
                val key = "${ReminderType.TASK.name}:${task.id}"
                // 用户已经点了「稍后」：这条提醒被明确延后了，不能再补一条「你错过了」。
                if (ReminderPrefs.hasPendingSnooze(context, ReminderType.TASK, task.id, now)) return@forEach
                if (ReminderPrefs.firedValue(context, key) == triggerAt.toString()) return@forEach
                ReminderPrefs.markFired(context, key, triggerAt.toString())
                if (!firstRun) lines += "「${task.title}」${DateLabels.time(dueAt)} 开始"
            }
        }

        // 习惯（今天的提醒时间已过、还没打卡）
        if (ReminderPrefs.typeEnabled(context, ReminderType.HABIT)) {
            val habits = runCatching { db.habitDao().allHabits() }.getOrDefault(emptyList())
            val logs = runCatching { db.habitDao().allLogs() }.getOrDefault(emptyList())
            val logged = logs.map { it.habitId to it.epochDay }.toHashSet()
            habits.filter { !it.archived && it.remindMinute != null }.forEach { habit ->
                val minute = habit.remindMinute ?: return@forEach
                if (!habit.isDueOn(today)) return@forEach
                if ((habit.id to today.toEpochDay()) in logged) return@forEach
                val trigger = today.atTime(LocalTime.of(minute / 60, minute % 60))
                    .atZone(java.time.ZoneId.systemDefault()).toInstant().toEpochMilli()
                if (trigger > now || now - trigger > LOOKBACK_MILLIS) return@forEach
                // 同一天只补一次，否则每次打开 App 都会重复弹
                val key = "${ReminderType.HABIT.name}:${habit.id}"
                val value = today.toEpochDay().toString()
                if (ReminderPrefs.hasPendingSnooze(context, ReminderType.HABIT, habit.id, now)) return@forEach
                if (ReminderPrefs.firedValue(context, key) == value) return@forEach
                ReminderPrefs.markFired(context, key, value)
                if (!firstRun) lines += "习惯「${habit.name}」还没打卡"
            }
        }

        // 备忘
        if (ReminderPrefs.typeEnabled(context, ReminderType.MEMO)) {
            runCatching { db.habitDao().allMemos() }.getOrDefault(emptyList()).forEach { memo ->
                val remindAt = memo.remindAt ?: return@forEach
                if (remindAt > now || now - remindAt > LOOKBACK_MILLIS) return@forEach
                val key = "${ReminderType.MEMO.name}:${memo.id}"
                if (ReminderPrefs.hasPendingSnooze(context, ReminderType.MEMO, memo.id, now)) return@forEach
                if (ReminderPrefs.firedValue(context, key) == remindAt.toString()) return@forEach
                ReminderPrefs.markFired(context, key, remindAt.toString())
                if (!firstRun) lines += "备忘「${memo.text.replace('\n', ' ').take(20)}」"
            }
        }

        if (firstRun) {
            ReminderPrefs.setCatchUpReady(context, true)
            return@withContext 0
        }
        if (lines.isEmpty()) return@withContext 0
        show(context, lines)
        lines.size
    }

    private fun show(context: Context, lines: List<String>) {
        NotificationChannels.ensure(context)
        val open = PendingIntent.getActivity(
            context,
            900_100,
            Intent(context, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val text = buildString {
            append(lines.take(3).joinToString("\n"))
            if (lines.size > 3) append("\n…还有 ${lines.size - 3} 条")
        }
        val notification = NotificationCompat.Builder(
            context,
            NotificationChannels.reminderChannel(context)
        )
            .setSmallIcon(R.drawable.ic_stat_quipo)
            .setContentTitle("你错过了 ${lines.size} 条提醒")
            .setContentText(lines.first())
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .setAutoCancel(true)
            .setContentIntent(open)
            .build()
        ReminderScheduler.postNotification(context, CATCH_UP_NOTIFICATION_ID, notification)
    }

    private const val CATCH_UP_NOTIFICATION_ID = 900_100
}
