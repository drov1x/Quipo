package app.quipo.widget

import android.content.Context
import android.widget.RemoteViews
import app.quipo.R
import app.quipo.domain.stats.formatRate
import app.quipo.ui.Routes

/**
 * 2x2「今日统计」小组件：完成 / 到期 / 专注分钟 / 番茄数。
 *
 * 数据来自 [app.quipo.domain.stats.computeStats] 的今日快照；
 * 点击整块 → 统计页。
 */
class StatsWidgetProvider : WidgetProviderBase() {

    override suspend fun buildViews(context: Context, widgetId: Int): RemoteViews {
        val ui = WidgetData.stats(context)
        val views = RemoteViews(context.packageName, R.layout.widget_stats)
        // 深浅色跟随 App 设置：外卡/4 个底框/文字颜色全部显式覆盖
        WidgetTheme.applyOuterCard(context, views, R.id.widget_stats_root)
        CELLS.forEach { WidgetTheme.applyInnerCard(context, views, it) }
        views.setTextColor(R.id.widget_stats_title, WidgetTheme.text(context))
        views.setTextColor(R.id.widget_stats_date, WidgetTheme.textSecondary(context))
        views.setTextColor(R.id.widget_stats_footer, WidgetTheme.textSecondary(context))
        LABELS.forEach { views.setTextColor(it, WidgetTheme.textSecondary(context)) }
        views.setTextColor(R.id.widget_stats_due, WidgetTheme.text(context))
        views.setTextColor(R.id.widget_stats_focus, WidgetTheme.text(context))
        views.setTextColor(R.id.widget_stats_pomodoro, WidgetTheme.text(context))
        views.setTextViewText(R.id.widget_stats_date, compactDateLabel(ui.date))
        views.setTextViewText(R.id.widget_stats_done, ui.done.toString())
        // 「完成」用动态主色，其余数字保持正文色
        views.setTextColor(R.id.widget_stats_done, WidgetTheme.accent(context))
        views.setTextViewText(R.id.widget_stats_due, ui.due.toString())
        views.setTextViewText(R.id.widget_stats_focus, ui.focusMinutes.toString())
        views.setTextViewText(R.id.widget_stats_pomodoro, ui.pomodoros.toString())
        views.setTextViewText(R.id.widget_stats_footer, footer(context, ui))
        views.setOnClickPendingIntent(
            R.id.widget_stats_root,
            WidgetIntents.openRoute(context, Routes.STATS, widgetId * REQUEST_STRIDE)
        )
        return views
    }

    private fun footer(context: Context, ui: StatsWidgetUi): String = when {
        ui.due == 0 && ui.pomodoros == 0 -> context.getString(R.string.widget_stats_empty)
        ui.due == 0 -> context.getString(R.string.widget_stats_focus_only, ui.focusMinutes)
        else -> context.getString(R.string.widget_stats_rate, formatRate(ui.rate))
    }

    private companion object {
        const val REQUEST_STRIDE = 10

        val CELLS = intArrayOf(
            R.id.widget_stats_cell1,
            R.id.widget_stats_cell2,
            R.id.widget_stats_cell3,
            R.id.widget_stats_cell4
        )
        val LABELS = intArrayOf(
            R.id.widget_stats_done_label,
            R.id.widget_stats_due_label,
            R.id.widget_stats_focus_label,
            R.id.widget_stats_pomodoro_label
        )
    }
}
