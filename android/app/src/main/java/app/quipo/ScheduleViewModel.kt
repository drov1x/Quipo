package app.quipo

import android.app.Application
import android.os.SystemClock
import android.util.Log
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import androidx.room.withTransaction
import app.quipo.data.AppDatabase
import app.quipo.data.BatchUndoSnapshot
import app.quipo.data.BatchDoneResult
import app.quipo.data.PomodoroPrefs
import app.quipo.data.SettingsPrefs
import app.quipo.data.AppearancePrefs
import app.quipo.data.PomodoroSession
import app.quipo.data.Promotion
import app.quipo.data.MyDayDismiss
import app.quipo.domain.TimetableCodec
import app.quipo.domain.TimetableSettings
import app.quipo.domain.TimetableWire
import app.quipo.domain.DateLabels
import app.quipo.data.TimetableArchive
import app.quipo.data.TimetablePrefs
import app.quipo.data.Course
import app.quipo.data.Habit
import app.quipo.data.HabitLog
import app.quipo.data.Subtask
import app.quipo.data.Task
import app.quipo.data.TaskList
import app.quipo.data.TaskOccurrence
import app.quipo.data.TaskRepository
import app.quipo.data.TrashEntry
import app.quipo.data.TrashRestoreResult
import app.quipo.data.RepeatBacklogAction
import app.quipo.data.RepeatRule
import app.quipo.data.RepeatStopResult
import app.quipo.ui.sanitizeDockItems
import app.quipo.domain.AgendaScope
import app.quipo.domain.PomodoroAutoPause
import app.quipo.domain.PomodoroLogic
import app.quipo.domain.PomodoroPhase
import app.quipo.domain.PomodoroState
import app.quipo.domain.stats.FocusSnapshot
import app.quipo.domain.stats.StatsSnapshot
import app.quipo.domain.stats.computeFocusStats
import app.quipo.domain.stats.computeStats
import kotlinx.coroutines.flow.map
import app.quipo.domain.stats.computePomodoroStats
import app.quipo.domain.stats.focusSnapshotFrom
import app.quipo.domain.stats.toStatsContribution
import app.quipo.domain.stats.PomodoroContributionIds
import app.quipo.domain.stats.PomodoroContribution
import app.quipo.data.PomodoroContributionMigrator
import app.quipo.domain.Today
import app.quipo.domain.isCheckableOn
import app.quipo.domain.markdown.memoTitleError
import app.quipo.domain.markdown.memoDisplayTitle
import app.quipo.notify.ReminderScheduler
import app.quipo.notify.NotificationChannels
import app.quipo.notify.ReminderCatchUp
import app.quipo.notify.PomodoroRunStore
import app.quipo.notify.PomodoroAlarmHandler
import app.quipo.notify.PomodoroCountdownService
import app.quipo.notify.PomodoroNoticeController
import app.quipo.widget.PomodoroWidgetState
import app.quipo.widget.WidgetUpdater
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.withContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import java.time.LocalDate
import java.time.ZoneId

/** 清单数超过这个值后，允许清单之间颜色重复。 */
private val MAX_UNIQUE_LIST_COLORS = app.quipo.ui.theme.ListPalette.size - 1

/** 番茄钟常驻服务启动失败后的重试间隔（避免后台限制时每秒重复尝试）。 */
private const val POMODORO_NOTICE_RETRY_MS = 5_000L

/** 番茄落库失败重试时的日志限流间隔：连续失败每秒重试，日志不能刷屏。 */
private const val POMODORO_RECORD_FAILURE_LOG_MS = 10_000L

/** 统计跨零点重算的间隔（与旧根节点 60s `statsTick` 一致）。 */
private const val STATS_TICK_MS = 60_000L

/** 番茄钟运行中每隔多少秒刷新一次番茄小组件（只刷这一个，给进度环用；倒计时数字由 Chronometer 自己走）。 */
private const val POMODORO_WIDGET_REFRESH_SECONDS = 10

/** 统计计算的全部输入；打包成一个对象避免 combine 超过 5 个参数时要层层嵌套。 */
private data class StatsInputs(
    val tasks: List<Task>,
    val habits: List<Habit>,
    val habitLogs: List<HabitLog>,
    val sessions: List<PomodoroSession>,
    val courses: List<Course>,
    val timetable: TimetableSettings,
    val occurrences: List<TaskOccurrence>
)

/** 批量操作给 UI 的真实结果：只有 Success 才允许弹成功提示。 */
sealed interface BatchFeedback {
    val message: String

    data class Success(override val message: String) : BatchFeedback
    data class Failure(override val message: String) : BatchFeedback
}

/**
 * 「完成重复任务后还有积压」的弹窗状态。
 *
 * 单条完成（任务行勾选/详情）且 [overdueOthers] > 0 时由 ViewModel 设置；
 * 通知栏、批量完成、AI 等无弹窗入口不会设置它。UI 在根层集中显示，
 * 调 [ScheduleViewModel.keepRepeatBacklog] / [ScheduleViewModel.skipRepeatBacklog] 关闭。
 */
data class RepeatBacklogPrompt(
    val taskId: Long,
    val taskTitle: String,
    val overdueOthers: Int
)

/**
 * 一次可撤销的批量操作。
 *
 * 删除类走本机回收站（[trashIds]）；完成/移清单/移象限走内存快照（[batch]），
 * 恢复时把任务行与 occurrence 写回原值。只保留最近一次，8 秒后自动失效（与 Desktop 的单步撤销一致）。
 */
data class UndoOffer(
    val label: String,
    val trashIds: List<Long> = emptyList(),
    val batch: BatchUndoSnapshot? = null,
    /** 备忘/习惯删除的恢复动作：一次调用整体恢复，成功后由同步管线重新打 HLC。 */
    val memoRestore: (suspend () -> Unit)? = null
)

/**
 * 全 App 共用一个 ViewModel：数据量是个人级别的（几百条），一次性拿全量简单可靠，
 * 各个页面按需过滤即可，不必为每个页面单独写查询。
 */
class ScheduleViewModel(app: Application) : AndroidViewModel(app) {

    private val db = AppDatabase.get(app)
    private val dao = db.taskDao()
    private val repo = TaskRepository(dao, db)
    private val habitDao = db.habitDao()

    /**
     * 主屏幕小组件刷新：只给已添加的 widget 发更新广播，不读库、不阻塞。
     * 任务增删改/完成状态变化后统一调用；同步入站、备份恢复、番茄钟状态在各自落点也会调。
     *
     * 番茄钟小组件需要「已暂停」这种只存在于进程内的状态（RunStore 暂停时会清空快照），
     * 所以先把当前番茄状态写进进程内快照，再发广播；不参与任何计时/闹钟逻辑。
     */
    private fun refreshWidgets() {
        publishPomodoroSnapshot()
        WidgetUpdater.refreshAll(getApplication())
    }

    /** 把进程内番茄状态写给 widget（暂停态只存在于进程内，RunStore 暂停时会清空快照）。 */
    private fun publishPomodoroSnapshot() {
        val pomodoro = _pomodoro.value
        PomodoroWidgetState.update(
            phase = pomodoro.phase,
            running = pomodoro.running,
            remainingSeconds = pomodoro.remainingSeconds,
            taskId = pomodoro.taskId
        )
    }

    /** 运行中的节流刷新：只重画番茄 widget 的进度环，不惊动其它三个 widget。 */
    private fun refreshPomodoroWidget() {
        publishPomodoroSnapshot()
        WidgetUpdater.refreshPomodoro(getApplication())
    }

    val tasks: StateFlow<List<Task>> = repo.tasks.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000),
        initialValue = emptyList()
    )

    /** 全部重复日程 occurrence（统计 / AI / UI 可订阅）。 */
    val taskOccurrences: StateFlow<List<TaskOccurrence>> = repo.occurrences.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000),
        initialValue = emptyList()
    )

    val lists: StateFlow<List<TaskList>> = repo.lists.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000),
        initialValue = emptyList()
    )

    // ---------- 备忘：习惯 / 打卡 / 备忘录 ----------

    val habits: StateFlow<List<app.quipo.data.Habit>> =
        habitDao.observeHabits().stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5_000),
            initialValue = emptyList()
        )

    val archivedHabits: StateFlow<List<app.quipo.data.Habit>> =
        habitDao.observeArchivedHabits().stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5_000),
            initialValue = emptyList()
        )

    val habitLogs: StateFlow<List<app.quipo.data.HabitLog>> =
        habitDao.observeLogs().stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5_000),
            initialValue = emptyList()
        )

    val memos: StateFlow<List<app.quipo.data.Memo>> =
        habitDao.observeMemos().stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5_000),
            initialValue = emptyList()
        )

    /**
     * 统计用的番茄记录：**由同步贡献派生**（F04，`tmp/F04-stats-sync-design.md` §5）。
     *
     * 原始 `pomodoro_sessions` 只用于备份/追溯，不再进任何统计；这里投影成旧模型只是为了
     * 复用现有纯函数（指标口径不变）。`taskUuid` 用当前任务表解析，悬空任务为 null。
     */
    val sessions: StateFlow<List<PomodoroSession>> = combine(
        dao.observeContributions(), tasks
    ) { contributions, taskList ->
        val idByUuid = taskList.associate { it.uuid to it.id }
        contributions.map { c ->
            PomodoroSession(
                taskId = c.taskUuid?.let { idByUuid[it] },
                startedAt = c.startedAt,
                minutes = c.minutes,
                runToken = null
            )
        }
    }
        .flowOn(Dispatchers.Default)
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5_000),
            initialValue = emptyList()
        )

    /** 同步贡献（统计唯一来源）。 */
    val contributionList: StateFlow<List<PomodoroContribution>> = dao.observeContributions()
        .map { rows -> rows.map { it.toStatsContribution() } }
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5_000),
            initialValue = emptyList()
        )

    /**
     * 已删除任务的 uuid（同步墓碑）。
     *
     * `sync_tombstone` 不是 Room 实体，只能原生查询；任务表变化时重查一次，
     * 足够让统计页把「原日程已删除」与「日程未同步」分开。
     */
    val deletedTaskUuids: StateFlow<Set<String>> = tasks
        .map { withContext(Dispatchers.IO) { repo.taskTombstoneUuids() } }
        .distinctUntilChanged()
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5_000),
            initialValue = emptySet()
        )

    fun saveHabit(habit: app.quipo.data.Habit) = viewModelScope.launch {
        // 新写入/编辑只接受 0/1 重复类型与 1..90 间隔；备注 trim 后 ≤1000 码点。
        if (habit.repeatType != Habit.REPEAT_WEEKLY && habit.repeatType != Habit.REPEAT_INTERVAL) return@launch
        if (habit.intervalDays !in 1..90) return@launch
        val note = habit.note.trim()
        if (note.codePointCount(0, note.length) > 1000) return@launch
        if (note.any { it != '\n' && it != '\t' && it.isISOControl() }) return@launch
        habitDao.upsert(habit.copy(note = note))
        ReminderScheduler.reconcileAsync(getApplication())
    }

    fun deleteHabit(id: Long) = viewModelScope.launch {
        val habit = habitDao.findHabit(id)
        val logs = habitDao.logsOf(id)
        // 单事务：习惯 + 全部日志一起删，避免半删除。
        AppDatabase.get(getApplication()).withTransaction {
            habitDao.deleteLogsOf(id)
            habitDao.deleteHabit(id)
        }
        if (habit != null) {
            offerUndo(UndoOffer("已删除习惯「${habit.name}」", memoRestore = {
                restoreHabitUndo(AppDatabase.get(getApplication()), habitDao, listOf(habit), logs)
            }))
        }
        ReminderScheduler.reconcileAsync(getApplication())
    }

    /**
     * 显式目标状态打卡/取消（幂等）：不做读后翻转，同目标重复请求结果一致。
     * 只有未停用、start<=date<=today 且当天应做才允许。
     */
    fun setHabitDone(habitId: Long, epochDay: Long, done: Boolean) = viewModelScope.launch {
        val habit = habitDao.findHabit(habitId) ?: return@launch
        val date = LocalDate.ofEpochDay(epochDay)
        if (!habit.isCheckableOn(date, Today.today.value)) return@launch
        if (done) habitDao.addLog(HabitLog(habitId, epochDay)) else habitDao.removeLog(habitId, epochDay)
        ReminderScheduler.reconcileAsync(getApplication())
    }

    /** 兼容旧调用：按当前状态给出显式目标，再走 [setHabitDone]。 */
    fun toggleHabit(habitId: Long, epochDay: Long) = viewModelScope.launch {
        val done = habitLogs.value.any { it.habitId == habitId && it.epochDay == epochDay }
        val habit = habitDao.findHabit(habitId) ?: return@launch
        val date = LocalDate.ofEpochDay(epochDay)
        if (!habit.isCheckableOn(date, Today.today.value)) return@launch
        if (done) habitDao.removeLog(habitId, epochDay) else habitDao.addLog(HabitLog(habitId, epochDay))
        ReminderScheduler.reconcileAsync(getApplication())
    }

    /** 停用/启用：保留全部日志，只切 archived。 */
    fun setHabitArchived(habitId: Long, archived: Boolean) = viewModelScope.launch {
        val habit = habitDao.findHabit(habitId) ?: return@launch
        habitDao.upsert(habit.copy(archived = archived))
        ReminderScheduler.reconcileAsync(getApplication())
    }

    /** 清空全部备忘数据（习惯 / 打卡 / 备忘录）。 */
    fun clearMemoData() = viewModelScope.launch {
        habitDao.clearLogs()
        habitDao.clearHabits()
        habitDao.clearMemos()
        ReminderScheduler.reconcileAsync(getApplication())
    }

    fun saveMemo(memo: app.quipo.data.Memo) = viewModelScope.launch {
        if (memo.text.isBlank()) return@launch
        val title = memo.title.trim()
        if (memoTitleError(title) != null) return@launch
        habitDao.upsertMemo(memo.copy(title = title))
        ReminderScheduler.reconcileAsync(getApplication())
    }

    fun deleteMemo(id: Long) = viewModelScope.launch {
        val memo = habitDao.findMemo(id)
        habitDao.deleteMemo(id)
        if (memo != null) {
            offerUndo(
                UndoOffer(
                    "已删除备忘「${memoDisplayTitle(memo.title, memo.text).ifEmpty { "无标题" }}」",
                    memoRestore = { restoreMemoUndo(AppDatabase.get(getApplication()), habitDao, listOf(memo)) }
                )
            )
        }
        ReminderScheduler.reconcileAsync(getApplication())
    }

    // ---------- 备忘多选批量操作（整批一个事务，提醒只对账一次） ----------

    /** 批量删除习惯：与单条 [deleteHabit] 等价，连带删除这些习惯的全部打卡记录。 */
    fun deleteHabits(ids: Collection<Long>) = viewModelScope.launch {
        val list = ids.distinct()
        if (list.isEmpty()) return@launch
        val habits = list.mapNotNull { habitDao.findHabit(it) }
        val logs = habitDao.logsOfHabits(list)
        AppDatabase.get(getApplication()).withTransaction {
            habitDao.deleteLogsOfHabits(list)
            habitDao.deleteHabits(list)
        }
        if (habits.isNotEmpty()) {
            offerUndo(UndoOffer("已删除 ${habits.size} 个习惯", memoRestore = {
                restoreHabitUndo(AppDatabase.get(getApplication()), habitDao, habits, logs)
            }))
        }
        ReminderScheduler.reconcileAsync(getApplication())
    }

    /**
     * 批量打卡 / 取消打卡：等价于对每个习惯调 [toggleHabit] 的最终语义，
     * 但完成态由界面显式给出（选中项在当前日期是否已全部打卡），不再逐个查库判断。
     */
    fun setHabitsDone(
        ids: Collection<Long>,
        epochDay: Long,
        done: Boolean,
        onResult: (String) -> Unit = {}
    ) = viewModelScope.launch {
        val list = ids.distinct()
        if (list.isEmpty()) return@launch
        val date = LocalDate.ofEpochDay(epochDay)
        val today = Today.today.value
        val allowed = list.filter { id ->
            habitDao.findHabit(id)?.isCheckableOn(date, today) == true
        }
        if (allowed.isEmpty()) {
            onResult("没有可操作的项：所选习惯在该日期不可打卡")
            return@launch
        }
        AppDatabase.get(getApplication()).withTransaction {
            if (done) {
                habitDao.addLogs(allowed.map { app.quipo.data.HabitLog(it, epochDay) })
            } else {
                habitDao.removeLogs(allowed, epochDay)
            }
        }
        val skipped = list.size - allowed.size
        onResult(
            (if (done) "已打卡 ${allowed.size} 项" else "已取消 ${allowed.size} 项") +
                if (skipped > 0) "，跳过 $skipped 项（不可打卡）" else ""
        )
        ReminderScheduler.reconcileAsync(getApplication())
    }

    /** 批量删除备忘录：与单条 [deleteMemo] 等价。 */
    fun deleteMemos(ids: Collection<Long>) = viewModelScope.launch {
        val list = ids.distinct()
        if (list.isEmpty()) return@launch
        val memos = list.mapNotNull { habitDao.findMemo(it) }
        AppDatabase.get(getApplication()).withTransaction {
            habitDao.deleteMemos(list)
        }
        if (memos.isNotEmpty()) {
            offerUndo(UndoOffer("已删除 ${memos.size} 条备忘", memoRestore = {
                restoreMemoUndo(AppDatabase.get(getApplication()), habitDao, memos)
            }))
        }
        ReminderScheduler.reconcileAsync(getApplication())
    }

    val promotions: StateFlow<List<Promotion>> = repo.promotions.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000),
        initialValue = emptyList()
    )

    /** 被「移出我的一天」的日程（持久标记，直到重新拉进来/改期/完成）。 */
    val dismissed: StateFlow<List<MyDayDismiss>> = repo.dismissed.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000),
        initialValue = emptyList()
    )

    val courses: StateFlow<List<Course>> = repo.courses.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000),
        initialValue = emptyList()
    )

    /** 课表设置（周次、节次时间等）。 */
    private val _timetable = MutableStateFlow(TimetablePrefs.load(app))
    val timetable: StateFlow<TimetableSettings> = _timetable

    /** 设置被另一台设备（同步/备份恢复）替换时的一次性提示；关闭后不持久恢复。 */
    private val _remoteTimetableApplied = MutableStateFlow(false)
    val remoteTimetableApplied: StateFlow<Boolean> = _remoteTimetableApplied

    private var seenExternalGeneration = TimetablePrefs.externalGeneration

    /**
     * 课表设置也会被非 ViewModel 路径改写（AI 工具的 timetable_update 直接写 TimetablePrefs）：
     * 监听门面把外部修改同步回 [_timetable]，避免课表页显示旧值、用户再编辑时覆盖。
     * 只有 [TimetablePrefs.onExternalChanged] 递增的代际才算“远端替换”，用于一次性提示。
     */
    private val timetablePrefsListener = TimetablePrefs.registerListener(app) {
        val loaded = TimetablePrefs.load(app)
        val external = TimetablePrefs.externalGeneration != seenExternalGeneration
        seenExternalGeneration = TimetablePrefs.externalGeneration
        val previous = _timetable.value
        _timetable.value = loaded
        if (TimetableWire.shouldNoticeRemote(previous, loaded, external)) {
            _remoteTimetableApplied.value = true
        }
    }

    fun dismissRemoteTimetableNotice() {
        _remoteTimetableApplied.value = false
    }

    fun updateTimetable(settings: TimetableSettings) {
        // 传入当前行总周数：旧行 >40 且未改它时允许保存其它字段
        val error = TimetableWire.writeError(settings, _timetable.value.totalWeeks)
        if (error != null) {
            // 新保存明确拒绝（合计 0 节等），不静默改成默认值、不落库
            _timetableError.value = error
            return
        }
        _timetableError.value = null
        // 单一真源：节数与 periods 必须一致；页面先看到规范化后的值，避免"界面新、库里旧"
        val normalized = TimetableWire.normalize(settings)
        _timetable.value = normalized
        TimetablePrefs.save(getApplication(), normalized)
        ReminderScheduler.reconcileAsync(getApplication())
        refreshWidgets()
    }

    /** 课表设置新保存被拒时的中文原因（如“至少保留1节”）。 */
    private val _timetableError = MutableStateFlow<String?>(null)
    val timetableError: StateFlow<String?> = _timetableError

    fun clearTimetableError() {
        _timetableError.value = null
    }

    /**
     * 本地备份恢复成功后的收尾：课表设置已由备份写回 Prefs，这里刷新内存态；
     * 其它数据（任务/清单/习惯/备忘/课程/番茄记录）由 Room Flow 自动刷新；提醒重建一次。
     */
    fun onBackupRestored() {
        _timetable.value = TimetablePrefs.load(getApplication())
        clearSelection()
        // 恢复后对账：贡献表若未随备份恢复，用相同确定性 ID 补行（幂等，不产生第二条）
        viewModelScope.launch {
            migrateContributionsWithRetry(force = true)
            refreshTodayCount()
        }
        ReminderScheduler.reconcileAsync(getApplication())
    }

    fun saveCourse(course: Course, onDone: () -> Unit = {}) = viewModelScope.launch {
        repo.saveCourse(course)
        ReminderScheduler.reconcileAsync(getApplication())
        refreshWidgets()
        onDone()
    }

    fun deleteCourse(id: Long, onDone: () -> Unit = {}) = viewModelScope.launch {
        val deleted = courses.value.firstOrNull { it.id == id }
        repo.deleteCourse(id)
        ReminderScheduler.reconcileAsync(getApplication())
        refreshWidgets()
        _undoCourse.value = deleted
        onDone()
    }

    /** 最近一次删除的课程：课表页显示可撤销条（恢复为新 HLC 的完整课程，可同步）。 */
    private val _undoCourse = MutableStateFlow<Course?>(null)
    val undoCourse: StateFlow<Course?> = _undoCourse

    fun clearUndoCourse() {
        _undoCourse.value = null
    }

    fun undoDeleteCourse() = viewModelScope.launch {
        val course = _undoCourse.value ?: return@launch
        _undoCourse.value = null
        // 新 id/uuid/HLC：不复活旧行身份，避免与墓碑/对端旧版本纠缠
        repo.saveCourse(course.copy(id = 0, uuid = "", hlc = "", origin = ""))
        ReminderScheduler.reconcileAsync(getApplication())
        refreshWidgets()
    }

    val archives: StateFlow<List<TimetableArchive>> = repo.archives.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000),
        initialValue = emptyList()
    )

    /**
     * 开始新课表：先把当前设置 + 全部课程归档，**归档成功后**再清空课程。
     *
     * 之前归档失败也照样清空（runCatching 吞掉异常）→ 历史课表直接丢了。
     * 现在失败时保留课程并回调 false，由 UI 提示用户重试；成功才回调 true。
     */
    fun archiveAndReset(onDone: (Boolean) -> Unit = {}) = viewModelScope.launch {
        val settings = _timetable.value
        val current = courses.value
        val archive = if (current.isNotEmpty()) {
            val name = "%d 学期 · %d 周".format(settings.semesterMonday.year, settings.totalWeeks)
            TimetableArchive(
                name = name,
                payload = TimetableCodec.encode(settings, current),
                courseCount = current.size
            )
        } else {
            null
        }
        // 归档 + 清空是同一个 Room 事务：失败时课程和归档都不会半完成
        val done = runCatching { repo.archiveAndClearCourses(archive) }.isSuccess
        if (!done) {
            onDone(false)
            return@launch
        }
        // 开始新课表后立即对账提醒并刷新小组件，避免旧课程提醒残留
        ReminderScheduler.reconcileAsync(getApplication())
        refreshWidgets()
        _undoCourse.value = null
        onDone(true)
    }

    fun deleteArchive(id: Long) = viewModelScope.launch { repo.deleteArchive(id) }

    // ---------- 统计快照（后台线程计算，UI 只订阅结果） ----------

    /**
     * 60 秒 tick：UI 不再自己起计时器/在重组里算统计；这里每 60 秒发一次「当前时刻」，
     * 跨零点后「今天 / 本周 / 连续天数 / 时段热力」等会自动整体切到新的一天。
     * 首个值立即发出（订阅即算一次），之后每 60 秒一次。
     */
    private val statsTick = MutableStateFlow(System.currentTimeMillis())

    init {
        // 每 60 秒推进一次「当前时刻」；refreshForDateChange 会额外立即推进一次。
        viewModelScope.launch {
            while (true) {
                delay(STATS_TICK_MS)
                statsTick.value = System.currentTimeMillis()
            }
        }
    }

    /** 统计输入：tasks/habits/habitLogs/sessions/courses 五路 + 课表设置 + occurrence。 */
    private val statsInputs: Flow<StatsInputs> = combine(
        tasks, habits, habitLogs, sessions, courses
    ) { t, h, hl, s, c ->
        StatsInputs(t, h, hl, s, c, TimetableSettings(), emptyList())
    }.combine(timetable) { inputs, settings ->
        inputs.copy(timetable = settings)
    }.combine(taskOccurrences) { inputs, occurrences ->
        // 重复任务按 occurrence 计：任务行不再重复计入到期/完成/逾期等口径。
        inputs.copy(occurrences = occurrences)
    }

    /**
     * 全局统计快照（日程页钩子文案 + 统计页）。
     *
     * - 计算发生在 `Dispatchers.Default`（`flowOn`），主线程只收结果；
     * - `WhileSubscribed(5s)`：没有页面在看统计时停止计算（与其它 StateFlow 同口径）；
     *   页面切走后 5 秒内再回来仍复用上次结果，不会每次重组重算；
     * - 初值 `null`：数据流首次组合发射后即有值（毫秒级）；统计页在 null 时显示加载态，
     *   日程页用与旧版首帧一致的占位钩子文案，避免冷启动卡片高度跳动；
     * - 口径：仍然调用纯函数 [computeStats]；重复任务传 occurrence 快照
     *   （现有 StatsSnapshotTest / StatsOccurrenceTest 覆盖）。
     */
    val statsSnapshot: StateFlow<StatsSnapshot?> = statsInputs
        .combine(contributionList) { inputs, contributions -> inputs to contributions }
        .combine(deletedTaskUuids) { (inputs, contributions), deleted -> Triple(inputs, contributions, deleted) }
        .combine(statsTick) { (inputs, contributions, deleted), now ->
            computeStats(
                tasks = inputs.tasks,
                habits = inputs.habits,
                habitLogs = inputs.habitLogs,
                sessions = inputs.sessions,
                courses = inputs.courses,
                timetable = inputs.timetable,
                nowMillis = now,
                occurrences = inputs.occurrences,
                pomodoroStats = computePomodoroStats(
                    contributions,
                    Today.dateOf(now, ZoneId.systemDefault())
                ),
                deletedTaskUuids = deleted
            )
        }
        .flowOn(Dispatchers.Default)
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5_000),
            initialValue = null
        )

    /**
     * 番茄钟二级页的专注快照：唯一口径是同步贡献经 [computePomodoroStats]，
     * 这里只做 UI 模型映射（不再走 computeFocusStats 的第二套计算）。
     */
    val focusStatsSnapshot: StateFlow<FocusSnapshot?> = combine(
        tasks, contributionList, deletedTaskUuids, statsTick
    ) { t, c, deleted, now ->
        val peers = withContext(Dispatchers.IO) { repo.peerDeviceNames() }
        focusSnapshotFrom(
            stats = computePomodoroStats(c, Today.dateOf(now, ZoneId.systemDefault())),
            tasks = t,
            allContributions = c,
            nowMillis = now,
            deletedTaskUuids = deleted,
            peerNames = peers
        )
    }
        .flowOn(Dispatchers.Default)
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5_000),
            initialValue = null
        )

    /** 日程页当前栏位：默认停在「我的一天」。 */
    private val _scope = MutableStateFlow<AgendaScope>(AgendaScope.MyDay)
    val scope: StateFlow<AgendaScope> = _scope

    /** 长按多选的选择集：日程页与四象限共用；非空即选择态。 */
    private val _selectedIds = MutableStateFlow<Set<Long>>(emptySet())
    val selectedIds: StateFlow<Set<Long>> = _selectedIds

    /** 长按进入选择态并选中该项（已选中时保持）。 */
    fun selectTask(taskId: Long) {
        _selectedIds.value = _selectedIds.value + taskId
    }

    fun toggleSelected(taskId: Long) {
        val current = _selectedIds.value
        _selectedIds.value = if (taskId in current) current - taskId else current + taskId
    }

    fun selectAllTasks(ids: Collection<Long>) {
        _selectedIds.value = ids.toSet()
    }

    fun clearSelection() {
        if (_selectedIds.value.isNotEmpty()) _selectedIds.value = emptySet()
    }

    /** 视图页模式：0 月 / 1 周 / 2 日；切走再回来要保持。 */
    private val _viewMode = MutableStateFlow(SettingsPrefs.viewMode(app))
    val viewMode: StateFlow<Int> = _viewMode

    /** 切换视图模式并持久化，重开 App 也记得上次看的是月/周/日。 */
    fun setViewMode(mode: Int) {
        _viewMode.value = mode.coerceIn(0, 2)
        SettingsPrefs.setViewMode(getApplication(), _viewMode.value)
        // 每次「进入」周视图都以今天为准：之前选中/聚焦哪天、上次翻到哪一周都不参与。
        if (_viewMode.value == 1) resetWeekWindow()
    }

    /*
     * 周视图的滚动窗口（周条第一列日期）：只活在进程内，不落盘。
     *
     * 规则：窗口与选中日彻底解耦，默认 [today - 1]，于是「今天」固定在第二列；
     * 点周条/失焦/选中日变化都不移动窗口，只有翻周、点「今天」和重新进入周视图会改它。
     * 放在 ViewModel 里（而不是 MonthScreen 的 remember）是为了进详情再返回、旋转后
     * 仍保留用户正在看的这一周；新进程/跨天则由 [setViewMode] / [refreshMonthDateForNewDay] 重置。
     */
    private val _weekWindowStart = MutableStateFlow(Today.today.value.minusDays(1))
    val weekWindowStart: StateFlow<LocalDate> = _weekWindowStart.asStateFlow()

    /** 用户翻周后回写窗口第一列日期（不做跨天判断，保留用户选择）。 */
    fun setWeekWindowStart(date: LocalDate) {
        _weekWindowStart.value = date
    }

    /** 把周窗口重置为「今天在第二列」。 */
    fun resetWeekWindow(today: LocalDate = Today.today.value) {
        _weekWindowStart.value = today.minusDays(1)
    }

    /*
     * 视图页当前选中日期：只活在进程内，不落盘（进程重建后自然回到今天）。
     *
     * 之前在 ScheduleApp 里用 rememberSaveable 保存，进程恢复/跨天后仍沿用旧选中日；
     * 旧实现里周条把选中日放第二列（windowStart = selected - 1），于是「上次选了周日、
     * 几天后周五打开」第二列还是周日。现在由 VM 持有，且周窗口已与选中日解耦（见 [weekWindowStart]）：
     * - 新开 App / 跨天首次进入视图页：[refreshMonthDateForNewDay] 把选中日重置为今天；
     * - 页面内切换视图、点日期、进详情返回、旋转：只走 [setMonthDate]，选中日保持不变。
     */
    private val _monthDate = MutableStateFlow(Today.today.value)
    val monthDate: StateFlow<LocalDate> = _monthDate.asStateFlow()

    /** 当前会话所认为的「今天」，用来识别跨天；进程重建后随 VM 一起回到当天。 */
    private var monthDateDay: LocalDate = Today.today.value

    /** 用户在视图页点选/翻页后回写选中日（不做跨天判断，保留用户选择）。 */
    fun setMonthDate(date: LocalDate) {
        _monthDate.value = date
    }

    /**
     * 新开 App / 跨天首次进入视图页时，把选中日重置为今天。
     *
     * 只在「今天」真的变了时重置，所以同一天内反复进入视图页不会把用户选的日期抢回今天。
     *
     * @param today 可注入的今天（便于测试），默认系统当天。
     */
    fun refreshMonthDateForNewDay(today: LocalDate = Today.today.value) {
        if (today != monthDateDay) {
            monthDateDay = today
            _monthDate.value = today
            // 跨天：周窗口也回到今天在第二列，否则会停在前一天那一周。
            resetWeekWindow(today)
        }
    }

    /** 底栏放哪些页面（页面 id 列表）。 */
    private val _dockItems = MutableStateFlow(
        sanitizeDockItems(SettingsPrefs.dockItems(app).split(','))
    )
    val dockItems: StateFlow<List<String>> = _dockItems

    fun setDockItems(ids: List<String>) {
        // 旧偏好/手改偏好可能塞进 6 项或未知 id：统一清洗（日程固定、最多 5 项）后再存。
        val clean = sanitizeDockItems(ids)
        if (clean.isEmpty()) return
        _dockItems.value = clean
        SettingsPrefs.setDockItems(getApplication(), clean.joinToString(","))
    }

    /** 「我的一天」看的是哪一天；默认今天，可前后翻。 */
    private val _myDayDate = MutableStateFlow(Today.today.value)
    val myDayDate: StateFlow<LocalDate> = _myDayDate

    fun setScope(scope: AgendaScope) {
        // 换栏位即清空选择：不能保留"选了但看不见"的幽灵项。
        clearSelection()
        _scope.value = scope
    }

    fun setMyDayDate(date: LocalDate) {
        clearSelection()
        _myDayDate.value = date
        _scope.value = AgendaScope.MyDay
    }

    fun createList(
        name: String,
        note: String = "",
        color: Int = 0,
        onDone: (Boolean) -> Unit = {}
    ) = viewModelScope.launch {
        // 兜底：默认色可能是主色或已被占用，这里再校验一次
        val used = lists.value.map { it.color }.toSet()
        val base = _baseColorIndex.value
        val finalColor = when {
            color == base -> firstFreeListColor(used, base)
            lists.value.size < MAX_UNIQUE_LIST_COLORS && color in used -> firstFreeListColor(used, base)
            else -> color
        }

        val id = repo.createList(name, note, finalColor, lists.value.size)
        if (id > 0) _scope.value = AgendaScope.List(id)
        onDone(id > 0)
    }

    private fun firstFreeListColor(used: Set<Int>, base: Int): Int {
        val taken = used + base
        return app.quipo.ui.theme.ListPalette.colors.indices
            .firstOrNull { it !in taken }
            ?: app.quipo.ui.theme.ListPalette.colors.indices.firstOrNull { it != base }
            ?: 0
    }

    /**
     * 编辑清单标题/备注/颜色。
     *
     * 重名或空名返回 false，不写库；颜色仍遵守「主色不可用、清单未满时颜色不重复」的规则。
     * 标题变化会同步任务行里冗余的 listName，整个过程在一个事务里。
     */
    fun updateList(
        listId: Long,
        name: String,
        note: String,
        color: Int,
        onDone: (Boolean) -> Unit = {}
    ) = viewModelScope.launch {
        val list = lists.value.firstOrNull { it.id == listId }
        if (list == null) {
            onDone(false)
            return@launch
        }
        val trimmed = name.trim().take(12)
        if (trimmed.isEmpty() || lists.value.any { it.id != listId && it.name == trimmed }) {
            onDone(false)
            return@launch
        }

        val usedByOthers = lists.value.filter { it.id != listId }.map { it.color }.toSet()
        val base = _baseColorIndex.value
        val finalColor = when {
            color == base -> firstFreeListColor(usedByOthers, base)
            lists.value.size < MAX_UNIQUE_LIST_COLORS && color in usedByOthers ->
                firstFreeListColor(usedByOthers, base)
            else -> color
        }

        AppDatabase.get(getApplication()).withTransaction {
            repo.updateList(list, trimmed, note, finalColor)
        }
        onDone(true)
    }

    /** 把日程拉进某一天的我的一天（幂等）。 */
    fun promoteToMyDay(taskId: Long, date: LocalDate) = viewModelScope.launch {
        repo.promote(taskId, date.toString())
        // 重新拉进来 = 用户又想要它了，清掉"别再自动进来"的标记
        repo.undismiss(taskId)
        refreshWidgets()
    }

    /**
     * 移出我的一天：清掉当天的 promotion，并记住以后别再自动回到我的一天
     * （逾期任务第二天也不会自己回来，等用户重新拉进来/改期）。
     */
    fun removeFromMyDay(taskId: Long, date: LocalDate) = viewModelScope.launch {
        repo.dismissFromMyDay(taskId, date.toString())
        refreshWidgets()
    }

    fun deleteList(listId: Long, onDone: (Boolean) -> Unit = {}) = viewModelScope.launch {
        clearSelection()
        val deleted = repo.deleteList(listId)
        if (deleted) {
            // 删掉的正好是当前选中的清单，就退回我的一天
            if ((_scope.value as? AgendaScope.List)?.listId == listId) {
                _scope.value = AgendaScope.MyDay
            }
        }
        onDone(deleted)
    }

    /** 首次数据加载完成前，编辑页不知道该显示「新建」还是「载入已有」。 */
    private val _ready = MutableStateFlow(false)
    val ready: StateFlow<Boolean> = _ready

    private val _pomodoro = MutableStateFlow(PomodoroState())
    val pomodoro: StateFlow<PomodoroState> = _pomodoro

    private val _todayPomodoroCount = MutableStateFlow(0)
    val todayPomodoroCount: StateFlow<Int> = _todayPomodoroCount

    private val _workMinutes = MutableStateFlow(PomodoroPrefs.workMinutes(app))
    val workMinutes: StateFlow<Int> = _workMinutes

    private val _breakMinutes = MutableStateFlow(PomodoroPrefs.breakMinutes(app))
    val breakMinutes: StateFlow<Int> = _breakMinutes

    private val _baseColorIndex = MutableStateFlow(SettingsPrefs.baseColorIndex(app))
    val baseColorIndex: StateFlow<Int> = _baseColorIndex

    /**
     * 主题色也会被同步入站 / 备份恢复改写：监听门面把新值同步回 [_baseColorIndex]，
     * 页面和小组件才不会继续显示旧色。
     */
    private val appearancePrefsListener = AppearancePrefs.registerListener(app) {
        _baseColorIndex.value = AppearancePrefs.baseColor(app)
    }

    private val _themeMode = MutableStateFlow(SettingsPrefs.themeMode(app))
    val themeMode: StateFlow<Int> = _themeMode

    private val _cardGlow = MutableStateFlow(SettingsPrefs.cardGlow(app))
    val cardGlow: StateFlow<Int> = _cardGlow

    fun setCardGlow(style: Int) {
        _cardGlow.value = style
        SettingsPrefs.setCardGlow(getApplication(), style)
    }

    fun setThemeMode(mode: Int) {
        _themeMode.value = mode
        SettingsPrefs.setThemeMode(getApplication(), mode)
        // 小部件按 App 的深浅色设置渲染（不是 values-night），改完立刻重画已添加的实例
        refreshWidgets()
    }

    /**
     * 改基础色。基础色优先级最高：所有颜色都能选。
     * 撞色的清单全部让出该颜色，改成基础色原来的颜色（相当于两者交换）。
     */
    fun setBaseColor(index: Int) = viewModelScope.launch {
        val old = _baseColorIndex.value
        if (index == old) return@launch

        lists.value.filter { it.color == index }.forEach { conflict ->
            repo.setListColor(conflict.id, old)
        }

        _baseColorIndex.value = index
        SettingsPrefs.setBaseColorIndex(getApplication(), index)
        // 强调色/进度环/时间等都取基础色，改完立刻重画已添加的实例
        refreshWidgets()
    }

    private var timerJob: Job? = null

    /** 上次记录「番茄落库失败」日志的时间（elapsedRealtime），用于限流。 */
    private var lastPomodoroRecordFailureLogAt = -POMODORO_RECORD_FAILURE_LOG_MS

    /** 通知栏常驻倒计时：把番茄状态同步给前台服务，并接收通知按钮的动作。 */
    private val pomodoroNoticeActions = object : PomodoroNoticeController.Callbacks {
        override fun onPause() = pausePomodoro()

        override fun onResume() = resumePomodoro()

        override fun onStop() {
            resetPomodoro()
            // 兜底：ViewModel 重建后状态本来就是 IDLE 时 reset 不会产生新状态，这里主动把服务收掉
            PomodoroCountdownService.stop(getApplication())
        }
    }

    /**
     * 小组件/通知/AI 等绕过本 ViewModel 的完成入口，通过进程级信号转发到这里。
     * 没有存活 ViewModel 时信号为空操作（见 [PomodoroAutoPause]）。
     */
    private val pomodoroAutoPauseListener: (Long) -> Unit = { taskId ->
        viewModelScope.launch { pausePomodoroForCompletedTasks(setOf(taskId)) }
    }

    /** 上一次同步常驻通知时是否处于运行态；用于识别「开始/继续」的上升沿。 */
    private var pomodoroNoticeActive = false

    /** 上次尝试启动常驻服务的时间（elapsedRealtime）。 */
    private var lastNoticeStartAttemptAt = 0L

    init {
        _pomodoro.value = PomodoroLogic.withDurations(
            _pomodoro.value,
            workSeconds = _workMinutes.value * 60,
            shortBreakSeconds = _breakMinutes.value * 60,
            longBreakSeconds = _breakMinutes.value * 3 * 60
        )
        PomodoroNoticeController.registerCallbacks(pomodoroNoticeActions)
        PomodoroAutoPause.register(pomodoroAutoPauseListener)
        // 番茄状态每变一次（运行中每秒 tick）就同步一次常驻通知
        viewModelScope.launch {
            _pomodoro.collect { state -> syncPomodoroNotice(state) }
        }
        viewModelScope.launch {
            NotificationChannels.ensure(getApplication())
            // 启动即对账：把未来 7 天的提醒重新排一遍，并补发错过的
            repo.tasks.first()
            _ready.value = true
            refreshTodayCount()
            // 启动对账：生成到今天为止的重复 occurrence、autoSkip、任务行镜像（幂等）
            repo.reconcileRecurring()
            // 回收站到期清理（30 天）
            repo.purgeExpiredTrash()
            // 如果上一轮番茄在进程被杀期间结束、闹钟也没能拉起来，这里补记
            runCatching {
                val pendingRun = PomodoroRunStore.load(getApplication())
                if (pendingRun != null && !pendingRun.handled) {
                    if (pendingRun.paused) {
                        // 暂停态跨进程保留：重启后仍是暂停，不自动倒计时/推进
                        restorePausedPomodoro(pendingRun)
                    } else if (pendingRun.endAt <= System.currentTimeMillis() + 2_000) {
                        // 已经到点：补结算（落库 + 提醒 + 排下一段休息）
                        PomodoroAlarmHandler.handle(getApplication(), pendingRun.token)
                        refreshTodayCount()
                    } else {
                        // 还在跑：把运行态恢复出来（之前这里直接忽略，运行中的这一轮在重开 App 后丢失）
                        restoreRunningPomodoro(pendingRun)
                    }
                }
            }
            // 旧番茄会话 → 统计贡献的一次性迁移/对账（幂等；同步 applying=0 时执行）
            migrateContributionsWithRetry(force = false)
            ReminderScheduler.reconcile(getApplication())
            ReminderCatchUp.run(getApplication())
        }
    }

    /**
     * 贡献迁移：同步正在应用（`applying=1`）时迁移会返回 -1 并保持未完成标记，
     * 这里短退避重试；仍未成功就留到下次启动/恢复后对账，绝不静默标完成。
     */
    private suspend fun migrateContributionsWithRetry(force: Boolean) {
        repeat(4) { attempt ->
            val result = runCatching {
                PomodoroContributionMigrator.migrateIfNeeded(getApplication(), force)
            }.onFailure {
                android.util.Log.w("Pomodoro", "贡献迁移失败，下次启动重试", it)
                return
            }.getOrNull()
            if (result != -1) return
            kotlinx.coroutines.delay(3_000L * (attempt + 1))
        }
        android.util.Log.w("Pomodoro", "同步仍在应用，贡献迁移延后到下次启动")
    }

    fun subtasksOf(taskId: Long): Flow<List<Subtask>> = repo.subtasksOf(taskId)

    /** 删除确认里的子任务数量（单条/批量共用）。 */
    suspend fun countSubtasks(taskIds: List<Long>): Int =
        if (taskIds.isEmpty()) 0 else dao.countSubtasksInTasks(taskIds)

    // ---------------- 任务 ----------------

    /**
     * 保存任务；核心校验失败（截止日/撞已有终态等 [IllegalArgumentException]）时回调
     * [onError] 而不是让协程异常崩溃，编辑页可留在原地提示。
     */
    fun saveTask(
        task: Task,
        onSaved: (Long) -> Unit = {},
        onError: (String) -> Unit = {},
        /** 关闭重复保存成功时回调实际被跳过的 PENDING 数（核心保留最早一期）。 */
        onStopped: (skipped: Int) -> Unit = {}
    ) = viewModelScope.launch {
        val old = tasks.value.firstOrNull { it.id == task.id }
        val stopping = old != null &&
            old.repeatMode != RepeatRule.MODE_NONE &&
            task.repeatMode == RepeatRule.MODE_NONE
        // 核心 save 停止重复时保留最早 PENDING、其余全部跳过：先数 PENDING 才能报实际数。
        val pendingBeforeStop = if (stopping) {
            repo.occurrencesOf(task.id).count { it.status == TaskOccurrence.STATUS_PENDING }
        } else {
            0
        }
        val newId = try {
            repo.save(task)
        } catch (e: IllegalArgumentException) {
            onError(e.message ?: "保存失败：重复日程设置不合法")
            return@launch
        }
        val saved = if (task.id == 0L) task.copy(id = newId) else task
        /*
         * 被移出过我的一天的任务：如果用户把它改期到了今天或以后（到期时间变了），
         * 说明它又有明确安排了，清掉"别再自动进来"的标记让它重新出现在我的一天。
         */
        if (old != null && old.dueAt != task.dueAt && task.dueAt != null &&
            !DateLabels.toDate(task.dueAt).isBefore(Today.today.value)
        ) {
            repo.undismiss(saved.id)
        }
        ReminderScheduler.reconcileAsync(getApplication())
        refreshWidgets()
        if (stopping) onStopped((pendingBeforeStop - 1).coerceAtLeast(0))
        onSaved(saved.id)
    }

    private val _undoOffer = MutableStateFlow<UndoOffer?>(null)

    /** 最近一次可撤销的批量/删除操作；null = 不显示撤销条。 */
    val undoOffer: StateFlow<UndoOffer?> = _undoOffer

    private var undoJob: Job? = null

    private fun offerUndo(offer: UndoOffer) {
        undoJob?.cancel()
        _undoOffer.value = offer
        undoJob = viewModelScope.launch {
            kotlinx.coroutines.delay(8_000)
            _undoOffer.value = null
        }
    }

    fun dismissUndo() {
        undoJob?.cancel()
        _undoOffer.value = null
    }

    /**
     * 撤销最近一次批量/删除操作。
     *
     * 删除撤销 = 从回收站恢复（含子任务与全部 occurrence）；批量撤销 = 写回操作前快照。
     */
    fun undo(onResult: (String) -> Unit = {}) = viewModelScope.launch {
        val offer = _undoOffer.value ?: return@launch
        if (offer.memoRestore != null) {
            try {
                offer.memoRestore.invoke()
                // 只有真正恢复成功才清掉 offer；失败保留，用户可重试。
                dismissUndo()
                onResult("已撤销：${offer.label}")
            } catch (e: Exception) {
                onResult("撤销失败：${e.message ?: offer.label}")
            }
            ReminderScheduler.reconcileAsync(getApplication())
            refreshWidgets()
            return@launch
        }
        dismissUndo()
        if (offer.trashIds.isNotEmpty()) {
            val results = repo.restoreTrashBatch(offer.trashIds).filterNotNull()
            val conflict = results.any { it.conflict }
            val restored = results.firstOrNull { it.restoredTaskId != null }
            onResult(
                when {
                    conflict -> "该日程已被其它设备修改，未撤销"
                    restored == null -> "撤销失败"
                    restored.listFallback -> "原清单已删除，已恢复到「收件箱」"
                    else -> "已恢复「${restored.title}」"
                }
            )
        } else if (offer.batch != null) {
            repo.restoreBatchUndo(offer.batch)
            onResult("已撤销：${offer.label}")
        }
        ReminderScheduler.reconcileAsync(getApplication())
        refreshWidgets()
    }

    fun deleteTask(task: Task) = viewModelScope.launch {
        val trashId = repo.delete(task)
        if (trashId != null) offerUndo(UndoOffer("已删除「${task.title}」", trashIds = listOf(trashId)))
        ReminderScheduler.reconcileAsync(getApplication())
        refreshWidgets()
    }

    // ---------------- 回收站 ----------------

    val trash: StateFlow<List<TrashEntry>> = repo.trash
        ?.stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())
        ?: MutableStateFlow(emptyList())

    /** 启动/打开回收站时清掉到期条目。 */
    fun purgeExpiredTrash() = viewModelScope.launch { repo.purgeExpiredTrash() }

    fun restoreTrash(
        id: Long,
        force: Boolean = false,
        onResult: (TrashRestoreResult?) -> Unit = {}
    ) = viewModelScope.launch {
        val result = repo.restoreTrash(id, force)
        ReminderScheduler.reconcileAsync(getApplication())
        refreshWidgets()
        onResult(result)
    }

    fun restoreTrashBatch(ids: List<Long>, onDone: () -> Unit = {}) = viewModelScope.launch {
        repo.restoreTrashBatch(ids)
        ReminderScheduler.reconcileAsync(getApplication())
        refreshWidgets()
        onDone()
    }

    fun deleteTrashPermanently(ids: List<Long>) = viewModelScope.launch {
        repo.deleteTrashPermanently(ids)
    }

    fun clearTrash() = viewModelScope.launch { repo.clearTrash() }

    /**
     * 单条完成/取消完成。
     *
     * 重复任务按 occurrence 语义完成当前活动期；若完成的是逾期任务且仍有其它逾期积压，
     * 落盘后设置 [repeatBacklogPrompt]（UI 根层弹窗），不会自动跳过积压。
     */
    fun toggleDone(task: Task) = viewModelScope.launch {
        val done = !task.done
        val now = System.currentTimeMillis()
        val outcome = repo.completeTask(task.id, done, nowMillis = now)
        // 只有这次真的把任务从未完成变成完成，才暂停绑定的专注工作轮。
        // 重复任务完成一期后任务行会镜像到下一期，done 可能仍为 false，所以按 occurrence 判定。
        if (done && outcome != null &&
            (outcome.completedOccurrence != null || outcome.task?.doneAt == now)
        ) {
            pausePomodoroForCompletedTasks(setOf(task.id))
        }
        // 被移出过的任务被勾完成（或取消完成）→ 它在被主动处理，清掉移出标记
        repo.undismiss(task.id)
        if (done && outcome != null && outcome.overdueOthers > 0) {
            _repeatBacklogPrompt.value = RepeatBacklogPrompt(
                taskId = task.id,
                taskTitle = outcome.task?.title ?: task.title,
                overdueOthers = outcome.overdueOthers
            )
        }
        ReminderScheduler.reconcileAsync(getApplication())
        refreshWidgets()
    }

    // ---------------- 重复日程：弹窗 / 对账 / 停止 ----------------

    private val _repeatBacklogPrompt = MutableStateFlow<RepeatBacklogPrompt?>(null)

    /** 「还有 N 次逾期未完成，是否全部跳过？」弹窗状态；null = 不显示。 */
    val repeatBacklogPrompt: StateFlow<RepeatBacklogPrompt?> = _repeatBacklogPrompt.asStateFlow()

    /** 弹窗选「暂不跳过」：只关闭弹窗，积压保留。 */
    fun keepRepeatBacklog() {
        _repeatBacklogPrompt.value = null
    }

    /** 弹窗选「全部跳过」：把其余逾期 PENDING 标 SKIPPED（不记完成），保留今天/未来的。 */
    fun skipRepeatBacklog() = viewModelScope.launch {
        val prompt = _repeatBacklogPrompt.value ?: return@launch
        _repeatBacklogPrompt.value = null
        repo.skipOverdueBacklog(prompt.taskId)
        ReminderScheduler.reconcileAsync(getApplication())
        refreshWidgets()
    }

    /** 幂等对账（App 启动 / 回前台 / 跨天 / 规则变化后）。 */
    fun reconcileRecurring(nowMillis: Long = System.currentTimeMillis()) = viewModelScope.launch {
        repo.reconcileRecurring(nowMillis)
        ReminderScheduler.reconcileAsync(getApplication())
        refreshWidgets()
    }

    /**
     * 日期/时间/时区变化后的统一刷新入口（Today 变化时由 ScheduleApp 调用）。
     *
     * 语义：
     * - 视图页选中日/周窗口按既有规则「跟踪今天」：`refreshMonthDateForNewDay` 只在今天真的变了时
     *   重置选中日为今天、周窗口回到「今天在第二列」；同一天内反复调用不抢用户选择；
     * - 「我的一天」只在它正显示旧今天时切到新今天；用户手选了别的日期则保留（[followedDate]）；
     * - 立即推进统计/专注的 tick，再对账 occurrence、重排提醒、刷新组件。全部幂等。
     *
     * @param nowMillis 可注入的当前时刻（测试用）
     * @param zone 判断本地日期用的时区（测试用）
     */
    fun refreshForDateChange(
        nowMillis: Long = System.currentTimeMillis(),
        zone: ZoneId = ZoneId.systemDefault()
    ) = viewModelScope.launch {
        val newToday = Today.dateOf(nowMillis, zone)
        val previousToday = monthDateDay
        refreshMonthDateForNewDay(newToday)
        _myDayDate.value = followedDate(_myDayDate.value, previousToday, newToday)
        statsTick.value = nowMillis
        repo.reconcileRecurring(nowMillis, zone)
        ReminderScheduler.reconcileAsync(getApplication())
        refreshWidgets()
    }

    /**
     * 停止重复（详情页调用）：清规则、保留最早 PENDING、其余积压跳过、不再生成。
     * [onStopped] 收到核心结果（被跳过的 PENDING 条数等）；失败/异常时为 null，UI 不误报成功。
     */
    fun stopRepeat(
        task: Task,
        onStopped: (result: RepeatStopResult?) -> Unit = {}
    ) = viewModelScope.launch {
        val result: RepeatStopResult? = runCatching { repo.stopRepeat(task.id) }.getOrNull()
        ReminderScheduler.reconcileAsync(getApplication())
        refreshWidgets()
        onStopped(result)
    }

    // ---------------- 多选批量操作 ----------------

    /**
     * 批量完成/取消完成的统一落盘路径（选择态与单象限“全部完成”共用）。
     *
     * 只在事务真正成功后回调 Success；失败保留选择态并回调 Failure，不弹假成功。
     */
    private suspend fun performBatchDone(
        ids: List<Long>,
        done: Boolean,
        clearSelectionAfter: Boolean,
        onResult: (BatchFeedback) -> Unit
    ) {
        val distinct = ids.distinct()
        if (distinct.isEmpty()) {
            onResult(BatchFeedback.Failure("没有选中的日程"))
            return
        }
        val snapshot = try {
            BatchUndoSnapshot(
                label = if (done) "批量完成" else "批量取消完成",
                tasks = dao.tasksByIds(distinct),
                occurrences = dao.occurrencesOfTasks(distinct),
                restoreOccurrences = true
            )
        } catch (e: Exception) {
            Log.e("QuipoBatch", "读取批量完成快照失败", e)
            onResult(BatchFeedback.Failure("操作失败，请重试"))
            return
        }
        if (snapshot.tasks.isEmpty()) {
            onResult(BatchFeedback.Failure("选中的日程已不存在"))
            return
        }
        val doneAt = if (done) System.currentTimeMillis() else null
        val result: BatchDoneResult = try {
            AppDatabase.get(getApplication()).withTransaction {
                // 批量入口不弹窗、不自动跳过积压：重复任务只完成各自当前活动期
                val written = repo.setDoneBatch(distinct, done, doneAt, RepeatBacklogAction.KEEP)
                // 与单条 toggleDone 一致：只对真正处理过的项清掉"别再自动回来"的标记
                if (written.changedIds.isNotEmpty()) repo.removeDismissBatch(written.changedIds)
                written
            }
        } catch (e: Exception) {
            Log.e("QuipoBatch", "批量完成失败", e)
            onResult(BatchFeedback.Failure("操作失败，请重试"))
            return
        }
        if (result.changed == 0) {
            onResult(BatchFeedback.Success(result.message(done)))
            return
        }
        if (clearSelectionAfter) clearSelection()
        if (done) pausePomodoroForCompletedTasks(result.changedIds.toSet())
        offerUndo(UndoOffer(result.message(done), batch = snapshot))
        ReminderScheduler.reconcileAsync(getApplication())
        refreshWidgets()
        onResult(BatchFeedback.Success(result.message(done)))
    }

    /** 批量完成/取消完成：整批一个事务，提醒只对账一次；成功后退出选择态。 */
    fun batchSetDone(done: Boolean, onResult: (BatchFeedback) -> Unit = {}) =
        viewModelScope.launch {
            performBatchDone(_selectedIds.value.toList(), done, clearSelectionAfter = true, onResult)
        }

    /** 单象限“全部完成”：只传该格未完成 id，不依赖当前选择集，仍只有一条撤销点。 */
    fun completeTasks(ids: List<Long>, onResult: (BatchFeedback) -> Unit = {}) =
        viewModelScope.launch {
            performBatchDone(ids, done = true, clearSelectionAfter = false, onResult)
        }

    /** 批量移入清单（listId = null 表示收件箱）；只处理仍存在的任务，成功后才提示。 */
    fun batchMoveList(
        listId: Long?,
        listName: String,
        onResult: (BatchFeedback) -> Unit = {}
    ) = viewModelScope.launch {
        val ids = _selectedIds.value.toList()
        val tasks = try {
            dao.tasksByIds(ids)
        } catch (e: Exception) {
            Log.e("QuipoBatch", "读取待移清单任务失败", e)
            onResult(BatchFeedback.Failure("操作失败，请重试"))
            return@launch
        }
        if (tasks.isEmpty()) {
            onResult(BatchFeedback.Failure("选中的日程已不存在"))
            return@launch
        }
        if (listId != null && lists.value.none { it.id == listId }) {
            onResult(BatchFeedback.Failure("目标清单已不存在"))
            return@launch
        }
        val name = if (listId == null) {
            "收件箱"
        } else {
            listName.ifBlank { lists.value.firstOrNull { it.id == listId }?.name ?: "收件箱" }
        }
        val snapshot = BatchUndoSnapshot(
            label = "批量移入清单",
            tasks = tasks,
            occurrences = emptyList(),
            restoreOccurrences = false
        )
        try {
            AppDatabase.get(getApplication()).withTransaction {
                repo.moveListBatch(tasks.map { it.id }, listId, name)
            }
        } catch (e: Exception) {
            Log.e("QuipoBatch", "批量移入清单失败", e)
            onResult(BatchFeedback.Failure("移入清单失败，请重试"))
            return@launch
        }
        clearSelection()
        offerUndo(UndoOffer("已把 ${tasks.size} 项移入「$name」", batch = snapshot))
        refreshWidgets()
        onResult(BatchFeedback.Success("已把 ${tasks.size} 项移入「$name」"))
    }

    /** 四象限批量移动：只改 important/urgent，不触碰清单/日期/提醒；失败不假成功。 */
    fun batchMoveQuadrant(
        important: Boolean,
        urgent: Boolean,
        onResult: (BatchFeedback) -> Unit = {}
    ) = viewModelScope.launch {
        val ids = _selectedIds.value.toList()
        val tasks = try {
            dao.tasksByIds(ids)
        } catch (e: Exception) {
            Log.e("QuipoBatch", "读取待移象限任务失败", e)
            onResult(BatchFeedback.Failure("操作失败，请重试"))
            return@launch
        }
        if (tasks.isEmpty()) {
            onResult(BatchFeedback.Failure("选中的日程已不存在"))
            return@launch
        }
        val snapshot = BatchUndoSnapshot(
            label = "批量移入象限",
            tasks = tasks,
            occurrences = emptyList(),
            restoreOccurrences = false
        )
        try {
            AppDatabase.get(getApplication()).withTransaction {
                repo.setQuadrantBatch(tasks.map { it.id }, important, urgent)
            }
        } catch (e: Exception) {
            Log.e("QuipoBatch", "批量移入象限失败", e)
            onResult(BatchFeedback.Failure("移入象限失败，请重试"))
            return@launch
        }
        val message =
            "已把 ${tasks.size} 项移入「${app.quipo.domain.Quadrant.of(important, urgent).title}」"
        clearSelection()
        offerUndo(UndoOffer(message, batch = snapshot))
        refreshWidgets()
        onResult(BatchFeedback.Success(message))
    }

    /** 批量删除：整批一个事务，子任务/我的一天记录由外键 CASCADE 清理；提醒只对账一次。 */
    fun batchDelete(onResult: (BatchFeedback) -> Unit = {}) = viewModelScope.launch {
        val ids = _selectedIds.value.toList()
        if (ids.isEmpty()) {
            onResult(BatchFeedback.Failure("没有选中的日程"))
            return@launch
        }
        val trashIds = try {
            repo.deleteTasksBatch(ids)
        } catch (e: Exception) {
            Log.e("QuipoBatch", "批量删除失败", e)
            onResult(BatchFeedback.Failure("删除失败，请重试"))
            return@launch
        }
        if (trashIds.isEmpty()) {
            onResult(BatchFeedback.Failure("选中的日程已不存在"))
            return@launch
        }
        offerUndo(UndoOffer("已把 ${trashIds.size} 项移入回收站", trashIds = trashIds))
        clearSelection()
        ReminderScheduler.reconcileAsync(getApplication())
        refreshWidgets()
        onResult(BatchFeedback.Success("已把 ${trashIds.size} 项移入回收站"))
    }

    // ---------------- 子任务 ----------------

    fun addSubtask(taskId: Long, title: String, currentCount: Int) = viewModelScope.launch {
        if (title.isBlank()) return@launch
        repo.saveSubtask(Subtask(taskId = taskId, title = title.trim(), sortOrder = currentCount))
    }

    fun toggleSubtask(subtask: Subtask) = viewModelScope.launch {
        repo.setSubtaskDone(subtask.id, !subtask.done)
    }

    fun deleteSubtask(subtask: Subtask) = viewModelScope.launch {
        repo.deleteSubtask(subtask.id)
    }

    // ---------------- 番茄钟 ----------------

    /*
     * 并发约定（2026-12-15 第二轮评审 P0-5 残留）：
     * 所有会改 run 快照的转换（开始/暂停/继续/重置/跳过/换任务/改时长/恢复/到点结算）都在
     * [PomodoroRunStore.settleMutex] 内完成：先更新 `_pomodoro`、再 `syncPomodoroRun()`；
     * 与闹钟/恢复路径（[PomodoroAlarmHandler]）共用同一把锁，避免互相覆盖快照或留下孤儿闹钟。
     * 这些函数仍是同步签名（内部 `viewModelScope.launch`，锁空闲时立即生效）；UI 调用无需改。
     */

    fun selectPomodoroTask(taskId: Long?) {
        viewModelScope.launch {
            PomodoroRunStore.settleMutex.withLock {
                reconcilePomodoroWithRunLocked()
                // Q4：专注运行或暂停时冻结本轮任务绑定；只能完成/重置/跳过后在下一轮改
                val state = _pomodoro.value
                if (!state.canChangeTask) {
                    android.util.Log.d("PomodoroBind", "ignored: round in progress (running=${state.running})")
                    return@withLock
                }
                _pomodoro.value = PomodoroLogic.withTask(_pomodoro.value, taskId)
                // 运行中换关联任务：run 快照也要跟着换，否则进程被杀后会按旧任务结算
                if (_pomodoro.value.running) syncPomodoroRun() else refreshWidgets()
            }
        }
    }

    fun startPomodoro(taskId: Long?) {
        viewModelScope.launch {
            PomodoroRunStore.settleMutex.withLock {
                reconcilePomodoroWithRunLocked()
                val fresh = PomodoroLogic.startFresh(
                    taskId = taskId ?: _pomodoro.value.taskId,
                    workSeconds = _workMinutes.value * 60,
                    shortBreakSeconds = _breakMinutes.value * 60,
                    longBreakSeconds = _breakMinutes.value * 3 * 60
                )
                // 工作轮第一次进入运行态：生成稳定的 workUid（贡献 ID 的 uid32）
                _pomodoro.value = if (fresh.phase == PomodoroPhase.WORK) {
                    fresh.copy(workUid = PomodoroContributionIds.newWorkUid())
                } else {
                    fresh
                }
                startTimer()
                syncPomodoroRun()
            }
        }
    }

    fun setWorkMinutes(minutes: Int) {
        viewModelScope.launch {
            PomodoroRunStore.settleMutex.withLock {
                reconcilePomodoroWithRunLocked()
                _workMinutes.value = minutes
                PomodoroPrefs.setWorkMinutes(getApplication(), minutes)
                applyDurationsLocked()
            }
        }
    }

    fun setBreakMinutes(minutes: Int) {
        viewModelScope.launch {
            PomodoroRunStore.settleMutex.withLock {
                reconcilePomodoroWithRunLocked()
                _breakMinutes.value = minutes
                PomodoroPrefs.setBreakMinutes(getApplication(), minutes)
                applyDurationsLocked()
            }
        }
    }

    /** 调用方必须持有 [PomodoroRunStore.settleMutex]（改时长会顺带重写 run 快照）。 */
    private fun applyDurationsLocked() {
        _pomodoro.value = PomodoroLogic.withDurations(
            _pomodoro.value,
            workSeconds = _workMinutes.value * 60,
            shortBreakSeconds = _breakMinutes.value * 60,
            longBreakSeconds = _breakMinutes.value * 3 * 60
        )
        // 运行中改时长：把新时长写进 run 快照，否则进程被杀后按旧参数续/结算
        if (_pomodoro.value.running) syncPomodoroRun()
        // 未运行时也要刷新：番茄钟小组件显示的是默认时长
        refreshWidgets()
    }

    fun pausePomodoro() {
        viewModelScope.launch {
            PomodoroRunStore.settleMutex.withLock {
                reconcilePomodoroWithRunLocked()
                // 在锁内取消计时：若此刻正好在到点结算，让结算先完成，别把落库事务打断
                timerJob?.cancel()
                _pomodoro.value = PomodoroLogic.pause(_pomodoro.value)
                syncPomodoroRun()
            }
        }
    }

    /**
     * 任务完成后的自动暂停：只在运行中的工作轮且绑定任务正好被完成时暂停。
     *
     * 与到点结算共用 [PomodoroRunStore.settleMutex]，避免一边结算一边暂停造成双推进/残留闹钟；
     * 暂停后 running=false，重复完成同一任务是幂等的。撤销完成不会调用这里，也不会自动继续。
     */
    private suspend fun pausePomodoroForCompletedTasks(taskIds: Set<Long>) {
        if (taskIds.isEmpty()) return
        PomodoroRunStore.settleMutex.withLock {
            // 先与 run 快照对齐：闹钟/恢复路径可能刚结算完这一轮，别拿过期状态误暂停。
            reconcilePomodoroWithRunLocked()
            val state = _pomodoro.value
            if (!PomodoroLogic.shouldPauseForCompletedTask(state, taskIds)) return@withLock
            timerJob?.cancel()
            _pomodoro.value = PomodoroLogic.pause(state)
            syncPomodoroRun()
        }
    }

    fun resumePomodoro() {
        viewModelScope.launch {
            PomodoroRunStore.settleMutex.withLock {
                reconcilePomodoroWithRunLocked()
                val resumed = PomodoroLogic.resume(_pomodoro.value)
                // 从暂停/旧快照恢复时补上 workUid（同一轮重试稳定）
                _pomodoro.value = if (resumed.phase == PomodoroPhase.WORK && resumed.workUid == null) {
                    resumed.copy(workUid = PomodoroContributionIds.newWorkUid())
                } else {
                    resumed
                }
                if (_pomodoro.value.running) startTimer()
                syncPomodoroRun()
            }
        }
    }

    fun resetPomodoro() {
        viewModelScope.launch {
            PomodoroRunStore.settleMutex.withLock {
                reconcilePomodoroWithRunLocked()
                timerJob?.cancel()
                _pomodoro.value = PomodoroLogic.reset(_pomodoro.value)
                syncPomodoroRun()
            }
        }
    }

    /** 手动跳过当前阶段（不计入番茄数）。 */
    fun skipPomodoro() {
        viewModelScope.launch {
            PomodoroRunStore.settleMutex.withLock {
                reconcilePomodoroWithRunLocked()
                // 节流：切页动画期间可能有重复的触摸事件落到按钮上，
                // 没有节流时每命中一次就会 transition 一次，"本轮"会一路累加
                val now = android.os.SystemClock.elapsedRealtime()
                android.util.Log.d(
                    "PomodoroSkip",
                    "skip called phase=${_pomodoro.value.phase} running=${_pomodoro.value.running} rounds=${_pomodoro.value.completedWorkRounds} dt=${now - lastSkipAt}"
                )
                if (now - lastSkipAt < 1500L) return@withLock
                lastSkipAt = now

                // 运行/暂停的活动轮次都可跳过；IDLE 没有可跳过的轮次。
                // 暂停时没有闹钟在跑，不会有待结算的轮次；运行中的到点结算已由上面的 reconcile 对齐。
                if (!PomodoroLogic.canSkip(_pomodoro.value)) {
                    android.util.Log.d("PomodoroSkip", "ignored: idle")
                    return@withLock
                }

                timerJob?.cancel()
                // 用 skip 而不是 transition：跳过不计入完成轮数
                _pomodoro.value = PomodoroLogic.skip(_pomodoro.value)
                syncPomodoroRun()
            }
        }
    }

    private var lastSkipAt = 0L

    /** 当前这一轮番茄在 [PomodoroRunStore] 里的 token（换阶段/暂停时更新）。 */
    private var pomodoroRunToken: String? = null

    /**
     * 把"这一轮什么时候结束"写进偏好并挂精确闹钟。
     *
     * ViewModel 活着时到点自己走；进程被杀时由闹钟把 [PomodoroAlarmHandler] 拉起来补上。
     * **调用方必须持有 [PomodoroRunStore.settleMutex]**。
     *
     * 取消旧闹钟时要同时看 `pomodoroRunToken` 和 run store 里现有的 token：闹钟/恢复路径可能
     * 已经先结算并把快照换成了休息的新 token，只取消 VM 手里的旧 token 会留下孤儿闹钟。
     */
    private fun syncPomodoroRun() {
        val app = getApplication<Application>()
        val state = _pomodoro.value
        val oldToken = pomodoroRunToken
        val existing = PomodoroRunStore.load(app)
        val staleTokens = listOfNotNull(oldToken, existing?.token).distinct()

        if (state.phase == PomodoroPhase.IDLE || state.remainingSeconds <= 0) {
            staleTokens.forEach { ReminderScheduler.cancelPomodoro(app, it) }
            PomodoroRunStore.clear(app)
            pomodoroRunToken = null
            // 番茄钟状态变化 → 刷新小组件（番茄钟 widget 下一阶段接入，这里先统一触发）
            refreshWidgets()
            return
        }

        val now = System.currentTimeMillis()
        val newToken = PomodoroRunStore.newToken()
        val isWork = state.phase == PomodoroPhase.WORK
        // 快照要带全「第几轮 / 长休多长 / 这次休息多长」：进程被杀时，闹钟/开机恢复
        // 靠它算对长休、并按剩余时间恢复运行态（之前只有短休时长，第 4 轮长休会变短休）。
        val breakSeconds = when (state.phase) {
            PomodoroPhase.SHORT_BREAK -> state.shortBreakSeconds
            PomodoroPhase.LONG_BREAK -> state.longBreakSeconds
            else -> state.shortBreakSeconds
        }
        // 来源本地归属只在工作轮第一次保存时捕获；同一 workUid 的暂停/恢复/改时长都复用
        val sameRound = existing != null && state.workUid != null && existing.workUid == state.workUid
        // P2-V3：同一 workUid 的 workStartedAt 首次冻结，暂停时长不能算进开始时刻
        val workStartedAt = if (isWork) {
            PomodoroLogic.workStartedAt(
                existingStartedAt = existing?.workStartedAt.takeIf { sameRound },
                nowMillis = now,
                workSeconds = state.workSeconds,
                remainingSeconds = state.remainingSeconds
            )
        } else now
        val startLocal = java.time.Instant.ofEpochMilli(workStartedAt)
            .atZone(java.time.ZoneId.systemDefault())
        // Q4 契约：工作轮开始时冻结任务 uuid；任务期间被删也保留原绑定（结算仍写贡献，
        // UI 按墓碑显示「原日程已删除」，而不是变成自由专注）。旧快照没有则回退当前任务表。
        val boundTaskUuid = if (!isWork) null
        else if (sameRound) existing!!.taskUuid
        else state.taskId?.let { id -> tasks.value.firstOrNull { it.id == id }?.uuid }
        val run = PomodoroRunStore.PomodoroRun(
            phase = if (isWork) PomodoroRunStore.PHASE_WORK else PomodoroRunStore.PHASE_BREAK,
            taskId = state.taskId,
            taskUuid = boundTaskUuid,
            endAt = now + state.remainingSeconds * 1000L,
            // 记开始时刻：统计按这个时间归档
            workStartedAt = workStartedAt,
            workSeconds = state.workSeconds,
            breakSeconds = breakSeconds,
            longBreakSeconds = state.longBreakSeconds,
            completedWorkRounds = state.completedWorkRounds,
            token = newToken,
            handled = false,
            workUid = state.workUid.takeIf { isWork },
            startEpochDay = if (isWork) {
                (if (sameRound) existing!!.startEpochDay else null)
                    ?: startLocal.toLocalDate().toEpochDay()
            } else null,
            startMinuteOfDay = if (isWork) {
                (if (sameRound) existing!!.startMinuteOfDay else null)
                    ?: (startLocal.hour * 60 + startLocal.minute)
            } else null,
            startTzOffsetMinutes = if (isWork) {
                (if (sameRound) existing!!.startTzOffsetMinutes else null)
                    ?: (startLocal.offset.totalSeconds / 60)
            } else null,
            paused = !state.running,
            remainingSeconds = if (state.running) 0 else state.remainingSeconds
        )
        staleTokens.forEach { ReminderScheduler.cancelPomodoro(app, it) }
        PomodoroRunStore.save(app, run)
        // 暂停态不挂闹钟：重启后仍是暂停，等用户继续或重置
        if (state.running) ReminderScheduler.schedulePomodoro(app, run.endAt, newToken)
        pomodoroRunToken = newToken
        refreshWidgets()
    }

    /**
     * App 重新打开时，如果上一轮番茄还在跑（进程被杀/被冻结/手机重启过），按快照恢复运行态：
     * 计时器继续倒计时、到点由 VM 自己结算、常驻通知/闹钟继续有效。
     * 之前这里什么都不做 → 重开 App 先从 IDLE 启动，紧接着把倒计时服务停掉，这一轮直接丢了。
     *
     * 与 [PomodoroRunStore.settleMutex] 内复查快照：`load` 到拿锁之间闹钟/恢复路径可能已经结算掉这一轮。
     */
    private suspend fun restoreRunningPomodoro(run: PomodoroRunStore.PomodoroRun) {
        val app = getApplication<Application>()
        var expiredToken: String? = null
        PomodoroRunStore.settleMutex.withLock {
            // 拿锁后复查：load 到拿锁之间，闹钟/恢复路径可能已经结算并换掉/清掉了这一轮
            val current = PomodoroRunStore.load(app) ?: return@withLock
            if (current.token != run.token || current.handled) return@withLock
            if (current.endAt <= System.currentTimeMillis() + 2_000L) {
                expiredToken = current.token
                return@withLock
            }
            val now = System.currentTimeMillis()
            val remaining = remainingSecondsUntil(current.endAt, now)
            val longBreak = current.longBreakSeconds.takeIf { it > 0 } ?: (current.breakSeconds * 3)
            val phase = if (current.phase == PomodoroRunStore.PHASE_BREAK) {
                if (current.completedWorkRounds > 0 &&
                    current.completedWorkRounds % PomodoroState.ROUNDS_BEFORE_LONG_BREAK == 0
                ) PomodoroPhase.LONG_BREAK else PomodoroPhase.SHORT_BREAK
            } else {
                PomodoroPhase.WORK
            }
            // 长休期间恢复时，shortBreakSeconds 仍应是短休时长（影响休息结束后的下一轮）
            val shortBreak = if (phase == PomodoroPhase.LONG_BREAK) {
                (longBreak / 3).coerceAtLeast(1)
            } else {
                current.breakSeconds
            }
            // 时长设置跟着快照走，下拉框显示的是正在跑的这轮口径
            _workMinutes.value = (current.workSeconds / 60).coerceAtLeast(1)
            _breakMinutes.value = (shortBreak / 60).coerceAtLeast(1)
            _pomodoro.value = PomodoroState(
                phase = phase,
                remainingSeconds = remaining,
                running = true,
                taskId = current.taskId,
                completedWorkRounds = current.completedWorkRounds,
                workSeconds = current.workSeconds,
                shortBreakSeconds = shortBreak,
                longBreakSeconds = longBreak,
                workUid = current.workUid
            )
            // 先沿用旧 token 取消旧闹钟（若还在），startTimer 到点由 VM 结算；
            // 再 syncPomodoroRun 按剩余时间重排一次，避免旧闹钟时刻与恢复后的剩余秒数不一致
            pomodoroRunToken = current.token
            startTimer()
            syncPomodoroRun()
        }
        // 读快照时还没到点，拿锁后已经到点：锁外交给统一的结算路径（别在锁内重入 handle）
        expiredToken?.let { token ->
            PomodoroAlarmHandler.handle(app, token)
            refreshTodayCount()
        }
    }

    /**
     * 进程被杀/重启后恢复**暂停**的那一轮：不启动计时、不挂闹钟，只把状态摆回「暂停」，
     * 用户可以继续（[resumePomodoro]）或重置。旧快照没有暂停标记，不会走到这里。
     */
    private suspend fun restorePausedPomodoro(run: PomodoroRunStore.PomodoroRun) {
        val app = getApplication<Application>()
        PomodoroRunStore.settleMutex.withLock {
            val current = PomodoroRunStore.load(app) ?: return@withLock
            if (current.token != run.token || current.handled || !current.paused) return@withLock
            val longBreak = current.longBreakSeconds.takeIf { it > 0 } ?: (current.breakSeconds * 3)
            val phase = phaseFromRun(current)
            val shortBreak = if (phase == PomodoroPhase.LONG_BREAK) {
                (longBreak / 3).coerceAtLeast(1)
            } else {
                current.breakSeconds
            }
            _workMinutes.value = (current.workSeconds / 60).coerceAtLeast(1)
            _breakMinutes.value = (shortBreak / 60).coerceAtLeast(1)
            _pomodoro.value = PomodoroState(
                phase = phase,
                remainingSeconds = current.remainingSeconds.coerceAtLeast(1),
                running = false,
                taskId = current.taskId,
                completedWorkRounds = current.completedWorkRounds,
                workSeconds = current.workSeconds,
                shortBreakSeconds = shortBreak,
                longBreakSeconds = longBreak,
                workUid = current.workUid
            )
            pomodoroRunToken = current.token
        }
    }

    /** run 快照 → 当前阶段（休息看轮次决定长短）。 */
    private fun phaseFromRun(run: PomodoroRunStore.PomodoroRun): PomodoroPhase =
        if (run.phase == PomodoroRunStore.PHASE_BREAK) {
            if (run.completedWorkRounds > 0 &&
                run.completedWorkRounds % PomodoroState.ROUNDS_BEFORE_LONG_BREAK == 0
            ) PomodoroPhase.LONG_BREAK else PomodoroPhase.SHORT_BREAK
        } else {
            PomodoroPhase.WORK
        }

    /**
     * 把番茄状态同步给常驻倒计时通知（运行中每秒一次）。
     *
     * - 运行中：确保前台服务在跑，并把最新 remainingSeconds 推给服务刷新通知；
     * - 暂停/重置/跳过/休息结束进入未运行态：立刻停掉服务，通知随之消失；
     * - 专注自然到点转休息时状态仍是 running=true，通知直接切到休息倒计时（不会被清空）。
     */
    private fun syncPomodoroNotice(state: PomodoroState) {
        val app = getApplication<Application>()
        val active = state.running && state.phase != PomodoroPhase.IDLE
        val snapshot = PomodoroNoticeController.Snapshot(
            phase = state.phase,
            remainingSeconds = state.remainingSeconds,
            running = state.running,
            taskId = state.taskId,
            // 与到点提醒一致：任务名从当前任务列表取，取不到（未关联/已删除）由通知文案兜底
            taskTitle = state.taskId?.let { id -> tasks.value.firstOrNull { it.id == id }?.title },
            // 供 ViewModel 销毁后服务兜底走完倒计时；运行中每秒按最新 remainingSeconds 重新推算
            endAtElapsed = if (active) {
                SystemClock.elapsedRealtime() + state.remainingSeconds * 1000L
            } else {
                0L
            }
        )
        val becameActive = active && !pomodoroNoticeActive
        pomodoroNoticeActive = active
        PomodoroNoticeController.update(snapshot)

        if (active) {
            // 上升沿（开始/继续）无条件启动一次；运行中只在服务意外不在时补启动
            val now = SystemClock.elapsedRealtime()
            if (becameActive || !PomodoroNoticeController.serviceRunning) {
                if (becameActive || now - lastNoticeStartAttemptAt > POMODORO_NOTICE_RETRY_MS) {
                    lastNoticeStartAttemptAt = now
                    PomodoroCountdownService.start(app)
                }
            }
        } else {
            // 暂停 / 重置 / 跳过 / 休息结束（未自动开始）：常驻通知立即消失
            PomodoroCountdownService.stop(app)
        }
    }

    private fun startTimer() {
        timerJob?.cancel()
        timerJob = viewModelScope.launch {
            var widgetTicks = 0
            while (true) {
                delay(1_000)
                val current = _pomodoro.value
                if (!current.running) break

                val next = PomodoroLogic.tick(current)
                if (next.phase == current.phase) {
                    _pomodoro.value = next
                    // 环进度随时间走：每 10 秒只刷新番茄 widget（全量刷新留给状态变化）
                    widgetTicks += 1
                    if (widgetTicks % POMODORO_WIDGET_REFRESH_SECONDS == 0) refreshPomodoroWidget()
                } else {
                    /*
                     * 阶段切换先结算、成功后才把状态推进到 next：
                     * 落库失败时状态停在 previous（WORK · 00:01 · running=true），下一秒 tick 再重试，
                     * 不会出现「先切到休息、失败后再回退」的通知闪烁，也不会重复发通知。
                     */
                    val keepTicking = settlePhaseChange(current, next)
                    if (!keepTicking) break
                }
                if (!_pomodoro.value.running) break
            }
        }
    }

    /**
     * 阶段切换的统一结算入口（在计时循环里调用，与闹钟/恢复路径共用 [PomodoroRunStore.settleMutex]）。
     *
     * - 本轮还属于 VM：走 [PomodoroAlarmHandler.settleWorkLocked] / [PomodoroAlarmHandler.settleBreakLocked]，
     *   先落库、成功后才推进 `_pomodoro` 与 run 快照；落库失败时**不推进**：保持 previous
     *   （WORK · 00:01 · running=true），保留 run 快照与 token，不通知、不刷新今日计数、不重写快照，
     *   下一秒 tick 再次 transition 重试（日志按 [POMODORO_RECORD_FAILURE_LOG_MS] 限流）。
     * - 闹钟/恢复路径已经先结算（token 已换 / run 已清）：这里只对齐 UI，不重复落库/通知/排闹钟。
     *
     * @return 计时循环是否继续 tick；休息结束 / 迟到结算后回到「等下一轮」返回 false。
     */
    private suspend fun settlePhaseChange(previous: PomodoroState, next: PomodoroState): Boolean {
        val app = getApplication<Application>()
        var keepTicking = false
        PomodoroRunStore.settleMutex.withLock {
            val token = pomodoroRunToken
            val run = PomodoroRunStore.load(app)
            val own = if (token != null) {
                run != null && run.token == token
            } else {
                // 升级前 / 异常路径：VM 没拿到过 run 快照；按「自己负责」处理（落库时 runToken 记 null）
                run == null
            }
            if (!own) {
                keepTicking = alignWithExternalSettlement(previous, next, run)
                return@withLock
            }

            if (previous.phase == PomodoroPhase.WORK) {
                // 兼容没有 run 快照的旧/异常路径：按 previous 补一个 WORK run 交给统一结算
                val effectiveRun = run ?: syntheticWorkRun(previous)
                when (val result = PomodoroAlarmHandler.settleWorkLocked(app, effectiveRun)) {
                    is PomodoroAlarmHandler.WorkSettleResult.RecordFailed -> {
                        // 失败不推进：保持 previous（00:01 / running=true）、保留 run 快照与 token；
                        // 不 showPomodoro、不 refresh 计数、不 syncPomodoroRun。
                        // 状态本来就停在 previous（没先写 next），这里只需限流日志 + 刷新常驻通知的
                        // 截止时刻（内容仍是 00:01），避免常驻服务按旧 endAtElapsed 兜底到点把通知收掉。
                        val rolledBack = previous.copy(remainingSeconds = 1, running = true)
                        _pomodoro.value = rolledBack
                        logPomodoroRecordFailure(result.error)
                        syncPomodoroNotice(rolledBack)
                        keepTicking = true
                    }
                    is PomodoroAlarmHandler.WorkSettleResult.Settled -> {
                        refreshTodayCount()
                        val breakRun = result.nextRun
                        if (breakRun != null) {
                            // 休息窗口还开着：按快照 endAt 对齐剩余秒数（与闹钟路径看到的完全一致）
                            _pomodoro.value = next.copy(
                                remainingSeconds = remainingSecondsUntil(breakRun.endAt, System.currentTimeMillis()),
                                completedWorkRounds = breakRun.completedWorkRounds
                            )
                            pomodoroRunToken = breakRun.token
                            keepTicking = true
                        } else {
                            // 休息窗口已经过去（Doze/关机延迟超过整段休息）或本来没有休息：
                            // 不进入休息，回到「专注结束、等下一轮」，保持已完成的轮数
                            _pomodoro.value = next.copy(
                                phase = PomodoroPhase.WORK,
                                remainingSeconds = previous.workSeconds,
                                running = false
                            )
                            pomodoroRunToken = null
                            keepTicking = false
                        }
                    }
                }
            } else {
                // 休息结束：与闹钟路径同一套结算（发「休息结束」+ 清快照）
                PomodoroAlarmHandler.settleBreakLocked(app, token)
                _pomodoro.value = next
                pomodoroRunToken = null
                keepTicking = false
            }
        }
        // 自然结束（专注→休息 / 休息→回到专注 / 闹钟先结算）也在这里补一次 widget 刷新
        refreshWidgets()
        return keepTicking
    }

    /**
     * 用户操作前先把 VM 状态与 run 快照对齐（调用方必须持有 [PomodoroRunStore.settleMutex]）。
     *
     * 闹钟/恢复路径可能在 VM 两次 tick 之间先结算完（换 token 或清 run），而 VM 还停在旧的 WORK/休息态；
     * 不先对齐就暂停/重置/改时长/跳过，会把新快照覆盖掉，甚至把已经结算过的 WORK·00:01 再记一次番茄。
     */
    private suspend fun reconcilePomodoroWithRunLocked() {
        val app = getApplication<Application>()
        val state = _pomodoro.value
        if (!state.running) return
        val token = pomodoroRunToken
        val run = PomodoroRunStore.load(app)
        val consistent = if (token != null) run != null && run.token == token else run == null
        if (consistent) return
        // 对齐逻辑与「到点 tick 时发现已被别处结算」完全一致：按当前状态的下一阶段推演 next 再对齐
        alignWithExternalSettlement(state, PomodoroLogic.transition(state), run)
    }

    /**
     * 闹钟/恢复路径已经先结算了这一轮：只对齐 UI，不重复落库/通知/排闹钟。
     *
     * @param previous 触发这次阶段切换前的状态；[next] 是 VM 本地推演的下一阶段（用于取阶段类型/轮数）。
     * @param run 当前 run store 内容；null 表示已被结算方清掉（或休息窗口已过）。
     * @return 计时循环是否继续 tick。
     */
    private suspend fun alignWithExternalSettlement(
        previous: PomodoroState,
        next: PomodoroState,
        run: PomodoroRunStore.PomodoroRun?
    ): Boolean {
        val now = System.currentTimeMillis()
        if (previous.phase == PomodoroPhase.WORK) {
            // 专注已在别处结算（「专注完成」通知也由结算方发过）：只刷新今日计数，不再发通知
            refreshTodayCount()
            return when {
                run == null -> {
                    // 休息窗口已经过去被清掉（或本来没休息）：回到「专注结束、等下一轮」
                    _pomodoro.value = next.copy(
                        phase = PomodoroPhase.WORK,
                        remainingSeconds = previous.workSeconds,
                        running = false
                    )
                    pomodoroRunToken = null
                    false
                }
                run.phase == PomodoroRunStore.PHASE_BREAK -> {
                    // 结算方已把下一阶段写成休息：按快照 endAt 对齐剩余秒数，交回 VM 计时
                    _pomodoro.value = next.copy(
                        remainingSeconds = remainingSecondsUntil(run.endAt, now),
                        completedWorkRounds = run.completedWorkRounds
                    )
                    pomodoroRunToken = run.token
                    true
                }
                else -> {
                    // 快照已换成新一轮 WORK（极端并发）：以快照为准对齐；旧计时循环退出，交给新一轮
                    _pomodoro.value = workStateFromRun(run, previous, now)
                    pomodoroRunToken = run.token
                    false
                }
            }
        }
        // 休息结束：结算方（闹钟/恢复）已清 run 并发过「休息结束」，这里不重复发
        return when {
            run == null -> {
                _pomodoro.value = next
                pomodoroRunToken = null
                false
            }
            run.phase == PomodoroRunStore.PHASE_WORK -> {
                // 新一轮 WORK 已在别处开始（极端并发）：对齐 UI，旧计时循环退出
                _pomodoro.value = workStateFromRun(run, previous, now)
                pomodoroRunToken = run.token
                false
            }
            else -> {
                // 休息快照被换成另一个 BREAK（极端并发）：保持当前休息阶段类型，按快照剩余时间继续
                _pomodoro.value = previous.copy(
                    remainingSeconds = remainingSecondsUntil(run.endAt, now),
                    running = true,
                    taskId = run.taskId,
                    completedWorkRounds = run.completedWorkRounds
                )
                pomodoroRunToken = run.token
                true
            }
        }
    }

    /** 剩余秒数向上取整，至少 1 秒（与恢复/闹钟对齐口径一致）。 */
    private fun remainingSecondsUntil(endAt: Long, now: Long): Int =
        (((endAt - now) + 999L) / 1000L).toInt().coerceAtLeast(1)

    /** 极端并发下按快照对齐到新一轮 WORK（旧计时循环应退出，由创建这轮快照的计时循环负责）。 */
    private fun workStateFromRun(
        run: PomodoroRunStore.PomodoroRun,
        previous: PomodoroState,
        now: Long
    ): PomodoroState = PomodoroState(
        phase = PomodoroPhase.WORK,
        remainingSeconds = remainingSecondsUntil(run.endAt, now),
        running = true,
        taskId = run.taskId,
        completedWorkRounds = run.completedWorkRounds,
        workSeconds = run.workSeconds,
        shortBreakSeconds = previous.shortBreakSeconds,
        longBreakSeconds = previous.longBreakSeconds
    )

    /** 兼容旧/异常路径：没有 run 快照时按当前 WORK 状态补一个（token 为空 → 落库 runToken 记 null）。 */
    private fun syntheticWorkRun(previous: PomodoroState): PomodoroRunStore.PomodoroRun {
        val now = System.currentTimeMillis()
        val elapsed = (previous.workSeconds - previous.remainingSeconds.coerceAtLeast(1)).coerceAtLeast(0)
        val local = java.time.Instant.ofEpochMilli(now - elapsed * 1000L)
            .atZone(java.time.ZoneId.systemDefault())
        return PomodoroRunStore.PomodoroRun(
            phase = PomodoroRunStore.PHASE_WORK,
            taskId = previous.taskId,
            taskUuid = previous.taskId?.let { id -> tasks.value.firstOrNull { it.id == id }?.uuid },
            endAt = now,
            workStartedAt = now - elapsed * 1000L,
            workSeconds = previous.workSeconds,
            breakSeconds = previous.shortBreakSeconds,
            token = "",
            handled = false,
            longBreakSeconds = previous.longBreakSeconds,
            completedWorkRounds = previous.completedWorkRounds,
            workUid = previous.workUid,
            startEpochDay = local.toLocalDate().toEpochDay(),
            startMinuteOfDay = local.hour * 60 + local.minute,
            startTzOffsetMinutes = local.offset.totalSeconds / 60
        )
    }

    /** 连续落库失败时每秒都会重试：日志按 [POMODORO_RECORD_FAILURE_LOG_MS] 限流，避免刷屏。 */
    private fun logPomodoroRecordFailure(error: Throwable) {
        val now = SystemClock.elapsedRealtime()
        if (now - lastPomodoroRecordFailureLogAt >= POMODORO_RECORD_FAILURE_LOG_MS) {
            lastPomodoroRecordFailureLogAt = now
            android.util.Log.w("Pomodoro", "记录番茄失败，保持 00:01 重试（run 快照保留）", error)
        }
    }

    private suspend fun refreshTodayCount() {
        // 统计来源是贡献（跨端并集），不再读原始会话
        _todayPomodoroCount.value = dao.contributionCountOn(Today.today.value.toEpochDay())
        refreshWidgets()
    }

    override fun onCleared() {
        // 只注销回调，不强行停服务：服务会按最后一次快照的截止时刻把本轮倒计时走完
        // （到点仍由既有精确闹钟 + PomodoroAlarmHandler 兜底）；重新打开 App 时新的 ViewModel
        // 会按当前状态（IDLE）把通知收掉。
        PomodoroAutoPause.unregister(pomodoroAutoPauseListener)
        PomodoroNoticeController.unregisterCallbacks(pomodoroNoticeActions)
        TimetablePrefs.unregisterListener(getApplication(), timetablePrefsListener)
        AppearancePrefs.unregisterListener(getApplication(), appearancePrefsListener)
        super.onCleared()
    }

    companion object {
        /**
         * 跨天时某个「日期选择」的跟随规则（纯函数，便于单测）：
         * 只有它原本显示的是旧今天时才跟到新今天；用户手选了其它日期则保留。
         */
        internal fun followedDate(
            current: LocalDate,
            previousToday: LocalDate,
            newToday: LocalDate
        ): LocalDate = if (current == previousToday) newToday else current
    }
}

/** 删除撤销：习惯与其全部日志在同一事务里整体写回（清空 hlc/origin 让本地同步管线重新记录）。 */
internal suspend fun restoreHabitUndo(
    db: AppDatabase,
    dao: app.quipo.data.HabitDao,
    habits: List<Habit>,
    logs: List<HabitLog>
) {
    db.withTransaction {
        habits.forEach { dao.upsert(it.copy(hlc = "", origin = "")) }
        dao.addLogs(logs.map { it.copy(hlc = "", origin = "") })
    }
}

/** 删除撤销：备忘整条写回（保留 id/text/title/时间关系，清空 hlc/origin）。 */
internal suspend fun restoreMemoUndo(
    db: AppDatabase,
    dao: app.quipo.data.HabitDao,
    memos: List<app.quipo.data.Memo>
) {
    db.withTransaction {
        memos.forEach { dao.upsertMemo(it.copy(hlc = "", origin = "")) }
    }
}
