package app.quipo.domain

import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import java.util.Locale

/**
 * 所有日期/时间的格式化逻辑集中在这里，纯函数、无 Android 依赖，可以直接写单元测试。
 */
object DateLabels {

    private val zone: ZoneId get() = ZoneId.systemDefault()
    private val weekdays = arrayOf("周一", "周二", "周三", "周四", "周五", "周六", "周日")
    private val hhmm = DateTimeFormatter.ofPattern("HH:mm", Locale.US)

    fun toDate(millis: Long): LocalDate = Instant.ofEpochMilli(millis).atZone(zone).toLocalDate()

    fun toDateTime(millis: Long): LocalDateTime = Instant.ofEpochMilli(millis).atZone(zone).toLocalDateTime()

    fun toMillis(dateTime: LocalDateTime): Long = dateTime.atZone(zone).toInstant().toEpochMilli()

    fun weekday(date: LocalDate): String = weekdays[date.dayOfWeek.value - 1]

    /** 今天 / 明天 / 后天 / 昨天 会带上相对说法，其余只显示日期。 */
    fun dayTitle(date: LocalDate, today: LocalDate = LocalDate.now()): String {
        val diff = ChronoUnit.DAYS.between(today, date)
        val relative = when (diff) {
            0L -> "今天"
            1L -> "明天"
            2L -> "后天"
            -1L -> "昨天"
            else -> null
        }
        val base = "${date.monthValue}月${date.dayOfMonth}日 ${weekday(date)}"
        return if (relative != null) "$relative · $base" else base
    }

    fun time(millis: Long): String = toDateTime(millis).format(hhmm)

    fun timeRange(startMillis: Long, minutes: Int): String =
        time(startMillis) + " - " + time(startMillis + minutes * 60_000L)

    /** 距离截止时间还有多久；超过一天或已过去很久时返回 null，交给界面显示完整日期。 */
    fun deadlineHint(dueAt: Long?, now: Long = System.currentTimeMillis()): String? {
        if (dueAt == null) return null
        val minutes = (dueAt - now) / 60_000
        return when {
            minutes in 0..59 -> "${minutes} 分钟后"
            minutes in -59..-1 -> "已逾期 ${-minutes} 分钟"
            minutes in 60..(24 * 60 - 1) -> "${minutes / 60} 小时后"
            else -> null
        }
    }

    fun timerText(totalSeconds: Int): String {
        val safe = totalSeconds.coerceAtLeast(0)
        return String.format(Locale.US, "%02d:%02d", safe / 60, safe % 60)
    }
}
