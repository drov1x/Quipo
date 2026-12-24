package app.quipo.ui.timetable

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import app.quipo.data.Course
import app.quipo.ui.theme.compositeOver
import app.quipo.ui.theme.ensureContrast

/**
 * 课程块里的一行辅助信息。顺序即显示顺序：教室/教师 → 节次 → 备注。
 *
 * 标题（课程名 + 可选 `⚠N`）永远在第一位，不放进这个枚举。
 */
enum class CourseBlockLine { RoomTeacher, Period, Note }

/** 课程块按可用高度折叠后的内容。 */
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

/** 课程块几何/内容/取色的纯函数，UI 与 JVM 单测共用。 */
object CourseBlockStyle {

    /** 两端统一圆角（M-U06-09）；Desktop 按此值对齐。 */
    val corner = 8.dp

    /** 外层 1dp×2 + 内层 3dp×2；UI 的两层 padding 都要从块高里扣掉。 */
    private const val OuterVerticalPaddingDp = 2f
    private const val InnerVerticalPaddingDp = 6f
    private const val MetaLineDp = 12f
    private const val TitleLineDp = 14f
    private const val TitleLineWideDp = 16f
    private const val LightFillAlpha = 0.14f
    private const val DarkFillAlpha = 0.24f
    private const val TitleDarkenFactor = 0.62f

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
     * 节次优先级高于备注：只剩一行时显示节次。
     */
    fun content(
        course: Course,
        startPeriod: Int,
        endPeriod: Int,
        overlapCount: Int,
        height: Dp,
        wide: Boolean,
        fontScale: Float = 1f
    ): CourseBlockContent {
        val title = if (overlapCount > 1) "⚠$overlapCount ${course.name}" else course.name
        val scale = fontScale.coerceAtLeast(0.1f)
        val titleLine = (if (wide) TitleLineWideDp else TitleLineDp) * scale
        val metaLine = MetaLineDp * scale
        val available = (
            height.value - OuterVerticalPaddingDp - InnerVerticalPaddingDp
        ).coerceAtLeast(0f)

        fun metaSlotsFor(titleLines: Int): Int =
            ((available - titleLine * titleLines).coerceAtLeast(0f) / metaLine).toInt()

        // 优先两行标题，但至少要给一行辅助信息留位置；大字号时退回一行标题。
        val maxTitleLines = when {
            metaSlotsFor(2) >= 1 -> 2
            else -> 1
        }
        val remaining = (available - titleLine * maxTitleLines).coerceAtLeast(0f)
        val metaSlots = (remaining / metaLine).toInt().coerceAtLeast(0)

        val roomTeacher = roomTeacherLabel(course.room, course.teacher)
        val period = periodLabel(startPeriod, endPeriod)
        val note = course.note.replace('\n', ' ').trim().takeIf { it.isNotEmpty() }
        val candidates = buildList {
            if (roomTeacher != null) add(CourseBlockLine.RoomTeacher)
            add(CourseBlockLine.Period)
            if (note != null) add(CourseBlockLine.Note)
        }
        // 只剩一行时优先节次：它比教室/备注更能说明这格是什么课。
        val lines = if (metaSlots == 1) listOf(CourseBlockLine.Period) else candidates.take(metaSlots)
        val noteMaxLines = if (CourseBlockLine.Note in lines) {
            (1 + (metaSlots - lines.size)).coerceIn(1, 2)
        } else {
            0
        }
        val noteExtraLines = if (CourseBlockLine.Note in lines) noteMaxLines - 1 else 0
        val usedHeight = maxTitleLines * titleLine + (lines.size + noteExtraLines) * metaLine

        return CourseBlockContent(
            title = title,
            maxTitleLines = maxTitleLines,
            lines = lines,
            roomTeacher = roomTeacher,
            period = period,
            note = note,
            noteMaxLines = noteMaxLines,
            usedHeightDp = usedHeight
        )
    }

    /** 课程块最终取色；标题/辅助文字都保证在合成后的块底上 ≥4.5:1。 */
    fun colors(
        base: Color,
        background: Color,
        surfaceHigh: Color,
        onSurfaceVariant: Color,
        outline: Color,
        dark: Boolean,
        ghost: Boolean
    ): CourseBlockColors {
        if (ghost) {
            val container = compositeOver(
                surfaceHigh.copy(alpha = if (dark) 0.45f else 0.7f),
                background
            )
            return CourseBlockColors(
                container = container,
                border = outline.copy(alpha = 0.30f),
                title = ensureContrast(onSurfaceVariant, container, 4.5f),
                meta = ensureContrast(
                    compositeOver(onSurfaceVariant.copy(alpha = 0.8f), container),
                    container,
                    4.5f
                )
            )
        }

        val container = compositeOver(
            base.copy(alpha = if (dark) DarkFillAlpha else LightFillAlpha),
            background
        )
        val desiredTitle = if (dark) base else base.darken(TitleDarkenFactor)
        return CourseBlockColors(
            container = container,
            border = base.copy(alpha = 0.5f),
            title = ensureContrast(desiredTitle, container, 4.5f),
            meta = ensureContrast(onSurfaceVariant, container, 4.5f)
        )
    }

    private fun Color.darken(factor: Float): Color = Color(
        red = red * factor,
        green = green * factor,
        blue = blue * factor,
        alpha = 1f
    )
}

/** 课程块的最终颜色（都是不透明或可直接绘制的值）。 */
data class CourseBlockColors(
    val container: Color,
    val border: Color,
    val title: Color,
    val meta: Color
)
