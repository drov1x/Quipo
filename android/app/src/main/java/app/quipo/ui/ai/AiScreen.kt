package app.quipo.ui.ai

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.exclude
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Menu
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.quipo.ai.AiRuntime
import app.quipo.ai.AiUiState
import app.quipo.ai.model.AiEntityRef
import app.quipo.ai.model.AiEntry
import app.quipo.ai.model.AiImageRef
import app.quipo.ai.model.AiPermission
import app.quipo.ai.model.PendingImage
import app.quipo.ai.tools.DeleteDecision
import app.quipo.ai.tools.DeleteKind
import app.quipo.data.Task
import app.quipo.data.TaskOccurrence
import app.quipo.ui.components.AddTaskButton
import app.quipo.ui.theme.Space
import kotlinx.coroutines.launch
import java.time.LocalDate
import java.time.LocalTime

/**
 * AI 助手页。
 *
 * - 左栏（竖屏抽屉 / 宽屏常驻）是会话历史；
 * - 中栏是配置卡（未配置 Key）或欢迎空态 / 消息流 + 贴底输入区；
 * - 删除确认、用量弹层、AI 设置、图片大图都在本页内处理。
 *
 * 所有 AI 状态都来自核心层 [AiRuntime]：页面进出、切会话都不会丢正在进行的回合。
 */
@Composable
fun AiScreen(
    runtime: AiRuntime,
    modifier: Modifier = Modifier,
    /** 当前任务/occurrence 快照：仅用于删除确认弹窗判断重复历史（不改变 AI 页样式）。 */
    tasks: List<Task> = emptyList(),
    occurrences: List<TaskOccurrence> = emptyList(),
    /** 有 dock 时输入区至少抬到 dock 上方（dock 不存在传 0）；键盘更高时以键盘为准。 */
    dockInset: Dp = 0.dp,
    /** AI 不在底栏时（从设置进入）显示独立 +。 */
    standalonePlus: Boolean = false,
    /** 底部快捷输入带过来的待发文本（未配置 Key 时保留，不丢）。 */
    pendingPrompt: String? = null,
    onPendingPromptConsumed: () -> Unit = {},
    onOpenTask: (AiEntityRef) -> Unit = {},
    onOpenList: (AiEntityRef) -> Unit = {}
) {
    val state by runtime.state.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    // 会话侧栏在右侧：竖屏是右侧滑出的遮罩抽屉，宽屏常驻右栏
    var drawerOpen by rememberSaveable { mutableStateOf(false) }

    BackHandler(enabled = drawerOpen) { drawerOpen = false }

    var input by rememberSaveable { mutableStateOf("") }
    var images by remember { mutableStateOf<List<PendingImage>>(emptyList()) }
    var thinking by rememberSaveable { mutableStateOf(true) }
    var imagePickerSignal by remember { mutableIntStateOf(0) }
    var localError by remember { mutableStateOf<String?>(null) }
    var previewImage by remember { mutableStateOf<AiImageRef?>(null) }
    var usageEntry by remember { mutableStateOf<AiEntry.Assistant?>(null) }
    var showSettings by remember { mutableStateOf(false) }
    var confirmClearAll by remember { mutableStateOf(false) }
    var sessionToDelete by remember { mutableStateOf<app.quipo.ai.model.AiSessionSummary?>(null) }

    val entries = state.currentSession?.entries.orEmpty()
    val listState = rememberLazyListState()

    // 默认深度思考跟随设置；用户在输入区临时切换后不被覆盖，除非默认值本身改了
    LaunchedEffect(state.settings.defaultThinkingEnabled) {
        thinking = state.settings.defaultThinkingEnabled
    }

    /*
     * 切会话/新对话：清空输入框与待发图片。
     *
     * 只在「之前已经有一个会话」时清空：首次进入页面时核心层会异步选中最近会话
     * （null → id），那不是用户切换，不能把快捷输入带过来的待发文本冲掉。
     */
    var lastSessionId by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(state.currentSessionId) {
        val previous = lastSessionId
        lastSessionId = state.currentSessionId
        if (previous != null && previous != state.currentSessionId) {
            input = ""
            images = emptyList()
            localError = null
        }
    }

    // 底部快捷输入的待发文本：保留在输入框里（配置完 Key 后可直接发送）
    LaunchedEffect(pendingPrompt) {
        if (!pendingPrompt.isNullOrBlank()) {
            input = pendingPrompt
            onPendingPromptConsumed()
        }
    }

    // 本地错误（图片校验等）自动消失
    LaunchedEffect(localError) {
        if (localError != null) {
            kotlinx.coroutines.delay(5_000)
            localError = null
        }
    }

    // 删除/开始新课表确认：AI 页在前台才 attach；离开时取消
    DisposableEffect(Unit) {
        runtime.attachDeleteUi()
        onDispose {
            runtime.cancelPendingDelete()
            runtime.cancelPendingTimetableStart()
            runtime.detachDeleteUi()
        }
    }
    // 权限切换时取消待确认的删除 / 开始新课表
    LaunchedEffect(state.permission) {
        if (state.pendingDelete != null) runtime.cancelPendingDelete()
        if (state.pendingTimetableStart != null) runtime.cancelPendingTimetableStart()
    }

    // 新内容自动滚到底（用户翻上去看历史时不打扰）
    LaunchedEffect(entries.size, state.streaming.text.length / 160, state.toolSteps.size) {
        val total = listState.layoutInfo.totalItemsCount
        if (total == 0) return@LaunchedEffect
        val lastVisible = listState.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: 0
        if (lastVisible >= total - 2) {
            listState.scrollToItem(total - 1)
        }
    }
    LaunchedEffect(state.currentSessionId) {
        val total = listState.layoutInfo.totalItemsCount
        if (total > 0) listState.scrollToItem(total - 1)
    }

    val onTogglePermission = {
        val next = if (state.permission == AiPermission.READ_WRITE) {
            AiPermission.READ_ONLY
        } else {
            AiPermission.READ_WRITE
        }
        if (next == AiPermission.READ_ONLY) {
            runtime.cancelPendingDelete()
            runtime.cancelPendingTimetableStart()
        }
        runtime.updatePermission(next)
    }

    val onSend: () -> Unit = {
        val text = input.trim()
        if (text.isNotEmpty() || images.isNotEmpty()) {
            runtime.send(
                text = text,
                images = images,
                permission = state.permission,
                thinkingEnabled = thinking
            )
            input = ""
            images = emptyList()
        }
    }

    val onSelectSession: (String) -> Unit = { id ->
        runtime.selectSession(id)
        input = ""
        images = emptyList()
        drawerOpen = false
    }

    BoxWithConstraints(modifier.fillMaxSize()) {
        val wide = maxWidth >= 720.dp
        // 宽屏常驻右栏，抽屉状态不需要保留（避免转屏回来又弹开）
        LaunchedEffect(wide) { if (wide) drawerOpen = false }

        val railContent: @Composable () -> Unit = {
            AiSessionRail(
                sessions = state.sessions,
                currentSessionId = state.currentSessionId,
                onSelect = onSelectSession,
                onDelete = { id -> sessionToDelete = state.sessions.firstOrNull { it.id == id } },
                onClearAll = {
                    confirmClearAll = true
                    drawerOpen = false
                },
                onOpenSettings = {
                    showSettings = true
                    drawerOpen = false
                },
                modifier = Modifier.fillMaxHeight()
            )
        }

        val chatPane: @Composable () -> Unit = {
            AiChatPane(
                state = state,
                runtime = runtime,
                wide = wide,
                dockInset = dockInset,
                standalonePlus = standalonePlus,
                input = input,
                onInputChange = { input = it },
                images = images,
                onImagesChange = { images = it },
                thinking = thinking,
                onToggleThinking = { thinking = !thinking },
                onTogglePermission = onTogglePermission,
                imagePickerSignal = imagePickerSignal,
                localError = localError,
                onError = { localError = it },
                onOpenImage = { previewImage = it },
                onOpenUsage = { usageEntry = it },
                onOpenDrawer = { drawerOpen = true },
                onSend = onSend,
                onStop = { runtime.stop() },
                onRetry = {
                    runtime.retry(permission = state.permission, thinkingEnabled = thinking)
                },
                onCheckKey = { showSettings = true },
                onQuickPrompt = { prompt, pickImage ->
                    input = prompt
                    if (pickImage) imagePickerSignal++
                },
                onOpenTask = onOpenTask,
                onOpenList = onOpenList,
                entries = entries,
                listState = listState
            )
        }

        if (wide) {
            /*
             * 宽屏右侧会话栏是一整列不透明 Surface，而底部悬浮 dock/+ 是画在整屏中央的：
             * 屏幕较窄的宽屏（手机横屏、平板竖屏等）下，dock 右端的 + 会落到会话栏上，
             * 看起来就像 + 后面莫名多了一块不透明背景。dock 可见时（dockInset > 0）
             * 让会话栏和分隔线在底部让出这段，+ 仍浮在页面背景上。
             */
            val railBottomInset = if (dockInset > 0.dp) dockInset else 0.dp
            Row(Modifier.fillMaxSize()) {
                Box(Modifier.weight(1f).fillMaxHeight()) { chatPane() }
                Box(
                    Modifier
                        .width(1.dp)
                        .fillMaxHeight()
                        .padding(bottom = railBottomInset)
                        .background(MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
                )
                // 宽屏：会话栏常驻在**右侧**
                Surface(
                    color = MaterialTheme.colorScheme.surfaceContainerLow,
                    modifier = Modifier
                        .width(280.dp)
                        .fillMaxHeight()
                        .padding(bottom = railBottomInset)
                ) {
                    railContent()
                }
            }
        } else {
            // 竖屏：聊天区 + 右侧遮罩抽屉（右侧滑入，点遮罩/返回关闭）
            /*
             * 注意：不做「右边缘左滑打开」手势——右侧边缘内滑是系统返回手势，会直接退出页面。
             * 打开用右上角按钮；关闭用遮罩、返回键或面板上右滑。
             */
            Box(Modifier.fillMaxSize()) {
                chatPane()
                AnimatedVisibility(
                    visible = drawerOpen,
                    enter = fadeIn(),
                    exit = fadeOut()
                ) {
                    Box(
                        Modifier
                            .fillMaxSize()
                            .background(MaterialTheme.colorScheme.scrim.copy(alpha = 0.32f))
                            .clickable(
                                interactionSource = remember { MutableInteractionSource() },
                                indication = null
                            ) { drawerOpen = false }
                    )
                }
                AnimatedVisibility(
                    visible = drawerOpen,
                    enter = slideInHorizontally(initialOffsetX = { it }),
                    exit = slideOutHorizontally(targetOffsetX = { it }),
                    modifier = Modifier.align(Alignment.CenterEnd)
                ) {
                    Surface(
                        color = MaterialTheme.colorScheme.surface,
                        shape = RoundedCornerShape(topStart = 24.dp, bottomStart = 24.dp),
                        shadowElevation = 12.dp,
                        modifier = Modifier
                            .width(300.dp)
                            .fillMaxHeight()
                            // 在面板上向右滑 → 关闭
                            .pointerInput(Unit) {
                                var total = 0f
                                detectHorizontalDragGestures(
                                    onDragStart = { total = 0f },
                                    onHorizontalDrag = { _, dragAmount -> total += dragAmount },
                                    onDragEnd = {
                                        if (total > AI_QUICK_OPEN_THRESHOLD_DP.dp.toPx()) {
                                            drawerOpen = false
                                        }
                                    }
                                )
                            }
                    ) {
                        railContent()
                    }
                }
            }
        }
    }

    // ---------------- 弹窗 / 弹层 ----------------

    state.pendingDelete?.let { pending ->
        val repeatHistoryIds = remember(pending.request, tasks, occurrences) {
            AiDeleteFormat.repeatHistoryTaskIds(
                taskIds = pending.request.items
                    .filter { it.kind == DeleteKind.TASK }
                    .map { it.id },
                tasks = tasks,
                occurrences = occurrences
            )
        }
        AiDeleteConfirmDialog(
            request = pending.request,
            expiresAt = pending.expiresAt,
            repeatHistoryIds = repeatHistoryIds,
            onDecision = { decision -> runtime.respondToDelete(decision) }
        )
    }

    state.pendingTimetableStart?.let { pending ->
        TimetableStartConfirmDialog(
            request = pending.request,
            expiresAt = pending.expiresAt,
            onDecision = { decision -> runtime.respondToTimetableStart(decision) }
        )
    }

    if (confirmClearAll) {
        AiConfirmDialog(
            title = "清空全部对话？",
            message = "所有会话和图片都会从本机删除（不会同步到其它设备），且不可恢复。",
            confirmText = "清空",
            destructive = true,
            onConfirm = { runtime.clearSessions() },
            onDismiss = { confirmClearAll = false }
        )
    }

    sessionToDelete?.let { session ->
        AiConfirmDialog(
            title = "删除这段对话？",
            message = sessionDeleteMessage(session.title),
            confirmText = "删除",
            destructive = true,
            onConfirm = { runtime.deleteSession(session.id) },
            onDismiss = { sessionToDelete = null }
        )
    }

    if (showSettings) {
        AiSettingsSheet(
            runtime = runtime,
            state = state,
            onDismiss = { showSettings = false }
        )
    }

    usageEntry?.let { entry ->
        AiUsageSheet(
            entry = entry,
            permission = state.permission,
            modelName = runtime.preset.modelDisplayName,
            stats = turnStats(entries, entry.id),
            onDismiss = { usageEntry = null }
        )
    }

    previewImage?.let { ref ->
        AiImagePreviewDialog(
            ref = ref,
            file = runtime.imageFile(ref),
            onDismiss = { previewImage = null }
        )
    }
}

// ---------------------------------------------------------------------------
// 中栏
// ---------------------------------------------------------------------------

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun AiChatPane(
    state: AiUiState,
    runtime: AiRuntime,
    wide: Boolean,
    dockInset: Dp,
    standalonePlus: Boolean,
    input: String,
    onInputChange: (String) -> Unit,
    images: List<PendingImage>,
    onImagesChange: (List<PendingImage>) -> Unit,
    thinking: Boolean,
    onToggleThinking: () -> Unit,
    onTogglePermission: () -> Unit,
    imagePickerSignal: Int,
    localError: String?,
    onError: (String) -> Unit,
    onOpenImage: (AiImageRef) -> Unit,
    onOpenUsage: (AiEntry.Assistant) -> Unit,
    onOpenDrawer: () -> Unit,
    onSend: () -> Unit,
    onStop: () -> Unit,
    onRetry: () -> Unit,
    onCheckKey: () -> Unit,
    onQuickPrompt: (String, Boolean) -> Unit,
    onOpenTask: (AiEntityRef) -> Unit,
    onOpenList: (AiEntityRef) -> Unit,
    entries: List<AiEntry>,
    listState: androidx.compose.foundation.lazy.LazyListState
) {
    Column(Modifier.fillMaxSize()) {
        // ---------------- 顶部栏（与其它页面一致的大标题样式；菜单在右上角） ----------------
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = Space.pageGutter, end = Space.s, top = Space.pageTop),
            verticalAlignment = Alignment.Top
        ) {
            Column(Modifier.weight(1f)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        "AI 助手",
                        style = MaterialTheme.typography.displaySmall,
                        color = MaterialTheme.colorScheme.onBackground
                    )
                    Spacer(Modifier.width(Space.s))
                    Surface(
                        shape = RoundedCornerShape(50),
                        color = MaterialTheme.colorScheme.primaryContainer
                    ) {
                        Text(
                            runtime.preset.modelDisplayName,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onPrimaryContainer,
                            modifier = Modifier.padding(horizontal = Space.s, vertical = 3.dp)
                        )
                    }
                }
                Text(
                    "识图 · 工具调用 · 深度思考",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            if (!wide) {
                IconButton(onClick = onOpenDrawer, modifier = Modifier.size(Space.touchMin)) {
                    Icon(Icons.Default.Menu, contentDescription = "会话列表")
                }
            }
        }

        /*
         * 内容占满剩余高度，输入区是悬浮在它上面的**透明**浮层：
         * - 消息列表 / 配置卡 / 欢迎态底部按浮层实际高度留白，最后一条能完整滚到输入框上方；
         * - 浮层自身没有背景，只有输入卡片与独立 + 按各自形状绘制，周围区域透出正文；
         * - 底部总留白 = max(键盘高于导航栏的部分 + Space.s, dockInset)：
         *   键盘比 dock 高时输入区贴键盘上方 Space.s，键盘降到 dock 以下时停在 dock 顶部，
         *   无键盘时正好在 dock 上方 dockInset（dockInset = 0 时退化为纯键盘跟随）。
         *   IME 高度只在 layout/inset 动画阶段解析，composition 不读它，聊天列表不会逐帧重组。
         */
        val keyboardOnly = keyboardOnlyInsets()
        val density = LocalDensity.current
        /*
         * 与固定 Spacer(Space.s) 配合：底部 = Space.s + max(keyboardOnly, dockInset - Space.s)。
         *
         * 注意 windowInsetsPadding 会扣掉父级已经 consumeWindowInsets 消费的 inset：
         * NavHost 上 consumeWindowInsets(Scaffold innerPadding) 已消费掉底部导航栏，
         * 所以固定的 dock 预留必须补回导航栏高度，否则会被折扣一个导航栏
         * （无键盘时整体低约 24dp，输入卡片压到 dock 上）。
         * 导航栏高度是静态值，只在 composition 读一次；IME 高度仍只在 layout/inset 动画阶段解析，
         * 聊天列表不会随键盘动画逐帧重组。
         */
        val navBarsBottomPx = WindowInsets.navigationBars.getBottom(density)
        val dockReservePx = with(density) {
            val reserve = (dockInset - Space.s).coerceAtLeast(0.dp).roundToPx()
            // dockInset = 0（没有 dock）时保持纯键盘跟随，与旧行为逐像素一致
            if (reserve > 0) reserve + navBarsBottomPx else 0
        }
        val bottomInsets = keyboardOnly.union(WindowInsets(0, 0, 0, dockReservePx))
        var overlayHeightPx by remember { mutableIntStateOf(0) }
        val overlayDp = with(density) { overlayHeightPx.toDp() }
        val contentBottom = overlayDp + Space.m

        Box(
            Modifier
                .weight(1f)
                .fillMaxWidth()
                // 竖屏：在聊天内容上向左滑也能召唤右侧会话栏（向右滑则关闭）。
                // 不用右边缘起手，避免和系统返回手势冲突。
                .pointerInput(wide) {
                    if (wide) return@pointerInput
                    var total = 0f
                    detectHorizontalDragGestures(
                        onDragStart = { total = 0f },
                        onHorizontalDrag = { change, dragAmount ->
                            total += dragAmount
                            if (total < 0f) change.consume()
                        },
                        onDragEnd = {
                            if (total < -AI_QUICK_OPEN_THRESHOLD_DP.dp.toPx()) onOpenDrawer()
                            total = 0f
                        },
                        onDragCancel = { total = 0f }
                    )
                }
        ) {
            when {
                !state.hasApiKey -> AiConfigCard(
                    runtime = runtime,
                    state = state,
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(bottom = contentBottom)
                )

                entries.isEmpty() && !state.streaming.active -> WelcomeEmptyState(
                    thinking = thinking,
                    permission = state.permission,
                    onQuickPrompt = onQuickPrompt,
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(bottom = contentBottom)
                )

                else -> androidx.compose.foundation.text.selection.SelectionContainer {
                    AiChatList(
                        entries = entries,
                        streaming = state.streaming,
                        toolSteps = state.toolSteps,
                        lastError = state.lastError,
                        thinkingSeconds = state.thinkingSeconds,
                        imageLoader = { ref -> runtime.imageFile(ref) },
                        onOpenImage = onOpenImage,
                        onOpenTask = onOpenTask,
                        onOpenList = onOpenList,
                        onRetry = onRetry,
                        onCheckKey = onCheckKey,
                        onOpenUsage = onOpenUsage,
                        listState = listState,
                        contentPaddingBottom = contentBottom
                    )
                }
            }

            // ---------------- 悬浮输入区（透明背景） ----------------
            Column(
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .fillMaxWidth()
                    .onSizeChanged { overlayHeightPx = it.height }
                    .windowInsetsPadding(bottomInsets)
            ) {
                if (localError != null) {
                    Text(
                        text = localError,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.error,
                        modifier = Modifier.padding(horizontal = Space.l, vertical = Space.xs)
                    )
                }
                if (state.lastError != null && entries.isEmpty() && !state.streaming.active) {
                    Box(Modifier.padding(horizontal = Space.l, vertical = Space.xs)) {
                        ErrorBar(error = state.lastError, onRetry = onRetry, onCheckKey = onCheckKey)
                    }
                }

                // 独立 +（AI 不在底栏 / 没有 dock 时）：在输入框上方、右上对齐、紧贴输入框
                if (standalonePlus) {
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .padding(horizontal = Space.l),
                        horizontalArrangement = Arrangement.End
                    ) {
                        AddTaskButton(
                            onClick = {
                                runtime.newSession()
                                onInputChange("")
                                onImagesChange(emptyList())
                            },
                            contentDescription = "新建对话"
                        )
                    }
                    Spacer(Modifier.height(8.dp))
                }

                AiComposer(
                    text = input,
                    onTextChange = onInputChange,
                    images = images,
                    onImagesChange = onImagesChange,
                    thinking = thinking,
                    onToggleThinking = onToggleThinking,
                    permission = state.permission,
                    onTogglePermission = onTogglePermission,
                    streaming = state.streaming.active,
                    canSend = state.hasApiKey && !state.busy,
                    onSend = onSend,
                    onStop = onStop,
                    onError = onError,
                    imagePickerSignal = imagePickerSignal
                )

                Spacer(Modifier.height(Space.s))
            }
        }
    }
}

/**
 * 键盘高度（IME 底部 inset 减去导航栏）：页面本身已经让出了导航栏，
 * 这里只补「键盘高出导航栏」的那部分，避免重复留白。
 */
@OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
@Composable
private fun keyboardOnlyInsets(): WindowInsets {
    val ime = WindowInsets.ime.only(WindowInsetsSides.Bottom)
    val nav = WindowInsets.navigationBars.only(WindowInsetsSides.Bottom)
    return ime.exclude(nav)
}

// ---------------------------------------------------------------------------
// 欢迎空态
// ---------------------------------------------------------------------------

private data class QuickPrompt(val text: String, val pickImage: Boolean = false)

@Composable
private fun WelcomeEmptyState(
    thinking: Boolean,
    permission: AiPermission,
    onQuickPrompt: (String, Boolean) -> Unit,
    modifier: Modifier = Modifier
) {
    val now = LocalTime.now()
    val today = app.quipo.ui.repeat.LocalToday.current
    val prompts = listOf(
        QuickPrompt("今天有什么安排？"),
        QuickPrompt("帮我整理这周的待办"),
        QuickPrompt("把这张考试表做成日程", pickImage = true),
        QuickPrompt("新建一个清单并加几件事")
    )

    Column(
        modifier = modifier
            .verticalScroll(rememberScrollState())
            .padding(horizontal = Space.l, vertical = Space.m)
    ) {
        Text(
            text = "${greetingFor(now.hour)}，我是 Quipo 的 AI 助手",
            style = MaterialTheme.typography.headlineSmall,
            color = MaterialTheme.colorScheme.onSurface
        )
        Spacer(Modifier.height(Space.xs))
        Text(
            text = dateLine(today),
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Spacer(Modifier.height(Space.s))
        Text(
            text = "我可以读你的日程、清单、习惯和备忘，也能帮你新建或整理；删除前一定会先问你。",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )

        Spacer(Modifier.height(Space.l))

        // 2×2 快捷提示卡
        prompts.chunked(2).forEach { rowItems ->
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(Space.s)
            ) {
                rowItems.forEach { prompt ->
                    Surface(
                        onClick = { onQuickPrompt(prompt.text, prompt.pickImage) },
                        shape = RoundedCornerShape(18.dp),
                        color = MaterialTheme.colorScheme.surfaceContainerLow,
                        modifier = Modifier
                            .weight(1f)
                            .height(72.dp)
                    ) {
                        Column(Modifier.padding(Space.m)) {
                            Text(
                                text = prompt.text,
                                style = MaterialTheme.typography.bodyMedium,
                                fontWeight = FontWeight.Medium,
                                color = MaterialTheme.colorScheme.onSurface,
                                maxLines = 2
                            )
                            if (prompt.pickImage) {
                                Spacer(Modifier.height(Space.xxs))
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    AiImageGlyph(
                                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                        size = 13
                                    )
                                    Spacer(Modifier.width(4.dp))
                                    Text(
                                        "点选图片并预填提示",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                            }
                        }
                    }
                }
                if (rowItems.size == 1) Spacer(Modifier.weight(1f))
            }
            Spacer(Modifier.height(Space.s))
        }

        Spacer(Modifier.height(Space.m))
        Text(
            text = "DeepSeek Flash · 深度思考 ${if (thinking) "开" else "关"} · " +
                if (permission == AiPermission.READ_WRITE) "读写（删除需确认）" else "只读",
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}

/** 供 ScheduleApp 复用的 AI 页键盘/底栏间距常量。 */
object AiLayout {
    /**
     * dock 常驻时输入区底部的留白。
     *
     * dock 行 = 底部 16dp + dock 高约 52dp，所以 dock 顶边在页面底部上方约 68dp；
     * 再留 16dp 让「输入框 → dock」与「dock → 页面底部」的间距一致，
     * 减去输入卡自身 4dp 的下边呼吸空间 = 80dp。
     */
    val DockInset: Dp = 80.dp
}
