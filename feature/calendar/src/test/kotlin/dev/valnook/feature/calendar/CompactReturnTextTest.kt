package dev.valnook.feature.calendar

import dev.valnook.domain.model.Currency
import org.junit.Assert.assertEquals
import org.junit.Test

class CompactReturnTextTest {
    @Test fun scales_by_currency_fraction_digits() {
        assertEquals("+123", compactReturnText(12_345L, Currency.of("CNY")))
        assertEquals("+123", compactReturnText(123L, Currency.of("JPY")))
        assertEquals("-1.5k", compactReturnText(-1_500L, Currency.of("JPY")))
        assertEquals("+123", compactReturnText(123_456L, Currency.of("KWD")))
        assertEquals("+125k", compactReturnText(12_500_000L, Currency.of("USD")))
    }
}
