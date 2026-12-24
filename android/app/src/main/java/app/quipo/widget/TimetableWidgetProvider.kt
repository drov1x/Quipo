package app.quipo.widget

import android.content.Context
import android.view.View
import android.widget.RemoteViews
import androidx.compose.ui.graphics.toArgb
import app.quipo.R
import app.quipo.data.AppDatabase
import app.quipo.data.TimetablePrefs
import app.quipo.ui.Routes
import app.quipo.ui.theme.ListPalette
import java.time.Instant
import java.time.ZoneId

/**
 * 2x2「今日课表」小组件：今天最近的两节课，上下两张扁平圆角小卡片。
 *
 * 每张卡：左侧课程色条 + 节次/开始时间 + 课程名 + 教室/老师（空间不够时由 ellipsize 截断）。
 * 点击整卡或单张卡片 → 课表页（[Routes.TIMETABLE]）。
 */
class TimetableWidgetProvider : WidgetProviderBase() {

    override suspend fun buildViews(context: Context, widgetId: Int): RemoteViews {
        val zone = ZoneId.systemDefault()
        val now = System.currentTimeMillis()
        val date = Instant.ofEpochMilli(now).atZone(zone).toLocalDate()
        val settings = TimetablePrefs.load(context)
        val courses = AppDatabase.get(context).taskDao().allCourses()
        val ui = NextClasses.build(settings, courses, date, now, zone)

        val views = RemoteViews(context.packageName, R.layout.widget_timetable)
        // 深浅色跟随 App 设置：外卡、两张小卡、文字颜色都显式覆盖
        WidgetTheme.applyOuterCard(context, views, R.id.widget_timetable_root)
        COLUMNS.forEach { WidgetTheme.applyInnerCard(context, views, it) }
        views.setTextColor(R.id.widget_timetable_title, WidgetTheme.text(context))
        views.setTextColor(R.id.widget_timetable_date, WidgetTheme.textSecondary(context))
        views.setTextColor(R.id.widget_timetable_empty, WidgetTheme.textSecondary(context))
        views.setTextViewText(R.id.widget_timetable_date, compactDateLabel(ui.date))
        views.setOnClickPendingIntent(
            R.id.widget_timetable_root,
            WidgetIntents.openRoute(context, Routes.TIMETABLE, widgetId * REQUEST_STRIDE)
        )
        if (ui.slots.isEmpty()) {
            views.setViewVisibility(R.id.widget_timetable_columns, View.GONE)
            views.setViewVisibility(R.id.widget_timetable_empty, View.VISIBLE)
            views.setTextViewText(R.id.widget_timetable_empty, emptyText(context, ui.empty))
        } else {
            views.setViewVisibility(R.id.widget_timetable_empty, View.GONE)
            views.setViewVisibility(R.id.widget_timetable_columns, View.VISIBLE)
            bindColumn(context, views, 0, ui.slots.getOrNull(0), widgetId)
            bindColumn(context, views, 1, ui.slots.getOrNull(1), widgetId)
        }
        return views
    }

    private fun bindColumn(
        context: Context,
        views: RemoteViews,
        index: Int,
        slot: ClassSlotUi?,
        widgetId: Int
    ) {
        if (slot == null) {
            // 用 INVISIBLE 而不是 GONE：两个槽位保持等权均分，一节课只占上半，空位留空
            // （GONE 会让剩下的那张卡拉满整个列表区）。
            views.setViewVisibility(COLUMNS[index], View.INVISIBLE)
            return
        }
        views.setViewVisibility(COLUMNS[index], View.VISIBLE)
        views.setTextViewText(PERIODS[index], slot.periodLabel)
        // 节次用动态主色，时间/教室保持次要色，课程名用正文色
        views.setTextColor(PERIODS[index], WidgetTheme.accent(context))
        views.setTextColor(TIMES[index], WidgetTheme.textSecondary(context))
        views.setTextColor(NAMES[index], WidgetTheme.text(context))
        views.setTextColor(DETAILS[index], WidgetTheme.textSecondary(context))
        views.setTextViewText(TIMES[index], slot.timeText)
        views.setTextViewText(NAMES[index], slot.name)
        val detail = listOf(slot.room, slot.teacher).filter { it.isNotBlank() }.joinToString(" · ")
        views.setTextViewText(DETAILS[index], detail)
        views.setViewVisibility(DETAILS[index], if (detail.isBlank()) View.GONE else View.VISIBLE)
        // 课程色条：ListPalette 是普通 object，非 Composable 环境直接取色转 ARGB
        views.setInt(BARS[index], "setBackgroundColor", ListPalette.color(slot.colorIndex).toArgb())
        views.setOnClickPendingIntent(
            COLUMNS[index],
            WidgetIntents.openRoute(
                context,
                Routes.TIMETABLE,
                widgetId * REQUEST_STRIDE + index + 1
            )
        )
    }

    private fun emptyText(context: Context, empty: TimetableEmpty): String = when (empty) {
        TimetableEmpty.NO_COURSES -> context.getString(R.string.widget_timetable_no_courses)
        TimetableEmpty.OUT_OF_SEMESTER -> context.getString(R.string.widget_timetable_out_of_semester)
        TimetableEmpty.NO_CLASS_TODAY -> context.getString(R.string.widget_timetable_no_class)
        TimetableEmpty.ALL_FINISHED -> context.getString(R.string.widget_timetable_finished)
        TimetableEmpty.NONE -> ""
    }

    private companion object {
        const val REQUEST_STRIDE = 10

        val COLUMNS = intArrayOf(R.id.widget_timetable_col1, R.id.widget_timetable_col2)
        val BARS = intArrayOf(R.id.widget_timetable_bar1, R.id.widget_timetable_bar2)
        val PERIODS = intArrayOf(R.id.widget_timetable_period1, R.id.widget_timetable_period2)
        val TIMES = intArrayOf(R.id.widget_timetable_time1, R.id.widget_timetable_time2)
        val NAMES = intArrayOf(R.id.widget_timetable_name1, R.id.widget_timetable_name2)
        val DETAILS = intArrayOf(R.id.widget_timetable_detail1, R.id.widget_timetable_detail2)
    }
}
