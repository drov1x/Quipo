package app.quipo

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.ui.Modifier
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.viewmodel.compose.viewModel
import app.quipo.notify.ReminderScheduler
import app.quipo.notify.DailyRefresh
import app.quipo.sync.SyncCoordinator
import app.quipo.data.SettingsPrefs
import app.quipo.ui.ScheduleApp
import app.quipo.ui.theme.ScheduleTheme
import app.quipo.widget.WidgetUpdater

class MainActivity : ComponentActivity() {

    /**
     * 通知点进来要打开的页面。onCreate / onNewIntent 各产生一条新请求，
     * seq 递增保证「重复点同一条通知」也能再触发一次跳转。
     */
    data class OpenRequest(val seq: Int, val taskId: Long, val tab: String?)

    private val openRequest = mutableStateOf(OpenRequest(0, 0L, null))
    private var requestSeq = 0

    /**
     * 系统深浅色切换：themeMode=0（跟随系统）时立刻重画小组件。
     *
     * 只能动态注册：Manifest 里静态注册的 CONFIGURATION_CHANGED 收不到。
     * 另外 setContent 里的 LaunchedEffect(darkTheme) 会在 Activity 因配置变化重建后
     * 再补一次刷新，覆盖「广播赶不上销毁」的窗口；15 分钟周期任务兜底。
     */
    private val configurationReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action == Intent.ACTION_CONFIGURATION_CHANGED &&
                SettingsPrefs.themeMode(context) == 0
            ) {
                WidgetUpdater.refreshAll(context)
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        registerReceiver(configurationReceiver, IntentFilter(Intent.ACTION_CONFIGURATION_CHANGED))

        /*
         * 同步编排（4s 开关收敛 / 5min 全量同步 / 400ms 即时同步 / 回前台补同步）统一交给
         * 进程级 SyncCoordinator：在 onCreate 幂等启动一次，Activity 重建/旋转/切页都不会重复起，
         * 也不会随 Composable 销毁而丢任务。生命周期只把前后台/回前台事件转给它。
         */
        SyncCoordinator.start(applicationContext)
        SyncCoordinator.checkDailySnapshot()
        // 进程级「今天」：注册日期变化对账回调 + 零点定时器（幂等，Activity 重建不会重复起）。
        DailyRefresh.install(applicationContext)
        // 小组件：确保 15 分钟周期刷新在跑，并补一次刷新（后台期间可能错过数据变更）
        WidgetUpdater.onAppStart(applicationContext)
        lifecycle.addObserver(LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_START -> {
                    SyncCoordinator.onForeground()
                    // 回前台跨天（或进程被杀后重开）时校准今天；日期变了才触发统一对账。
                    DailyRefresh.onDateMaybeChanged(applicationContext)
                }
                Lifecycle.Event.ON_STOP -> SyncCoordinator.onBackground()
                Lifecycle.Event.ON_RESUME -> {
                    SyncCoordinator.onResume()
                    DailyRefresh.onDateMaybeChanged(applicationContext)
                }
                else -> Unit
            }
        })

        // 从提醒通知点进来时直接打开对应日程
        consumeIntent(intent)

        setContent {
            val vm: ScheduleViewModel = viewModel()
            // 主色是设置项，主题必须跟着它重组；所以 VM 提到主题外层创建
            val baseColorIndex by vm.baseColorIndex.collectAsState()
            val themeMode by vm.themeMode.collectAsState()
            val darkTheme = when (themeMode) {
                1 -> false          // 浅色
                2 -> true           // 深色
                else -> isSystemInDarkTheme()
            }
            // 深浅色一变（含系统切换导致的重建）就刷新小组件，保证与 App 设置一致
            LaunchedEffect(darkTheme) {
                WidgetUpdater.refreshAll(applicationContext)
            }

            ScheduleTheme(baseColorIndex = baseColorIndex, darkTheme = darkTheme) {
                Surface(
                    modifier = Modifier.fillMaxSize(),
                    color = MaterialTheme.colorScheme.background
                ) {
                    ScheduleApp(
                        initialTaskId = openRequest.value.taskId,
                        initialTab = openRequest.value.tab,
                        openSeq = openRequest.value.seq,
                        vm = vm
                    )
                }
            }
        }
    }

    /**
     * App 已经在后台时点通知：launchMode=singleTop 走的是 onNewIntent，
     * 之前这里没接，所以后台点提醒只会把 App 拉到前台、不会跳到对应页面。
     */
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        consumeIntent(intent)
    }

    override fun onDestroy() {
        unregisterReceiver(configurationReceiver)
        super.onDestroy()
    }

    /** 通知 extra 只消费一次（消费后移除），避免旋转/重建时重复跳转。 */
    private fun consumeIntent(intent: Intent?) {
        if (intent == null) return
        val taskId = intent.getLongExtra(ReminderScheduler.EXTRA_TASK_ID, 0L)
        val tab = intent.getStringExtra(EXTRA_OPEN_TAB)?.takeIf { it.isNotBlank() }
        if (taskId > 0L || tab != null) {
            requestSeq += 1
            openRequest.value = OpenRequest(requestSeq, taskId, tab)
        }
        intent.removeExtra(ReminderScheduler.EXTRA_TASK_ID)
        intent.removeExtra(EXTRA_OPEN_TAB)
    }

    companion object {
        /** 通知点进来指定打开的页面（取值为 Routes 里的路由，例如 Routes.POMODORO）。 */
        const val EXTRA_OPEN_TAB = "open_tab"
    }
}
