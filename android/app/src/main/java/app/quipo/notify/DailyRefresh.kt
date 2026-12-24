package app.quipo.notify

import android.content.Context
import app.quipo.data.AppDatabase
import app.quipo.data.TaskRepository
import app.quipo.domain.Today
import app.quipo.widget.WidgetUpdater
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.time.ZoneId

/**
 * 进程级「日期变化」的统一入口（toPC §5）。
 *
 * 只在这里做一次幂等对账：核心生成/自动跳过/任务行镜像 → 提醒重排 → 小组件刷新。
 * 触发来源：
 * - [onDateMaybeChanged]：回到前台 / 冷启动（只有日期真的变了才由 [Today] 回调触发对账）；
 * - [onSystemTimeChanged]：系统 `DATE_CHANGED` / `TIME_SET` / `TIMEZONE_CHANGED` 广播；
 * - [Today] 的零点定时器（进程存活时）通过 [install] 注册的回调触发。
 *
 * 后台被杀后重开由冷启动路径兜底；提醒/小组件各自的 Worker 是最后一道保险。
 */
object DailyRefresh {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Volatile
    private var installed = false

    /** 注册 Today 的日期变化回调并启动零点定时器（幂等）。 */
    fun install(context: Context) {
        if (installed) return
        synchronized(this) {
            if (installed) return
            installed = true
            val app = context.applicationContext
            Today.setDateChangedListener { reconcileAll(app) }
            Today.ensureTicking()
        }
    }

    /**
     * 回前台 / 冷启动：日期变了才触发对账。
     *
     * @return 日期是否变化
     */
    fun onDateMaybeChanged(
        context: Context,
        nowMillis: Long = System.currentTimeMillis()
    ): Boolean {
        install(context)
        return Today.refresh(nowMillis, ZoneId.systemDefault())
    }

    /** 系统日期/时间/时区变化：零点定时器的延迟已不可信，重排并强制对账一次。 */
    fun onSystemTimeChanged(context: Context) {
        install(context)
        Today.refresh(System.currentTimeMillis(), ZoneId.systemDefault())
        Today.rescheduleTicking()
        reconcileAll(context)
    }

    /** App 真正启动时对账一次（不依赖日期是否变化）。 */
    fun onAppStarted(context: Context) {
        install(context)
        Today.refresh(System.currentTimeMillis(), ZoneId.systemDefault())
        reconcileAll(context)
    }

    /**
     * 统一幂等对账：重复任务 → 提醒 → 小组件。
     *
     * 顺序有意义：提醒/组件都要读对账后的 occurrence 与任务行镜像。
     */
    fun reconcileAll(context: Context) {
        val app = context.applicationContext
        scope.launch { reconcileAllNow(app) }
    }

    /** [reconcileAll] 的挂起版本：广播/Worker 里等它跑完，避免进程提前结束丢对账。 */
    suspend fun reconcileAllNow(context: Context) {
        val app = context.applicationContext
        runCatching {
            val db = AppDatabase.get(app)
            TaskRepository(db.taskDao(), db).reconcileRecurring()
        }
        runCatching { ReminderScheduler.reconcile(app) }
        runCatching { WidgetUpdater.refreshAll(app) }
    }
}
