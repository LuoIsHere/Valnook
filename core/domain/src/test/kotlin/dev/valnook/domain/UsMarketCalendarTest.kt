package dev.valnook.domain

import dev.valnook.domain.quote.UsMarketCalendar
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.DayOfWeek
import java.time.LocalDate

class UsMarketCalendarTest {
    private fun day(text: String) = LocalDate.parse(text).toEpochDay()

    @Test fun the_weekdays_without_trading_are_the_published_holidays() {
        // NYSE's published full-day closures. January 1 of 2022 and 2028 fall on a Saturday and have none.
        val published = mapOf(
            2022 to listOf("01-17", "02-21", "04-15", "05-30", "06-20", "07-04", "09-05", "11-24", "12-26"),
            2023 to listOf("01-02", "01-16", "02-20", "04-07", "05-29", "06-19", "07-04", "09-04", "11-23", "12-25"),
            2024 to listOf("01-01", "01-15", "02-19", "03-29", "05-27", "06-19", "07-04", "09-02", "11-28", "12-25"),
            2025 to listOf("01-01", "01-20", "02-17", "04-18", "05-26", "06-19", "07-04", "09-01", "11-27", "12-25"),
            2026 to listOf("01-01", "01-19", "02-16", "04-03", "05-25", "06-19", "07-03", "09-07", "11-26", "12-25"),
            2027 to listOf("01-01", "01-18", "02-15", "03-26", "05-31", "06-18", "07-05", "09-06", "11-25", "12-24"),
            2028 to listOf("01-17", "02-21", "04-14", "05-29", "06-19", "07-04", "09-04", "11-23", "12-25"),
        )
        published.forEach { (year, dates) ->
            val closed = generateSequence(LocalDate.of(year, 1, 1)) { it.plusDays(1) }.takeWhile { it.year == year }
                .filter { it.dayOfWeek != DayOfWeek.SATURDAY && it.dayOfWeek != DayOfWeek.SUNDAY }
                .filterNot { UsMarketCalendar.isTradingDay(it.toEpochDay()) }.map { it.toString() }.toList()
            assertEquals(dates.map { "$year-$it" }, closed)
        }
    }

    @Test fun weekends_never_trade_and_early_closes_do() {
        assertFalse(UsMarketCalendar.isTradingDay(day("2026-12-12")))
        assertFalse(UsMarketCalendar.isTradingDay(day("2026-12-13")))
        // The day after Thanksgiving and Christmas Eve close early.
        assertTrue(UsMarketCalendar.isTradingDay(day("2026-11-27")))
        assertTrue(UsMarketCalendar.isTradingDay(day("2026-12-24")))
    }

    @Test fun neighbouring_trading_days_step_over_weekends_and_holidays() {
        // Christmas 2026 is a Friday: Thursday, then Monday.
        assertEquals(day("2026-12-24"), UsMarketCalendar.tradingDayBefore(day("2026-12-28")))
        assertEquals(day("2026-12-28"), UsMarketCalendar.tradingDayAfter(day("2026-12-24")))
        // From a day that does not trade itself.
        assertEquals(day("2026-12-24"), UsMarketCalendar.tradingDayBefore(day("2026-12-26")))
        assertEquals(day("2026-12-28"), UsMarketCalendar.tradingDayAfter(day("2026-12-25")))
        assertEquals(day("2026-12-14"), UsMarketCalendar.tradingDayBefore(day("2026-12-15")))
        assertEquals(day("2026-12-16"), UsMarketCalendar.tradingDayAfter(day("2026-12-15")))
    }
}
