package dev.valnook.domain.model

import dev.valnook.domain.time.CivilDate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RecurringScheduleTest {
    private fun day(y: Long, m: Int, d: Int): Long = CivilDate(y, m, d).epochDay()

    @Test fun monthly_clamps_31st_without_drifting_in_later_months() {
        val rule = RepeatRule(RepeatUnit.MONTH, every = 1, anchorEpochDay = day(2026, 1, 31))
        val dates = RecurringSchedule.upcoming(rule, 0, 5).map { CivilDate.of(it.epochDay) }
        assertEquals(
            listOf(
                CivilDate(2026, 1, 31),
                CivilDate(2026, 2, 28),
                CivilDate(2026, 3, 31),
                CivilDate(2026, 4, 30),
                CivilDate(2026, 5, 31),
            ),
            dates,
        )
    }

    @Test fun monthly_last_day_follows_every_month_end_including_leap_year() {
        val rule = RepeatRule(RepeatUnit.MONTH, every = 1, anchorEpochDay = day(2024, 1, 15), monthEnd = true)
        val dates = RecurringSchedule.upcoming(rule, 0, 4).map { CivilDate.of(it.epochDay) }
        assertEquals(
            listOf(
                CivilDate(2024, 1, 31),
                CivilDate(2024, 2, 29),
                CivilDate(2024, 3, 31),
                CivilDate(2024, 4, 30),
            ),
            dates,
        )
    }

    @Test fun yearly_feb_29_falls_on_feb_28_in_common_years_and_returns_in_leap_year() {
        val rule = RepeatRule(RepeatUnit.YEAR, every = 1, anchorEpochDay = day(2024, 2, 29))
        val dates = RecurringSchedule.upcoming(rule, 0, 5).map { CivilDate.of(it.epochDay) }
        assertEquals(
            listOf(
                CivilDate(2024, 2, 29),
                CivilDate(2025, 2, 28),
                CivilDate(2026, 2, 28),
                CivilDate(2027, 2, 28),
                CivilDate(2028, 2, 29),
            ),
            dates,
        )
    }

    @Test fun biweekly_and_quarterly_intervals() {
        val biweekly = RepeatRule(RepeatUnit.WEEK, every = 2, anchorEpochDay = day(2026, 1, 5))
        assertEquals(
            listOf(day(2026, 1, 5), day(2026, 1, 19), day(2026, 2, 2)),
            RecurringSchedule.upcoming(biweekly, 0, 3).map { it.epochDay },
        )
        val quarterly = RepeatRule(RepeatUnit.MONTH, every = 3, anchorEpochDay = day(2026, 1, 31))
        assertEquals(
            listOf(day(2026, 1, 31), day(2026, 4, 30), day(2026, 7, 31), day(2026, 10, 31)),
            RecurringSchedule.upcoming(quarterly, 0, 4).map { it.epochDay },
        )
    }

    @Test fun end_count_and_end_date_and_skip_semantics() {
        val countRule = RepeatRule(RepeatUnit.MONTH, every = 1, anchorEpochDay = day(2026, 1, 10), endCount = 3)
        assertEquals(3, RecurringSchedule.upcoming(countRule, 0, 10).size)
        // Skipping occurrence 1 leaves only occurrence 2.
        assertEquals(listOf(RecurringOccurrence(2, day(2026, 3, 10))), RecurringSchedule.upcoming(countRule, 2, 5))
        assertNull(RecurringSchedule.occurrenceAt(countRule, 3))

        val endDateRule = RepeatRule(
            RepeatUnit.DAY, every = 5, anchorEpochDay = day(2026, 1, 1), endEpochDay = day(2026, 1, 12),
        )
        assertEquals(
            listOf(day(2026, 1, 1), day(2026, 1, 6), day(2026, 1, 11)),
            RecurringSchedule.upcoming(endDateRule, 0, 10).map { it.epochDay },
        )
        assertNull(RecurringSchedule.firstOnOrAfter(endDateRule, 0, day(2026, 1, 13)))
    }

    @Test fun first_on_or_after_and_count_before_handle_far_past_anchor() {
        val rule = RepeatRule(RepeatUnit.MONTH, every = 1, anchorEpochDay = day(2016, 1, 15))
        val today = day(2026, 12, 20)
        val first = RecurringSchedule.firstOnOrAfter(rule, 0, today)
        assertEquals(RecurringOccurrence(132, day(2027, 1, 15)), first)
        assertEquals(132, RecurringSchedule.countBefore(rule, 0, today))
        assertEquals(132, RecurringSchedule.countOnOrBefore(rule, 0, today))
        assertEquals(1, RecurringSchedule.countOnOrBefore(rule, 131, today))
    }

    @Test fun monthly_ratio_and_validation() {
        assertEquals(365L to 12L, RecurringSchedule.monthlyRatio(RepeatRule(RepeatUnit.DAY, 1, 0)))
        assertEquals(52L to 24L, RecurringSchedule.monthlyRatio(RepeatRule(RepeatUnit.WEEK, 2, 0)))
        assertEquals(1L to 3L, RecurringSchedule.monthlyRatio(RepeatRule(RepeatUnit.MONTH, 3, 0)))
        assertEquals(1L to 12L, RecurringSchedule.monthlyRatio(RepeatRule(RepeatUnit.YEAR, 1, 0)))

        val badBoth = RepeatRule(RepeatUnit.MONTH, 1, day(2026, 1, 1), endEpochDay = day(2026, 2, 1), endCount = 2)
        assertTrue(runCatching { RecurringBillRules.validateRule(badBoth) }.isFailure)
        val badMonthEnd = RepeatRule(RepeatUnit.WEEK, 1, day(2026, 1, 1), monthEnd = true)
        assertTrue(runCatching { RecurringBillRules.validateRule(badMonthEnd) }.isFailure)
    }
}
