package app.quipo.ui.theme

import androidx.compose.ui.graphics.Color
import app.quipo.domain.Quadrant

/**
 * 四象限语义色的四个角色（M-GLB-01）。
 *
 * - [accent]：实心填充（徽章、勾选圆、统计条/点）。
 * - [text]：彩色文字（象限标题、详情 Chip、计数）。
 * - [container]：浅色底（计数胶囊、优先级选中卡）。
 * - [onAccent]：压在 [accent] 上的文字/图标，必须与 accent 达到小字对比度要求。
 *
 * 不再用“accent 当文字、白字当一切填充”的混用方式；“完成/成功”也不复用这里。
 */
data class QuadrantColors(
    val accent: Color,
    val text: Color,
    val container: Color,
    val onAccent: Color
)

/**
 * Q1–Q4 的唯一取色源（Composable 与小组件共用，避免两处硬编码漂移）。
 *
 * 色相口径（用户 2026-12-22 09:08 实机纠正，覆盖此前 Q2 蓝/Q3 黄）：
 * - Q1 重要且紧急 = 红。
 * - Q2 重要不紧急 = **琥珀黄**。
 * - Q3 紧急不重要 = **蓝**。
 * - Q4 不重要不紧急 = **中性灰**（K3），不再是绿色；绿色只留给完成/成功（[StatusColors]）。
 * 象限含义/序号不变：Q2 仍是“计划做”，Q3 仍是“尽快处理”。
 *
 * 对比度依据（WCAG，计算值四舍五入）：
 * - Q4 浅 text `#4A4E57` / 白 = 8.34，/ container `#F0F0F3` = 7.33；
 *   Q4 深 text `#B0B4BA` / `#18191B` = 8.45，/ container `#26272B` = 7.16。
 * - onAccent：Q4 浅 白/#6F7683 = 4.57，Q4 深 `#1C2024`/#8B8D98 = 4.96；
 *   Q1 `#2B0A0C`/#E5484D = 4.66；Q2 `#4F3422`/#FFC53D = 7.21；Q3 `#001B33`/#0090FF = 5.34。
 * - text/container：Q1 浅 4.54、Q2 浅 `#8A4F00`/#FFF7C2 = 6.04、Q3 浅 `#0A63B0`/#E6F4FE = 5.47。
 */
object QuadrantPalette {

    // 红（Q1）：Radix Red 9/11/3。
    private val RED_ACCENT = Color(0xFFE5484D)
    private val RED_CONTAINER_LIGHT = Color(0xFFFEEBEC)
    private val RED_TEXT_LIGHT = Color(0xFFCE2C31)
    private val RED_CONTAINER_DARK = Color(0xFF3B1219)
    private val RED_TEXT_DARK = Color(0xFFFF9592)

    // 琥珀（Q2）：Radix Amber 9/11/3；亮黄上必须深字。
    private val AMBER_ACCENT = Color(0xFFFFC53D)
    private val AMBER_CONTAINER_LIGHT = Color(0xFFFFF7C2)
    // 原 #AB6400 压在 #FFF7C2 上只有 4.25；同色相加深到 6.04。
    private val AMBER_TEXT_LIGHT = Color(0xFF8A4F00)
    private val AMBER_CONTAINER_DARK = Color(0xFF302008)
    private val AMBER_TEXT_DARK = Color(0xFFFFCA16)
    private val AMBER_ON_ACCENT = Color(0xFF4F3422)

    // 蓝（Q3）：Radix Blue 9/11/3。
    private val BLUE_ACCENT = Color(0xFF0090FF)
    private val BLUE_CONTAINER_LIGHT = Color(0xFFE6F4FE)
    // 原 #0D74CE 压在 #E6F4FE 上只有 4.25；同色相加深到 5.47。
    private val BLUE_TEXT_LIGHT = Color(0xFF0A63B0)
    private val BLUE_CONTAINER_DARK = Color(0xFF0D2847)
    private val BLUE_TEXT_DARK = Color(0xFF70B8FF)
    private val BLUE_ON_ACCENT = Color(0xFF001B33)

    // Q4 = 中性灰（Slate），深浅各一套；不再出现绿色。
    private val GRAY_ACCENT_LIGHT = Color(0xFF6F7683)
    private val GRAY_TEXT_LIGHT = Color(0xFF4A4E57)
    private val GRAY_CONTAINER_LIGHT = Color(0xFFF0F0F3)
    private val GRAY_ACCENT_DARK = Color(0xFF8B8D98)
    private val GRAY_TEXT_DARK = Color(0xFFB0B4BA)
    private val GRAY_CONTAINER_DARK = Color(0xFF26272B)

    fun of(quadrant: Quadrant, dark: Boolean): QuadrantColors = when (quadrant) {
        Quadrant.Q1 -> QuadrantColors(
            accent = RED_ACCENT,
            text = if (dark) RED_TEXT_DARK else RED_TEXT_LIGHT,
            container = if (dark) RED_CONTAINER_DARK else RED_CONTAINER_LIGHT,
            onAccent = Color(0xFF2B0A0C)
        )

        Quadrant.Q2 -> QuadrantColors(
            accent = AMBER_ACCENT,
            text = if (dark) AMBER_TEXT_DARK else AMBER_TEXT_LIGHT,
            container = if (dark) AMBER_CONTAINER_DARK else AMBER_CONTAINER_LIGHT,
            onAccent = AMBER_ON_ACCENT
        )

        Quadrant.Q3 -> QuadrantColors(
            accent = BLUE_ACCENT,
            text = if (dark) BLUE_TEXT_DARK else BLUE_TEXT_LIGHT,
            container = if (dark) BLUE_CONTAINER_DARK else BLUE_CONTAINER_LIGHT,
            onAccent = BLUE_ON_ACCENT
        )

        Quadrant.Q4 -> QuadrantColors(
            accent = if (dark) GRAY_ACCENT_DARK else GRAY_ACCENT_LIGHT,
            text = if (dark) GRAY_TEXT_DARK else GRAY_TEXT_LIGHT,
            container = if (dark) GRAY_CONTAINER_DARK else GRAY_CONTAINER_LIGHT,
            onAccent = if (dark) Color(0xFF1C2024) else Color.White
        )
    }

    fun accent(quadrant: Quadrant, dark: Boolean): Color = of(quadrant, dark).accent
}
