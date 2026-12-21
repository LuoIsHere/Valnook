package dev.valnook.domain.quote

import dev.valnook.domain.time.CivilDate

/**
 * The days US stock markets trade, worked out from the exchanges' published holiday rules as they stand since 2022, so
 * there is no table to run out. Days count from 1970-01-01.
 *
 * Not known here: a closure announced for one day (a day of mourning, a storm), which counts as a trading day, and
 * holidays from before a rule existed. Early closes are trading days like any other.
 */
object UsMarketCalendar {
    fun isTradingDay(epochDay: Long): Boolean = QuoteRules.isWeekday(epochDay) && !isHoliday(epochDay)

    /** The latest trading day before [epochDay], which need not be one itself. */
    fun tradingDayBefore(epochDay: Long): Long {
        var day = epochDay - 1
        while (!isTradingDay(day)) day--
        return day
    }

    /** The first trading day after [epochDay], which need not be one itself. */
    fun tradingDayAfter(epochDay: Long): Long {
        var day = epochDay + 1
        while (!isTradingDay(day)) day++
        return day
    }

    private fun isHoliday(epochDay: Long): Boolean {
        val (year, month, _) = CivilDate.of(epochDay)
        return when (month) {
            1 -> epochDay == newYearsDay(year) || epochDay == nth(3, MONDAY, year, month) // Martin Luther King Jr. Day
            2 -> epochDay == nth(3, MONDAY, year, month) // Washington's Birthday
            3, 4 -> epochDay == easterSunday(year) - 2 // Good Friday
            5 -> epochDay == lastMonday(year, month) // Memorial Day
            6 -> year >= JUNETEENTH_SINCE && epochDay == observed(year, month, 19)
            7 -> epochDay == observed(year, month, 4) // Independence Day
            9 -> epochDay == nth(1, MONDAY, year, month) // Labor Day
            11 -> epochDay == nth(4, THURSDAY, year, month) // Thanksgiving
            12 -> epochDay == observed(year, month, 25) // Christmas
            else -> false
        }
    }

    /** Observed on the Monday after a Sunday, but on a Saturday not at all: the Friday before closes the year's books. */
    private fun newYearsDay(year: Long): Long {
        val day = CivilDate(year, 1, 1).epochDay()
        return if (QuoteRules.dayOfWeek(day) == SUNDAY) day + 1 else day
    }

    /** A fixed date's closing day: the Friday before a Saturday, the Monday after a Sunday. */
    private fun observed(year: Long, month: Int, dayOfMonth: Int): Long {
        val day = CivilDate(year, month, dayOfMonth).epochDay()
        return when (QuoteRules.dayOfWeek(day)) {
            SATURDAY -> day - 1
            SUNDAY -> day + 1
            else -> day
        }
    }

    private fun nth(n: Int, weekday: Int, year: Long, month: Int): Long {
        val first = CivilDate(year, month, 1).epochDay()
        return first + (weekday - QuoteRules.dayOfWeek(first)).mod(7) + (n - 1) * 7
    }

    private fun lastMonday(year: Long, month: Int): Long {
        val last = CivilDate(year, month, 31).epochDay()
        return last - QuoteRules.dayOfWeek(last)
    }

    /** Easter Sunday in the Gregorian calendar (the "Anonymous Gregorian" algorithm). */
    private fun easterSunday(year: Long): Long {
        val a = year % 19
        val b = year / 100
        val c = year % 100
        val h = (19 * a + b - b / 4 - (b - (b + 8) / 25 + 1) / 3 + 15) % 30
        val l = (32 + 2 * (b % 4) + 2 * (c / 4) - h - c % 4) % 7
        val m = (a + 11 * h + 22 * l) / 451
        val sum = h + l - 7 * m + 114
        return CivilDate(year, (sum / 31).toInt(), (sum % 31 + 1).toInt()).epochDay()
    }

    private const val MONDAY = 0
    private const val THURSDAY = 3
    private const val SATURDAY = 5
    private const val SUNDAY = 6
    private const val JUNETEENTH_SINCE = 2022L
}
