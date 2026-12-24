package app.quipo.domain

import app.quipo.data.Habit
import app.quipo.domain.stats.HabitStatItem
import app.quipo.domain.stats.isHabitCheckableOn
import app.quipo.domain.stats.isHabitDueOn
import java.time.LocalDate

/** 习惯在某天是否应该出现。 */
fun Habit.isDueOn(date: LocalDate): Boolean =
    isHabitDueOn(archived, repeatType, weekdays, intervalDays, startEpochDay, date)

/** 是否允许在这天打卡/取消：未停用、start<=date<=today、当天应做。 */
fun Habit.isCheckableOn(date: LocalDate, today: LocalDate): Boolean = isHabitCheckableOn(
    HabitStatItem(id, name, archived, repeatType, weekdays, intervalDays, startEpochDay),
    date,
    today
)

/** 重复规则的文字描述，列表和编辑页都用它。 */
fun Habit.repeatLabel(): String = when (repeatType) {
    Habit.REPEAT_WEEKLY -> {
        val names = listOf("一", "二", "三", "四", "五", "六", "日")
        val picked = names.filterIndexed { index, _ -> (weekdays shr index) and 1 == 1 }
        if (picked.size == 7) "每天" else "周" + picked.joinToString("、")
    }

    else -> "每隔 $intervalDays 天"
}

/** 提醒时间显示成 HH:mm。 */
fun formatMinuteOfDay(minute: Int): String =
    "%02d:%02d".format(minute / 60, minute % 60)
