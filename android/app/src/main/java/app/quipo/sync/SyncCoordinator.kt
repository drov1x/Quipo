package app.quipo.sync

import android.content.Context
import android.util.Log
import androidx.annotation.VisibleForTesting
import app.quipo.data.AppearancePrefs
import app.quipo.data.SyncPrefs
import app.quipo.data.TimetablePrefs
import app.quipo.notify.ReminderDailyWorker
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * 进程级同步协调器（P1-5）。
 *
 * 以前同步编排全写在 `ui/ScheduleApp.kt` 的三个 `LaunchedEffect` + 一个 `DisposableEffect` 里：
 * 4 秒轮询开关/后台服务、5 分钟全量同步、200ms 待发轮询 + 0.3s 防抖即时同步、
 * 生命周期维护前台标记 + 回前台补同步。问题：
 * - 跟着 Composable 生命周期走：页面销毁/切页/配置变化会取消并重起循环，任务可能丢；
 * - 任一 ViewModel 数据变化触发根节点重组时，这些协程句柄也跟着重建；
 * - 每个进入 App 的入口都得挂一遍生命周期观察者。
 *
 * 现在改为**进程级单例**：由 [MainActivity][app.quipo.MainActivity] 在 `onCreate`
 * 调用 [start]（幂等，Activity 重建/切页不会重复起），生命周期事件转给
 * [onForeground]/[onBackground]/[onResume]。协调器自带
 * `CoroutineScope(SupervisorJob + Dispatchers.Default)`，不随页面销毁丢任务。
 *
 * 行为与旧实现逐条对应（见各循环注释）：
 * - 4s 循环：`LanSync` 随启用开关启停局域网服务 + 后台同步常驻服务随
 *   `enabled && autoSync && backgroundSync` 启停；启动时幂等排 WorkManager 周期任务；
 * - 5min 循环：**仅前台**且 `enabled && autoSync` 时跑一轮「共享目录 + 所有已配对设备」全量同步；
 * - 200ms/0.3s 即时同步：**仅前台**轮询 pendingCount / 推即时同步；开关与配对关系每轮重读，
 *   pendingCount 连续 0.3s 不变后推一轮；
 * - 回前台补一轮（`onResume`）：不依赖本地是否有待发变更。
 *
 * **前后台门控（第二轮复审 P1-5）**：协调器从 Compose 搬到进程级后，如果不门控，退到后台仍会
 * 每 200ms 查数据库 + 每 5 分钟主动同步，和 `SyncBackgroundService`（60s）/`SyncWorker`（15min）
 * 重复。现在：
 * - 200ms 即时循环与 5min 全量循环只在 `foreground` 时运行；退后台（ON_STOP）后即时循环挂起、
 *   pendingCount 清零，5min 循环挂起不 tick；后台主动同步只走常驻服务 / Worker 一条路径；
 * - 4s 控制循环保留（负责按偏好起停后台服务 / 保活监听；后台时只做轻量检查，不读同步数据）；
 * - 回到前台（ON_START → ON_RESUME）：ON_RESUME 立即补一轮全量（「前台…」）；5min 周期循环
 *   重新起 5 分钟计时，避免和补同步同一时刻重复；冷启动首次 ON_RESUME 仍跳过（由 5min 循环首轮覆盖）。
 * 门控状态机见 [ForegroundLoopGate]（纯逻辑，可单测）。
 *
 * 不改 [SyncBackgroundService]/[SyncWorker]/[LanSync]/[SyncPrefs]/[SyncEngine] 的内部行为，
 * 只调用它们现有的入口；唯一新增的启动步骤是 [start] 里同步补一次 `SyncEngine.ensureUpgradeBaseline()`
 * （旧库首次编辑前的字段戳基线，见该函数注释）。
 */
object SyncCoordinator {

    /** 4 秒轮询：开关 / 后台同步服务状态收敛。 */
    const val PREF_TICK_MS = 4_000L

    /** 5 分钟定时全量同步。 */
    const val FULL_SYNC_INTERVAL_MS = 5 * 60 * 1000L

    /** 待发变更轮询间隔。只在前台且启用同步/自动同步/有配对设备时轮询；调低可缩短即时同步延迟。 */
    const val PENDING_POLL_MS = 200L

    /**
     * pendingCount 连续稳定多久才推即时同步。
     *
     * 300ms 足以合并一次用户操作内的连续写入；比 PC 端 0.7s 更激进，换来约 0.4~0.6s 的
     * 端到端即时同步体感。快速连续多次操作可能多触发几轮完整 op log 上传，属于预期取舍。
     */
    const val INSTANT_SYNC_DEBOUNCE_MS = 300L

    private const val TAG = "SyncCoordinator"

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    /** 前后台门控状态机：前台循环（即时/5min）只看它；`start()` 时是冷启动初始态。 */
    private val gate = ForegroundLoopGate()

    @Volatile
    private var appContext: Context? = null

    @Volatile
    private var started: Boolean = false

    // 仅在 start() 里赋值、resetForTest() 里清零；@Synchronized 保护。
    private var serverLoop: Job? = null
    private var fullSyncLoop: Job? = null
    private var instantSyncLoop: Job? = null

    private val _pendingCount = MutableStateFlow(0)

    /**
     * 最近一次轮询到的本地待发变更数。
     *
     * 只在「前台 + 启用同步 + 自动同步 + 至少一台已配对设备」时才真正轮询（和旧逻辑一样跳过无意义的查询）；
     * 条件不满足时置 0。退后台（ON_STOP）会立刻清零，后台同步不通过它触发。
     * 当前 UI 没有订阅它，留给后续底部/设置页展示待同步数量。
     */
    val pendingCount: StateFlow<Int> = _pendingCount.asStateFlow()

    /**
     * 幂等启动：只有第一次调用会真正起循环。进程被杀后静态状态清空，下次启动重新拉起。
     *
     * 在 `MainActivity.onCreate` 调用（最稳：Activity 重建/切页/旋转都不会重复起，
     * 也不依赖 Composable 生命周期）。
     */
    @Synchronized
    fun start(context: Context) {
        if (started) return
        val app = context.applicationContext
        appContext = app
        started = true

        /*
         * 升级边界（复审建议 1）：旧库 tasks 行有 fieldHlc 但没有 sync_row_state 时，必须在用户能编辑之前
         * 补好「编辑前」的基线；否则用户首次编辑的字段仍沿用旧戳，被对端当旧值忽略。
         * 这里在 `start()` 返回前同步执行（MainActivity.onCreate 在 setContent 前调用 → 早于任何编辑），
         * 只补缺行、幂等；失败只记日志，不阻塞启动（drainOutbox 里仍有兜底）。
         */
        runCatching { SyncEngine.of(app).ensureUpgradeBaseline() }
            .onFailure { Log.w(TAG, "同步升级基线补齐失败（不阻塞启动；drainOutbox 仍会兜底）", it) }

        // F06：旧 SharedPreferences 课表设置一次性迁进同步表（幂等；无保存记录时不建行、不发布默认值）。
        runCatching { TimetablePrefs.ensureMigrated(app) }
            .onFailure { Log.w(TAG, "课表设置迁移失败（继续使用旧 Prefs 回退）", it) }

        // F08：主题色同样只在旧值确有保存时迁移；并把历史上无效的 scope_settings=false 规范化一次。
        runCatching { AppearancePrefs.ensureMigrated(app) }
            .onFailure { Log.w(TAG, "主题色迁移失败（继续使用旧 Prefs 回退）", it) }
        runCatching { SyncPrefs.normalizeLegacyScopes(app) }
            .onFailure { Log.w(TAG, "同步范围默认值规范化失败", it) }

        // 旧实现里这三件事在根节点 LaunchedEffect 首帧做；现在进程启动时做一次即可（均幂等）。
        runCatching { LanSync.shared(app) }
            .onFailure { Log.w(TAG, "初始化 LanSync 失败", it) }
        SyncWorker.schedule(app)
        ReminderDailyWorker.schedule(app)

        serverLoop = scope.launch { runServerLoop(app) }
        fullSyncLoop = scope.launch { runFullSyncLoop(app) }
        instantSyncLoop = scope.launch { runInstantSyncLoop(app) }
    }

    /**
     * 当天首次启动检查 op 历史：后台执行日快照压缩（不阻塞启动/UI）。
     * 由 `MainActivity.onCreate` 在 [start] 之后调用；同一天只做一次（日期记在 sync_state）。
     */
    fun checkDailySnapshot() {
        val app = appContext ?: return
        scope.launch {
            runCatching {
                withContext(Dispatchers.IO) { SyncEngine.of(app).snapshotIfNeeded() }
            }.onFailure { Log.w(TAG, "日快照检查失败（不阻塞启动）", it) }
        }
    }

    /** 切到前台（`ON_START`）：打开前台循环门控（即时轮询/5min 全量），后台服务靠它判断前后台。 */
    fun onForeground() {
        SyncForegroundState.foreground = true
        gate.onStart()
        Log.i(TAG, "onForeground：开启前台循环门控（即时轮询 / 5min 全量同步）")
    }

    /**
     * 退到后台（`ON_STOP`）：关闭前台循环门控（即时轮询停止、pendingCount 清零、5min 循环挂起），
     * 此后主动同步只由后台常驻服务 / WorkManager 兜底负责。
     */
    fun onBackground() {
        SyncForegroundState.foreground = false
        gate.onStop()
        _pendingCount.value = 0
        Log.i(TAG, "onBackground：关闭前台循环门控（即时轮询停止、pendingCount 清零、5min 循环挂起）")
    }

    /**
     * 回到前台（`ON_RESUME`）：补一轮完整同步，不依赖本地是否有待发变更。
     *
     * 这样某次同步因为对方锁屏/后台被系统拦掉之后，只要两端都切回前台就能立刻对齐，不用等 5 分钟。
     * 冷启动后的第一次 `ON_RESUME` 跳过（5 分钟循环首轮会在首次进入前台后立即跑一轮，避免并发重复）；
     * 未 [start] 前调用安全忽略。
     */
    fun onResume() {
        if (!started) return
        val app = appContext ?: return
        // 门控状态机同步消费「冷启动首次 ON_RESUME 跳过」标记（开关在协程里读，避免主线程读偏好）
        val firstResume = gate.consumeFirstResume()
        scope.launch {
            try {
                val shouldCatchUp = shouldForegroundCatchUp(
                    enabled = SyncPrefs.enabled(app),
                    autoSync = SyncPrefs.autoSync(app),
                    firstResumeAfterStart = firstResume
                )
                Log.i(TAG, "onResume：前台补同步=$shouldCatchUp（冷启动首次=$firstResume）")
                if (shouldCatchUp) {
                    runFullSync(app, prefix = "前台")
                }
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                Log.w(TAG, "前台补同步失败", t)
            }
        }
    }

    // ---------------- 三个循环（与旧 ScheduleApp 的 LaunchedEffect 一一对应） ----------------

    /**
     * 4 秒一轮（原 `LaunchedEffect` #1，**保留在后台运行**）：
     * 1. 启用同步 → `ensureServing`（监听端口 + 广播），关闭 → 停服务/停广播；
     *    开关每轮重读，之后才打开开关的设备也能被发现/连接；
     * 2. 后台同步常驻服务跟着 `enabled && autoSync && backgroundSync` 启停——
     *    开关状态只有偏好一处真相，任何路径改了偏好（设置页、通知里的停止、配对页）都能在 4 秒内收敛。
     *
     * 后台时它仍要做这两件轻量的事（否则拿不到后台上线/停止的收敛）；它不读同步数据、
     * 不查 outbox、不做全量/即时同步，所以不会和后台服务/Worker 重复。
     */
    private suspend fun runServerLoop(app: Context) {
        coroutineScope {
            while (isActive) {
                try {
                    val enabled = SyncPrefs.enabled(app)
                    withContext(Dispatchers.IO) {
                        runCatching {
                            val lan = LanSync.shared(app)
                            // 配对页在前台时即使总开关没开也保持服务：否则 4 秒后关掉服务，
                            // 对端无法连回来/搜到本机（A 能连 B、B 不能连 A 的常见来源）。
                            if (shouldServeLan(enabled, lan.isPairingHeld())) {
                                lan.ensureServing()
                            } else {
                                lan.stopServer()
                                lan.stopBroadcast()
                            }
                        }.onFailure { Log.w(TAG, "切换局域网服务失败", it) }
                    }

                    val bgWanted = SyncPrefs.backgroundSyncWanted(app)
                    when (backgroundSyncAction(bgWanted, SyncBackgroundService.running)) {
                        BackgroundSyncAction.START -> SyncBackgroundService.start(app)
                        BackgroundSyncAction.STOP -> SyncBackgroundService.stop(app)
                        BackgroundSyncAction.NONE -> Unit
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (t: Throwable) {
                    Log.w(TAG, "同步服务轮询失败", t)
                }
                delay(PREF_TICK_MS)
            }
        }
    }

    /**
     * 5 分钟一轮（原 `LaunchedEffect` #2）：**只在前后台门控允许时运行**。
     *
     * - 冷启动首轮：等首次进入前台（ON_START → [ForegroundLoopGate.onStart]）后立即跑一次，
     *   对应旧行为「进前台跑一次，之后每 5 分钟一次」；冷启动首次 ON_RESUME 仍由
     *   [ForegroundLoopGate.onResumeCatchUp] 跳过，所以启动时只有这一轮；
     * - 周期轮：每 5 分钟到点，只有前台才跑；后台期间挂起等待回前台（不 tick、不查库、不写包），
     *   后台主动同步只由 SyncBackgroundService / SyncWorker 负责；
     * - 回到前台：ON_RESUME 已经补过一轮（「前台…」），周期循环重新起 5 分钟计时，
     *   避免和补同步同一时刻并发跑两轮。
     *
     * 开关每轮重读；文案沿用旧实现——定时循环直接写 `result.message`（不加前缀），
     * 只有回前台补同步写「前台…」、即时同步写「即时…」、后台服务写「后台…」、兜底 worker 写「兜底…」。
     */
    private suspend fun runFullSyncLoop(app: Context) {
        coroutineScope {
            // 冷启动首轮：等首次进入前台后立刻跑一次（旧行为「进前台跑一次」）
            gate.foreground.first { it }
            Log.i(TAG, "5min 全量循环：首次进入前台，立即跑冷启动首轮")
            runFullSyncIfForeground(app)
            while (isActive) {
                /*
                 * 前台周期：最多等 5 分钟；期间一旦退后台就立刻挂起（不必等满 5 分钟才睡）。
                 * - 5 分钟内没退后台 → 到点跑一轮；
                 * - 中途退后台 → 挂起等回前台；ON_RESUME 已补过一轮，回来后重新起 5 分钟计时，避免重复。
                 */
                val wentBackground = withTimeoutOrNull(FULL_SYNC_INTERVAL_MS) {
                    gate.foreground.first { !it }
                } != null
                if (wentBackground) {
                    // 后台：挂起循环，不 tick、不查库、不写包（后台同步交给 SyncBackgroundService/SyncWorker）
                    Log.i(TAG, "5min 全量循环：后台挂起（后台同步交给 SyncBackgroundService/SyncWorker）")
                    gate.foreground.first { it }
                    Log.i(
                        TAG,
                        "5min 全量循环：回到前台，重新起 ${FULL_SYNC_INTERVAL_MS / 1000}s 计时（ON_RESUME 已补同步）"
                    )
                    continue
                }
                // 到点瞬间若刚好退后台（竞态）：tick 判定为 WAIT，跳过这一轮
                if (gate.onFullSyncTick() == FullSyncLoopAction.RUN) {
                    runFullSyncIfForeground(app)
                }
            }
        }
    }

    /**
     * 5min 循环（含冷启动首轮）的一次尝试：每次重新读偏好，要求当前在前台且
     * `enabled && autoSync`；后台/关开关时什么都不做（只写日志级别为无）。
     */
    private suspend fun runFullSyncIfForeground(app: Context) {
        try {
            if (gate.shouldRunFullSync(SyncPrefs.enabled(app), SyncPrefs.autoSync(app))) {
                runFullSync(app, prefix = null)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            Log.w(TAG, "定时同步失败", t)
        }
    }

    /**
     * 一轮完整同步：文件夹共享目录 + 所有已配对设备直连。
     *
     * 与旧实现一致：两个动作包在同一个 `runCatching` 里（前者抛异常则跳过后者），
     * 且只在 `tried > 0`（真的尝试过配对设备）时写最近同步时间与文案。
     */
    private suspend fun runFullSync(app: Context, prefix: String?) {
        withContext(Dispatchers.IO) {
            runCatching {
                val engine = SyncEngine.of(app)
                // 文件夹模式（如果配了共享目录）
                engine.syncNow(SyncEngine.shareDir(app))
                // 局域网：和每台已配对设备各跑一轮
                val result = LanSync.syncAllPaired(app)
                if (result.tried > 0) {
                    SyncPrefs.setLastSyncAt(app, System.currentTimeMillis())
                    SyncPrefs.setLastSyncMessage(app, syncMessage(prefix, result.message))
                }
            }.onFailure { Log.w(TAG, "完整同步失败（prefix=${prefix.orEmpty()}）", it) }
        }
    }

    /**
     * 待发变更轮询（原 `LaunchedEffect` #3）：200ms 一轮；本地一有改动，pendingCount 连续稳定
     * 0.3 秒就推给已配对设备（把连续操作合并成一次）。**只在前后台门控允许时运行**。
     *
     * - 退后台（ON_STOP）后：不再轮询（挂起等待回前台），pendingCount 清零；后台主动同步交给
     *   SyncBackgroundService / SyncWorker；
     * - 前台时：开关与配对关系每轮重读；关闭同步/自动同步、或没有已配对设备时直接跳过
 *   （也不查 pendingCount），与旧逻辑一致，避免无意义地每 200ms 扫一遍 outbox；
     * - pendingCount 查询/防抖期间若刚好退到后台：本轮作废、不触发即时同步、计数清零。
     */
    private suspend fun runInstantSyncLoop(app: Context) {
        val debouncer = InstantSyncDebouncer(INSTANT_SYNC_DEBOUNCE_MS)
        coroutineScope {
            while (isActive) {
                if (!gate.isForeground) {
            // 后台：不 200ms 空转、不查 pendingCount；等回前台再恢复轮询
                    debouncer.reset()
                    _pendingCount.value = 0
            Log.i(TAG, "即时轮询：后台挂起（停止 200ms pendingCount 轮询）")
                    gate.foreground.first { it }
                    Log.i(TAG, "即时轮询：回到前台恢复")
                }
                // 前台：等 200ms 轮询间隔；期间一旦退后台就立刻回循环顶部挂起（不等满 200ms 再查偏好）
                val wentBackground = withTimeoutOrNull(PENDING_POLL_MS) {
                    gate.foreground.first { !it }
                } != null
                if (wentBackground) continue
                try {
                    val active = gate.shouldRunInstant(
                        enabled = SyncPrefs.enabled(app),
                        autoSync = SyncPrefs.autoSync(app),
                        pairedPeerCount = SyncPrefs.pairedPeers(app).size
                    )
                    if (!active) {
                        debouncer.reset()
                        _pendingCount.value = 0
                        continue
                    }
                    val pending = withContext(Dispatchers.IO) {
                        runCatching { SyncEngine.of(app).pendingCount() }.getOrDefault(0)
                    }
                    // 查询期间可能已退到后台：后台不推即时同步、不保留计数
                    if (!gate.isForeground) {
                        debouncer.reset()
                        _pendingCount.value = 0
                        continue
                    }
                    if (_pendingCount.value != pending) {
                        // 前台轮询到的待发数变化才打日志（后台不轮询，不会刷这条）
                        Log.d(TAG, "pendingCount=$pending")
                        _pendingCount.value = pending
                    }
                    if (!debouncer.onPending(pending, System.currentTimeMillis())) continue

                    // 触发前再确认一次前台（防抖窗口里退后台）
                    if (!gate.isForeground) {
                        debouncer.reset()
                        _pendingCount.value = 0
                        continue
                    }
                    Log.i(TAG, "即时同步触发：pendingCount=$pending 已稳定 ${INSTANT_SYNC_DEBOUNCE_MS}ms")
                    withContext(Dispatchers.IO) {
                        runCatching {
                            val result = LanSync.syncAllPaired(app)
                            if (result.tried > 0) {
                                SyncPrefs.setLastSyncAt(app, System.currentTimeMillis())
                                SyncPrefs.setLastSyncMessage(app, syncMessage("即时", result.message))
                            }
                        }.onFailure { Log.w(TAG, "即时同步失败", it) }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (t: Throwable) {
                    Log.w(TAG, "待发变更轮询失败", t)
                }
            }
        }
    }

    // ---------------- 测试辅助 ----------------

    /** 测试用：重置单例状态并取消循环，便于验证启动幂等/重启。生产代码不要调用。 */
    @VisibleForTesting
    @Synchronized
    internal fun resetForTest() {
        serverLoop?.cancel()
        fullSyncLoop?.cancel()
        instantSyncLoop?.cancel()
        serverLoop = null
        fullSyncLoop = null
        instantSyncLoop = null
        started = false
        // 测试隔离：等价进程被杀 —— 把可能由 4s 循环拉起的局域网服务一并收掉，避免端口/静态实例泄漏
        appContext?.let { app ->
            runCatching {
                val lan = LanSync.shared(app)
                lan.stopServer()
                lan.stopBroadcast()
            }
        }
        appContext = null
        gate.reset()
        SyncForegroundState.foreground = false
        _pendingCount.value = 0
    }

    @VisibleForTesting
    internal fun isStartedForTest(): Boolean = started

    @VisibleForTesting
    internal fun activeLoopCountForTest(): Int =
        listOf(serverLoop, fullSyncLoop, instantSyncLoop).count { it?.isActive == true }

    /** 测试用：当前前台门控状态（与 [SyncForegroundState.foreground] 应始终一致）。 */
    @VisibleForTesting
    internal fun isForegroundForTest(): Boolean = gate.isForeground

    /** 测试用：按当前前台状态 + 真实偏好，5min 全量循环此刻是否被门控允许运行。 */
    @VisibleForTesting
    internal fun fullSyncLoopEnabledForTest(): Boolean {
        val app = appContext ?: return false
        return gate.shouldRunFullSync(SyncPrefs.enabled(app), SyncPrefs.autoSync(app))
    }

    /** 测试用：按当前前台状态 + 真实偏好 + 配对关系，200ms 即时循环此刻是否被门控允许运行。 */
    @VisibleForTesting
    internal fun instantSyncLoopEnabledForTest(): Boolean {
        val app = appContext ?: return false
        return gate.shouldRunInstant(
            enabled = SyncPrefs.enabled(app),
            autoSync = SyncPrefs.autoSync(app),
            pairedPeerCount = SyncPrefs.pairedPeers(app).size
        )
    }
}

// ---------------- 可单测的纯逻辑（不依赖 Android / 协程调度） ----------------

/** 4s 轮询对后台同步常驻服务该做的动作。 */
internal enum class BackgroundSyncAction { START, STOP, NONE }

/**
 * 「启用同步 + 自动同步 + 后台同步」都开 → 需要常驻服务；否则停。
 * 只在该启动时启动、该停止时停止，状态一致时什么都不做（避免每 4 秒重复 startForegroundService）。
 */
internal fun backgroundSyncAction(wanted: Boolean, running: Boolean): BackgroundSyncAction = when {
    wanted && !running -> BackgroundSyncAction.START
    !wanted && running -> BackgroundSyncAction.STOP
    else -> BackgroundSyncAction.NONE
}

/** 5 分钟定时全量同步：启用同步 + 自动同步都开才跑。 */
internal fun shouldRunFullSync(enabled: Boolean, autoSync: Boolean): Boolean = enabled && autoSync

/**
 * 前台循环门控（第二轮复审 P1-5）：
 * 200ms 即时轮询/即时同步 与 5min 全量同步只在**前台**且「启用同步 + 自动同步」都开时运行。
 * 后台主动同步只由 SyncBackgroundService（60s）/ SyncWorker（15min）负责，避免两条路径重复。
 */
internal fun shouldRunForegroundLoops(
    foreground: Boolean,
    enabled: Boolean,
    autoSync: Boolean
): Boolean = foreground && shouldRunFullSync(enabled, autoSync)

/**
 * 4 秒局域网控制循环是否保持服务：同步总开关开着，或配对页在前台持有服务。
 *
 * 配对是显式操作，即使总开关没开也要能互相发现、配对和双向手动同步；否则 4 秒后
 * 服务被停掉，只有对方主动连过来这一条路，表现为“A 能连 B、B 不能连 A”。
 */
internal fun shouldServeLan(enabled: Boolean, pairingHeld: Boolean): Boolean =
    enabled || pairingHeld

/**
 * 即时同步（200ms pendingCount 轮询 + 0.3s 防抖推送）的完整门控：
 * 前台 + 启用同步 + 自动同步 + 至少一台已配对设备。
 */
internal fun shouldRunInstantSync(
    foreground: Boolean,
    enabled: Boolean,
    autoSync: Boolean,
    pairedPeerCount: Int
): Boolean = foreground && shouldPollPending(enabled, autoSync, pairedPeerCount)

/**
 * 回前台补同步的判断：
 * - 仍然要求「启用同步 + 自动同步」都开；
 * - [firstResumeAfterStart] = 冷启动后的第一次 `ON_RESUME`：5 分钟循环首轮会在首次进入前台后立即跑一轮，
 *   跳过以免冷启动并发跑两轮（旧实现在冷启动时只有循环首轮那一轮）。
 */
internal fun shouldForegroundCatchUp(
    enabled: Boolean,
    autoSync: Boolean,
    firstResumeAfterStart: Boolean = false
): Boolean = enabled && autoSync && !firstResumeAfterStart

/**
 * 即时同步轮询条件：开关开着、自动同步开着、且至少有一台已配对设备。
 * 没有已配对设备时旧逻辑直接跳过（连 pendingCount 都不查）。
 */
internal fun shouldPollPending(enabled: Boolean, autoSync: Boolean, pairedPeerCount: Int): Boolean =
    enabled && autoSync && pairedPeerCount > 0

/** 5min 循环到点时下一步该做什么（见 [ForegroundLoopGate.onFullSyncTick]）。 */
internal enum class FullSyncLoopAction {
    /** 当前在后台：5min 循环挂起等待回前台（不 tick、不查库、不写包）。 */
    WAIT_FOR_FOREGROUND,

    /** 当前在前台：可以跑一轮（是否真跑仍看开关，见 [shouldRunForegroundLoops]）。 */
    RUN
}

/**
 * 前台循环门控状态机（纯逻辑；[SyncCoordinator] 的 5min / 即时循环共用，可单测事件序列）。
 *
 * 事件语义：
 * - 冷启动初始态：`foreground=false`，两个前台循环都不跑；5min 循环的冷启动首轮在首次
 *   [onStart] 后立即跑一次（旧行为「进前台跑一次」）；冷启动首次 ON_RESUME 由
 *   [onResumeCatchUp] 跳过，所以启动时只有这一轮；
 * - [onStop]（ON_STOP）：进入后台，两个前台循环立即停（即时轮询挂起、pendingCount 清零；
 *   5min 周期 tick 返回 [FullSyncLoopAction.WAIT_FOR_FOREGROUND]，不触发全量同步）；
 * - 再次 [onStart] + [onResumeCatchUp]：ON_RESUME 立即补一轮全量（「前台」前缀）；
 *   5min 周期循环由 `SyncCoordinator` 重新起 5 分钟计时避让，不会同一时刻重复；
 * - [reset]：回到冷启动初始态（测试用）。
 */
internal class ForegroundLoopGate {

    private val _foreground = MutableStateFlow(false)

    /** 前台状态流；[SyncCoordinator] 在后台时用它挂起循环（`first { it }`）。 */
    val foreground: StateFlow<Boolean> = _foreground.asStateFlow()

    /** 当前是否前台（与 [SyncForegroundState.foreground] 由协调器同步维护）。 */
    val isForeground: Boolean get() = _foreground.value

    /** 冷启动后的第一次 ON_RESUME 跳过补同步（由 5min 循环首轮覆盖）。 */
    private var firstResumeAfterStart: Boolean = true

    /** 对应 ON_START。 */
    fun onStart() {
        _foreground.value = true
    }

    /** 对应 ON_STOP。 */
    fun onStop() {
        _foreground.value = false
    }

    /**
     * 5min 循环到点/等待结束后的下一步：前台 → [FullSyncLoopAction.RUN]；后台 → 挂起等待回前台。
     */
    fun onFullSyncTick(): FullSyncLoopAction =
        if (isForeground) FullSyncLoopAction.RUN else FullSyncLoopAction.WAIT_FOR_FOREGROUND

    /** 即时轮询/即时推送是否该跑（见 [shouldRunInstantSync]）。 */
    fun shouldRunInstant(enabled: Boolean, autoSync: Boolean, pairedPeerCount: Int): Boolean =
        shouldRunInstantSync(isForeground, enabled, autoSync, pairedPeerCount)

    /** 5min 全量同步是否该跑（见 [shouldRunForegroundLoops]）。 */
    fun shouldRunFullSync(enabled: Boolean, autoSync: Boolean): Boolean =
        shouldRunForegroundLoops(isForeground, enabled, autoSync)

    /**
     * ON_RESUME 是否补一轮全量的可测组合：[consumeFirstResume] + [shouldForegroundCatchUp]。
     * 生产代码在 [SyncCoordinator.onResume] 里同样先 [consumeFirstResume] 再判断开关（开关在协程里读）。
     * 顺序：冷启动首次 ON_RESUME 先消费标记（无论开关开没开，与旧实现一致）。
     */
    fun onResumeCatchUp(enabled: Boolean, autoSync: Boolean): Boolean =
        shouldForegroundCatchUp(enabled, autoSync, firstResumeAfterStart = consumeFirstResume())

    /**
     * 消费「冷启动首次 ON_RESUME」标记：返回本次是否为冷启动后的第一次（首次应跳过补同步，
     * 由 5min 循环首轮在首次进入前台时负责这一轮）。
     */
    fun consumeFirstResume(): Boolean {
        val first = firstResumeAfterStart
        firstResumeAfterStart = false
        return first
    }

    /** 回到冷启动初始态（测试重置用）。 */
    fun reset() {
        _foreground.value = false
        firstResumeAfterStart = true
    }
}

/**
 * 同步结果文案：`前台` / `即时` 等前缀直接拼在 `result.message` 前；
 * 定时循环旧版没有前缀，传 `null`/空串保持原样。
 */
internal fun syncMessage(prefix: String?, message: String): String =
    if (prefix.isNullOrEmpty()) message else prefix + message

/**
 * 「改完就同步」的防抖状态机（200ms 轮询 + 0.3s 稳定窗口的纯逻辑版）。
 *
 * 规则与旧实现逐条一致：
 * - pending 为 0 → 清空状态，不触发；
 * - pending 与上次不同 → 记下新值并重新计时，不触发；
 * - pending 与上次相同且距离计时起点 ≥ [debounceMs] → 触发一次并清空状态；
 * - 时间由调用方注入，方便单测覆盖边界。
 */
internal class InstantSyncDebouncer(private val debounceMs: Long = SyncCoordinator.INSTANT_SYNC_DEBOUNCE_MS) {

    private var lastPending: Int = 0
    private var stableSince: Long = 0L

    fun reset() {
        lastPending = 0
        stableSince = 0L
    }

    /** 返回 true 表示此刻应触发一次即时同步（触发后状态已重置）。 */
    fun onPending(pending: Int, nowMillis: Long): Boolean {
        if (pending <= 0) {
            reset()
            return false
        }
        if (pending != lastPending) {
            lastPending = pending
            stableSince = nowMillis
            return false
        }
        if (nowMillis - stableSince < debounceMs) return false
        reset()
        return true
    }
}
