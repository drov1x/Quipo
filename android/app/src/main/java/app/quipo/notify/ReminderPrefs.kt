package app.quipo.notify

import android.content.Context

/**
 * 提醒偏好（本地，不同步）：开关、分类强度、声音、震动、免打扰、稍后间隔、测试记录。
 *
 * 为什么不进同步：每台设备怎么响是设备自己的事（平板在客厅响、手机在口袋里响，
 * 需求本来就不一样）；数据本身（任务的提醒时间）已经同步了。
 */
object ReminderPrefs {

    private const val FILE = "reminder_prefs"

    private const val KEY_ENABLED = "enabled"
    private const val KEY_TYPE_ENABLED = "type_enabled_"
    private const val KEY_TYPE_STRENGTH = "type_strength_"
    private const val KEY_QUIET_ENABLED = "quiet_enabled"
    private const val KEY_QUIET_START = "quiet_start"
    private const val KEY_QUIET_END = "quiet_end"
    private const val KEY_ALARM_BYPASS_DND = "alarm_bypass_dnd"
    private const val KEY_SNOOZE_MINUTES = "snooze_minutes"
    private const val KEY_RING_SECONDS = "ring_seconds"
    private const val KEY_VIBRATE = "vibrate"
    private const val KEY_NOTIF_SOUND = "notif_sound"
    private const val KEY_ALARM_SOUND = "alarm_sound"
    private const val KEY_CHANNEL_VERSION = "channel_version"
    private const val KEY_COURSE_MINUTES = "course_minutes"
    private const val KEY_DIGEST_EVENING = "digest_evening"
    private const val KEY_DIGEST_EVENING_MIN = "digest_evening_min"
    private const val KEY_DIGEST_MORNING = "digest_morning"
    private const val KEY_DIGEST_MORNING_MIN = "digest_morning_min"
    private const val KEY_WEEKLY_REVIEW = "weekly_review"
    private const val KEY_WEEKLY_REVIEW_MIN = "weekly_review_min"
    private const val KEY_SCHEDULED = "scheduled_keys"
    private const val KEY_FIRED_PREFIX = "fired_"
    private const val KEY_CATCHUP_READY = "catchup_ready"
    private const val KEY_LEGACY_CLEARED = "legacy_alarms_cleared"
    private const val KEY_SNOOZES = "snoozes"
    private const val KEY_WAKE_SCREEN = "wake_screen"
    private const val KEY_NOTIF_RING_SECONDS = "notif_ring_seconds"
    private const val KEY_LEGACY_CHANNELS_CLEANED = "legacy_channels_cleaned"
    private const val KEY_CHANNEL_SIGNATURE_PREFIX = "channel_sig_"

    private fun sp(context: Context) =
        context.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    // ---------------- 开关 ----------------

    fun enabled(context: Context): Boolean = sp(context).getBoolean(KEY_ENABLED, true)

    fun setEnabled(context: Context, value: Boolean) {
        sp(context).edit().putBoolean(KEY_ENABLED, value).apply()
    }

    /** 默认开：日程/习惯/备忘/番茄；课表与汇总默认关（用户主动开）。 */
    fun typeEnabled(context: Context, type: ReminderType): Boolean =
        sp(context).getBoolean(
            KEY_TYPE_ENABLED + type.name,
            when (type) {
                ReminderType.COURSE, ReminderType.DIGEST -> false
                else -> true
            }
        )

    fun setTypeEnabled(context: Context, type: ReminderType, value: Boolean) {
        sp(context).edit().putBoolean(KEY_TYPE_ENABLED + type.name, value).apply()
    }

    // ---------------- 强度 ----------------

    fun strength(context: Context, type: ReminderType): ReminderStrength =
        ReminderStrength.of(
            sp(context).getInt(
                KEY_TYPE_STRENGTH + type.name,
                // 汇总属于"看一眼就好"，默认静默；其余默认提示音
                if (type == ReminderType.DIGEST) ReminderStrength.SILENT.code
                else ReminderStrength.NOTIFICATION.code
            )
        )

    fun setStrength(context: Context, type: ReminderType, strength: ReminderStrength) {
        sp(context).edit().putInt(KEY_TYPE_STRENGTH + type.name, strength.code).apply()
    }

    // ---------------- 免打扰 ----------------

    fun quietEnabled(context: Context): Boolean = sp(context).getBoolean(KEY_QUIET_ENABLED, false)

    fun setQuietEnabled(context: Context, value: Boolean) {
        sp(context).edit().putBoolean(KEY_QUIET_ENABLED, value).apply()
    }

    /** 默认 23:00 – 07:00。 */
    fun quietStart(context: Context): Int = sp(context).getInt(KEY_QUIET_START, 23 * 60)

    fun setQuietStart(context: Context, minute: Int) {
        sp(context).edit().putInt(KEY_QUIET_START, minute).apply()
    }

    fun quietEnd(context: Context): Int = sp(context).getInt(KEY_QUIET_END, 7 * 60)

    fun setQuietEnd(context: Context, minute: Int) {
        sp(context).edit().putInt(KEY_QUIET_END, minute).apply()
    }

    fun alarmBypassDnd(context: Context): Boolean = sp(context).getBoolean(KEY_ALARM_BYPASS_DND, true)

    fun setAlarmBypassDnd(context: Context, value: Boolean) {
        sp(context).edit().putBoolean(KEY_ALARM_BYPASS_DND, value).apply()
    }

    // ---------------- 声音 / 震动 / 稍后 ----------------

    fun vibrate(context: Context): Boolean = sp(context).getBoolean(KEY_VIBRATE, true)

    fun setVibrate(context: Context, value: Boolean) {
        sp(context).edit().putBoolean(KEY_VIBRATE, value).apply()
    }

    /**
     * 提醒时是否点亮屏幕并弹全屏卡片。
     *
     * 普通通知不会亮屏（系统限制），只有带 fullScreenIntent 的提醒才会；
     * 很多人反馈"放桌上没注意到"，所以默认开，可在应用内关。
     */
    fun wakeScreen(context: Context): Boolean = sp(context).getBoolean(KEY_WAKE_SCREEN, true)

    fun setWakeScreen(context: Context, value: Boolean) {
        sp(context).edit().putBoolean(KEY_WAKE_SCREEN, value).apply()
    }

    /** 普通提醒（非闹铃）提示音播放几秒，默认 8 秒。 */
    fun notifRingSeconds(context: Context): Int = sp(context).getInt(KEY_NOTIF_RING_SECONDS, 8)

    fun setNotifRingSeconds(context: Context, value: Int) {
        sp(context).edit().putInt(KEY_NOTIF_RING_SECONDS, value).apply()
    }

    fun legacyChannelsCleaned(context: Context): Boolean =
        sp(context).getBoolean(KEY_LEGACY_CHANNELS_CLEANED, false)

    fun setLegacyChannelsCleaned(context: Context) {
        sp(context).edit().putBoolean(KEY_LEGACY_CHANNELS_CLEANED, true).apply()
    }

    fun snoozeMinutes(context: Context): Int = sp(context).getInt(KEY_SNOOZE_MINUTES, 10)

    fun setSnoozeMinutes(context: Context, value: Int) {
        sp(context).edit().putInt(KEY_SNOOZE_MINUTES, value).apply()
    }

    fun ringSeconds(context: Context): Int = sp(context).getInt(KEY_RING_SECONDS, 60)

    fun setRingSeconds(context: Context, value: Int) {
        sp(context).edit().putInt(KEY_RING_SECONDS, value).apply()
    }

    /** 提示音 uri（`null` = 跟随系统）。 */
    fun notifSound(context: Context): String? = sp(context).getString(KEY_NOTIF_SOUND, null)

    fun setNotifSound(context: Context, uri: String?) {
        sp(context).edit().putString(KEY_NOTIF_SOUND, uri).apply()
    }

    /** 闹铃音 uri（`null` = 系统闹钟音）。 */
    fun alarmSound(context: Context): String? = sp(context).getString(KEY_ALARM_SOUND, null)

    fun setAlarmSound(context: Context, uri: String?) {
        sp(context).edit().putString(KEY_ALARM_SOUND, uri).apply()
    }

    /**
     * 渠道版本：渠道的声音/震动创建后改不了，所以改这些设置时把版本 +1，
     * 用新 id 重建渠道（旧渠道会被删掉）。
     */
    fun channelVersion(context: Context): Int = sp(context).getInt(KEY_CHANNEL_VERSION, 1)

    fun setChannelVersion(context: Context, value: Int) {
        sp(context).edit().putInt(KEY_CHANNEL_VERSION, value).apply()
    }

    fun bumpChannelVersion(context: Context) {
        sp(context).edit().putInt(KEY_CHANNEL_VERSION, channelVersion(context) + 1).apply()
    }

    /**
     * 某个系统通知渠道「上一次是按什么配置建的」的指纹。
     *
     * 渠道的重要性/声音/震动/勿扰穿透创建后系统不允许修改，只能删掉重建；
     * 但每次 ensure 都重建又会把用户在系统设置里对渠道做的调整重置掉。
     * 所以把建渠道时的配置记下来，只有指纹发生变化（权限、开关、声音、版本变了）才重建。
     */
    fun channelSignature(context: Context, channelId: String): String? =
        sp(context).getString(KEY_CHANNEL_SIGNATURE_PREFIX + channelId, null)

    fun setChannelSignature(context: Context, channelId: String, signature: String) {
        sp(context).edit().putString(KEY_CHANNEL_SIGNATURE_PREFIX + channelId, signature).apply()
    }

    // ---------------- 课表 / 汇总 ----------------

    fun courseMinutes(context: Context): Int = sp(context).getInt(KEY_COURSE_MINUTES, 10)

    fun setCourseMinutes(context: Context, value: Int) {
        sp(context).edit().putInt(KEY_COURSE_MINUTES, value).apply()
    }

    fun digestEvening(context: Context): Boolean = sp(context).getBoolean(KEY_DIGEST_EVENING, true)

    fun setDigestEvening(context: Context, value: Boolean) {
        sp(context).edit().putBoolean(KEY_DIGEST_EVENING, value).apply()
    }

    fun digestEveningMinute(context: Context): Int = sp(context).getInt(KEY_DIGEST_EVENING_MIN, 21 * 60)

    fun setDigestEveningMinute(context: Context, minute: Int) {
        sp(context).edit().putInt(KEY_DIGEST_EVENING_MIN, minute).apply()
    }

    fun digestMorning(context: Context): Boolean = sp(context).getBoolean(KEY_DIGEST_MORNING, false)

    fun setDigestMorning(context: Context, value: Boolean) {
        sp(context).edit().putBoolean(KEY_DIGEST_MORNING, value).apply()
    }

    fun digestMorningMinute(context: Context): Int = sp(context).getInt(KEY_DIGEST_MORNING_MIN, 8 * 60)

    fun setDigestMorningMinute(context: Context, minute: Int) {
        sp(context).edit().putInt(KEY_DIGEST_MORNING_MIN, minute).apply()
    }

    fun weeklyReview(context: Context): Boolean = sp(context).getBoolean(KEY_WEEKLY_REVIEW, false)

    fun setWeeklyReview(context: Context, value: Boolean) {
        sp(context).edit().putBoolean(KEY_WEEKLY_REVIEW, value).apply()
    }

    fun weeklyReviewMinute(context: Context): Int = sp(context).getInt(KEY_WEEKLY_REVIEW_MIN, 20 * 60)

    fun setWeeklyReviewMinute(context: Context, minute: Int) {
        sp(context).edit().putInt(KEY_WEEKLY_REVIEW_MIN, minute).apply()
    }

    // ---------------- 已挂闹钟 / 已发提醒 ----------------

    fun scheduledKeys(context: Context): Set<String> =
        sp(context).getStringSet(KEY_SCHEDULED, emptySet()).orEmpty()

    fun setScheduledKeys(context: Context, keys: Set<String>) {
        sp(context).edit().putStringSet(KEY_SCHEDULED, keys).apply()
    }

    /** 记录某个提醒最近一次实际发出的"档位"，用于错过补齐时避免重复。 */
    fun firedValue(context: Context, key: String): String? =
        sp(context).getString(KEY_FIRED_PREFIX + key, null)

    fun markFired(context: Context, key: String, value: String) {
        sp(context).edit().putString(KEY_FIRED_PREFIX + key, value).apply()
    }

    /**
     * 错过补齐是否已经"初始化"过。
     *
     * 第一次启用提醒功能时，历史数据里本来就有一堆"过期提醒"，
     * 直接补发会炸出一条"你错过了 23 条"，所以首轮只记录不打扰。
     */
    fun catchUpReady(context: Context): Boolean = sp(context).getBoolean(KEY_CATCHUP_READY, false)

    fun setCatchUpReady(context: Context, value: Boolean) {
        sp(context).edit().putBoolean(KEY_CATCHUP_READY, value).apply()
    }

    /** 老版本（单条 REMIND_<id> 格式）的闹钟是否已经清过一遍。 */
    fun legacyAlarmsCleared(context: Context): Boolean =
        sp(context).getBoolean(KEY_LEGACY_CLEARED, false)

    fun setLegacyAlarmsCleared(context: Context) {
        sp(context).edit().putBoolean(KEY_LEGACY_CLEARED, true).apply()
    }

    // ---------------- 稍后提醒 ----------------

    /**
     * 稍后提醒的持久化列表（JSON 字符串）。
     *
     * 为什么要单独存：对账是"算出未来 7 天的提醒 → 全量重挂"，
     * 而稍后提醒对应的数据往往已经不在"未来"里了（比如已经到期的任务），
     * 重规划会把它弄丢，所以对账时要把这张表补回去。
     */
    fun loadSnoozes(context: Context): List<ReminderSpec> {
        val raw = sp(context).getString(KEY_SNOOZES, null) ?: return emptyList()
        return runCatching {
            val array = org.json.JSONArray(raw)
            (0 until array.length()).mapNotNull { i ->
                val obj = array.getJSONObject(i)
                val type = ReminderType.entries.firstOrNull { it.name == obj.optString("type") }
                    ?: return@mapNotNull null
                ReminderSpec(
                    type = type,
                    refId = obj.optLong("refId"),
                    triggerAt = obj.optLong("triggerAt"),
                    strength = ReminderStrength.of(obj.optInt("strength", 1)),
                    title = obj.optString("title"),
                    body = obj.optString("body"),
                    slot = obj.optLong("slot"),
                    snooze = true,
                    occurrenceDay = obj.optLong("occurrenceDay", Long.MIN_VALUE)
                        .takeIf { it != Long.MIN_VALUE },
                    occurrenceTaskUuid = obj.optString("occurrenceTaskUuid")
                )
            }
        }.getOrDefault(emptyList())
    }

    fun saveSnoozes(context: Context, specs: List<ReminderSpec>) {
        val array = org.json.JSONArray()
        specs.forEach { spec ->
            array.put(
                org.json.JSONObject().apply {
                    put("type", spec.type.name)
                    put("refId", spec.refId)
                    put("triggerAt", spec.triggerAt)
                    put("strength", spec.strength.code)
                    put("title", spec.title)
                    put("body", spec.body)
                    put("slot", spec.slot)
                    spec.occurrenceDay?.let { put("occurrenceDay", it) }
                    if (spec.occurrenceTaskUuid.isNotBlank()) {
                        put("occurrenceTaskUuid", spec.occurrenceTaskUuid)
                    }
                }
            )
        }
        sp(context).edit().putString(KEY_SNOOZES, array.toString()).apply()
    }

    fun addSnooze(context: Context, spec: ReminderSpec) {
        val current = loadSnoozes(context)
            .filterNot {
                it.type == spec.type && it.refId == spec.refId &&
                    it.occurrenceDay == spec.occurrenceDay
            }
        saveSnoozes(context, current + spec)
    }

    fun removeSnooze(
        context: Context,
        type: ReminderType,
        refId: Long,
        occurrenceDay: Long? = null
    ) {
        val current = loadSnoozes(context)
        val next = current.filterNot {
            it.type == type && it.refId == refId && it.occurrenceDay == occurrenceDay
        }
        if (next.size != current.size) saveSnoozes(context, next)
    }

    /**
     * 这个实体当前是否有一条还没到点的「稍后提醒」。
     *
     * 错过补齐（[ReminderCatchUp]）遇到它时应该跳过：用户已经明确把这条延后了，
     * 再补一条「你错过了」既重复又和稍后提醒打架。
     */
    fun hasPendingSnooze(
        context: Context,
        type: ReminderType,
        refId: Long,
        nowMillis: Long = System.currentTimeMillis(),
        occurrenceDay: Long? = null
    ): Boolean = loadSnoozes(context).any {
        it.type == type && it.refId == refId && it.occurrenceDay == occurrenceDay &&
            it.triggerAt > nowMillis
    }

    /** 规划时用到的快照，纯函数规划器拿它做输入（可单测）。 */
    fun snapshot(context: Context): ReminderPrefsSnapshot = ReminderPrefsSnapshot(
        enabled = enabled(context),
        typeEnabled = ReminderType.entries.associateWith { typeEnabled(context, it) },
        typeStrength = ReminderType.entries.associateWith { strength(context, it) },
        courseMinutes = courseMinutes(context),
        digestEvening = digestEvening(context),
        digestEveningMinute = digestEveningMinute(context),
        digestMorning = digestMorning(context),
        digestMorningMinute = digestMorningMinute(context),
        weeklyReview = weeklyReview(context),
        weeklyReviewMinute = weeklyReviewMinute(context)
    )
}

/** [ReminderPrefs.snapshot] 的纯数据版本，规划器只依赖它，方便单测。 */
data class ReminderPrefsSnapshot(
    val enabled: Boolean,
    val typeEnabled: Map<ReminderType, Boolean>,
    val typeStrength: Map<ReminderType, ReminderStrength>,
    val courseMinutes: Int,
    val digestEvening: Boolean,
    val digestEveningMinute: Int,
    val digestMorning: Boolean,
    val digestMorningMinute: Int,
    val weeklyReview: Boolean,
    val weeklyReviewMinute: Int
) {
    fun enabled(type: ReminderType): Boolean = enabled && (typeEnabled[type] ?: true)

    fun strength(type: ReminderType): ReminderStrength =
        typeStrength[type] ?: ReminderStrength.NOTIFICATION
}
