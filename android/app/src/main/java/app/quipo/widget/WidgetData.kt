package app.quipo.widget

import android.content.Context
import app.quipo.data.AppDatabase
import app.quipo.domain.stats.computeStats
import app.quipo.domain.stats.computePomodoroStats
import app.quipo.domain.stats.toStatsContribution
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

/**
 * 小组件的数据入口：**只能在后台线程调用**（Room 的 suspend 查询 + 纯计算）。
 *
 * 每次刷新都是「一次性读取」而不是订阅 Flow：widget 更新由 [WidgetUpdater] 的数据变更入口
 * 和 15 分钟周期任务驱动，不需要常驻观察者。
 */
object WidgetData {

    suspend fun todayAgenda(
        context: Context,
        nowMillis: Long = System.currentTimeMillis(),
        zone: ZoneId = ZoneId.systemDefault()
    ): TodayAgendaUi {
        val dao = AppDatabase.get(context).taskDao()
        val today = dateOf(nowMillis, zone)
        val tasks = dao.allTasks()
        // 重复任务只有一张活动卡：occurrence 用来把卡片换成当前一期的到期时间/逾期状态。
        val occurrences = dao.allOccurrences()
        return TodayAgenda.build(
            tasks = tasks,
            date = today,
            promotedIds = dao.promotedTaskIds(today.toString()).toSet(),
            dismissedIds = dao.dismissedTaskIds().toSet(),
            nowMillis = nowMillis,
            zone = zone,
            occurrences = occurrences
        )
    }

    suspend fun stats(
        context: Context,
        nowMillis: Long = System.currentTimeMillis(),
        zone: ZoneId = ZoneId.systemDefault()
    ): StatsWidgetUi {
        val dao = AppDatabase.get(context).taskDao()
        val today = dateOf(nowMillis, zone)
        val tasks = dao.allTasks()
        val occurrences = dao.allOccurrences()
        // 番茄统计唯一来源：同步贡献（本地 + 各设备），不再读原始 pomodoro_sessions。
        val contributions = dao.allContributions().map { it.toStatsContribution() }
        val snapshot = computeStats(
            tasks = tasks,
            nowMillis = nowMillis,
            zone = zone,
            occurrences = occurrences,
            pomodoroStats = computePomodoroStats(contributions, nowMillis, zone)
        )
        return StatsWidget.build(snapshot.today, snapshot.focus, today)
    }

    private fun dateOf(millis: Long, zone: ZoneId): LocalDate =
        Instant.ofEpochMilli(millis).atZone(zone).toLocalDate()
}
