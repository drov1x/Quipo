package app.quipo.data

import java.time.Instant
import java.time.ZoneId

/**
 * 日程时间的统一不变式（D1/D2）。
 *
 * 用户已确认：日程必须有「日期 + 具体时刻」，不再存在无时间日程。
 * - 新建默认：今天/未指定 = `floorToHour(now + 1h)`；未来日期由 UI 另取该日 09:00。
 * - 历史数据补时间：`floorToHour(创建时间 + 1h)`，缺创建时间时用当前时刻。
 * - 结束时间必须严格晚于开始时间。
 */
object TaskSchedule {

    const val HOUR_MILLIS = 3_600_000L

    /** 向下取整到整点（按 [zone] 的本地整点，跨夏令时也正确）。 */
    fun floorToHour(millis: Long, zone: ZoneId = ZoneId.systemDefault()): Long =
        Instant.ofEpochMilli(millis)
            .atZone(zone)
            .withMinute(0)
            .withSecond(0)
            .withNano(0)
            .toInstant()
            .toEpochMilli()

    /** 今天/未指定日期的默认到期时刻：当前时刻 + 1 小时再取整点。 */
    fun defaultDue(
        now: Long = System.currentTimeMillis(),
        zone: ZoneId = ZoneId.systemDefault()
    ): Long = floorToHour(now + HOUR_MILLIS, zone)

    /** 为缺失时间的旧数据补一个确定的时间：创建时间 + 1 小时取整点。 */
    fun normalizedDue(
        dueAt: Long?,
        createdAt: Long?,
        now: Long = System.currentTimeMillis(),
        zone: ZoneId = ZoneId.systemDefault()
    ): Long = dueAt ?: floorToHour((createdAt?.takeIf { it > 0L } ?: now) + HOUR_MILLIS, zone)

    /** 返回一个有到期时间的任务（已有则原样）。 */
    fun withDue(
        task: Task,
        now: Long = System.currentTimeMillis(),
        zone: ZoneId = ZoneId.systemDefault()
    ): Task = if (task.dueAt != null) task else task.copy(
        dueAt = normalizedDue(null, task.createdAt, now, zone)
    )

    /** 开始/结束必须成对出现，且结束严格晚于开始；不合法抛 [IllegalArgumentException]。 */
    fun requireValidRange(task: Task) {
        val start = task.startAt
        val end = task.endAt
        require((start == null) == (end == null)) { "开始和结束时间必须同时设置" }
        if (start != null && end != null) {
            require(end > start) { "结束时间必须晚于开始时间" }
        }
    }
}
