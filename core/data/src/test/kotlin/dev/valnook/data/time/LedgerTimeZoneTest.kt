package dev.valnook.data.time

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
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
}
