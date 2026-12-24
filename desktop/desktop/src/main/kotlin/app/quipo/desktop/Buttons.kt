package app.quipo.desktop

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * R1–R15 的语义角色。这里只定义“长什么样”，具体业务动作仍由各模块决定。
 */
enum class ButtonRole {
    Primary,
    Secondary,
    Tertiary,
    DestructiveTrigger,
    DestructiveConfirm,
    Cancel,
    SelectionChip,
    Segmented,
    Icon,
    MenuItem,
    DialogAction,
    Tool,
    Stepper,
    Link,
    WindowChrome
}

data class ButtonMetrics(
    val height: Dp,
    val radius: Dp,
    val horizontalPadding: Dp,
    val minWidth: Dp = 0.dp,
    val width: Dp? = null
)

/**
 * 按钮尺寸唯一来源。PC 标准 34dp，弹窗 38dp，芯片 28dp，图标 30/36dp，窗口控制 44×32dp。
 */
object ButtonTokens {
    val focusRingWidth = 2.dp
    val focusRingOffset = 2.dp
    val focusRingAlpha = 0.70f
    val minPointerTarget = 24.dp
    val iconInline = 30.dp
    val iconHeader = 36.dp
    val windowChromeWidth = 44.dp

    private val standard = ButtonMetrics(height = 34.dp, radius = 10.dp, horizontalPadding = 13.dp)
    private val dialog = ButtonMetrics(height = 38.dp, radius = 10.dp, horizontalPadding = 16.dp)
    private val chip = ButtonMetrics(height = 28.dp, radius = 9.dp, horizontalPadding = 11.dp)
    private val icon = ButtonMetrics(height = iconInline, radius = 9.dp, horizontalPadding = 0.dp, minWidth = iconInline)

    fun metrics(role: ButtonRole): ButtonMetrics = when (role) {
        ButtonRole.Primary,
        ButtonRole.Secondary -> standard

        ButtonRole.Tertiary -> ButtonMetrics(28.dp, 8.dp, 6.dp, minWidth = minPointerTarget)
        ButtonRole.DestructiveTrigger -> ButtonMetrics(28.dp, 8.dp, 6.dp, minWidth = minPointerTarget)
        ButtonRole.DestructiveConfirm -> dialog
        ButtonRole.Cancel -> dialog
        ButtonRole.SelectionChip -> chip
        ButtonRole.Segmented -> ButtonMetrics(28.dp, 8.dp, 12.dp)
        ButtonRole.Icon -> icon
        ButtonRole.MenuItem -> ButtonMetrics(32.dp, 0.dp, 12.dp, width = null)
        ButtonRole.DialogAction -> dialog
        ButtonRole.Tool -> ButtonMetrics(28.dp, 7.dp, 9.dp)
        ButtonRole.Stepper -> ButtonMetrics(28.dp, 7.dp, 0.dp, minWidth = 28.dp, width = 28.dp)
        ButtonRole.Link -> ButtonMetrics(28.dp, 8.dp, 6.dp, minWidth = minPointerTarget)
        ButtonRole.WindowChrome -> ButtonMetrics(
            height = 32.dp,
            radius = 8.dp,
            horizontalPadding = 10.dp,
            width = windowChromeWidth
        )
    }
}

private data class QButtonVisual(
    val container: Color,
    val content: Color,
    val border: Color? = null
)

@Composable
private fun buttonVisual(
    role: ButtonRole,
    hovered: Boolean,
    pressed: Boolean,
    enabled: Boolean,
    active: Boolean
): QButtonVisual {
    val scheme = MaterialTheme.colorScheme
    val primary = scheme.primary
    val error = scheme.error
    val onError = scheme.onError
    val surfaceHigh = Ink.surfaceHigh
    val surfaceHover = Ink.surfaceHover
    val outline = Ink.outline
    val ink = Ink.ink
    val muted = Ink.muted
    val faint = Ink.faint

    if (!enabled) return QButtonVisual(surfaceHigh.copy(alpha = 0.50f), faint)

    return when (role) {
        ButtonRole.Primary -> {
            val bg = when {
                pressed -> lerp(primary, Color.Black, 0.12f)
                hovered -> lerp(primary, Color.White, 0.08f)
                else -> primary
            }
            QButtonVisual(bg, BrandOnColor)
        }

        ButtonRole.Secondary,
        ButtonRole.Cancel,
        ButtonRole.DialogAction -> QButtonVisual(
            when {
                pressed -> outline
                hovered -> surfaceHover
                else -> surfaceHigh
            },
            ink
        )

        ButtonRole.Tertiary,
        ButtonRole.Link -> QButtonVisual(
            when {
                pressed -> primary.copy(alpha = 0.12f)
                hovered -> primary.copy(alpha = 0.08f)
                else -> Color.Transparent
            },
            primary
        )

        ButtonRole.DestructiveTrigger -> QButtonVisual(
            when {
                pressed -> error.copy(alpha = 0.14f)
                hovered -> error.copy(alpha = 0.10f)
                else -> Color.Transparent
            },
            Ink.dangerText
        )

        ButtonRole.DestructiveConfirm -> {
            val bg = when {
                pressed -> lerp(error, Color.Black, 0.12f)
                hovered -> lerp(error, Color.White, 0.08f)
                else -> error
            }
            QButtonVisual(bg, readableTextOn(bg, onError))
        }

        ButtonRole.SelectionChip -> QButtonVisual(surfaceHigh, muted, outline)

        ButtonRole.Segmented -> QButtonVisual(
            when {
                active -> primary
                hovered -> Ink.ink.copy(alpha = 0.06f)
                else -> Color.Transparent
            },
            if (active) BrandOnColor else muted
        )

        ButtonRole.Icon,
        ButtonRole.Tool,
        ButtonRole.Stepper -> QButtonVisual(
            when {
                active -> primary.copy(alpha = 0.18f)
                pressed -> Ink.ink.copy(alpha = 0.10f)
                hovered -> surfaceHigh
                else -> Color.Transparent
            },
            when {
                active -> primary
                hovered -> ink
                else -> muted
            }
        )

        ButtonRole.MenuItem -> QButtonVisual(
            if (hovered) surfaceHover else Color.Transparent,
            ink
        )

        ButtonRole.WindowChrome -> QButtonVisual(
            if (hovered) Ink.ink.copy(alpha = 0.08f) else Color.Transparent,
            muted
        )
    }
}

/**
 * 统一按钮。所有角色共享 hover/pressed/focus/disabled；focus 用 2dp 主色描边，
 * 不改变布局尺寸（不做外扩 padding）。
 */
@Composable
fun QButton(
    text: String,
    role: ButtonRole,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    active: Boolean = false
) {
    val metrics = ButtonTokens.metrics(role)
    val shape = RoundedCornerShape(metrics.radius)
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    val pressed by interaction.collectIsPressedAsState()
    var focused by remember { mutableStateOf(false) }
    val visual = buttonVisual(role, hovered, pressed, enabled, active)
    val focusColor = MaterialTheme.colorScheme.primary.copy(alpha = ButtonTokens.focusRingAlpha)

    Box(
        modifier
            .height(metrics.height)
            .then(if (metrics.width != null) Modifier.width(metrics.width) else Modifier)
            .widthIn(min = metrics.minWidth)
            .focusRing(focused, focusColor, metrics.radius, ButtonTokens.focusRingWidth, ButtonTokens.focusRingOffset)
            .clip(shape)
            .background(visual.container)
            .then(
                if (visual.border != null) Modifier.border(1.dp, visual.border, shape) else Modifier
            )
            .onFocusChanged { focused = it.isFocused }
            .trackInteractiveFocus()
            .hoverable(interaction)
            .clickable(
                interactionSource = interaction,
                indication = null,
                enabled = enabled,
                role = Role.Button,
                onClick = onClick
            )
            .padding(horizontal = metrics.horizontalPadding),
        contentAlignment = Alignment.Center
    ) {
        Text(text, style = TypeTokens.button, color = visual.content)
    }
}

/** 图标按钮：行内 30dp / 页头 36dp，语义尺寸由调用方传。 */
@Composable
fun QIconButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    size: Dp = ButtonTokens.iconInline,
    enabled: Boolean = true,
    active: Boolean = false,
    content: @Composable () -> Unit
) {
    val shape = RoundedCornerShape(9.dp)
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    val pressed by interaction.collectIsPressedAsState()
    var focused by remember { mutableStateOf(false) }
    val focusColor = MaterialTheme.colorScheme.primary.copy(alpha = ButtonTokens.focusRingAlpha)
    val bg = when {
        !enabled -> Ink.surfaceHigh.copy(alpha = 0.5f)
        active -> MaterialTheme.colorScheme.primary.copy(alpha = 0.18f)
        pressed -> Ink.ink.copy(alpha = 0.10f)
        hovered -> Ink.surfaceHigh
        else -> Color.Transparent
    }

    Box(
        modifier
            .size(size)
            .focusRing(focused, focusColor, 9.dp, ButtonTokens.focusRingWidth, 1.dp)
            .clip(shape)
            .background(bg)
            .onFocusChanged { focused = it.isFocused }
            .trackInteractiveFocus()
            .hoverable(interaction)
            .clickable(
                interactionSource = interaction,
                indication = null,
                enabled = enabled,
                role = Role.Button,
                onClick = onClick
            ),
        contentAlignment = Alignment.Center
    ) { content() }
}

/**
 * R7 选择芯片：只表达“选中/未选中”，不再兼任保存、取消或危险确认。
 */
@Composable
fun QSelectionChip(
    text: String,
    selected: Boolean,
    accent: Color,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true
) {
    val metrics = ButtonTokens.metrics(ButtonRole.SelectionChip)
    val shape = RoundedCornerShape(metrics.radius)
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    val pressed by interaction.collectIsPressedAsState()
    var focused by remember { mutableStateOf(false) }
    val scheme = MaterialTheme.colorScheme
    val container = when {
        !enabled -> Ink.surfaceHigh.copy(alpha = 0.5f)
        selected && accent == scheme.primary -> scheme.primaryContainer
        selected -> selectionContainerColor(accent, isLightTheme)
        pressed -> Ink.outline
        hovered -> Ink.surfaceHover
        else -> Ink.surfaceHigh
    }
    val content = when {
        !enabled -> Ink.faint
        selected -> selectionContentColor(accent, scheme.primary, scheme.onPrimaryContainer, isLightTheme)
        else -> Ink.muted
    }
    val border = if (selected) accent.copy(alpha = 0.45f) else Ink.outline

    Box(
        modifier
            .height(metrics.height)
            .focusRing(
                focused,
                scheme.primary.copy(alpha = ButtonTokens.focusRingAlpha),
                metrics.radius,
                ButtonTokens.focusRingWidth,
                ButtonTokens.focusRingOffset
            )
            .clip(shape)
            .background(container)
            .border(1.dp, border, shape)
            .onFocusChanged { focused = it.isFocused }
            .trackInteractiveFocus()
            .hoverable(interaction)
            .clickable(
                interactionSource = interaction,
                indication = null,
                enabled = enabled,
                role = Role.Checkbox,
                onClick = onClick
            )
            .padding(horizontal = metrics.horizontalPadding),
        contentAlignment = Alignment.Center
    ) {
        Text(text, style = TypeTokens.buttonSmall, color = content)
    }
}

/** R10 菜单项基础样式；键盘导航/焦点归还由后续 focus 代理在同一 API 上补。 */
@Composable
fun QMenuItem(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    danger: Boolean = false,
    focusRequester: FocusRequester? = null
) {
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    var focused by remember { mutableStateOf(false) }
    val content = when {
        !enabled -> Ink.faint
        danger -> Ink.dangerText
        else -> Ink.ink
    }
    Row(
        modifier
            .fillMaxWidth()
            .height(ButtonTokens.metrics(ButtonRole.MenuItem).height)
            .focusRing(
                focused,
                MaterialTheme.colorScheme.primary.copy(alpha = ButtonTokens.focusRingAlpha),
                6.dp,
                1.dp,
                1.dp
            )
            .then(if (focusRequester != null) Modifier.focusRequester(focusRequester) else Modifier)
            .background(if (hovered && enabled) Ink.surfaceHover else Color.Transparent)
            .onFocusChanged { focused = it.isFocused }
            .trackInteractiveFocus()
            .hoverable(interaction)
            .clickable(
                interactionSource = interaction,
                indication = null,
                enabled = enabled,
                role = Role.Button,
                onClick = onClick
            )
            .padding(horizontal = 12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(text, style = AppType.meta, color = content)
    }
}

/** R8 分段视图：容器 surface+outline，激活段主色填充并使用对比度感知前景。 */
@Composable
fun <T> QSegmented(
    options: List<T>,
    selected: T,
    label: (T) -> String,
    onSelect: (T) -> Unit,
    modifier: Modifier = Modifier
) {
    Row(
        modifier.height(34.dp).clip(RoundedCornerShape(10.dp))
            .background(Ink.surface)
            .border(1.dp, Ink.outline, RoundedCornerShape(10.dp))
            .padding(3.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        options.forEach { option ->
            QSegment(
                text = label(option),
                active = option == selected,
                onClick = { onSelect(option) }
            )
        }
    }
}

@Composable
private fun QSegment(text: String, active: Boolean, onClick: () -> Unit) {
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    var focused by remember { mutableStateOf(false) }
    val primary = MaterialTheme.colorScheme.primary
    Box(
        Modifier.height(28.dp)
            .focusRing(focused, primary.copy(alpha = ButtonTokens.focusRingAlpha), 8.dp, 1.dp, 1.dp)
            .clip(RoundedCornerShape(8.dp))
            .background(
                when {
                    active -> primary
                    hovered -> Ink.ink.copy(alpha = 0.06f)
                    else -> Color.Transparent
                }
            )
            .onFocusChanged { focused = it.isFocused }
            .trackInteractiveFocus()
            .hoverable(interaction)
            .clickable(interactionSource = interaction, indication = null, onClick = onClick)
            .padding(horizontal = 12.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text,
            style = AppType.label.copy(fontSize = 12.sp),
            color = if (active) BrandOnColor else Ink.muted
        )
    }
}

/** R14 链接：主色文字，hover/focus 时显示下划线。 */
@Composable
fun QTextLink(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    color: Color? = null
) {
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    var focused by remember { mutableStateOf(false) }
    Text(
        text,
        style = AppType.meta,
        color = if (enabled) color ?: MaterialTheme.colorScheme.primary else Ink.faint,
        textDecoration = if (hovered || focused) TextDecoration.Underline else TextDecoration.None,
        modifier = modifier
            .clip(RoundedCornerShape(4.dp))
            .onFocusChanged { focused = it.isFocused }
            .trackInteractiveFocus()
            .hoverable(interaction)
            .clickable(
                interactionSource = interaction,
                indication = null,
                enabled = enabled,
                onClick = onClick
            )
            .padding(horizontal = 2.dp, vertical = 2.dp)
    )
}

/** R11 弹窗动作行：右对齐，调用方按“取消在左、确认在右”排列。 */
@Composable
fun QDialogActions(content: @Composable RowScope.() -> Unit) {
    Row(
        Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.End,
        verticalAlignment = Alignment.CenterVertically,
        content = content
    )
}
