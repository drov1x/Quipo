package app.quipo.widget

import app.quipo.domain.DateLabels
import java.time.LocalDate

/**
 * 小组件里的紧凑日期：2x2 一行放不下「今天 · 12月16日 周三」，
 * 又不该把左侧标题挤成省略号，所以只保留「M/d 周X」。
 */
internal fun compactDateLabel(date: LocalDate): String =
    "${date.monthValue}/${date.dayOfMonth} ${DateLabels.weekday(date)}"

/**
 * 「今日日程」行首完成勾选圆圈的字符：未完成空心、已完成实心。
 *
 * 用字符而不是 drawable，是因为 RemoteViews 里没法按象限色动态 tint 形状；
 * 字符直接 setTextColor 就能跟象限色一致。
 */
internal fun doneGlyph(done: Boolean): String = if (done) "●" else "○"
