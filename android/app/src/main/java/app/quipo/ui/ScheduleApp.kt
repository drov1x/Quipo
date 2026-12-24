package app.quipo.ui

import android.Manifest
import android.annotation.SuppressLint
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.isImeVisible
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.Surface
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import kotlinx.coroutines.launch
import androidx.navigation.NavGraph.Companion.findStartDestination
import androidx.navigation.NavHostController
import androidx.navigation.NavType
import androidx.navigation.compose.NavHost
import app.quipo.ui.memo.MemoEditorScreen
import app.quipo.ui.memo.HabitEditorScreen
import app.quipo.ui.memo.MemoScreen
import app.quipo.ui.whitenoise.WhiteNoiseScreen
import app.quipo.data.WhiteNoiseController
import app.quipo.domain.WhiteNoiseCatalog
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import androidx.navigation.navArgument
import app.quipo.ScheduleViewModel
import app.quipo.domain.AgendaScope
import app.quipo.domain.MyDay
import app.quipo.domain.PomodoroPhase
import app.quipo.ui.agenda.AgendaScreen
import app.quipo.ui.trash.TrashScreen
import app.quipo.ui.components.DockIcon
import app.quipo.ui.components.DockTab
import app.quipo.ui.components.AddTaskButton
import app.quipo.ui.components.FloatingDock
import app.quipo.ui.components.ToastBubbleHost
import app.quipo.ui.components.rememberToastBubbleState
import app.quipo.ui.repeat.LocalRepeatCardInfo
import app.quipo.ui.repeat.LocalToday
import app.quipo.ui.repeat.RepeatCardInfo
import app.quipo.ui.repeat.RepeatFormat
import app.quipo.ui.repeat.rememberToday
import app.quipo.ui.detail.TaskDetailScreen
import app.quipo.ui.edit.TaskEditScreen
import app.quipo.ui.month.MonthScreen
import app.quipo.ui.pomodoro.PomodoroScreen
import app.quipo.ui.theme.Space
import app.quipo.ui.pomodoro.FocusTaskPickerScreen
import app.quipo.ui.quadrant.QuadrantScreen
import app.quipo.ui.search.SearchScreen
import app.quipo.ui.timetable.CourseEditorScreen
import app.quipo.ui.timetable.PeriodSettingsScreen
import app.quipo.ui.timetable.TimetableArchiveDetailScreen
import app.quipo.ui.timetable.TimetableArchiveListScreen
import app.quipo.ui.timetable.TimetableScreen
import app.quipo.ui.timetable.TimetableSettingsScreen
import app.quipo.ui.settings.CardStyleScreen
import app.quipo.ui.settings.SettingsScreen
import app.quipo.ai.AiRuntime
import app.quipo.ui.ai.AiLayout
import app.quipo.ui.ai.AiScreen
import app.quipo.ui.ai.DockWithAiQuickBar
import java.time.LocalDate
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

object Routes {
    const val AGENDA = "agenda"
    const val SEARCH = "search"
    const val MONTH = "month"
    const val QUADRANT = "quadrant"
    const val POMODORO = "pomodoro"
    const val POMODORO_PICK = "pomodoro/pick"
    const val FOCUS_STATS = "pomodoro/stats"
    const val SETTINGS = "settings"
    const val WHITE_NOISE = "whitenoise"
    const val SYNC_PAIRING = "settings/sync/pairing"
    const val SYNC_OPTIONS = "settings/sync/options"
    const val REMINDER_SETTINGS = "settings/reminders"
    const val MEMO = "memo"
    const val AI = "ai"
    const val STATS = "stats"
    const val TRASH = "trash"
    const val MEMO_EDIT = "memo/edit?memoId={memoId}"

    fun memoEdit(memoId: Long) = "memo/edit?memoId=$memoId"
    const val HABIT = "habit?habitId={habitId}"

    fun habit(habitId: Long) = "habit?habitId=$habitId"
    const val CARD_STYLE = "settings/card-style"
    const val TIMETABLE = "timetable"
    const val TIMETABLE_SETTINGS = "timetable/settings"
    const val TIMETABLE_PERIODS = "timetable/periods"
    const val COURSE_EDIT = "course/{courseId}/{weekday}/{period}"
    const val TIMETABLE_ARCHIVES = "timetable/archives"
    const val ARCHIVE_DETAIL = "timetable/archive/{archiveId}"

    fun courseEdit(courseId: Long, weekday: Int, period: Int) = "course/$courseId/$weekday/$period"
    fun archiveDetail(id: Long) = "timetable/archive/$id"
    const val DETAIL = "detail/{taskId}"
    const val EDIT = "edit?taskId={taskId}&date={date}"
    const val TIMELINE_DAY = "timeline?date={date}&from={from}&to={to}"

    fun detail(taskId: Long) = "detail/$taskId"
    /**
     * 新建/编辑日程。[date] 是新建时的「目标日期」：
     * - 月视图传当前选中日期，我的一天传当前查看日期；
     * - 非今天时默认 due 落在该日期 09:00，保存后仍留在当前日期视图（见 TaskEditScreen.defaultDue）；
     * - 编辑已有任务、今天新建或全部/清单等入口传 null（空串=不传）。
     * 总是显式写出 date（空串表示不传），路由参数保持简单可测。
     */
    fun edit(taskId: Long, date: LocalDate? = null) =
        "edit?taskId=$taskId&date=${date?.toString().orEmpty()}"
    /** 解析 [edit] 路由里的 date 参数；空串/非法 → null（与 [edit] 的编码成对）。 */
    fun parseDateArg(raw: String?): LocalDate? =
        raw?.takeIf { it.isNotBlank() }
            ?.let { runCatching { LocalDate.parse(it) }.getOrNull() }
    fun timelineDay(date: java.time.LocalDate, from: Int, to: Int) =
        "timeline?date=$date&from=$from&to=$to"
}

/**
 * 所有可以放进底栏的页面。
 *
 * 以后加「备忘 / 课表 / 习惯」只是往这里加一项，底栏渲染完全由用户的选择驱动，
 * 不再需要改 dock 本身的布局代码。
 */
private val allDockTabs = listOf(
    DockTab(Routes.AGENDA, "日程", DockIcon.AGENDA),
    DockTab(Routes.MONTH, "视图", DockIcon.MONTH),
    DockTab(Routes.QUADRANT, "四象限", DockIcon.QUADRANT),
    DockTab(Routes.POMODORO, "番茄钟", DockIcon.TIMER),
    DockTab(Routes.TIMETABLE, "课表", DockIcon.TIMETABLE),
    DockTab(Routes.MEMO, "备忘", DockIcon.MEMO),
    DockTab(Routes.AI, "AI", DockIcon.AI)
)

// 首次使用（还没保存过偏好）时的默认底栏：横屏和平板不要「视图」，换成「备忘」
private val defaultDockIdsWide = listOf(
    Routes.AGENDA, Routes.QUADRANT, Routes.POMODORO, Routes.MEMO
)
private val defaultDockIdsTall = listOf(
    Routes.AGENDA, Routes.MONTH, Routes.QUADRANT, Routes.POMODORO
)

/**
 * 统计快照就绪前的钩子文案占位。
 *
 * 旧实现首帧就用空数据算过一遍统计，钩子文案是这条；现在统计移到 ViewModel 后台算，
 * 首帧快照为 null，先用同一条占位避免冷启动时卡片高度（104dp ↔ 120dp）跳动一下。
 */
private const val PENDING_STATS_HOOK = "近 7 天完成 0 · 专注 0 分钟 · 逾期 0 项"

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ScheduleApp(
    initialTaskId: Long = 0L,
    /** 通知点进来要打开的底栏页面（如番茄钟常驻通知 → Routes.POMODORO）。 */
    initialTab: String? = null,
    /** 每次通知点进来递增，保证重复点同一通知也能再触发一次跳转。 */
    openSeq: Int = 0,
    vm: ScheduleViewModel = viewModel()
) {
    /*
     * 根节点只保留「底栏/导航/主题/白噪音 + 日程页（我的一天）/详情/编辑/月历」共用的状态；
     * 只被单个路由使用的 Flow 已下沉到对应 composable 内部（P1-5）。
     *
     * 根节点 ViewModel Flow 收集：23 → 12（tasks/ready/lists/scope/myDayDate/promotions/dismissed/
     * baseColorIndex/themeMode/viewMode/cardGlow/dockItems）。原 pomodoro/todayCount/workMinutes/
     * breakMinutes/timetable/courses/archives/habits/habitLogs/memos 已随路由收集；sessions 只服务统计，
     * 已完全移交 ScheduleViewModel.statsSnapshot 在后台计算。
     *
     * 同步编排已整体搬到进程级 SyncCoordinator（MainActivity.onCreate 启动 + 生命周期转发），
     * 这里不再有 4s/5min/400ms 循环、lifecycle 观察者或 statsTick。
     */
    val tasks by vm.tasks.collectAsStateWithLifecycleCompat()
    // 统一「今天」：逾期/重复判断全部读它（Today.today 的 UI 薄包装），跨天会自动重组。
    val today = rememberToday()
    val taskOccurrences by vm.taskOccurrences.collectAsStateWithLifecycleCompat()
    val repeatCardInfo = remember(taskOccurrences, today) {
        RepeatFormat.cardInfoMap(taskOccurrences, today)
    }
    // 完成逾期重复任务后由 VM 落盘再给出弹窗状态；UI 只负责询问，不自动跳过。
    val backlogPrompt by vm.repeatBacklogPrompt.collectAsStateWithLifecycleCompat()
    // 日期真正变化时做一次统一对账（幂等；后台兜底由提醒/组件负责）。
    LaunchedEffect(today) { vm.refreshForDateChange() }
    val ready by vm.ready.collectAsStateWithLifecycleCompat()
    val lists by vm.lists.collectAsStateWithLifecycleCompat()
    val scope by vm.scope.collectAsStateWithLifecycleCompat()
    val myDayDate by vm.myDayDate.collectAsStateWithLifecycleCompat()
    val promotions by vm.promotions.collectAsStateWithLifecycleCompat()
    val dismissed by vm.dismissed.collectAsStateWithLifecycleCompat()
    val dismissedIds = remember(dismissed) { dismissed.map { it.taskId }.toSet() }
    // 四象限固定按“我的一天”成员优先：与日程页共用 F01 的 MyDay 规则，不做 due=今天 的近似。
    val myDayTaskIds = remember(tasks, today, promotions, dismissedIds) {
        val promotedIds = promotions.filter { it.day == today.toString() }
            .map { it.taskId }
            .toSet()
        tasks.filter { !it.done && MyDay.belongs(it, today, promotedIds, dismissedIds) }
            .map { it.id }
            .toSet()
    }
    val baseColorIndex by vm.baseColorIndex.collectAsStateWithLifecycleCompat()
    val themeMode by vm.themeMode.collectAsStateWithLifecycleCompat()
    val viewMode by vm.viewMode.collectAsStateWithLifecycleCompat()
    val cardGlow by vm.cardGlow.collectAsStateWithLifecycleCompat()
    val dockIds by vm.dockItems.collectAsStateWithLifecycleCompat()
    val selectedIds by vm.selectedIds.collectAsStateWithLifecycleCompat()
    val trashEntries by vm.trash.collectAsStateWithLifecycleCompat()
    val undoOffer by vm.undoOffer.collectAsStateWithLifecycleCompat()
    // 视图页选中日期由 ViewModel 持有：新开 App/跨天回今天，页面内与配置变化保留。
    val monthDate by vm.monthDate.collectAsStateWithLifecycleCompat()
    // 周视图窗口同样由 ViewModel 持有：进详情返回/旋转保留，进入周视图/跨天回到今天第二列。
    val weekWindowStart by vm.weekWindowStart.collectAsStateWithLifecycleCompat()
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { vm.refreshMonthDateForNewDay() }

    // 白噪音：一个控制器管所有场景的播放器（可同时播放，混音）
    val appContext = LocalContext.current
    val whiteNoise = remember { WhiteNoiseController(appContext) }
    // AI：进程级门面。这里不 collect 状态（流式输出会频繁变化），只在发送时读快照。
    val aiRuntime = remember { AiRuntime.shared(appContext) }
    var aiPendingPrompt by rememberSaveable { mutableStateOf<String?>(null) }
    /*
     * 右滑 dock 的快捷输入状态提升到这里：
     * - 打开时要铺一层全屏透明捕获层（点其它地方先关闭，不触发下面控件）；
     * - 键盘收起/失焦时要自动关闭并恢复 dock。
     */
    var aiQuickOpen by rememberSaveable { mutableStateOf(false) }
    var aiQuickText by rememberSaveable { mutableStateOf("") }
    val focusManager = androidx.compose.ui.platform.LocalFocusManager.current
    val keyboardController = androidx.compose.ui.platform.LocalSoftwareKeyboardController.current
    val closeQuickInput: () -> Unit = {
        aiQuickOpen = false
        aiQuickText = ""
        keyboardController?.hide()
        focusManager.clearFocus()
    }
    // dock 不再因键盘隐藏（键盘直接盖在 dock 上）；这个信号只用于快捷输入的自动收起
    val imeVisible = WindowInsets.isImeVisible

    // 快捷输入打开后键盘又被收起（返回/失焦）→ 收起输入条、恢复 dock
    var quickSawIme by remember { mutableStateOf(false) }
    LaunchedEffect(imeVisible, aiQuickOpen) {
        if (!aiQuickOpen) {
            quickSawIme = false
        } else if (imeVisible) {
            quickSawIme = true
        } else if (quickSawIme) {
            aiQuickOpen = false
            aiQuickText = ""
        }
    }

    LaunchedEffect(Unit) {
        // 旧外部目录迁移可能很大：放到 IO 线程，迁移失败也继续按 legacy 合并加载。
        withContext(Dispatchers.IO) { WhiteNoiseCatalog.ensureMigrated(appContext) }
        whiteNoise.refresh()
    }
    // 资源接口/迁移改动白噪音文件后：主线程收集进程内事件（不随 lifecycle 暂停，后台也能停播放），
    // 先停掉受影响的播放器再刷新场景；仅封面变化不打断播放。
    // 事件流不合并、不重放，启动刷新由上面单独的 LaunchedEffect 负责。
    LaunchedEffect(Unit) {
        WhiteNoiseController.resourceChanges.collect { change ->
            whiteNoise.onExternalResourceChanged(change.scene, change.affectsPlayback)
        }
    }
    DisposableEffect(Unit) { onDispose { whiteNoise.release() } }
    val wnScenes by whiteNoise.scenes.collectAsStateWithLifecycleCompat()
    val wnStates by whiteNoise.states.collectAsStateWithLifecycleCompat()
    val wnErrors by whiteNoise.errors.collectAsStateWithLifecycleCompat()

    // 用户配置的底栏；没配置过（或存了空）就按屏幕方向挑默认四项
    val isWideScreen = LocalConfiguration.current.screenWidthDp >= 720
    val defaultDockIds = if (isWideScreen) defaultDockIdsWide else defaultDockIdsTall
    val dockTabs = remember(dockIds, isWideScreen) {
        val ids = dockIds.ifEmpty { defaultDockIds }
        // 顺序固定在注册表里，勾选/取消只决定显隐，不改变排列；
        // 日程固定挂在底栏（设置入口在里面），即使存的数据里没有也补上
        allDockTabs.filter { it.key == Routes.AGENDA || it.key in ids }
            .ifEmpty { allDockTabs.filter { it.key in defaultDockIds } }
    }
    val toast = rememberToastBubbleState()

    val navController = rememberNavController()
    val onLongPressSelect: (Long) -> Unit = { vm.selectTask(it) }
    val onToggleSelect: (Long) -> Unit = { vm.toggleSelected(it) }
    val onSelectAll: (Collection<Long>) -> Unit = { vm.selectAllTasks(it) }
    val onClearSelection: () -> Unit = { vm.clearSelection() }
    // 批量操作的成功/失败提示只能由落盘结果驱动，不能在发起时先报成功。
    val onBatchSetDone: (Boolean) -> Unit = { done ->
        vm.batchSetDone(done) { toast.show(it.message) }
    }
    val onBatchMoveList: (Long?, String) -> Unit = { listId, listName ->
        vm.batchMoveList(listId, listName) { toast.show(it.message) }
    }
    val onBatchMoveQuadrant: (Boolean, Boolean) -> Unit = { important, urgent ->
        vm.batchMoveQuadrant(important, urgent) { toast.show(it.message) }
    }
    val onBatchDelete: () -> Unit = {
        vm.batchDelete { toast.show(it.message) }
    }
    // 时间轴上点「⋯」：打开这一段时间的二级页面
    val openTimelineOverflow: (java.time.LocalDate, Int, Int) -> Unit = { date, from, to ->
        navController.navigate(Routes.timelineDay(date, from, to))
    }
    val backStackEntry by navController.currentBackStackEntryAsState()
    val currentRoute = backStackEntry?.destination?.route
    // 切页面（底栏 / 详情 / 编辑 / 设置 / 统计…）一律退出多选，选择集不跨页面保留。
    LaunchedEffect(currentRoute) {
        vm.clearSelection()
        // 切到 AI 页时快捷输入一定收起（发送或跳转都已离开它）
        if (currentRoute == Routes.AI) {
            aiQuickOpen = false
            aiQuickText = ""
        }
    }
    /*
     * 底栏只在「从底栏/启动进入的底栏页面」上显示：
     * 1) 页面不在当前配置的底栏里（比如把课表从底栏移走、又从设置点开）→ 不显示，
     *    否则底栏没有选中项，还会把“设置 → 课表”这条返回栈当成 tab 栈；
     * 2) 从设置等二级页点进来的页面（上一页不是底栏页面）→ 不显示，
     *    这样返回键就是回到设置，而不是被底栏顶替掉。
     */
    val previousRoute = remember(backStackEntry) {
        navController.previousBackStackEntry?.destination?.route
    }
    val showBars = currentRoute != null &&
        dockTabs.any { it.key == currentRoute } &&
        (previousRoute == null || allDockTabs.any { it.key == previousRoute })

    NotificationPermissionEffect()

    // 通知点进来：提醒通知 → 任务详情；番茄钟常驻通知 → 番茄钟页
    LaunchedEffect(openSeq) {
        if (initialTaskId > 0L) navController.navigate(Routes.detail(initialTaskId))
        if (!initialTab.isNullOrBlank()) {
            navController.navigate(initialTab) { launchSingleTop = true }
        }
    }

    Scaffold { innerPadding ->
        CompositionLocalProvider(
            LocalToday provides today,
            LocalRepeatCardInfo provides repeatCardInfo
        ) {
        Box(Modifier.fillMaxSize()) {
            NavHost(
                navController = navController,
                startDestination = Routes.AGENDA,
                // consumeWindowInsets 很关键：外层 Scaffold 已经让出了状态栏/导航栏，
                // 不「消费」掉的话，详情页和编辑页各自的 Scaffold 会再让一次，顶部就多出一截空白。
                modifier = Modifier
                    .fillMaxSize()
                    .padding(innerPadding)
                    .consumeWindowInsets(innerPadding),
                // 默认页面转场约 300ms，切成 150ms 会更「跟手」
                enterTransition = { fadeIn(tween(150)) },
                exitTransition = { fadeOut(tween(120)) },
                popEnterTransition = { fadeIn(tween(150)) },
                popExitTransition = { fadeOut(tween(120)) }
            ) {
                composable(Routes.AGENDA) {
                    // 只被日程页用到的数据在路由内收集：课表（生成今日课程块）与统计快照（钩子文案）
                    val timetable by vm.timetable.collectAsStateWithLifecycleCompat()
                    val courses by vm.courses.collectAsStateWithLifecycleCompat()
                    val stats by vm.statsSnapshot.collectAsStateWithLifecycleCompat()
                    AgendaScreen(
                        tasks = tasks,
                        lists = lists,
                        promotions = promotions,
                        dismissedIds = dismissedIds,
                        baseColorIndex = baseColorIndex,
                        courseOccurrences = app.quipo.domain.occurrencesOn(
                            settings = timetable,
                            courses = courses,
                            date = myDayDate
                        ),
                        scope = scope,
                        myDayDate = myDayDate,
                        onScopeChange = vm::setScope,
                        onMyDayDateChange = vm::setMyDayDate,
                        onCreateList = { name, note, color -> vm.createList(name, note, color) },
                        onUpdateList = { id, name, note, color ->
                            vm.updateList(id, name, note, color) { ok ->
                                toast.show(
                                    if (ok) "已保存「${name.trim()}」"
                                    else "清单名重复或为空"
                                )
                            }
                        },
                        onDeleteList = { listId ->
                            vm.deleteList(listId) { ok ->
                                toast.show(if (ok) "已删除清单" else "清单里还有日程，不能删除")
                            }
                        },
                        onOpenSettings = { navController.navigate(Routes.SETTINGS) },
                        onOpenSearch = { navController.navigate(Routes.SEARCH) },
                        onPromote = {
                            // 拉进来的是当前正在看的这一天（默认今天；避免"看别的日期却加到今天"）
                            vm.promoteToMyDay(it.id, myDayDate)
                            toast.show("已加入我的一天")
                        },
                        onRemoveFromMyDay = {
                            vm.removeFromMyDay(it.id, myDayDate)
                            toast.show("已移出我的一天")
                        },
                        onDeleteTask = {
                            vm.deleteTask(it)
                            toast.show("已移入回收站「${it.title}」")
                        },
                        subtaskCountFor = { ids -> vm.countSubtasks(ids) },
                        trashCount = trashEntries.size,
                        onOpenTrash = {
                            // 打开回收站时先到期清理，避免过期条目还能被恢复。
                            vm.purgeExpiredTrash()
                            navController.navigate(Routes.TRASH)
                        },
                        // 在「我的一天」查看某天时新建：把当前查看日期带过去，往日/未来日新建后仍留在本视图
                        onAddTask = {
                            navController.navigate(
                                Routes.edit(
                                    0L,
                                    date = myDayDate.takeIf { scope is AgendaScope.MyDay }
                                )
                            )
                        },
                        onOpenOverflow = openTimelineOverflow,
                        glowStyle = cardGlow,
                        // 快照就绪前用旧版首帧的空数据文案占位，避免卡片高度跳动
                        statsHook = stats?.hookText ?: PENDING_STATS_HOOK,
                        onOpenStats = { navController.navigate(Routes.STATS) },
                        onOpen = { navController.navigate(Routes.detail(it)) },
                        onToggleDone = vm::toggleDone,
                        selectedIds = selectedIds,
                        onLongPressSelect = onLongPressSelect,
                        onToggleSelect = onToggleSelect,
                        onSelectAll = onSelectAll,
                        onClearSelection = onClearSelection,
                        onBatchSetDone = onBatchSetDone,
                        onBatchMoveList = onBatchMoveList,
                        onBatchDelete = onBatchDelete
                    )
                }

                composable(Routes.TRASH) {
                    TrashScreen(
                        entries = trashEntries,
                        onBack = { navController.popBackStack() },
                        onRestore = { id, force, onResult ->
                            vm.restoreTrash(id, force, onResult)
                        },
                        onRestoreBatch = { ids, onDone ->
                            vm.restoreTrashBatch(ids, onDone)
                        },
                        onDeletePermanently = { ids -> vm.deleteTrashPermanently(ids) },
                        onClear = { vm.clearTrash() },
                        onMessage = { toast.show(it) }
                    )
                }

                /*
                 * 独立搜索页：从顶部下滑进入 + 淡入，返回时反向（与下拉手势的视觉方向一致）。
                 * 不放进 allDockTabs，所以底栏在这一页自动隐藏。
                 */
                composable(
                    route = Routes.SEARCH,
                    enterTransition = {
                        slideInVertically(tween(200)) { fullHeight -> -fullHeight } +
                            fadeIn(tween(200))
                    },
                    exitTransition = {
                        slideOutVertically(tween(200)) { fullHeight -> -fullHeight } +
                            fadeOut(tween(200))
                    },
                    popEnterTransition = {
                        slideInVertically(tween(200)) { fullHeight -> -fullHeight } +
                            fadeIn(tween(200))
                    },
                    popExitTransition = {
                        slideOutVertically(tween(200)) { fullHeight -> -fullHeight } +
                            fadeOut(tween(200))
                    }
                ) {
                    SearchScreen(
                        tasks = tasks,
                        lists = lists,
                        glowStyle = cardGlow,
                        onOpen = { navController.navigate(Routes.detail(it)) },
                        onToggleDone = vm::toggleDone,
                        onBack = { navController.popBackStack() }
                    )
                }

                composable(Routes.STATS) {
                    // 统计快照由 ViewModel 在后台算好；首次进入时快照可能还没到（null），先转圈
                    val stats by vm.statsSnapshot.collectAsStateWithLifecycleCompat()
                    val snapshot = stats
                    if (snapshot == null) {
                        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                            CircularProgressIndicator()
                        }
                    } else {
                        app.quipo.ui.stats.StatsScreen(
                            stats = snapshot,
                            onBack = { navController.popBackStack() },
                            onOpenToday = {
                                navController.popBackStack(Routes.AGENDA, inclusive = false)
                            },
                            onOpenQuadrant = { navController.switchTab(Routes.QUADRANT) },
                            onOpenPomodoro = { navController.navigate(Routes.FOCUS_STATS) },
                            onOpenHabits = { navController.switchTab(Routes.MEMO) },
                            onOpenTimetable = { navController.switchTab(Routes.TIMETABLE) }
                        )
                    }
                }

                composable(Routes.QUADRANT) {
                    QuadrantScreen(
                        tasks = tasks,
                        lists = lists,
                        myDayIds = myDayTaskIds,
                        onOpen = { navController.navigate(Routes.detail(it)) },
                        onToggleDone = vm::toggleDone,
                        onOpenOverflow = openTimelineOverflow,
                        selectedIds = selectedIds,
                        onLongPressSelect = onLongPressSelect,
                        onToggleSelect = onToggleSelect,
                        onSelectAll = onSelectAll,
                        onClearSelection = onClearSelection,
                        onBatchSetDone = onBatchSetDone,
                        onBatchMoveList = onBatchMoveList,
                        onBatchMoveQuadrant = onBatchMoveQuadrant,
                        subtaskCountFor = { ids -> vm.countSubtasks(ids) },
                        onBatchDelete = onBatchDelete
                    )
                }

                composable(Routes.MONTH) {
                    val timetable by vm.timetable.collectAsStateWithLifecycleCompat()
                    val courses by vm.courses.collectAsStateWithLifecycleCompat()
                    // 宽屏/窄屏布局统一由 MonthScreen 自己处理（横屏三日轴、左右分栏、月日程展开）。
                    MonthScreen(
                        tasks = tasks,
                        viewMode = viewMode,
                        onViewModeChange = { vm.setViewMode(it) },
                        glowStyle = cardGlow,
                        lists = lists,
                        courses = courses,
                        timetable = timetable,
                        selectedDate = monthDate,
                        onSelectedDateChange = vm::setMonthDate,
                        weekWindowStart = weekWindowStart,
                        onWeekWindowStartChange = vm::setWeekWindowStart,
                        isWideLayout = isWideScreen,
                        // 悬浮底栏盖在内容之上：月历/月日程要在高度计算里让出这段，
                        // 与列表的 contentPadding 用同一个常量保持一致。
                        bottomInset = if (showBars) Space.listBottom else 0.dp,
                        onAddTask = { date -> navController.navigate(Routes.edit(0L, date)) },
                        onOpenOverflow = openTimelineOverflow,
                        onOpen = { navController.navigate(Routes.detail(it)) },
                        onToggleDone = vm::toggleDone
                    )
                }

                composable(Routes.FOCUS_STATS) {
                    val focusStats by vm.focusStatsSnapshot.collectAsStateWithLifecycleCompat()
                    val snapshot = focusStats
                    if (snapshot == null) {
                        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                            CircularProgressIndicator()
                        }
                    } else {
                        app.quipo.ui.focus.FocusStatsScreen(
                            snapshot = snapshot,
                            onBack = { navController.popBackStack() },
                            onOpenTask = { navController.navigate(Routes.detail(it)) }
                        )
                    }
                }

                composable(Routes.POMODORO) {
                    val pomodoro by vm.pomodoro.collectAsStateWithLifecycleCompat()
                    val todayCount by vm.todayPomodoroCount.collectAsStateWithLifecycleCompat()
                    val workMinutes by vm.workMinutes.collectAsStateWithLifecycleCompat()
                    val breakMinutes by vm.breakMinutes.collectAsStateWithLifecycleCompat()
                    PomodoroScreen(
                        whiteNoiseScenes = wnScenes,
                        whiteNoiseStates = wnStates,
                        whiteNoiseErrors = wnErrors,
                        onWhiteNoiseToggle = whiteNoise::toggle,
                        onWhiteNoiseNext = whiteNoise::next,
                        onWhiteNoisePrevious = whiteNoise::previous,
                        onWhiteNoiseVolume = { scene, volume -> whiteNoise.setVolume(scene.id, volume) },
                        onOpenWhiteNoise = { navController.navigate(Routes.WHITE_NOISE) },
                        state = pomodoro,
                        tasks = tasks,
                        todayCount = todayCount,
                        workMinutes = workMinutes,
                        breakMinutes = breakMinutes,
                        onWorkMinutesChange = vm::setWorkMinutes,
                        onBreakMinutesChange = vm::setBreakMinutes,
                        onSelectTask = vm::selectPomodoroTask,
                        onOpenTaskPicker = { navController.navigate(Routes.POMODORO_PICK) },
                        onOpenFocusStats = { navController.navigate(Routes.FOCUS_STATS) },
                        onCompleteTask = { vm.toggleDone(it) },
                        onStart = {
                            val taskId = pomodoro.taskId
                            if (pomodoro.phase == PomodoroPhase.IDLE) {
                                vm.startPomodoro(taskId)
                            } else {
                                vm.resumePomodoro()
                            }
                        },
                        onPause = vm::pausePomodoro,
                        onResume = vm::resumePomodoro,
                        onReset = vm::resetPomodoro,
                        onSkip = vm::skipPomodoro,
                        onFeedback = toast::show
                    )
                }

                composable(Routes.POMODORO_PICK) {
                    val pomodoro by vm.pomodoro.collectAsStateWithLifecycleCompat()
                    FocusTaskPickerScreen(
                        tasks = tasks,
                        selectedTaskId = pomodoro.taskId,
                        frozen = !pomodoro.canChangeTask,
                        paused = !pomodoro.running,
                        onPick = { taskId ->
                            vm.selectPomodoroTask(taskId)
                            navController.popBackStack()
                        },
                        onBack = { navController.popBackStack() }
                    )
                }

                composable(Routes.WHITE_NOISE) {
                    WhiteNoiseScreen(
                        scenes = wnScenes,
                        states = wnStates,
                        errors = wnErrors,
                        onToggle = whiteNoise::toggle,
                        onNext = whiteNoise::next,
                        onPrevious = whiteNoise::previous,
                        onModeClick = whiteNoise::cycleMode,
                        onVolume = { scene, volume -> whiteNoise.setVolume(scene.id, volume) },
                        onRetry = whiteNoise::retry,
                        onBack = { navController.popBackStack() }
                    )
                }

                composable(Routes.MEMO) {
                    val habits by vm.habits.collectAsStateWithLifecycleCompat()
                    val habitLogs by vm.habitLogs.collectAsStateWithLifecycleCompat()
                    val memos by vm.memos.collectAsStateWithLifecycleCompat()
                    val archivedHabits by vm.archivedHabits.collectAsStateWithLifecycleCompat()
                    MemoScreen(
                        habits = habits,
                        archivedHabits = archivedHabits,
                        logs = habitLogs,
                        memos = memos,
                        onToggleHabit = vm::toggleHabit,
                        onSetHabitArchived = { id, archived -> vm.setHabitArchived(id, archived) },
                        onOpenHabit = { navController.navigate(Routes.habit(it?.id ?: 0L)) },
                        onOpenMemo = { navController.navigate(Routes.memoEdit(it?.id ?: 0L)) },
                        onSetHabitsDone = { ids, epochDay, done ->
                            vm.setHabitsDone(ids, epochDay, done) { toast.show(it) }
                        },
                        onDeleteHabits = { ids -> vm.deleteHabits(ids) },
                        onDeleteHabit = { id -> vm.deleteHabit(id) },
                        onDeleteMemos = { ids -> vm.deleteMemos(ids) },
                        // 有 dock 时浮动操作条要让开 dock（与日程页一致），没有 dock 时贴底
                        bottomInset = if (showBars) 96.dp else 16.dp
                    )
                }

                composable(
                    route = Routes.MEMO_EDIT,
                    arguments = listOf(
                        navArgument("memoId") {
                            type = NavType.LongType
                            defaultValue = 0L
                        }
                    )
                ) { entry ->
                    val memoId = entry.arguments?.getLong("memoId") ?: 0L
                    val memos by vm.memos.collectAsStateWithLifecycleCompat()
                    MemoEditorScreen(
                        initial = memos.firstOrNull { it.id == memoId },
                        onSave = vm::saveMemo,
                        onDelete = vm::deleteMemo,
                        onBack = { navController.popBackStack() }
                    )
                }

                /*
                 * AI 助手页（隐藏页 / 可选底栏页）。
                 * - showBars 时输入区至少抬到 dock 上方；dock 不因键盘隐藏，键盘直接盖在 dock 上，
                 *   输入区随 IME 连续滑动，键盘降到底时自然停在 dock 顶部；
                 * - AI 不在底栏时，页内右下角给一个独立 +（新建对话）；
                 * - 从底部快捷输入带过来的文本在未配置 Key 时保留在输入框里。
                 */
                composable(Routes.AI) {
                    val aiScope = rememberCoroutineScope()
                    AiScreen(
                        runtime = aiRuntime,
                        tasks = tasks,
                        occurrences = taskOccurrences,
                        dockInset = if (showBars) AiLayout.DockInset else 0.dp,
                        // 没有 dock 可见时（AI 不在底栏，或从设置进入）给独立 +
                        standalonePlus = !showBars,
                        pendingPrompt = aiPendingPrompt,
                        onPendingPromptConsumed = { aiPendingPrompt = null },
                        onOpenTask = { ref ->
                            aiScope.launch {
                                val id = aiRuntime.localTaskId(ref)
                                if (id != null) {
                                    navController.navigate(Routes.detail(id))
                                } else {
                                    toast.show("这条日程已不可用")
                                }
                            }
                        },
                        onOpenList = { ref ->
                            aiScope.launch {
                                val id = aiRuntime.localListId(ref)
                                if (id != null) {
                                    vm.setScope(AgendaScope.List(id))
                                    navController.switchTab(Routes.AGENDA)
                                } else {
                                    toast.show("这个清单已不可用")
                                }
                            }
                        }
                    )
                }

                composable(
                    route = Routes.HABIT,
                    arguments = listOf(
                        navArgument("habitId") {
                            type = NavType.LongType
                            defaultValue = 0L
                        }
                    )
                ) { entry ->
                    val habitId = entry.arguments?.getLong("habitId") ?: 0L
                    val habits by vm.habits.collectAsStateWithLifecycleCompat()
                    val archivedHabits by vm.archivedHabits.collectAsStateWithLifecycleCompat()
                    HabitEditorScreen(
                        // 已停用的习惯也要能打开编辑/删除（M-U05-15），不能当成新建。
                        initial = habits.firstOrNull { it.id == habitId }
                            ?: archivedHabits.firstOrNull { it.id == habitId },
                        onSave = vm::saveHabit,
                        onDelete = vm::deleteHabit,
                        onBack = { navController.popBackStack() }
                    )
                }

                composable(Routes.SYNC_PAIRING) {
                    app.quipo.ui.settings.SyncPairingScreen(
                        onBack = { navController.popBackStack() }
                    )
                }

                composable(Routes.SYNC_OPTIONS) {
                    app.quipo.ui.settings.SyncOptionsScreen(
                        onBack = { navController.popBackStack() }
                    )
                }

                composable(Routes.REMINDER_SETTINGS) {
                    app.quipo.ui.settings.ReminderSettingsScreen(
                        onBack = { navController.popBackStack() }
                    )
                }

                composable(Routes.SETTINGS) {
                    SettingsScreen(
                        baseColorIndex = baseColorIndex,
                        themeMode = themeMode,
                        onThemeModeChange = { vm.setThemeMode(it) },
                        onBaseColorChange = { vm.setBaseColor(it) },
                        dockIds = dockIds.ifEmpty { defaultDockIds },
                        onDockChange = { vm.setDockItems(it) },
                        onOpenRoute = { route -> navController.navigate(route) },
                        onNewTask = { navController.navigate(Routes.edit(0L)) },
                        onOpenSyncPairing = { navController.navigate(Routes.SYNC_PAIRING) },
                    onOpenSyncOptions = { navController.navigate(Routes.SYNC_OPTIONS) },
                    onOpenReminders = { navController.navigate(Routes.REMINDER_SETTINGS) },
                        onNewHabit = { navController.navigate(Routes.habit(0L)) },
                        onOpenViewMode = { mode ->
                            vm.setViewMode(mode)
                            navController.navigate(Routes.MONTH)
                        },
                        onOpenCardStyle = { navController.navigate(Routes.CARD_STYLE) },
                        onOpenTimetable = { navController.navigate(Routes.TIMETABLE) },
                        onOpenTimetableSettings = { navController.navigate(Routes.TIMETABLE_SETTINGS) },
                        aiRuntime = aiRuntime,
                        onOpenAi = { navController.navigate(Routes.AI) },
                        onNotify = { toast.show(it) },
                        onRestored = { vm.onBackupRestored() },
                        onBack = { navController.popBackStack() }
                    )
                }

                composable(Routes.CARD_STYLE) {
                    CardStyleScreen(
                        current = cardGlow,
                        onChange = { vm.setCardGlow(it) },
                        onBack = { navController.popBackStack() }
                    )
                }

                composable(Routes.TIMETABLE) {
                    val timetable by vm.timetable.collectAsStateWithLifecycleCompat()
                    val courses by vm.courses.collectAsStateWithLifecycleCompat()
                    val undoCourse by vm.undoCourse.collectAsStateWithLifecycleCompat()
                    TimetableScreen(
                        settings = timetable,
                        courses = courses,
                        initialWeek = timetable.weekOf(today),
                        onOpenSettings = { navController.navigate(Routes.TIMETABLE_SETTINGS) },
                        onEditCourse = { courseId, day, period ->
                            navController.navigate(Routes.courseEdit(courseId, day, period))
                        },
                        undoCourseName = undoCourse?.name,
                        onUndoDelete = { vm.undoDeleteCourse() },
                        onDismissUndo = { vm.clearUndoCourse() }
                    )
                }

                composable(Routes.TIMETABLE_SETTINGS) {
                    val timetable by vm.timetable.collectAsStateWithLifecycleCompat()
                    val remoteNotice by vm.remoteTimetableApplied.collectAsStateWithLifecycleCompat()
                    val timetableError by vm.timetableError.collectAsStateWithLifecycleCompat()
                    TimetableSettingsScreen(
                        settings = timetable,
                        onChange = { vm.updateTimetable(it) },
                        onOpenPeriods = { navController.navigate(Routes.TIMETABLE_PERIODS) },
                        onOpenArchives = { navController.navigate(Routes.TIMETABLE_ARCHIVES) },
                        // ui-b 的归档确认弹窗会传入 onDone：失败时保留课程并提示，成功才刷新
                        onReset = { done -> vm.archiveAndReset(done) },
                        remoteNotice = remoteNotice,
                        onDismissRemoteNotice = { vm.dismissRemoteTimetableNotice() },
                        errorMessage = timetableError,
                        onBack = { navController.popBackStack() }
                    )
                }

                composable(Routes.TIMETABLE_ARCHIVES) {
                    val archives by vm.archives.collectAsStateWithLifecycleCompat()
                    TimetableArchiveListScreen(
                        archives = archives,
                        onOpen = { navController.navigate(Routes.archiveDetail(it)) },
                        onDelete = { vm.deleteArchive(it) },
                        onBack = { navController.popBackStack() }
                    )
                }

                composable(
                    route = Routes.ARCHIVE_DETAIL,
                    arguments = listOf(navArgument("archiveId") { type = NavType.LongType })
                ) { entry ->
                    val archiveId = entry.arguments?.getLong("archiveId") ?: 0L
                    val archives by vm.archives.collectAsStateWithLifecycleCompat()
                    TimetableArchiveDetailScreen(
                        archive = archives.firstOrNull { it.id == archiveId },
                        onBack = { navController.popBackStack() }
                    )
                }

                composable(Routes.TIMETABLE_PERIODS) {
                    val timetable by vm.timetable.collectAsStateWithLifecycleCompat()
                    val timetableError by vm.timetableError.collectAsStateWithLifecycleCompat()
                    PeriodSettingsScreen(
                        settings = timetable,
                        onChange = { vm.updateTimetable(it) },
                        errorMessage = timetableError,
                        onBack = { navController.popBackStack() }
                    )
                }

                composable(
                    route = Routes.COURSE_EDIT,
                    arguments = listOf(
                        navArgument("courseId") { type = NavType.LongType },
                        navArgument("weekday") { type = NavType.IntType },
                        navArgument("period") { type = NavType.IntType }
                    )
                ) { entry ->
                    val courseId = entry.arguments?.getLong("courseId") ?: 0L
                    val weekday = entry.arguments?.getInt("weekday") ?: 1
                    val period = entry.arguments?.getInt("period") ?: 1
                    val courses by vm.courses.collectAsStateWithLifecycleCompat()
                    val timetable by vm.timetable.collectAsStateWithLifecycleCompat()
                    val existing = courses.firstOrNull { it.id == courseId }
                    CourseEditorScreen(
                        existing = existing,
                        defaultWeekday = weekday,
                        defaultStartPeriod = period,
                        periodCount = timetable.periodCount,
                        totalWeeks = timetable.totalWeeks,
                        allCourses = courses,
                        showWeekends = timetable.showWeekends,
                        onRequestShowWeekends = {
                            vm.updateTimetable(timetable.copy(showWeekends = true))
                        },
                        onSave = { course ->
                            vm.saveCourse(course) { navController.popBackStack() }
                        },
                        onDelete = { course ->
                            vm.deleteCourse(course.id) { navController.popBackStack() }
                        },
                        onBack = { navController.popBackStack() }
                    )
                }

                composable(
                    route = Routes.DETAIL,
                    arguments = listOf(navArgument("taskId") { type = NavType.LongType })
                ) { entry ->
                    val taskId = entry.arguments?.getLong("taskId") ?: 0L
                    val task = tasks.firstOrNull { it.id == taskId }

                    if (task == null) {
                        /*
                         * 通知冷启动直接进详情时，tasks 可能还没加载完（ready=false）：
                         * 这时不能把「还没加载到」当成「任务已删除」立刻 pop，否则冷启动进详情
                         * 会闪一下就被弹回列表。未 ready 只转圈等待；ready 后再留一点宽限
                         * （tasks 与 ready 的先后竞态），确认确实找不到才退回列表。
                         */
                        LaunchedEffect(taskId, ready, tasks) {
                            if (!ready) return@LaunchedEffect
                            // tasks 来自 WhileSubscribed(5s) 的 stateIn，可能比 ready 晚几帧到达；
                            // 留 300ms 宽限，期间 tasks 一旦更新（key 变化）本 effect 会被取消重来
                            kotlinx.coroutines.delay(300)
                            if (tasks.none { it.id == taskId }) navController.popBackStack()
                        }
                        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                            CircularProgressIndicator()
                        }
                    } else {
                        val subtaskFlow = remember(taskId) { vm.subtasksOf(taskId) }
                        val subtasks by subtaskFlow.collectAsState(initial = emptyList())
                        val contributions by vm.contributionList.collectAsStateWithLifecycleCompat()

                        TaskDetailScreen(
                            task = task,
                            subtasks = subtasks,
                            focusPomodoroCount = contributions
                                .filter { it.taskUuid == task.uuid }
                                .sumOf { it.count },
                            occurrences = taskOccurrences.filter { it.taskId == taskId },
                            onStopRepeat = {
                                vm.stopRepeat(task) { result ->
                                    toast.show(RepeatFormat.stopRepeatToastText(result?.skipped))
                                }
                            },
                            onBack = { navController.popBackStack() },
                            onEdit = { navController.navigate(Routes.edit(taskId)) },
                            onDelete = {
                                vm.deleteTask(task)
                                navController.popBackStack()
                            },
                            onToggleDone = { vm.toggleDone(task) },
                            onStartPomodoro = {
                                vm.selectPomodoroTask(task.id)
                                navController.switchTab(Routes.POMODORO)
                            },
                            onAddSubtask = { vm.addSubtask(taskId, it, subtasks.size) },
                            onToggleSubtask = vm::toggleSubtask,
                            onDeleteSubtask = vm::deleteSubtask
                        )
                    }
                }

                composable(
                    route = Routes.EDIT,
                    arguments = listOf(
                        navArgument("taskId") {
                            type = NavType.LongType
                            defaultValue = 0L
                        },
                        navArgument("date") {
                            type = NavType.StringType
                            defaultValue = ""
                        }
                    )
                ) { entry ->
                    val taskId = entry.arguments?.getLong("taskId") ?: 0L
                    // 新建时的目标日期（月视图选中日 / 我的一天所看日期）；编辑已有任务为空 → null，不覆盖原 due
                    val targetDate = Routes.parseDateArg(entry.arguments?.getString("date"))
                    val existing = if (taskId == 0L) null else tasks.firstOrNull { it.id == taskId }

                    if (taskId != 0L && !ready) {
                        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                            CircularProgressIndicator()
                        }
                    } else {
                        TaskEditScreen(
                            task = existing,
                            lists = lists,
                            repeatInfo = existing?.let { repeatCardInfo[it.id] } ?: RepeatCardInfo.EMPTY,
                            targetDate = targetDate,
                            defaultList = when (val s = scope) {
                                is AgendaScope.List -> lists.firstOrNull { it.id == s.listId }
                                // 我的一天 / 全部：默认不归属任何清单（= 无清单）。
                                // 之前这里取"默认"或"第一个清单"，导致从清单页退回来后会沿用上一个清单
                                else -> null
                            },
                            onBack = { navController.popBackStack() },
                            onSave = { updated ->
                                // 关闭重复开关 = 停止重复：核心 save 会保留最早 PENDING、跳过积压、保留历史。
                                vm.saveTask(
                                    task = updated,
                                    onSaved = { navController.popBackStack() },
                                    onError = { message -> toast.show(message) },
                                    // 与详情页一致：提示实际跳过的未完成期数（0 时只提示已停止）。
                                    onStopped = { skipped ->
                                        toast.show(RepeatFormat.stopRepeatToastText(skipped))
                                    }
                                )
                            }
                        )
                    }
                }

                // 时间轴上「⋯」的二级页面：这一段同时进行的日程 + 这天其余安排
                composable(
                    route = Routes.TIMELINE_DAY,
                    arguments = listOf(
                        navArgument("date") { type = NavType.StringType },
                        navArgument("from") { type = NavType.IntType },
                        navArgument("to") { type = NavType.IntType }
                    )
                ) { entry ->
                    val date = runCatching {
                        java.time.LocalDate.parse(entry.arguments?.getString("date"))
                    }.getOrNull() ?: today
                    app.quipo.ui.month.TimelineOverflowScreen(
                        date = date,
                        fromMinute = entry.arguments?.getInt("from") ?: 0,
                        toMinute = entry.arguments?.getInt("to") ?: 60,
                        tasks = tasks,
                        lists = lists,
                        glowStyle = cardGlow,
                        onOpen = { navController.navigate(Routes.detail(it)) },
                        onToggleDone = vm::toggleDone,
                        onBack = { navController.popBackStack() }
                    )
                }
            }

            // 备忘被移出底栏、又是从设置等二级页进入时，底栏整行不显示：
            // 这时给备忘页单独补一个右下角 +（外形与底栏旁的 AddTaskButton 完全一致）。
            val memoStandaloneFab =
                currentRoute == Routes.MEMO && dockTabs.none { it.key == Routes.MEMO }
            if (memoStandaloneFab) {
                AddTaskButton(
                    onClick = { navController.navigate(Routes.habit(0L)) },
                    contentDescription = "新建习惯",
                    modifier = Modifier
                        .align(Alignment.BottomEnd)
                        .navigationBarsPadding()
                        .padding(end = 16.dp, bottom = 16.dp)
                )
            }

            /*
             * 快捷输入打开时铺一层**全屏透明捕获层**（无任何视觉遮罩）：
             * 轻点页面其它地方先让输入框失焦并收起、恢复 dock，不会触发下面的控件。
             * 输入条与发送按钮在它之后绘制，仍然可以正常点击。
             */
            if (aiQuickOpen) {
                Box(
                    Modifier
                        .fillMaxSize()
                        .clickable(
                            interactionSource = remember { MutableInteractionSource() },
                            indication = null
                        ) { closeQuickInput() }
                )
            }

            // dock 常驻（AI 页也一样）：键盘盖在 dock 上，收起时 dock 自然露出，不做布尔切换
            if (showBars) {
                // 底部一行：dock + 新建按钮；在 dock 上向右拖会合并成通栏 AI 输入框。
                DockWithAiQuickBar(
                    tabs = dockTabs,
                    currentKey = currentRoute ?: Routes.AGENDA,
                    onSelect = { navController.selectDockTab(it) },
                    // + 号跟着当前页面走：备忘 → 新建习惯；课表 → 新建课程；番茄钟 → 置灰
                    plusEnabled = currentRoute != Routes.POMODORO,
                    plusDescription = when (currentRoute) {
                        Routes.TIMETABLE -> "新建课程"
                        Routes.MEMO -> "新建习惯"
                        Routes.AI -> "新建对话"
                        else -> "新建日程"
                    },
                    onPlus = {
                        when (currentRoute) {
                            Routes.MEMO -> navController.navigate(Routes.habit(0L))
                            Routes.TIMETABLE -> {
                                // 默认落在今天、第 1 节；周几取 1..7，和课程表的 weekday 一致
                                val weekday = today.dayOfWeek.value
                                // 周末列隐藏时，+ 落在周六/日要自动打开周末显示并提示，不能静默建不可见的课
                                val current = vm.timetable.value
                                if (app.quipo.domain.TimetableWire.shouldAutoShowWeekends(
                                        weekday, current.showWeekends
                                    )
                                ) {
                                    vm.updateTimetable(current.copy(showWeekends = true))
                                    android.widget.Toast.makeText(
                                        appContext,
                                        "已打开周末显示（今天是周末）",
                                        android.widget.Toast.LENGTH_SHORT
                                    ).show()
                                }
                                navController.navigate(Routes.courseEdit(0L, weekday, 1))
                            }
                            // AI 页的 + = 新对话
                            Routes.AI -> aiRuntime.newSession()
                            // 月视图右下角 + 落到月历当前选中日（与空状态「给这天加一件事」一致）
                            Routes.MONTH -> navController.navigate(Routes.edit(0L, monthDate))
                            // 日程页右下角 + 与空状态 + 语义一致：在「我的一天」查看某天时带上当前日期；
                            // 全部 / 清单等其它入口不传日期（今天下一个整点）
                            else -> navController.navigate(
                                Routes.edit(
                                    0L,
                                    date = myDayDate.takeIf {
                                        currentRoute == Routes.AGENDA && scope is AgendaScope.MyDay
                                    }
                                )
                            )
                        }
                    },
                    quickEnabled = currentRoute != Routes.AI,
                    open = aiQuickOpen,
                    onOpenChange = { open ->
                        if (open) {
                            aiQuickOpen = true
                        } else {
                            closeQuickInput()
                        }
                    },
                    text = aiQuickText,
                    onTextChange = { aiQuickText = it },
                    onAiSend = { text ->
                        if (text.isNotEmpty()) {
                            if (aiRuntime.state.value.hasApiKey) {
                                aiRuntime.newSessionAndSend(text)
                                aiPendingPrompt = null
                            } else {
                                // 还没配置 Key：进 AI 页显示配置卡，文本留在输入框里
                                aiPendingPrompt = text
                            }
                            if (dockTabs.any { it.key == Routes.AI }) {
                                navController.switchTab(Routes.AI)
                            } else {
                                navController.navigate(Routes.AI)
                            }
                            closeQuickInput()
                        }
                    },
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                )
            }
            // 操作气泡（已加入/移出/删除/批量操作）：挂在悬浮 dock 上方，紧凑灰底白字
            ToastBubbleHost(
                state = toast,
                modifier = Modifier
                    .fillMaxSize()
                    .navigationBarsPadding()
                    .padding(
                        // 右下角有独立 + 时把气泡抬高，别被按钮压住
                        bottom = when {
                            showBars -> 96.dp
                            memoStandaloneFab -> 84.dp
                            currentRoute == Routes.AI -> 84.dp
                            else -> 24.dp
                        }
                    )
            )

            // 全局撤销条：删除（回收站）与批量完成/移清单/移象限共用；不只挂在日程页。
            undoOffer?.let { offer ->
                Surface(
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .navigationBarsPadding()
                        .padding(
                            start = 16.dp,
                            end = 16.dp,
                            // 让开下方的 Toast 气泡
                            bottom = (if (showBars) 96.dp else 24.dp) + 52.dp
                        ),
                    shape = RoundedCornerShape(16.dp),
                    color = MaterialTheme.colorScheme.inverseSurface,
                    tonalElevation = 3.dp
                ) {
                    Row(
                        Modifier.padding(horizontal = 12.dp, vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = offer.label,
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.inverseOnSurface
                        )
                        Spacer(Modifier.weight(1f))
                        TextButton(onClick = { vm.undo { message -> toast.show(message) } }) {
                            Text("撤销")
                        }
                        TextButton(onClick = { vm.dismissUndo() }) { Text("关闭") }
                    }
                }
            }

            // 完成逾期重复任务后的积压询问：等完成动作落盘后才由 VM 置位。
            // dismiss / 返回键 = 暂不跳过；「全部跳过」只把其余逾期项标 SKIPPED，不记完成。
            backlogPrompt?.let { prompt ->
                AlertDialog(
                    onDismissRequest = { vm.keepRepeatBacklog() },
                    title = { Text("还有逾期未完成") },
                    text = { Text(RepeatFormat.backlogPromptText(prompt.overdueOthers)) },
                    confirmButton = {
                        TextButton(onClick = { vm.skipRepeatBacklog() }) { Text("全部跳过") }
                    },
                    dismissButton = {
                        TextButton(onClick = { vm.keepRepeatBacklog() }) { Text("暂不跳过") }
                    }
                )
            }
        }
        }
    }
}

private fun NavHostController.switchTab(route: String) {
    navigate(route) {
        popUpTo(graph.findStartDestination().id) { saveState = true }
        launchSingleTop = true
        restoreState = true
    }
}

/**
 * dock 主导航点击：先把当前嵌套页（详情/编辑/搜索…）归一到所属 tab 根页，再切 tab。
 *
 * 归一用 popBackStack（不 saveState），所以详情不会留在该 tab 的保存栈里，
 * 从详情进番茄再点 dock「日程」会回到日程主页；其它 tab 的根页/滚动等保存状态仍由
 * [switchTab] 的 restoreState 恢复。非 dock 入口（如详情里的「开始专注」）仍直接
 * [switchTab]，不销毁详情自己的返回栈。
 */
@SuppressLint("RestrictedApi") // Navigation 2.8.5 没有公开的整栈路由读取入口；升级该依赖时需复核
private fun NavHostController.selectDockTab(route: String) {
    // 切换前：当前若在所属 tab 的嵌套页（详情/编辑/搜索…），先弹回根页且不 saveState，
    // 避免把详情留在该 tab 的保存栈里。
    val routes = currentBackStack.value.mapNotNull { it.destination.route }
    dockRootPopTarget(routes, allDockTabs.map { it.key })?.let { owner ->
        popBackStack(owner, inclusive = false)
    }
    switchTab(route)
    // 切换后：目标 tab 可能恢复了上次保存的嵌套页（例如从详情进番茄后，日程 tab 存着详情）。
    // dock 语义是回到该 tab 根页：只弹根页之上的内容，根页本身和滚动等状态保留。
    popBackStack(route, inclusive = false)
}

/**
 * 只请求一次通知权限。拒绝也不阻塞使用，只是收不到提醒。
 */
@Composable
private fun NotificationPermissionEffect() {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return

    val context = LocalContext.current
    val launcher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { }

    LaunchedEffect(Unit) {
        val granted = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.POST_NOTIFICATIONS
        ) == PackageManager.PERMISSION_GRANTED
        val alreadyAsked = app.quipo.data.SettingsPrefs.notifAsked(context)
        if (!granted && !alreadyAsked) {
            app.quipo.data.SettingsPrefs.setNotifAsked(context)
            launcher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }
}
