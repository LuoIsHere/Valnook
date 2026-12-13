package dev.valnook.domain.calculation

import dev.valnook.domain.model.InstrumentPricePoint
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

/** What an instrument's price trend draws: one price a day, so several updates on one day never stack up. */
object PriceTrend {
    /**
     * The last price of each of the latest [days] days that have one, newest first. [newestFirst] must already be
     * ordered newest first, records at one moment newest record first, so the first price seen for a day is its last.
     */
    fun lastOfEachDay(newestFirst: List<InstrumentPricePoint>, zone: ZoneId, days: Int): List<InstrumentPricePoint> {
        if (days <= 0) return emptyList()
        val kept = ArrayList<InstrumentPricePoint>(minOf(days, newestFirst.size))
        var lastDay: LocalDate? = null
        for (point in newestFirst) {
            val day = Instant.ofEpochMilli(point.atMs).atZone(zone).toLocalDate()
            if (day == lastDay) continue
            if (kept.size == days) break
            kept += point
            lastDay = day
        }
        return kept
    }

    /** The most points a trend draws; longer spans are thinned by [sample]. */
    const val MAX_DRAWN_POINTS = 200

    private const val DAY_MS = 86_400_000L

    /**
     * The points of [oldestFirst] in [range] counted back from [nowMs], and the range they really cover. A range with
     * fewer than two points says nothing about a trend, so it gives way to [PriceRange.ALL]. Points after [nowMs]
     * (a clock set back) stay in.
     */
    fun window(oldestFirst: List<InstrumentPricePoint>, range: PriceRange, nowMs: Long): PriceWindow {
        val days = range.days ?: return PriceWindow(PriceRange.ALL, oldestFirst)
        val from = nowMs - days * DAY_MS
        // Sorted by time, so the first point inside the range is found by binary search, not by a scan.
        val start = oldestFirst.binarySearchBy(from) { it.atMs }.let { if (it < 0) -it - 1 else firstAt(oldestFirst, it) }
        val inside = oldestFirst.subList(start, oldestFirst.size)
        return if (inside.size >= 2) PriceWindow(range, inside) else PriceWindow(PriceRange.ALL, oldestFirst)
    }

    /** binarySearch may land on any of several points at one moment; the window starts at the first of them. */
    private fun firstAt(points: List<InstrumentPricePoint>, found: Int): Int {
        var index = found
        while (index > 0 && points[index - 1].atMs == points[found].atMs) index--
        return index
    }

    /**
     * At most [max] of [oldestFirst], still oldest first: evenly spread, always with the first and the last, and with
     * the highest and lowest prices so thinning never flattens a peak or a dip. Fewer points come back as they are.
     */
    fun sample(oldestFirst: List<InstrumentPricePoint>, max: Int = MAX_DRAWN_POINTS): List<InstrumentPricePoint> {
        require(max >= 4) { "room for the ends and the extremes" }
        val size = oldestFirst.size
        if (size <= max) return oldestFirst
        val keep = BooleanArray(size)
        // Two places are left for the highest and the lowest price.
        val spread = max - 2
        for (step in 0 until spread) keep[((step.toLong() * (size - 1)) / (spread - 1)).toInt()] = true
        keep[oldestFirst.indices.maxBy { oldestFirst[it].priceE5 }] = true
        keep[oldestFirst.indices.minBy { oldestFirst[it].priceE5 }] = true
        return oldestFirst.filterIndexed { index, _ -> keep[index] }
    }

    /** First, last, highest and lowest of [oldestFirst]; null when there are none. Ties go to the earliest. */
    fun summary(oldestFirst: List<InstrumentPricePoint>): PriceSummary? {
        if (oldestFirst.isEmpty()) return null
        return PriceSummary(oldestFirst.first(), oldestFirst.last(), oldestFirst.maxBy { it.priceE5 },
            oldestFirst.minBy { it.priceE5 })
    }
}

/** How far back an instrument's price trend reaches. [days] is null for every recorded price. */
enum class PriceRange(val days: Int?) { ONE_MONTH(30), THREE_MONTHS(91), ONE_YEAR(365), THREE_YEARS(1096), ALL(null) }

/** The points a trend shows, oldest first, and the range they cover after any fall back to [PriceRange.ALL]. */
data class PriceWindow(val range: PriceRange, val points: List<InstrumentPricePoint>)

/** What the trend is read out as instead of every point. */
data class PriceSummary(val first: InstrumentPricePoint, val last: InstrumentPricePoint, val high: InstrumentPricePoint,
    val low: InstrumentPricePoint)
