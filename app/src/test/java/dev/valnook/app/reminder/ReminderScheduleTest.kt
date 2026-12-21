package dev.valnook.app.reminder

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZonedDateTime

class ReminderScheduleTest {
    @Test fun next_trigger_picks_today_when_future_and_tomorrow_when_past() {
        val shanghai = ZoneId.of("Asia/Shanghai")
        val before = ZonedDateTime.of(2026, 12, 22, 8, 30, 0, 0, shanghai).toInstant().toEpochMilli()
        val expectedToday = ZonedDateTime.of(2026, 12, 22, 9, 0, 0, 0, shanghai).toInstant().toEpochMilli()
        assertEquals(expectedToday, ReminderAlarmScheduler.nextTriggerUtcMs(before, shanghai, 9 * 60))

        val after = ZonedDateTime.of(2026, 12, 22, 9, 0, 0, 0, shanghai).toInstant().toEpochMilli()
        val expectedTomorrow = ZonedDateTime.of(2026, 12, 23, 9, 0, 0, 0, shanghai).toInstant().toEpochMilli()
        assertEquals(expectedTomorrow, ReminderAlarmScheduler.nextTriggerUtcMs(after, shanghai, 9 * 60))
    }

    @Test fun next_trigger_respects_dst_transition_in_ledger_zone() {
        val ny = ZoneId.of("America/New_York")
        // 2026-11-01 is fall-back Sunday (25-hour day): 09:00 EST after fallback is UTC-5.
        val before = ZonedDateTime.of(2026, 11, 1, 1, 0, 0, 0, ny).toInstant().toEpochMilli()
        val expected = ZonedDateTime.of(2026, 11, 1, 9, 0, 0, 0, ny).toInstant().toEpochMilli()
        assertEquals(expected, ReminderAlarmScheduler.nextTriggerUtcMs(before, ny, 9 * 60))
        val actual = Instant.ofEpochMilli(ReminderAlarmScheduler.nextTriggerUtcMs(before, ny, 9 * 60)).atZone(ny)
        assertEquals(9, actual.hour)
        assertEquals(0, actual.minute)
    }

    @Test fun catch_up_triggers_only_after_scheduled_time_when_unchecked() {
        val zone = ZoneId.of("Asia/Shanghai")
        val today = LocalDate.of(2026, 12, 22).toEpochDay()
        val before = ZonedDateTime.of(2026, 12, 22, 8, 59, 0, 0, zone).toInstant().toEpochMilli()
        val after = ZonedDateTime.of(2026, 12, 22, 9, 15, 0, 0, zone).toInstant().toEpochMilli()
        assertFalse(ReminderAlarmScheduler.shouldCatchUpToday(before, zone, 9 * 60, null))
        assertTrue(ReminderAlarmScheduler.shouldCatchUpToday(after, zone, 9 * 60, null))
        assertTrue(ReminderAlarmScheduler.shouldCatchUpToday(after, zone, 9 * 60, today - 1))
        assertFalse(ReminderAlarmScheduler.shouldCatchUpToday(after, zone, 9 * 60, today))
    }

    @Test fun prune_sent_entries_retains_60_days() {
        val today = 20_440L
        val entries = mapOf(
            "keep-exact" to (today - 60L),
            "keep-recent" to (today - 5L),
            "drop-old" to (today - 61L),
        )
        assertEquals(
            setOf("keep-exact", "keep-recent"),
            DeviceReminderPreferences.pruneSentEntries(entries, today).keys,
        )
    }
}
