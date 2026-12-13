package dev.valnook.domain

import dev.valnook.domain.calculation.PriceRange
import dev.valnook.domain.calculation.PriceSummary
import dev.valnook.domain.calculation.PriceTrend
import dev.valnook.domain.calculation.PriceWindow
import dev.valnook.domain.model.InstrumentPricePoint
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDateTime
import java.time.ZoneId

class PriceTrendTest {
    private val zone = ZoneId.of("Asia/Hong_Kong")
    private fun at(day: Int, time: String) = LocalDateTime.parse("2026-10-%02dT%s".format(day, time)).atZone(zone).toInstant().toEpochMilli()
    private fun p(day: Int, time: String, price: Long) = InstrumentPricePoint(at(day, time), price)

    @Test fun several_updates_on_one_day_keep_only_the_last() {
        val prices = listOf(p(3, "21:00", 130), p(3, "15:00", 120), p(3, "09:30", 110), p(2, "16:00", 100), p(2, "10:00", 90))
        assertEquals(listOf(p(3, "21:00", 130), p(2, "16:00", 100)), PriceTrend.lastOfEachDay(prices, zone, 30))
    }

    @Test fun updates_at_one_moment_keep_the_newest_record() {
        // Newest first, so the later record at the same moment comes first.
        val prices = listOf(p(3, "12:00", 125), p(3, "12:00", 120))
        assertEquals(listOf(p(3, "12:00", 125)), PriceTrend.lastOfEachDay(prices, zone, 30))
    }

    @Test fun the_day_is_the_local_one() {
        // 23:59 and 00:01 local are two days, though both fall on one UTC day.
        val prices = listOf(p(4, "00:01", 120), p(3, "23:59", 110), p(3, "07:00", 100))
        assertEquals(listOf(p(4, "00:01", 120), p(3, "23:59", 110)), PriceTrend.lastOfEachDay(prices, zone, 30))
        // In UTC the first two share 3 October; the 07:00 update is 2 October there.
        val utc = PriceTrend.lastOfEachDay(prices, ZoneId.of("UTC"), 30)
        assertEquals(listOf(p(4, "00:01", 120), p(3, "07:00", 100)), utc)
    }

    @Test fun the_limit_counts_days_not_updates() {
        val prices = (10 downTo 1).flatMap { day -> listOf(p(day, "18:00", day * 10L + 1), p(day, "09:00", day * 10L)) }
        val trend = PriceTrend.lastOfEachDay(prices, zone, 3)
        assertEquals(listOf(p(10, "18:00", 101), p(9, "18:00", 91), p(8, "18:00", 81)), trend)
        assertEquals(emptyList<InstrumentPricePoint>(), PriceTrend.lastOfEachDay(prices, zone, 0))
        assertEquals(emptyList<InstrumentPricePoint>(), PriceTrend.lastOfEachDay(emptyList(), zone, 30))
    }

    private val day = 86_400_000L
    private val now = 1_800_000_000_000L
    /** One point per day, [daysAgo] oldest first, priced by its index. */
    private fun daily(vararg daysAgo: Int) = daysAgo.sortedDescending().mapIndexed { index, ago ->
        InstrumentPricePoint(now - ago * day, 100L + index) }

    @Test fun a_range_keeps_the_points_from_its_start_on() {
        val points = daily(400, 200, 60, 30, 29, 1, 0)
        val month = PriceTrend.window(points, PriceRange.ONE_MONTH, now)
        assertEquals(PriceRange.ONE_MONTH, month.range)
        // Exactly 30 days back is inside; 60 days back is not.
        assertEquals(points.takeLast(4), month.points)
        assertEquals(points.drop(1), PriceTrend.window(points, PriceRange.ONE_YEAR, now).points)
        assertEquals(PriceWindow(PriceRange.ALL, points), PriceTrend.window(points, PriceRange.ALL, now))
    }

    @Test fun a_range_with_fewer_than_two_points_shows_everything() {
        val points = daily(400, 200, 0)
        assertEquals(PriceWindow(PriceRange.ALL, points), PriceTrend.window(points, PriceRange.ONE_MONTH, now))
        assertEquals(PriceRange.ONE_YEAR, PriceTrend.window(points, PriceRange.ONE_YEAR, now).range)
        val one = daily(3)
        assertEquals(PriceWindow(PriceRange.ALL, one), PriceTrend.window(one, PriceRange.THREE_YEARS, now))
        assertEquals(PriceWindow(PriceRange.ALL, emptyList()), PriceTrend.window(emptyList(), PriceRange.ONE_MONTH, now))
    }

    @Test fun points_at_the_range_start_moment_all_count() {
        val start = now - 30 * day
        val points = listOf(InstrumentPricePoint(start - day, 1), InstrumentPricePoint(start, 2), InstrumentPricePoint(start, 3),
            InstrumentPricePoint(start, 4), InstrumentPricePoint(now, 5))
        assertEquals(points.drop(1), PriceTrend.window(points, PriceRange.ONE_MONTH, now).points)
    }

    @Test fun points_after_now_stay_in_the_range() {
        val points = daily(10, 0) + InstrumentPricePoint(now + 2 * day, 999)
        assertEquals(points, PriceTrend.window(points, PriceRange.ONE_MONTH, now).points)
    }

    @Test fun sampling_keeps_both_ends_and_both_extremes() {
        // A long gentle rise with one spike and one dip that even spacing would step over.
        val points = (0 until 5_000).map { InstrumentPricePoint(it * day, 1_000L + it) }.toMutableList()
        points[1_234] = InstrumentPricePoint(1_234 * day, 99_999)
        points[3_333] = InstrumentPricePoint(3_333 * day, 1)
        val sampled = PriceTrend.sample(points)
        assertTrue(sampled.size <= PriceTrend.MAX_DRAWN_POINTS)
        assertTrue(sampled.size >= PriceTrend.MAX_DRAWN_POINTS - 2)
        assertEquals(points.first(), sampled.first())
        assertEquals(points.last(), sampled.last())
        assertTrue(points[1_234] in sampled)
        assertTrue(points[3_333] in sampled)
        assertEquals(sampled.sortedBy { it.atMs }, sampled)
    }

    @Test fun sampling_leaves_short_trends_alone() {
        val points = daily(*IntArray(PriceTrend.MAX_DRAWN_POINTS) { it })
        assertEquals(points, PriceTrend.sample(points))
        assertEquals(emptyList<InstrumentPricePoint>(), PriceTrend.sample(emptyList()))
    }

    @Test fun the_summary_reads_the_ends_and_extremes() {
        val points = listOf(InstrumentPricePoint(1, 120), InstrumentPricePoint(2, 90), InstrumentPricePoint(3, 150),
            InstrumentPricePoint(4, 90), InstrumentPricePoint(5, 110))
        assertEquals(PriceSummary(points[0], points[4], points[2], points[1]), PriceTrend.summary(points))
        assertEquals(null, PriceTrend.summary(emptyList()))
    }
}
