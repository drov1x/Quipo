package app.quipo.desktop

import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.isPrimaryPressed
import androidx.compose.ui.awt.ComposeWindow
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.zIndex
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.WindowPlacement
import androidx.compose.ui.window.WindowPosition
import androidx.compose.ui.window.application
import androidx.compose.ui.window.rememberWindowState
import app.quipo.core.Merger
import app.quipo.core.FieldPatch
import app.quipo.core.TaskFieldPatch
import app.quipo.core.ReminderType
import app.quipo.core.RepeatBacklogAction
import app.quipo.core.Store
import app.quipo.core.TaskDoneResult
import app.quipo.ai.AiRuntime
import app.quipo.ai.provider.McpHostAiToolExecutor
import kotlinx.coroutines.flow.collect
import app.quipo.mcp.bridge.McpStdioBridge
import app.quipo.mcp.data.McpIdempotencyStore
import app.quipo.mcp.host.McpHost
import app.quipo.mcp.protocol.ToolOrigin
import app.quipo.mcp.tools.CanonicalToolCatalog
import app.quipo.mcp.tools.DeleteTools
import app.quipo.mcp.tools.McpDeleteCoordinator
import app.quipo.mcp.tools.ReadTools
import app.quipo.mcp.tools.WriteTools
import app.quipo.sync.engine.SyncManager
import java.io.File
import java.time.LocalDate
import java.time.ZoneId
import java.util.concurrent.atomic.AtomicBoolean
import javax.swing.SwingUtilities
import kotlin.math.roundToInt
import kotlin.system.exitProcess
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

enum class Page(val title: String) {
    AGENDA("日程"),
    VIEW("视图"),
    QUADRANT("四象限"),
    POMODORO("番茄钟"),
    TIMETABLE("课表"),
    MEMO("备忘"),
    AI("AI")
}

/** 左栏可选的范围：智能列表 + 具体清单。 */
sealed interface Scope {
    data object MyDay : Scope
    data object Inbox : Scope
    data object All : Scope
    data object Pending : Scope
    data object Done : Scope
    data object Past7 : Scope
    data object Next7 : Scope
    data class ListScope(val id: String) : Scope
}

    /** 右栏状态：默认统计 / 日程详情 / 新建或编辑 / 回收站 / 课程只读详情。 */
    sealed interface RightPanel {
        data object Stats : RightPanel
        data class Detail(val taskId: String) : RightPanel
        data class Editor(val taskId: String?) : RightPanel
        data object Trash : RightPanel
        /** 日程页课程行的只读详情；不切页、不打开课表编辑器。 */
        data class CourseDetail(val courseId: String) : RightPanel
    }

/** 第二实例的激活请求与同步刷新请求都通过它切到 Swing/Compose 线程。 */
class DesktopBridge {
    private var refreshHook: (() -> Unit)? = null
    private var pendingRefresh = false

    /**
     * 刷新回调。组合/窗口尚未就绪时收到的刷新请求先记 pending，
     * 等回调安装后补执行一次（与 [pendingActivate] 同语义）。
     */
    var onRefresh: (() -> Unit)?
        get() = synchronized(this) { refreshHook }
        set(value) {
            synchronized(this) {
                refreshHook = value
                if (value != null && pendingRefresh) {
                    pendingRefresh = false
                    SwingUtilities.invokeLater { value() }
                }
            }
        }

    private var activateHook: (() -> Unit)? = null
    private var pendingActivate = false

    @Synchronized
    fun requestRefresh() {
        val hook = refreshHook
        if (hook == null) {
            pendingRefresh = true
        } else {
            SwingUtilities.invokeLater { hook() }
        }
    }

    @Synchronized
    fun setActivateHook(hook: (() -> Unit)?) {
        activateHook = hook
        if (hook != null && pendingActivate) {
            pendingActivate = false
            SwingUtilities.invokeLater { hook() }
        }
    }

    @Synchronized
    fun requestActivate() {
        val hook = activateHook
        if (hook == null) {
            pendingActivate = true
        } else {
            SwingUtilities.invokeLater { hook() }
        }
    }
}

private data class ReminderOpenRequest(
    val type: ReminderType,
    val refId: String,
    val seq: Int
)

// ---------------- 重复/逾期体系：App 级弹窗状态（均经 Main 提升） ----------------

/** 完成重复任务后的积压询问：本次已完成（KEEP），是否对剩余逾期调用「全部跳过」。 */
private data class BacklogPrompt(
    val taskId: String,
    val title: String,
    val overdueOthers: Int,
)

/** 删除确认（右键 / Delete 键 / 批量 / 编辑器与详情行内第二步）：确认后才逐条走 store.deleteEntity("task", id)。 */
private data class TaskDeletePrompt(
    val ids: List<String>,
    val hasRepeat: Boolean,
)

/** App 组合创建番茄引擎后注册；`main` 的退出路径在退出前调用它落检查点。 */
private var pomodoroExitSave: (() -> Unit)? = null

fun main(args: Array<String>) {
    val dataDir = File(
        System.getProperty("sm.dataDir")
            ?: System.getenv("QUIPO_DATA_DIR")
            ?: defaultDataDir()
    )
    dataDir.mkdirs()

    // stdio 桥：必须在单实例锁/Store/Compose 之前处理，且不打印任何东西到 stdout
    // （stdout 只留给 MCP 协议消息；桥自己把日志隔离到 stderr/文件）。
    if (args.contains("--mcp-stdio")) {
        exitProcess(McpStdioBridge.run(dataDir))
    }

    val trayAvailable = runCatching { java.awt.SystemTray.isSupported() }.getOrDefault(false)
    val wantBackground = args.any { it == "--background" || it == "--tray" } ||
        System.getenv("SM_BACKGROUND") == "1"
    val startInBackground = wantBackground && trayAvailable

    // 单实例必须在创建 Store 之前判断；已有实例时直接退出，不碰数据库、不弹窗。
    val instance = when (val acquired = DesktopInstance.acquire(
        dataDir,
        requestActivation = !wantBackground
    )) {
        is DesktopInstance.AcquireResult.Primary -> acquired.instance
        is DesktopInstance.AcquireResult.AlreadyRunning -> {
            println("Quipo 已在运行")
            return
        }
    }
    val bridge = DesktopBridge()
    instance.onActivate { bridge.requestActivate() }

    val store = Store(dataDir.resolve("schedule.db"))
    NoiseEngine.attach(dataDir)
    bootstrapDemo(store)
    // D1：历史无时间日程一次性补时间（幂等；规则见 Store.migrateUnscheduledTasks）。
    store.migrateUnscheduledTasks()

    // QA：SM_QA_REMINDER_SECONDS=15 时建一条 15 秒后到期、准点提醒的任务，仅用于独立测试库
    System.getenv("SM_QA_REMINDER_SECONDS")?.toLongOrNull()?.takeIf { it in 1L..3600L }?.let { seconds ->
        store.createTask(
            title = "QA 提醒测试",
            dueAt = System.currentTimeMillis() + seconds * 1000L,
            important = false,
            urgent = false,
            notes = "",
            reminderMinutes = 0
        )
    }

    val desktopPrefs = DesktopPrefs(store)
    if (desktopPrefs.autostart && desktopPrefs.autostartSupported) {
        runCatching { Autostart.repairIfNeeded() }
        desktopPrefs.refreshAutostart()
    }

    val reminderService = ReminderService(store, dataDir)
    val syncManager = SyncManager(
        store.syncBackend,
        store.syncEngine,
        dataDir,
        System.getenv("SM_LAN_PORT")?.toIntOrNull() ?: SyncManager.LAN_PORT
    )
    syncManager.onDataChanged = { bridge.requestRefresh() }

    // MCP：同一个桌面适配器同时提供只读、写入与删除端口。
    // 宿主构造只读设置文件、不监听；start() 由组合里的 DisposableEffect 调用一次。
    // MCP 写/删成功后请求主界面刷新（bridge.onRefresh 已由组合接到 refresh()）。
    val mcpAdapter = McpDesktopAdapter(
        store,
        syncManager,
        onLocalMutation = { bridge.requestRefresh() }
    )
    val mcpIdempotencyStore = McpIdempotencyStore(File(dataDir, "mcp-idempotency.json"))
    val deleteUi = McpDeleteUiController()
    val timetableConfirmUi = McpTimetableStartNewUiController()
    // 清理阶段先置位：即使有 worker 卡在宿主锁上，也不能在 Store 关闭后继续删除。
    val mcpShuttingDown = AtomicBoolean(false)
    var mcpHostRef: McpHost? = null
    var aiRuntimeRef: AiRuntime? = null
    val deleteCoordinator = McpDeleteCoordinator(
        readPort = mcpAdapter,
        deletePort = mcpAdapter,
        confirm = { request -> deleteUi.request(request) },
        // 按来源判断权限：外部 MCP 看 MCP 设置，内置 AI 页看 AI 自己的权限（两者互相独立）。
        isAllowed = { origin ->
            originAllowed(
                origin = origin,
                shuttingDown = mcpShuttingDown.get(),
                aiPermission = aiRuntimeRef?.settings()?.permission,
                mcpSettings = mcpHostRef?.settings()
            )
        },
        permissionMode = { ctx ->
            when (ctx.origin) {
                ToolOrigin.AI -> aiRuntimeRef?.settings()?.permission?.wireValue
                ToolOrigin.MCP -> mcpHostRef?.settings()?.mode
            }
        }
    )
    // 工具定义（name/title/description/inputSchema/outputSchema/annotations）来自
    // contracts/ai/v1 的机械同步资源；handler 仍是下面的真实领域实现。
    val mcpTools = CanonicalToolCatalog.apply(
        ReadTools(mcpAdapter).tools +
            WriteTools(
                mcpAdapter,
                mcpAdapter,
                mcpIdempotencyStore,
                startNewConfirm = { request -> timetableConfirmUi.request(request) }
            ).tools +
            DeleteTools(deleteCoordinator).tools
    )
    CanonicalToolCatalog.requireComplete(mcpTools)
    val mcpHost = McpHost(
        dataDir = dataDir,
        tools = mcpTools,
        appVersion = "0.9.0.0"
    )
    mcpHostRef = mcpHost
    // 内置 AI 页：与外部 MCP 共用同一套工具执行管线，但权限/Key 独立。
    val aiRuntime = AiRuntime(dataDir, McpHostAiToolExecutor(mcpHost))
    aiRuntimeRef = aiRuntime

    val cleanedUp = AtomicBoolean(false)
    try {
        application(exitProcessOnExit = false) {
            var windowVisible by remember { mutableStateOf(!startInBackground) }
            var activateSignal by remember { mutableIntStateOf(0) }
            var quitting by remember { mutableStateOf(false) }
            var openRequest by remember { mutableStateOf<ReminderOpenRequest?>(null) }
            var reminderSettingsRequest by remember {
                mutableIntStateOf(if (System.getenv("SM_REMINDERS_OPEN") == "1") 1 else 0)
            }
            var trayHintShown by remember { mutableStateOf(false) }
            // 备忘编辑器的未保存状态：需要跨 MemoPage/App/窗口关闭共享。
            var memoGuard by remember { mutableStateOf(MemoGuardState()) }
            val memoLeaveRequests = remember { MemoLeaveRequests() }
            // 退出请求计数：真正的守卫判断在 App 内（任务/课表/视图编辑器状态都在组合里）。
            var quitSignal by remember { mutableIntStateOf(0) }

            val traySupported = remember {
                runCatching { java.awt.SystemTray.isSupported() }.getOrDefault(false)
            }

            fun showMainWindow() {
                windowVisible = true
                activateSignal++
            }

            fun quitApp() {
                if (!quitting) {
                    quitting = true
                    WindowHideHooks.onBeforeHide?.invoke()
                    // 番茄引擎在 App 组合里注册：退出前落最后一个检查点（重启恢复为暂停，不补记）。
                    runCatching { pomodoroExitSave?.invoke() }
                    // 退出前释放白噪音声卡线和文件句柄；托盘隐藏不经过这里，播放不受影响。
                    NoiseEngine.stopAllAndWait(1_000)
                    exitApplication()
                }
            }

            /**
             * 真正会退出应用的入口（关窗且不驻留托盘 / 托盘「退出」/ Alt+F4）：
             * 先交给 App 内的统一未保存守卫；没有脏编辑器时 App 直接调用 onExit。
             */
            fun requestQuit() {
                if (quitting) return
                quitSignal++
            }

            // 托盘：用 Swing 自绘菜单替代 Compose Tray（后者在 Windows 上是 AWT 原生
            // PopupMenu，中文字形缺失）。菜单内容每次弹出时按最新状态重建。
            val tray = remember(traySupported) {
                if (!traySupported) null else TrayController(
                    entries = {
                        trayMenuEntries(
                            autostartSupported = desktopPrefs.autostartSupported,
                            autostart = desktopPrefs.autostart,
                            snoozeMinutes = reminderService.prefs.snoozeMinutes
                        )
                    },
                    onAction = { action ->
                        when (action) {
                            TrayMenuAction.OPEN -> showMainWindow()
                            TrayMenuAction.SYNC_NOW -> runCatching { syncManager.triggerSync() }
                            TrayMenuAction.REMINDER_SETTINGS -> {
                                showMainWindow()
                                reminderSettingsRequest++
                            }
                            TrayMenuAction.COMPLETE_LATEST -> runCatching { reminderService.completeLatest() }
                            TrayMenuAction.SNOOZE_LATEST -> runCatching { reminderService.snoozeLatest() }
                            // 开机自启由勾选项单独处理
                            TrayMenuAction.AUTOSTART -> Unit
                            TrayMenuAction.QUIT -> requestQuit()
                        }
                    },
                    onAutostartToggle = { checked -> desktopPrefs.setAutostart(checked) }
                )
            }
            DisposableEffect(tray) {
                tray?.install()
                onDispose { tray?.close() }
            }

            // 删除确认弹窗需要把窗口从托盘/最小化带到前台；raiseWindow 由 worker 线程经
            // SwingUtilities.invokeLater 调到 EDT，因此这里可以安全地修改 Compose 状态。
            DisposableEffect(deleteUi) {
                deleteUi?.raiseWindow = { showMainWindow() }
                onDispose { deleteUi?.raiseWindow = {} }
            }

            DisposableEffect(timetableConfirmUi) {
                timetableConfirmUi?.raiseWindow = { showMainWindow() }
                onDispose { timetableConfirmUi?.raiseWindow = {} }
            }

            DisposableEffect(Unit) {
                bridge.setActivateHook { showMainWindow() }
                onDispose { bridge.setActivateHook(null) }
            }

            DisposableEffect(Unit) {
                reminderService.onNotify = { title, body, warning ->
                    tray?.notify(title, body, warning)
                }
                reminderService.onOpenTarget = { type, refId ->
                    showMainWindow()
                    openRequest = ReminderOpenRequest(type, refId, (openRequest?.seq ?: 0) + 1)
                }
                reminderService.onDataChanged = { bridge.requestRefresh() }
                reminderService.trayAvailable = { traySupported }
                reminderService.start()
                syncManager.start()
                runCatching { mcpHost.start() }
                    .onFailure { System.err.println("MCP 启动失败：${it.javaClass.simpleName}") }
                onDispose {
                    reminderService.onNotify = { _, _, _ -> }
                    reminderService.onOpenTarget = { _, _ -> }
                    reminderService.onDataChanged = {}
                    reminderService.trayAvailable = { true }
                }
            }

            Window(
                onCloseRequest = {
                    WindowHideHooks.onBeforeHide?.invoke()
                    if (!quitting && desktopPrefs.closeToTray && traySupported) {
                        windowVisible = false
                        if (!trayHintShown) {
                            trayHintShown = true
                            tray?.notify(
                                "Quipo",
                                "仍在后台运行；点击托盘图标可重新打开，右键可退出。"
                            )
                        }
                    } else {
                        requestQuit()
                    }
                },
                title = "Quipo",
                undecorated = true,
                visible = windowVisible,
                state = rememberWindowState(
                    placement = WindowPlacement.Floating,
                    position = WindowPosition(Alignment.Center),
                    width = 1200.dp,
                    height = 780.dp
                )
            ) {
                // 调试构建/打包构建统一：窗口与任务栏显式显示 Quipo 新 Logo，而非 Java 默认咖啡杯。
                LaunchedEffect(window) { runCatching { window.iconImages = loadWindowIconImages() } }
                // AWT 的尺寸/坐标单位是 96dpi 逻辑像素；Windows 125%/150% 缩放下它与 Compose dp 1:1，
                // 所以 1060x700 本来就是 1060x700dp（不要再乘 defaultTransform.scaleX）。
                window.minimumSize = java.awt.Dimension(1060, 700)
                window.background = java.awt.Color(12, 12, 14)
                window.setLocationRelativeTo(null)
                App(
                    window = window,
                    store = store,
                    dataDir = dataDir,
                    syncManager = syncManager,
                    reminderService = reminderService,
                    desktopPrefs = desktopPrefs,
                    bridge = bridge,
                    openRequest = openRequest,
                    onOpenHandled = { openRequest = null },
                    reminderSettingsRequest = reminderSettingsRequest,
                    activateSignal = activateSignal,
                    traySupported = traySupported,
                    memoGuard = memoGuard,
                    onMemoGuardChange = { memoGuard = it },
                    memoLeaveRequests = memoLeaveRequests,
                    quitSignal = quitSignal,
                    onShowWindow = { showMainWindow() },
                    onExit = { quitApp() },
                    mcpHost = mcpHost,
                    deleteUi = deleteUi,
                    timetableConfirmUi = timetableConfirmUi,
                    onMcpAccessRevoked = {
                        deleteUi.cancelAll("设置变更")
                        timetableConfirmUi.cancelAll("设置变更")
                        deleteCoordinator.cancelAll("设置变更")
                    },
                    onMcpAccessRestored = {
                        deleteUi.reset()
                        timetableConfirmUi.reset()
                    },
                    onMcpIdempotencyReset = { mcpIdempotencyStore.clear() },
                    aiRuntime = aiRuntime,
                    onAiReadOnly = {
                        deleteUi.cancelAll("切换到只读")
                        timetableConfirmUi.cancelAll("切换到只读")
                        deleteCoordinator.cancelAll("切换到只读")
                    },
                    onAiReadWrite = {
                        deleteUi.reset()
                        timetableConfirmUi.reset()
                    }
                )
            }

            reminderService.cards.forEachIndexed { index, card ->
                key(card.id) {
                    ReminderCardWindow(
                        card = card,
                        index = index,
                        onComplete = { reminderService.complete(card) },
                        onSnooze = { reminderService.snooze(card) },
                        onDismiss = { reminderService.dismiss(card) },
                        onOpen = { reminderService.open(card) }
                    )
                }
            }
        }
    } finally {
        if (cleanedUp.compareAndSet(false, true)) {
            // 先唤醒等待确认的 MCP 工作线程并作废删除队列，再关闭宿主/Store。
            mcpShuttingDown.set(true)
            runCatching { deleteUi.cancelAll("应用退出") }
            runCatching { timetableConfirmUi.cancelAll("应用退出") }
            runCatching { deleteCoordinator.cancelAll("应用退出") }
            // 先取消在途 AI 回合，再关 MCP/Store（AI 工具调用还依赖它们）。
            runCatching { aiRuntimeRef?.close() }
            // 先关 MCP：停止接收并等待/取消在途工具调用，之后才能关 Store/JDBC。
            runCatching { mcpHost.close() }
            runCatching { mcpAdapter.close() }
            runCatching { deleteUi.close() }
            runCatching { timetableConfirmUi.close() }
            runCatching { reminderService.close() }
            runCatching { syncManager.close() }
            runCatching { Chime.stopReminder() }
            runCatching { Thread.sleep(120) }
            runCatching { store.close() }
            runCatching { instance.close() }
        }
    }
    exitProcess(0)
}

private fun defaultDataDir(): String {
    val local = System.getenv("LOCALAPPDATA")
    return if (local.isNullOrBlank()) {
        File(System.getProperty("user.home"), ".quipo").absolutePath
    } else {
        File(local, "Quipo").absolutePath
    }
}

@Composable
private fun App(
    window: ComposeWindow,
    store: Store,
    dataDir: File,
    syncManager: SyncManager,
    reminderService: ReminderService,
    desktopPrefs: DesktopPrefs,
    bridge: DesktopBridge,
    openRequest: ReminderOpenRequest?,
    onOpenHandled: () -> Unit,
    reminderSettingsRequest: Int,
    activateSignal: Int,
    traySupported: Boolean,
    memoGuard: MemoGuardState = MemoGuardState(),
    onMemoGuardChange: (MemoGuardState) -> Unit = {},
    memoLeaveRequests: MemoLeaveRequests = remember { MemoLeaveRequests() },
    /** 退出请求计数（托盘退出/关窗退出/Alt+F4）：由 App 内的统一未保存守卫处理。 */
    quitSignal: Int = 0,
    /** 把主窗口带到前台（退出确认需要窗口可见）。 */
    onShowWindow: () -> Unit = {},
    onExit: () -> Unit = {},
    mcpHost: McpHost? = null,
    deleteUi: McpDeleteUiController? = null,
    timetableConfirmUi: McpTimetableStartNewUiController? = null,
    onMcpAccessRevoked: () -> Unit = {},
    onMcpAccessRestored: () -> Unit = {},
    onMcpIdempotencyReset: () -> Unit = {},
    aiRuntime: AiRuntime? = null,
    onAiReadOnly: () -> Unit = {},
    onAiReadWrite: () -> Unit = {}
) {
    // 默认索引统一由 Store 提供（5）；SM_BASE 仅作截图/调试覆盖，不参与同步刷新。
    val baseOverride = remember { System.getenv("SM_BASE")?.toIntOrNull() }
    var baseIndex by remember { mutableIntStateOf(baseOverride ?: store.appearanceBaseColor()) }
    val base = Palette.color(baseIndex)
    // SM_LIGHT 仅作调试覆盖且最高优先；正常路径用可观察的已保存偏好，设置 chip 即时更新。
    val lightOverride = remember { System.getenv("SM_LIGHT")?.let { it == "1" } }
    var savedLightTheme by remember { mutableStateOf(store.getMeta("theme_light") == "1") }
    val lightTheme = effectiveLightTheme(lightOverride, savedLightTheme)
    applyLightTheme(lightTheme)
    LaunchedEffect(lightTheme) {
        val c = Ink.bg
        window.background = java.awt.Color(
            (c.red * 255).toInt(), (c.green * 255).toInt(), (c.blue * 255).toInt()
        )
    }
    // 下载/上传手机资源后要能刷新本地白噪音列表；计数变化时重新扫描目录。
    var noiseRefresh by remember { mutableIntStateOf(0) }
    val noiseScenes = remember(noiseRefresh) { loadNoiseScenes(File(dataDir, "whitenoise")) }
    val scheme = (if (lightTheme) LightScheme else DarkScheme).copy(
        primary = base,
        primaryContainer = primaryContainerFor(base, lightTheme),
        onPrimaryContainer = if (lightTheme) LightScheme.onPrimaryContainer else DarkScheme.onPrimaryContainer,
        inversePrimary = base,
        surfaceTint = base
    )

    MaterialTheme(colorScheme = scheme, typography = AppTypography) {
        var tick by remember { mutableIntStateOf(0) }
        // 同步入站/本地改动后 refresh() 会 tick++：主题色必须跟着重新读取，
        // 否则 baseIndex 只在启动时初始化一次，远端应用的值不会反映到 UI。
        LaunchedEffect(tick) {
            if (baseOverride == null) baseIndex = store.appearanceBaseColor()
            // 同步入站/外部写入后重新读取；SM_LIGHT 覆盖期间不改变生效主题。
            if (lightOverride == null) {
                savedLightTheme = store.getMeta("theme_light") == "1"
            }
        }
        var tasks by remember { mutableStateOf(store.tasks()) }
        // 重复/逾期体系：App 级 today（跨天刷新）+ 全量 occurrence（随 refresh 重读）+ 弹窗状态。
        var today by remember { mutableStateOf(LocalDate.now()) }
        var occurrences by remember { mutableStateOf(store.allOccurrences()) }
        var backlogPrompt by remember { mutableStateOf<BacklogPrompt?>(null) }
        var deletePrompt by remember { mutableStateOf<TaskDeletePrompt?>(null) }
        val occInfoMap = remember(occurrences, today) { TaskRepeatUi.occurrenceInfoMap(occurrences, today) }
        var page by remember {
            mutableStateOf(
                when (System.getenv("SM_PAGE")) {
                    "quadrant" -> Page.QUADRANT
                    "pomodoro" -> Page.POMODORO
                    "view" -> Page.VIEW
                    "timetable" -> Page.TIMETABLE
                    "memo" -> Page.MEMO
                    "ai" -> Page.AI
                    else -> Page.AGENDA
                }
            )
        }
        // AI 页的运行时与 UI 状态都挂在 App 级：切页/收起不丢会话与流式状态。
        val readOnlyCallback by androidx.compose.runtime.rememberUpdatedState(onAiReadOnly)
        val readWriteCallback by androidx.compose.runtime.rememberUpdatedState(onAiReadWrite)
        val aiController = remember(aiRuntime) {
            aiRuntime?.let {
                AiRuntimeController(
                    it,
                    onReadOnly = { readOnlyCallback() },
                    onReadWrite = { readWriteCallback() }
                )
            }
        }
        // 从资源管理器拖图片：DropTarget 挂窗口，只有 AI 页接收；高亮状态在 controller 里。
        val pageState = androidx.compose.runtime.rememberUpdatedState(page)
        DisposableEffect(window, aiController) {
            val drop = AiFileDropTarget(
                isActive = { pageState.value == Page.AI && aiController != null },
                onHover = { active -> aiController?.setDragHover(active) },
                onFiles = { files -> aiController?.attachDroppedFiles(files) }
            )
            drop.install(window)
            onDispose { drop.uninstall() }
        }
        LaunchedEffect(page) {
            if (page != Page.AI) aiController?.setDragHover(false)
        }
        // QA：SM_AI_DRAG_HOVER=1 显示投放遮罩；SM_AI_DROP_FILES=a.png;b.jpg 预置附件，
        // 用于无人值守截图（真实拖拽仍走同一个 attachDroppedFiles）。
        LaunchedEffect(aiController) {
            val controller = aiController ?: return@LaunchedEffect
            if (System.getenv("SM_AI_DRAG_HOVER") == "1") controller.setDragHover(true)
            System.getenv("SM_AI_DROP_FILES")
                ?.split(';')
                ?.map { it.trim() }
                ?.filter { it.isNotEmpty() }
                ?.map { File(it) }
                ?.takeIf { it.isNotEmpty() }
                ?.let { controller.attachDroppedFiles(it) }
            System.getenv("SM_AI_OPEN_SESSION")?.let { wanted ->
                val id = if (wanted == "latest") controller.sessions.firstOrNull()?.id else wanted
                if (id != null) controller.openSession(id)
            }
        }
        var scope by remember { mutableStateOf<Scope>(Scope.MyDay) }
        var query by remember { mutableStateOf("") }
        var right by remember { mutableStateOf<RightPanel>(RightPanel.Stats) }
        // 任务编辑器（右栏 / 四象限大看板共用）是否有未保存改动：所有替换右栏/切页/退出入口共用。
        var taskEditorDirty by remember { mutableStateOf(false) }
        // 统一未保存守卫：同一时间只挂起一个离开动作，避免多个确认框叠加。
        val leaveCoordinator = remember { UnsavedLeaveCoordinator() }
        // 课表页内部面板的守卫（面板自己拥有确认框）。
        val timetableLeaveGuard = remember { TimetableLeaveGuard() }
        // Dock 切页若被备忘守卫挂起：页面真正切走后才执行 Dock 的收尾。
        // 带放弃代际，过期的“继续编辑/保存失败”回调不会清掉紧接建立的新请求。
        var memoPendingProceed by remember { mutableStateOf<GuardedProceed?>(null) }
        // 退出：待办标志；确认/取消后清空，避免重复递归弹窗。
        var exitPending by remember { mutableStateOf(false) }
        var trashCount by remember { mutableStateOf(0) }
        // 统一的日程选中集合：日程页（Ctrl/Shift 点选或选择模式）与四象限页共用
        var taskSelIds by remember { mutableStateOf<Set<String>>(emptySet()) }
        var selAnchor by remember { mutableStateOf<String?>(null) }
        var agendaSelectMode by remember { mutableStateOf(false) }
        var pomoResetConfirm by remember { mutableStateOf(false) }
        var contextMenu by remember { mutableStateOf<ContextMenuTarget?>(null) }
        // 右键动作可能让锚点卡片消失/移走（看板完成、移出清单、MyDay 改期、删除）：焦点改投中栏容器，
        // 容器始终在中栏存在且可 focusable，避免请求到已 detach 的旧节点后无焦点。
        val centerFocusFallback = remember { FocusRequester() }
        var windowMenuOpen by remember { mutableStateOf(false) }
        var focusReturnSignal by remember { mutableIntStateOf(0) }
        val altSpaceGate = remember { AltSpaceMenuGate() }
        val railPressState = remember { RailPressCollapseState() }
        val focusManager = LocalFocusManager.current
        // 拖动状态：拖的是什么、指针在哪、落在哪个象限
        var dragPayload by remember { mutableStateOf<DragPayload?>(null) }
        var dragPosition by remember { mutableStateOf(Offset.Zero) }
        var dragHover by remember { mutableIntStateOf(-1) }
        // 拖动前快照：只在真正起拖时建立；取消才恢复，成功归类直接丢弃。
        var dragRestore by remember { mutableStateOf(DragSelectionRestoreState()) }
        val cellBounds = remember { mutableStateMapOf<Int, Rect>() }
        var listEditorOpen by remember { mutableStateOf(false) }
        var settingsOpen by remember { mutableStateOf(System.getenv("SM_SETTINGS") == "1") }
        var reminderSettingsOpen by remember {
            mutableStateOf(System.getenv("SM_REMINDERS_OPEN") == "1")
        }
        var syncOpen by remember { mutableStateOf(System.getenv("SM_SYNC_OPEN") == "1") }
        // QA 截图入口：
        // SM_PHONE_RESOURCES_OPEN=1 打开手机白噪音；SM_PHONE_NEW_SCENE_OPEN=1 打开电脑库新建场景；
        // SM_WHITENOISE_LIBRARY_OPEN=1 打开电脑白噪音库；SM_WHITENOISE_SEND=<场景名> 直接打开发送弹窗。
        var phoneResourcesOpen by remember {
            mutableStateOf(System.getenv("SM_PHONE_RESOURCES_OPEN") == "1")
        }
        var phoneResourcesBusy by remember { mutableStateOf(false) }
        val newSceneOnStart = System.getenv("SM_PHONE_NEW_SCENE_OPEN") == "1"
        var libraryInitialNewScene by remember {
            mutableStateOf(newSceneOnStart)
        }
        var libraryOpen by remember {
            mutableStateOf(
                newSceneOnStart || System.getenv("SM_WHITENOISE_LIBRARY_OPEN") == "1"
            )
        }
        var libraryBusy by remember { mutableStateOf(false) }
        var sendScenes by remember {
            mutableStateOf(
                System.getenv("SM_WHITENOISE_SEND")
                    ?.takeIf { it.isNotBlank() }
                    ?.let { listOf(it) }
            )
        }
        var sendBusy by remember { mutableStateOf(false) }
        // QA 截图入口：SM_MCP_OPEN=1 时直接打开 MCP 设置弹窗。
        var mcpOpen by remember { mutableStateOf(System.getenv("SM_MCP_OPEN") == "1") }
        var toast by remember { mutableStateOf<String?>(null) }
        // 最小失焦/隐藏清理：只收瞬态层与拖动，不提交、不删除、不清输入文本、不关有脏内容的页面面板。
        fun dismissTransientForHide() {
            val policy = windowBlurPolicy()
            if (policy.dismissPopups) {
                runCatching { OverlayStack.dismissPopups(restoreFocus = false) }
            }
            if (policy.closePagePanels) {
                runCatching { OverlayStack.dismissPageLayersForBlur(restoreFocus = false) }
            }
            if (policy.hideRail) RailFocus.visible = false
            if (policy.resetDrag) {
                dragPayload = null
                dragPosition = Offset.Zero
                dragHover = -1
                val restore = dragRestore.consume()
                restore.ids?.let { taskSelIds = it }
                restore.mode?.let { agendaSelectMode = it }
                dragRestore = restore.state
            }
            // 应用外松开 Alt+Space 的 Space 后，不要让门闩吞掉回来后的第一次 Space。
            altSpaceGate.disarm()
            // 只清显式计数；若真实按钮仍有焦点，rootHasFocus 仍为 true，不会误禁 Space/Enter。
            InteractiveFocus.resetCount()
            ModifierKeys.ctrl = false
            ModifierKeys.shift = false
        }
        DisposableEffect(Unit) {
            WindowHideHooks.onBeforeHide = { dismissTransientForHide() }
            onDispose {
                if (WindowHideHooks.onBeforeHide != null) WindowHideHooks.onBeforeHide = null
            }
        }
        OverlayLayerEffect(
            key = "context-menu",
            kind = OverlayKind.Popup,
            active = contextMenu != null,
            label = "TaskContextMenu"
        ) { restoreFocus ->
            val anchor = contextMenu?.anchor
            contextMenu = null
            if (restoreFocus) anchor.requestFocusSafely()
        }
        OverlayLayerEffect(
            key = "window-menu",
            kind = OverlayKind.Popup,
            active = windowMenuOpen,
            label = "WindowSystemMenu"
        ) { restoreFocus ->
            windowMenuOpen = false
            // 失焦关闭时不能抢/清焦点；只有用户主动 Esc/点外区才清。
            if (restoreFocus) focusManager.clearFocus()
        }
        val chrome = remember(window) {
            WindowChromeController(window).apply { persistentStore = store }
        }
        androidx.compose.runtime.LaunchedEffect(Unit) { chrome.restoreState() }
        DisposableEffect(window) {
            val listener = object : java.awt.event.ComponentAdapter() {
                override fun componentMoved(e: java.awt.event.ComponentEvent?) { chrome.saveState() }
                override fun componentResized(e: java.awt.event.ComponentEvent?) { chrome.saveState() }
            }
            window.addComponentListener(listener)
            onDispose { window.removeComponentListener(listener) }
        }
        // 备忘页：dock 的 ＋ 触发"新建习惯"（用递增计数通知页面）
    var newHabitSignal by remember { mutableIntStateOf(0) }
    var newCourseSignal by remember { mutableIntStateOf(0) }
    var newTaskSignal by remember { mutableIntStateOf(0) }
    var openCourseId by remember { mutableStateOf<String?>(null) }

        // 截图/调试用：SM_UI=detail 直接打开第一条未完成日程，SM_UI=new 直接进新建
        LaunchedEffect(Unit) {
            when (System.getenv("SM_UI")) {
                "detail" -> tasks.firstOrNull { !isDone(it) }?.let { right = RightPanel.Detail(it.id) }
                "new" -> right = RightPanel.Editor(null)
                "settings" -> settingsOpen = true
            }
        }

        LaunchedEffect(reminderSettingsRequest) {
            if (reminderSettingsRequest > 0) reminderSettingsOpen = true
        }

        // 进四象限页只清选择，不重置用户当前清单/范围：看板显示全部未完成，
        // 当前范围只决定各象限内的优先排序（“全部日程”则无额外优先）。
        LaunchedEffect(page) {
            if (page == Page.QUADRANT) {
                taskSelIds = emptySet()
            }
        }

        // 切页/切范围/切视图入口的统一收口：旧上下文的弹出层、右键/系统菜单与左栏焦点
        // 不能残留到新页面。只清瞬时 UI，不碰编辑内容与数据。
        LaunchedEffect(page) {
            contextMenu = null
            windowMenuOpen = false
            RailFocus.visible = false
            if (page != Page.AGENDA && page != Page.QUADRANT) right = RightPanel.Stats
            OverlayStack.dismissPopups(restoreFocus = false)
        }

        // 离开备忘页后清空未保存状态（编辑内容随 MemoPage 离开组合而释放）。
        LaunchedEffect(page) {
            if (page != Page.MEMO) onMemoGuardChange(MemoGuardState())
        }

        /**
         * 统一未保存守卫：任务编辑器、课表面板、视图编辑器在离开/替换前先确认。
         * 同一个动作只会挂起一次；取消只清挂起，不执行。
         */
        fun cancelPendingLeave() {
            leaveCoordinator.cancel()
            exitPending = false
        }

        /**
         * 替换右栏面板前的守卫。任务编辑器有未保存改动时，先走它自己的
         *「放弃修改？」确认，确认/保存成功后才设置目标面板。
         */
        fun setRightPanel(target: RightPanel, proceed: () -> Unit = {}) {
            if (right == target) {
                proceed()
                return
            }
            if (right is RightPanel.Editor && taskEditorDirty) {
                if (leaveCoordinator.request(LeaveSource.TASK_EDITOR) {
                        right = target
                        proceed()
                    }
                ) {
                    val close = EditorCloseRequest.handler
                    if (close != null) close() else {
                        leaveCoordinator.cancel()
                        right = target
                        proceed()
                    }
                }
                return
            }
            right = target
            proceed()
        }

        /** 页面真正切走后的动作：备忘页需要等它自己的确认，其它页立即执行。 */
        fun commitPage(target: Page, proceed: () -> Unit) {
            if (page == Page.MEMO && target != Page.MEMO) {
                memoPendingProceed = GuardedProceed(memoLeaveRequests.aborted, proceed)
                memoLeaveRequests.pageSwitch = target
            } else {
                page = target
                proceed()
            }
        }

        /**
         * 切页入口：视图/任务/课表/备忘的未保存内容先确认，绝不因为切页被销毁。
         * [proceed] 只在新页真正获准后执行（Dock 的右栏清理等）。
         */
        fun requestPage(target: Page, proceed: () -> Unit = {}) {
            // 视图内编辑器有未保存改动：先弹统一脏确认；确认放弃/保存后继续本次切页。
            if (page == Page.VIEW && target != Page.VIEW && TimelineEditorGuard.active) {
                if (TimelineEditorGuard.dirty) {
                    if (leaveCoordinator.request(LeaveSource.VIEW_EDITOR) {
                            commitPage(target, proceed)
                        }
                    ) {
                        val close = TimelineEditorGuard.requestClose
                        if (close != null) close() else {
                            // 没有脏确认入口时宁可不切页，也不静默丢弃草稿。
                            leaveCoordinator.cancel()
                        }
                    }
                    return
                }
                // 无脏改动：关闭编辑器后继续切页（既有行为）。
                TimelineEditorGuard.requestClose?.invoke()
            }
            // 任务编辑器（右栏/四象限看板）：切页会销毁编辑器。
            if (right is RightPanel.Editor && taskEditorDirty) {
                if (leaveCoordinator.request(LeaveSource.TASK_EDITOR) {
                        right = RightPanel.Stats
                        commitPage(target, proceed)
                    }
                ) {
                    val close = EditorCloseRequest.handler
                    if (close != null) close() else {
                        // 没有脏确认入口时宁可不切页，也不静默丢弃草稿。
                        leaveCoordinator.cancel()
                    }
                }
                return
            }
            // 课表页内部面板：由面板自己的确认框守卫。
            if (page == Page.TIMETABLE && target != Page.TIMETABLE && timetableLeaveGuard.active) {
                if (timetableLeaveGuard.dirty) {
                    if (leaveCoordinator.request(LeaveSource.TIMETABLE_EDITOR) {
                            commitPage(target, proceed)
                        }
                    ) {
                        timetableLeaveGuard.requestClose?.invoke()
                    }
                } else {
                    commitPage(target, proceed)
                }
                return
            }
            commitPage(target, proceed)
        }

        /**
         * 退出前检查全部编辑器；每次只弹一个确认，确认/取消后回到这里重新检查。
         * 各守卫在确认关闭时会同步清掉自己的脏标记，所以不会重复递归弹窗。
         */
        fun continueExit() {
            if (!exitPending) return
            val kind = firstUnsavedGuard(
                UnsavedGuardState(
                    taskEditor = right is RightPanel.Editor && taskEditorDirty,
                    timetableEditor = timetableLeaveGuard.active && timetableLeaveGuard.dirty,
                    viewEditor = TimelineEditorGuard.active && TimelineEditorGuard.dirty,
                    memoEditor = memoGuard.dirty
                )
            )
            when (kind) {
                null -> {
                    exitPending = false
                    onExit()
                }
                LeaveSource.TASK_EDITOR -> {
                    onShowWindow()
                    if (leaveCoordinator.request(LeaveSource.TASK_EDITOR) {
                            // 先真正关掉编辑器状态，再继续检查下一个守卫。
                            right = RightPanel.Stats
                            continueExit()
                        }
                    ) {
                        val close = EditorCloseRequest.handler
                        if (close != null) close() else cancelPendingLeave()
                    }
                }
                LeaveSource.TIMETABLE_EDITOR -> {
                    onShowWindow()
                    if (leaveCoordinator.request(LeaveSource.TIMETABLE_EDITOR) {
                            continueExit()
                        }
                    ) {
                        val close = timetableLeaveGuard.requestClose
                        if (close != null) close() else cancelPendingLeave()
                    }
                }
                LeaveSource.VIEW_EDITOR -> {
                    onShowWindow()
                    if (leaveCoordinator.request(LeaveSource.VIEW_EDITOR) {
                            continueExit()
                        }
                    ) {
                        val close = TimelineEditorGuard.requestClose
                        if (close != null) close() else cancelPendingLeave()
                    }
                }
                LeaveSource.MEMO_EDITOR -> {
                    onShowWindow()
                    exitPending = false
                    memoLeaveRequests.exit = true
                }
            }
        }

        fun requestExit() {
            if (exitPending) return
            // 已有未保存确认框时不再叠加；用户先处理当前确认。
            if (leaveCoordinator.hasPending) return
            exitPending = true
            continueExit()
        }

        LaunchedEffect(quitSignal) {
            if (quitSignal > 0) requestExit()
        }

        // 备忘页明确取消（继续编辑）或保存失败时，清掉 Dock 挂起的收尾动作；
        // 保存进行中(keepprompting=false)不能清，保存成功后会由 onNavigate 执行一次。
        LaunchedEffect(memoLeaveRequests.aborted) {
            val pending = memoPendingProceed
            if (pending != null && pending.isAborted(memoLeaveRequests.aborted)) {
                memoPendingProceed = null
            }
        }

        SideEffect {
            timetableLeaveGuard.onClosed = { leaveCoordinator.proceed() }
            timetableLeaveGuard.onCancelled = { cancelPendingLeave() }
            TimelineEditorGuard.onClosed = { leaveCoordinator.proceed() }
            TimelineEditorGuard.onCancelled = { cancelPendingLeave() }
        }

        fun refresh() {
            val newToday = LocalDate.now()
            if (newToday != today) today = newToday
            tasks = store.tasks()
            occurrences = runCatching { store.allOccurrences() }.getOrElse { occurrences }
            trashCount = store.trashCount()
            tick++
            val detailId = (right as? RightPanel.Detail)?.taskId
            if (detailId != null && tasks.none { it.id == detailId }) right = RightPanel.Stats
            val alive = tasks.map { it.id }.toSet()
            if (taskSelIds.any { it !in alive }) taskSelIds = taskSelIds.filter { it in alive }.toSet()
            if (selAnchor != null && selAnchor !in alive) selAnchor = null
            if (backlogPrompt != null && backlogPrompt?.taskId !in alive) backlogPrompt = null
        }

        // 统计页课表负荷卡点击进入课表页：StatsSection 自带默认入口，不为一张卡扩 RightRail 参数。
        DisposableEffect(Unit) {
            TimetableOpenRequest.handler = {
                requestPage(Page.TIMETABLE) { right = RightPanel.Stats }
            }
            onDispose { TimetableOpenRequest.handler = null }
        }

        // 重复任务对账在 IO 线程做（不阻塞 UI），完成后回主线程 refresh；仅在
        // 启动 / 本地日期变化 / 窗口回到前台 / 30 秒轮询发现日期变化时触发。runCatching 兜底异常。
        val appCoroutineScope = androidx.compose.runtime.rememberCoroutineScope()
        val reconcileInFlight = remember { java.util.concurrent.atomic.AtomicBoolean(false) }
        val reconcilePending = remember { java.util.concurrent.atomic.AtomicBoolean(false) }
        fun reconcileRecurringAsync() {
            if (!reconcileInFlight.compareAndSet(false, true)) {
                reconcilePending.set(true)
                return
            }
            appCoroutineScope.launch {
                try {
                    while (true) {
                        reconcilePending.set(false)
                        withContext(Dispatchers.IO) {
                            runCatching {
                                store.reconcileRecurring(System.currentTimeMillis(), ZoneId.systemDefault(), allowAutoSkip = true)
                            }.onFailure { System.err.println("重复日程对账失败：${it.javaClass.simpleName}") }
                        }
                        refresh()
                        if (!reconcilePending.get()) break
                    }
                } finally {
                    reconcileInFlight.set(false)
                }
            }
        }

        /** 删除确认判定：所选里是否有重复任务（repeatMode != NONE）或有 occurrence 历史。 */
        fun idsHaveRepeatHistory(ids: Collection<String>): Boolean = ids.any { id ->
            val t = tasks.firstOrNull { it.id == id }
            (t != null && TaskRepeatUi.isRepeating(t)) || occInfoMap.containsKey(id)
        }

        /** 实际删除（逐条 store.deleteEntity("task", id)，Store 负责整系列 occurrence 级联与墓碑）；成功后刷新并 toast。 */
        fun performDeleteTasks(ids: List<String>, undo: Boolean = true) {
            if (ids.isEmpty()) return
            val removedDetail = (right as? RightPanel.Detail)?.taskId?.let { it in ids } ?: false
            val removedEditing = (right as? RightPanel.Editor)?.taskId in ids
            runCatching {
                if (undo) {
                    store.batchUndo("删除日程") { ids.forEach { id -> store.deleteEntity("task", id) } }
                } else {
                    ids.forEach { id -> store.deleteEntity("task", id) }
                }
            }.onFailure { toast = "删除失败：${it.message ?: "请稍后再试"}" }
            val removedNames = ids.mapNotNull { id -> tasks.firstOrNull { it.id == id }?.data?.get("title")?.toString() }
            if (removedDetail || removedEditing) right = RightPanel.Stats
            taskSelIds = taskSelIds - ids.toSet()
            selAnchor = selAnchor?.takeIf { it !in ids }
            if (removedEditing) agendaSelectMode = false
            refresh()
            val name = removedNames.lastOrNull()
            toast = when {
                undo && ids.size == 1 && name != null -> "已移入回收站「$name」（Ctrl+Z 撤销）"
                undo -> "已移入回收站 ${ids.size} 项（Ctrl+Z 撤销）"
                else -> "已删除「$name」"
            }
        }

        /** 删除入口统一处理：非重复任务保持原有批量撤销行为；含重复任务/历史时先弹模态确认。 */
        fun deleteTasks(ids: Collection<String>, undo: Boolean = true) {
            val list = ids.toList()
            if (list.isEmpty()) return
            val hasRepeat = idsHaveRepeatHistory(list)
            if (hasRepeat) {
                deletePrompt = TaskDeletePrompt(list, true)
                return
            }
            performDeleteTasks(list, undo)
            agendaSelectMode = false
        }

        LaunchedEffect(Unit) {
            // 启动对账（含自动跳过，仅当本轮确实新生成 ≤今天 的期）。
            reconcileRecurringAsync()
        }
        // 常驻日期 ticker：每 30 秒检查本地日期变化（不写库）；变化后触发日期推进类对账并刷新。
        LaunchedEffect(Unit) {
            while (true) {
                kotlinx.coroutines.delay(30_000)
                val nowDay = LocalDate.now()
                if (nowDay != today) {
                    today = nowDay
                    reconcileRecurringAsync()
                }
            }
        }
        // 窗口回到前台 / 从托盘恢复：也按日期推进口径对账并刷新（与启动、跨天同语义）。
        LaunchedEffect(activateSignal) {
            if (activateSignal > 0) {
                reconcileRecurringAsync()
            }
        }
        DisposableEffect(window) {
            val focusListener = object : java.awt.event.WindowAdapter() {
                override fun windowGainedFocus(e: java.awt.event.WindowEvent?) {
                    // 回到前台（焦点恢复）时刷新 today 与页面；若日期已变，补一次对账。
                    val nowDay = LocalDate.now()
                    if (nowDay != today) {
                        today = nowDay
                        reconcileRecurringAsync()
                    } else {
                        refresh()
                    }
                    // 不直接从 AWT 线程 requestFocus：递一个 Compose 信号，等布局稳定后再归还。
                    focusReturnSignal++
                }
            }
            window.addWindowFocusListener(focusListener)
            onDispose { window.removeWindowFocusListener(focusListener) }
        }
        LaunchedEffect(focusReturnSignal) {
            if (focusReturnSignal > 0) {
                androidx.compose.runtime.withFrameNanos { }
                FocusReturn.restoreIfNoFocus()
            }
        }

        DisposableEffect(Unit) {
            bridge.onRefresh = { refresh() }
            onDispose { bridge.onRefresh = null }
        }

        LaunchedEffect(activateSignal) {
            if (activateSignal > 0) {
                kotlinx.coroutines.delay(30)
                runCatching {
                    if (window.extendedState == java.awt.Frame.ICONIFIED) {
                        window.extendedState = java.awt.Frame.NORMAL
                    }
                    window.isVisible = true
                    window.toFront()
                    window.requestFocus()
                }
            }
        }

        LaunchedEffect(openRequest?.seq) {
            openRequest?.let { req ->
                when (req.type) {
                    ReminderType.TASK -> {
                        requestPage(Page.AGENDA) {
                            right = tasks.firstOrNull { it.id == req.refId }
                                ?.let { RightPanel.Detail(it.id) }
                                ?: RightPanel.Stats
                            taskSelIds = emptySet()
                        }
                    }
                    ReminderType.HABIT, ReminderType.MEMO -> {
                        requestPage(Page.MEMO) { right = RightPanel.Stats }
                    }
                    ReminderType.COURSE -> {
                        requestPage(Page.TIMETABLE) { right = RightPanel.Stats }
                    }
                    ReminderType.POMODORO -> {
                        requestPage(Page.POMODORO) { right = RightPanel.Stats }
                    }
                    ReminderType.DIGEST -> {
                        requestPage(Page.AGENDA) { right = RightPanel.Stats }
                    }
                }
                onOpenHandled()
            }
        }

        fun hitQuadrant(pos: Offset): Int =
            cellBounds.entries.firstOrNull { it.value.contains(pos) }?.key ?: -1

        fun assignToQuadrant(ids: Set<String>, quadrant: Int) {
            if (ids.isEmpty() || quadrant !in 0..3) return
            val important = quadrant == 0 || quadrant == 1
            val urgent = quadrant == 0 || quadrant == 2
            // 看板只显示未完成：done 不能假装归类成功，也不自动取消完成（重复任务有 DONE 历史风险）。
            val targets = quadrantAssignTargets(ids, tasks)
            if (targets.pending.isEmpty()) {
                toast = when {
                    targets.hasOnlyDone -> "已完成任务不显示在四象限，请先取消完成"
                    targets.missingIds.isNotEmpty() -> "任务已不存在"
                    else -> "没有可归类的任务"
                }
                taskSelIds = emptySet()
                selAnchor = null
                agendaSelectMode = false
                return
            }
            // 专用入口：只改 important/urgent，保留起止时间/提醒/重复等全部字段；整批一条撤销点。
            val result = runCatching {
                store.assignTasksQuadrant(targets.pending.mapTo(LinkedHashSet()) { it.id }, important, urgent)
            }.getOrNull()
            refresh()
            when {
                result == null -> toast = "归类失败，请稍后再试" + if (targets.doneCount > 0) {
                    "；${targets.doneCount} 项已完成未归入（需先取消完成）"
                } else {
                    ""
                }
                result.changed == 0 && result.failed == 0 ->
                    toast = quadrantAssignToast(0, 0, targets.doneCount)
                else -> {
                    // 成功/部分成功才收口选择态；同值无变化时保留选择，避免“无提示又被清空”。
                    taskSelIds = emptySet()
                    selAnchor = null
                    agendaSelectMode = false
                    toast = quadrantAssignToast(result.changed, result.failed, targets.doneCount)
                }
            }
        }

        fun startDrag(ids: Set<String>, label: String, pos: Offset) {
            dragRestore = dragRestore.begin(taskSelIds, agendaSelectMode)
            taskSelIds = ids
            dragPayload = DragPayload(ids, label)
            dragPosition = pos
            dragHover = hitQuadrant(pos)
        }

        fun moveDrag(pos: Offset) {
            dragPosition = pos
            dragHover = hitQuadrant(pos)
        }

        fun endDrag() {
            val target = dragHover
            val ids = dragPayload?.ids ?: emptySet()
            dragPayload = null
            dragHover = -1
            if (target >= 0) {
                assignToQuadrant(ids, target)
                dragRestore = dragRestore.discard()
            } else {
                val restore = dragRestore.consume()
                restore.ids?.let { taskSelIds = it }
                restore.mode?.let { agendaSelectMode = it }
                dragRestore = restore.state
            }
        }

        val lists = remember(tick) { store.lists() }
        // 今日「拉进我的一天」/ 持久移出集合：本地表，不进同步；由 composition 状态提供给 filterByScope。
        // key 含 today：跨零点后按新日期重读当天拉进集合。
        val myDayMarks = remember(tick, today) {
            MyDayMarks(
                promoted = store.promotions(today.toString()),
                dismissed = store.dismissed()
            )
        }
        val listColorMap = remember(lists) {
            lists.associate { it.id to Palette.color(((it.data["color"] as? Number)?.toInt() ?: 0)) }
        }
        val contributions = remember(tick) { store.pomodoroContributions() }
        val deviceLabels = remember(tick) { store.deviceLabels() }
        val deletedTaskIds = remember(tick) {
            store.tombstones().filter { it.type == Store.KIND_TASK }.mapTo(HashSet()) { it.id }
        }

        // 番茄计时器挂在 App 级：切页、最小化都不中断；到点在这里单事务结算这一轮
        val pomodoro = remember {
            PomodoroEngine(
                store = store,
                onCompleted = { work ->
                    val settled = store.recordPomodoroCompletion(
                        Store.PomodoroCompletion(
                            workUid = work.workUid,
                            startedAt = work.startedAt,
                            minutes = work.minutes,
                            taskUuid = work.taskUuid,
                            epochDay = work.epochDay,
                            minuteOfDay = work.minuteOfDay,
                            tzOffsetMinutes = work.tzOffsetMinutes,
                            origin = work.origin
                        )
                    )
                    if (settled) refresh()
                    settled
                },
                onPhaseDone = { longBreakNext -> reminderService.notifyPomodoro(longBreakNext) }
            )
        }
        pomodoroExitSave = { pomodoro.saveBeforeExit() }
        /**
         * 所有 UI 完成入口（任务卡勾选、空格、详情完成、右键完成、四象限看板、番茄页、时间轴清单）统一走这里：
         * 1. store.toggleDone(task)（默认 KEEP，只完成本次）；2. refresh() 重读 tasks/occurrences；
         * 3. 完成任务导致运行中的绑定工作轮暂停（休息轮/非绑定任务/撤销不动）；
         * 4. 若 result.overdueOthers > 0 则弹 BacklogPrompt（“暂不跳过”保留 / “全部跳过”调 skipOverdueBacklog）。
         * 不弹窗的入口（通知/托盘/提醒卡/AI/批量）不调用此 helper。
         */
        fun completeTaskFromUi(task: Merger.Entity): TaskDoneResult? {
            val wasDone = isDone(task)
            val result: TaskDoneResult? = try {
                store.toggleDone(task, backlogAction = RepeatBacklogAction.KEEP)
            } catch (err: Exception) {
                toast = "完成失败：${err.message ?: "请稍后再试"}"
                null
            }
            refresh()
            if (result != null) {
                // 重复任务完成一期后任务行可能镜像到下一期（done 仍为 false），按 occurrence 判定“本次真的完成了”。
                val completedNow = result.completedOccurrence != null || (!wasDone && result.done)
                if (completedNow && PomodoroUi.shouldPauseForCompletedTask(
                        phase = pomodoro.phase,
                        running = pomodoro.running,
                        boundTaskId = pomodoro.taskUuid,
                        completedTaskIds = setOf(task.id)
                    )
                ) {
                    pomodoro.pause()
                }
            }
            if (result != null && TaskRepeatUi.shouldPromptBacklog(result.overdueOthers)) {
                val title = result.entity.data["title"]?.toString() ?: task.data["title"]?.toString() ?: "(无标题)"
                backlogPrompt = BacklogPrompt(result.entity.id, title, result.overdueOthers)
            }
            return result
        }
        /** 通用多选批量完成 / 取消完成（D3 并集）：整批一个撤销点，重复任务只动当前活动期、不弹积压询问。 */
        fun setSelectedDoneBatch(done: Boolean) {
            val ids = taskSelIds.toList()
            if (ids.isEmpty()) return
            val completingIds = if (done) {
                ids.filter { id -> tasks.firstOrNull { it.id == id }?.let { !isDone(it) } == true }.toSet()
            } else {
                emptySet()
            }
            // 一个事务 + 一条撤销记录；返回后 refresh 一次（提醒只重排一次）。
            val result = runCatching { store.setTasksDone(ids, done) }.getOrNull()
            val failed = result?.failed ?: ids.size
            taskSelIds = emptySet()
            selAnchor = null
            agendaSelectMode = false
            refresh()
            if (done && result != null && result.changed > 0 &&
                PomodoroUi.shouldPauseForCompletedTask(
                    phase = pomodoro.phase,
                    running = pomodoro.running,
                    boundTaskId = pomodoro.taskUuid,
                    completedTaskIds = completingIds
                )
            ) {
                pomodoro.pause()
            }
            toast = if (result == null) {
                "操作失败，请稍后再试"
            } else when {
                failed > 0 && result.changed > 0 ->
                    "${if (done) "已完成" else "已取消完成"} ${result.changed} 项，失败 $failed 项（Ctrl+Z 撤销）"
                failed > 0 -> "操作失败 $failed 项"
                result.changed == 0 && done -> "所选任务均已完成"
                result.changed == 0 -> "所选任务均未完成"
                done -> "已完成 ${result.changed} 项（Ctrl+Z 撤销）"
                else -> "已取消完成 ${result.changed} 项（Ctrl+Z 撤销）"
            }
        }
        LaunchedEffect(Unit) {
            while (true) {
                kotlinx.coroutines.delay(200)
                pomodoro.tick()
            }
        }
        // 标题栏和任务栏跟着倒计时走（最小化/后台也能看到进度）。
        // 用 snapshotFlow 订阅，只在 collect 里更新标题/任务栏，根组合不会每秒重组。
        LaunchedEffect(pomodoro) {
            androidx.compose.runtime.snapshotFlow {
                Triple(pomodoro.phase, pomodoro.running, pomodoro.remainingSeconds)
            }.collect { (phase, running, remainingSeconds) ->
                window.title = if (phase == PomoPhase.IDLE) {
                    "Quipo"
                } else {
                    val prefix = if (running) "" else "⏸ "
                    "$prefix${formatSeconds(remainingSeconds)} · ${PomodoroUi.phaseText(phase, running)} — Quipo"
                }
                runCatching {
                    if (java.awt.Taskbar.isTaskbarSupported()) {
                        val taskbar = java.awt.Taskbar.getTaskbar()
                        if (taskbar.isSupported(java.awt.Taskbar.Feature.PROGRESS_STATE_WINDOW)) {
                            if (phase == PomoPhase.IDLE) {
                                taskbar.setWindowProgressState(window, java.awt.Taskbar.State.OFF)
                            } else {
                                taskbar.setWindowProgressState(
                                    window,
                                    if (running) java.awt.Taskbar.State.NORMAL
                                    else java.awt.Taskbar.State.PAUSED
                                )
                                val total = pomodoro.totalSeconds.coerceAtLeast(1)
                                val remaining = ((1f - remainingSeconds.toFloat() / total) * 100)
                                    .toInt().coerceIn(0, 100)
                                taskbar.setWindowProgressValue(window, remaining)
                            }
                        }
                    }
                }
            }
        }

        val habits = remember(tick) { store.habits() }
        val memos = remember(tick) { store.memos() }
        val habitLogs = remember(tick) { store.habitLogs() }
        val courses = remember(tick) { store.courses() }
        val timetableEntity = remember(tick) { store.timetableEntity() }
        val timetableSettings = remember(timetableEntity) { parseSettings(timetableEntity) }
        val timetableLoad = remember(courses, timetableSettings, today) {
            app.quipo.core.computeTimetableLoad(
                timetableSettings,
                courses.map { it.toCourseLike() },
                today
            )
        }
        // remember key 必须含 App 的 today：跨零点 today 变化后要重算“今日课程”（不能用子组合里的 LocalDate.now()）。
        val todayCourses = remember(courses, timetableSettings, today) {
            val week = timetableSettings.weekOf(today)
            app.quipo.core.occurrencesInWeek(
                timetableSettings,
                courses.map { it.toCourseLike() },
                week
            )[today.dayOfWeek.value].orEmpty()
        }
        // 课程右栏只读详情：只在右侧确实打开 CourseDetail 时解析；课程消失时为 null，回退统计。
        val courseDetail = remember(right, courses, timetableSettings, today) {
            (right as? RightPanel.CourseDetail)?.let { panel ->
                courses.firstOrNull { it.id == panel.courseId }?.let { entity ->
                    courseDetailUi(entity.toCourseLike(), timetableSettings, today)
                }
            }
        }
        // 课程被删除/同步消失：右栏安全回退统计，不留下不可见的 PagePanel 吃 Esc。
        LaunchedEffect(right, courses) {
            val panel = right as? RightPanel.CourseDetail ?: return@LaunchedEffect
            if (courses.none { it.id == panel.courseId }) right = RightPanel.Stats
        }
        val scoped = remember(tasks, scope, query, myDayMarks, today) {
            filterByScope(tasks, scope, myDayMarks, today).filter { matchesQuery(it, query) }
        }
        val detailTask = (right as? RightPanel.Detail)?.let { r -> tasks.firstOrNull { it.id == r.taskId } }
        val editingTask = (right as? RightPanel.Editor)?.let { r ->
            r.taskId?.let { id -> tasks.firstOrNull { it.id == id } }
        }
        val subtasks = remember(detailTask?.id, tick) {
            detailTask?.let { store.subtasksOf(it.id) } ?: emptyList()
        }

        // 四象限页固定 0.382 : 0.618（右栏是大看板）；其它页随详情/编辑器展开而互换
        val boardPage = page == Page.QUADRANT
        val expanded = boardPage || right !is RightPanel.Stats
        // 换页面时直接落到目标比例（不要从上一页的比例动画过来）；
        // 只有同一页里详情/编辑器展开收起才用动画。
        val (midWeight, rightWeight) = if (boardPage) {
            0.382f to 0.618f
        } else {
            val mid by animateFloatAsState(
                targetValue = if (expanded) 0.382f else 0.618f,
                animationSpec = tween(300, easing = FastOutSlowInEasing),
                label = "mid"
            )
            val rightW by animateFloatAsState(
                targetValue = if (expanded) 0.618f else 0.382f,
                animationSpec = tween(300, easing = FastOutSlowInEasing),
                label = "right"
            )
            mid to rightW
        }
        // 看板数据源与中栏列表分开：看板取全部未完成（全局），当前范围成员只在各象限内优先排序。
        val priorityIds = remember(tasks, scope, myDayMarks, today) {
            quadrantPriorityIds(tasks, scope, myDayMarks, today)
        }
        val boardTasks = remember(tasks, priorityIds) {
            quadrantBoardTasks(tasks, priorityIds)
        }

        val pageTitle = when (page) {
            Page.AGENDA -> scopeTitle(scope, lists)
            Page.VIEW -> "视图"
            Page.QUADRANT -> "四象限"
            Page.POMODORO -> "专注"
            Page.TIMETABLE -> "课表"
            Page.MEMO -> "备忘"
            Page.AI -> "AI 助手"
        }
        val pageSubtitle = when (page) {
            Page.AGENDA -> scopeSubtitle(scope, scoped, today)
            Page.VIEW -> "时间轴"
            Page.QUADRANT -> {
                if (taskSelIds.isNotEmpty()) "已选 ${taskSelIds.size} 项 · 拖到格子或点格子归类"
                else "${scopeTitle(scope, lists)} · 未完成 ${boardTasks.size} 项"
            }
            Page.POMODORO -> "25 分钟一个回合"
            Page.TIMETABLE -> "课程、周次与课表设置"
            Page.MEMO -> "习惯与随手记"
            Page.AI -> "DeepSeek Flash · 内置助手"
        }
        val showActions = page == Page.AGENDA || page == Page.QUADRANT
        val selectionActive = SelectionUiState(taskSelIds, selAnchor, agendaSelectMode).active
        // 四象限页“全选”针对看板可见的全部未完成，而不是中栏当前范围。
        val selectAllScoped: () -> Unit = {
            taskSelIds = if (boardPage) boardTasks.map { it.id }.toSet() else scoped.map { it.id }.toSet()
        }
        val clearTaskSelection: () -> Unit = {
            val next = SelectionUiState(taskSelIds, selAnchor, agendaSelectMode).cleared()
            taskSelIds = next.ids
            selAnchor = next.anchor
            agendaSelectMode = next.mode
        }
        val endSelectionMode: () -> Unit = {
            agendaSelectMode = false
            taskSelIds = emptySet()
            selAnchor = null
        }
        // 普通点击=详情；显式选择态/Ctrl/Shift=切换选择。中栏与看板共用这一条规则。
        val onTaskCardClick: (String, Boolean) -> Unit = { id, additive ->
            when {
                boardPage -> when (quadrantClickAction(selectionActive, additive)) {
                    QuadrantClickAction.OPEN_DETAIL -> setRightPanel(RightPanel.Detail(id))
                    QuadrantClickAction.TOGGLE_SELECTION -> {
                        agendaSelectMode = true
                        taskSelIds = nextSelection(
                            current = taskSelIds,
                            id = id,
                            additive = true,
                            multiActive = true
                        )
                        selAnchor = if (taskSelIds.isEmpty()) null else id
                    }
                }
                agendaSelectMode || additive || taskSelIds.isNotEmpty() -> {
                    taskSelIds = nextSelection(taskSelIds, id, additive, multiActive = true)
                    selAnchor = id
                    if (taskSelIds.isEmpty()) selAnchor = null
                }
                else -> setRightPanel(RightPanel.Detail(id))
            }
        }
        OverlayLayerEffect(
            key = "right-panel",
            kind = OverlayKind.PagePanel,
            active = (page == Page.AGENDA || page == Page.QUADRANT) && right !is RightPanel.Stats,
            label = "RightRail",
            // 编辑器始终保留；只读详情正在输入子任务/备注时也保留，其余只读可关。
            blurPolicy = rightPanelBlurPolicy(
                isEditor = right is RightPanel.Editor,
                isDetail = right is RightPanel.Detail,
                textInputActive = TextInputFocus.active
            )
        ) {
            // 编辑器有未保存改动时，Esc 先走它的「放弃修改？」确认，不直接关右栏。
            if (right is RightPanel.Editor) {
                val close = EditorCloseRequest.handler
                if (close != null) close() else right = RightPanel.Stats
            } else {
                right = RightPanel.Stats
            }
        }
        OverlayLayerEffect(
            key = "task-selection",
            kind = OverlayKind.Selection,
            active = selectionActive,
            label = "TaskSelection",
            blurPolicy = BlurPolicy.DISMISS
        ) { endSelectionMode() }
        val moveSelectedToList: (String?, String) -> Unit = { listUuid, label ->
            val ids = taskSelIds.toList()
            if (ids.isNotEmpty()) {
                store.batchUndo("移入清单") {
                    store.moveTasksToList(ids, listUuid, label)
                }
                toast = "已移入「$label」（Ctrl+Z 撤销）"
            }
            endSelectionMode()
            refresh()
        }
        val deleteSelectedTasks: () -> Unit = {
            val ids = taskSelIds.toList()
            if (ids.isNotEmpty()) {
                // 批量删除统一先弹模态（重复系列在弹窗内给出整系列/历史说明），确认后才删除。
                deletePrompt = TaskDeletePrompt(ids, idsHaveRepeatHistory(ids))
            }
        }

        // 应用级快捷键（页面作用域）：
        // Ctrl+N 新建 / Ctrl+Z 撤销 / Esc 关右栏·对话框 / Delete 删除 / F2 重命名 /
        // Enter 详情 / Space 完成（番茄页仍是开始·暂停）/ 番茄页 R 重置、S 跳过。
        // 正在编辑文本时，Delete/Enter/F2/Space/Ctrl+Z 都给输入框让路。
        val keyHandler = androidx.compose.runtime.rememberUpdatedState<
            (java.awt.event.KeyEvent) -> Boolean
        > { event ->
            val fm = java.awt.KeyboardFocusManager.getCurrentKeyboardFocusManager()
            val mainActive = fm.activeWindow === window
            val sourceIsMain = keyEventSourceIsMainWindow(event, window)
            // 子窗口（JFileChooser、托盘菜单、提醒卡等）拥有键盘作用域时，
            // 主窗口的全局快捷键一律不处理；它们自己的 Esc/Enter/Tab 不受影响。
            if (!shouldHandleGlobalKey(mainActive, sourceIsMain)) {
                return@rememberUpdatedState false
            }
            // Alt+Space 打开菜单后吞掉同一手势的 Space 重复 key-down / key-up。
            if (altSpaceGate.consume(event.keyCode, event.id)) {
                return@rememberUpdatedState true
            }
            if (event.id == java.awt.event.KeyEvent.KEY_PRESSED ||
                event.id == java.awt.event.KeyEvent.KEY_RELEASED
            ) {
                val down = event.id == java.awt.event.KeyEvent.KEY_PRESSED
                when (event.keyCode) {
                    java.awt.event.KeyEvent.VK_CONTROL -> ModifierKeys.ctrl = down
                    java.awt.event.KeyEvent.VK_SHIFT -> ModifierKeys.shift = down
                }
            }
            if (event.id != java.awt.event.KeyEvent.KEY_PRESSED) return@rememberUpdatedState false
            val key = event.keyCode
            val composeOwnsSingleKey = shouldYieldSingleKeyToCompose(
                interactiveFocus = InteractiveFocus.active,
                textInputFocus = TextInputFocus.active
            )
            // 统一层栈优先：Esc 每次只关最上层。弹层/模态打开时，其余按键交给
            // Compose 当前焦点控件（Enter/Space 不穿透到页面快捷操作）。
            val overlayTop = OverlayStack.topKind()
            if (mainActive && key == java.awt.event.KeyEvent.VK_ESCAPE && SearchFocus.active &&
                (overlayTop == null || overlayTop == OverlayKind.Selection)
            ) {
                // 搜索框自己处理：有字先清空，无字再失焦；不借机关右栏。
                if (query.isNotEmpty()) {
                    query = ""
                    return@rememberUpdatedState true
                }
                return@rememberUpdatedState false
            }
            if (mainActive && key == java.awt.event.KeyEvent.VK_ESCAPE &&
                overlayTop == OverlayKind.PagePanel && TextInputFocus.active &&
                right is RightPanel.Detail
            ) {
                // 详情子树内的输入框自己处理第一次 Esc（清焦点、保文字）；
                // 焦点在详情外时不要清掉别的输入框。
                return@rememberUpdatedState false
            }
            if (mainActive && key == java.awt.event.KeyEvent.VK_ESCAPE && OverlayStack.dismissTop()) {
                return@rememberUpdatedState true
            }
            if ((overlayTop == OverlayKind.Modal || overlayTop == OverlayKind.Popup) &&
                !(event.isAltDown && key == java.awt.event.KeyEvent.VK_F4)
            ) {
                return@rememberUpdatedState false
            }
            // 重复/逾期模态弹窗或编辑器关闭重复确认生效期间：全局快捷键让路（弹窗自己处理 Esc/点击取消）。
            if (backlogPrompt != null || deletePrompt != null) return@rememberUpdatedState false
            // 批量删除确认期间把快捷键让给弹窗（Esc = 拒绝，Enter 只作用于默认焦点「取消」）。
            if (deleteUi?.pending?.value != null) return@rememberUpdatedState false
            if (timetableConfirmUi?.pending?.value != null) return@rememberUpdatedState false
            // 备忘未保存提示也是模态的：Esc/Enter 交给弹窗，其它全局快捷键不生效。
            if (memoGuard.prompting) return@rememberUpdatedState false
            val ctrl = event.isControlDown
            when {
                event.isAltDown && key == java.awt.event.KeyEvent.VK_F4 -> {
                    chrome.close(); true
                }
                event.isAltDown && key == java.awt.event.KeyEvent.VK_SPACE -> {
                    windowMenuOpen = true
                    altSpaceGate.arm()
                    true
                }
                event.isMetaDown && key == java.awt.event.KeyEvent.VK_LEFT -> {
                    chrome.snapLeft(); true
                }
                event.isMetaDown && key == java.awt.event.KeyEvent.VK_RIGHT -> {
                    chrome.snapRight(); true
                }
                event.isMetaDown && key == java.awt.event.KeyEvent.VK_UP -> {
                    chrome.maximizeCurrentScreen(); true
                }
                event.isMetaDown && key == java.awt.event.KeyEvent.VK_DOWN -> {
                    if (chrome.maximized) chrome.restore() else chrome.minimize()
                    true
                }
                ctrl && key == java.awt.event.KeyEvent.VK_Z -> {
                    if (TextInputFocus.active) {
                        false
                    } else {
                        val label = store.undoLabel()
                        if (!store.undo()) {
                            toast = "没有可撤销的操作"
                            return@rememberUpdatedState true
                        }
                        refresh()
                        toast = label?.let { "已撤销：$it" } ?: "已撤销"
                        true
                    }
                }
                ctrl && key == java.awt.event.KeyEvent.VK_N -> {
                    if (TextInputFocus.active) return@rememberUpdatedState false
                    when (page) {
                        Page.MEMO -> newHabitSignal++
                        Page.TIMETABLE -> newCourseSignal++
                        Page.VIEW -> newTaskSignal++
                        Page.POMODORO -> {}
                        Page.AI -> {}
                        else -> {
                            setRightPanel(RightPanel.Editor(null))
                            taskSelIds = emptySet()
                            selAnchor = null
                            agendaSelectMode = false
                        }
                    }
                    true
                }
                key == java.awt.event.KeyEvent.VK_ESCAPE -> {
                    if (!mainActive) return@rememberUpdatedState false
                    // 层栈已在上面处理；这里保留未登记旧弹层的兼容分支。
                    when {
                        contextMenu != null -> {
                            contextMenu = null
                            true
                        }
                        windowMenuOpen -> {
                            windowMenuOpen = false
                            true
                        }
                        sendScenes != null -> {
                            // 发送中按 Esc 不关闭（不支持中途取消）；关闭发送后回到电脑库。
                            if (!sendBusy) {
                                sendScenes = null
                                libraryOpen = true
                            }
                            true
                        }
                        libraryOpen -> {
                            if (!libraryBusy) {
                                libraryOpen = false
                                libraryInitialNewScene = false
                            }
                            true
                        }
                        phoneResourcesOpen -> {
                            // 传输中按 Esc 不关闭（v1 不支持中途取消）；弹窗自己的关闭按钮也会被拦下。
                            if (!phoneResourcesBusy) phoneResourcesOpen = false
                            true
                        }
                        syncOpen -> {
                            syncOpen = false
                            true
                        }
                        mcpOpen -> {
                            mcpOpen = false
                            true
                        }
                        settingsOpen -> {
                            settingsOpen = false
                            true
                        }
                        listEditorOpen -> {
                            listEditorOpen = false
                            true
                        }
                        // 课表侧栏（课程编辑 / 课表设置）：Esc 关闭最上层，脏数据由面板自己确认。
                        page == Page.TIMETABLE && shouldUseTimetableEscFallback(
                            handlerPresent = TimetablePanelCloseRequest.handler != null,
                            overlayTop = OverlayStack.topKind()
                        ) -> {
                            // 用户主动 Esc：作废挂起的切页/退出，再走面板自己的脏确认。
                            timetableLeaveGuard.onCancelled?.invoke()
                            TimetablePanelCloseRequest.handler?.invoke()
                            true
                        }
                        // 编辑器有未保存改动时由它自己弹「放弃修改？」，不在这里直接关。
                        right is RightPanel.Editor -> {
                            val close = EditorCloseRequest.handler
                            if (close != null) close() else right = RightPanel.Stats
                            true
                        }
                        right is RightPanel.Detail || right is RightPanel.CourseDetail -> {
                            right = RightPanel.Stats
                            true
                        }
                        agendaSelectMode || taskSelIds.isNotEmpty() -> {
                            agendaSelectMode = false
                            taskSelIds = emptySet()
                            selAnchor = null
                            true
                        }
                        else -> false
                    }
                }
                page == Page.POMODORO && !ctrl && key == java.awt.event.KeyEvent.VK_SPACE -> {
                    if (composeOwnsSingleKey) return@rememberUpdatedState false
                    pomodoro.toggle(); true
                }
                page == Page.POMODORO && !ctrl && key == java.awt.event.KeyEvent.VK_R -> {
                    when {
                        !PomodoroUi.resetNeedsConfirm(pomodoro.phase) -> pomodoro.reset()
                        pomodoro.canDiscard -> pomoResetConfirm = true
                        else -> toast = "上一轮尚未结算，暂不能重置"
                    }
                    true
                }
                page == Page.POMODORO && !ctrl && key == java.awt.event.KeyEvent.VK_S -> {
                    if (pomodoro.canSkip) pomodoro.skip()
                    true
                }
                key == java.awt.event.KeyEvent.VK_DELETE -> {
                    // 任务快捷键只在日程页生效，避免在 AI 页/备忘页等误删之前选中的任务。
                    if (page != Page.AGENDA || TextInputFocus.active || right is RightPanel.Editor) {
                        return@rememberUpdatedState false
                    }
                    val ids = when {
                        taskSelIds.isNotEmpty() -> taskSelIds
                        right is RightPanel.Detail -> setOfNotNull(detailTask?.id)
                        else -> emptySet()
                    }
                    if (ids.isEmpty()) {
                        false
                    } else {
                        // Delete 键与批量/右键同一确认路径：含重复任务/历史先弹模态确认，否则立即删除。
                        deleteTasks(ids)
                        if (deletePrompt == null) {
                            taskSelIds = emptySet()
                            selAnchor = null
                            agendaSelectMode = false
                        }
                        true
                    }
                }
                key == java.awt.event.KeyEvent.VK_F2 -> {
                    if (page != Page.AGENDA || TextInputFocus.active) return@rememberUpdatedState false
                    val id = taskSelIds.singleOrNull() ?: (right as? RightPanel.Detail)?.taskId
                    val task = tasks.firstOrNull { it.id == id }
                    if (task == null) {
                        false
                    } else {
                        setRightPanel(RightPanel.Editor(task.id))
                        true
                    }
                }
                key == java.awt.event.KeyEvent.VK_ENTER && !ctrl -> {
                    if (page != Page.AGENDA || composeOwnsSingleKey) {
                        return@rememberUpdatedState false
                    }
                    val id = taskSelIds.singleOrNull()
                    if (id == null) {
                        false
                    } else {
                        setRightPanel(RightPanel.Detail(id))
                        true
                    }
                }
                key == java.awt.event.KeyEvent.VK_SPACE && !ctrl -> {
                    if (page != Page.AGENDA || composeOwnsSingleKey) {
                        return@rememberUpdatedState false
                    }
                    val id = taskSelIds.singleOrNull() ?: (right as? RightPanel.Detail)?.taskId
                    val task = tasks.firstOrNull { it.id == id }
                    if (task == null) {
                        false
                    } else {
                        completeTaskFromUi(task)
                        true
                    }
                }
                else -> false
            }
        }
        DisposableEffect(window) {
            val dispatcher = java.awt.KeyEventDispatcher { event -> keyHandler.value(event) }
            val fm = java.awt.KeyboardFocusManager.getCurrentKeyboardFocusManager()
            val focusListener = object : java.awt.event.WindowAdapter() {
                override fun windowLostFocus(e: java.awt.event.WindowEvent?) {
                    // Alt-Tab/点其它应用：只收弹出层、左栏与拖动状态；不清焦点、
                    // 不清输入文本、不关闭模态/编辑面板（避免丢未保存内容与 IME 组合串）。
                    dismissTransientForHide()
                }

                override fun windowStateChanged(e: java.awt.event.WindowEvent?) {
                    // WindowStateListener 只回调 windowStateChanged；不能重写 windowIconified。
                    // ICONIFIED 可能重复派发，dismissTransientForHide 本身幂等。
                    if (e != null && isIconifiedWindowState(e.newState)) {
                        dismissTransientForHide()
                    }
                }
            }
            fm.addKeyEventDispatcher(dispatcher)
            window.addWindowFocusListener(focusListener)
            window.addWindowStateListener(focusListener)
            onDispose {
                fm.removeKeyEventDispatcher(dispatcher)
                window.removeWindowFocusListener(focusListener)
                window.removeWindowStateListener(focusListener)
            }
        }

        androidx.compose.runtime.CompositionLocalProvider(
            LocalListColors provides listColorMap
        ) {
        Box(
            Modifier.fillMaxSize().background(Ink.bg).border(1.dp, Ink.outline)
                // 根 focusGroup 的 hasFocus 涵盖主窗口内全部子孙控件：
                // 有焦点控件时 Space/Enter 交给 Compose，不再需要逐个 clickable 挂计数。
                .onFocusChanged { InteractiveFocus.rootHasFocus = it.hasFocus }
                .focusGroup()
                // 窗口级指针：按下只记候选；松开后未切日、未拖动且无 Modal 才收起左栏
                .pointerInput(Unit) {
                    val clickSlopPx = 4.dp.toPx()
                    awaitPointerEventScope {
                        while (true) {
                            val event = awaitPointerEvent(androidx.compose.ui.input.pointer.PointerEventPass.Initial)
                            val press = event.changes.firstOrNull { it.pressed && !it.previousPressed }
                            val release = event.changes.firstOrNull { !it.pressed && it.previousPressed }
                            if (press != null && RailFocus.visible) {
                                // 不在按下瞬间收起：根 Initial 早于子控件 click。
                                // 先记候选，松开后延迟一帧再判；若期间切了日期/拖动则放弃。
                                // Modal 打开时点的是弹窗，不给底层左栏记候选。
                                val allowed = railPressCandidateAllowed(
                                    hasModal = OverlayStack.contains(OverlayKind.Modal)
                                )
                                railPressState.onPress(
                                    shouldCollapse = allowed && railPressShouldCollapse(
                                        x = press.position.x,
                                        y = press.position.y,
                                        railRightPx = RailFocus.railRightPx,
                                        splitterRightPx = RailFocus.splitterRightPx,
                                        detailLeftPx = RailFocus.detailLeftPx,
                                        contentTopPx = RailFocus.contentTopPx,
                                        contentBottomPx = RailFocus.contentBottomPx
                                    ),
                                    primaryButton = event.buttons.isPrimaryPressed,
                                    selectionGeneration = RailFocus.selectionGeneration,
                                    position = press.position
                                )
                            }
                            event.changes.firstOrNull()?.let { change ->
                                railPressState.onPointerMoved(change.position, clickSlopPx)
                            }
                            if (release != null) {
                                val token = railPressState.onRelease()
                                if (token != null) {
                                    appCoroutineScope.launch {
                                        kotlinx.coroutines.delay(16)
                                        // 延迟期间若打开了 Modal（例如点击带出确认框），也不再收底层左栏。
                                        if (!OverlayStack.contains(OverlayKind.Modal) &&
                                            railPressState.shouldCollapse(
                                                token = token,
                                                selectionGeneration = RailFocus.selectionGeneration,
                                                visible = RailFocus.visible
                                            )
                                        ) {
                                            RailFocus.visible = false
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
        ) {
            Column(Modifier.fillMaxSize()) {
                // 顶部细条：只放窗口按钮，高度就是主标题上方的留白
                Row(
                    Modifier.fillMaxWidth().height(32.dp),
                    verticalAlignment = Alignment.Top
                ) {
                    Spacer(Modifier.weight(1f).fillMaxHeight().windowDrag(chrome))
                    WindowControls(
                        chrome,
                        onSettings = { settingsOpen = true },
                        modifier = Modifier.padding(end = 4.dp)
                    )
                }
                Column(Modifier.weight(1f).fillMaxWidth()) {
                if (page == Page.AI) {
                    val controller = aiController
                    if (controller != null) {
                        AiPage(
                            controller = controller,
                            onOpenList = { listId ->
                                refresh()
                                requestPage(Page.AGENDA) {
                                    scope = Scope.ListScope(listId)
                                    right = RightPanel.Stats
                                }
                            },
                            onOpenTask = { taskId ->
                                refresh()
                                requestPage(Page.AGENDA) { right = RightPanel.Detail(taskId) }
                            },
                            modifier = Modifier.weight(1f).fillMaxWidth()
                        )
                    } else {
                        Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                            Text("AI 未初始化", style = AppType.meta, color = Ink.faint)
                        }
                    }
                } else if (page == Page.MEMO) {
                    MemoPage(
                        store = store,
                        habits = habits,
                        memos = memos,
                        logs = habitLogs,
                        newHabitSignal = newHabitSignal,
                        onChanged = { refresh() },
                        leaveRequests = memoLeaveRequests,
                        onNavigate = { target ->
                            page = target
                            val pending = memoPendingProceed
                            memoPendingProceed = null
                            pending?.action?.invoke()
                        },
                        onExit = onExit,
                        onGuardStateChange = onMemoGuardChange,
                        today = today,
                        modifier = Modifier.weight(1f).fillMaxWidth()
                    )
                } else if (page == Page.POMODORO) {
                    PomodoroPage(
                        engine = pomodoro,
                        tasks = tasks,
                        contributions = contributions,
                        deviceLabels = deviceLabels,
                        deletedTaskIds = deletedTaskIds,
                        noiseScenes = noiseScenes,
                        noiseRoot = File(dataDir, "whitenoise"),
                        onSelectTask = { pomodoro.selectTask(it) },
                        onToggleDone = {
                            // 番茄页完成入口：统一走 KEEP 完成 + 积压弹窗（不弹窗入口仅限通知/托盘/提醒卡/AI/批量）。
                            completeTaskFromUi(it)
                            toast = if (pomodoro.phase == PomoPhase.WORK && !pomodoro.running) {
                                "完成一件，已暂停本轮，休息一下"
                            } else {
                                "完成一件，休息一下"
                            }
                        },
                        onNewTask = {
                            requestPage(Page.AGENDA) { right = RightPanel.Editor(null) }
                        },
                        onResetRequest = {
                            when {
                                !PomodoroUi.resetNeedsConfirm(pomodoro.phase) -> pomodoro.reset()
                                pomodoro.canDiscard -> pomoResetConfirm = true
                                else -> toast = "上一轮尚未结算，暂不能重置"
                            }
                        },
                        onOpenPhoneResources = { phoneResourcesOpen = true },
                        onOpenWhiteNoiseLibrary = {
                            libraryInitialNewScene = false
                            libraryOpen = true
                        },
                        today = today,
                        occInfoMap = occInfoMap,
                        deviceOrigin = store.deviceId(),
                        onOpenTask = { id ->
                            if (tasks.any { it.id == id }) {
                                requestPage(Page.AGENDA) { right = RightPanel.Detail(id) }
                            }
                        },
                        modifier = Modifier.weight(1f).fillMaxWidth()
                    )
                } else if (page == Page.VIEW) {
                    TimelinePage(
                        tasks = tasks,
                        store = store,
                        lists = lists,
                        onChanged = { refresh() },
                        newTaskSignal = newTaskSignal,
                        occurrences = occurrences,
                        today = today,
                        courses = courses,
                        timetableSettings = timetableSettings,
                        onToggleDone = { completeTaskFromUi(it) },
                        onFocusTask = {
                            requestPage(Page.POMODORO) { pomodoro.selectTask(it.id) }
                        },
                        onToast = { toast = it },
                        modifier = Modifier.weight(1f).fillMaxWidth()
                    )
                } else if (page == Page.TIMETABLE) {
                    TimetablePage(
                        courses = courses,
                        settingsEntity = timetableEntity,
                        store = store,
                        onChanged = { refresh() },
                        newCourseSignal = newCourseSignal,
                        openCourseId = openCourseId,
                        today = today,
                        leaveGuard = timetableLeaveGuard,
                        modifier = Modifier.weight(1f).fillMaxWidth()
                    )
                } else {
                Row(Modifier.weight(1f).fillMaxWidth()) {
                    LeftRail(
                        scope = scope,
                        lists = lists,
                        tasks = tasks,
                        myDayMarks = myDayMarks,
                        today = today,
                        trashCount = trashCount,
                        trashSelected = right is RightPanel.Trash,
                        onTrash = {
                            setRightPanel(RightPanel.Trash) {
                                taskSelIds = emptySet()
                                selAnchor = null
                                agendaSelectMode = false
                                contextMenu = null
                                windowMenuOpen = false
                                RailFocus.visible = false
                                OverlayStack.dismissPopups(restoreFocus = false)
                            }
                        },
                        onScope = {
                            setRightPanel(RightPanel.Stats) {
                                scope = it
                                query = ""
                                taskSelIds = emptySet()
                                selAnchor = null
                                agendaSelectMode = false
                                contextMenu = null
                                windowMenuOpen = false
                                RailFocus.visible = false
                                OverlayStack.dismissPopups(restoreFocus = false)
                            }
                        },
                        onNewList = { listEditorOpen = true },
                        modifier = Modifier.weight(0.2f).fillMaxHeight()
                    )
                    CenterColumn(
                        page = page,
                        title = pageTitle,
                        subtitle = pageSubtitle,
                        chrome = chrome,
                        // 日程/四象限跟随左栏范围；番茄钟看全部
                        tasks = if (page == Page.AGENDA || page == Page.QUADRANT) scoped
                        else tasks.filter { matchesQuery(it, query) },
                        selectedIds = when {
                            boardPage -> taskSelIds
                            agendaSelectMode || taskSelIds.isNotEmpty() -> taskSelIds
                            else -> setOfNotNull(detailTask?.id)
                        },
                        onSelect = onTaskCardClick,
                        onShiftSelect = { id ->
                            val order = (if (boardPage) boardTasks else scoped).map { it.id }
                            val anchor = selAnchor ?: id
                            val a = order.indexOf(anchor)
                            val b = order.indexOf(id)
                            val range = if (a >= 0 && b >= 0) {
                                order.subList(minOf(a, b), maxOf(a, b) + 1).toSet()
                            } else setOf(id)
                            taskSelIds = taskSelIds + range
                            selAnchor = id
                        },
                        onContextMenu = { task, pos, anchor ->
                            contextMenu = ContextMenuTarget(task.id, pos, anchor)
                        },
                        onToggle = {
                            val next = SelectionUiState(taskSelIds, selAnchor, agendaSelectMode).cleared()
                            taskSelIds = next.ids
                            selAnchor = next.anchor
                            agendaSelectMode = next.mode
                            completeTaskFromUi(it)
                        },
                        onNew = { setRightPanel(RightPanel.Editor(null)) },
                        dragEnabled = boardPage,
                        onDragStart = { ids, label, pos -> startDrag(ids, label, pos) },
                        onDragMove = { pos -> moveDrag(pos) },
                        onDragEnd = { endDrag() },
                        todayCourses = if (page == Page.AGENDA && scope == Scope.MyDay) todayCourses
                        else emptyList(),
                        onOpenCourse = { id ->
                            // K19：留在日程页，右栏展开只读课程详情；不切页、不打开课表编辑器。
                            setRightPanel(RightPanel.CourseDetail(id))
                        },
                        promotedToday = myDayMarks.promoted,
                        myDayMode = scope == Scope.MyDay,
                        onTogglePromote = { task ->
                            val day = today.toString()
                            if (scope == Scope.MyDay) {
                                store.dismissFromMyDay(task.id, day)
                            } else {
                                store.togglePromotion(task.id, day)
                            }
                            refresh()
                        },
                        selectMode = selectionActive,
                        occurrences = occurrences,
                        today = today,
                        selectedHasRepeat = idsHaveRepeatHistory(taskSelIds),
                        searchQuery = query,
                        modifier = Modifier.weight(midWeight).fillMaxHeight()
                            .focusRequester(centerFocusFallback)
                            .focusable()
                    )
                    Column(Modifier.weight(rightWeight).fillMaxHeight()) {
                        // 搜索 / 选择 / 批量操作放在窗口右上（右栏顶部），不跟中栏宽度绑定
                        if (showActions) {
                            AgendaActionsBar(
                                page = page,
                                query = query,
                                onQuery = { query = it },
                                selectMode = selectionActive,
                                selectedCount = if (boardPage) taskSelIds.size else scoped.count { it.id in taskSelIds },
                                onSelectMode = { on ->
                                    agendaSelectMode = on
                                    taskSelIds = emptySet()
                                    selAnchor = null
                                },
                                onSelectAll = selectAllScoped,
                                onClearSelection = clearTaskSelection,
                                onMoveToList = moveSelectedToList,
                                onBatchDelete = deleteSelectedTasks,
                                onBatchDone = { setSelectedDoneBatch(true) },
                                onBatchUndone = { setSelectedDoneBatch(false) },
                                onMoveQuadrant = if (boardPage) {
                                    { quadrant -> assignToQuadrant(taskSelIds, quadrant) }
                                } else {
                                    null
                                },
                                moveTargets = listOf<Pair<String?, String>>(null to "收件箱") +
                                    lists.map { (it.id as String?) to (it.data["name"]?.toString() ?: "") },
                                selectedHasRepeat = idsHaveRepeatHistory(taskSelIds),
                                selectedSubtaskCount = taskSelIds.sumOf { id -> store.subtasksOf(id).size }
                            )
                        } else {
                            Spacer(Modifier.height(74.dp))
                        }
                        Box(Modifier.weight(1f).fillMaxWidth()) {
                            // B3：四象限页的 Detail 交给右栏详情真正渲染，不能再被看板分支静默忽略。
                            if (boardPage && quadrantRightPane(right) != QuadrantRightPane.DETAIL) {
                                // 四象限页：右栏是大看板；点「编辑/新建」时同一块面板切成编辑器
                                RightCard(Modifier.fillMaxSize()) {
                                    if (right is RightPanel.Trash) {
                                        // 任意主页面点左栏「回收站」都要真正渲染回收站，而不是只高亮。
                                        TrashPanel(
                                            store = store,
                                            onChanged = { refresh() },
                                            onClose = { right = RightPanel.Stats },
                                            onToast = { toast = it },
                                            // 展开期间主列表删除/撤销/同步入站都会 tick++，回收站据此即时重读。
                                            trashRevision = tick
                                        )
                                    } else {
                                    AnimatedContent(
                                        targetState = right is RightPanel.Editor,
                                        transitionSpec = {
                                            (fadeIn(tween(200)) + slideInHorizontally(tween(220)) { it / 6 }) togetherWith
                                                (fadeOut(tween(160)) + slideOutHorizontally(tween(200)) { it / 6 })
                                        },
                                        label = "boardEditor"
                                    ) { isEditor ->
                                    if (isEditor) {
                                        TaskEditorPanel(
                                            store = store,
                                            existing = editingTask,
                                            lists = lists,
                                            onClose = {
                                                val pending = leaveCoordinator.proceed()
                                                taskSelIds = emptySet()
                                                if (!pending) right = RightPanel.Stats
                                            },
                                            onSaved = { skipped ->
                                                refresh()
                                                val pending = leaveCoordinator.proceed()
                                                taskSelIds = emptySet()
                                                if (!pending) right = RightPanel.Stats
                                                if (skipped != null) toast = TaskRepeatUi.stopRepeatToast(skipped)
                                            },
                                            initialDate = if (scope == Scope.MyDay) today else null,
                                            initialListUuid = (scope as? Scope.ListScope)?.id,
                                            occurrences = occurrences,
                                            today = today,
                                            onDirtyChange = { taskEditorDirty = it },
                                            onDiscardCancelled = { cancelPendingLeave() }
                                        )
                                    } else {
                                        QuadrantBoard(
                                            tasks = boardTasks,
                                            selectedIds = taskSelIds,
                                            selectionSource = tasks,
                                            dragHover = dragHover,
                                            selectMode = selectionActive,
                                            onSelect = onTaskCardClick,
                                            onAssignQuadrant = { quadrant ->
                                                assignToQuadrant(taskSelIds, quadrant)
                                            },
                                            onCellBounds = { index, rect -> cellBounds[index] = rect },
                                            onDragStart = { ids, label, pos -> startDrag(ids, label, pos) },
                                            onDragMove = { pos -> moveDrag(pos) },
                                            onDragEnd = { endDrag() },
                                            onToggle = { task ->
                                                val next = SelectionUiState(taskSelIds, selAnchor, agendaSelectMode)
                                                    .afterTaskCompleted(task.id)
                                                taskSelIds = next.ids
                                                selAnchor = next.anchor
                                                agendaSelectMode = next.mode
                                                completeTaskFromUi(task)
                                            },
                                            onContextMenu = { task, position, anchor ->
                                                contextMenu = ContextMenuTarget(
                                                    task.id, position, anchor, fromBoard = true
                                                )
                                            },
                                            today = today,
                                            occInfoMap = occInfoMap,
                                            modifier = Modifier.fillMaxSize()
                                        )
                                    }
                                    }
                                    }
                                }
                            } else {
                                RightRail(
                                    panel = right,
                                    tasks = tasks,
                                    lists = lists,
                                    subtasks = subtasks,
                                    contributions = contributions,
                                    scope = scope,
                                    myDayMarks = myDayMarks,
                                    base = base,
                                    store = store,
                                    onChanged = { refresh() },
                                    onToast = { toast = it },
                                    onRepeatStopped = { skipped -> toast = TaskRepeatUi.stopRepeatToast(skipped) },
                                    onClose = {
                                        if (!leaveCoordinator.proceed()) right = RightPanel.Stats
                                    },
                                    onEditorDirtyChange = { taskEditorDirty = it },
                                    onEditorLeaveCancelled = { cancelPendingLeave() },
                                    onScope = { scope = it; query = ""; setRightPanel(RightPanel.Stats) },
                                    onOpenPomodoro = { requestPage(Page.POMODORO) { right = RightPanel.Stats } },
                                    onOpenQuadrant = { requestPage(Page.QUADRANT) { right = RightPanel.Stats } },
                                    onEdit = { setRightPanel(RightPanel.Editor(it.id)) },
                                    onToggle = { completeTaskFromUi(it) },
                                    onDelete = {
                                        // 详情页删除已在其行内确认（重复任务/有历史时文案明确整系列）；这里执行同一删除路径。
                                        performDeleteTasks(listOf(it.id), undo = true)
                                        right = RightPanel.Stats
                                    },
                                    onAddSubtask = { title ->
                                        detailTask?.let { store.addSubtask(it.id, title) }
                                        refresh()
                                    },
                                    onToggleSubtask = { store.toggleSubtask(it); refresh() },
                                    onDeleteSubtask = { store.deleteEntity("subtask", it.id); refresh() },
                                    // M-U04-07 最小钩子：从详情开始专注时在桌面番茄钟同步选中该任务。
                                    onFocus = {
                                        requestPage(Page.POMODORO) {
                                            detailTask?.id?.let { pomodoro.selectTask(it) }
                                            right = RightPanel.Stats
                                        }
                                    },
                                    occurrences = occurrences,
                                    today = today,
                                    trashRevision = tick,
                                    // 没有任何课程时不渲课表负荷卡（同 Android 空态）。
                                    timetableLoad = timetableLoad.takeIf { courses.isNotEmpty() },
                                    habits = habits,
                                    habitLogs = habitLogs,
                                    courseDetail = courseDetail,
                                    modifier = Modifier.fillMaxSize()
                                )
                            }
                        }
                    }
                }
                }
                // 底部：dock + 右侧圆形新建按钮（和 Android 端位置关系一致）
                Box(Modifier.fillMaxWidth().height(88.dp), contentAlignment = Alignment.Center) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        Box(Modifier.qaRect("dock")) {
                            BottomDock(
                                current = page,
                                busy = aiController?.streaming == true ||
                                    aiController?.awaitingDeleteConfirm == true,
                                onSelect = {
                                    val from = page
                                    requestPage(it) {
                                        right = RightPanel.Stats
                                        taskSelIds = emptySet()
                                        selAnchor = null
                                        agendaSelectMode = false
                                        contextMenu = null
                                        windowMenuOpen = false
                                        RailFocus.visible = false
                                        OverlayStack.dismissPopups(restoreFocus = false)
                                        // 从别的页点「日程」回到默认的「我的一天」。
                                        if (it == Page.AGENDA && from != Page.AGENDA) {
                                            scope = Scope.MyDay
                                            query = ""
                                        }
                                    }
                                }
                            )
                        }
                        NewFab(
                            onClick = {
                                when (page) {
                                    Page.MEMO -> newHabitSignal++
                                    Page.TIMETABLE -> newCourseSignal++
                                    Page.VIEW -> newTaskSignal++
                                    Page.AI -> aiController?.newChat()
                                    Page.POMODORO -> Unit // 加号置灰，不响应
                                    // 日程：右侧挤出新建日程；四象限：大看板整块被编辑器覆盖。
                                    // 已经是「新建」状态时再点一次就缩回去。
                                    else -> {
                                        val isNewEditor = (right as? RightPanel.Editor)?.taskId == null &&
                                            right is RightPanel.Editor
                                        setRightPanel(
                                            if (isNewEditor) RightPanel.Stats else RightPanel.Editor(null)
                                        ) { taskSelIds = emptySet() }
                                    }
                                }
                            },
                            base = base,
                            enabled = page != Page.POMODORO
                        )
                    }
                }
            }
            }

            // 拖动时跟着指针走的小卡片
            dragPayload?.let { payload ->
                Box(
                    Modifier
                        .zIndex(10f)
                        .offset {
                            IntOffset(
                                (dragPosition.x + 14).roundToInt(),
                                (dragPosition.y + 10).roundToInt()
                            )
                        }
                ) {
                    DragGhost(payload)
                }
            }

            toast?.let {
                Box(
                    Modifier.align(Alignment.BottomCenter).padding(bottom = 104.dp)
                        .clip(RoundedCornerShape(12.dp))
                        .background(Ink.surfaceHigh)
                        .padding(horizontal = 16.dp, vertical = 9.dp)
                ) {
                    Text(it, style = AppType.meta, color = Ink.ink)
                }
                LaunchedEffect(it) {
                    kotlinx.coroutines.delay(1800)
                    toast = null
                }
            }

            // 右键菜单（任务卡 / 列表）
            contextMenu?.let { target ->
                val task = tasks.firstOrNull { it.id == target.taskId }
                if (task != null) {
                    // 动作让锚点卡片确实消失/移走时，焦点改投仍在的中栏容器，避免请求到已 detach 的旧节点后无焦点。
                    val focusFallback: () -> Unit = { centerFocusFallback.requestFocusSafely() }
                    val restoreAnchor: () -> Unit = { target.anchor.requestFocusSafely() }
                    // 动作后重新读取真实实体 + 最新 MyDay 标记（promotions/dismissed），复用生产
                    // filterByScope / quadrantBoardTasks 判断原卡是否仍在当前实际视图。不再按范围名一刀切。
                    // 仍在 → 回原卡；确实不可见/已删除 → 稳定容器；失败/无变化但卡仍在 → 回原卡。
                    val stillInCurrentView: () -> Boolean = {
                        val after = store.tasks().firstOrNull { it.id == target.taskId }
                        val marksNow = MyDayMarks(
                            promoted = store.promotions(today.toString()),
                            dismissed = store.dismissed()
                        )
                        taskCardStillVisibleAfterAction(after, target.fromBoard, scope, marksNow, today)
                    }
                    val restoreOrFallback: () -> Unit = {
                        if (stillInCurrentView()) restoreAnchor() else focusFallback()
                    }
                    TaskContextMenu(
                        task = task,
                        lists = lists,
                        position = target.position,
                        onDismiss = {
                            contextMenu = null
                            restoreAnchor()
                        },
                        onOpen = {
                            contextMenu = null
                            setRightPanel(RightPanel.Detail(task.id))
                            // 看板卡打开详情时右栏由看板切成详情，看板卡随组合销毁；焦点改投中栏容器。
                            if (target.fromBoard) focusFallback() else restoreAnchor()
                        },
                        onToggleDone = {
                            contextMenu = null
                            val result = completeTaskFromUi(task)
                            val changed = result?.changed == true
                            // 失败或无需改变（changed=false）不动选择；成功后按既有中栏 cleared / 看板
                            // afterTaskCompleted 规则收口（动作后收口，不再写前先清）。
                            val next = selectionAfterMenuToggle(
                                SelectionUiState(taskSelIds, selAnchor, agendaSelectMode),
                                task.id,
                                fromBoard = target.fromBoard,
                                changed = changed
                            )
                            taskSelIds = next.ids
                            selAnchor = next.anchor
                            agendaSelectMode = next.mode
                            // 用动作后的真实实体判断：重复任务仍有 PENDING（镜像 done=0）留在 Pending/看板、
                            // MyDay 今天到期/今天完成/手动拉进仍留 → 回原卡；普通看板任务完成等确实不在 → 容器。
                            restoreOrFallback()
                        },
                        onMoveList = { listUuid, listName ->
                            contextMenu = null
                            val fresh = store.tasks().firstOrNull { it.id == task.id }
                            val willChange = fresh != null &&
                                (fresh.data["listUuid"] != listUuid || fresh.data["listName"] != listName)
                            if (fresh != null && willChange) {
                                store.moveTasksToList(listOf(fresh.id), listUuid, listName)
                                refresh()
                                toast = "已移入「$listName」（Ctrl+Z 撤销）"
                            } else if (fresh == null) {
                                refresh()
                            }
                            // 刷新后按真实视图成员决定：只有**真的写入且卡已不可见**（如当前是某清单、移到别的
                            // 清单）才移除该右键项的选择态并投稳定容器；All/MyDay/看板仍可见时保留选择并回原卡。
                            // 已是目标清单（无变化）不写库、不提示“可撤销”、不写撤销，也不动选择。
                            val stillVisible = stillInCurrentView()
                            val next = selectionAfterMenuMoveList(
                                SelectionUiState(taskSelIds, selAnchor, agendaSelectMode),
                                task.id,
                                moved = willChange,
                                stillVisible = stillVisible
                            )
                            taskSelIds = next.ids
                            selAnchor = next.anchor
                            agendaSelectMode = next.mode
                            if (stillVisible) restoreAnchor() else focusFallback()
                        },
                        onSetQuadrant = { important, urgent ->
                            contextMenu = null
                            val fresh = store.tasks().firstOrNull { it.id == task.id }
                            var movedToAnotherBoardCell = false
                            if (fresh == null) {
                                toast = "任务已不存在"
                            } else if (isDone(fresh)) {
                                // done 不自动复活；也不写不可见的象限字段。
                                toast = "已完成任务不显示在四象限，请先取消完成"
                            } else {
                                // 与看板归类同一专用入口：只改 important/urgent，保留起止时间/提醒/重复字段，可撤销。
                                val result = runCatching {
                                    store.assignTasksQuadrant(setOf(fresh.id), important, urgent)
                                }.getOrNull()
                                toast = when {
                                    result == null -> "修改失败，请稍后再试"
                                    result.failed > 0 -> "修改失败"
                                    result.changed > 0 -> "已改象限（Ctrl+Z 撤销）"
                                    else -> null
                                }
                                // 看板里改到另一个象限格时，任务虽仍在看板但原 BoardChip 节点随列移动被销毁。
                                // 无变化/被拒绝/异常时卡片不动，仍回原卡。
                                movedToAnotherBoardCell = target.fromBoard && (result?.changed ?: 0) > 0
                                refresh()
                            }
                            // 真正跨格移动或卡片已不在视图 → 稳定容器；否则（含失败/无变化）回原卡。
                            if (movedToAnotherBoardCell || !stillInCurrentView()) {
                                focusFallback()
                            } else {
                                restoreAnchor()
                            }
                        },
                        onReschedule = { targetDay ->
                            contextMenu = null
                            val zone = ZoneId.systemDefault()
                            // 从 Store 取当前实体算目标时间：不用菜单打开时的旧快照（title/notes/清单等可能已变）。
                            val fresh = store.tasks().firstOrNull { it.id == task.id }
                            if (fresh == null) {
                                toast = "改期失败：任务已不存在"
                            } else {
                                val shifted = shiftedTaskSchedule(
                                    dueAt = (fresh.data["dueAt"] as? Number)?.toLong(),
                                    startAt = (fresh.data["startAt"] as? Number)?.toLong(),
                                    endAt = (fresh.data["endAt"] as? Number)?.toLong(),
                                    targetDay = targetDay,
                                    zone = zone
                                )
                                if (shifted == null) {
                                    toast = "改期失败：原日程缺少日期"
                                } else {
                                    try {
                                        // 字段级写入：只改 due/start/end，锁内重读；不把旧快照的
                                        // title/notes/象限/清单/提醒回写而覆盖并发新值。重复/撞期语义同 updateTask。
                                        val result = store.updateTaskFields(
                                            id = fresh.id,
                                            patch = TaskFieldPatch(
                                                dueAt = FieldPatch.of(shifted.dueAt),
                                                startAt = FieldPatch.of(shifted.startAt),
                                                endAt = FieldPatch.of(shifted.endAt)
                                            ),
                                            undoLabel = "改期"
                                        )
                                        if (result == null) toast = "改期失败：任务已不存在"
                                    } catch (err: IllegalArgumentException) {
                                        // 目标日期已有已完成/已跳过记录等：Store 整次拒绝，这里只提示不改库。
                                        toast = err.message ?: "改期失败"
                                    } catch (err: Exception) {
                                        toast = "改期失败：${err.message ?: "请稍后再试"}"
                                    }
                                }
                            }
                            refresh()
                            // 改期成功但仍在 MyDay/日期范围（或失败、无变化、冲突被拒、任务仍在）→ 回原卡；
                            // 只有动作后实体确实不再属于当前视图（或不存在）才投稳定容器。
                            restoreOrFallback()
                        },
                        onDuplicate = {
                            contextMenu = null
                            // 复制源也取当前行：避免把菜单打开后已改过的标题/备注/清单/象限复制成旧值。
                            val fresh = store.tasks().firstOrNull { it.id == task.id } ?: task
                            val plan = planTaskDuplicate(fresh, today, ZoneId.systemDefault())
                            try {
                                store.createTask(
                                    title = plan.title,
                                    dueAt = plan.dueAt,
                                    important = isImportant(fresh),
                                    urgent = isUrgent(fresh),
                                    listName = fresh.data["listName"]?.toString() ?: "收件箱",
                                    notes = fresh.data["notes"]?.toString() ?: "",
                                    listUuid = fresh.data["listUuid"] as? String,
                                    reminderMinutes = (fresh.data["reminderMinutes"] as? Number)?.toInt() ?: 10,
                                    startAt = plan.startAt,
                                    endAt = plan.endAt,
                                    repeat = plan.repeat
                                )
                                refresh()
                                toast = when {
                                    plan.repeatDroppedReason != null ->
                                        "已复制为一次性日程（${plan.repeatDroppedReason}）"
                                    plan.repeat != null -> "已复制「${plan.title}」（保留重复规则）"
                                    else -> "已复制「${plan.title}」"
                                }
                            } catch (err: IllegalArgumentException) {
                                toast = "复制失败：${err.message ?: "请稍后再试"}"
                            } catch (err: Exception) {
                                toast = "复制失败：${err.message ?: "请稍后再试"}"
                            }
                            // 副本创建成功/失败都不动原卡；若原卡仍在视图回原卡，被同步移走/删除才用容器。
                            restoreOrFallback()
                        },
                        onDelete = {
                            contextMenu = null
                            // 重复任务/有历史 → 模态确认整系列删除（卡片此刻还在，先回原卡，焦点交给弹窗）；
                            // 普通任务立即移入回收站，卡片随即消失，焦点改投中栏容器。
                            deleteTasks(listOf(task.id))
                            // 含确认/无确认、成功/失败统一按动作后的真实实体判断：仍需确认或删除失败 → 卡还在 →
                            // 回原卡；真正删除后实体不存在 → 稳定容器。
                            restoreOrFallback()
                        },
                        today = today
                    )
                }
            }

            if (windowMenuOpen) {
                WindowSystemMenu(
                    maximized = chrome.maximized,
                    onDismiss = { windowMenuOpen = false },
                    onRestore = {
                        windowMenuOpen = false
                        chrome.restore()
                    },
                    onMinimize = {
                        windowMenuOpen = false
                        chrome.minimize()
                    },
                    onMaximize = {
                        windowMenuOpen = false
                        chrome.toggle()
                    },
                    onClose = {
                        windowMenuOpen = false
                        chrome.close()
                    }
                )
            }

            if (listEditorOpen) {
                ListEditor(
                    lists = lists,
                    baseIndex = baseIndex,
                    onClose = { listEditorOpen = false },
                    onSave = { name, note, colorIndex ->
                        store.createList(name, colorIndex, note)
                        listEditorOpen = false
                        refresh()
                    }
                )
            }
            if (settingsOpen) {
                SettingsPanel(
                    store = store,
                    baseIndex = baseIndex,
                    onColor = { index ->
                        // 先保存成功再更新 UI；失败时保持旧值（异常不吞成“已生效”）。
                        runCatching { store.saveAppearanceBaseColor(index) }
                            .onSuccess { baseIndex = index }
                    },
                    lightTheme = lightTheme,
                    onLightTheme = { light ->
                        // SM_LIGHT 覆盖期间不写偏好；正常路径先更新可观察 state，MaterialTheme/Ink 同帧重算。
                        if (lightOverride == null) {
                            savedLightTheme = light
                            store.setMeta("theme_light", lightThemeMetaValue(light))
                            refresh()
                        }
                    },
                    onChanged = { refresh() },
                    onClose = { settingsOpen = false },
                    onOpenSync = {
                        settingsOpen = false
                        syncOpen = true
                    },
                    desktopPrefs = desktopPrefs,
                    traySupported = traySupported,
                    onOpenReminders = {
                        settingsOpen = false
                        reminderSettingsOpen = true
                    },
                    onOpenMcp = {
                        settingsOpen = false
                        mcpOpen = true
                    }
                )
            }
            if (syncOpen) {
                SyncDialog(
                    manager = syncManager,
                    store = store,
                    onChanged = { refresh() },
                    onClose = { syncOpen = false }
                )
            }
            if (sendScenes != null) {
                WhiteNoiseSendDialog(
                    manager = syncManager,
                    dataDir = dataDir,
                    initialSceneNames = sendScenes.orEmpty(),
                    onClose = {
                        sendScenes = null
                        libraryOpen = true
                    },
                    onOpenSync = {
                        sendScenes = null
                        syncOpen = true
                    },
                    onBusyChange = { sendBusy = it }
                )
            }
            if (libraryOpen) {
                WhiteNoiseLibraryDialog(
                    dataDir = dataDir,
                    onClose = {
                        libraryOpen = false
                        libraryInitialNewScene = false
                    },
                    onNoiseChanged = { noiseRefresh++ },
                    onSendToPhone = { names ->
                        libraryOpen = false
                        libraryInitialNewScene = false
                        sendScenes = names
                    },
                    onOpenPhone = {
                        libraryOpen = false
                        libraryInitialNewScene = false
                        phoneResourcesOpen = true
                    },
                    onBusyChange = { libraryBusy = it },
                    initialNewScene = libraryInitialNewScene
                )
            }
            if (phoneResourcesOpen) {
                WhiteNoiseResourceDialog(
                    manager = syncManager,
                    dataDir = dataDir,
                    onClose = { phoneResourcesOpen = false },
                    onNoiseChanged = { noiseRefresh++ },
                    onBusyChange = { phoneResourcesBusy = it },
                    onOpenSync = {
                        phoneResourcesOpen = false
                        syncOpen = true
                    },
                    onSendFromPc = {
                        phoneResourcesOpen = false
                        sendScenes = emptyList()
                    }
                )
            }
            if (reminderSettingsOpen) {
                ReminderSettingsDialog(
                    prefs = reminderService.prefs,
                    onChange = { reminderService.updatePrefs(it) },
                    onClose = { reminderSettingsOpen = false },
                    onTest = { reminderService.testReminder() }
                )
            }
            if (mcpOpen) {
                mcpHost?.let { host ->
                    McpDialog(
                        host = host,
                        onClose = { mcpOpen = false },
                        onBeforeDisableOrReadOnly = onMcpAccessRevoked,
                        onResetIdempotency = onMcpIdempotencyReset,
                        onAccessRestored = onMcpAccessRestored
                    )
                }
            }
            // 删除确认必须是最上层：晚于 McpDialog 渲染，遮住设置弹窗。
            deleteUi?.let { ui ->
                ui.pending.value?.let { request ->
                    McpDeleteConfirmDialog(
                        request = request,
                        onApprove = { ui.approve(request.batchId) },
                        onDeny = { ui.deny(request.batchId) }
                    )
                }
            }
            timetableConfirmUi?.let { ui ->
                ui.pending.value?.let { request ->
                    TimetableStartNewConfirmDialog(
                        request = request,
                        onApprove = { ui.approve(request.batchId) },
                        onDeny = { ui.deny(request.batchId) }
                    )
                }
            }
            // 重复/逾期体系：完成积压询问弹窗（模态）。本次已完成；可选择暂不跳过（保留）或全部跳过剩余逾期。
            backlogPrompt?.let { prompt ->
                BacklogPromptDialog(
                    title = prompt.title,
                    overdueOthers = prompt.overdueOthers,
                    onKeep = { backlogPrompt = null },
                    onSkipAll = {
                        val taskId = prompt.taskId
                        backlogPrompt = null
                        // 选「全部跳过」：对剩余逾期 PENDING 调 skipOverdueBacklog（完成后 refresh，toast 实际跳过数）。
                        val skipped = runCatching { store.skipOverdueBacklog(taskId) }
                            .onFailure { err -> toast = "跳过失败：${err.message ?: "请稍后再试"}" }
                            .getOrNull()
                        refresh()
                        if (skipped != null) toast = TaskRepeatUi.backlogSkippedToast(skipped)
                    }
                )
            }
            // 删除确认弹窗（模态）：右键 / Delete 键 / 批量 / 编辑器行内第二步；含重复任务或历史时明确整系列/全部重复历史/子任务一并删除。
            deletePrompt?.let { prompt ->
                val promptIds = prompt.ids
                val firstTitle = tasks.firstOrNull { it.id == promptIds.firstOrNull() }?.data?.get("title")?.toString() ?: "(无标题)"
                // 用当前 tasks/occurrences 重新判定（避免弹窗打开后系列被同步改掉导致文案陈旧）；数量取当前仍存在的 id。
                val liveIds = promptIds.filter { id -> tasks.any { it.id == id } }.ifEmpty { promptIds }
                val liveHasRepeat = idsHaveRepeatHistory(liveIds)
                val liveSubtaskCount = liveIds.sumOf { id -> store.subtasksOf(id).size }
                val baseMessage =
                    if (liveIds.size == 1) TaskRepeatUi.deleteConfirmText(firstTitle, liveHasRepeat, liveSubtaskCount)
                    else TaskRepeatUi.batchDeleteConfirmText(liveIds.size, liveHasRepeat, liveSubtaskCount)
                val recovery = if (liveHasRepeat) {
                    "整系列与全部重复历史会一并移入本机回收站，可整系列恢复。"
                } else {
                    "删除后可在本机回收站 ${Store.TRASH_RETENTION_DAYS} 天内恢复。"
                }
                QConfirmDialog(
                    title = TaskRepeatUi.deleteDialogTitle(liveHasRepeat),
                    message = "$baseMessage\n\n$recovery",
                    confirmText = TaskRepeatUi.deleteConfirmButton(liveHasRepeat),
                    cancelText = TaskRepeatUi.deleteCancelButton(),
                    onConfirm = {
                        deletePrompt = null
                        performDeleteTasks(liveIds, undo = true)
                        // 批量删除完成后退出多选态（与原先批量/Delete 行为一致）。
                        if (taskSelIds.any { it in liveIds }) {
                            taskSelIds = emptySet()
                            selAnchor = null
                            agendaSelectMode = false
                        }
                    },
                    onDismiss = { deletePrompt = null }
                )
            }
            if (pomoResetConfirm) {
                QConfirmDialog(
                    title = "重置番茄钟？",
                    message = "当前这一轮会被丢弃，不计入完成次数或专注统计。任务绑定会保留。",
                    confirmText = "重置",
                    cancelText = "取消",
                    onConfirm = {
                        pomoResetConfirm = false
                        pomodoro.reset()
                    },
                    onDismiss = { pomoResetConfirm = false },
                    danger = true,
                    confirmEnabled = pomodoro.canDiscard
                )
            }
            WindowResizeFrame(window)
        }
        }
    }
}

private fun bootstrapDemo(store: Store) {
    // 只有显式开启演示模式（QUIPO_DEMO=1，qa 截图/演示用）才自动灌旧向量与示例数据。
    // 普通空库必须保持干净：之前这里无条件导入 bundle_example.zip，第一次正常启动就会
    // 出现「平板端新建的日程」等旧测试数据，并在首次同步时污染对端。
    if (System.getenv("QUIPO_DEMO") != "1") return
    if (store.getMeta("demo_seeded") == "1") return
    if (store.counts().entities == 0) {
        // 不依赖旧存档目录：按常见的三个工作目录依次探测
        listOf(
            File("vectors/bundle_example.zip"),          // 仓库根
            File("../vectors/bundle_example.zip"),       // desktop/ 模块目录
            File("../../vectors/bundle_example.zip")     // desktop/desktop/ 模块目录
        )
            .firstOrNull { it.exists() }
            ?.let { runCatching { store.importBundle(it) } }
    }

    val zone = ZoneId.systemDefault()
    fun at(days: Long, hour: Int, minute: Int = 0): Long =
        LocalDate.now().plusDays(days).atTime(hour, minute).atZone(zone).toInstant().toEpochMilli()

    val work = store.createList("工作", 1)
    val life = store.createList("生活", 10)
    val study = store.createList("学习", 5)

    store.createTask("写季度周报", at(0, 10), true, true, "工作", listUuid = work)
    store.createTask("复盘 Q4 目标", at(0, 15), true, false, "工作", listUuid = work)
    store.createTask("买牛奶", at(0, 18), false, true, "生活", listUuid = life)
    store.createTask("读《设计中的设计》30 分钟", at(0, 20, 30), false, false, "学习", listUuid = study)
    store.createTask("体检预约", at(1, 9, 30), true, false, "生活", listUuid = life)
    store.createTask("交房租", at(-1, 12), false, true, "生活", listUuid = life)
    store.createTask("整理同步协议文档", at(2, 14), true, false, "工作", listUuid = work)
    store.createTask("买跑鞋", at(4, 20), false, true, "生活", listUuid = life)
    store.createTask("复习 Kotlin 协程", at(6, 19), true, false, "学习", listUuid = study)

    // 过去几天的已完成记录，让统计有东西可看
    val history = listOf(
        Triple("交周会材料", -1L, work),
        Triple("清理收件箱", -2L, work),
        Triple("跑步 5 公里", -2L, life),
        Triple("看完一章《设计心理学》", -3L, study),
        Triple("给家里打电话", -4L, life),
        Triple("重构 bundle 校验", -5L, work),
        Triple("整理书桌", -6L, life)
    )
    history.forEach { (title, days, listUuid) ->
        store.createTask(title, at(days, 20), false, false, "默认", listUuid = listUuid)
    }
    store.tasks()
        .filter { !isDone(it) && history.any { h -> h.first == it.data["title"] } }
        .forEach { task ->
            val days = history.first { h -> h.first == task.data["title"] }.second
            store.toggleDone(task, doneAt = at(days, 20))
        }

    // 番茄记录，让右栏统计有内容
    listOf(0 to 2, -1 to 3, -2 to 1, -3 to 4, -4 to 0, -5 to 2, -6 to 1).forEach { (days, count) ->
        repeat(count) { index ->
            store.addPomodoroSession(null, startedAt = at(days.toLong(), 10 + index), minutes = 25)
        }
    }

    // 习惯 + 打卡 + 备忘，给备忘页做演示
    val demoStart = LocalDate.now().minusDays(10).toEpochDay()
    val readHabit = store.createHabit("阅读 30 分钟", colorIndex = 0, remindMinute = 20 * 60, startEpochDay = demoStart)
    val runHabit = store.createHabit("跑步", colorIndex = 7, repeatType = 0, weekdays = 0b0010101, startEpochDay = demoStart)
    val wordHabit = store.createHabit("背单词", colorIndex = 3, repeatType = 1, intervalDays = 2, startEpochDay = demoStart)
    fun seedHabitLog(id: String, day: LocalDate) {
        val habit = store.entity("habit", id) ?: return
        // 只给应做日补卡（严格打卡规则下非应做日会被拒绝）。
        if (isHabitDueOn(habit, day)) store.toggleHabitLog(id, day.toEpochDay())
    }
    (0 until 10).forEach { offset ->
        val day = LocalDate.now().minusDays(offset.toLong())
        if (offset % 2 == 0) seedHabitLog(readHabit, day)
        if (offset % 3 == 0) seedHabitLog(wordHabit, day)
    }
    seedHabitLog(runHabit, LocalDate.now().minusDays(2))
    seedHabitLog(runHabit, LocalDate.now().minusDays(4))

    store.createMemo("明天记得带伞，下午有雨。")
    store.createMemo("想读的书：《设计中的设计》《禅与摩托车维修艺术》")
    store.createMemo("周会要点：同步协议复审、统计面板、备忘页三栏。")
    store.createMemo("买牛奶、鸡蛋、咖啡豆。")
    store.createMemo("把白噪音的场景按 Wallpaper Engine 的方式整理。")
    store.createMemo("提醒：周五之前把季度周报初稿发出去。", remindAt = at(2, 9))

    // 课表演示数据：本学期 = 今天所在周的周一往前推几周，保证今天有课
    if (store.courses().isEmpty()) {
        store.saveTimetable(app.quipo.core.TimetableSettings())
        store.createCourse("高等数学", "教一 101", "陈老师", 1, 1, 2, "", 1)
        store.createCourse("大学英语", "教三 205", "李老师", 1, 3, 4, "", 6)
        store.createCourse("数据结构", "计算机楼 302", "王老师", 2, 1, 2, "", 3)
        store.createCourse("程序设计实验", "实验楼 4", "王老师", 2, 5, 6, "", 3)
        store.createCourse("线性代数", "教二 108", "赵老师", 3, 3, 4, "", 8)
        store.createCourse("体育", "东操场", "", 4, 1, 2, "", 10)
        store.createCourse("马克思主义原理", "教一 203", "刘老师", 5, 1, 2, "", 11)
        store.createCourse("选修：设计史", "艺术楼 105", "", 5, 5, 6, "1,2,3,4,5,6,7,8,9,10", 13)
    }

    store.setMeta("demo_seeded", "1")
}
