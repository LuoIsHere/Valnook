package dev.valnook.data.calendar

import dev.valnook.domain.calendar.CalendarDayReturn
import dev.valnook.domain.calendar.CalendarInstrumentReturn
import dev.valnook.domain.calculation.InvestmentProfitCalculator
import dev.valnook.domain.model.Currency
import java.math.BigDecimal
import java.math.MathContext
import java.math.RoundingMode
import java.time.Instant
import java.time.ZoneId

data class DailyReturnInstrument(
    val id: Long,
    val name: String,
    val symbol: String,
    val currency: Currency,
    val priceSynced: Boolean,
)

data class DailyReturnClose(
    val instrumentId: Long,
    val closeDay: Long,
    val priceE5: Long,
)

data class DailyReturnTrade(
    val instrumentId: Long,
    val direction: String,
    val quantityE8: Long,
    val executionPriceE8: Long,
    val amountMinor: Long,
    val feeMinor: Long,
    val occurredAtMs: Long,
)

data class DailyReturnsResult(
    val byDay: Map<Long, CalendarDayReturn>,
    val monthTotalMinor: Long?,
    val monthIncomplete: Boolean,
)

/**
 * Cash-flow-adjusted daily investment P&L for auto-updated instruments (`priceSynced == true`), grouped by service
 * trading day `close_day`.
 *
 * For trading day D with previous close day `prev`:
 * `dailyPnl(D) = (MV(D) - MV(prev)) - buyCost(D) + sellProceeds(D) + dividends(D)`
 * `base(D) = MV(prev) + buyCost(D)`
 *
 * Days missing either `close(D)` or `close(prev)` are flagged as incomplete rather than reported as zero.
 */
object DailyInvestmentReturnCalculator {
    private val QUANTITY_SCALE = 8
    private val PRICE_SCALE = 5
    private val BP_MULTIPLIER = BigDecimal(10_000)

    fun calculateMonth(
        fromDay: Long,
        toDay: Long,
        ledgerZone: ZoneId,
        baseCurrency: Currency?,
        instruments: List<DailyReturnInstrument>,
        closes: List<DailyReturnClose>,
        trades: List<DailyReturnTrade>,
        rateToBase: (currencyCode: String, epochDay: Long) -> BigDecimal?,
        gapDaysByInstrument: Map<Long, Set<Long>> = emptyMap(),
    ): DailyReturnsResult {
        val synced = instruments.filter { it.priceSynced }
        if (synced.isEmpty()) return DailyReturnsResult(emptyMap(), null, false)

        val closesByInst = closes.groupBy { it.instrumentId }.mapValues { (_, list) ->
            list.sortedBy { it.closeDay }.distinctBy { it.closeDay }
        }
        val tradesByInst = trades.groupBy { it.instrumentId }
        val perDayItems = sortedMapOf<Long, MutableList<CalendarInstrumentReturn>>()

        for (inst in synced) {
            val instCloses = closesByInst[inst.id].orEmpty()
            val instTrades = tradesByInst[inst.id].orEmpty().map { trade ->
                val day = Instant.ofEpochMilli(trade.occurredAtMs).atZone(ledgerZone).toLocalDate().toEpochDay()
                day to trade
            }
            val gaps = gapDaysByInstrument[inst.id].orEmpty()
            val gapInMonth = gaps.filter { it in fromDay..toDay }
            gapInMonth.forEach { day ->
                if (instCloses.none { it.closeDay == day }) {
                    perDayItems.getOrPut(day) { mutableListOf() } += missingCloseItem(inst)
                }
            }
            evaluateInstrument(inst, fromDay, toDay, instCloses, instTrades, baseCurrency, rateToBase, perDayItems)
        }

        val byDay = sortedMapOf<Long, CalendarDayReturn>()
        var monthSum = BigDecimal.ZERO
        var anyComputable = false
        var monthIncomplete = false

        for ((day, items) in perDayItems) {
            if (items.isEmpty()) continue
            var dayPnl = BigDecimal.ZERO
            var dayBase = BigDecimal.ZERO
            var dayHasValue = false
            var dayIncomplete = false
            val sameNativeCurrency = items.all { it.currency.code == items.first().currency.code }
            val summaryCurrency = baseCurrency ?: if (sameNativeCurrency) items.first().currency else null
            for (item in items) {
                val sumMinor = if (baseCurrency != null) item.convertedPnlMinor else item.nativePnlMinor
                if (item.missingClose || item.missingRate || sumMinor == null) {
                    dayIncomplete = true
                } else {
                    dayHasValue = true
                    val scale = baseCurrency?.fraction_digits ?: item.currency.fraction_digits
                    dayPnl = dayPnl.add(BigDecimal.valueOf(sumMinor, scale))
                    item.denominatorMinor?.let { dayBase = dayBase.add(BigDecimal.valueOf(it, scale)) }
                }
            }
            val dayTotalMinor = if (dayHasValue && summaryCurrency != null) {
                anyComputable = true
                monthSum = monthSum.add(dayPnl)
                toMinor(dayPnl, summaryCurrency)
            } else {
                null
            }
            if (dayIncomplete) monthIncomplete = true
            val bp = if (dayHasValue && dayBase.signum() > 0) basisPoints(dayPnl, dayBase) else null
            byDay[day] = CalendarDayReturn(
                epochDay = day,
                baseCurrency = baseCurrency,
                totalPnlMinor = dayTotalMinor,
                changeBasisPoints = bp,
                incomplete = dayIncomplete,
                items = items.sortedBy { it.symbol.ifBlank { it.name } },
                summaryCurrency = summaryCurrency,
            )
        }

        val monthTotalMinor = if (anyComputable && baseCurrency != null) {
            toMinor(monthSum, baseCurrency)
        } else {
            null
        }
        return DailyReturnsResult(byDay, monthTotalMinor, monthIncomplete)
    }

    private fun evaluateInstrument(
        inst: DailyReturnInstrument,
        fromDay: Long,
        toDay: Long,
        closes: List<DailyReturnClose>,
        tradesByDay: List<Pair<Long, DailyReturnTrade>>,
        baseCurrency: Currency?,
        rateToBase: (String, Long) -> BigDecimal?,
        out: MutableMap<Long, MutableList<CalendarInstrumentReturn>>,
    ) {
        if (closes.isEmpty()) return
        val tradesGrouped = tradesByDay.groupBy({ it.first }, { it.second })
        for (i in closes.indices) {
            val current = closes[i]
            if (current.closeDay !in fromDay..toDay) continue
            val prev = if (i > 0) closes[i - 1] else null
            if (prev == null) {
                val held = quantityAtEnd(tradesByDay, current.closeDay)
                if (held != 0L || tradesGrouped[current.closeDay].orEmpty().isNotEmpty()) {
                    out.getOrPut(current.closeDay) { mutableListOf() } += missingCloseItem(inst)
                }
                continue
            }
            val qtyPrev = quantityAtEnd(tradesByDay, prev.closeDay)
            val qtyEnd = quantityAtEnd(tradesByDay, current.closeDay)
            val dayTrades = tradesByDay.filter { it.first > prev.closeDay && it.first <= current.closeDay }.map { it.second }
            if (qtyPrev == 0L && qtyEnd == 0L && dayTrades.isEmpty()) continue
            val (buyCost, sellProceeds, dividends) = cashFlows(dayTrades, inst.currency)
            val mvPrev = BigDecimal.valueOf(qtyPrev, QUANTITY_SCALE)
                .multiply(BigDecimal.valueOf(prev.priceE5, PRICE_SCALE))
            val mvEnd = BigDecimal.valueOf(qtyEnd, QUANTITY_SCALE)
                .multiply(BigDecimal.valueOf(current.priceE5, PRICE_SCALE))
            val pnl = mvEnd.subtract(mvPrev).subtract(buyCost).add(sellProceeds).add(dividends)
            val base = mvPrev.add(buyCost)
            val bp = if (base.signum() > 0) basisPoints(pnl, base) else null
            val nativePnl = toMinor(pnl, inst.currency)
            val rate = when {
                baseCurrency == null -> null
                baseCurrency.code == inst.currency.code -> BigDecimal.ONE
                else -> rateToBase(inst.currency.code, current.closeDay)
            }
            val missingRate = baseCurrency != null && rate == null
            val convertedPnl = when {
                baseCurrency == null -> null
                baseCurrency.code == inst.currency.code -> nativePnl
                rate != null -> toMinor(pnl.multiply(rate), baseCurrency)
                else -> null
            }
            val denominator = when {
                baseCurrency != null && rate != null -> toMinor(base.multiply(rate), baseCurrency)
                baseCurrency == null -> toMinor(base, inst.currency)
                else -> null
            }
            out.getOrPut(current.closeDay) { mutableListOf() } += CalendarInstrumentReturn(
                instrumentId = inst.id,
                name = inst.name,
                symbol = inst.symbol,
                currency = inst.currency,
                nativePnlMinor = nativePnl,
                convertedPnlMinor = convertedPnl,
                denominatorMinor = denominator,
                changeBasisPoints = bp,
                missingClose = false,
                missingRate = missingRate,
            )
        }
    }

    private fun quantityAtEnd(trades: List<Pair<Long, DailyReturnTrade>>, endDay: Long): Long {
        var qty = 0L
        for ((day, trade) in trades) {
            if (day > endDay) break
            when (trade.direction) {
                "BUY" -> qty += trade.quantityE8
                "SELL" -> qty -= trade.quantityE8
            }
        }
        return qty
    }

    private fun cashFlows(trades: List<DailyReturnTrade>, currency: Currency): Triple<BigDecimal, BigDecimal, BigDecimal> {
        var buyCost = BigDecimal.ZERO
        var sellProceeds = BigDecimal.ZERO
        var dividends = BigDecimal.ZERO
        val digits = currency.fraction_digits
        for (trade in trades) {
            val amount = BigDecimal.valueOf(trade.amountMinor, digits)
            val fee = BigDecimal.valueOf(trade.feeMinor, digits)
            when (trade.direction) {
                "BUY" -> buyCost = buyCost.add(
                    InvestmentProfitCalculator.buyNotional(trade.quantityE8, trade.executionPriceE8),
                ).add(fee)
                "SELL" -> sellProceeds = sellProceeds.add(amount.subtract(fee))
                "DIVIDEND" -> dividends = dividends.add(amount)
            }
        }
        return Triple(buyCost, sellProceeds, dividends)
    }

    private fun missingCloseItem(inst: DailyReturnInstrument) = CalendarInstrumentReturn(
        instrumentId = inst.id,
        name = inst.name,
        symbol = inst.symbol,
        currency = inst.currency,
        nativePnlMinor = null,
        convertedPnlMinor = null,
        denominatorMinor = null,
        changeBasisPoints = null,
        missingClose = true,
        missingRate = false,
    )

    private fun toMinor(value: BigDecimal, currency: Currency): Long =
        value.movePointRight(currency.fraction_digits).setScale(0, RoundingMode.HALF_UP).longValueExact()

    private fun basisPoints(pnl: BigDecimal, base: BigDecimal): Int =
        pnl.multiply(BP_MULTIPLIER).divide(base, MathContext.DECIMAL128)
            .setScale(0, RoundingMode.HALF_UP).toInt()
}
