package app.quipo.data

import android.content.Context

/**
 * 番茄钟时长设置：专注 25–50 分钟、休息 5–15 分钟，5 分钟一档。
 * 存在 SharedPreferences 里，够用且不必为此加一张表。
 */
object PomodoroPrefs {

    private const val FILE = "pomodoro_settings"
    private const val KEY_WORK = "work_minutes"
    private const val KEY_BREAK = "break_minutes"

    /** 专注 20–50 分钟，5 分钟一档。 */
    val workOptions = listOf(20, 25, 30, 35, 40, 45, 50)

    /** 休息 5–15 分钟，5 分钟一档。 */
    val breakOptions = listOf(5, 10, 15)

    fun workMinutes(context: Context): Int =
        context.getSharedPreferences(FILE, Context.MODE_PRIVATE)
            .getInt(KEY_WORK, 25)
            .let { if (it in workOptions) it else 25 }

    fun breakMinutes(context: Context): Int =
        context.getSharedPreferences(FILE, Context.MODE_PRIVATE)
            .getInt(KEY_BREAK, 5)
            .let { if (it in breakOptions) it else 5 }

    fun setWorkMinutes(context: Context, minutes: Int) {
        context.getSharedPreferences(FILE, Context.MODE_PRIVATE)
            .edit().putInt(KEY_WORK, minutes).apply()
    }

    fun setBreakMinutes(context: Context, minutes: Int) {
        context.getSharedPreferences(FILE, Context.MODE_PRIVATE)
            .edit().putInt(KEY_BREAK, minutes).apply()
    }
}
