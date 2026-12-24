package app.quipo.ui.edit

/**
 * 自定义提醒的显示与校验（K13、M-FRM-03/10、M-U01-10）。
 *
 * 校验范围与仓库/服务层一致：0..10080 分钟（最多 7 天），0 表示准时。
 * 非法输入只在弹窗内报错，不写入、不静默关闭。
 */
object ReminderOptions {

    const val MIN_MINUTES = 0
    const val MAX_MINUTES = 10080

    /** 输入框当前内容的错误；合法返回 null。 */
    fun validationError(input: String): String? {
        val trimmed = input.trim()
        if (trimmed.isEmpty()) return "请输入分钟数"
        val minutes = trimmed.toIntOrNull() ?: return "请输入 0–10080 的整数"
        return if (minutes in MIN_MINUTES..MAX_MINUTES) {
            null
        } else {
            "需在 0–10080 分钟之间（最多 7 天）"
        }
    }

    /**
     * 自定义 chip 的文案：非预设值时显示当前值（如“自定义 · 90 分钟”），
     * 让用户不用打开弹窗就知道现在是自定义。
     */
    fun customChipLabel(minutes: Int): String =
        if (minutes < 0) "自定义 · 不提醒" else "自定义 · $minutes 分钟"
}
