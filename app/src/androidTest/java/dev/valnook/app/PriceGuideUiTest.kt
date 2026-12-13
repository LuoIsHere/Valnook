package dev.valnook.app

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.UriHandler
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import dev.valnook.designsystem.ValnookTheme
import dev.valnook.feature.prices.PriceGuideScreen
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

/** Settings -> Price data -> Guide on its own: links are caught here, so nothing reaches another site. */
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
