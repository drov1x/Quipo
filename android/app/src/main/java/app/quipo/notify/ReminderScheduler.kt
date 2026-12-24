package app.quipo.notify

import android.Manifest
import android.annotation.SuppressLint
import android.app.AlarmManager
import android.app.Notification
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import app.quipo.MainActivity
import app.quipo.R
import app.quipo.data.AppDatabase
import app.quipo.data.TaskRepository
import app.quipo.data.TimetablePrefs
import app.quipo.domain.DateLabels
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.Instant
import java.time.ZoneId

/**
 * 提醒的调度中心。
 *
 * 三条原则：
 * 1. **对账式**：不靠"某处保存时顺手排一条"，而是 [reconcile] 一次把未来 7 天的提醒全部重排。
 *    数据变化、开机、改时区、用户改权限、每天定时兜底，都走同一个入口。
 * 2. **闹钟只带 id**：到点后现读数据库，标题/内容变了也是新的。
 * 3. **强度决定投递方式**：静默 / 提示音 / 闹铃（全屏响铃）。
 */
object ReminderScheduler {

    private const val ACTION_BASE = "app.quipo.REMIND"

    /**
     * 对账 / 稍后 / 取消之间的互斥锁。
     *
     * 为什么需要：用户点「稍后」和正在收尾的「对账」是两条并发路径——对账会先 `cancelAll`
     * 再按自己读到的稍后列表重挂。如果「稍后」刚好在对账读完之后挂上，就可能被这次对账
     * 取消掉、或把 `scheduledKeys` 覆盖掉，表现为「点了稍后却不再提醒」。
     * 串行化之后：要么稍后在对账前完成（对账会读到它并重挂），要么在对账后完成（不会再被覆盖）。
     */
private val scheduleLock = Any()

    /**
     * 稍后提醒列表（`snoozes`）的读-改-写必须和对账/挂闹钟互斥：
     * 对账会「读 snoozes → 过滤 → 写回」，若此时另有 `removeSnooze` 在锁外执行，
     * 对账会用旧列表把刚删掉的稍后项写回来（用户已点稍后/已响的提醒会被重新挂上）。
     */
    internal fun <T> withSnoozeLock(block: () -> T): T = synchronized(scheduleLock) { block() }

    // ---------------- 对账 ----------------

    /** 重新规划并挂上未来 7 天的提醒；返回最终挂了多少条。 */
    suspend fun reconcile(context: Context): Int = withContext(Dispatchers.IO) {
        NotificationChannels.ensure(context)
        clearLegacyAlarms(context)
        if (!ReminderPrefs.enabled(context)) {
            synchronized(scheduleLock) {
                cancelAll(context)
                // F09 A3：总开关关闭时，番茄的独立闹钟/通知不能继续响。
                clearPomodoroArtifacts(context)
            }
            return@withContext 0
        }

        // 读库 + 规划放在锁外（会挂起，不能拿着 synchronized 等 IO）；真正改闹钟表/稍后表的
        // 临界区在下面，不可挂起，这样「稍后」不会被并发对账取消或覆盖。
        val db = AppDatabase.get(context)
        val now = System.currentTimeMillis()
        val zone = ZoneId.systemDefault()
        // ToA §3.1：规划前必须先对账到 ≤ 今天（幂等；DailyRefresh 也调，但所有重排入口都要保证）。
        runCatching { TaskRepository(db.taskDao(), db).reconcileRecurring(now, zone) }
        val taskDao = db.taskDao()
        val habitDao = db.habitDao()
        // 提醒要覆盖「任务行已完成但仍有 PENDING occurrence」等状态，所以读全量任务 + occurrence，
        // 由 ReminderPlanner 决定哪些该排（普通任务仍是旧的任务行逻辑）。
        val tasks = runCatching { taskDao.allTasks() }.getOrDefault(emptyList())
        val occurrences = runCatching { taskDao.allOccurrences() }.getOrDefault(emptyList())
        val habits = runCatching { habitDao.allHabits() }.getOrDefault(emptyList())
        val logs = runCatching { habitDao.allLogs() }.getOrDefault(emptyList())
        val memos = runCatching { habitDao.allMemos() }.getOrDefault(emptyList())
        val courses = runCatching { taskDao.allCourses() }.getOrDefault(emptyList())

        val specs = ReminderPlanner.plan(
            nowMillis = now,
            zone = zone,
            tasks = tasks,
            habits = habits,
            habitLogs = logs,
            memos = memos,
            courses = courses,
            timetable = TimetablePrefs.load(context),
            prefs = ReminderPrefs.snapshot(context),
            occurrences = occurrences
        )

        val pomodoroEnabled = pomodoroRemindersEnabled(context)
        val scheduledCount = synchronized(scheduleLock) {
            cancelAll(context)
            /*
             * 稍后提醒是"用户刚点过、数据里已经排不出来"的，重规划时会丢；
             * 所以对账要把它单独捞出来一起重挂（过期的顺手清掉）。
             */
            val snoozes = ReminderPrefs.loadSnoozes(context)
                // F09 A3：番茄分类关闭后，旧的番茄"稍后"也不再重挂。
                .filter { it.triggerAt > now && (it.type != ReminderType.POMODORO || pomodoroEnabled) }
            ReminderPrefs.saveSnoozes(context, snoozes)

            val all = specs + snoozes
            all.forEach { schedule(context, it) }
            ReminderPrefs.setScheduledKeys(context, all.map { it.key }.toSet())
            all.size
        }
        // F09 A3：开关重新打开且专注/休息轮仍在运行时恢复这一轮的结束闹钟；
        // 关闭时取消它并清掉番茄通知（同 token 的 PendingIntent 幂等，不会重复/幽灵 tick）。
        syncPomodoroAlarm(context, now)
        scheduledCount
    }

    /** 后台对账（不阻塞 UI）。 */
    fun reconcileAsync(context: Context) {
        runCatching {
            kotlinx.coroutines.CoroutineScope(Dispatchers.IO).launch {
                runCatching { reconcile(context.applicationContext) }
            }
        }
    }

    // ---------------- 挂 / 取消 ----------------

    fun schedule(context: Context, spec: ReminderSpec) {
        val am = context.getSystemService(AlarmManager::class.java) ?: return
        val pi = alarmIntent(context, spec)
        val exact = canScheduleExact(context)
        runCatching {
            when {
                /*
                 * 一律走系统闹钟通道（setAlarmClock）：
                 * 普通精确闹钟（setExactAndAllowWhileIdle）在 Doze 里会被压到约 9 分钟才触发一次，
                 * 实测锁屏放着时 18:15 的提醒拖到 18:17 才响——用户看到的就是"锁屏不响、解锁才响"。
                 * 提醒类 App 必须准点，所以用最强的那档（代价是状态栏会有闹钟图标）。
                 */
                exact -> am.setAlarmClock(AlarmManager.AlarmClockInfo(spec.triggerAt, showIntent(context, spec)), pi)
                else -> am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, spec.triggerAt, pi)
            }
        }
    }

    /** 取消这轮之前挂过的所有提醒（对账的第一步）。 */
    fun cancelAll(context: Context) {
        val am = context.getSystemService(AlarmManager::class.java) ?: return
        ReminderPrefs.scheduledKeys(context).forEach { key ->
            val spec = ReminderSpec.fromKey(key) ?: return@forEach
            runCatching {
                am.cancel(alarmIntent(context, spec))
            }
        }
        ReminderPrefs.setScheduledKeys(context, emptySet())
    }

    /**
     * 清理老版本（还在用单条 `REMIND_<taskId>` action 的那个版本）残留的闹钟。
     *
     * 那个版本没有登记"挂过哪些闹钟"，只能按任务 id 反推 PendingIntent 去取消；
     * 只做一次（之后由新版本自己的对账列表管）。清不掉也不会崩：老广播进来没有
     * 新的类型字段，会直接返回。
     */
    private suspend fun clearLegacyAlarms(context: Context) {
        if (ReminderPrefs.legacyAlarmsCleared(context)) return
        val am = context.getSystemService(AlarmManager::class.java)
        val maxId = runCatching {
            AppDatabase.get(context).taskDao().maxTaskId() ?: 0L
        }.getOrDefault(0L)
        if (am != null && maxId in 1L..10_000L) {
            for (id in 1L..maxId) {
                runCatching {
                    val legacy = Intent(context, ReminderReceiver::class.java).apply {
                        action = "app.quipo.REMIND_$id"
                        putExtra("extra_task_id", id)
                    }
                    val pi = PendingIntent.getBroadcast(
                        context,
                        id.toInt(),
                        legacy,
                        PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE
                    )
                    if (pi != null) {
                        am.cancel(pi)
                        pi.cancel()
                    }
                }
            }
        }
        ReminderPrefs.setLegacyAlarmsCleared(context)
    }

    fun cancel(context: Context, type: ReminderType, refId: Long) {
        val am = context.getSystemService(AlarmManager::class.java) ?: return
        runCatching {
            am.cancel(alarmIntent(context, ReminderSpec(type, refId, 0L, ReminderStrength.NOTIFICATION)))
        }
    }

    private fun alarmIntent(context: Context, spec: ReminderSpec): PendingIntent {
        val intent = Intent(context, ReminderReceiver::class.java).apply {
            action = "$ACTION_BASE.${spec.type.name}.${spec.refId}.${spec.slot}"
            putExtra(ReminderReceiver.EXTRA_TYPE, spec.type.name)
            putExtra(ReminderReceiver.EXTRA_REF_ID, spec.refId)
            putExtra(ReminderReceiver.EXTRA_TITLE, spec.title)
            putExtra(ReminderReceiver.EXTRA_BODY, spec.body)
            putExtra(ReminderReceiver.EXTRA_STRENGTH, spec.strength.code)
            putExtra(ReminderReceiver.EXTRA_TRIGGER_AT, spec.triggerAt)
            putExtra(ReminderReceiver.EXTRA_TEST, spec.test)
            putExtra(ReminderReceiver.EXTRA_SNOOZE, spec.snooze)
            spec.occurrenceDay?.let { putExtra(ReminderReceiver.EXTRA_OCCURRENCE_DAY, it) }
            if (spec.occurrenceTaskUuid.isNotBlank()) {
                putExtra(ReminderReceiver.EXTRA_OCCURRENCE_TASK_UUID, spec.occurrenceTaskUuid)
            }
        }
        return PendingIntent.getBroadcast(
            context,
            spec.requestCode,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    private fun showIntent(context: Context, spec: ReminderSpec): PendingIntent {
        val intent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        return PendingIntent.getActivity(
            context,
            spec.requestCode + 7,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    // ---------------- 投递 ----------------

    fun canPost(context: Context): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(
                    context,
                    Manifest.permission.POST_NOTIFICATIONS
                ) != PackageManager.PERMISSION_GRANTED
            ) return false
        }
        return NotificationManagerCompat.from(context).areNotificationsEnabled()
    }

    fun canScheduleExact(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return true
        val am = context.getSystemService(AlarmManager::class.java) ?: return false
        return am.canScheduleExactAlarms()
    }

    /** 免打扰时段内（支持跨零点，例如 23:00–07:00）。 */
    fun isQuietNow(context: Context): Boolean {
        if (!ReminderPrefs.quietEnabled(context)) return false
        val now = java.time.LocalTime.now()
        val minute = now.hour * 60 + now.minute
        val start = ReminderPrefs.quietStart(context)
        val end = ReminderPrefs.quietEnd(context)
        return if (start <= end) {
            minute in start until end
        } else {
            minute >= start || minute < end
        }
    }

    /** 真正投递时用的强度：静默时段把提示音降成静默；闹铃不受影响（用户显式选择的强提醒）。 */
    fun effectiveStrength(context: Context, type: ReminderType): ReminderStrength {
        val base = ReminderPrefs.strength(context, type)
        return if (base != ReminderStrength.ALARM && isQuietNow(context)) ReminderStrength.SILENT else base
    }

    /**
     * 到点后真正发一条提醒。
     *
     * @return 是否成功发出（被权限/开关挡掉时返回 false，交给"错过补齐"兜底）
     */
    fun deliver(context: Context, spec: ReminderSpec): Boolean {
        if (!ReminderPrefs.enabled(context)) return false
        if (!spec.test && !ReminderPrefs.typeEnabled(context, spec.type)) return false
        if (!canPost(context)) return false
        NotificationChannels.ensure(context)

        // spec 里带的是"这条提醒想用多强"（规划时按分类默认值填好，测试/稍后可以覆盖）；
        // 只有免打扰会把非闹铃降成静默。
        val strength = if (spec.strength == ReminderStrength.ALARM) {
            ReminderStrength.ALARM
        } else if (isQuietNow(context)) {
            ReminderStrength.SILENT
        } else {
            spec.strength
        }
        val alarm = strength == ReminderStrength.ALARM && spec.type != ReminderType.DIGEST
        val channelId = when (strength) {
            ReminderStrength.ALARM -> NotificationChannels.alarmChannel(context)
            ReminderStrength.SILENT -> NotificationChannels.silentChannel(context)
            ReminderStrength.NOTIFICATION -> NotificationChannels.reminderChannel(context)
        }

        // 渠道被用户在系统设置里关了：notify() 不会报错，但用户什么都看不到。
        // 这种情况不能算"已发"，要返回 false 让"错过补齐"兜底。
        if (NotificationChannels.isBlocked(context, channelId)) {
            android.util.Log.w("ReminderDeliver", "渠道被关闭 channel=$channelId")
            return false
        }

        val openPi = openIntent(context, spec)
        val actions = actionsFor(context, spec)

        val builder = NotificationCompat.Builder(context, channelId)
            .setSmallIcon(R.drawable.ic_stat_quipo)
            .setContentTitle(spec.title.ifBlank { "提醒" })
            .setContentText(spec.body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(spec.body))
            .setPriority(NotificationCompat.PRIORITY_MAX)
            .setCategory(if (alarm) NotificationCompat.CATEGORY_ALARM else NotificationCompat.CATEGORY_REMINDER)
            .setAutoCancel(!alarm)
            .setOngoing(alarm)
            .setContentIntent(openPi)

        if (alarm) {
            builder.setFullScreenIntent(alarmActivityIntent(context, spec, soft = false), true)
        } else if (ReminderPrefs.wakeScreen(context)) {
            // 普通提醒也想亮屏：fullScreenIntent 只在屏幕关闭/锁屏时才会真的弹出来，
            // 所以不会在用户玩手机时突然盖住界面。
            builder.setFullScreenIntent(alarmActivityIntent(context, spec, soft = true), true)
        }
        actions.forEach { builder.addAction(it) }

        if (!postNotification(context, spec.requestCode, builder.build())) return false

        if (alarm) {
            // 闹铃服务起不来（例如非精确闹钟触发时系统禁止后台启动前台服务）：
            // 改发到带系统闹钟音的兜底渠道，保证至少能听到声音/看到全屏通知。
            if (!AlarmRingingService.start(context, spec)) {
                postSoundFallback(context, spec, spec.requestCode, alarm = true)
            }
        } else if (strength != ReminderStrength.SILENT) {
            // 普通提醒的提示音由 App 自己播（用闹钟音量），不依赖系统通知渠道声音；
            // 注意这里看的是降级后的 strength（免打扰时段会被降成 SILENT，不能再用 spec.strength 判断）。
            if (!ReminderSoundService.start(context, spec)) {
                postSoundFallback(context, spec, spec.requestCode, alarm = false)
            }
        }
        return true
    }

    /**
     * 发通知的唯一入口：显式做 POST_NOTIFICATIONS 运行时权限检查。
     *
     * lint 的 MissingPermission 无法跨 [canPost] 识别检查，所以这里再显式查一次并标注 suppress；
     * 返回值表示通知是否真的交给了系统（失败时调用方要按「没发出去」处理，交给错过补齐兜底）。
     */
    @SuppressLint("MissingPermission")
    internal fun postNotification(context: Context, id: Int, notification: Notification): Boolean {
        if (!canPost(context)) return false
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) return false
        return runCatching { NotificationManagerCompat.from(context).notify(id, notification) }.isSuccess
    }

    /**
     * 声音兜底：App 自己播不了声音时，把同一条通知改发到「带系统声音的兜底渠道」。
     *
     * 用同一个通知 id 覆盖先前那条静音通知（避免用户看到两条重复提醒）；渠道是带声音的，
     * 系统会按通知/闹钟音量播放。兜底渠道的配置由 [NotificationChannels] 统一维护。
     *
     * @return 是否成功发出兜底通知
     */
    internal fun postSoundFallback(
        context: Context,
        spec: ReminderSpec,
        notificationId: Int,
        alarm: Boolean
    ): Boolean {
        if (!canPost(context)) return false
        NotificationChannels.ensure(context)
        val channelId = if (alarm) {
            NotificationChannels.fallbackAlarmChannel(context)
        } else {
            NotificationChannels.fallbackReminderChannel(context)
        }
        if (NotificationChannels.isBlocked(context, channelId)) {
            android.util.Log.w("ReminderDeliver", "兜底渠道被关闭 channel=$channelId")
            return false
        }
        val builder = NotificationCompat.Builder(context, channelId)
            .setSmallIcon(R.drawable.ic_stat_quipo)
            .setContentTitle(spec.title.ifBlank { "提醒" })
            .setContentText(spec.body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(spec.body))
            .setPriority(NotificationCompat.PRIORITY_MAX)
            .setCategory(if (alarm) NotificationCompat.CATEGORY_ALARM else NotificationCompat.CATEGORY_REMINDER)
            .setAutoCancel(!alarm)
            .setOngoing(alarm)
            .setContentIntent(openIntent(context, spec))
        if (alarm) {
            builder.setFullScreenIntent(alarmActivityIntent(context, spec, soft = false), true)
        } else if (ReminderPrefs.wakeScreen(context)) {
            builder.setFullScreenIntent(alarmActivityIntent(context, spec, soft = true), true)
        }
        actionsFor(context, spec).forEach { builder.addAction(it) }
        return postNotification(context, notificationId, builder.build())
    }

    /** 给动作按钮用：把特有的动作放到点。 */
    private fun actionsFor(
        context: Context,
        spec: ReminderSpec
    ): List<NotificationCompat.Action> {
        if (spec.type == ReminderType.DIGEST || spec.type == ReminderType.COURSE) return emptyList()
        val doneLabel = when (spec.type) {
            ReminderType.TASK -> "完成"
            ReminderType.HABIT -> "打卡"
            ReminderType.MEMO -> "知道了"
            ReminderType.POMODORO -> "知道了"
            else -> "完成"
        }
        return listOf(
            NotificationCompat.Action.Builder(
                0,
                doneLabel,
                actionIntent(context, spec, ReminderActionReceiver.ACTION_DONE)
            ).build(),
            NotificationCompat.Action.Builder(
                0,
                "稍后",
                actionIntent(context, spec, ReminderActionReceiver.ACTION_SNOOZE)
            ).build()
        )
    }

    private fun actionIntent(context: Context, spec: ReminderSpec, action: String): PendingIntent {
        val intent = Intent(context, ReminderActionReceiver::class.java).apply {
            this.action = action
            putExtra(ReminderActionReceiver.EXTRA_TYPE, spec.type.name)
            putExtra(ReminderActionReceiver.EXTRA_REF_ID, spec.refId)
            putExtra(ReminderActionReceiver.EXTRA_TITLE, spec.title)
            putExtra(ReminderActionReceiver.EXTRA_BODY, spec.body)
            putExtra(ReminderActionReceiver.EXTRA_NOTIFICATION_ID, notificationIdFor(spec))
            spec.occurrenceDay?.let { putExtra(ReminderActionReceiver.EXTRA_OCCURRENCE_DAY, it) }
            if (spec.occurrenceTaskUuid.isNotBlank()) {
                putExtra(ReminderActionReceiver.EXTRA_OCCURRENCE_TASK_UUID, spec.occurrenceTaskUuid)
            }
        }
        return PendingIntent.getBroadcast(
            context,
            spec.requestCode * 10 + (action.hashCode() and 0xF),
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    private fun openIntent(context: Context, spec: ReminderSpec): PendingIntent {
        val intent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            when (spec.type) {
                ReminderType.TASK -> putExtra(EXTRA_TASK_ID, spec.refId)
                ReminderType.MEMO -> putExtra(EXTRA_MEMO_ID, spec.refId)
                ReminderType.HABIT -> putExtra(EXTRA_OPEN_HABITS, true)
                else -> Unit
            }
        }
        return PendingIntent.getActivity(
            context,
            spec.requestCode + 3,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    private fun alarmActivityIntent(
        context: Context,
        spec: ReminderSpec,
        soft: Boolean
    ): PendingIntent {
        val intent = Intent(context, AlarmActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra(ReminderReceiver.EXTRA_TYPE, spec.type.name)
            putExtra(ReminderReceiver.EXTRA_REF_ID, spec.refId)
            putExtra(ReminderReceiver.EXTRA_TITLE, spec.title)
            putExtra(ReminderReceiver.EXTRA_BODY, spec.body)
            putExtra(ReminderActionReceiver.EXTRA_NOTIFICATION_ID, notificationIdFor(spec))
            spec.occurrenceDay?.let { putExtra(ReminderReceiver.EXTRA_OCCURRENCE_DAY, it) }
            if (spec.occurrenceTaskUuid.isNotBlank()) {
                putExtra(ReminderReceiver.EXTRA_OCCURRENCE_TASK_UUID, spec.occurrenceTaskUuid)
            }
            putExtra(AlarmActivity.EXTRA_SOFT, soft)
        }
        return PendingIntent.getActivity(
            context,
            spec.requestCode + 5,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    /** 稍后提醒：按设置间隔重排一条同类型提醒。 */
    fun snooze(context: Context, spec: ReminderSpec) {
        synchronized(scheduleLock) {
            if (spec.type == ReminderType.POMODORO && !pomodoroRemindersEnabled(context)) {
                // F09 A3：关闭时点番茄提醒的「稍后」不应再排一条将来会响的闹钟。
                ReminderPrefs.removeSnooze(context, ReminderType.POMODORO, spec.refId, spec.occurrenceDay)
                return
            }
            val at = System.currentTimeMillis() + ReminderPrefs.snoozeMinutes(context) * 60_000L
            val snoozed = spec.copy(
                triggerAt = at,
                // 给稍后单独一个槽位，别和"原计划"那条互相覆盖
                slot = (at / 60_000L) % 100_000L,
                snooze = true,
                test = false
            )
            schedule(context, snoozed)
            // 记进"稍后列表"：对账时会被重新挂上（否则任何一次数据变化都会把它清掉）
            ReminderPrefs.addSnooze(context, snoozed)
            ReminderPrefs.setScheduledKeys(context, ReminderPrefs.scheduledKeys(context) + snoozed.key)
        }
    }

    /** 立即测试一条提醒（设置页用）。 */
    fun testNow(context: Context, alarm: Boolean) {
        val type = if (alarm) ReminderType.TASK else ReminderType.MEMO
        val spec = ReminderSpec(
            type = ReminderType.COURSE,
            refId = 999_999L,
            triggerAt = System.currentTimeMillis(),
            strength = if (alarm) ReminderStrength.ALARM else ReminderStrength.NOTIFICATION,
            title = if (alarm) "测试闹铃" else "测试提醒",
            body = "看到这条就说明这台设备的提醒能正常工作",
            test = true
        )
        deliver(context, spec)
    }

    /**
     * 番茄钟阶段结束的通知（不走闹钟表，直接投递）。
     *
     * 通知上带「知道了 / 稍后」：稍后会把同一条番茄提醒延后重发（走 POMODORO 通知路径，
     * 不落库、不推进番茄状态机），见 [ReminderReceiver] 与 [snooze]。
     *
     * @return 通知是否成功发到通知栏
     */
    fun showPomodoro(context: Context, title: String, content: String): Boolean {
        if (!pomodoroRemindersEnabled(context)) {
            // 总开关/番茄分类关闭：不投递、不响铃，并清掉可能残留的番茄提醒通知。
            cancelNotification(context, POMODORO_NOTIFICATION_ID)
            return false
        }
        if (!canPost(context)) return false
        NotificationChannels.ensure(context)
        val strength = effectiveStrength(context, ReminderType.POMODORO)
        val channelId = when (strength) {
            ReminderStrength.ALARM -> NotificationChannels.alarmChannel(context)
            ReminderStrength.SILENT -> NotificationChannels.silentChannel(context)
            else -> NotificationChannels.reminderChannel(context)
        }
        val spec = ReminderSpec(
            type = ReminderType.POMODORO,
            refId = 0L,
            triggerAt = System.currentTimeMillis(),
            strength = strength,
            title = title,
            body = content
        )
        val open = PendingIntent.getActivity(
            context,
            990_500,
            Intent(context, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val builder = NotificationCompat.Builder(context, channelId)
            .setSmallIcon(R.drawable.ic_stat_quipo)
            .setContentTitle(title)
            .setContentText(content)
            .setStyle(NotificationCompat.BigTextStyle().bigText(content))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_REMINDER)
            .setAutoCancel(true)
            .setContentIntent(open)
        actionsFor(context, spec).forEach { builder.addAction(it) }
        val posted = postNotification(context, POMODORO_NOTIFICATION_ID, builder.build())
        if (strength != ReminderStrength.SILENT) {
            if (strength == ReminderStrength.ALARM) {
                if (!AlarmRingingService.start(context, spec)) {
                    postSoundFallback(context, spec, POMODORO_NOTIFICATION_ID, alarm = true)
                }
            } else if (!ReminderSoundService.start(context, spec)) {
                postSoundFallback(context, spec, POMODORO_NOTIFICATION_ID, alarm = false)
            }
        }
        return posted
    }

    /** 60 秒后的测试提醒：用来验证"退到后台还能不能响"。 */
    fun scheduleTestIn(context: Context, delaySeconds: Long, alarm: Boolean) {
        val spec = ReminderSpec(
            type = ReminderType.COURSE,
            refId = 999_998L,
            triggerAt = System.currentTimeMillis() + delaySeconds * 1000,
            strength = if (alarm) ReminderStrength.ALARM else ReminderStrength.NOTIFICATION,
            title = if (alarm) "测试闹铃" else "测试提醒",
            body = if (alarm) "闹铃能响就说明精确闹钟和后台都正常" else "提示音能响就说明通知权限正常",
            test = true
        )
        schedule(context, spec)
    }

    fun cancelNotification(context: Context, id: Int) {
        runCatching { NotificationManagerCompat.from(context).cancel(id) }
    }

    // ---------------- 番茄钟（后台也要响） ----------------

    /** 给番茄钟排一个"这一轮结束"的精确闹钟。 */
    fun schedulePomodoro(context: Context, endAt: Long, token: String) {
        if (!pomodoroRemindersEnabled(context)) {
            cancelPomodoro(context, token)
            return
        }
        val am = context.getSystemService(AlarmManager::class.java) ?: return
        val pi = pomodoroIntent(context, token)
        runCatching {
            // 同样用系统闹钟通道，避免 Doze 里被推迟（番茄结束必须准点弹）
            if (canScheduleExact(context)) {
                am.setAlarmClock(AlarmManager.AlarmClockInfo(endAt, showIntent(context, pomodoroSpec(token))), pi)
            } else {
                am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, endAt, pi)
            }
        }
    }

    fun cancelPomodoro(context: Context, token: String) {
        val am = context.getSystemService(AlarmManager::class.java) ?: return
        runCatching { am.cancel(pomodoroIntent(context, token)) }
    }

    private fun pomodoroIntent(context: Context, token: String): PendingIntent {
        val intent = Intent(context, ReminderReceiver::class.java).apply {
            action = "$ACTION_BASE.POMODORO.$token"
            putExtra(ReminderReceiver.EXTRA_TYPE, ReminderType.POMODORO.name)
            putExtra(ReminderReceiver.EXTRA_REF_ID, 0L)
            putExtra(ReminderReceiver.EXTRA_TOKEN, token)
        }
        return PendingIntent.getBroadcast(
            context,
            990_300 + (token.hashCode() and 0x3FF),
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    private fun pomodoroSpec(token: String) = ReminderSpec(
        type = ReminderType.POMODORO,
        refId = 0L,
        triggerAt = System.currentTimeMillis(),
        strength = ReminderStrength.NOTIFICATION,
        title = "番茄钟",
        body = token
    )

    fun formatMinutesBefore(context: Context, minutes: Int): String =
        if (minutes <= 0) "到点时" else "提前 $minutes 分钟"

    fun reminderTimeText(triggerAt: Long): String = DateLabels.time(triggerAt)

    const val EXTRA_TASK_ID = "extra_task_id"
    const val EXTRA_MEMO_ID = "extra_memo_id"
    const val EXTRA_OPEN_HABITS = "extra_open_habits"

    /** 番茄提醒通知的固定 id（与番茄常驻倒计时通知 0x504F4D 区分开）。 */
    const val POMODORO_NOTIFICATION_ID = 990_500

    /** 一条 spec 对应的提醒通知 id：番茄提醒固定，其余用 requestCode。 */
    fun notificationIdFor(spec: ReminderSpec): Int =
        if (spec.type == ReminderType.POMODORO) POMODORO_NOTIFICATION_ID else spec.requestCode

    // ---------------- 番茄开关（F09 A3） ----------------

    /** 番茄提醒是否允许：总开关 + 「番茄钟结束」分类开关都开。 */
    fun pomodoroRemindersEnabled(context: Context): Boolean =
        ReminderPrefs.enabled(context) && ReminderPrefs.typeEnabled(context, ReminderType.POMODORO)

    /**
     * 关闭番茄提醒时的清理：取消当前 run 的结束闹钟、收起番茄提醒通知、
     * 丢掉已登记的番茄「稍后」（对应的闹钟由 [cancelAll] 按 scheduledKeys 取消）。
     */
    private fun clearPomodoroArtifacts(context: Context) {
        PomodoroRunStore.load(context)?.token?.let { token ->
            runCatching { cancelPomodoro(context, token) }
        }
        cancelNotification(context, POMODORO_NOTIFICATION_ID)
        val snoozes = ReminderPrefs.loadSnoozes(context)
        if (snoozes.any { it.type == ReminderType.POMODORO }) {
            ReminderPrefs.saveSnoozes(context, snoozes.filterNot { it.type == ReminderType.POMODORO })
        }
    }

    /** 按开关把当前番茄 run 的结束闹钟对齐（幂等；不推进番茄状态机）。 */
    private fun syncPomodoroAlarm(context: Context, now: Long) {
        val run = PomodoroRunStore.load(context)
        if (run == null || run.token.isBlank()) {
            if (!pomodoroRemindersEnabled(context)) cancelNotification(context, POMODORO_NOTIFICATION_ID)
            return
        }
        if (pomodoroRemindersEnabled(context) && !run.paused && !run.handled && run.endAt > now) {
            schedulePomodoro(context, run.endAt, run.token)
        } else {
            runCatching { cancelPomodoro(context, run.token) }
            if (!pomodoroRemindersEnabled(context)) cancelNotification(context, POMODORO_NOTIFICATION_ID)
        }
    }

    /** 当前时间（便于测试替换的点，保持简单）。 */
    fun now(): Long = Instant.now().toEpochMilli()
}
