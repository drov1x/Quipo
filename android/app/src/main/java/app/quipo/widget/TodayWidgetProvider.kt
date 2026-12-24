package app.quipo.widget

import android.content.Context
import android.view.View
import android.widget.RemoteViews
import app.quipo.R
import app.quipo.ui.Routes

/**
 * 2x2「今日日程」小组件：今天接下来（或进行中）的任务 + 完成进度。
 *
 * 视觉与应用一致：白/深灰卡片、象限色圆点、动态主色时间与进度条。
 * 点击：整块 → 日程页（我的一天）；单行 → 对应日程详情。
 */
class TodayWidgetProvider : WidgetProviderBase() {

    override suspend fun buildViews(context: Context, widgetId: Int): RemoteViews {
        val ui = WidgetData.todayAgenda(context)
        val accent = WidgetTheme.accent(context)
        val views = RemoteViews(context.packageName, R.layout.widget_today)
        // 深浅色跟随 App 设置（不是 launcher/系统的 values-night），所以颜色与底框都显式写进 RemoteViews
        WidgetTheme.applyOuterCard(context, views, R.id.widget_today_root)
        ROWS.forEach { WidgetTheme.applyInnerCard(context, views, it) }
        views.setTextColor(R.id.widget_today_title, WidgetTheme.text(context))
        views.setTextColor(R.id.widget_today_date, WidgetTheme.textSecondary(context))
        views.setTextColor(R.id.widget_today_footer, WidgetTheme.textSecondary(context))
        views.setInt(R.id.widget_today_track, "setBackgroundColor", WidgetTheme.track(context))
        views.setTextViewText(R.id.widget_today_date, compactDateLabel(ui.date))
        views.setTextViewText(R.id.widget_today_footer, footer(context, ui))
        views.setOnClickPendingIntent(
            R.id.widget_today_root,
            WidgetIntents.openRoute(context, Routes.AGENDA, widgetId * REQUEST_STRIDE)
        )
        bindRows(context, views, ui, accent, widgetId)
        bindProgress(views, ui, accent)
        return views
    }

    private fun bindRows(
        context: Context,
        views: RemoteViews,
        ui: TodayAgendaUi,
        accent: Int,
        widgetId: Int
    ) {
        ROWS.indices.forEach { index ->
            val item = ui.items.getOrNull(index)
            if (item == null) {
                views.setViewVisibility(ROWS[index], View.GONE)
                return@forEach
            }
            views.setViewVisibility(ROWS[index], View.VISIBLE)
            // 行首勾选圆圈 = 四象限色（Q1 红 / Q2 琥珀 / Q3 蓝 / Q4 中性灰），与应用四象限页同一取色源：
            // 未完成空心、已完成实心；点圆圈只切换完成状态，点行其它区域才打开详情。
            views.setTextColor(
                DOTS[index],
                WidgetTheme.quadrantColor(item.quadrant, WidgetTheme.isDark(context))
            )
            views.setTextViewText(DOTS[index], doneGlyph(item.done))
            views.setContentDescription(
                DOTS[index],
                context.getString(
                    if (item.done) R.string.widget_mark_undone else R.string.widget_mark_done
                )
            )
            views.setTextViewText(TIMES[index], timeText(context, item))
            views.setTextColor(TIMES[index], accent)
            views.setTextColor(TITLES[index], WidgetTheme.text(context))
            // 已完成的行用「✓ 前缀 + 排在最后」弱化
            views.setTextViewText(
                TITLES[index],
                if (item.done) context.getString(R.string.widget_done_task, item.title) else item.title
            )
            views.setOnClickPendingIntent(
                ROWS[index],
                WidgetIntents.openRoute(
                    context,
                    Routes.detail(item.taskId),
                    widgetId * REQUEST_STRIDE + index + 1
                )
            )
            views.setOnClickPendingIntent(
                DOTS[index],
                WidgetIntents.toggleDone(
                    context,
                    item.taskId,
                    widgetId * REQUEST_STRIDE + index + 4
                )
            )
        }
    }

    /**
     * 底部细进度条：用 8 段等宽色块拼，亮的段用动态主色，暗的段透明（露出布局里的 track）。
     * 不用 ProgressBar 是因为它的 tint 无法在 RemoteViews 里动态改色。
     */
    private fun bindProgress(views: RemoteViews, ui: TodayAgendaUi, accent: Int) {
        val filled = ui.filledSegments()
        SEGMENTS.forEachIndexed { index, id ->
            views.setInt(id, "setBackgroundColor", if (index < filled) accent else 0)
        }
    }

    /** 时间列：进行中 / 逾期优先于时间，没有时间的行留空。 */
    private fun timeText(context: Context, item: TodayAgendaItem): String = when {
        item.ongoing -> context.getString(R.string.widget_ongoing)
        item.overdue -> context.getString(R.string.widget_overdue)
        else -> item.timeLabel.orEmpty()
    }

    private fun footer(context: Context, ui: TodayAgendaUi): String = when {
        ui.empty -> context.getString(R.string.widget_today_empty)
        ui.allDone -> context.getString(R.string.widget_today_all_done, ui.doneCount, ui.totalCount)
        else -> context.getString(R.string.widget_today_progress, ui.doneCount, ui.totalCount)
    }

    private companion object {
        /** PendingIntent requestCode 的步长：每个实例占一段，段内再分「整块 + 每行」。 */
        const val REQUEST_STRIDE = 10

        val ROWS = intArrayOf(
            R.id.widget_today_row1,
            R.id.widget_today_row2
        )
        val DOTS = intArrayOf(
            R.id.widget_today_dot1,
            R.id.widget_today_dot2
        )
        val TITLES = intArrayOf(
            R.id.widget_today_title1,
            R.id.widget_today_title2
        )
        val TIMES = intArrayOf(
            R.id.widget_today_time1,
            R.id.widget_today_time2
        )
        val SEGMENTS = intArrayOf(
            R.id.widget_today_seg1,
            R.id.widget_today_seg2,
            R.id.widget_today_seg3,
            R.id.widget_today_seg4,
            R.id.widget_today_seg5,
            R.id.widget_today_seg6,
            R.id.widget_today_seg7,
            R.id.widget_today_seg8
        )
    }
}
