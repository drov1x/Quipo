package app.quipo.ui.components

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.List
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.DateRange
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import app.quipo.ui.theme.BrandGradient
import app.quipo.ui.theme.ComponentGeometry
import app.quipo.ui.theme.SelectedTokens
import app.quipo.ui.theme.Space
import app.quipo.ui.theme.compositeOver

/**
 * 悬浮 dock：底部导航不再贴边，而是浮在内容上方。
 *
 * 尺寸按「比常规底栏再小一号」调过：图标 17dp、指示块 38×24、整条高约 56dp，
 * 让出纵向空间给列表，同时不与右侧的 + 按钮抢注意力。
 */
@Composable
fun FloatingDock(
    tabs: List<DockTab>,
    currentKey: String,
    onSelect: (String) -> Unit,
    modifier: Modifier = Modifier
) {
    // 深色下黑色阴影完全看不见，改成"用主色发光"：彩色阴影 = 光晕
    val dark = MaterialTheme.colorScheme.background.luminance() < 0.5f
    val glow = MaterialTheme.colorScheme.primary
    val shape = RoundedCornerShape(ComponentGeometry.dock)

    Surface(
        modifier = modifier.shadow(
            elevation = if (dark) 16.dp else 6.dp,
            shape = shape,
            clip = false,
            ambientColor = if (dark) glow.copy(alpha = 0.30f) else Color.Black,
            spotColor = if (dark) glow.copy(alpha = 0.55f) else Color.Black
        ),
        shape = shape,
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(
            width = 1.dp,
            color = if (dark) glow.copy(alpha = 0.14f) else MaterialTheme.colorScheme.outlineVariant
        ),
        // 阴影交给上面的 Modifier.shadow，避免和 Surface 自带阴影叠成两层
        shadowElevation = 0.dp
    ) {
        Row(
            // 不写 fillMaxWidth：dock 必须按内容收窄，否则会把右侧的 + 挤出屏幕
            modifier = Modifier.padding(3.dp),
            horizontalArrangement = Arrangement.spacedBy(2.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            tabs.forEach { tab ->
                DockItem(
                    tab = tab,
                    selected = tab.key == currentKey,
                    onClick = { onSelect(tab.key) },
                    modifier = Modifier.width(54.dp)
                )
            }
        }
    }
}

data class DockTab(
    val key: String,
    val label: String,
    val icon: DockIcon
)

enum class DockIcon { AGENDA, MONTH, QUADRANT, TIMER, TIMETABLE, MEMO, AI }

@Composable
private fun DockItem(
    tab: DockTab,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val scheme = MaterialTheme.colorScheme
    val dark = scheme.background.luminance() < 0.5f
    val primary = scheme.primary
    // 背景 token 不变（浅色 primaryContainer；深色 primary 34% 压 surface），
    // 前景必须按实际背景取可读色：浅色直接消费 onPrimaryContainer，深色用 ≥4.5 的派生 token。
    val selectedBackground = if (dark) {
        compositeOver(primary.copy(alpha = 0.34f), scheme.surface)
    } else {
        scheme.primaryContainer
    }
    val contentColor = when {
        !selected -> scheme.onSurfaceVariant
        dark -> SelectedTokens.content(primary, selectedBackground)
        else -> scheme.onPrimaryContainer
    }

    val indicatorShape = RoundedCornerShape(11.dp)

    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        modifier = modifier
            .clip(RoundedCornerShape(16.dp))
            // 语义上是一个 Tab：读屏可读出「选中/未选中」，uiautomator 也能看到 selected 与 content-desc
            .selectable(
                selected = selected,
                role = Role.Tab,
                onClick = onClick
            )
            .semantics {
                contentDescription = tab.label
                stateDescription = if (selected) "已选中" else "未选中"
            }
            .padding(vertical = 4.dp)
    ) {
        Box(
            modifier = Modifier
                .width(38.dp)
                .height(23.dp)
                // 光斑用 drawBehind 画：不占布局，不会把这一项撑大
                .drawBehind {
                    if (selected && dark) {
                        val radius = 30.dp.toPx()
                        drawCircle(
                            brush = Brush.radialGradient(
                                colors = listOf(
                                    primary.copy(alpha = 0.50f),
                                    primary.copy(alpha = 0.16f),
                                    Color.Transparent
                                ),
                                center = center,
                                radius = radius
                            ),
                            radius = radius,
                            center = center
                        )
                    }
                }
                .clip(indicatorShape)
                .background(
                    when {
                        !selected -> Color.Transparent
                        else -> selectedBackground
                    }
                ),
            contentAlignment = Alignment.Center
        ) {
            DockGlyph(icon = tab.icon, tint = contentColor)
        }
        Spacer(Modifier.height(1.dp))
        Text(
            text = tab.label,
            style = MaterialTheme.typography.labelSmall,
            color = contentColor
        )
    }
}

/** 底部栏右侧的新建按钮：和 dock 同高、同圆角语言，替代悬浮 FAB。 */
@Composable
fun AddTaskButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    /** 番茄钟页里这个按钮没意义（计时中不该新建日程），置灰禁用。 */
    enabled: Boolean = true,
    contentDescription: String = "新建日程"
) {
    // 和 dock 一样：深色下用主色发光，浅色下用常规阴影
    val dark = MaterialTheme.colorScheme.background.luminance() < 0.5f
    val primary = MaterialTheme.colorScheme.primary
    val shape = RoundedCornerShape(ComponentGeometry.dock)

    Surface(
        onClick = onClick,
        enabled = enabled,
        // dock 已有 1dp 描边，边界清楚后 + 不需要缩小了
        modifier = modifier
            .size(52.dp)
            .then(
                if (enabled) {
                    Modifier.shadow(
                        elevation = if (dark) 14.dp else 8.dp,
                        shape = shape,
                        clip = false,
                        ambientColor = if (dark) primary.copy(alpha = 0.26f) else Color.Black,
                        spotColor = if (dark) primary.copy(alpha = 0.40f) else Color.Black
                    )
                } else {
                    Modifier
                }
            ),
        // 曲率必须和左侧 dock 一致（ComponentGeometry.dock = 22dp），否则两个相邻的圆角块会"各圆各的"
        shape = shape,
        // 禁用时用中性容器色 + 低对比图标，和"不可用"语义一致
        color = if (enabled) primary else MaterialTheme.colorScheme.surfaceContainerHigh,
        border = when {
            !enabled -> BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
            dark -> BorderStroke(1.dp, primary.copy(alpha = 0.16f))
            else -> null
        },
        // 阴影交给 Modifier.shadow，避免叠两层
        shadowElevation = 0.dp
    ) {
        Box(
            modifier = if (enabled) Modifier.background(BrandGradient) else Modifier,
            contentAlignment = Alignment.Center
        ) {
            Icon(
                imageVector = Icons.Default.Add,
                contentDescription = contentDescription,
                tint = if (enabled) Color.White
                else MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.45f),
                modifier = Modifier.size(22.dp)
            )
        }
    }
}

@Composable
private fun DockGlyph(icon: DockIcon, tint: Color) {
    when (icon) {
        DockIcon.AGENDA -> Icon(
            imageVector = Icons.AutoMirrored.Filled.List,
            contentDescription = null,
            tint = tint,
            modifier = Modifier.size(17.dp)
        )

        DockIcon.MONTH -> Icon(
            imageVector = Icons.Default.DateRange,
            contentDescription = null,
            tint = tint,
            modifier = Modifier.size(17.dp)
        )

        DockIcon.QUADRANT -> Canvas(Modifier.size(17.dp)) {
            val gap = 1.8.dp.toPx()
            val cell = (size.width - gap) / 2f
            val radius = CornerRadius(2.dp.toPx())
            drawRoundRect(tint, Offset(0f, 0f), Size(cell, cell), radius)
            drawRoundRect(tint, Offset(cell + gap, 0f), Size(cell, cell), radius)
            drawRoundRect(tint, Offset(0f, cell + gap), Size(cell, cell), radius)
            drawRoundRect(tint, Offset(cell + gap, cell + gap), Size(cell, cell), radius)
        }

        DockIcon.TIMER -> Canvas(Modifier.size(17.dp)) {
            val stroke = 1.6.dp.toPx()
            val radius = size.minDimension / 2f - stroke / 2f
            drawCircle(
                color = tint,
                radius = radius,
                style = Stroke(width = stroke)
            )
            drawLine(
                color = tint,
                start = center,
                end = Offset(center.x, center.y - radius * 0.55f),
                strokeWidth = stroke,
                cap = StrokeCap.Round
            )
        }

        // 备忘：一张折角便签
        DockIcon.MEMO -> Canvas(Modifier.size(17.dp)) {
            val stroke = 1.5.dp.toPx()
            val w = size.width
            val h = size.height
            val fold = w * 0.32f
            val path = androidx.compose.ui.graphics.Path().apply {
                moveTo(0f, 0f)
                lineTo(w - fold, 0f)
                lineTo(w, fold)
                lineTo(w, h)
                lineTo(0f, h)
                close()
            }
            drawPath(path, tint, style = Stroke(width = stroke))
            drawLine(tint, Offset(w - fold, 0f), Offset(w - fold, fold), stroke)
            drawLine(tint, Offset(w - fold, fold), Offset(w, fold), stroke)
        }

        // 课表：一个"网格"图标，和四象限的点阵区分开
        DockIcon.TIMETABLE -> Canvas(Modifier.size(17.dp)) {
            val stroke = 1.5.dp.toPx()
            val w = size.width
            val h = size.height
            drawRoundRect(
                color = tint,
                topLeft = Offset(0f, 0f),
                size = Size(w, h),
                cornerRadius = CornerRadius(3.dp.toPx()),
                style = Stroke(width = stroke)
            )
            drawLine(tint, Offset(0f, h / 2f), Offset(w, h / 2f), stroke)
            drawLine(tint, Offset(w / 3f, 0f), Offset(w / 3f, h), stroke)
            drawLine(tint, Offset(w * 2f / 3f, 0f), Offset(w * 2f / 3f, h), stroke)
        }

        // AI：对话气泡 + 中间一颗小星
        DockIcon.AI -> Canvas(Modifier.size(17.dp)) {
            val stroke = 1.5.dp.toPx()
            val w = size.width
            val h = size.height
            val radius = androidx.compose.ui.geometry.CornerRadius(4.dp.toPx())
            // 气泡主体（上方留出小尾巴）
            drawRoundRect(
                color = tint,
                topLeft = Offset(0f, 0f),
                size = Size(w, h * 0.78f),
                cornerRadius = radius,
                style = Stroke(width = stroke)
            )
            // 左下角的小尾巴
            val tail = androidx.compose.ui.graphics.Path().apply {
                moveTo(w * 0.22f, h * 0.78f)
                lineTo(w * 0.22f, h)
                lineTo(w * 0.46f, h * 0.78f)
                close()
            }
            drawPath(tail, tint, style = Stroke(width = stroke))
            // 中间的星
            val cx = w / 2f
            val cy = h * 0.39f
            val r = w * 0.20f
            val star = androidx.compose.ui.graphics.Path().apply {
                moveTo(cx, cy - r)
                quadraticTo(cx + r * 0.3f, cy - r * 0.3f, cx + r, cy)
                quadraticTo(cx + r * 0.3f, cy + r * 0.3f, cx, cy + r)
                quadraticTo(cx - r * 0.3f, cy + r * 0.3f, cx - r, cy)
                quadraticTo(cx - r * 0.3f, cy - r * 0.3f, cx, cy - r)
                close()
            }
            drawPath(star, tint)
        }
    }
}
