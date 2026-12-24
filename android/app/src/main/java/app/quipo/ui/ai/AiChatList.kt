package app.quipo.ui.ai

import android.graphics.BitmapFactory
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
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
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import app.quipo.ai.AiStreamingState
import app.quipo.ai.AiToolStep
import app.quipo.ai.AiToolStepStatus
import app.quipo.ai.AiTurnError
import app.quipo.ai.model.AiEntityRef
import app.quipo.ai.model.AiEntry
import app.quipo.ai.model.AiImageRef
import app.quipo.ui.theme.Space
import java.io.File

/**
 * AI 对话消息流：用户气泡、助手消息（思考折叠 + Markdown + 错误 + 信息气泡）、
 * 紧凑工具步骤行、流式中的临时气泡。
 *
 * 只渲染核心层给的数据；不显示原始 JSON / 内部 id / 堆栈。
 */
@Composable
fun AiChatList(
    entries: List<AiEntry>,
    streaming: AiStreamingState,
    toolSteps: List<AiToolStep>,
    lastError: AiTurnError?,
    thinkingSeconds: Map<String, Int> = emptyMap(),
    imageLoader: (AiImageRef) -> File?,
    onOpenImage: (AiImageRef) -> Unit,
    onOpenTask: (AiEntityRef) -> Unit,
    onOpenList: (AiEntityRef) -> Unit,
    onRetry: () -> Unit,
    onCheckKey: (() -> Unit)? = null,
    onOpenUsage: (AiEntry.Assistant) -> Unit,
    listState: LazyListState,
    modifier: Modifier = Modifier,
    /** 底部留白：让最后一条能滚到悬浮输入区上方（由页面按输入区高度传入）。 */
    contentPaddingBottom: androidx.compose.ui.unit.Dp = Space.l
) {
    val items = remember(entries) { chatItems(entries) }
    val finalAssistantIds = remember(entries) { finalAssistantIds(entries) }
    // 同一条错误不在助手气泡和列表尾的 ErrorBar 里各显示一次；有 lastError 时由 ErrorBar 统一承载重试。
    val lastAssistantErrorId = remember(entries) {
        entries.lastOrNull { it is AiEntry.Assistant && it.error != null }?.id
    }

    LazyColumn(
        state = listState,
        modifier = modifier.fillMaxSize(),
        contentPadding = PaddingValues(
            start = Space.l,
            end = Space.l,
            top = Space.s,
            bottom = contentPaddingBottom
        ),
        verticalArrangement = Arrangement.spacedBy(Space.m)
    ) {
        items(items, key = { it.key }) { item ->
            when (item) {
                is ChatItem.Single -> when (val entry = item.entry) {
                    is AiEntry.User -> UserEntry(entry, imageLoader, onOpenImage)
                    is AiEntry.Assistant -> AssistantEntry(
                        entry = entry,
                        thinkingSeconds = thinkingSeconds[entry.id],
                        showError = lastError == null || entry.id != lastAssistantErrorId,
                        showUsage = entry.id in finalAssistantIds,
                        onOpenUsage = { onOpenUsage(entry) }
                    )
                    is AiEntry.Tool -> ToolEntryCard(
                        label = entry.label ?: entry.name,
                        status = if (entry.ok) AiToolStepStatus.OK else AiToolStepStatus.FAILED,
                        summary = entry.summary,
                        errorCode = entry.errorCode,
                        resultJson = entry.resultJson,
                        refs = entry.refs,
                        onOpenTask = onOpenTask,
                        onOpenList = onOpenList
                    )
                }

                is ChatItem.ToolGroup -> Column(
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    item.tools.forEach { tool ->
                        ToolEntryCard(
                            label = tool.label ?: tool.name,
                            status = if (tool.ok) AiToolStepStatus.OK else AiToolStepStatus.FAILED,
                            summary = tool.summary,
                            errorCode = tool.errorCode,
                            resultJson = tool.resultJson,
                            refs = tool.refs,
                            onOpenTask = onOpenTask,
                            onOpenList = onOpenList
                        )
                    }
                }
            }
        }

        if (streaming.active) {
            item(key = "streaming") {
                StreamingBubble(
                    streaming = streaming,
                    toolSteps = toolSteps,
                    onOpenTask = onOpenTask,
                    onOpenList = onOpenList
                )
            }
        }

        if (lastError != null && !streaming.active) {
            item(key = "error-${lastError.message}") {
                ErrorBar(error = lastError, onRetry = onRetry, onCheckKey = onCheckKey)
            }
        }
    }
}

// ---------------------------------------------------------------------------
// 条目整理：跳过没有内容的中间助手消息，连续工具调用合成一组
// ---------------------------------------------------------------------------

private sealed interface ChatItem {
    val key: String

    data class Single(val entry: AiEntry) : ChatItem {
        override val key: String get() = entry.id
    }

    data class ToolGroup(val tools: List<AiEntry.Tool>) : ChatItem {
        override val key: String get() = "tools-${tools.first().id}"
    }
}

private fun chatItems(entries: List<AiEntry>): List<ChatItem> {
    val out = ArrayList<ChatItem>()
    val tools = ArrayList<AiEntry.Tool>()

    fun flushTools() {
        if (tools.isNotEmpty()) {
            out += ChatItem.ToolGroup(tools.toList())
            tools.clear()
        }
    }

    entries.forEach { entry ->
        when (entry) {
            is AiEntry.Tool -> tools += entry
            is AiEntry.Assistant -> {
                // 中间轮次（没有正文/错误）不单独占一行：工具结果由 Tool 条目展示
                if (entry.text.isBlank() && entry.error == null && !entry.stopped) {
                    return@forEach
                }
                flushTools()
                out += ChatItem.Single(entry)
            }

            is AiEntry.User -> {
                flushTools()
                out += ChatItem.Single(entry)
            }
        }
    }
    flushTools()
    return out
}

/** 每一轮里最后一条有正文的助手消息（信息气泡只挂在这里）。 */
private fun finalAssistantIds(entries: List<AiEntry>): Set<String> {
    val ids = HashSet<String>()
    var pending: String? = null
    entries.forEach { entry ->
        when (entry) {
            is AiEntry.User -> {
                pending?.let { ids += it }
                pending = null
            }

            is AiEntry.Assistant -> if (entry.text.isNotBlank()) pending = entry.id
            is AiEntry.Tool -> Unit
        }
    }
    pending?.let { ids += it }
    return ids
}

// ---------------------------------------------------------------------------
// 用户消息
// ---------------------------------------------------------------------------

@Composable
private fun UserEntry(
    entry: AiEntry.User,
    imageLoader: (AiImageRef) -> File?,
    onOpenImage: (AiImageRef) -> Unit
) {
    Column(
        modifier = Modifier.fillMaxWidth(),
        horizontalAlignment = Alignment.End
    ) {
        if (entry.images.isNotEmpty()) {
            Row(
                horizontalArrangement = Arrangement.spacedBy(Space.s),
                modifier = Modifier.padding(bottom = if (entry.text.isBlank()) 0.dp else Space.xs)
            ) {
                entry.images.forEach { ref ->
                    AiImageThumb(ref = ref, file = imageLoader(ref), onClick = { onOpenImage(ref) })
                }
            }
        }
        if (entry.text.isNotBlank()) {
            Surface(
                shape = RoundedCornerShape(20.dp),
                color = MaterialTheme.colorScheme.primary,
                contentColor = MaterialTheme.colorScheme.onPrimary,
                modifier = Modifier.widthIn(max = 320.dp)
            ) {
                Text(
                    text = entry.text,
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.padding(horizontal = Space.m, vertical = Space.s)
                )
            }
        }
    }
}

// ---------------------------------------------------------------------------
// 助手消息
// ---------------------------------------------------------------------------

@Composable
private fun AssistantEntry(
    entry: AiEntry.Assistant,
    thinkingSeconds: Int?,
    showError: Boolean,
    showUsage: Boolean,
    onOpenUsage: () -> Unit
) {
    Column(Modifier.fillMaxWidth()) {
        val reasoning = entry.reasoning.orEmpty()
        if (reasoning.isNotBlank()) {
            ThinkingSection(
                reasoning = reasoning,
                streaming = false,
                seconds = thinkingSeconds
            )
            Spacer(Modifier.height(Space.xs))
        }
        if (entry.text.isNotBlank()) {
            AiMarkdownText(entry.text)
        }
        if (entry.error != null && showError) {
            Spacer(Modifier.height(Space.xs))
            Surface(
                shape = RoundedCornerShape(12.dp),
                color = MaterialTheme.colorScheme.errorContainer
            ) {
                Text(
                    text = entry.error,
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onErrorContainer,
                    modifier = Modifier.padding(horizontal = Space.m, vertical = Space.s)
                )
            }
        }
        if (entry.stopped) {
            Text(
                "已停止生成",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        // 信息气泡只挂在「最终回答」上，工具轮次不出现
        if (showUsage && (entry.text.isNotBlank() || entry.usage != null)) {
            Spacer(Modifier.height(Space.xxs))
            Surface(
                onClick = onOpenUsage,
                shape = CircleShape,
                color = MaterialTheme.colorScheme.surfaceContainerHigh
            ) {
                Row(
                    Modifier.padding(horizontal = Space.s, vertical = 3.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(
                        Icons.Default.Info,
                        contentDescription = "本轮用量与会话信息",
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(12.dp)
                    )
                    Spacer(Modifier.width(4.dp))
                    Text(
                        text = usageChipLabel(entry.usage),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }
    }
}

/**
 * 思考过程折叠条：「思考中…」/「已深度思考 N 秒」。
 *
 * 展开后限高 320dp 并可滚动，长 reasoning 不会把整条消息撑爆。
 */
@Composable
fun ThinkingSection(reasoning: String, streaming: Boolean, seconds: Int? = null) {
    var expanded by rememberSaveable { mutableStateOf(false) }
    Column {
        Row(
            modifier = Modifier
                .clip(RoundedCornerShape(50))
                .clickable { expanded = !expanded }
                .padding(vertical = 2.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(
                imageVector = if (expanded) Icons.Default.KeyboardArrowUp else Icons.Default.KeyboardArrowDown,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(14.dp)
            )
            AiSparkGlyph(tint = MaterialTheme.colorScheme.onSurfaceVariant)
            Spacer(Modifier.width(4.dp))
            Text(
                text = reasoningLabel(streaming, seconds),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        AnimatedVisibility(visible = expanded) {
            Surface(
                shape = RoundedCornerShape(12.dp),
                color = MaterialTheme.colorScheme.surfaceContainerLow,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = Space.xs)
            ) {
                Box(Modifier.heightIn(max = 320.dp)) {
                    Text(
                        text = reasoning,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier
                            .verticalScroll(rememberScrollState())
                            .padding(Space.m)
                    )
                }
            }
        }
    }
}

// ---------------------------------------------------------------------------
// 流式气泡
// ---------------------------------------------------------------------------

@Composable
private fun StreamingBubble(
    streaming: AiStreamingState,
    toolSteps: List<AiToolStep>,
    onOpenTask: (AiEntityRef) -> Unit,
    onOpenList: (AiEntityRef) -> Unit
) {
    Column(Modifier.fillMaxWidth()) {
        if (streaming.reasoning.isNotBlank()) {
            ThinkingSection(reasoning = streaming.reasoning, streaming = true)
            Spacer(Modifier.height(Space.xs))
        }
        if (toolSteps.isNotEmpty()) {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                toolSteps.forEach { step ->
                    ToolEntryCard(
                        label = step.label,
                        status = step.status,
                        summary = step.summary,
                        errorCode = null,
                        refs = step.refs,
                        onOpenTask = onOpenTask,
                        onOpenList = onOpenList
                    )
                }
            }
            Spacer(Modifier.height(Space.xs))
        }
        if (streaming.text.isNotBlank()) {
            // 流式正文的最小指示：光标在解析后追加到最后一个块，不改写 Markdown 语法。
            AiMarkdownText(streaming.text, streamingCursor = true)
        } else if (streaming.reasoning.isBlank() && toolSteps.isEmpty()) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                CircularProgressIndicator(Modifier.size(14.dp), strokeWidth = 2.dp)
                Spacer(Modifier.width(Space.s))
                Text(
                    "正在思考…",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}

// ---------------------------------------------------------------------------
// 工具步骤（紧凑一行，点开看详情）
// ---------------------------------------------------------------------------

@Composable
fun ToolEntryCard(
    label: String,
    status: AiToolStepStatus,
    summary: String?,
    errorCode: String?,
    resultJson: String? = null,
    refs: List<AiEntityRef>,
    onOpenTask: (AiEntityRef) -> Unit,
    onOpenList: (AiEntityRef) -> Unit
) {
    var expanded by rememberSaveable { mutableStateOf(false) }
    val safeFields = remember(resultJson) { safeToolDetail(resultJson) }
    val hasDetails = !summary.isNullOrBlank() || errorCode != null ||
        refs.isNotEmpty() || safeFields.isNotEmpty()
    Surface(
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(Modifier.padding(horizontal = 10.dp)) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable(enabled = hasDetails) { expanded = !expanded }
                    .padding(vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                ToolStatusIcon(status)
                Spacer(Modifier.width(6.dp))
                Text(
                    text = label,
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false)
                )
                if (!summary.isNullOrBlank()) {
                    Spacer(Modifier.width(6.dp))
                    Text(
                        text = summary,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f)
                    )
                } else {
                    Spacer(Modifier.weight(1f))
                }
                if (hasDetails) {
                    Icon(
                        imageVector = if (expanded) Icons.Default.KeyboardArrowUp
                        else Icons.Default.KeyboardArrowDown,
                        contentDescription = if (expanded) "收起详情" else "展开详情",
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(15.dp)
                    )
                }
            }
            AnimatedVisibility(visible = expanded) {
                Column(Modifier.padding(start = 18.dp, bottom = Space.s)) {
                    if (!summary.isNullOrBlank()) {
                        Text(
                            text = summary,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    if (errorCode != null) {
                        Text(
                            text = "错误码：$errorCode",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.error
                        )
                    }
                    safeFields.forEach { (label, value) ->
                        Text(
                            text = "$label：$value",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    if (refs.isNotEmpty()) {
                        Spacer(Modifier.height(Space.xs))
                        AiRefChips(refs = refs, onOpenTask = onOpenTask, onOpenList = onOpenList)
                    }
                }
            }
        }
    }
}

@Composable
private fun ToolStatusIcon(status: AiToolStepStatus) {
    when (status) {
        AiToolStepStatus.RUNNING -> CircularProgressIndicator(
            modifier = Modifier.size(12.dp),
            strokeWidth = 1.6.dp
        )

        AiToolStepStatus.OK -> Icon(
            Icons.Default.Check,
            contentDescription = "成功",
            tint = MaterialTheme.colorScheme.tertiary,
            modifier = Modifier.size(14.dp)
        )

        AiToolStepStatus.WAITING_CONFIRM -> Icon(
            Icons.Default.Warning,
            contentDescription = "等待你确认",
            tint = MaterialTheme.colorScheme.primary,
            modifier = Modifier.size(14.dp)
        )

        AiToolStepStatus.FAILED -> Icon(
            Icons.Default.Warning,
            contentDescription = "失败",
            tint = MaterialTheme.colorScheme.error,
            modifier = Modifier.size(14.dp)
        )

        AiToolStepStatus.CANCELLED -> Icon(
            Icons.Default.Close,
            contentDescription = "已取消",
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(14.dp)
        )
    }
}

/**
 * 工具结果里的实体引用芯片：任务 → 详情，清单 → 清单页；
 * 其它类型（备忘/习惯/课程…）保留禁用态说明，不再静默丢弃。
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun AiRefChips(
    refs: List<AiEntityRef>,
    onOpenTask: (AiEntityRef) -> Unit,
    onOpenList: (AiEntityRef) -> Unit
) {
    FlowRow(
        horizontalArrangement = Arrangement.spacedBy(Space.xs),
        verticalArrangement = Arrangement.spacedBy(Space.xs)
    ) {
        refs.forEach { ref ->
            val chip = refChipUi(ref.type, ref.title)
            val enabled = chip.action != AiRefChipAction.NONE
            Surface(
                onClick = {
                    when (chip.action) {
                        AiRefChipAction.OPEN_TASK -> onOpenTask(ref)
                        AiRefChipAction.OPEN_LIST -> onOpenList(ref)
                        AiRefChipAction.NONE -> Unit
                    }
                },
                enabled = enabled,
                shape = RoundedCornerShape(50),
                color = if (enabled) {
                    MaterialTheme.colorScheme.primaryContainer
                } else {
                    MaterialTheme.colorScheme.surfaceContainerHigh
                },
                contentColor = if (enabled) {
                    MaterialTheme.colorScheme.onPrimaryContainer
                } else {
                    MaterialTheme.colorScheme.onSurfaceVariant
                },
                modifier = Modifier.semantics {
                    if (!enabled) stateDescription = "暂不支持打开"
                }
            ) {
                Text(
                    text = if (enabled) chip.label else "${chip.label}（暂不支持打开）",
                    style = MaterialTheme.typography.labelSmall,
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
    }
}

// ---------------------------------------------------------------------------
// 错误条
// ---------------------------------------------------------------------------

@Composable
fun ErrorBar(error: AiTurnError, onRetry: () -> Unit, onCheckKey: (() -> Unit)? = null) {
    Surface(
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.errorContainer,
        modifier = Modifier.fillMaxWidth()
    ) {
        Row(
            Modifier.padding(start = Space.m, end = Space.xs, top = Space.xs, bottom = Space.xs),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(
                Icons.Default.Warning,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onErrorContainer,
                modifier = Modifier.size(16.dp)
            )
            Spacer(Modifier.width(Space.s))
            Text(
                text = error.message,
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onErrorContainer,
                modifier = Modifier.weight(1f)
            )
            if (onCheckKey != null && errorNeedsKeyCheck(error.message)) {
                TextButton(onClick = onCheckKey) {
                    Text("检查 Key", color = MaterialTheme.colorScheme.onErrorContainer)
                }
            }
            if (error.retryable || error.stopped) {
                TextButton(onClick = onRetry) {
                    Icon(
                        Icons.Default.Refresh,
                        contentDescription = null,
                        modifier = Modifier.size(14.dp),
                        tint = MaterialTheme.colorScheme.onErrorContainer
                    )
                    Spacer(Modifier.width(4.dp))
                    Text("重试", color = MaterialTheme.colorScheme.onErrorContainer)
                }
            }
        }
    }
}

// ---------------------------------------------------------------------------
// 图片
// ---------------------------------------------------------------------------

/** 本地图片缩略图；文件缺失时显示占位，不崩溃。 */
@Composable
fun AiImageThumb(ref: AiImageRef, file: File?, size: Int = 76, onClick: () -> Unit = {}) {
    val bitmap = remember(ref.id, file?.absolutePath) {
        file?.let { runCatching { BitmapFactory.decodeFile(it.absolutePath) }.getOrNull() }
    }
    Box(
        modifier = Modifier
            .size(size.dp)
            .clip(RoundedCornerShape(14.dp))
            .background(MaterialTheme.colorScheme.surfaceContainerHigh)
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center
    ) {
        if (bitmap != null) {
            Image(
                bitmap = bitmap.asImageBitmap(),
                contentDescription = "图片",
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize()
            )
        } else {
            Text(
                "图片不可用",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

/** 点开大图：全屏黑色背景，点任意位置关闭。 */
@Composable
fun AiImagePreviewDialog(ref: AiImageRef, file: File?, onDismiss: () -> Unit) {
    val bitmap = remember(ref.id, file?.absolutePath) {
        file?.let { runCatching { BitmapFactory.decodeFile(it.absolutePath) }.getOrNull() }
    }
    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        Box(
            Modifier
                .fillMaxSize()
                .background(Color.Black)
                .clickable(onClick = onDismiss),
            contentAlignment = Alignment.Center
        ) {
            if (bitmap != null) {
                Image(
                    bitmap = bitmap.asImageBitmap(),
                    contentDescription = "大图",
                    contentScale = ContentScale.Fit,
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 720.dp)
                        .padding(Space.l)
                )
            } else {
                Text("图片不可用", color = Color.White)
            }
            // 保留「点任意处关闭」，同时给一个明确的关闭按钮（可聚焦、有语义）。
            IconButton(
                onClick = onDismiss,
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .padding(Space.l)
                    .size(48.dp)
            ) {
                Icon(
                    Icons.Default.Close,
                    contentDescription = "关闭图片预览",
                    tint = Color.White
                )
            }
        }
    }
}
