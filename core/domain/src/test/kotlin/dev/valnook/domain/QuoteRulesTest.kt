package dev.valnook.domain

import dev.valnook.domain.quote.FinnhubQuote
import dev.valnook.domain.quote.InstrumentQuoteLink
import dev.valnook.domain.quote.QuoteRules
import dev.valnook.domain.quote.QuotedClose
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

    @Test fun a_holiday_is_passed_over_like_a_weekend() {
        // Christmas Day 2026 is a Friday: its evening and the weekend still wait for Thursday's close.
        val thursday = day("2026-12-24")
        assertEquals(thursday, QuoteRules.eligibleTradingDay(ms("2026-12-25T23:00:00")))
        assertEquals(thursday, QuoteRules.eligibleTradingDay(ms("2026-12-28T15:00:00")))
        assertEquals(day("2026-12-31"), QuoteRules.eligibleTradingDay(ms("2027-01-01T23:00:00")))
        // The next close comes on Monday night.
        assertEquals(ms("2026-12-28T22:00:00"), QuoteRules.nextCloseAt(ms("2026-12-25T23:00:00")))
        assertEquals(ms("2026-12-15T22:00:00"), QuoteRules.nextCloseAt(ms("2026-12-15T21:59:59")))
        assertEquals(ms("2026-12-16T22:00:00"), QuoteRules.nextCloseAt(ms("2026-12-15T22:00:00")))
    }

    @Test fun a_quote_gives_its_own_close_once_final_and_the_one_before_while_the_session_runs() {
        val friday = FinnhubQuote(70_529_000, seconds("2026-12-11T21:00:00"), 70_011_000)
        assertEquals(QuotedClose(day("2026-12-11"), 70_529_000), QuoteRules.finalClose(friday, ms("2026-12-11T22:00:00")))
        // Before Monday opens the quote still is Friday's.
        assertEquals(QuotedClose(day("2026-12-11"), 70_529_000), QuoteRules.finalClose(friday, ms("2026-12-14T12:00:00")))
        // An hour after the close it is not final yet: Thursday's is the latest that is.
        assertEquals(QuotedClose(day("2026-12-10"), 70_011_000), QuoteRules.finalClose(friday, ms("2026-12-11T21:30:00")))
        // During Monday's session, Friday's close is the previous one.
        val running = FinnhubQuote(69_800_000, seconds("2026-12-14T15:10:00"), 70_529_000)
        assertEquals(QuotedClose(day("2026-12-11"), 70_529_000), QuoteRules.finalClose(running, ms("2026-12-14T15:10:05")))
        // After a holiday it belongs to the last day that traded.
        val afterChristmas = FinnhubQuote(69_800_000, seconds("2026-12-28T15:10:00"), 70_100_000)
        assertEquals(QuotedClose(day("2026-12-24"), 70_100_000),
            QuoteRules.finalClose(afterChristmas, ms("2026-12-28T15:10:05")))
        assertEquals(null, QuoteRules.finalClose(running.copy(previousCloseE5 = null), ms("2026-12-14T15:10:05")))
    }

    @Test fun a_fast_device_clock_does_not_make_a_running_price_final() {
        // The device says the evening has come; Finnhub, answering during the session, says otherwise.
        val running = FinnhubQuote(69_800_000, seconds("2026-12-14T15:10:00"), 70_529_000, ms("2026-12-14T15:10:05"))
        assertEquals(QuotedClose(day("2026-12-11"), 70_529_000), QuoteRules.finalClose(running, ms("2026-12-14T23:00:00")))
        // And a slow one does not hold the close back.
        val closed = FinnhubQuote(69_800_000, seconds("2026-12-14T21:00:00"), 70_529_000, ms("2026-12-14T22:30:00"))
        assertEquals(QuotedClose(day("2026-12-14"), 69_800_000), QuoteRules.finalClose(closed, ms("2026-12-14T12:00:00")))
    }

    @Test fun missing_days_are_the_trading_days_in_between() {
        // Monday's close stored, Thursday's arrives: Tuesday and Wednesday are missing.
        assertEquals(listOf(day("2026-12-08"), day("2026-12-09")),
            QuoteRules.missingTradingDays(day("2026-12-07"), day("2026-12-10")))
        // Friday to Monday skips only the weekend.
        assertEquals(emptyList<Long>(), QuoteRules.missingTradingDays(day("2026-12-11"), day("2026-12-14")))
        // Thursday to the next Tuesday: Friday and Monday.
        assertEquals(listOf(day("2026-12-11"), day("2026-12-14")),
            QuoteRules.missingTradingDays(day("2026-12-10"), day("2026-12-15")))
        // Neighbours, the same day, or going back: nothing.
        assertEquals(emptyList<Long>(), QuoteRules.missingTradingDays(day("2026-12-10"), day("2026-12-11")))
        assertEquals(emptyList<Long>(), QuoteRules.missingTradingDays(day("2026-12-10"), day("2026-12-10")))
        assertEquals(emptyList<Long>(), QuoteRules.missingTradingDays(day("2026-12-10"), day("2026-12-08")))
        // Across the new year, Christmas Day and New Year's Day are holidays, not missing.
        assertEquals(listOf("2026-12-28", "2026-12-29", "2026-12-30", "2026-12-31").map(::day),
            QuoteRules.missingTradingDays(day("2026-12-24"), day("2027-01-04")))
    }

    @Test fun a_key_is_visible_ascii_only() {
        assertTrue(QuoteRules.isKey("synthetic0key.12345678"))
        assertTrue(QuoteRules.isKey("!~"))
        listOf("", " ", "two words", "line\nbreak", "bell\u0007", "\u5bc6\u94a5", "nbsp\u00a0", "k".repeat(257))
            .forEach { assertFalse(it, QuoteRules.isKey(it)) }
    }

    @Test fun us_codes_convert_to_eodhd() {
        assertEquals("SPY.US", QuoteRules.eodhdSymbolFor("SPY"))
        assertEquals("VOO.US", QuoteRules.eodhdSymbolFor(" voo "))
        assertEquals("BRK-B.US", QuoteRules.eodhdSymbolFor("BRK.B"))
    }

    @Test fun eodhd_us_codes_convert_to_finnhub_and_others_have_none() {
        assertEquals("SPY", QuoteRules.finnhubSymbolFor("SPY.US"))
        assertEquals("BRK.B", QuoteRules.finnhubSymbolFor("brk-b.us"))
        // A preferred share is not a share class: the services write those in unrelated ways.
        assertEquals(null, QuoteRules.finnhubSymbolFor("BAC-PL.US"))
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
        InstrumentQuoteLink("600519.SHG", null, autoUpdate = false, eodhdCurrency = "CNY")
        assertThrows(IllegalArgumentException::class.java) { InstrumentQuoteLink("600519.SHG", null, false, "cny") }
    }

    @Test fun a_code_is_one_part_of_an_address_and_no_more() {
        listOf("SPY", "BRK-B.US", "0700.HK", "BTC-USD.CC", "x".repeat(QuoteRules.MAX_SYMBOL))
            .forEach { assertTrue(it, QuoteRules.isSymbol(it)) }
        listOf("", " ", ".", "..", " SPY", "SPY\n", "A/B", "A\\B", "A?b=c", "A#b", "A%2Fb", "x".repeat(QuoteRules.MAX_SYMBOL + 1))
            .forEach { assertFalse(it, QuoteRules.isSymbol(it)) }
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
