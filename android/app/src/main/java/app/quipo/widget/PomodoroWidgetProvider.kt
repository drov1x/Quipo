package app.quipo.widget

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.os.SystemClock
import android.view.View
import android.widget.RemoteViews
import app.quipo.R
import app.quipo.data.AppDatabase
import app.quipo.data.PomodoroPrefs
import app.quipo.notify.PomodoroRunStore
import app.quipo.ui.Routes
import kotlin.math.roundToInt

/**
 * 2x2「番茄钟」小组件：只显示状态与剩余时间，没有控制按钮。
 *
 * 运行中用 [android.widget.Chronometer]（RemoteViews 原生支持，base 用 elapsedRealtime，
 * `setChronometerCountDown` API 24+，minSdk 26 可用）让系统自己走秒，不用每分钟唤醒；
 * 暂停/未开始/已结束用静态文本。
 * 中间套一圈进度环：provider 用 Canvas 画成位图（轨道 + 强调色进度弧），文字叠在圆心；
 * 环的进度是纯函数 [PomodoroWidget.resolve] 算好的 [PomodoroWidgetUi.progress]。
 * 点击整卡 → 番茄钟页（[Routes.POMODORO]）。
 */
class PomodoroWidgetProvider : WidgetProviderBase() {

    override suspend fun buildViews(context: Context, widgetId: Int): RemoteViews {
        val now = System.currentTimeMillis()
        val run = PomodoroRunStore.load(context)?.let {
            PomodoroRunSnapshot(
                isWork = it.phase == PomodoroRunStore.PHASE_WORK,
                endAt = it.endAt,
                taskId = it.taskId,
                completedWorkRounds = it.completedWorkRounds,
                paused = it.paused,
                remainingSeconds = it.remainingSeconds
            )
        }
        val live = PomodoroWidgetState.live

        // 任务标题：只查 run / live 里出现的 id（最多两个）
        val dao = AppDatabase.get(context).taskDao()
        val titles = listOfNotNull(run?.taskId, live?.taskId)
            .distinct()
            .mapNotNull { id -> dao.getTask(id)?.let { id to it.title } }
            .toMap()

        val ui = PomodoroWidget.resolve(
            run = run,
            live = live,
            nowMillis = now,
            elapsedRealtime = SystemClock.elapsedRealtime(),
            workMinutes = PomodoroPrefs.workMinutes(context),
            breakMinutes = PomodoroPrefs.breakMinutes(context),
            taskTitles = titles
        )

        val views = RemoteViews(context.packageName, R.layout.widget_pomodoro)
        // 深浅色跟随 App 设置：外卡、文字颜色、环颜色都显式覆盖
        WidgetTheme.applyOuterCard(context, views, R.id.widget_pomodoro_root)
        views.setTextColor(R.id.widget_pomodoro_title, WidgetTheme.text(context))
        views.setTextColor(R.id.widget_pomodoro_task, WidgetTheme.textSecondary(context))
        views.setTextColor(R.id.widget_pomodoro_time, WidgetTheme.text(context))
        views.setTextColor(R.id.widget_pomodoro_chronometer, WidgetTheme.text(context))
        views.setTextViewText(R.id.widget_pomodoro_phase, phaseText(context, ui.phase))
        // 阶段文字用动态主色
        views.setTextColor(R.id.widget_pomodoro_phase, WidgetTheme.accent(context))
        views.setImageViewBitmap(R.id.widget_pomodoro_ring, ringBitmap(context, ui.progress))
        views.setTextViewText(
            R.id.widget_pomodoro_task,
            ui.taskTitle ?: context.getString(R.string.widget_pomodoro_no_task)
        )
        val base = ui.chronometerBase
        if (base != null) {
            views.setViewVisibility(R.id.widget_pomodoro_chronometer, View.VISIBLE)
            views.setViewVisibility(R.id.widget_pomodoro_time, View.GONE)
            // 先设倒计时模式，再设 base / 启动
            views.setChronometerCountDown(R.id.widget_pomodoro_chronometer, true)
            views.setChronometer(R.id.widget_pomodoro_chronometer, base, null, true)
        } else {
            views.setViewVisibility(R.id.widget_pomodoro_chronometer, View.GONE)
            views.setViewVisibility(R.id.widget_pomodoro_time, View.VISIBLE)
            views.setTextViewText(R.id.widget_pomodoro_time, ui.remainingText.orEmpty())
        }
        views.setOnClickPendingIntent(
            R.id.widget_pomodoro_root,
            WidgetIntents.openRoute(context, Routes.POMODORO, widgetId * REQUEST_STRIDE)
        )
        return views
    }

    /**
     * 进度环位图：透明底，先画整圈轨道，再按已过比例画强调色弧（12 点方向顺时针）。
     *
     * 尺寸固定 80dp，最多约 210px（420dpi）见方，ARGB_8888 约 180KB，
     * 单次 RemoteViews 远低于 Binder 事务上限；不需要更大，环在 2x2 里只占几十 dp。
     */
    private fun ringBitmap(context: Context, progress: Float): Bitmap {
        val density = context.resources.displayMetrics.density
        val size = (RING_SIZE_DP * density).roundToInt().coerceAtLeast(1)
        val bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        val stroke = RING_STROKE_DP * density
        val inset = stroke / 2f + density
        val oval = RectF(inset, inset, size - inset, size - inset)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = stroke
            strokeCap = Paint.Cap.ROUND
        }
        paint.color = WidgetTheme.ringTrack(context)
        canvas.drawArc(oval, 0f, 360f, false, paint)
        val sweep = 360f * progress.coerceIn(0f, 1f)
        if (sweep > 0f) {
            paint.color = WidgetTheme.accent(context)
            canvas.drawArc(oval, -90f, sweep, false, paint)
        }
        return bitmap
    }

    private fun phaseText(context: Context, phase: PomodoroWidgetPhase): String = when (phase) {
        PomodoroWidgetPhase.IDLE -> context.getString(R.string.widget_pomodoro_idle)
        PomodoroWidgetPhase.WORK -> context.getString(R.string.widget_pomodoro_work)
        PomodoroWidgetPhase.SHORT_BREAK -> context.getString(R.string.widget_pomodoro_short_break)
        PomodoroWidgetPhase.LONG_BREAK -> context.getString(R.string.widget_pomodoro_long_break)
        PomodoroWidgetPhase.PAUSED -> context.getString(R.string.widget_pomodoro_paused)
        PomodoroWidgetPhase.FINISHED -> context.getString(R.string.widget_pomodoro_finished)
    }

    private companion object {
        const val REQUEST_STRIDE = 10
        const val RING_SIZE_DP = 80f
        const val RING_STROKE_DP = 5f
    }
}
