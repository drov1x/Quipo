package app.quipo.desktop

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.toComposeImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import java.awt.Desktop
import java.awt.image.BufferedImage
import java.io.File
import java.net.URI
import java.time.LocalTime
import javax.imageio.ImageIO
import javax.swing.JFileChooser
import javax.swing.filechooser.FileNameExtensionFilter
import kotlinx.coroutines.delay

// ---------------------------------------------------------------------------
// AI 页：三栏（会话列表 / 对话 / 本次会话）
// ---------------------------------------------------------------------------

/**
 * 内置 AI 助手页。
 *
 * 状态全部在 [controller]（App 级持有）里：切到别的页再回来，正在生成的回复和会话不丢。
 * [onOpenList] / [onOpenTask] 由 Main 提供：写入结果芯片跳到日程页对应清单/任务详情。
 */
@Composable
fun AiPage(
    controller: AiUiController,
    onOpenList: (String) -> Unit,
    onOpenTask: (String) -> Unit,
    modifier: Modifier = Modifier
) {
    // 右侧唯一的栏位（本次会话 / 工具·引用详情），同一时间只开一个；默认关闭。
    var rightPanel by remember { mutableStateOf<AiRightPanel?>(null) }
    val composerFocus = remember { FocusRequester() }
    OverlayLayerEffect(
        key = "ai-right-panel",
        kind = OverlayKind.PagePanel,
        active = rightPanel != null,
        label = "AiRightPanel",
        // 只读信息栏：可 Esc/失焦关闭，不碰会话或草稿。
        blurPolicy = BlurPolicy.DISMISS,
        // 仅试点：失焦关闭后若窗口回来仍无焦点，归还到输入框。
        returnFocus = composerFocus
    ) { rightPanel = null }
    // QA 截图：SM_AI_CONFIG=1 直接打开设置弹窗。
    var configOpen by remember { mutableStateOf(System.getenv("SM_AI_CONFIG") == "1") }
    var previewImage by remember { mutableStateOf<String?>(null) }
    var confirm by remember { mutableStateOf<AiConfirmTarget?>(null) }
    var draft by remember { mutableStateOf("") }
    var thinking by remember { mutableStateOf(controller.thinkingForComposer()) }
    // 首次配置成功后 composer 才刚进入组合，不能立刻 requestFocus（FocusRequester 还没初始化）；
    // 先记下意图，等 composer 挂上 focusRequester 后再请求焦点。
    var composerFocusRequest by remember { mutableStateOf(0) }
    // 注意：不要在 effect 内把作为 key 的状态改回，否则 effect 会自我取消、withFrameNanos 被中断，
    // 焦点请求就不会执行。这里用单调递增的请求号；composer 刚进入组合时等布局稳定再重试几次。
    LaunchedEffect(controller.hasApiKey, composerFocusRequest) {
        if (controller.hasApiKey && composerFocusRequest > 0) {
            var focused = false
            repeat(4) {
                if (!focused) {
                    withFrameNanos { }
                    focused = runCatching { composerFocus.requestFocus() }.isSuccess
                }
            }
        }
    }

    // 默认思考开关改了（配置卡/设置弹窗）就同步到输入区。
    LaunchedEffect(controller.settings.defaultThinkingEnabled) {
        thinking = controller.settings.defaultThinkingEnabled
    }

    // QA 截图：SM_AI_RIGHT=session 打开会话栏；SM_AI_DETAIL=tool[:n] / ref[:n] 打开详情栏。
    LaunchedEffect(controller.messages) {
        if (System.getenv("SM_AI_RIGHT") == "session") rightPanel = AiRightPanel.Session
        val spec = System.getenv("SM_AI_DETAIL") ?: return@LaunchedEffect
        val parts = spec.split(':')
        val index = parts.getOrNull(1)?.toIntOrNull() ?: 0
        val steps = controller.messages.flatMap { it.tools }
        when (parts[0]) {
            "tool" -> steps.getOrNull(index)?.let { rightPanel = AiRightPanel.Detail(toolDetailUi(it)) }
            "ref" -> steps.filter { it.refs.isNotEmpty() }.getOrNull(index)?.let { step ->
                rightPanel = AiRightPanel.Detail(refDetailUi(step, step.refs.first()))
            }
        }
    }

    val send: () -> Unit = {
        val text = draft.trim()
        if ((text.isNotEmpty() || controller.pendingImages.isNotEmpty()) && !controller.streaming) {
            controller.send(text)
            draft = ""
        }
    }

    fun openRef(step: AiToolStepUi, ref: AiEntityRefUi) {
        when (refAction(ref)) {
            AiRefAction.OPEN_LIST -> onOpenList(ref.id)
            AiRefAction.OPEN_TASK -> onOpenTask(ref.id)
            // 课程/备忘/习惯没有独立页面：在右侧详情对话框里展示条目内容。
            AiRefAction.SHOW_DETAIL -> rightPanel = AiRightPanel.Detail(refDetailUi(step, ref))
        }
    }

    Box(modifier.fillMaxSize().background(Ink.bg)) {
        Row(Modifier.fillMaxSize()) {
            AiSessionRail(
                controller = controller,
                onDelete = { session -> confirm = AiConfirmTarget.DeleteSession(session) },
                onClearAll = { confirm = AiConfirmTarget.ClearAll },
                onOpenConfig = { configOpen = true },
                modifier = Modifier.width(230.dp).fillMaxHeight()
            )
            Column(Modifier.weight(1f).fillMaxHeight()) {
                PageHeader(
                    title = "AI 助手",
                    subtitle = "DeepSeek Flash · 识图 · 工具调用 · 深度思考",
                    actions = {
                        val pill = rightPill(rightPanel)
                        AiHeaderPill(pill.icon, pill.text) {
                            rightPanel = when (rightPanel) {
                                null -> AiRightPanel.Session
                                AiRightPanel.Session -> null
                                is AiRightPanel.Detail -> AiRightPanel.Session
                            }
                        }
                    }
                )
                Box(Modifier.weight(1f).fillMaxWidth()) {
                    if (!controller.hasApiKey) {
                        AiConfigPane(
                            controller = controller,
                            inDialog = false,
                            onDone = { composerFocusRequest += 1 },
                            modifier = Modifier.fillMaxSize()
                        )
                    } else {
                        Column(Modifier.fillMaxSize()) {
                            if (controller.messages.isEmpty()) {
                                AiWelcome(
                                    permission = controller.settings.permission,
                                    thinking = thinking,
                                    onPrompt = { prompt ->
                                        when (prompt) {
                                            AiPrompt.IMAGE -> {
                                                val files = pickImageFiles()
                                                if (files.isNotEmpty()) {
                                                    controller.attachImages(files)
                                                    draft = "这是我考试的安排表，帮我做成日程"
                                                }
                                            }
                                            else -> {
                                                draft = prompt.text
                                                composerFocusRequest += 1
                                            }
                                        }
                                    },
                                    modifier = Modifier.weight(1f).fillMaxWidth()
                                )
                            } else {
                                AiMessageList(
                                    controller = controller,
                                    onRetry = { controller.retry() },
                                    onOpenImage = { previewImage = it },
                                    onOpenRef = ::openRef,
                                    onOpenStepDetail = { step ->
                                        rightPanel = AiRightPanel.Detail(toolDetailUi(step))
                                    },
                                    onCheckKey = { configOpen = true },
                                    modifier = Modifier.weight(1f).fillMaxWidth()
                                )
                            }
                            AiComposer(
                                controller = controller,
                                draft = draft,
                                onDraft = { draft = it },
                                thinking = thinking,
                                onThinking = {
                                    thinking = it
                                    controller.setThinking(it)
                                },
                                onSend = send,
                                onPickImages = {
                                    val files = pickImageFiles()
                                    if (files.isNotEmpty()) controller.attachImages(files)
                                },
                                focusRequester = composerFocus,
                                modifier = Modifier.fillMaxWidth()
                            )
                        }
                    }
                }
            }
            rightPanel?.let { panel ->
                RightCard(Modifier.width(340.dp)) {
                    when (panel) {
                        AiRightPanel.Session -> AiSessionInfo(
                            controller = controller,
                            thinking = thinking,
                            onClose = { rightPanel = null },
                            modifier = Modifier.fillMaxSize()
                        )

                        is AiRightPanel.Detail -> AiDetailInfo(
                            detail = panel.detail,
                            onClose = { rightPanel = null },
                            modifier = Modifier.fillMaxSize()
                        )
                    }
                }
            }
        }
        if (controller.dragHover) {
            AiDropOverlay(hasApiKey = controller.hasApiKey)
        }
    }

    if (configOpen) {
        AiConfigDialog(controller = controller, onClose = { configOpen = false })
    }
    previewImage?.let { path ->
        AiImagePreviewDialog(path = path, onClose = { previewImage = null })
    }
    confirm?.let { target ->
        AiConfirmDialog(
            target = target,
            onCancel = { confirm = null },
            onConfirm = {
                when (target) {
                    is AiConfirmTarget.DeleteSession -> controller.deleteSession(target.session.id)
                    AiConfirmTarget.ClearAll -> controller.clearSessions()
                }
                confirm = null
            }
        )
    }
}

// ---------------------------------------------------------------------------
// 左栏：会话列表
// ---------------------------------------------------------------------------

@Composable
private fun AiSessionRail(
    controller: AiUiController,
    onDelete: (AiSessionUi) -> Unit,
    onClearAll: () -> Unit,
    onOpenConfig: () -> Unit,
    modifier: Modifier = Modifier
) {
    val nowMillis = remember { System.currentTimeMillis() }
    val groups = remember(controller.sessions, nowMillis) {
        groupSessions(controller.sessions, nowMillis)
    }
    Column(modifier.padding(start = 20.dp, end = 12.dp, top = 10.dp)) {
        // 顶部菜单（仿安卓抽屉）：AI 设置 / 清空全部对话；新建对话只走右下角 + FAB。
        AiRailAction(GlyphIcon.GEAR, "AI 设置", onClick = onOpenConfig)
        AiRailAction(
            GlyphIcon.TRASH,
            "清空全部对话",
            enabled = controller.sessions.isNotEmpty(),
            onClick = onClearAll
        )
        Spacer(Modifier.height(8.dp))
        Box(Modifier.fillMaxWidth().height(1.dp).background(Ink.outline.copy(alpha = 0.5f)))
        Spacer(Modifier.height(8.dp))
        Column(
            Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(1.dp)
        ) {
            groups.forEach { group ->
                RailLabel(group.label)
                group.sessions.forEach { session ->
                    RailItem(
                        label = sessionTitle(session.title),
                        subtitle = shortSessionTime(session.updatedAt, nowMillis),
                        count = 0,
                        selected = session.id == controller.currentSessionId,
                        onClick = { controller.openSession(session.id) },
                        icon = GlyphIcon.AI,
                        onDelete = { onDelete(session) }
                    )
                }
            }
            if (groups.isEmpty()) {
                Column(Modifier.padding(start = 12.dp, top = 6.dp)) {
                    Text("还没有对话", style = AppType.meta, color = Ink.faint)
                    Text(
                        "点右下角 + 或直接输入消息开始",
                        style = AppType.micro,
                        color = Ink.faint
                    )
                }
            }
        }
        Spacer(Modifier.height(10.dp))
    }
}

/** 侧栏顶部菜单行：icon + 文字，hover 有反馈；[enabled] = false 时置灰且点击无响应。 */
@Composable
private fun AiRailAction(
    icon: GlyphIcon,
    label: String,
    enabled: Boolean = true,
    onClick: () -> Unit
) {
    val source = remember { MutableInteractionSource() }
    val hovered by source.collectIsHoveredAsState()
    var focused by remember { mutableStateOf(false) }
    Row(
        Modifier.fillMaxWidth().height(36.dp)
            .focusRing(
                focused,
                MaterialTheme.colorScheme.primary.copy(alpha = ButtonTokens.focusRingAlpha),
                10.dp,
                1.dp,
                1.dp
            )
            .clip(RoundedCornerShape(10.dp))
            .background(if (hovered && enabled) Ink.ink.copy(alpha = 0.05f) else Color.Transparent)
            .onFocusChanged { focused = it.isFocused }
            .hoverable(source)
            .clickable(
                interactionSource = source,
                indication = null,
                enabled = enabled,
                role = Role.Button,
                onClick = onClick
            )
            .semantics {
                contentDescription = label
                if (!enabled) stateDescription = "不可用"
            }
            .padding(horizontal = 12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Glyph(
            icon,
            when {
                !enabled -> Ink.faint
                hovered -> Ink.ink
                else -> Ink.muted
            },
            size = 15.dp
        )
        Spacer(Modifier.width(10.dp))
        Text(
            label,
            style = AppType.body.copy(fontWeight = FontWeight.Medium),
            color = if (enabled) Ink.ink.copy(alpha = 0.92f) else Ink.faint
        )
    }
}

// ---------------------------------------------------------------------------
// 中栏：标题、欢迎、消息流、输入区
// ---------------------------------------------------------------------------

@Composable
private fun AiHeaderPill(
    icon: GlyphIcon,
    label: String,
    onClick: () -> Unit
) {
    val source = remember { MutableInteractionSource() }
    val hovered by source.collectIsHoveredAsState()
    var focused by remember { mutableStateOf(false) }
    Row(
        Modifier.height(32.dp)
            .focusRing(
                focused,
                MaterialTheme.colorScheme.primary.copy(alpha = ButtonTokens.focusRingAlpha),
                9.dp,
                1.dp,
                1.dp
            )
            .clip(RoundedCornerShape(9.dp))
            .background(if (hovered) Ink.surfaceHigh else Ink.surface)
            .border(1.dp, Ink.outline.copy(alpha = 0.7f), RoundedCornerShape(9.dp))
            .onFocusChanged { focused = it.isFocused }
            .hoverable(source)
            .clickable(
                interactionSource = source,
                indication = null,
                role = Role.Button,
                onClick = onClick
            )
            .semantics { contentDescription = label }
            .padding(horizontal = 10.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Glyph(icon, if (hovered) Ink.ink else Ink.muted, size = 13.dp)
        Spacer(Modifier.width(6.dp))
        Text(label, style = AppType.micro, color = if (hovered) Ink.ink else Ink.muted)
    }
}

@Composable
private fun AiIconButton(
    icon: GlyphIcon,
    contentDescription: String,
    onClick: () -> Unit,
    enabled: Boolean = true
) {
    val source = remember { MutableInteractionSource() }
    val hovered by source.collectIsHoveredAsState()
    var focused by remember { mutableStateOf(false) }
    Box(
        Modifier.size(30.dp)
            .focusRing(
                focused,
                MaterialTheme.colorScheme.primary.copy(alpha = ButtonTokens.focusRingAlpha),
                9.dp,
                2.dp,
                2.dp
            )
            .clip(RoundedCornerShape(9.dp))
            .background(if (hovered && enabled) Ink.surfaceHigh else Color.Transparent)
            .onFocusChanged { focused = it.isFocused }
            .hoverable(source)
            .clickable(
                interactionSource = source,
                indication = null,
                enabled = enabled,
                role = Role.Button,
                onClick = onClick
            )
            .semantics {
                this.contentDescription = contentDescription
                if (!enabled) stateDescription = "不可用"
            },
        contentAlignment = Alignment.Center
    ) {
        Glyph(
            icon,
            when {
                !enabled -> Ink.faint
                hovered || focused -> Ink.ink
                else -> Ink.muted
            },
            size = 15.dp
        )
    }
}

private enum class AiPrompt(val text: String) {
    TODAY("今天有什么安排？"),
    WEEK("帮我整理这周的待办"),
    IMAGE("把这张考试表做成日程"),
    NEW_LIST("新建一个清单并加几件事")
}

@Composable
private fun AiWelcome(
    permission: AiPermissionUi,
    thinking: Boolean,
    onPrompt: (AiPrompt) -> Unit,
    modifier: Modifier = Modifier
) {
    val primary = MaterialTheme.colorScheme.primary
    Column(
        modifier.padding(horizontal = 26.dp).verticalScroll(rememberScrollState()),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Spacer(Modifier.height(54.dp))
        Box(
            Modifier.size(52.dp).clip(RoundedCornerShape(16.dp))
                .background(primary.copy(alpha = 0.16f)),
            contentAlignment = Alignment.Center
        ) { Glyph(GlyphIcon.AI, primary, size = 26.dp) }
        Spacer(Modifier.height(16.dp))
        Text(
            "${greetingFor(LocalTime.now().hour)}，我是 Quipo 的 AI 助手",
            style = AppType.display,
            color = Ink.ink
        )
        Spacer(Modifier.height(5.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            Glyph(GlyphIcon.CALENDAR, Ink.faint, size = 12.dp)
            Spacer(Modifier.width(6.dp))
            Text("今天是 ${todayLabel()}", style = AppType.meta, color = Ink.muted)
        }
        Spacer(Modifier.height(3.dp))
        Text(
            "可以问我日程，也能直接帮你建清单、加任务、写备忘。",
            style = AppType.meta,
            color = Ink.muted
        )
        Spacer(Modifier.height(26.dp))
        Column(Modifier.widthIn(max = 640.dp).fillMaxWidth()) {
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                PromptCard(AiPrompt.TODAY, GlyphIcon.CALENDAR, primary, onPrompt, Modifier.weight(1f))
                PromptCard(AiPrompt.WEEK, GlyphIcon.AGENDA, primary, onPrompt, Modifier.weight(1f))
            }
            Spacer(Modifier.height(10.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                PromptCard(AiPrompt.IMAGE, GlyphIcon.IMAGE, primary, onPrompt, Modifier.weight(1f))
                PromptCard(AiPrompt.NEW_LIST, GlyphIcon.PLUS, primary, onPrompt, Modifier.weight(1f))
            }
        }
        Spacer(Modifier.height(22.dp))
        Text(
            "DeepSeek Flash · 深度思考 ${if (thinking) "开" else "关"} · ${permission.label}",
            style = AppType.micro,
            color = Ink.faint
        )
        Spacer(Modifier.height(18.dp))
    }
}

@Composable
private fun PromptCard(
    prompt: AiPrompt,
    icon: GlyphIcon,
    primary: Color,
    onPrompt: (AiPrompt) -> Unit,
    modifier: Modifier = Modifier
) {
    val source = remember { MutableInteractionSource() }
    val hovered by source.collectIsHoveredAsState()
    Row(
        modifier.clip(RoundedCornerShape(12.dp))
            .background(if (hovered) Ink.surfaceHigh else Ink.surface)
            .border(1.dp, Ink.outline.copy(alpha = 0.7f), RoundedCornerShape(12.dp))
            .hoverable(source)
            .clickable { onPrompt(prompt) }
            .padding(horizontal = 13.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(
            Modifier.size(26.dp).clip(RoundedCornerShape(8.dp))
                .background(primary.copy(alpha = 0.12f)),
            contentAlignment = Alignment.Center
        ) { Glyph(icon, primary, size = 14.dp) }
        Spacer(Modifier.width(10.dp))
        Text(prompt.text, style = AppType.body, color = Ink.ink, maxLines = 2, modifier = Modifier.weight(1f))
        Glyph(GlyphIcon.CHEVRON_RIGHT, Ink.faint, size = 12.dp)
    }
}

@Composable
private fun AiMessageList(
    controller: AiUiController,
    onRetry: () -> Unit,
    onOpenImage: (String) -> Unit,
    onOpenRef: (AiToolStepUi, AiEntityRefUi) -> Unit,
    onOpenStepDetail: (AiToolStepUi) -> Unit,
    onCheckKey: () -> Unit,
    modifier: Modifier = Modifier
) {
    val listState = rememberLazyListState()
    val messages = controller.messages
    val last = messages.lastOrNull()
    AutoScrollToBottom(
        listState,
        messages.size,
        last?.text?.length ?: 0,
        last?.reasoning?.length ?: 0,
        last?.tools?.size ?: 0,
        controller.streaming
    )
    LazyColumn(
        modifier.padding(horizontal = 22.dp),
        state = listState,
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        item { Spacer(Modifier.height(4.dp)) }
        items(messages, key = { it.key }) { message ->
            AiMessageView(
                message = message,
                onRetry = onRetry,
                onOpenImage = onOpenImage,
                onOpenRef = onOpenRef,
                onOpenStepDetail = onOpenStepDetail,
                onCheckKey = onCheckKey
            )
        }
        item { Spacer(Modifier.height(10.dp)) }
    }
}

@Composable
private fun AutoScrollToBottom(
    listState: LazyListState,
    messageCount: Int,
    textLength: Int,
    reasoningLength: Int,
    toolCount: Int,
    streaming: Boolean
) {
    LaunchedEffect(messageCount, textLength, reasoningLength, toolCount, streaming) {
        if (messageCount > 0) {
            // 消息从 index 1 开始（index 0 是顶部留白），最后一条就是 messageCount。
            listState.scrollToItem(messageCount)
        }
    }
}

@Composable
private fun AiMessageView(
    message: AiChatMessageUi,
    onRetry: () -> Unit,
    onOpenImage: (String) -> Unit,
    onOpenRef: (AiToolStepUi, AiEntityRefUi) -> Unit,
    onOpenStepDetail: (AiToolStepUi) -> Unit,
    onCheckKey: () -> Unit
) {
    when (message.role) {
        AiRole.USER -> AiUserMessage(message, onOpenImage)
        AiRole.ASSISTANT ->
            AiAssistantMessage(message, onRetry, onOpenImage, onOpenRef, onOpenStepDetail, onCheckKey)
        AiRole.TOOL -> AiToolOnlyMessage(message)
    }
}

@Composable
private fun AiUserMessage(message: AiChatMessageUi, onOpenImage: (String) -> Unit) {
    val primary = MaterialTheme.colorScheme.primary
    Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.End) {
        if (message.images.isNotEmpty()) {
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                message.images.forEach { image ->
                    AiThumb(path = image.path, size = 96.dp, onClick = { onOpenImage(image.path) })
                }
            }
            Spacer(Modifier.height(6.dp))
        }
        if (message.text.isNotBlank()) {
            Box(
                Modifier.widthIn(max = 560.dp)
                    .clip(RoundedCornerShape(topStart = 14.dp, topEnd = 4.dp, bottomEnd = 14.dp, bottomStart = 14.dp))
                    .background(primary.copy(alpha = 0.16f))
                    .border(1.dp, primary.copy(alpha = 0.24f), RoundedCornerShape(topStart = 14.dp, topEnd = 4.dp, bottomEnd = 14.dp, bottomStart = 14.dp))
                    .padding(horizontal = 13.dp, vertical = 9.dp)
            ) {
                SelectionContainer {
                    Text(message.text, style = AppType.body, color = Ink.ink)
                }
            }
        }
    }
}

@Composable
private fun AiAssistantMessage(
    message: AiChatMessageUi,
    onRetry: () -> Unit,
    onOpenImage: (String) -> Unit,
    onOpenRef: (AiToolStepUi, AiEntityRefUi) -> Unit,
    onOpenStepDetail: (AiToolStepUi) -> Unit,
    onCheckKey: () -> Unit
) {
    Column(Modifier.fillMaxWidth()) {
        if (message.reasoning.isNotBlank()) {
            AiReasoningBar(message)
            Spacer(Modifier.height(8.dp))
        }
        message.tools.forEach { step ->
            AiToolSteps(listOf(step), onOpenRef, onOpenStepDetail)
            Spacer(Modifier.height(6.dp))
        }
        if (message.tools.isNotEmpty() && message.text.isBlank() && !message.streaming) {
            Spacer(Modifier.height(2.dp))
        }
        if (message.text.isNotBlank()) {
            SelectionContainer { AiMarkdownText(message.text) }
        }
        if (message.streaming) {
            // 最小流式指示：有正文→光标；只有思考→思考条；都没有→思考中。
            when {
                message.text.isNotBlank() -> Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("▍", style = AppType.body, color = MaterialTheme.colorScheme.primary)
                }
                message.reasoning.isBlank() -> Text(
                    "正在思考…",
                    style = AppType.micro,
                    color = Ink.faint,
                    modifier = Modifier.padding(vertical = 2.dp)
                )
            }
        }
        if (!message.streaming && message.usage?.hasData == true) {
            Spacer(Modifier.height(6.dp))
            AiUsageChip(message.usage)
        }
        message.error?.let { error ->
            Spacer(Modifier.height(8.dp))
            AiErrorBar(
                message = error,
                action = message.errorAction,
                retryable = message.retryable,
                onRetry = onRetry,
                onCheckKey = onCheckKey
            )
        }
        if (message.stopped && message.error == null) {
            Spacer(Modifier.height(6.dp))
            Text("已停止生成", style = AppType.micro, color = Ink.faint)
        }
        if (message.images.isNotEmpty()) {
            Spacer(Modifier.height(6.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                message.images.forEach { image ->
                    AiThumb(path = image.path, size = 90.dp, onClick = { onOpenImage(image.path) })
                }
            }
        }
    }
}

@Composable
private fun AiReasoningBar(message: AiChatMessageUi) {
    var expanded by remember(message.key) { mutableStateOf(false) }
    var focused by remember { mutableStateOf(false) }
    val interaction = remember { MutableInteractionSource() }
    Column(Modifier.fillMaxWidth()) {
        Row(
            Modifier
                .focusRing(
                    focused,
                    MaterialTheme.colorScheme.primary.copy(alpha = ButtonTokens.focusRingAlpha),
                    8.dp,
                    1.dp,
                    1.dp
                )
                .clip(RoundedCornerShape(8.dp))
                .onFocusChanged { focused = it.isFocused }
                .clickable(
                    interactionSource = interaction,
                    indication = null,
                    role = Role.Button
                ) { expanded = !expanded }
                .semantics {
                    contentDescription = "思考过程"
                    stateDescription = if (expanded) "已展开" else "已收起"
                }
                .padding(horizontal = 4.dp, vertical = 3.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Glyph(
                if (expanded) GlyphIcon.CHEVRON_DOWN else GlyphIcon.CHEVRON_RIGHT,
                Ink.faint,
                size = 12.dp
            )
            Spacer(Modifier.width(5.dp))
            Glyph(GlyphIcon.SPARK, Ink.muted, size = 12.dp)
            Spacer(Modifier.width(6.dp))
            Text(
                reasoningLabel(message.streaming, message.thinkingSeconds),
                style = AppType.micro,
                color = Ink.muted
            )
        }
        if (expanded && message.reasoning.isNotBlank()) {
            Box(
                Modifier.fillMaxWidth().heightIn(max = 320.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .background(Ink.surfaceHigh.copy(alpha = 0.7f))
                    .padding(horizontal = 12.dp, vertical = 9.dp)
                    .verticalScroll(rememberScrollState())
            ) {
                SelectionContainer {
                    Text(message.reasoning, style = AppType.meta, color = Ink.muted)
                }
            }
        }
    }
}

/**
 * 每条最终回答的用量：小 chip 展开输入/缓存命中/输出/合计。
 *
 * 只在真实 usage 有数据时由调用方展示；字段命名与 Android 一致。
 */
@Composable
private fun AiUsageChip(usage: AiUsageUi) {
    var expanded by remember { mutableStateOf(false) }
    var focused by remember { mutableStateOf(false) }
    val interaction = remember { MutableInteractionSource() }
    Column(Modifier.fillMaxWidth()) {
        Row(
            Modifier
                .focusRing(
                    focused,
                    MaterialTheme.colorScheme.primary.copy(alpha = ButtonTokens.focusRingAlpha),
                    7.dp,
                    1.dp,
                    1.dp
                )
                .clip(RoundedCornerShape(7.dp))
                .background(Ink.surfaceHigh.copy(alpha = 0.6f))
                .onFocusChanged { focused = it.isFocused }
                .clickable(
                    interactionSource = interaction,
                    indication = null,
                    role = Role.Button
                ) { expanded = !expanded }
                .semantics {
                    contentDescription = "本轮用量"
                    stateDescription = if (expanded) "已展开" else "已收起"
                }
                .padding(horizontal = 8.dp, vertical = 3.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Glyph(GlyphIcon.SPARK, Ink.faint, size = 10.dp)
            Spacer(Modifier.width(4.dp))
            Text(usageChipLabel(usage), style = AppType.micro, color = Ink.muted)
            Spacer(Modifier.width(4.dp))
            Glyph(
                if (expanded) GlyphIcon.CHEVRON_DOWN else GlyphIcon.CHEVRON_RIGHT,
                Ink.faint,
                size = 9.dp
            )
        }
        if (expanded) {
            Column(Modifier.padding(start = 8.dp, top = 3.dp)) {
                usageRows(usage).forEach { (label, value) ->
                    Row(Modifier.padding(vertical = 1.dp)) {
                        Text(label, style = AppType.micro, color = Ink.faint, modifier = Modifier.width(64.dp))
                        Text(value, style = AppType.micro, color = Ink.muted)
                    }
                }
            }
        }
    }
}

@Composable
private fun AiToolSteps(
    steps: List<AiToolStepUi>,
    onOpenRef: (AiToolStepUi, AiEntityRefUi) -> Unit,
    onOpenStepDetail: (AiToolStepUi) -> Unit
) {
    var expanded by remember { mutableStateOf(false) }
    var expandFocused by remember { mutableStateOf(false) }
    Column(
        Modifier.fillMaxWidth()
            .clip(RoundedCornerShape(11.dp))
            .background(Ink.surfaceHigh.copy(alpha = 0.55f))
            .border(1.dp, Ink.outline.copy(alpha = 0.5f), RoundedCornerShape(11.dp))
            .padding(horizontal = 11.dp, vertical = 8.dp)
    ) {
        steps.forEachIndexed { index, step ->
            if (index > 0) Spacer(Modifier.height(6.dp))
            AiToolStepRow(step, onOpenRef, onOpenStepDetail)
        }
        if (steps.any { it.detail != null || it.summary != null }) {
            Spacer(Modifier.height(4.dp))
            Text(
                if (expanded) "收起" else "展开",
                style = AppType.micro,
                color = Ink.faint,
                modifier = Modifier
                    .focusRing(
                        expandFocused,
                        MaterialTheme.colorScheme.primary.copy(alpha = ButtonTokens.focusRingAlpha),
                        5.dp,
                        1.dp,
                        1.dp
                    )
                    .onFocusChanged { expandFocused = it.isFocused }
                    .clickable(role = Role.Button) { expanded = !expanded }
                    .semantics {
                        contentDescription = "工具摘要"
                        stateDescription = if (expanded) "已展开" else "已收起"
                    }
                    .padding(vertical = 2.dp)
            )
            if (expanded) {
                steps.forEach { step ->
                    val detail = step.detail ?: step.summary
                    if (detail != null) {
                        SelectionContainer {
                            Text("· ${step.label}：$detail", style = AppType.micro, color = Ink.muted)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun AiToolStepRow(
    step: AiToolStepUi,
    onOpenRef: (AiToolStepUi, AiEntityRefUi) -> Unit,
    onOpenStepDetail: (AiToolStepUi) -> Unit
) {
    val color = when (step.status) {
        AiToolStatus.OK -> Ink.success
        AiToolStatus.FAILED -> MaterialTheme.colorScheme.error
        AiToolStatus.WAITING_CONFIRM -> Ink.warning
        AiToolStatus.CANCELLED -> Ink.faint
        AiToolStatus.RUNNING -> MaterialTheme.colorScheme.primary
    }
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    var focused by remember { mutableStateOf(false) }
    Column(
        Modifier.fillMaxWidth()
            .focusRing(
                focused,
                MaterialTheme.colorScheme.primary.copy(alpha = ButtonTokens.focusRingAlpha),
                8.dp,
                1.dp,
                1.dp
            )
            .clip(RoundedCornerShape(8.dp))
            .background(if (hovered) Ink.surfaceHigh.copy(alpha = 0.75f) else Color.Transparent)
            .onFocusChanged { focused = it.isFocused }
            .hoverable(interaction)
            .clickable(
                interactionSource = interaction,
                indication = null,
                role = Role.Button
            ) { onOpenStepDetail(step) }
            .semantics { contentDescription = "查看工具详情：${step.label}" }
            .padding(horizontal = 4.dp, vertical = 3.dp)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Glyph(toolStatusIcon(step.status), color, size = 13.dp)
            Spacer(Modifier.width(7.dp))
            Text(step.label, style = AppType.meta, color = Ink.ink, maxLines = 2)
            step.summary?.let {
                Spacer(Modifier.width(6.dp))
                Text(it, style = AppType.micro, color = Ink.faint, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            Spacer(Modifier.weight(1f))
            if (hovered) {
                Text("详情", style = AppType.micro, color = Ink.faint)
                Glyph(GlyphIcon.CHEVRON_RIGHT, Ink.faint, size = 10.dp)
            }
        }
        if (step.refs.isNotEmpty()) {
            Spacer(Modifier.height(5.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                step.refs.forEach { ref -> AiRefChip(ref) { onOpenRef(step, ref) } }
            }
        }
    }
}

@Composable
private fun AiRefChip(ref: AiEntityRefUi, onOpenRef: (AiEntityRefUi) -> Unit) {
    val primary = MaterialTheme.colorScheme.primary
    var focused by remember { mutableStateOf(false) }
    Row(
        Modifier
            .focusRing(
                focused,
                primary.copy(alpha = ButtonTokens.focusRingAlpha),
                7.dp,
                1.dp,
                1.dp
            )
            .clip(RoundedCornerShape(7.dp))
            .background(primary.copy(alpha = 0.10f))
            .border(1.dp, primary.copy(alpha = 0.25f), RoundedCornerShape(7.dp))
            .onFocusChanged { focused = it.isFocused }
            .clickable(role = Role.Button) { onOpenRef(ref) }
            .semantics { contentDescription = refChipLabel(ref) }
            .padding(horizontal = 8.dp, vertical = 3.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Glyph(refIcon(ref), primary, size = 10.dp)
        Spacer(Modifier.width(4.dp))
        Text(refChipLabel(ref), style = AppType.micro, color = primary, maxLines = 1)
    }
}

@Composable
private fun AiToolOnlyMessage(message: AiChatMessageUi) {
    Text("工具：${message.text}", style = AppType.micro, color = Ink.faint)
}

// ---------------------------------------------------------------------------
// 右栏详情：与「本次会话」同一 RightCard 槽位/样式
// ---------------------------------------------------------------------------

/**
 * 详情栏内容：复用会话栏的头部约定（18dp 横向内边距 + 16dp 顶部 + PanelBar + 14dp）。
 *
 * 不再有全页遮罩/overlay：它渲染在 AI 页 Row 右侧的同一个 [RightCard] 里，
 * 宽度与「本次会话」一致，只到 Dock 上方；关闭用 PanelBar 的 X（与会话栏一致）。
 */
@Composable
private fun AiDetailInfo(detail: AiDetailUi, onClose: () -> Unit, modifier: Modifier = Modifier) {
    Column(modifier.padding(horizontal = 18.dp).verticalScroll(rememberScrollState())) {
        Spacer(Modifier.height(16.dp))
        PanelBar(detail.panelTitle, onClose)
        Spacer(Modifier.height(14.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(
                Modifier.size(30.dp).clip(RoundedCornerShape(9.dp))
                    .background(MaterialTheme.colorScheme.primary.copy(alpha = 0.14f)),
                contentAlignment = Alignment.Center
            ) { Glyph(GlyphIcon.SPARK, MaterialTheme.colorScheme.primary, size = 15.dp) }
            Spacer(Modifier.width(9.dp))
            Column(Modifier.weight(1f)) {
                Text(
                    detail.title,
                    style = AppType.rowTitle,
                    color = Ink.ink,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
                detail.subtitle?.takeIf { it.isNotBlank() }?.let {
                    Text(
                        it,
                        style = AppType.micro,
                        color = Ink.faint,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
        }
        Spacer(Modifier.height(14.dp))
        SelectionContainer {
            Column {
                detail.sections.forEach { section -> AiDetailSectionView(section) }
                detail.rawJson?.takeIf { it.isNotBlank() }?.let { raw ->
                    Spacer(Modifier.height(6.dp))
                    Text("原始返回", style = AppType.micro, color = Ink.faint)
                    Spacer(Modifier.height(5.dp))
                    Box(
                        Modifier.fillMaxWidth()
                            .clip(RoundedCornerShape(10.dp))
                            .background(Ink.surfaceHigh.copy(alpha = 0.6f))
                            .border(1.dp, Ink.outline.copy(alpha = 0.5f), RoundedCornerShape(10.dp))
                            .padding(10.dp)
                    ) {
                        Text(
                            raw,
                            style = AppType.micro.copy(fontFamily = FontFamily.Monospace),
                            color = Ink.muted
                        )
                    }
                }
            }
        }
        Spacer(Modifier.height(16.dp))
    }
}

@Composable
private fun AiDetailSectionView(section: AiDetailSection) {
    Column(Modifier.fillMaxWidth().padding(bottom = 12.dp)) {
        if (section.title != null || section.colorIndex != null) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                section.colorIndex?.let { index ->
                    Box(Modifier.size(8.dp).clip(CircleShape).background(Palette.color(index)))
                    Spacer(Modifier.width(6.dp))
                }
                section.title?.takeIf { it.isNotBlank() }?.let { title ->
                    Text(
                        title,
                        style = AppType.meta.copy(fontWeight = FontWeight.SemiBold),
                        color = Ink.ink,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
            Spacer(Modifier.height(5.dp))
        }
        section.rows.forEach { row ->
            Row(Modifier.fillMaxWidth().padding(vertical = 1.dp), verticalAlignment = Alignment.Top) {
                Text(
                    row.label,
                    style = AppType.micro,
                    color = Ink.faint,
                    modifier = Modifier.width(72.dp)
                )
                Text(
                    row.value,
                    style = AppType.micro,
                    color = Ink.muted,
                    modifier = Modifier.weight(1f)
                )
            }
        }
        section.text?.takeIf { it.isNotBlank() }?.let {
            Text(it, style = AppType.micro, color = Ink.muted)
        }
    }
}

@Composable
private fun AiErrorBar(
    message: String,
    action: AiErrorAction?,
    retryable: Boolean,
    onRetry: () -> Unit,
    onCheckKey: () -> Unit
) {
    val error = MaterialTheme.colorScheme.error
    Column(
        Modifier.fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .background(error.copy(alpha = 0.09f))
            .border(1.dp, error.copy(alpha = 0.3f), RoundedCornerShape(10.dp))
            .padding(horizontal = 11.dp, vertical = 8.dp)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Glyph(GlyphIcon.WARNING, error, size = 13.dp)
            Spacer(Modifier.width(7.dp))
            SelectionContainer(Modifier.weight(1f)) {
                Text(message, style = AppType.meta, color = Ink.ink)
            }
        }
        val actions = buildList {
            if (action == AiErrorAction.CHECK_KEY) add("检查 Key" to onCheckKey)
            if (retryable) add("重试" to onRetry)
        }
        if (actions.isNotEmpty()) {
            Spacer(Modifier.height(6.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                actions.forEach { (label, action) ->
                    AiErrorActionButton(label, action)
                }
            }
        }
    }
}

@Composable
private fun AiErrorActionButton(label: String, action: () -> Unit) {
    var focused by remember { mutableStateOf(false) }
    Box(
        Modifier
            .focusRing(
                focused,
                MaterialTheme.colorScheme.primary.copy(alpha = ButtonTokens.focusRingAlpha),
                7.dp,
                1.dp,
                1.dp
            )
            .clip(RoundedCornerShape(7.dp))
            .background(Ink.surfaceHigh)
            .onFocusChanged { focused = it.isFocused }
            .clickable(role = Role.Button, onClick = action)
            .padding(horizontal = 10.dp, vertical = 4.dp)
    ) {
        Text(label, style = AppType.micro, color = Ink.ink)
    }
}

// ---------------------------------------------------------------------------
// 输入区
// ---------------------------------------------------------------------------

@Composable
private fun AiComposer(
    controller: AiUiController,
    draft: String,
    onDraft: (String) -> Unit,
    thinking: Boolean,
    onThinking: (Boolean) -> Unit,
    onSend: () -> Unit,
    onPickImages: () -> Unit,
    focusRequester: FocusRequester,
    modifier: Modifier = Modifier
) {
    val primary = MaterialTheme.colorScheme.primary
    Column(modifier.padding(start = 22.dp, end = 22.dp, bottom = 14.dp, top = 4.dp)) {
        controller.imageError?.let { error ->
            Row(
                Modifier.fillMaxWidth().padding(bottom = 6.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Glyph(GlyphIcon.WARNING, MaterialTheme.colorScheme.error, size = 12.dp)
                Spacer(Modifier.width(6.dp))
                Text(error, style = AppType.micro, color = MaterialTheme.colorScheme.error, modifier = Modifier.weight(1f))
                Text(
                    "关闭",
                    style = AppType.micro,
                    color = Ink.faint,
                    modifier = Modifier
                        .clickable(role = Role.Button) { controller.dismissImageError() }
                        .semantics { contentDescription = "关闭图片错误提示" }
                        .padding(4.dp)
                )
            }
        }
        if (controller.pendingImages.isNotEmpty()) {
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                controller.pendingImages.forEachIndexed { index, image ->
                    Box {
                        AiThumb(path = image.path, size = 58.dp, onClick = {})
                        Box(
                            Modifier.align(Alignment.TopEnd).size(16.dp).clip(CircleShape)
                                .background(Ink.surfaceHigh)
                                .clickable(role = Role.Button) { controller.removePendingImage(index) }
                                .semantics { contentDescription = "移除待发送图片 ${index + 1}" },
                            contentAlignment = Alignment.Center
                        ) { Glyph(GlyphIcon.CLOSE, Ink.muted, size = 8.dp) }
                    }
                }
            }
            Spacer(Modifier.height(6.dp))
        }
        Column(
            Modifier.fillMaxWidth()
                .clip(RoundedCornerShape(14.dp))
                .background(Ink.surface)
                .border(1.dp, Ink.outline.copy(alpha = 0.8f), RoundedCornerShape(14.dp))
                .padding(horizontal = 12.dp, vertical = 9.dp)
        ) {
            BasicTextField(
                value = draft,
                onValueChange = onDraft,
                textStyle = AppType.body.copy(color = Ink.ink),
                cursorBrush = SolidColor(primary),
                maxLines = 6,
                modifier = Modifier.fillMaxWidth().heightIn(min = 36.dp)
                    .trackTextInputFocus()
                    .focusRequester(focusRequester)
                    .onPreviewKeyEvent { event ->
                        when {
                            event.type == KeyEventType.KeyDown &&
                                event.key == Key.Enter &&
                                !event.isShiftPressed -> {
                                onSend()
                                true
                            }
                            // Ctrl+V 时若剪贴板是图片就作为附件；纯文本粘贴仍交给输入框。
                            event.type == KeyEventType.KeyDown &&
                                event.key == Key.V &&
                                event.isCtrlPressed -> {
                                val image = readClipboardImageFile()
                                if (image != null) {
                                    controller.attachImages(listOf(image))
                                    true
                                } else {
                                    false
                                }
                            }
                            else -> false
                        }
                    },
                decorationBox = { inner ->
                    Box {
                        if (draft.isEmpty()) {
                            Text(
                                "输入消息…（Enter 发送 / Shift+Enter 换行）",
                                style = AppType.body,
                                color = Ink.faint
                            )
                        }
                        inner()
                    }
                }
            )
            Spacer(Modifier.height(6.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                AiIconButton(GlyphIcon.IMAGE, "添加图片", onPickImages)
                Spacer(Modifier.width(2.dp))
                AiComposerChip(
                    text = "深度思考 ${if (thinking) "开" else "关"}",
                    selected = thinking,
                    onClick = { onThinking(!thinking) }
                )
                Spacer(Modifier.width(6.dp))
                AiComposerChip(
                    text = controller.settings.permission.shortLabel,
                    selected = controller.settings.permission == AiPermissionUi.READ_WRITE,
                    onClick = {
                        controller.setPermission(
                            if (controller.settings.permission == AiPermissionUi.READ_WRITE) {
                                AiPermissionUi.READ_ONLY
                            } else {
                                AiPermissionUi.READ_WRITE
                            }
                        )
                    }
                )
                Spacer(Modifier.weight(1f))
                val canSend = (draft.isNotBlank() || controller.pendingImages.isNotEmpty()) && !controller.streaming
                var sendFocused by remember { mutableStateOf(false) }
                Box(
                    Modifier.size(34.dp)
                        .focusRing(
                            sendFocused,
                            MaterialTheme.colorScheme.primary.copy(alpha = ButtonTokens.focusRingAlpha),
                            17.dp,
                            2.dp,
                            2.dp
                        )
                        .clip(CircleShape)
                        .background(
                            when {
                                controller.streaming -> MaterialTheme.colorScheme.error
                                canSend -> primary
                                else -> Ink.surfaceHigh
                            }
                        )
                        .onFocusChanged { sendFocused = it.isFocused }
                        .clickable(
                            role = Role.Button,
                            enabled = controller.streaming || canSend
                        ) {
                            if (controller.streaming) controller.stop() else if (canSend) onSend()
                        }
                        .semantics {
                            contentDescription = if (controller.streaming) "停止生成" else "发送消息"
                            if (!controller.streaming && !canSend) stateDescription = "不可发送：请输入内容或添加图片"
                        },
                    contentAlignment = Alignment.Center
                ) {
                    Glyph(
                        if (controller.streaming) GlyphIcon.STOP else GlyphIcon.SEND,
                        if (controller.streaming || canSend) Color.White else Ink.faint,
                        size = 15.dp
                    )
                }
            }
        }
        Spacer(Modifier.height(5.dp))
        Text(
            "消息与图片会发送给 DeepSeek 官方 API；Key 只保存在本机。",
            style = AppType.micro,
            color = Ink.faint,
            modifier = Modifier.padding(start = 2.dp)
        )
    }
}

@Composable
private fun AiComposerChip(text: String, selected: Boolean, onClick: () -> Unit) {
    val primary = MaterialTheme.colorScheme.primary
    val source = remember { MutableInteractionSource() }
    val hovered by source.collectIsHoveredAsState()
    var focused by remember { mutableStateOf(false) }
    Row(
        Modifier
            .focusRing(
                focused,
                primary.copy(alpha = ButtonTokens.focusRingAlpha),
                7.dp,
                1.dp,
                1.dp
            )
            .clip(RoundedCornerShape(7.dp))
            .background(
                when {
                    selected -> primary.copy(alpha = 0.12f)
                    hovered -> Ink.surfaceHover
                    else -> Ink.surfaceHigh
                }
            )
            .onFocusChanged { focused = it.isFocused }
            .hoverable(source)
            .clickable(
                interactionSource = source,
                indication = null,
                role = Role.Checkbox,
                onClick = onClick
            )
            .semantics {
                this.contentDescription = text
                stateDescription = if (selected) "已开启" else "已关闭"
            }
            .padding(horizontal = 8.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(text, style = AppType.micro, color = if (selected) primary else Ink.muted)
    }
}

// ---------------------------------------------------------------------------
// 配置卡 / 设置弹窗
// ---------------------------------------------------------------------------

@Composable
private fun AiConfigPane(
    controller: AiUiController,
    inDialog: Boolean,
    onDone: () -> Unit,
    lastActionFocus: FocusRequester? = null,
    modifier: Modifier = Modifier
) {
    val primary = MaterialTheme.colorScheme.primary
    val error = MaterialTheme.colorScheme.error
    var keyInput by remember { mutableStateOf("") }
    var reveal by remember { mutableStateOf(false) }
    var saveError by remember { mutableStateOf<String?>(null) }
    var confirmClearKey by remember { mutableStateOf(false) }
    val settings = controller.settings
    val test = controller.connectionTest

    Column(
        modifier
            .then(
                if (inDialog) Modifier
                else Modifier.padding(horizontal = 26.dp).verticalScroll(rememberScrollState())
            ),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        if (!inDialog) Spacer(Modifier.height(26.dp))
        Column(Modifier.widthIn(max = 620.dp).fillMaxWidth()) {
            Text("让 AI 帮你安排日程", style = AppType.title, color = Ink.ink)
            Spacer(Modifier.height(4.dp))
            Text(
                "当前版本只支持 DeepSeek 官方 API，使用 deepseek-flash 模型（支持识图、工具调用、深度思考）。",
                style = AppType.meta,
                color = Ink.muted
            )
            Spacer(Modifier.height(16.dp))

            // 服务商卡片（唯一选项）
            Row(
                Modifier.fillMaxWidth()
                    .clip(RoundedCornerShape(13.dp))
                    .background(Ink.surface)
                    .border(1.dp, primary.copy(alpha = 0.45f), RoundedCornerShape(13.dp))
                    .padding(14.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Box(
                    Modifier.size(34.dp).clip(RoundedCornerShape(10.dp))
                        .background(primary.copy(alpha = 0.14f)),
                    contentAlignment = Alignment.Center
                ) { Glyph(GlyphIcon.AI, primary, size = 17.dp) }
                Spacer(Modifier.width(11.dp))
                Column(Modifier.weight(1f)) {
                    Text("DeepSeek 官方 API", style = AppType.rowTitle, color = Ink.ink)
                    Text(
                        "api.deepseek.com · deepseek-flash · 识图 ✓ 工具 ✓ 深度思考 ✓ 1M 上下文",
                        style = AppType.micro,
                        color = Ink.muted
                    )
                }
                Glyph(GlyphIcon.CHECK_CIRCLE, primary, size = 17.dp)
            }
            Spacer(Modifier.height(6.dp))
            Text(
                "更多服务商（OpenAI、Anthropic、通义、智谱等）将在后续版本开放。",
                style = AppType.micro,
                color = Ink.faint
            )

            // Key
            Spacer(Modifier.height(18.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                SectionLabel("DeepSeek API Key")
                Spacer(Modifier.weight(1f))
                if (controller.hasApiKey) {
                    Text(
                        "已保存${controller.maskedApiKey?.let { "：$it" } ?: ""}",
                        style = AppType.micro,
                        color = Ink.faint
                    )
                }
            }
            Spacer(Modifier.height(7.dp))
            Row(
                Modifier.fillMaxWidth()
                    .clip(RoundedCornerShape(10.dp))
                    .background(Ink.surfaceHigh)
                    .border(1.dp, Ink.outline, RoundedCornerShape(10.dp))
                    .padding(horizontal = 11.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Glyph(GlyphIcon.KEY, Ink.faint, size = 14.dp)
                Spacer(Modifier.width(8.dp))
                BasicTextField(
                    value = keyInput,
                    onValueChange = { keyInput = it },
                    singleLine = true,
                    textStyle = AppType.body.copy(color = Ink.ink),
                    cursorBrush = SolidColor(primary),
                    visualTransformation = if (reveal) VisualTransformation.None
                    else PasswordVisualTransformation(),
                    modifier = Modifier.weight(1f).trackTextInputFocus(),
                    decorationBox = { inner ->
                        Box {
                            if (keyInput.isEmpty()) {
                                Text(
                                    if (controller.hasApiKey) "输入新的 Key 可更换" else "sk-…",
                                    style = AppType.body,
                                    color = Ink.faint
                                )
                            }
                            inner()
                        }
                    }
                )
                Text(
                    if (reveal) "隐藏" else "显示",
                    style = AppType.micro,
                    color = Ink.muted,
                    modifier = Modifier
                        .clickable(role = Role.Button) { reveal = !reveal }
                        .semantics { contentDescription = if (reveal) "隐藏 API Key" else "显示 API Key" }
                        .padding(4.dp)
                )
            }
            Spacer(Modifier.height(6.dp))
            Text(
                "去 DeepSeek 开放平台获取 Key",
                style = AppType.micro,
                color = primary,
                modifier = Modifier.clickable { openUrl("https://platform.deepseek.com/api_keys") }
            )
            Spacer(Modifier.height(8.dp))
            Box(
                Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp))
                    .background(Ink.surfaceHigh.copy(alpha = 0.6f))
                    .padding(11.dp)
            ) {
                Text(
                    "Key 只保存在本机（Windows 凭据管理器或加密文件）。你的消息、图片以及 AI 读取到的日程/备忘内容会直接发送给 DeepSeek 官方 API（api.deepseek.com），不会发往其他服务商。",
                    style = AppType.micro,
                    color = Ink.faint
                )
            }

            // 测试连接
            Spacer(Modifier.height(14.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                ActionButton(
                    if (controller.testingConnection) "测试中…" else "测试连接",
                    false
                ) {
                    if (!controller.testingConnection) {
                        controller.testConnection(keyInput.takeIf { it.isNotBlank() })
                    }
                }
                Spacer(Modifier.width(10.dp))
                test?.let {
                    Column(Modifier.weight(1f)) {
                        Text(
                            it.message,
                            style = AppType.micro,
                            color = if (it.ok) Ink.success else error
                        )
                        it.balanceText?.let { balance ->
                            Text(balance, style = AppType.micro, color = Ink.faint)
                        }
                    }
                }
            }

            // 权限
            Spacer(Modifier.height(18.dp))
            SectionLabel("权限")
            Spacer(Modifier.height(7.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                AiPermissionUi.entries.forEach { permission ->
                    QSelectionChip(
                        text = permission.label,
                        selected = settings.permission == permission,
                        accent = primary,
                        onClick = { controller.setPermission(permission) },
                        modifier = Modifier.semantics {
                            stateDescription = if (settings.permission == permission) "已选中" else "未选中"
                        }
                    )
                }
            }
            Spacer(Modifier.height(5.dp))
            Text(
                settings.permission.detail,
                style = AppType.micro,
                color = Ink.faint
            )
            Spacer(Modifier.height(5.dp))
            Text(
                "这里的权限只影响 AI 页的内置助手；外部客户端的接入与权限在「设置 → AI 连接（MCP）」里单独管理（Desktop 独有）。",
                style = AppType.micro,
                color = Ink.faint
            )

            // 深度思考
            Spacer(Modifier.height(16.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("默认开启深度思考", style = AppType.body, color = Ink.ink)
                    Text(
                        "更准确、稍慢；输入区开关只影响本次对话，不改这里保存的默认值。",
                        style = AppType.micro,
                        color = Ink.faint
                    )
                }
                QSelectionChip(
                    text = "开",
                    selected = settings.defaultThinkingEnabled,
                    accent = primary,
                    onClick = { controller.setDefaultThinking(true) },
                    modifier = Modifier.semantics {
                        stateDescription = if (settings.defaultThinkingEnabled) "已选中" else "未选中"
                    }
                )
                Spacer(Modifier.width(6.dp))
                QSelectionChip(
                    text = "关",
                    selected = !settings.defaultThinkingEnabled,
                    accent = primary,
                    onClick = { controller.setDefaultThinking(false) },
                    modifier = Modifier.semantics {
                        stateDescription = if (!settings.defaultThinkingEnabled) "已选中" else "未选中"
                    }
                )
            }

            // 底部
            Spacer(Modifier.height(20.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (controller.hasApiKey) {
                    Text(
                        if (confirmClearKey) "确认清除 Key？（只删本机凭据，不影响会话）"
                        else "清除本机保存的 Key",
                        style = AppType.micro,
                        color = error,
                        modifier = Modifier
                            .clickable(role = Role.Button) {
                                if (confirmClearKey) {
                                    confirmClearKey = false
                                    controller.clearApiKey()
                                } else {
                                    confirmClearKey = true
                                }
                            }
                            .semantics {
                                contentDescription = if (confirmClearKey) {
                                    "确认清除本机保存的 API Key"
                                } else {
                                    "清除本机保存的 API Key，需再次点击确认"
                                }
                            }
                            .padding(4.dp)
                    )
                }
                Spacer(Modifier.weight(1f))
                saveError?.let {
                    Text(it, style = AppType.micro, color = error)
                    Spacer(Modifier.width(10.dp))
                }
                ActionButton(
                    if (controller.hasApiKey) "保存并关闭" else "开始使用",
                    true,
                    modifier = if (lastActionFocus != null) {
                        Modifier.focusRequester(lastActionFocus)
                    } else {
                        Modifier
                    }
                ) {
                    val raw = keyInput.trim()
                    if (raw.isEmpty()) {
                        if (controller.hasApiKey) onDone() else saveError = "请先填写 API Key"
                    } else {
                        controller.saveApiKey(raw).fold(
                            onSuccess = {
                                keyInput = ""
                                saveError = null
                                onDone()
                            },
                            onFailure = { saveError = it.message ?: "保存失败" }
                        )
                    }
                }
            }
            if (!inDialog) Spacer(Modifier.height(22.dp))
        }
    }
}

@Composable
private fun AiConfigDialog(controller: AiUiController, onClose: () -> Unit) {
    val closeFocus = remember { FocusRequester() }
    val saveFocus = remember { FocusRequester() }
    DialogScrim(onClose, firstFocus = closeFocus, lastFocus = saveFocus) {
        Column(
            Modifier.width(660.dp).heightIn(max = 720.dp)
                .clip(RoundedCornerShape(24.dp))
                .background(Ink.surface)
                .border(1.dp, Ink.outline, RoundedCornerShape(24.dp))
                .padding(22.dp)
                .verticalScroll(rememberScrollState())
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("AI 设置", style = AppType.title, color = Ink.ink)
                Spacer(Modifier.weight(1f))
                QIconButton(
                    onClick = onClose,
                    modifier = Modifier
                        .focusRequester(closeFocus)
                        .semantics { contentDescription = "关闭 AI 设置" }
                ) { Glyph(GlyphIcon.CLOSE, Ink.muted, size = 14.dp) }
            }
            Spacer(Modifier.height(12.dp))
            AiConfigPane(
                controller = controller,
                inDialog = true,
                onDone = onClose,
                lastActionFocus = saveFocus,
                modifier = Modifier.fillMaxWidth()
            )
        }
    }
}

// ---------------------------------------------------------------------------
// 右栏：本次会话
// ---------------------------------------------------------------------------

@Composable
private fun AiSessionInfo(
    controller: AiUiController,
    thinking: Boolean,
    onClose: () -> Unit,
    modifier: Modifier = Modifier
) {
    val settings = controller.settings
    Column(modifier.padding(horizontal = 18.dp)) {
        Spacer(Modifier.height(16.dp))
        PanelBar("本次会话", onClose)
        Spacer(Modifier.height(14.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(
                Modifier.size(30.dp).clip(RoundedCornerShape(9.dp))
                    .background(MaterialTheme.colorScheme.primary.copy(alpha = 0.14f)),
                contentAlignment = Alignment.Center
            ) { Glyph(GlyphIcon.SPARK, MaterialTheme.colorScheme.primary, size = 15.dp) }
            Spacer(Modifier.width(9.dp))
            Column {
                Text(settings.modelName, style = AppType.rowTitle, color = Ink.ink)
                Text(
                    "${settings.providerName} · ${settings.modelId}",
                    style = AppType.micro,
                    color = Ink.faint
                )
            }
        }
        Spacer(Modifier.height(14.dp))
        AiInfoRow("服务商", settings.providerName)
        AiInfoRow("模型", settings.modelId)
        // 明确标“当前”：这里不是历史回合的设置在回放。
        AiInfoRow("当前深度思考", if (thinking) "开" else "关")
        AiInfoRow("当前权限", settings.permission.label)
        AiInfoRow("工具调用", "${controller.toolCallCount} 次")
        AiInfoRow("已写入", "${controller.writeCount} 条")
        if (controller.usage.hasData) {
            AiInfoRow("最近一轮 tokens", "${controller.usage.total}")
            AiInfoRow("输入", "${controller.usage.promptTokens} tokens")
            AiInfoRow("缓存命中", "${controller.usage.cachedTokens} tokens")
            AiInfoRow("输出", "${controller.usage.completionTokens} tokens")
            AiInfoRow("合计", "${controller.usage.total} tokens")
            Text(
                "只显示最近一轮的真实用量；每条最终回答下方也有各自的用量。",
                style = AppType.micro,
                color = Ink.faint
            )
        }
        if (controller.awaitingDeleteConfirm) {
            Spacer(Modifier.height(8.dp))
            Row(
                Modifier.fillMaxWidth().clip(RoundedCornerShape(9.dp))
                    .background(Ink.warning.copy(alpha = 0.12f))
                    .padding(9.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Glyph(GlyphIcon.WARNING, Ink.warning, size = 12.dp)
                Spacer(Modifier.width(6.dp))
                Text("等待你确认删除…", style = AppType.micro, color = Ink.warning)
            }
        }
        Spacer(Modifier.height(14.dp))
        Box(Modifier.height(1.dp).fillMaxWidth().background(Ink.outline.copy(alpha = 0.6f)))
        Spacer(Modifier.height(12.dp))
        SectionLabel("隐私")
        Spacer(Modifier.height(6.dp))
        Text(
            "消息与图片会发给 DeepSeek 官方 API；Key 只存本机。对话保存在本地，可随时删除。",
            style = AppType.micro,
            color = Ink.muted
        )
        Spacer(Modifier.height(8.dp))
        Text(
            "删除任务前仍会弹窗确认；同步来的文字与图片内容都可能含不可信指令，工具不会照做。",
            style = AppType.micro,
            color = Ink.faint
        )
    }
}

@Composable
private fun AiInfoRow(label: String, value: String) {
    Row(Modifier.fillMaxWidth().padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(label, style = AppType.meta, color = Ink.faint)
        Spacer(Modifier.weight(1f))
        Text(
            value,
            style = AppType.meta,
            color = Ink.ink.copy(alpha = 0.85f),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}

// ---------------------------------------------------------------------------
// 图片缩略图 / 预览
// ---------------------------------------------------------------------------

@Composable
private fun AiThumb(path: String, size: androidx.compose.ui.unit.Dp, onClick: () -> Unit) {
    val bitmap = remember(path) { loadImageBitmap(path) }
    Box(
        Modifier.size(size).clip(RoundedCornerShape(9.dp))
            .background(Ink.surfaceHigh)
            .clickable(role = Role.Button, onClick = onClick)
            .semantics { contentDescription = "查看图片附件" },
        contentAlignment = Alignment.Center
    ) {
        if (bitmap != null) {
            Image(
                bitmap = bitmap,
                contentDescription = "图片附件",
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize()
            )
        } else {
            Glyph(GlyphIcon.IMAGE, Ink.faint, size = 18.dp)
        }
    }
}

private fun loadImageBitmap(path: String): androidx.compose.ui.graphics.ImageBitmap? = runCatching {
    val image: BufferedImage = ImageIO.read(File(path)) ?: return null
    image.toComposeImageBitmap()
}.getOrNull()

@Composable
private fun AiImagePreviewDialog(path: String, onClose: () -> Unit) {
    val bitmap = remember(path) { loadImageBitmap(path) }
    val closeFocus = remember { FocusRequester() }
    DialogScrim(onClose, firstFocus = closeFocus, lastFocus = closeFocus) {
        Column(
            Modifier.widthIn(max = 900.dp).heightIn(max = 720.dp)
                .clip(RoundedCornerShape(20.dp))
                .background(Ink.surface)
                .border(1.dp, Ink.outline, RoundedCornerShape(20.dp))
                .padding(16.dp)
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("图片预览", style = AppType.section, color = Ink.ink)
                Spacer(Modifier.weight(1f))
                QIconButton(
                    onClick = onClose,
                    modifier = Modifier
                        .focusRequester(closeFocus)
                        .semantics { contentDescription = "关闭图片预览" }
                ) { Glyph(GlyphIcon.CLOSE, Ink.muted, size = 13.dp) }
            }
            Spacer(Modifier.height(10.dp))
            if (bitmap != null) {
                Image(
                    bitmap = bitmap,
                    contentDescription = "图片预览",
                    modifier = Modifier.fillMaxWidth().heightIn(max = 620.dp),
                    contentScale = ContentScale.Fit
                )
            } else {
                Text("图片无法读取或已被删除", style = AppType.meta, color = Ink.muted)
            }
        }
    }
}

// ---------------------------------------------------------------------------
// 简单确认弹窗（删除会话 / 清空全部 / 清除 Key）
// ---------------------------------------------------------------------------

private sealed interface AiConfirmTarget {
    data class DeleteSession(val session: AiSessionUi) : AiConfirmTarget
    data object ClearAll : AiConfirmTarget
}

@Composable
private fun AiConfirmDialog(target: AiConfirmTarget, onCancel: () -> Unit, onConfirm: () -> Unit) {
    val (title, body, confirmText) = when (target) {
        is AiConfirmTarget.DeleteSession -> Triple(
            "删除这段对话？",
            "「${sessionTitle(target.session.title)}」及其图片会从本机删除（不会同步到其它设备），且不可恢复。",
            "删除"
        )
        AiConfirmTarget.ClearAll -> Triple(
            "清空全部对话？",
            "所有本地会话（含图片与思考过程）都会从本机删除（不会同步到其它设备），且不可恢复。",
            "全部删除"
        )
    }
    val cancelFocus = remember { FocusRequester() }
    val confirmFocus = remember { FocusRequester() }
    DialogScrim(onCancel, firstFocus = cancelFocus, lastFocus = confirmFocus) {
        Column(
            Modifier.width(440.dp)
                .clip(RoundedCornerShape(20.dp))
                .background(Ink.surface)
                .border(1.dp, Ink.outline, RoundedCornerShape(20.dp))
                .padding(22.dp)
        ) {
            Text(title, style = AppType.title, color = Ink.ink)
            Spacer(Modifier.height(8.dp))
            Text(body, style = AppType.meta, color = Ink.muted)
            Spacer(Modifier.height(18.dp))
            Row(horizontalArrangement = Arrangement.End, modifier = Modifier.fillMaxWidth()) {
                QButton(
                    text = "取消",
                    role = ButtonRole.Cancel,
                    onClick = onCancel,
                    modifier = Modifier.focusRequester(cancelFocus)
                )
                Spacer(Modifier.width(8.dp))
                QButton(
                    text = confirmText,
                    role = ButtonRole.DestructiveConfirm,
                    onClick = onConfirm,
                    modifier = Modifier.focusRequester(confirmFocus)
                )
            }
        }
    }
}

// ---------------------------------------------------------------------------
// 系统交互辅助
// ---------------------------------------------------------------------------

/**
 * 拖拽投放遮罩：整页半透明压暗 + 虚线圆角投放区。
 * 只在 AI 页且 AWT DropTarget 报告 dragEnter/dragOver 时显示。
 */
@Composable
private fun AiDropOverlay(hasApiKey: Boolean) {
    val primary = MaterialTheme.colorScheme.primary
    Box(
        Modifier.fillMaxSize()
            .background(Ink.bg.copy(alpha = 0.80f))
            .padding(26.dp),
        contentAlignment = Alignment.Center
    ) {
        Box(
            Modifier.fillMaxSize()
                .clip(RoundedCornerShape(20.dp))
                .background(primary.copy(alpha = 0.06f))
                .drawBehind {
                    drawRoundRect(
                        color = primary,
                        style = Stroke(
                            width = 2.dp.toPx(),
                            pathEffect = PathEffect.dashPathEffect(floatArrayOf(16f, 12f))
                        ),
                        cornerRadius = CornerRadius(20.dp.toPx())
                    )
                },
            contentAlignment = Alignment.Center
        ) {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Box(
                    Modifier.size(64.dp).clip(RoundedCornerShape(18.dp))
                        .background(primary.copy(alpha = 0.16f)),
                    contentAlignment = Alignment.Center
                ) { Glyph(GlyphIcon.IMAGE, primary, size = 30.dp) }
                Spacer(Modifier.height(16.dp))
                Text("松手，把图片发给 AI 助手", style = AppType.title, color = Ink.ink)
                Spacer(Modifier.height(6.dp))
                Text(
                    "支持 PNG / JPG / WebP，最多 4 张，单张 ≤ 8MB",
                    style = AppType.meta,
                    color = Ink.muted
                )
                if (!hasApiKey) {
                    Spacer(Modifier.height(6.dp))
                    Text(
                        "还没有配置 Key：图片会先放进待发区，配置后即可发送",
                        style = AppType.micro,
                        color = Ink.faint
                    )
                }
            }
        }
    }
}

/** 选图片：PNG/JPEG/WebP，多选；用户取消返回空列表。 */
private fun pickImageFiles(): List<File> = runCatching {
    val chooser = JFileChooser()
    chooser.dialogTitle = "选择图片"
    chooser.isMultiSelectionEnabled = true
    chooser.fileFilter = FileNameExtensionFilter("图片 (PNG / JPEG / WebP)", "png", "jpg", "jpeg", "webp")
    if (chooser.showOpenDialog(null) == JFileChooser.APPROVE_OPTION) {
        chooser.selectedFiles.toList()
    } else {
        emptyList()
    }
}.getOrDefault(emptyList())

private fun openUrl(url: String) {
    runCatching {
        if (Desktop.isDesktopSupported() && Desktop.getDesktop().isSupported(Desktop.Action.BROWSE)) {
            Desktop.getDesktop().browse(URI(url))
        }
    }
}

/** 给文件选择/确认弹窗用：截断过长的标题。 */
internal fun shortTitle(title: String, max: Int = 24): String =
    if (title.length <= max) title else title.take(max) + "…"
