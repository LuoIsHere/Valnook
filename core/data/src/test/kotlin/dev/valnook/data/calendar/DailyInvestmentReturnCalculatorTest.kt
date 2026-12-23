package dev.valnook.data.calendar

import dev.valnook.domain.model.Currency
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.math.BigDecimal
import java.time.LocalDate
import java.time.ZoneOffset

class DailyInvestmentReturnCalculatorTest {
    private val usd = Currency.of("USD")
    private val cny = Currency.of("CNY")
    private val zone = ZoneOffset.UTC

    private fun ms(year: Int, month: Int, day: Int, hour: Int = 12): Long =
        LocalDate.of(year, month, day).atTime(hour, 0).toInstant(zone).toEpochMilli()

    private fun day(year: Int, month: Int, day: Int): Long = LocalDate.of(year, month, day).toEpochDay()

    @Test fun computes_buy_hold_dividend_and_sell_returns_accurately() {
        val inst = DailyReturnInstrument(1L, "Acme", "ACME", usd, priceSynced = true)
        val manual = DailyReturnInstrument(2L, "Manual", "MAN", usd, priceSynced = false)
        val d0 = day(2026, 12, 1)
        val d1 = day(2026, 12, 2)
        val d2 = day(2026, 12, 3)
        val closes = listOf(
            DailyReturnClose(1L, d0, 10_000_000L), // 100.00
            DailyReturnClose(1L, d1, 10_500_000L), // 105.00
            DailyReturnClose(1L, d2, 10_400_000L), // 104.00
            DailyReturnClose(2L, d0, 10_000_000L),
            DailyReturnClose(2L, d1, 12_000_000L),
        )
        val trades = listOf(
            // Hold 10 shares from Nov 20 at $100
            DailyReturnTrade(1L, "BUY", 1_000_000_000L, 10_000_000_000L, 100_000L, 0L, ms(2026, 11, 20)),
            // Dividend $20 on Dec 2
            DailyReturnTrade(1L, "DIVIDEND", 0L, 0L, 2_000L, 0L, ms(2026, 12, 2)),
            // Sell all 10 shares on Dec 3 at $106 less $5 fee -> proceeds 1055 vs prev MV 1050 = +5
            DailyReturnTrade(1L, "SELL", 1_000_000_000L, 10_600_000_000L, 106_000L, 500L, ms(2026, 12, 3)),
        )
        val result = DailyInvestmentReturnCalculator.calculateMonth(
            fromDay = d0,
            toDay = d2,
            ledgerZone = zone,
            baseCurrency = usd,
            instruments = listOf(inst, manual),
            closes = closes,
            trades = trades,
            rateToBase = { code, _ -> if (code == "USD") BigDecimal.ONE else null },
        )
        // d0 has no prior close -> incomplete
        assertTrue(result.byDay[d0]!!.incomplete)
        assertNull(result.byDay[d0]!!.totalPnlMinor)
        // d1: (1050 - 1000) + 20 = +70.00 (7000 minor)
        assertEquals(7_000L, result.byDay[d1]!!.totalPnlMinor)
        assertFalse(result.byDay[d1]!!.incomplete)
        // d2: (0 - 1050) + 1055 = +5.00 (500 minor)
        assertEquals(500L, result.byDay[d2]!!.totalPnlMinor)
        // Month total = +75.00, incomplete because d0 lacked previous close
        assertEquals(7_500L, result.monthTotalMinor)
        assertTrue(result.monthIncomplete)
    }

    @Test fun flags_missing_fx_rate_as_incomplete_without_reporting_zero() {
        val inst = DailyReturnInstrument(1L, "US Stock", "USS", usd, priceSynced = true)
        val d0 = day(2026, 12, 1)
        val d1 = day(2026, 12, 2)
        val result = DailyInvestmentReturnCalculator.calculateMonth(
            fromDay = d1,
            toDay = d1,
            ledgerZone = zone,
            baseCurrency = cny,
            instruments = listOf(inst),
            closes = listOf(
                DailyReturnClose(1L, d0, 10_000_000L),
                DailyReturnClose(1L, d1, 10_200_000L),
            ),
            trades = listOf(
                DailyReturnTrade(1L, "BUY", 100_000_000L, 10_000_000_000L, 10_000L, 0L, ms(2026, 11, 25)),
            ),
            rateToBase = { _, _ -> null },
        )
        assertTrue(result.byDay[d1]!!.incomplete)
        val item = result.byDay[d1]!!.items.single()
        assertTrue(item.missingRate)
        // Native P&L is still computed: 1 * (102.00 - 100.00) = +2.00 USD (200 minor)
        assertEquals(200L, item.nativePnlMinor)
        assertNull(item.convertedPnlMinor)
        assertEquals(cny, result.byDay[d1]!!.summaryCurrency)
        assertNull(result.monthTotalMinor)
        assertTrue(result.monthIncomplete)
    }

    @Test fun computes_same_currency_summary_without_base_currency_and_null_for_mixed() {
        val us1 = DailyReturnInstrument(1L, "US Stock 1", "US1", usd, priceSynced = true)
        val us2 = DailyReturnInstrument(2L, "US Stock 2", "US2", usd, priceSynced = true)
        val cn1 = DailyReturnInstrument(3L, "CN Stock", "CN1", cny, priceSynced = true)
        val d0 = day(2026, 12, 1)
        val d1 = day(2026, 12, 2)
        val sameResult = DailyInvestmentReturnCalculator.calculateMonth(
            fromDay = d1,
            toDay = d1,
            ledgerZone = zone,
            baseCurrency = null,
            instruments = listOf(us1, us2),
            closes = listOf(
                DailyReturnClose(1L, d0, 10_000_000L),
                DailyReturnClose(1L, d1, 10_100_000L),
                DailyReturnClose(2L, d0, 10_000_000L),
                DailyReturnClose(2L, d1, 10_200_000L),
            ),
            trades = listOf(
                DailyReturnTrade(1L, "BUY", 100_000_000L, 10_000_000_000L, 10_000L, 0L, ms(2026, 11, 25)),
                DailyReturnTrade(2L, "BUY", 100_000_000L, 10_000_000_000L, 10_000L, 0L, ms(2026, 11, 25)),
            ),
            rateToBase = { _, _ -> null },
        )
        assertEquals(usd, sameResult.byDay[d1]!!.summaryCurrency)
        assertEquals(300L, sameResult.byDay[d1]!!.totalPnlMinor)
        assertFalse(sameResult.byDay[d1]!!.incomplete)

        val mixedResult = DailyInvestmentReturnCalculator.calculateMonth(
            fromDay = d1,
            toDay = d1,
            ledgerZone = zone,
            baseCurrency = null,
            instruments = listOf(us1, cn1),
            closes = listOf(
                DailyReturnClose(1L, d0, 10_000_000L),
                DailyReturnClose(1L, d1, 10_100_000L),
                DailyReturnClose(3L, d0, 10_000_000L),
                DailyReturnClose(3L, d1, 10_200_000L),
            ),
            trades = listOf(
                DailyReturnTrade(1L, "BUY", 100_000_000L, 10_000_000_000L, 10_000L, 0L, ms(2026, 11, 25)),
                DailyReturnTrade(3L, "BUY", 100_000_000L, 10_000_000_000L, 10_000L, 0L, ms(2026, 11, 25)),
            ),
            rateToBase = { _, _ -> null },
        )
        assertNull(mixedResult.byDay[d1]!!.summaryCurrency)
        assertNull(mixedResult.byDay[d1]!!.totalPnlMinor)
        assertEquals(100L, mixedResult.byDay[d1]!!.items.first { it.instrumentId == 1L }.nativePnlMinor)
        assertEquals(200L, mixedResult.byDay[d1]!!.items.first { it.instrumentId == 3L }.nativePnlMinor)
    }

    @Test fun computes_converted_pnl_when_base_rate_is_present() {
        val inst = DailyReturnInstrument(1L, "US Stock", "USS", usd, priceSynced = true)
        val d0 = day(2026, 12, 1)
        val d1 = day(2026, 12, 2)
        val result = DailyInvestmentReturnCalculator.calculateMonth(
            fromDay = d1,
            toDay = d1,
            ledgerZone = zone,
            baseCurrency = cny,
            instruments = listOf(inst),
            closes = listOf(
                DailyReturnClose(1L, d0, 10_000_000L),
                DailyReturnClose(1L, d1, 10_500_000L),
            ),
            trades = listOf(
                DailyReturnTrade(1L, "BUY", 100_000_000L, 10_000_000_000L, 10_000L, 0L, ms(2026, 11, 25)),
            ),
            rateToBase = { code, _ -> if (code == "USD") BigDecimal("7.2") else BigDecimal.ONE },
        )
        val item = result.byDay[d1]!!.items.single()
        assertFalse(item.missingRate)
        assertEquals(500L, item.nativePnlMinor)
        assertEquals(3_600L, item.convertedPnlMinor)
        assertEquals(3_600L, result.byDay[d1]!!.totalPnlMinor)
        assertEquals(cny, result.byDay[d1]!!.summaryCurrency)
    }
}
