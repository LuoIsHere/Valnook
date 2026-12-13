package dev.valnook.domain

import dev.valnook.domain.quote.InstrumentQuoteLink
import dev.valnook.domain.quote.QuoteRules
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneOffset

class QuoteRulesTest {
    private fun ms(text: String) = LocalDateTime.parse(text).toInstant(ZoneOffset.UTC).toEpochMilli()
    private fun day(text: String) = LocalDate.parse(text).toEpochDay()
    private fun seconds(text: String) = ms(text) / 1000

    @Test fun the_day_of_week_matches_the_calendar() {
        (0L until 14L).map { day("2026-12-07") + it }.forEach {
            assertEquals(LocalDate.ofEpochDay(it).dayOfWeek.value - 1, QuoteRules.dayOfWeek(it))
        }
        // Before 1970 too.
        assertEquals(LocalDate.of(1969, 12, 31).dayOfWeek.value - 1, QuoteRules.dayOfWeek(-1))
    }

    @Test fun a_close_becomes_final_at_22_utc() {
        // Thursday 2026-12-10.
        assertEquals(day("2026-12-09"), QuoteRules.eligibleTradingDay(ms("2026-12-10T21:59:59")))
        assertEquals(day("2026-12-10"), QuoteRules.eligibleTradingDay(ms("2026-12-10T22:00:00")))
        assertEquals(day("2026-12-10"), QuoteRules.eligibleTradingDay(ms("2026-12-11T00:30:00")))
    }

    @Test fun over_the_weekend_the_friday_is_the_latest() {
        val friday = day("2026-12-11")
        assertEquals(friday, QuoteRules.eligibleTradingDay(ms("2026-12-11T22:00:00")))
        assertEquals(friday, QuoteRules.eligibleTradingDay(ms("2026-12-12T10:00:00")))
        assertEquals(friday, QuoteRules.eligibleTradingDay(ms("2026-12-12T23:00:00")))
        assertEquals(friday, QuoteRules.eligibleTradingDay(ms("2026-12-13T23:00:00")))
        // Early Monday (Monday morning in China) is still before Monday's close.
        assertEquals(friday, QuoteRules.eligibleTradingDay(ms("2026-12-14T03:00:00")))
        assertEquals(day("2026-12-14"), QuoteRules.eligibleTradingDay(ms("2026-12-14T22:00:00")))
    }

    @Test fun a_quote_belongs_to_the_utc_day_of_its_time() {
        // Winter close at 21:00 UTC, summer close at 20:00 UTC, and an early close at 18:00 UTC.
        assertEquals(day("2026-12-11"), QuoteRules.closeDay(seconds("2026-12-11T21:00:00")))
        assertEquals(day("2026-07-02"), QuoteRules.closeDay(seconds("2026-07-02T20:00:00")))
        assertEquals(day("2026-11-27"), QuoteRules.closeDay(seconds("2026-11-27T18:00:00")))
    }

    @Test fun an_early_close_still_waits_for_22_utc() {
        val dayAfterThanksgiving = day("2026-11-27")
        assertFalse(QuoteRules.isFinal(dayAfterThanksgiving, ms("2026-11-27T19:00:00")))
        assertFalse(QuoteRules.isFinal(dayAfterThanksgiving, ms("2026-11-27T21:59:59")))
        assertTrue(QuoteRules.isFinal(dayAfterThanksgiving, ms("2026-11-27T22:00:00")))
        assertTrue(QuoteRules.isFinal(dayAfterThanksgiving, ms("2026-11-30T08:00:00")))
    }

    @Test fun missing_days_are_the_weekdays_in_between() {
        // Monday's close stored, Thursday's arrives: Tuesday and Wednesday are missing.
        assertEquals(listOf(day("2026-12-08"), day("2026-12-09")),
            QuoteRules.missingWeekdays(day("2026-12-07"), day("2026-12-10")))
        // Friday to Monday skips only the weekend.
        assertEquals(emptyList<Long>(), QuoteRules.missingWeekdays(day("2026-12-11"), day("2026-12-14")))
        // Thursday to the next Tuesday: Friday and Monday.
        assertEquals(listOf(day("2026-12-11"), day("2026-12-14")),
            QuoteRules.missingWeekdays(day("2026-12-10"), day("2026-12-15")))
        // Neighbours, the same day, or going back: nothing.
        assertEquals(emptyList<Long>(), QuoteRules.missingWeekdays(day("2026-12-10"), day("2026-12-11")))
        assertEquals(emptyList<Long>(), QuoteRules.missingWeekdays(day("2026-12-10"), day("2026-12-10")))
        assertEquals(emptyList<Long>(), QuoteRules.missingWeekdays(day("2026-12-10"), day("2026-12-08")))
    }

    @Test fun missing_days_run_across_the_new_year() {
        // Christmas Day and New Year's Day are holidays, but no calendar is kept: they are reported as possibly missing.
        assertEquals(listOf("2026-12-25", "2026-12-28", "2026-12-29", "2026-12-30", "2026-12-31", "2027-01-01").map(::day),
            QuoteRules.missingWeekdays(day("2026-12-24"), day("2027-01-04")))
        assertEquals(day("2026-12-31"), QuoteRules.eligibleTradingDay(ms("2027-01-01T05:00:00")))
    }

    @Test fun us_codes_convert_to_eodhd() {
        assertEquals("SPY.US", QuoteRules.eodhdSymbolFor("SPY"))
        assertEquals("VOO.US", QuoteRules.eodhdSymbolFor(" voo "))
        assertEquals("BRK-B.US", QuoteRules.eodhdSymbolFor("BRK.B"))
    }

    @Test fun eodhd_us_codes_convert_to_finnhub_and_others_have_none() {
        assertEquals("SPY", QuoteRules.finnhubSymbolFor("SPY.US"))
        assertEquals("BRK.B", QuoteRules.finnhubSymbolFor("brk-b.us"))
        assertEquals(null, QuoteRules.finnhubSymbolFor("600519.SHG"))
        assertEquals(null, QuoteRules.finnhubSymbolFor("0700.HK"))
        assertEquals(null, QuoteRules.finnhubSymbolFor(".US"))
    }

    @Test fun the_search_text_drops_the_market_suffix_only() {
        assertEquals("600519", QuoteRules.searchTextFor(" 600519.SH "))
        assertEquals("000001", QuoteRules.searchTextFor("000001.sz"))
        assertEquals("0700", QuoteRules.searchTextFor("0700.HK"))
        assertEquals("SPY", QuoteRules.searchTextFor("SPY.US"))
        assertEquals("BRK.B", QuoteRules.searchTextFor("BRK.B"))
        assertEquals("005827", QuoteRules.searchTextFor("005827"))
    }

    @Test fun a_link_needs_a_code_and_daily_updates_need_finnhub() {
        InstrumentQuoteLink("SPY.US", "SPY", autoUpdate = true)
        InstrumentQuoteLink("600519.SHG", null, autoUpdate = false)
        InstrumentQuoteLink(null, "AAPL", autoUpdate = true)
        assertThrows(IllegalArgumentException::class.java) { InstrumentQuoteLink(null, null, autoUpdate = false) }
        assertThrows(IllegalArgumentException::class.java) { InstrumentQuoteLink("600519.SHG", null, autoUpdate = true) }
        assertThrows(IllegalArgumentException::class.java) { InstrumentQuoteLink(" ", "SPY", autoUpdate = false) }
    }

    @Test fun dates_are_written_and_read_as_the_services_write_them() {
        // Checked against java.time over every day from 1900 to 2100 and a few far ones.
        val days = (LocalDate.of(1900, 1, 1).toEpochDay()..LocalDate.of(2100, 12, 31).toEpochDay()) +
            listOf(LocalDate.of(0, 1, 1).toEpochDay(), LocalDate.of(9999, 12, 31).toEpochDay())
        days.forEach { day ->
            val text = LocalDate.ofEpochDay(day).toString()
            assertEquals(text, QuoteRules.isoDate(day))
            assertEquals(text, day, QuoteRules.parseIsoDate(text))
        }
        listOf("2026-02-29", "2026-13-01", "2026-00-10", "2026-12-32", "2026-1-01", "2026/12/11", "2026-12-11T00",
            "+026-12-11", "２０２６-12-11", "").forEach { assertEquals(it, null, QuoteRules.parseIsoDate(it)) }
        assertEquals(LocalDate.of(2024, 2, 29).toEpochDay(), QuoteRules.parseIsoDate("2024-02-29"))
    }
}
