package dev.valnook.feature.settings

import org.junit.Assert.assertEquals
import org.junit.Test

class GlassValueTextTest {
    @Test fun values_read_with_their_decimals_rounded_half_up() {
        assertEquals("16", fixed(0.16f * 100f, 0))
        assertEquals("2.5", fixed(2.5f, 1))
        assertEquals("1.08", fixed(1.08f, 2))
        assertEquals("0.63", fixed(0.625f, 2))
        assertEquals("0.40", fixed(0.4f, 2))
        assertEquals("3000", fixed(3000f, 0))
        assertEquals("0.0", fixed(0f, 1))
    }
}
