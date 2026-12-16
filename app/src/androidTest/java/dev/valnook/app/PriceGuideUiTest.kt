package dev.valnook.app

import android.content.Context
import android.text.format.DateFormat
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.UriHandler
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.platform.app.InstrumentationRegistry
import dev.valnook.designsystem.ValnookTheme
import dev.valnook.designsystem.clockFormatter
import dev.valnook.feature.prices.PriceGuideScreen
import dev.valnook.feature.prices.R as PricesR
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.ZonedDateTime
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

/**
 * 00:00 UTC, when EODHD's free calls start again, as this device's clock shows it: worked out here rather than by the
 * screens' own helper, so a fixed hour or a wrong zone would show.
 */
internal fun eodhdResetOnThisDevice(context: Context): String =
    ZonedDateTime.of(LocalDate.now(ZoneOffset.UTC), LocalTime.MIDNIGHT, ZoneOffset.UTC).withZoneSameInstant(ZoneId.systemDefault())
        .format(clockFormatter(context.resources.configuration.locales[0], DateFormat.is24HourFormat(context)))

/** Settings -> Automatic price updates -> Quick start on its own: links are caught here, so nothing reaches another site. */
class PriceGuideUiTest {
    @get:Rule val rule = createComposeRule()
    private val opened = mutableListOf<String>()
    private var done = 0

    private fun show() = rule.setContent {
        ValnookTheme(dark_theme = false) {
            CompositionLocalProvider(LocalUriHandler provides object : UriHandler {
                override fun openUri(uri: String) { opened += uri }
            }) { PriceGuideScreen(onDone = { done++ }) }
        }
    }

    private fun next() {
        rule.onNodeWithTag("price-guide-next").performClick()
        rule.waitForIdle()
    }

    @Test fun four_pages_with_both_sign_up_links_and_done_at_the_end() {
        show()
        rule.onNodeWithTag("price-guide-step").assertTextEquals("1 / 4")
        rule.onNodeWithTag("price-guide-previous").assertIsNotEnabled()
        next()
        // The free calls' reset is named on this device's clock.
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        rule.onNodeWithText(context.getString(PricesR.string.prices_guide_eodhd_free, eodhdResetOnThisDevice(context)))
            .assertExists()
        rule.onNodeWithTag("price-guide-link-eodhd").assertTextContains("eodhd.com", substring = true)
            .performScrollTo().performClick()
        next()
        rule.onNodeWithTag("price-guide-link-finnhub").assertTextContains("finnhub.io", substring = true)
            .performScrollTo().performClick()
        assertEquals(listOf("https://eodhd.com/", "https://finnhub.io/"), opened)
        next()
        rule.onNodeWithTag("price-guide-step").assertTextEquals("4 / 4")
        rule.onNodeWithTag("price-guide-next").assertIsNotEnabled()
        rule.onNodeWithTag("price-guide-done").performScrollTo().performClick()
        assertEquals(1, done)
    }
}
