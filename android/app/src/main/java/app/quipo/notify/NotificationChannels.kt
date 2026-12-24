package app.quipo.notify

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.media.AudioAttributes
import android.media.RingtoneManager
import android.net.Uri
import android.os.Build

/**
 * 系统通知渠道：4 个主渠道 + 2 个声音兜底渠道。
 *
 * 为什么这样定：
 * - 之前按"类型 × 强度"拆了十几个渠道，用户要在系统设置里挨个开，而且一改声音就得升版本重建，
 *   用户之前的系统设置会全部丢失——这就是"明明开了又被关掉"的原因。
 * - 主渠道（提醒 / 静默提醒 / 闹铃 / 进行中）**声音一律为空**，提示音和铃声由 App 自己播放
 *   （见 [ReminderSoundService]、[AlarmRingingService]），所以平时不需要重建渠道，
 *   用户在系统里改的设置也不会被重置。
 * - 但 App 自己播声音依赖「能在后台启动前台服务」。非精确闹钟（没有精确闹钟权限时的降级路径）
 *   从后台触发时，Android 12+ 可能禁止启动前台服务——这时只能退回到系统通知渠道自己出声。
 *   所以额外保留两个**带系统声音的兜底渠道**（提醒兜底 / 闹铃兜底），只在 App 播不了声音时
 *   把同一条通知重新发到兜底渠道上，由系统按通知/闹钟音量播放。
 * - 勿扰穿透（bypassDnd）只能在创建渠道时设置；而「勿扰访问」权限往往是用户之后才授予的。
 *   所以 ensure 会比对渠道指纹：权限/开关/声音/版本变化时只重建对应渠道（删掉旧的重建），
 *   平时（指纹没变）绝不重建，避免重置用户手动改过的渠道设置。
 */
object NotificationChannels {

    private const val REMINDER = "reminder"
    private const val SILENT = "silent"
    private const val ALARM = "alarm"
    /** 常驻通知（番茄钟倒计时、后台同步）：最低重要度、静音、不震动。 */
    private const val ONGOING = "ongoing"
    /** 声音兜底渠道：只有在 App 无法自己播放提示音/闹铃时才用（渠道本身带系统声音）。 */
    private const val FALLBACK_REMINDER = "fallback_reminder"
    private const val FALLBACK_ALARM = "fallback_alarm"

    fun reminderChannel(context: Context): String = REMINDER

    fun silentChannel(context: Context): String = SILENT

    fun alarmChannel(context: Context): String = ALARM

    fun ongoingChannel(context: Context): String = ONGOING

    fun fallbackReminderChannel(context: Context): String = FALLBACK_REMINDER

    fun fallbackAlarmChannel(context: Context): String = FALLBACK_ALARM

    /** ensure 对每个渠道做了什么；测试用，也方便排查为什么渠道被重建。 */
    internal enum class ChannelAction { CREATE, KEEP, ADOPT, REBUILD }

    /**
     * 渠道处理决策（纯函数，可单测）：
     * - 不存在 → CREATE；
     * - 指纹一致 → KEEP（绝不重建，保留用户手动设置）；
     * - 没有指纹但现状已符合期望 → ADOPT（升级接管，不重建）；
     * - 其余（指纹变化 / 旧渠道现状不符）→ REBUILD（删掉重建）。
     */
    internal fun decideChannelAction(
        exists: Boolean,
        storedSignature: String?,
        desiredSignature: String,
        existingMatchesDesired: Boolean
    ): ChannelAction = when {
        !exists -> ChannelAction.CREATE
        storedSignature == desiredSignature -> ChannelAction.KEEP
        storedSignature == null && existingMatchesDesired -> ChannelAction.ADOPT
        else -> ChannelAction.REBUILD
    }

    /** 一个渠道「应该长什么样」。fingerprint 里包含所有创建后不可改的配置。 */
    private data class ChannelSpec(
        val id: String,
        val name: String,
        val description: String,
        val importance: Int,
        val vibrate: Boolean,
        val bypassDnd: Boolean = false,
        val soundUri: Uri? = null,
        val soundUsage: Int = AudioAttributes.USAGE_NOTIFICATION,
        val fingerprint: String
    )

    /**
     * 确保渠道存在且与当前设置一致。
     *
     * - 渠道不存在 → 新建；
     * - 指纹没变 → 什么都不做（保留用户在系统里对渠道的手动调整）；
     * - 指纹变了（勿扰权限刚授予、穿透开关/震动/声音/渠道版本变化）→ 删掉重建；
     * - 老版本升级上来、渠道存在但没有指纹 → 先看现状是否已经和期望一致，一致就只补记指纹，
     *   不一致才重建（避免升级后把本来正确的渠道又重置一遍）。
     */
    fun ensure(context: Context) {
        ensureActions(context)
    }

    /**
     * 与 [ensure] 相同，但返回每个渠道本次采取的动作（测试与排查用）。
     */
    @androidx.annotation.VisibleForTesting
    @Synchronized
    internal fun ensureActions(context: Context): Map<String, ChannelAction> {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return emptyMap()
        val mgr = context.getSystemService(NotificationManager::class.java) ?: return emptyMap()
        val actions = LinkedHashMap<String, ChannelAction>()

        specs(context, mgr).forEach { spec ->
            val existing = mgr.getNotificationChannel(spec.id)
            val stored = ReminderPrefs.channelSignature(context, spec.id)
            val action = decideChannelAction(
                exists = existing != null,
                storedSignature = stored,
                desiredSignature = spec.fingerprint,
                existingMatchesDesired = existing != null && matchesExisting(existing, spec)
            )
            actions[spec.id] = action
            when (action) {
                ChannelAction.CREATE -> {
                    createChannel(mgr, spec)
                    ReminderPrefs.setChannelSignature(context, spec.id, spec.fingerprint)
                }

                ChannelAction.KEEP -> Unit // 没变化：不重建，保留用户手动设置

                ChannelAction.ADOPT -> {
                    // 升级上来的旧渠道且现状已经符合期望：只补记指纹
                    ReminderPrefs.setChannelSignature(context, spec.id, spec.fingerprint)
                }

                ChannelAction.REBUILD -> {
                    runCatching { mgr.deleteNotificationChannel(spec.id) }
                    createChannel(mgr, spec)
                    ReminderPrefs.setChannelSignature(context, spec.id, spec.fingerprint)
                }
            }
        }

        // 旧命名方案（按类型拆的 task_v1 / habit_v1 / ... 以及带版本号的）一次性清掉。
        // 之后不再删除任何非重建渠道，避免把用户在系统里做的设置重置掉。
        if (!ReminderPrefs.legacyChannelsCleaned(context)) {
            mgr.notificationChannels.forEach { channel ->
                val id = channel.id
                val legacy = id != REMINDER && id != SILENT && id != ALARM && id != ONGOING &&
                    id != FALLBACK_REMINDER && id != FALLBACK_ALARM && (
                        id.startsWith("task") || id.startsWith("habit") || id.startsWith("memo") ||
                            id.startsWith("course") || id.startsWith("pomodoro") || id.startsWith("digest") ||
                            id.startsWith("alarm_v") || id.startsWith("reminder_v") || id.startsWith("silent_v") ||
                            id == "schedule_reminders"
                        )
                if (legacy) runCatching { mgr.deleteNotificationChannel(id) }
            }
            ReminderPrefs.setLegacyChannelsCleaned(context)
        }
        return actions
    }

    private fun specs(context: Context, mgr: NotificationManager): List<ChannelSpec> {
        val version = ReminderPrefs.channelVersion(context)
        val vibrate = ReminderPrefs.vibrate(context)
        val canBypassDnd = ReminderPrefs.alarmBypassDnd(context) &&
            runCatching { mgr.isNotificationPolicyAccessGranted }.getOrDefault(false)
        val notifSound = ReminderPrefs.notifSound(context)
        val alarmSound = ReminderPrefs.alarmSound(context)

        val fallbackReminderSound = notificationSoundUri(notifSound)
        val fallbackAlarmSound = alarmSoundUri(alarmSound)

        return listOf(
            ChannelSpec(
                id = REMINDER,
                name = "提醒",
                description = "到点提醒（声音由 App 自己播放，系统里显示为静音是正常的）",
                importance = NotificationManager.IMPORTANCE_HIGH,
                vibrate = vibrate,
                fingerprint = "reminder:v$version:vib=$vibrate"
            ),
            ChannelSpec(
                id = SILENT,
                name = "静默提醒",
                description = "只进通知栏，不响不震",
                importance = NotificationManager.IMPORTANCE_LOW,
                vibrate = false,
                fingerprint = "silent:static"
            ),
            ChannelSpec(
                id = ALARM,
                name = "闹铃",
                description = "全屏闹铃（声音由 App 以闹钟音量播放）",
                importance = NotificationManager.IMPORTANCE_HIGH,
                vibrate = true,
                bypassDnd = canBypassDnd,
                fingerprint = "alarm:v$version:bypass=$canBypassDnd"
            ),
            ChannelSpec(
                id = ONGOING,
                name = "进行中",
                description = "番茄钟倒计时、后台同步等常驻通知（静音）",
                importance = NotificationManager.IMPORTANCE_LOW,
                vibrate = false,
                fingerprint = "ongoing:static"
            ),
            ChannelSpec(
                id = FALLBACK_REMINDER,
                name = "提醒 · 声音兜底",
                description = "App 无法后台播放提示音时，由系统按通知音量播放（仅兜底用）",
                importance = NotificationManager.IMPORTANCE_HIGH,
                vibrate = vibrate,
                soundUri = fallbackReminderSound,
                soundUsage = AudioAttributes.USAGE_NOTIFICATION,
                fingerprint = "fallback_reminder:v$version:snd=${notifSound.orEmpty()}:vib=$vibrate"
            ),
            ChannelSpec(
                id = FALLBACK_ALARM,
                name = "闹铃 · 声音兜底",
                description = "App 无法后台响铃时，由系统按闹钟音量播放（仅兜底用）",
                importance = NotificationManager.IMPORTANCE_HIGH,
                vibrate = true,
                bypassDnd = canBypassDnd,
                soundUri = fallbackAlarmSound,
                soundUsage = AudioAttributes.USAGE_ALARM,
                fingerprint = "fallback_alarm:v$version:snd=${alarmSound.orEmpty()}:bypass=$canBypassDnd"
            )
        )
    }

    private fun notificationSoundUri(custom: String?): Uri? =
        custom?.let { runCatching { Uri.parse(it) }.getOrNull() }
            ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION)
            ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM)

    private fun alarmSoundUri(custom: String?): Uri? =
        custom?.let { runCatching { Uri.parse(it) }.getOrNull() }
            ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM)
            ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION)

    /**
     * 没有指纹的老渠道是否已经符合期望配置（升级接管用）。
     * 只比较能在系统里观察到的关键项：勿扰穿透、震动、兜底渠道的音频用途。
     */
    private fun matchesExisting(existing: NotificationChannel, spec: ChannelSpec): Boolean = when (spec.id) {
        ALARM -> existing.canBypassDnd() == spec.bypassDnd
        REMINDER -> existing.shouldVibrate() == spec.vibrate
        FALLBACK_ALARM -> existing.canBypassDnd() == spec.bypassDnd && existing.audioAttributes?.usage == spec.soundUsage
        FALLBACK_REMINDER -> existing.shouldVibrate() == spec.vibrate && existing.audioAttributes?.usage == spec.soundUsage
        // 静默/常驻渠道只有固定配置，老渠道直接接管
        else -> true
    }

    private fun createChannel(mgr: NotificationManager, spec: ChannelSpec) {
        val channel = NotificationChannel(spec.id, spec.name, spec.importance).apply {
            this.description = spec.description
            enableVibration(spec.vibrate)
            if (spec.vibrate) vibrationPattern = longArrayOf(0, 220, 120, 220)
            if (spec.soundUri != null) {
                // 兜底渠道：由系统出声，使用通知/闹钟音频用途
                val attrs = AudioAttributes.Builder()
                    .setUsage(spec.soundUsage)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                    .build()
                setSound(spec.soundUri, attrs)
            } else {
                // 主渠道静音：声音由 App 用 MediaPlayer/Ringtone 自己播，避免被系统"静音渠道"吞掉
                setSound(null, null)
            }
            enableLights(true)
            if (spec.bypassDnd) runCatching { setBypassDnd(true) }
        }
        mgr.createNotificationChannel(channel)
    }

    /** 某个渠道是否被用户在系统里关了。 */
    fun isBlocked(context: Context, channelId: String): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return false
        val mgr = context.getSystemService(NotificationManager::class.java) ?: return false
        val channel = mgr.getNotificationChannel(channelId) ?: return false
        return channel.importance == NotificationManager.IMPORTANCE_NONE
    }

    /** 可靠性检查：返回各渠道的问题描述（没有问题的项不返回）。 */
    fun describe(context: Context): List<String> {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return emptyList()
        val mgr = context.getSystemService(NotificationManager::class.java) ?: return emptyList()
        val issues = mutableListOf<String>()
        listOf(
            "提醒" to REMINDER,
            "静默" to SILENT,
            "闹铃" to ALARM,
            "提醒兜底" to FALLBACK_REMINDER,
            "闹铃兜底" to FALLBACK_ALARM
        ).forEach { (label, id) ->
            val channel = mgr.getNotificationChannel(id) ?: return@forEach
            if (channel.importance == NotificationManager.IMPORTANCE_NONE) {
                issues += "「$label」渠道被系统关闭"
            }
        }
        return issues
    }
}
