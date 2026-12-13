package dev.valnook.data.quote

import dev.valnook.domain.quote.QuoteProviderId.EODHD
import dev.valnook.domain.quote.QuoteProviderId.FINNHUB
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class QuoteKeysTextTest {
    private fun decode(text: String) = QuoteKeysText.decode(text.toByteArray(Charsets.UTF_8))

    @Test fun keys_are_written_one_per_line_in_a_fixed_order_and_read_back() {
        val keys = mapOf(FINNHUB to "TEST-ONLY-f", EODHD to "TEST-ONLY.e")
        val text = QuoteKeysText.encode(keys).toString(Charsets.UTF_8)
        assertEquals("EODHD=TEST-ONLY.e\nFINNHUB=TEST-ONLY-f\n", text)
        assertEquals(keys, decode(text))
        assertEquals(mapOf(FINNHUB to "TEST-ONLY-f"), decode("FINNHUB=TEST-ONLY-f\n"))
        // A key may hold '=' itself; only the first one splits.
        assertEquals(mapOf(EODHD to "a=b"), decode("EODHD=a=b\n"))
    }

    @Test fun anything_else_is_refused_whole() {
        listOf("", "\n", "EODHD=x", "EODHD=\n", "OTHER=x\n", "EODHD=x\nEODHD=y\n", "EODHD=x y\n", "eodhd=x\n",
            "EODHD=x\n\n").forEach { assertNull(it, decode(it)) }
        assertNull(QuoteKeysText.decode(byteArrayOf(0xC3.toByte(), 0x28)))
    }
}
