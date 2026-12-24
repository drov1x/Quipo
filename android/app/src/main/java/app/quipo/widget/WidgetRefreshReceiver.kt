package app.quipo.widget

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import app.quipo.domain.Today
import java.time.ZoneId

/**
 * 改时间 / 改时区 / 跨天时刷新小组件与进程级「今天」。
 *
 * 这些广播由系统发出（受保护广播），App 被杀时也能把进程拉起来；
 * 组件内容按当前本地日期实时重算，不依赖进程存活或旧状态。
 */
class WidgetRefreshReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            Intent.ACTION_TIME_CHANGED,
            Intent.ACTION_TIMEZONE_CHANGED,
            Intent.ACTION_DATE_CHANGED -> {
                // 进程级今天：立刻校准，并重排到下一零点的定时器（改时间后旧延迟已不可信）。
                Today.refresh(System.currentTimeMillis(), ZoneId.systemDefault())
                Today.rescheduleTicking()
                WidgetUpdater.refreshAll(context)
            }
        }
    }
}
