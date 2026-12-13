package dev.valnook.designsystem

import org.junit.Assert.assertEquals
import org.junit.Test
import java.time.LocalDate
import java.time.ZoneId
import java.util.Locale

class DateTextsTest {
    private val shanghai = ZoneId.of("Asia/Shanghai")
    private val newYork = ZoneId.of("America/New_York")

    @Test fun a_moment_falls_on_the_day_of_the_given_zone() {
        // 2026-12-11 21:00 UTC: the 12th in Shanghai, still the 11th in New York.
        val atMs = 1_797_022_800_000L
        assertEquals(LocalDate.of(2026, 12, 12), dayOf(atMs, shanghai))
        assertEquals(LocalDate.of(2026, 12, 11), dayOf(atMs, newYork))
    }

    @Test fun the_month_day_text_follows_the_pattern_and_language() {
        val day = LocalDate.of(2026, 10, 3)
        // The patterns Android gives for "MMMd" in these two languages.
        assertEquals("10月3日", monthDayText(day, Locale.SIMPLIFIED_CHINESE, "M月d日"))
        assertEquals("Oct 3", monthDayText(day, Locale.ENGLISH, "MMM d"))
    }
}
