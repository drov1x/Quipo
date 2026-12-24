package app.quipo.desktop

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/** 危险填充的唯一基色；colorScheme.error 与 Ink.danger 都从它派生，避免 token 循环。 */
val DangerRed = Color(0xFFE5484D)

/** 实心色块上的深色前景（对 #E5484D 约 5.0:1）。 */
val OnDangerDark = Color(0xFF1A0607)

/** 品牌主色实底/渐变上的前景。用户 K31 明确：浅色模式也用白字，不随对比度算法变黑。 */
val BrandOnColor = Color.White

fun overdueColor(light: Boolean): Color =
    if (light) Color(0xFFC62A31) else Color(0xFFFF8A8F)

fun dangerTextColor(light: Boolean): Color =
    if (light) Color(0xFFB4232A) else Color(0xFFFF8A8F)

fun aggregateColor(light: Boolean): Color =
    if (light) Color(0xFF5F6570) else Color(0xFFA6AAB3)

/**
 * 四象限语义的四角色。
 *
 * [accent] 只用于图形/描边/徽标底；[text] 可作浅色和深色主题的小字；
 * [container] 是低强度容器底；[onAccent] 只放在 [accent] 实底上。
 */
data class QuadrantRole(
    val accent: Color,
    val text: Color,
    val container: Color,
    val onAccent: Color
)

object QuadrantTokens {
    fun q1(light: Boolean): QuadrantRole = if (light) {
        QuadrantRole(Color(0xFFE5484D), Color(0xFFB4232A), Color(0xFFFBE9EA), Color(0xFF2B0A0C))
    } else {
        QuadrantRole(Color(0xFFE5484D), Color(0xFFFF8A8F), Color(0xFF3A1D1F), Color(0xFF1A0607))
    }

    /** Q2 重要不紧急 = 黄色/琥珀（用户 2026-12-22 09:08 口径）。 */
    fun q2(light: Boolean): QuadrantRole = if (light) {
        QuadrantRole(Color(0xFFFFC53D), Color(0xFF7A5200), Color(0xFFFFF4D6), Color(0xFF2F2A16))
    } else {
        QuadrantRole(Color(0xFFFFC53D), Color(0xFFFFD98A), Color(0xFF3B2D12), Color(0xFF2F2A16))
    }

    /** Q3 紧急不重要 = 蓝色（用户 2026-12-22 09:08 口径）。 */
    fun q3(light: Boolean): QuadrantRole = if (light) {
        QuadrantRole(Color(0xFF0090FF), Color(0xFF0060B8), Color(0xFFE5F2FF), Color(0xFF00182B))
    } else {
        QuadrantRole(Color(0xFF0090FF), Color(0xFF8CC8FF), Color(0xFF12283D), Color(0xFF00111F))
    }

    /**
     * Q4 = 不重要不紧急 = 中性灰。
     * 浅色 accent #6F7683（白底 4.57:1，达非文字 3:1 边界）；深色 accent #8B8D98（面板 5.05:1）。
     * text 在浅/深各自 ≥7:1；容器文字 ≥6.9:1；onAccent 对 accent ≥4.5:1。
     */
    fun q4(light: Boolean): QuadrantRole = if (light) {
        QuadrantRole(Color(0xFF6F7683), Color(0xFF4B505A), Color(0xFFECEEF1), Color(0xFFFFFFFF))
    } else {
        QuadrantRole(Color(0xFF8B8D98), Color(0xFFB8BBC4), Color(0xFF2A2C31), Color(0xFF151517))
    }

    fun byIndex(index: Int, light: Boolean): QuadrantRole = when (index) {
        0 -> q1(light)
        1 -> q2(light)
        2 -> q3(light)
        else -> q4(light)
    }
}

/** 四象限名称的唯一来源，避免“都不紧急 / 不重要不紧急”漂移。 */
object QuadrantNames {
    val q1 = "重要且紧急"
    val q2 = "重要不紧急"
    val q3 = "紧急不重要"
    val q4 = "不重要不紧急"
    val all = listOf(q1, q2, q3, q4)
}

/**
 * 卡片/控件外形令牌；本轮只接入共享组件，不强行重排各模块布局。
 * 日程任务卡的紧凑比例在 `ScheduleCards.compactMetrics`（Windows 自有密度），不要在这里再放一套。
 */
object CardTokens {
    val chipRadius = 4.dp
    val timeBlockRadius = 6.dp
    val dialogRadius = 20.dp
    val dockRadius = 24.dp
    val statRadius = 20.dp
    const val statBorderAlpha = 0.55f
    /** 浅色统计卡：浅中性填充 + 更清晰但仍是中性的边界（不再叠模糊阴影）。 */
    const val statBorderAlphaLight = 0.9f
    val statPadding = 12.dp
}

/** 输入控件令牌：表单字段、下拉、日期时间弹层的统一尺寸/圆角/边框。 */
object InputTokens {
    val corner = 16.dp
    val fieldHeight = 44.dp
    val border = 1.dp
    /** 长清单下拉限高，可滚动。 */
    val menuMaxHeight = 320.dp
    /** 日期/时间/下拉图标的命中区。 */
    val iconTarget = 44.dp
    /** 备注最少 4 行（约 4×21sp 行高 + 内边距），长文本在框内滚动。 */
    val notesHeight = 108.dp
}

/** 文字层级令牌：10sp 只留给装饰，正文最小 11sp。 */
object TypeTokens {
    const val minReadableSp = 11
    val statTitle: TextStyle = AppType.meta.copy(fontWeight = FontWeight.SemiBold)
    val statValue = AppType.section.copy(fontWeight = FontWeight.SemiBold)
    val caption: TextStyle = AppType.label
    val button = AppType.meta.copy(fontWeight = FontWeight.Medium)
    val buttonSmall = AppType.micro.copy(fontSize = 11.sp, fontWeight = FontWeight.Medium)
}

/**
 * K42 阴影策略令牌：
 * - 浅色只用中性黑、极低 alpha，且消费点可传自己的值（0 = 完全透明）；
 * - 浅色上限 0.06/0.12：超出的调用值被钳制，不让单个消费点重新把界面弄脏；
 * - 深色品牌光的 elevation/ambientAlpha/spotAlpha 语义完全不变（见 [inkShadowSpec]）。
 */
object ShadowTokens {
    const val lightAmbientMax = 0.06f
    const val lightSpotMax = 0.12f
    const val lightAmbientDefault = 0.04f
    const val lightSpotDefault = 0.08f
}

/**
 * K43 浅色卡片“色纸”视效令牌（只影响浅色；深色分支不绘制任何新层）。
 *
 * 在 K42 的冷灰页面底 + 纯白/浅灰卡面 + 清晰中性边框之上，只给浅色任务/课程卡
 * 叠一层同色相的斜向洗色：左上最浓（[washStartAlpha]），向右下线性退到 0。
 * 明确不使用顶部色条/色边；统计卡和右栏大面板保持中性，不参与染色。
 * 没有新增阴影、第二色相、位图或动画；洗色起点上限 [washStartMax]=0.10，
 * 对 19 个 Palette 色与浅色逾期色叠在纯白与 `#F6F7F9` 统计灰面上，
 * 正文与次要文字仍 ≥4.5:1。
 *
 * 注意 Compose `Color` 以 8-bit 通道打包（`(c*255+0.5).toInt()`）：若把 `0.10f` 直接交给
 * `copy(alpha=...)`，读回的 alpha 是 `26/255≈0.10196`，会超过 [washStartMax]。因此所有 alpha
 * token 直接用 `n/255` 的 8-bit 值书写，量产后的值与名义值一致且不超过上限：
 * 洗色起点 `25/255≈0.098039`、中段 `11/255≈0.043137`（终点 0）。
 */
object CardColorTokens {
    /** 8-bit 有效值 25/255≈0.098039；严格 ≤ [washStartMax]=0.10。 */
    const val washStartAlpha = 25f / 255f
    /** 8-bit 有效值 11/255≈0.043137；低于起点，仍保留中段微色。 */
    const val washMidAlpha = 11f / 255f
    const val washMidStop = 0.45f
    const val washStartMax = 0.10f
}

/** 色洗的渐变 stops（位置 0..1）；从 accent 原色相出发，终点 alpha=0。 */
data class CardColorSpec(
    val washStops: List<Pair<Float, Color>>
)

/**
 * 纯数据入口：浅色返回统一色洗规格，深色返回 null（调用方无需分支即可保证深色零改动）。
 * 色相只来自传入的 accent（任务=清单色/逾期状态色、课程=课程色），
 * 每张卡只混一种色相，不再额外叠第二种装饰色或顶部色条。
 */
fun cardColorSpec(light: Boolean, accent: Color): CardColorSpec? {
    if (!light) return null
    val start = CardColorTokens.washStartAlpha.coerceIn(0f, CardColorTokens.washStartMax)
    return CardColorSpec(
        washStops = listOf(
            0f to accent.copy(alpha = start),
            CardColorTokens.washMidStop to accent.copy(alpha = CardColorTokens.washMidAlpha),
            1f to accent.copy(alpha = 0f)
        )
    )
}

/** TaskRow 的色洗只叠在浅色默认白面上；选中/悬停面保持原 primaryContainer / surfaceHover 视觉。 */
fun cardColorWashApplies(light: Boolean, selected: Boolean, hovered: Boolean): Boolean =
    light && !selected && !hovered

/**
 * 任务卡色洗的单一 accent：逾期时跟逾期边框同一色相（非逾期卡仍取清单纸色）；
 * 不在同一张卡上叠“清单色洗色 + 红色逾期边”的两种色相。
 */
fun taskCardColorAccent(overdueDays: Int, listColor: Color, overdueColor: Color): Color =
    if (overdueDays > 0) overdueColor else listColor

/**
 * 在已 `.clip(shape)`、已画底色的卡片上叠一层 K43 浅色“色纸”视效。
 * 必须放在 `.background(...)` 之后、`.border(...)` 之前；深色直接原样返回，不产生任何绘制。
 * 只做背景绘制，不改尺寸、布局、圆角、文字或交互。
 */
@Composable
fun Modifier.cardColorWash(accent: Color): Modifier {
    if (!isLightTheme) return this
    val spec = cardColorSpec(light = true, accent = accent) ?: return this
    return drawWithCache {
        val wash = Brush.linearGradient(
            *spec.washStops.toTypedArray(),
            start = Offset.Zero,
            end = Offset(size.width, size.height)
        )
        onDrawBehind {
            drawRect(brush = wash, size = size)
        }
    }
}

/** 阴影参数抽成纯数据，便于单测浅/深分支；浅色一律中性黑阴影，深色保留品牌光。 */
data class InkShadowSpec(
    val elevation: Dp,
    val ambient: Color,
    val spot: Color
)

/**
 * 浅/深阴影规格。
 *
 * 浅色分支（K42，覆盖 K38 的 0.24/0.36 硬编码）：
 * - elevation 用调用方的 [lightElevation]；
 * - ambient/spot 固定中性黑（rgb=0），alpha 用 [lightAmbientAlpha]/[lightSpotAlpha]
 *   （缺省 0.04/0.08），并分别钳制在 [ShadowTokens.lightAmbientMax] /
 *   [ShadowTokens.lightSpotMax] 内；0 或负数 → 完全透明，可当“无阴影”用。
 * 深色分支：与 K38 前完全一致，[darkElevation]、[ambientAlpha]、[spotAlpha] 与 [brand] 原语义不变；
 * 浅色专用参数在深色分支不参与任何计算。
 */
fun inkShadowSpec(
    light: Boolean,
    darkElevation: Dp,
    brand: Color,
    lightElevation: Dp = 6.dp,
    ambientAlpha: Float = 0.30f,
    spotAlpha: Float = 0.45f,
    lightAmbientAlpha: Float = ShadowTokens.lightAmbientDefault,
    lightSpotAlpha: Float = ShadowTokens.lightSpotDefault
): InkShadowSpec = if (light) {
    InkShadowSpec(
        elevation = lightElevation,
        // 浅色：只用中性黑；尊重消费点传入的低 alpha，并钳制在上限内（0 = 透明）。
        ambient = Color.Black.copy(
            alpha = lightAmbientAlpha.coerceIn(0f, ShadowTokens.lightAmbientMax)
        ),
        spot = Color.Black.copy(
            alpha = lightSpotAlpha.coerceIn(0f, ShadowTokens.lightSpotMax)
        )
    )
} else {
    InkShadowSpec(
        elevation = darkElevation,
        ambient = brand.copy(alpha = ambientAlpha),
        spot = brand.copy(alpha = spotAlpha)
    )
}

@Composable
fun Modifier.inkShadow(
    darkElevation: Dp,
    shape: Shape,
    brand: Color,
    lightElevation: Dp = 6.dp,
    ambientAlpha: Float = 0.30f,
    spotAlpha: Float = 0.45f,
    lightAmbientAlpha: Float = ShadowTokens.lightAmbientDefault,
    lightSpotAlpha: Float = ShadowTokens.lightSpotDefault
): Modifier {
    val spec = inkShadowSpec(
        isLightTheme, darkElevation, brand, lightElevation, ambientAlpha, spotAlpha,
        lightAmbientAlpha, lightSpotAlpha
    )
    return shadow(
        elevation = spec.elevation,
        shape = shape,
        clip = false,
        ambientColor = spec.ambient,
        spotColor = spec.spot
    )
}

/**
 * 选中容器/前景的对比规则：
 * - 主色选中优先使用主题的 `primaryContainer` / `onPrimaryContainer`；
 * - 其它语义色浅色用 14% 容器 + 压暗前景，深色用 26% 容器 + 提亮前景。
 */
fun selectionContainerColor(accent: Color, light: Boolean): Color =
    accent.copy(alpha = if (light) 0.14f else 0.26f)

fun selectionContentColor(
    accent: Color,
    primary: Color,
    onPrimaryContainer: Color,
    light: Boolean
): Color = when {
    accent == primary -> onPrimaryContainer
    light -> lerp(accent, Color.Black, 0.45f)
    else -> lerp(accent, Color.White, 0.35f)
}

/** WCAG 相对亮度/对比度，供选择态与 Q4 角色单测使用。 */
fun relativeLuminance(color: Color): Double {
    fun channel(c: Float): Double {
        val v = c.toDouble()
        return if (v <= 0.04045) v / 12.92 else Math.pow((v + 0.055) / 1.055, 2.4)
    }
    return 0.2126 * channel(color.red) + 0.7152 * channel(color.green) + 0.0722 * channel(color.blue)
}

fun contrastRatio(a: Color, b: Color): Double {
    val la = relativeLuminance(a)
    val lb = relativeLuminance(b)
    val hi = maxOf(la, lb)
    val lo = minOf(la, lb)
    return (hi + 0.05) / (lo + 0.05)
}

/**
 * 在一个实心背景上选可读前景：优先保留 [preferred]（如 Material 的 onPrimary），
 * 不达 [minimum] 时在白色和深色之间取对比度更高者。
 */
fun readableTextOn(
    background: Color,
    preferred: Color? = null,
    minimum: Double = 4.5
): Color {
    val candidates = buildList {
        if (preferred != null) add(preferred)
        add(Color.White)
        add(OnDangerDark)
    }.distinct()
    return candidates.firstOrNull { contrastRatio(it, background) >= minimum }
        ?: candidates.maxBy { contrastRatio(it, background) }
}

/** 把半透明前景叠到不透明底上，用于对比度测试。 */
fun compositeOver(foreground: Color, background: Color): Color {
    val a = foreground.alpha
    return Color(
        red = foreground.red * a + background.red * (1f - a),
        green = foreground.green * a + background.green * (1f - a),
        blue = foreground.blue * a + background.blue * (1f - a),
        alpha = 1f
    )
}

/**
 * 2dp 外环、offset 2dp 的焦点环。用 drawBehind 画在布局边界之外，不改变尺寸。
 * 放在 clip 之前，避免被按钮自己的圆角裁剪。
 */
fun Modifier.focusRing(
    visible: Boolean,
    color: Color,
    radius: Dp,
    width: Dp = 2.dp,
    offset: Dp = 2.dp
): Modifier {
    if (!visible) return this
    return drawBehind {
        val o = offset.toPx()
        drawRoundRect(
            color = color,
            topLeft = Offset(-o, -o),
            size = Size(size.width + o * 2f, size.height + o * 2f),
            cornerRadius = CornerRadius(radius.toPx() + o),
            style = androidx.compose.ui.graphics.drawscope.Stroke(width = width.toPx())
        )
    }
}
