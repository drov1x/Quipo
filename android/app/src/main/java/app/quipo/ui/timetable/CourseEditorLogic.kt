package app.quipo.ui.timetable

import app.quipo.domain.CourseRules

/**
 * 课程编辑器的字段顺序（M-U06-15/18）：名称 → 教室 → 老师 → 上课时间 → 周次 → 颜色 → 备注 → 动作。
 *
 * 枚举顺序就是页面顺序，也是“是否动过”的集合元素；Actions 只用于复制/删除/保存这类动作。
 */
enum class CourseEditorField { Name, Room, Teacher, Time, Weeks, Color, Note, Actions }

/** 只要有任一字段被用户动过，就按“有未保存修改”处理，返回时先确认。 */
fun hasUnsavedCourseEdits(touched: Set<CourseEditorField>): Boolean = touched.isNotEmpty()

/** 备注字数：与保存校验一致，按码点计（emoji 不会被算成两个字符）。 */
data class CourseNoteCounter(val text: String, val overLimit: Boolean)

fun courseNoteCounter(note: String): CourseNoteCounter {
    // 校验与保存都会先 trim；计数跟着同一个口径，避免“显示超限但能保存”。
    val length = CourseRules.codePointLength(note.trim())
    return CourseNoteCounter(
        text = "$length/${CourseRules.MAX_NOTE}",
        overLimit = length > CourseRules.MAX_NOTE
    )
}
