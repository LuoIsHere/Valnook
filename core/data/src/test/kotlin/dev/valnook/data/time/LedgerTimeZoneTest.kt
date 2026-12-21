package dev.valnook.data.time

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.util.TimeZone

class LedgerTimeZoneTest {
    @Test fun ledger_clock_keeps_its_zone_when_jvm_default_changes() {
        val previous = TimeZone.getDefault()
        try {
            val holder = LedgerZone(ZoneId.of("Asia/Shanghai"))
            val clock = LedgerClock({ holder.current }, { 1_700_000_000_000L })
            TimeZone.setDefault(TimeZone.getTimeZone("America/New_York"))
            assertEquals(ZoneId.of("Asia/Shanghai"), clock.zone)
            assertEquals(1_700_000_000_000L, clock.millis())

            holder.update(ZoneId.of("Asia/Tokyo"))
            assertEquals(ZoneId.of("Asia/Tokyo"), clock.zone)
        } finally {
            TimeZone.setDefault(previous)
        }
    }

    @Test fun resolve_zone_handles_blank_valid_and_unknown_ids() {
        val (valid, validOk) = resolveZoneId("Asia/Shanghai")
        assertTrue(validOk)
        assertEquals(ZoneId.of("Asia/Shanghai"), valid)

        val (blank, blankOk) = resolveZoneId("")
        assertTrue(blankOk)
        assertEquals(deviceZoneId(), blank)

        val (unknown, unknownOk) = resolveZoneId("Mars/Olympus_Mons")
        assertFalse(unknownOk)
        assertEquals(deviceZoneId(), unknown)
    }

    @Test fun dst_gap_overlap_and_no_midnight_zones_behave_deterministically() {
        val ny = ZoneId.of("America/New_York")
        // Spring forward gap: 2026-03-08 02:30 does not exist; java.time pushes forward to 03:30 EDT.
        val gap = LocalDateTime.of(2026, 3, 8, 2, 30).atZone(ny)
        assertEquals(3, gap.hour)
        assertEquals(30, gap.minute)
        assertEquals(-4 * 3600, gap.offset.totalSeconds)

        // Fall back overlap: 2026-11-01 01:30 occurs twice (EDT then EST); default picks earlier offset (-04:00).
        val overlap = LocalDateTime.of(2026, 11, 1, 1, 30).atZone(ny)
        assertEquals(-4 * 3600, overlap.offset.totalSeconds)
        val laterOverlap = overlap.withLaterOffsetAtOverlap()
        assertEquals(-5 * 3600, laterOverlap.offset.totalSeconds)
        assertEquals(3_600_000L, laterOverlap.toInstant().toEpochMilli() - overlap.toInstant().toEpochMilli())

        // No midnight: America/Sao_Paulo on 2018-11-04 jumped from 00:00 directly to 01:00.
        val sp = ZoneId.of("America/Sao_Paulo")
        val spStart = LocalDate.of(2018, 11, 4).atStartOfDay(sp)
        assertEquals(1, spStart.hour)
        assertEquals(0, spStart.minute)
    }

    @Test fun half_hour_quarter_hour_and_two_day_spread_zones() {
        val instant = Instant.parse("2026-06-01T10:30:00Z")
        val kolkata = instant.atZone(ZoneId.of("Asia/Kolkata"))
        assertEquals(16, kolkata.hour)
        assertEquals(0, kolkata.minute)

        val kathmandu = instant.atZone(ZoneId.of("Asia/Kathmandu"))
        assertEquals(16, kathmandu.hour)
        assertEquals(15, kathmandu.minute)

        // Australia/Lord_Howe DST shift is only 30 minutes (UTC+10:30 winter vs UTC+11:00 summer).
        val lh = ZoneId.of("Australia/Lord_Howe")
        assertEquals(10 * 3600 + 30 * 60, lh.rules.getOffset(Instant.parse("2026-07-01T00:00:00Z")).totalSeconds)
        assertEquals(11 * 3600, lh.rules.getOffset(Instant.parse("2026-01-01T00:00:00Z")).totalSeconds)

        // Same UTC instant spans two calendar dates between +14 and -11.
        val edge = Instant.parse("2026-06-01T10:30:00Z")
        assertEquals(LocalDate.of(2026, 6, 2), edge.atZone(ZoneId.of("Pacific/Kiritimati")).toLocalDate())
        assertEquals(LocalDate.of(2026, 5, 31), edge.atZone(ZoneId.of("Pacific/Pago_Pago")).toLocalDate())
    }
}
