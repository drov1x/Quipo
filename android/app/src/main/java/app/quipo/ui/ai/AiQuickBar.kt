package app.quipo.ui.ai

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.scale
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import app.quipo.ui.components.AddTaskButton
import app.quipo.ui.components.DockTab
import app.quipo.ui.components.FloatingDock
import kotlinx.coroutines.launch

/**
 * 底部一行：平时是 dock + `+`；在 dock 上**向右拖**超过阈值后，合并成通栏 AI 输入框（微信式）。
 *
 * 状态由调用方（ScheduleApp）持有，便于：
 * - 在快捷输入打开时铺一层**全屏透明点击捕获层**（点其它地方先关闭，不触发下面控件）；
 * - 键盘收起（返回/失焦）时自动收起并恢复 dock。
 *
 * 本组件只负责布局与手势：拖动/回弹、输入条锚定在 IME 上方（底部留白取 IME ∪ 导航栏）、
 * 左滑关闭、输入框失焦通知。
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun DockWithAiQuickBar(
    tabs: List<DockTab>,
    currentKey: String,
    onSelect: (String) -> Unit,
    plusEnabled: Boolean,
    plusDescription: String,
    onPlus: () -> Unit,
    quickEnabled: Boolean,
    open: Boolean,
    onOpenChange: (Boolean) -> Unit,
    text: String,
    onTextChange: (String) -> Unit,
    onAiSend: (String) -> Unit,
    modifier: Modifier = Modifier
) {
    var dragDp by remember { mutableFloatStateOf(0f) }
    var dragging by remember { mutableStateOf(false) }
    val settle = remember { Animatable(0f) }
    val scope = rememberCoroutineScope()
    val keyboard = LocalSoftwareKeyboardController.current
    val focusRequester = remember { FocusRequester() }

    val dragProgress = (dragDp / AI_QUICK_OPEN_THRESHOLD_DP).coerceIn(0f, 1f)
    val progress = if (dragging) dragProgress else settle.value

    BackHandler(enabled = open) { onOpenChange(false) }

    LaunchedEffect(open) {
        if (open) {
            settle.snapTo(0f)
            focusRequester.requestFocus()
            keyboard?.show()
        } else {
            settle.snapTo(0f)
            keyboard?.hide()
        }
    }

    // 输入框要「悬浮跟随输入法」：底部留白取 IME 与导航栏的较大者，
    // 键盘弹出/收起时随 IME 高度动画移动（ime 已包含导航栏）。
    val bottomInset = WindowInsets.ime.union(WindowInsets.navigationBars)

    Box(modifier = modifier.fillMaxWidth()) {
        if (!open) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp)
                    .padding(bottom = 16.dp)
                    .windowInsetsPadding(WindowInsets.navigationBars)
                    .pointerInput(quickEnabled) {
                        if (!quickEnabled) return@pointerInput
                        detectHorizontalDragGestures(
                            onDragStart = {
                                dragging = true
                                dragDp = 0f
                            },
                            onHorizontalDrag = { change, dragAmount ->
                                // 只认向右拖；已经拉开后允许小幅回拖
                                val next = (dragDp + dragAmount).coerceAtLeast(0f)
                                dragDp = next
                                if (next > 0f) change.consume()
                            },
                            onDragEnd = {
                                dragging = false
                                if (quickEnabled && shouldOpenAiQuickBar(dragDp)) {
                                    onOpenChange(true)
                                } else {
                                    // 未过阈值：从当前位置回弹到 0
                                    scope.launch {
                                        settle.snapTo(dragProgress)
                                        settle.animateTo(0f)
                                    }
                                }
                                dragDp = 0f
                            },
                            onDragCancel = {
                                dragging = false
                                scope.launch {
                                    settle.snapTo(dragProgress)
                                    settle.animateTo(0f)
                                }
                                dragDp = 0f
                            }
                        )
                    },
                horizontalArrangement = Arrangement.Center,
                verticalAlignment = Alignment.CenterVertically
            ) {
                FloatingDock(
                    tabs = tabs,
                    currentKey = currentKey,
                    onSelect = onSelect,
                    modifier = Modifier.alpha(1f - progress)
                )
                Spacer(Modifier.width(10.dp))
                Box(
                    Modifier
                        .alpha(1f - progress)
                        .scale(1f - progress * 0.15f)
                ) {
                    AddTaskButton(
                        onClick = onPlus,
                        enabled = plusEnabled,
                        contentDescription = plusDescription
                    )
                }
            }
        }

        AnimatedVisibility(
            visible = open,
            enter = fadeIn() + scaleIn(initialScale = 0.96f),
            exit = fadeOut() + scaleOut(targetScale = 0.96f)
        ) {
            Box(
                Modifier
                    .fillMaxWidth()
                    .windowInsetsPadding(bottomInset)
                    .padding(horizontal = 16.dp)
                    .padding(bottom = 8.dp)
            ) {
                QuickInputRow(
                    text = text,
                    onTextChange = onTextChange,
                    onSend = { onAiSend(text.trim()) },
                    onClose = { onOpenChange(false) },
                    focusRequester = focusRequester
                )
            }
        }
    }
}

@Composable
private fun QuickInputRow(
    text: String,
    onTextChange: (String) -> Unit,
    onSend: () -> Unit,
    onClose: () -> Unit,
    focusRequester: FocusRequester
) {
    var swipeDp by remember { mutableFloatStateOf(0f) }
    var hadFocus by remember { mutableStateOf(false) }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(56.dp)
            .pointerInput(Unit) {
                detectHorizontalDragGestures(
                    onHorizontalDrag = { change, dragAmount ->
                        swipeDp += dragAmount
                        change.consume()
                        if (swipeDp < -AI_QUICK_OPEN_THRESHOLD_DP) {
                            swipeDp = 0f
                            onClose()
                        }
                    },
                    onDragEnd = { swipeDp = 0f },
                    onDragCancel = { swipeDp = 0f }
                )
            },
        verticalAlignment = Alignment.CenterVertically
    ) {
        Surface(
            shape = RoundedCornerShape(22.dp),
            color = MaterialTheme.colorScheme.surface,
            shadowElevation = 6.dp,
            border = BorderStroke(
                1.dp,
                MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.7f)
            ),
            modifier = Modifier
                .weight(1f)
                .height(56.dp)
        ) {
            Row(
                Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                BasicTextField(
                    value = text,
                    onValueChange = onTextChange,
                    textStyle = MaterialTheme.typography.bodyMedium.copy(
                        color = MaterialTheme.colorScheme.onSurface
                    ),
                    cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                    maxLines = 1,
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                    keyboardActions = KeyboardActions(onSend = { onSend() }),
                    modifier = Modifier
                        .weight(1f)
                        .focusRequester(focusRequester)
                        .onFocusChanged { focus ->
                            if (focus.isFocused) {
                                hadFocus = true
                            } else if (hadFocus) {
                                // 失焦（点别处 / 键盘收起）→ 收起并恢复 dock
                                hadFocus = false
                                onClose()
                            }
                        },
                    decorationBox = { inner ->
                        Box {
                            if (text.isEmpty()) {
                                Text(
                                    "问问 AI 助手…",
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            inner()
                        }
                    }
                )
                Spacer(Modifier.width(8.dp))
                Surface(
                    onClick = onSend,
                    enabled = text.isNotBlank(),
                    shape = CircleShape,
                    color = if (text.isNotBlank()) MaterialTheme.colorScheme.primary
                    else MaterialTheme.colorScheme.surfaceContainerHigh,
                    modifier = Modifier
                        .width(36.dp)
                        .height(36.dp)
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(
                            Icons.AutoMirrored.Filled.Send,
                            contentDescription = "发送给 AI",
                            tint = if (text.isNotBlank()) MaterialTheme.colorScheme.onPrimary
                            else MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f),
                            modifier = Modifier
                                .width(16.dp)
                                .height(16.dp)
                        )
                    }
                }
            }
        }
    }
}
