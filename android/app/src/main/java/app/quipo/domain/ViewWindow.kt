package app.quipo.domain

import java.time.LocalDate

/** 三日视图窗口：选中日居中，前后各一天。 */
fun threeDayDates(selected: LocalDate): List<LocalDate> =
    listOf(selected.minusDays(1), selected, selected.plusDays(1))
