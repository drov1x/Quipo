package app.quipo.ui.theme

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

// =====================================================================================
// 对比度工具（纯函数，JVM 单测可直接覆盖；不依赖 Android framework）
// =====================================================================================

/** WCAG 2.x 对比度（1..21）。前景/背景都应是最终合成后的不透明色。 */
fun contrastRatio(foreground: Color, background: Color): Float {
    val a = foreground.luminance()
    val b = background.luminance()
    val lighter = maxOf(a, b)
    val darker = minOf(a, b)
    return (lighter + 0.05f) / (darker + 0.05f)
}

/** 半透明前景压在不透明背景上的实际颜色（用于计算容器底上的对比度）。 */
fun compositeOver(foreground: Color, background: Color): Color {
    val a = foreground.alpha
    if (a >= 1f) return foreground
    return Color(
        red = foreground.red * a + background.red * (1f - a),
        green = foreground.green * a + background.green * (1f - a),
        blue = foreground.blue * a + background.blue * (1f - a),
        alpha = 1f
    )
}

/**
 * 保证 [foreground] 在 [background] 上至少达到 [minRatio]：不够时朝黑/白逐级混合。
 * 返回原色（已达标）或最接近的达标色；极端情况下返回纯黑/纯白。
 */
fun ensureContrast(
    foreground: Color,
    background: Color,
    minRatio: Float = 4.5f
): Color {
    if (contrastRatio(foreground, background) >= minRatio) return foreground
    val target = if (background.luminance() > 0.5f) Color.Black else Color.White
    var t = 0f
    while (t < 1f) {
        t = (t + 0.02f).coerceAtMost(1f)
        val candidate = lerp(foreground, target, t)
        if (contrastRatio(candidate, background) >= minRatio) return candidate
    }
    return target
}

/**
 * 实心色上的可读前景：优先白色（图标属非文字，≥3:1 即可），不够时在深中性里取最高对比。
 *
 * 四象限请优先传各自的 `onAccent`（它按象限语义定值）；这个函数用于任意清单色/习惯色。
 */
fun readableOnColor(
    background: Color,
    candidates: List<Color> = listOf(Color.White, Color(0xFF1C2024), Color(0xFF0B0B0D)),
    minRatio: Float = 3f
): Color {
    candidates.firstOrNull { contrastRatio(it, background) >= minRatio }?.let { return it }
    return candidates.reduce { best, next ->
        if (contrastRatio(next, background) > contrastRatio(best, background)) next else best
    }
}

/**
 * 非文字边界（未选中圆环、描边）：保留原色相，只在不够时朝黑/白调整到 [minRatio]。
 *
 * 不能直接用 `accent.copy(alpha = 0.75f)`：透明化只会降低对比（亮琥珀在白底上仅 1.41:1）。
 */
fun readableBoundary(accent: Color, background: Color, minRatio: Float = 3f): Color =
    ensureContrast(accent, background, minRatio)

// =====================================================================================
// 共享语义 token（M-GLB-01/03/05/06/07/09）
// =====================================================================================

/**
 * 完成/成功等状态色，**与四象限无关**。
 *
 * 绿色只表示完成/成功反馈（M-GLB-09）；Q4 已改为中性灰，不再复用这里的绿。
 */
object StatusColors {
    /** 短暂成功反馈（保存成功、连接正常）。不用于任务优先级/完成圆。 */
    val success = Color(0xFF30A46C)

    /** 警示（到期、积压），不等于“重要且紧急”。 */
    val warning = Color(0xFFFFC53D)
}

/**
 * 选中态容器/前景的统一取法（M-GLB-05/06）。
 *
 * 容器 = 主题色按浅 14% / 深 26% 压到 surface 上；前景 = 保证 ≥4.5:1 的主题色。
 * 这样任何基础色（尤其琥珀黄、青绿等亮色）上的选中态小字都可读。
 */
object SelectedTokens {
    const val lightContainerAlpha = 0.14f
    const val darkContainerAlpha = 0.26f

    fun containerAlpha(dark: Boolean): Float = if (dark) darkContainerAlpha else lightContainerAlpha

    fun container(accent: Color, surface: Color, dark: Boolean): Color =
        compositeOver(accent.copy(alpha = containerAlpha(dark)), surface)

    fun content(accent: Color, container: Color): Color =
        ensureContrast(accent, container, minRatio = 4.5f)
}

/**
 * 卡片/时间块/chip/弹窗/dock 的几何 token（M-GLB-07）。
 *
 * B0 先建立并接入共享组件；各页面是否逐处替换由后续批次决定，避免一次性重绘。
 */
object ComponentGeometry {
    val taskCard = 24.dp
    val timeBlock = 6.dp
    val chip = 4.dp
    val dialog = 20.dp
    /**
     * 悬浮 dock / 新建按钮圆角：**22dp 是 Android 旧版确认原值**，不要借“统一 token”改成 24dp。
     * 两项相邻，必须保持同一曲率。
     */
    val dock = 22.dp
    val button = 48.dp
    val input = 48.dp
    val inputCorner = 16.dp
    val touchTarget = 48.dp
    val focusRing = 2.dp
}

/**
 * 可读字号下限（M-GLB-04）：正文/主信息不低于 11sp，10sp 只允许极 dense 的辅助刻度。
 */
object TypeScale {
    val micro = 11.sp
    val caption = 12.sp
    val body = 14.sp
    val bodyLarge = 16.sp
    val title = 16.sp
    val headline = 24.sp
}
