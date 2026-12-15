package dev.valnook.app

import android.graphics.Bitmap
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.lifecycle.ViewModelStore
import androidx.test.platform.app.InstrumentationRegistry
import dev.valnook.core.designsystem.R as DesignR
import dev.valnook.designsystem.ValnookTheme
import dev.valnook.designsystem.dayRangeTexts
import dev.valnook.designsystem.shortDayText
import dev.valnook.domain.quote.QuoteAccount
import dev.valnook.domain.quote.QuoteFetchResult
import dev.valnook.domain.quote.QuoteGap
import dev.valnook.domain.quote.QuoteGapFill
import dev.valnook.domain.quote.QuoteProviderId
import dev.valnook.domain.quote.QuoteSync
import dev.valnook.domain.quote.QuoteSyncStatus
import dev.valnook.domain.quote.UnavailableQuoteSync
import dev.valnook.feature.prices.QuoteGapPrompt
import dev.valnook.feature.prices.QuoteGapViewModel
import dev.valnook.feature.prices.R as PricesR
import java.time.LocalDate
import java.util.Collections
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test

/**
 * The question about weekdays the daily update may have missed: each instrument and its days, filling from EODHD
 * after confirming the calls, ignoring, and what shows without an EODHD key. The price data service is a recording
 * fake, so nothing goes online.
 */
class QuoteGapDialogUiTest {
    @get:Rule val rule = createComposeRule()
    private val store = ViewModelStore()
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val locale = context.resources.configuration.locales[0]
    private var model by mutableStateOf<QuoteGapViewModel?>(null)
    private var started = false

    private class Sync(keys: Set<QuoteProviderId>) : QuoteSync by UnavailableQuoteSync {
        val status = MutableStateFlow(QuoteSyncStatus(available = true, savedKeys = keys))
        val calls: MutableList<String> = Collections.synchronizedList(mutableListOf())
        var result = QuoteFetchResult(2, MONDAY, MONDAY + 1, false)
        val gaps = MutableStateFlow(listOf(
            QuoteGap(listOf(1), 10, "Example index fund", listOf(MONDAY, MONDAY + 1), "SPY.US"),
            QuoteGap(listOf(2, 3), 11, "Example growth fund", WEEKDAYS, null)))
        override fun observeStatus() = status
        override fun observeGaps() = gaps
        override suspend fun account(): QuoteAccount {
            calls += "account"
            return QuoteAccount(paid = false, usedToday = 4, dailyLimit = 20, extraLeft = 100)
        }
        override suspend fun fillGaps(ids: List<Long>): QuoteGapFill {
            calls += "fill:$ids"
            gaps.value = gaps.value.filter { gap -> gap.ids.none { it in ids } }
            return QuoteGapFill(1, 0, result)
        }
        override suspend fun ignoreGaps(ids: List<Long>) {
            calls += "ignore:$ids"
            gaps.value = emptyList()
        }
    }

    @After fun close() { rule.runOnIdle { store.clear() } }

    /** A new opening of the app: a new question for [sync]'s gaps. */
    private fun show(sync: Sync) {
        rule.runOnUiThread { store.put("gaps", QuoteGapViewModel(sync).also { model = it }) }
        if (!started) {
            started = true
            rule.setContent {
                ValnookTheme {
                    Box(Modifier.fillMaxSize()) {
                        Text("Any page")
                        model?.let { key(it) { QuoteGapPrompt(it) } }
                    }
                }
            }
        }
        rule.waitUntil(5_000) { rule.onAllNodesWithTag("quote-gap-dialog").fetchSemanticsNodes().isNotEmpty() }
    }

    private fun text(res: Int, vararg args: Any) = context.getString(res, *args)
    private fun shown(tag: String) = rule.onNodeWithTag(tag, useUnmergedTree = true)
    private fun waitFor(tag: String) =
        rule.waitUntil(5_000) { rule.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty() }

    @Test fun each_instrument_and_its_days_are_listed_and_filled_after_confirming() {
        val sync = Sync(QuoteProviderId.entries.toSet())
        show(sync)
        rule.onNodeWithText(text(PricesR.string.prices_gap_title)).assertExists()
        // Two days are listed; a longer run is given as its first and last day.
        shown("quote-gap-days-10").assertTextEquals(listOf(MONDAY, MONDAY + 1)
            .joinToString(text(PricesR.string.prices_gap_separator)) { shortDayText(it, locale) })
        val (from, to) = dayRangeTexts(WEEKDAYS.first(), WEEKDAYS.last(), locale)
        shown("quote-gap-days-11").assertTextEquals(
            context.resources.getQuantityString(PricesR.plurals.prices_gap_range, WEEKDAYS.size, WEEKDAYS.size, from, to))
        // One instrument has no EODHD code, so one call fills the other.
        shown("quote-gap-note").assertTextEquals(text(PricesR.string.prices_gap_no_code))
        rule.onNodeWithTag("quote-gap-fill").performClick()
        waitFor("eodhd-confirm")
        rule.onNodeWithTag("eodhd-confirm-text", useUnmergedTree = true)
            .assertTextContains(context.resources.getQuantityString(DesignR.plurals.quote_eodhd_calls_needed, 1, 1), substring = true)
            .assertTextContains("16", substring = true)
            .assertTextContains(text(DesignR.string.quote_eodhd_calls_extra, 100), substring = true)
            .assertTextContains(text(PricesR.string.prices_gap_detail), substring = true)
        rule.onNodeWithTag("eodhd-confirm-ok").performClick()
        waitFor("quote-result")
        assertEquals(listOf("account", "fill:[1]"), sync.calls.toList())
        rule.onNodeWithTag("quote-result-text", useUnmergedTree = true).assertTextContains(
            context.resources.getQuantityString(DesignR.plurals.quote_eodhd_saved, 2, 2, shortDayText(MONDAY, locale),
                shortDayText(MONDAY + 1, locale)))
        rule.onNodeWithTag("quote-result-ok").performClick()
        // The gaps left are asked about the next time the app opens, not again now.
        rule.onAllNodesWithTag("quote-gap-dialog").assertCountEquals(0)
        rule.onAllNodesWithTag("quote-result").assertCountEquals(0)
    }

    @Test fun without_an_eodhd_key_the_days_can_only_be_ignored_or_left() {
        val sync = Sync(setOf(QuoteProviderId.FINNHUB))
        show(sync)
        shown("quote-gap-note").assertTextEquals(text(PricesR.string.prices_gap_needs_key))
        rule.onAllNodesWithTag("quote-gap-fill").assertCountEquals(0)
        rule.onNodeWithTag("quote-gap-ignore").performClick()
        rule.waitForIdle()
        rule.onAllNodesWithTag("quote-gap-dialog").assertCountEquals(0)
        rule.waitUntil(5_000) { sync.calls.isNotEmpty() }
        assertEquals(listOf("ignore:[1, 2, 3]"), sync.calls.toList())
    }

    @Test fun later_asks_nothing_now_and_days_eodhd_has_no_close_for_were_holidays() {
        val sync = Sync(QuoteProviderId.entries.toSet()).apply { result = QuoteFetchResult(0, null, null, false) }
        show(sync)
        rule.onNodeWithTag("quote-gap-later").performClick()
        rule.waitForIdle()
        rule.onAllNodesWithTag("quote-gap-dialog").assertCountEquals(0)
        assertTrue(sync.calls.isEmpty())
        // Opened again, a fill that finds no close for those days says the market was closed.
        show(sync)
        rule.onNodeWithTag("quote-gap-fill").performClick()
        waitFor("eodhd-confirm")
        rule.onNodeWithTag("eodhd-confirm-ok").performClick()
        waitFor("quote-result")
        shown("quote-result-text").assertTextEquals(text(PricesR.string.prices_gap_holidays))
    }

    /** Pictures of the question, its confirmation and a result, for looking at by hand. */
    @Test fun screenshots() {
        assumeTrue(TestShots.enabled)
        val sync = Sync(QuoteProviderId.entries.toSet())
        show(sync)
        capture("question")
        rule.onNodeWithTag("quote-gap-fill").performClick()
        waitFor("eodhd-confirm")
        capture("confirm")
        rule.onNodeWithTag("eodhd-confirm-ok").performClick()
        waitFor("quote-result")
        capture("result")
        rule.onNodeWithTag("quote-result-ok").performClick()
        show(Sync(setOf(QuoteProviderId.FINNHUB)))
        capture("no-key")
    }

    private fun capture(name: String) {
        rule.waitForIdle()
        // Idle compose is not yet a drawn frame on screen; the screen grab needs the frame to have reached the display.
        Thread.sleep(SHOT_SETTLE_MS)
        val bitmap = InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot() ?: return
        val folder = java.io.File(context.getExternalFilesDir(null), "shots").apply { mkdirs() }
        java.io.File(folder, "quote-gap-$name.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        bitmap.recycle()
    }

    private companion object {
        const val SHOT_SETTLE_MS = 600L
        val MONDAY: Long = LocalDate.of(2026, 10, 5).toEpochDay()
        /** Seven weekdays, a Wednesday to the next week's Thursday, the weekend left out. */
        val WEEKDAYS: List<Long> = (LocalDate.of(2026, 9, 30).toEpochDay()..LocalDate.of(2026, 10, 8).toEpochDay())
            .filter { LocalDate.ofEpochDay(it).dayOfWeek.value <= 5 }
    }
}
