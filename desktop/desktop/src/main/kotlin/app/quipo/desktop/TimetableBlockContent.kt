package app.quipo.desktop

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * 课程块里的一行辅助信息。顺序即显示顺序：教室/教师 → 节次 → 备注。
 * 标题（课程名 + 可选 `⚠N`）永远在第一位，不放进这个枚举。
 */
enum class CourseBlockLine { RoomTeacher, Period, Note }

/** 课程块按可用高度折叠后的内容（与 Android `CourseBlockContent` 同口径）。 */
data class CourseBlockContent(
    val title: String,
    val maxTitleLines: Int,
    val lines: List<CourseBlockLine>,
    val roomTeacher: String?,
    val period: String,
    val note: String?,
    val noteMaxLines: Int,
    /** 按当前 fontScale 估算的实际文字高度，单测用它防溢出。 */
    val usedHeightDp: Float
)

/** 课程块最终取色（都是不透明或可直接绘制的值）。 */
data class CourseBlockColors(
    val container: Color,
    val border: Color,
    val title: Color,
    val meta: Color
)

/**
 * 课程块几何 / 内容 / 取色的纯函数，UI 与 JVM 单测共用。
 *
 * 字段顺序与折叠顺序对齐 Android B5（M-U06-10）：
 * `⚠N 课程名` → `@教室 · 教师` → `第N/N-M 节` → 备注。
 */
object TimetableBlockStyle {

    /** 两端统一圆角（M-U06-09）。 */
    val corner = 8.dp

    /** 内层上下 padding 各 4dp。 */
    private const val InnerVerticalPaddingDp = 8f

    /** 课程块标题的 lineHeight；UI 与高度预算共用同一个值。 */
    val titleLineHeight = 16.sp

    /**
     * 标题行高（dp 预算）：直接由 [titleLineHeight] 派生，避免两个手写常量再次漂移。
     * 1sp 行高按 1dp 计入高度预算；52dp 单节块差 1dp 就会丢掉 `@教室 · 教师`（V-B5D-02）。
     */
    private val TitleLineDp: Float get() = titleLineHeight.value

    /** AppType.micro 10sp / lineHeight 14sp。 */
    private const val MetaLineDp = 14f

    fun periodLabel(startPeriod: Int, endPeriod: Int): String {
        val start = startPeriod.coerceAtLeast(1)
        val end = endPeriod.coerceAtLeast(start)
        return if (start == end) "第${start}节" else "第${start}-${end}节"
    }

    /** `@教室 · 教师`；只有一项时只显示该项，都为空返回 null。 */
    fun roomTeacherLabel(room: String, teacher: String): String? {
        val parts = listOfNotNull(
            room.trim().takeIf { it.isNotEmpty() }?.let { "@$it" },
            teacher.trim().takeIf { it.isNotEmpty() }
        )
        return parts.takeIf { it.isNotEmpty() }?.joinToString(" · ")
    }

    /**
     * 按块高选择字段，保证小格不溢出：
     * 标题最多 2 行；剩余高度只放得下几行辅助信息，就按“教室/教师 → 节次 → 备注”取前几项。
     * 只剩一行时优先节次。非本周灰块不带 `⚠N`。
     */
    fun content(
        name: String,
        room: String,
        teacher: String,
        note: String,
        startPeriod: Int,
        endPeriod: Int,
        overlapCount: Int,
        heightDp: Float,
        fontScale: Float = 1f,
        ghost: Boolean = false
    ): CourseBlockContent {
        val title = if (!ghost && overlapCount > 1) "⚠$overlapCount $name" else name
        val scale = fontScale.coerceAtLeast(0.1f)
        val titleLine = TitleLineDp * scale
        val metaLine = MetaLineDp * scale
        val available = (heightDp - InnerVerticalPaddingDp).coerceAtLeast(0f)

        fun metaSlotsFor(titleLines: Int): Int =
            ((available - titleLine * titleLines).coerceAtLeast(0f) / metaLine).toInt()

        // 优先两行标题，但至少给一行辅助信息留位置；大字号时退回一行标题。
        val maxTitleLines = if (metaSlotsFor(2) >= 1) 2 else 1
        val remaining = (available - titleLine * maxTitleLines).coerceAtLeast(0f)
        val metaSlots = (remaining / metaLine).toInt().coerceAtLeast(0)

        val roomTeacher = roomTeacherLabel(room, teacher)
        val period = periodLabel(startPeriod, endPeriod)
        val noteText = note.replace('\n', ' ').trim().takeIf { it.isNotEmpty() }
        val candidates = buildList {
            if (roomTeacher != null) add(CourseBlockLine.RoomTeacher)
            add(CourseBlockLine.Period)
            if (noteText != null) add(CourseBlockLine.Note)
        }
        val lines = if (metaSlots == 1) listOf(CourseBlockLine.Period) else candidates.take(metaSlots)
        val noteMaxLines = if (CourseBlockLine.Note in lines) {
            (1 + (metaSlots - lines.size)).coerceIn(1, 2)
        } else {
            0
        }
        val noteExtraLines = if (CourseBlockLine.Note in lines) noteMaxLines - 1 else 0
        return CourseBlockContent(
            title = title,
            maxTitleLines = maxTitleLines,
            lines = lines,
            roomTeacher = roomTeacher,
            period = period,
            note = noteText,
            noteMaxLines = noteMaxLines,
            usedHeightDp = maxTitleLines * titleLine + (lines.size + noteExtraLines) * metaLine
        )
    }

    /**
     * 课程块取色：保留 Desktop 既有的“表面色混课程色”算法与对比度兜底，
     * 标题/辅助文字都保证在块底上 ≥ [minimum]；非本周灰块只用中性令牌。
     */
    fun colors(
        base: Color,
        background: Color,
        surfaceHigh: Color,
        outline: Color,
        dark: Boolean,
        ghost: Boolean,
        minimum: Double = 4.5
    ): CourseBlockColors {
        if (ghost) {
            val container = lerpColor(background, outline, 0.45f)
            return CourseBlockColors(
                container = container,
                border = outline.copy(alpha = 0.45f),
                title = ensureContrast(Ink.muted, container, minimum),
                meta = ensureContrast(Ink.faint, container, minimum)
            )
        }
        val container = lerpColor(background, base, 0.28f)
        val desiredTitle = if (dark) lerpColor(base, Color.White, 0.55f) else lerpColor(base, Color.Black, 0.35f)
        return CourseBlockColors(
            container = container,
            border = base.copy(alpha = 0.45f),
            title = ensureContrast(desiredTitle, container, minimum),
            meta = ensureContrast(Ink.muted, container, minimum)
        )
    }

    private fun lerpColor(start: Color, stop: Color, fraction: Float): Color =
        androidx.compose.ui.graphics.lerp(start, stop, fraction)
}

/**
 * 保证 [foreground] 在 [background] 上至少 [minimum] 对比度：
 * 先在原色基础上向黑/白偏移，仍不足则退回黑或白中更可读的一个。
 */
fun ensureContrast(foreground: Color, background: Color, minimum: Double = 4.5): Color {
    if (contrastRatio(foreground, background) >= minimum) return foreground
    val target = if (relativeLuminance(background) < 0.5) Color.White else Color.Black
    var candidate = foreground
    repeat(10) {
        candidate = androidx.compose.ui.graphics.lerp(candidate, target, 0.18f)
        if (contrastRatio(candidate, background) >= minimum) return candidate
    }
    val white = contrastRatio(Color.White, background)
    val black = contrastRatio(Color.Black, background)
    return if (white >= black) Color.White else Color.Black
}
