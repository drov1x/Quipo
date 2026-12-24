package app.quipo.desktop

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
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.unit.dp

/**
 * 底部 dock：和 Android 横屏一致的悬浮胶囊。
 * 只放模块入口（日程/四象限/番茄钟/课表/备忘），清单和筛选属于日程页的左栏。
 */
@Composable
fun BottomDock(
    current: Page,
    onSelect: (Page) -> Unit,
    busy: Boolean = false,
    modifier: Modifier = Modifier
) {
    val primary = MaterialTheme.colorScheme.primary
    val shape = RoundedCornerShape(24.dp)
    Row(
        modifier
            .inkShadow(
                darkElevation = 18.dp,
                shape = shape,
                brand = primary,
                // K42：Dock 是真正浮起的层，浅色只保留极轻的中性阴影（不再用硬编码 0.24/0.36）。
                lightElevation = 4.dp,
                ambientAlpha = 0.30f,
                spotAlpha = 0.45f,
                lightAmbientAlpha = ShadowTokens.lightAmbientDefault,
                lightSpotAlpha = ShadowTokens.lightSpotDefault
            )
            .clip(shape)
            .background(Ink.surface.copy(alpha = 0.97f))
            .border(1.dp, Ink.outline, shape)
            .padding(horizontal = 6.dp, vertical = 6.dp),
        horizontalArrangement = Arrangement.spacedBy(2.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        DockTab.entries.forEach { tab ->
            DockItem(
                icon = tab.icon,
                label = tab.label,
                selected = current == tab.page,
                busy = busy && tab.page == Page.AI,
                onClick = { onSelect(tab.page) }
            )
        }
    }
}

enum class DockTab(val page: Page, val label: String, val icon: GlyphIcon) {
    AGENDA(Page.AGENDA, "日程", GlyphIcon.AGENDA),
    VIEW(Page.VIEW, "视图", GlyphIcon.VIEW),
    QUADRANT(Page.QUADRANT, "四象限", GlyphIcon.QUADRANT),
    POMODORO(Page.POMODORO, "番茄钟", GlyphIcon.TIMER),
    TIMETABLE(Page.TIMETABLE, "课表", GlyphIcon.TIMETABLE),
    MEMO(Page.MEMO, "备忘", GlyphIcon.MEMO),
    AI(Page.AI, "AI", GlyphIcon.AI)
}

/**
 * dock 右侧的「新建」按钮：和 dock 同高、同曲率半径的圆角矩形（对齐 Android 端），
 * 主色渐变 + 光晕。
 */
@Composable
fun NewFab(onClick: () -> Unit, base: Color, enabled: Boolean = true) {
    val primary = MaterialTheme.colorScheme.primary
    val gradient = Palette.gradientStops(colorIndex(base))
    val source = remember { MutableInteractionSource() }
    val clickSource = remember { MutableInteractionSource() }
    val hovered by source.collectIsHoveredAsState()
    if (!enabled) {
        Box(
            Modifier.size(width = 62.dp, height = 62.dp)
                .clip(RoundedCornerShape(24.dp))
                .background(Ink.surfaceHigh),
            contentAlignment = Alignment.Center
        ) {
            Glyph(GlyphIcon.PLUS, Ink.faint, size = 22.dp, strokeWidth = 2.dp)
        }
        return
    }
    Box(
        Modifier.size(width = 62.dp, height = 62.dp)
            .inkShadow(
                darkElevation = 14.dp,
                shape = RoundedCornerShape(24.dp),
                brand = primary,
                // K42：新建 FAB 保留一点浮起感，浅色只用极轻中性阴影（品牌渐变/白字不变）。
                lightElevation = 4.dp,
                ambientAlpha = 0.45f,
                spotAlpha = 0.60f,
                lightAmbientAlpha = ShadowTokens.lightAmbientDefault,
                lightSpotAlpha = ShadowTokens.lightSpotDefault
            )
            .clip(RoundedCornerShape(24.dp))
            .background(
                Brush.linearGradient(
                    if (hovered) gradient.map { it.copy(alpha = 0.90f) } else gradient
                )
            )
            .hoverable(source)
            .clickable(interactionSource = clickSource, indication = null, onClick = onClick),
        contentAlignment = Alignment.Center
    ) {
        Glyph(GlyphIcon.PLUS, BrandOnColor, size = 22.dp, strokeWidth = 2.dp)
    }
}

@Composable
private fun DockItem(
    icon: GlyphIcon,
    label: String,
    selected: Boolean,
    busy: Boolean,
    onClick: () -> Unit
) {
    val primary = MaterialTheme.colorScheme.primary
    val selectedContainer = MaterialTheme.colorScheme.primaryContainer
    val onSelectedContainer = MaterialTheme.colorScheme.onPrimaryContainer
    val source = remember { MutableInteractionSource() }
    val clickSource = remember { MutableInteractionSource() }
    val hovered by source.collectIsHoveredAsState()
    val tint = when {
        selected -> onSelectedContainer
        hovered -> Ink.ink
        else -> Ink.muted
    }
    val bg = when {
        selected -> selectedContainer
        hovered -> Ink.ink.copy(alpha = 0.06f)
        else -> Color.Transparent
    }
    Box {
        Column(
            Modifier
                .width(62.dp)
                .height(50.dp)
                .clip(RoundedCornerShape(15.dp))
                .background(bg)
                .hoverable(source)
                .clickable(interactionSource = clickSource, indication = null, onClick = onClick),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center
        ) {
            Glyph(icon, tint, size = 19.dp)
            Spacer(Modifier.height(3.dp))
            Text(label, style = AppType.label, color = tint)
        }
        // 生成中/等确认的小圆点
        if (busy) {
            Box(
                Modifier.align(Alignment.TopEnd).padding(top = 7.dp, end = 15.dp)
                    .size(6.dp).clip(CircleShape)
                    .background(MaterialTheme.colorScheme.primary)
            )
        }
    }
}
