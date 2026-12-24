package app.quipo.ui.memo

import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId

/**
 * 备忘卡底部时间文案（M-U05-03）。
 *
 * - 有提醒：显示提醒时间（前缀 ⏰，与卡片原样式一致）；
 * - 无提醒：显示 **updatedAt（最后编辑时间）**，不是创建时间。
 *   列表本身按 updatedAt 降序，显示创建时间会出现“编辑后卡片跳到最前、日期却没变”的矛盾。
 * - 两端统一短格式 `MM-dd HH:mm`（与 Desktop `formatMemoTime` 一致）。
 */
internal fun memoCardTimeLabel(
    remindAt: Long?,
    updatedAt: Long,
    zone: ZoneId = ZoneId.systemDefault()
): String {
    val millis = remindAt ?: updatedAt
    val time = LocalDateTime.ofInstant(Instant.ofEpochMilli(millis), zone)
    val stamp = "%02d-%02d %02d:%02d".format(
        time.monthValue,
        time.dayOfMonth,
        time.hour,
        time.minute
    )
    return if (remindAt != null) "⏰ $stamp" else stamp
}
