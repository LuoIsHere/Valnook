package dev.valnook.app

import android.content.Context
import android.content.res.Configuration
import android.graphics.Bitmap
import android.os.LocaleList
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.unit.dp
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModelStore
import androidx.test.platform.app.InstrumentationRegistry
import dagger.hilt.android.testing.HiltAndroidRule
import dagger.hilt.android.testing.HiltAndroidTest
import dev.valnook.app.di.AppSessionManager
import dev.valnook.core.designsystem.R as DesignR
import dev.valnook.data.database.QuoteLocalStateEntity
import dev.valnook.data.database.ValnookDatabase
import dev.valnook.designsystem.LocalPageTopBarHeight
import dev.valnook.designsystem.ValnookTheme
import dev.valnook.designsystem.shortDateText
import dev.valnook.domain.model.Direction
import dev.valnook.domain.money.DecimalRules as R
import dev.valnook.domain.quote.InstrumentQuoteLink
import dev.valnook.domain.quote.QuoteAccount
import dev.valnook.domain.quote.QuoteFetchResult
import dev.valnook.domain.quote.QuoteGap
import dev.valnook.domain.quote.QuoteProviderId
import dev.valnook.domain.quote.QuoteSync
import dev.valnook.domain.quote.QuoteSyncError
import dev.valnook.domain.quote.QuoteSyncStatus
import dev.valnook.domain.quote.InstrumentQuoteStatus
import dev.valnook.domain.quote.QuotedClose
import dev.valnook.domain.quote.UnavailableQuoteSync
import dev.valnook.domain.repository.*
import dev.valnook.feature.investments.AccountInvestments
import dev.valnook.feature.investments.InstrumentDetail
import dev.valnook.feature.investments.InstrumentDetailViewModel
import dev.valnook.feature.investments.InstrumentLibrary
import dev.valnook.feature.investments.InstrumentLibraryViewModel
import dev.valnook.feature.investments.InvestmentHome
import dev.valnook.feature.investments.PortfolioViewModel
import dev.valnook.feature.investments.TradeForm
import dev.valnook.feature.investments.TradeFormMode
import dev.valnook.feature.investments.TradeFormViewModel
import dev.valnook.feature.investments.R as InvestR
import java.time.LocalDate
import java.util.Locale
import java.util.UUID
import javax.inject.Inject
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test

/**
 * An instrument linked to the price services, as the pages show it: the close's day and service, the price sources
 * card, getting the past closes, and the services named under charts and holdings. The data is real; the price data
 * service is a recording fake, so nothing goes online.
 */
@HiltAndroidTest
class InstrumentQuoteDisplayUiTest {
    @get:Rule(order = 0) val hilt = HiltAndroidRule(this)
    @get:Rule(order = 1) val rule = createAndroidComposeRule<ComponentActivity>()
    @Inject lateinit var sessions: AppSessionManager
    @Inject lateinit var database: ValnookDatabase
    private val store = ViewModelStore()
    private val graph get() = sessions.session.value.graph
    private val zh = Locale.SIMPLIFIED_CHINESE
    private var settings = 0
    private var instrument = 0L
    private var account = 0L
    private var position = 0L
    /** The data's own today: the test clock is fixed, and the trend's ranges end there. */
    private val today get() = LocalDate.now(graph.clock).toEpochDay()

    private class Sync(initial: QuoteSyncStatus) : QuoteSync by UnavailableQuoteSync {
        val status = MutableStateFlow(initial)
        val calls = mutableListOf<String>()
        var result = QuoteFetchResult(0, null, null, false)
        override fun observeStatus() = status
        override suspend fun account(): QuoteAccount {
            calls += "account"
            return QuoteAccount(paid = false, usedToday = 4, dailyLimit = 20, extraLeft = 100)
        }
        override suspend fun fetchHistory(instrumentId: Long): QuoteFetchResult {
            calls += "history:$instrumentId"
            return result
        }
        val gaps = MutableStateFlow<List<QuoteGap>>(emptyList())
        override fun observeGaps() = gaps
    }

    @Before fun prepare() { hilt.inject(); rule.useAppWindow(); rule.waitForIdle(); seed() }
    @After fun close() { rule.runOnUiThread { store.clear() } }

    private fun id() = UUID.randomUUID().toString()
    private val zhContext: Context by lazy {
        val target = InstrumentationRegistry.getInstrumentation().targetContext
        target.createConfigurationContext(Configuration(target.resources.configuration).apply { setLocales(LocaleList(zh)) })
    }
    private fun text(res: Int, vararg args: Any) = zhContext.getString(res, *args)

    /**
     * A US fund held in one account, linked to both services: EODHD closes two months back, then Finnhub's for the last
     * two days, which replace the price typed when it was added.
     */
    private fun seed() = runBlocking {
        val commands = graph.commands
        database.quotes().saveLocalState(QuoteLocalStateEntity(auto_enabled = true))
        val type = commands.execute(SaveAssetType(id(), null, "ETF")).id
        account = commands.execute(SaveAccount(id(), null, null, "Broker", "", emptyList())).id
        instrument = commands.execute(SaveInstrument(id(), null, null, "Example index fund", "SPY", type, "USD", 50_000_000)).id
        position = commands.execute(CreateInvestmentPosition(id(), account, instrument)).id
        commands.execute(RecordInvestmentTrade(id(), position, Direction.BUY, R.parse_e8("2"), R.parse_e8("480"),
            graph.clock.millis() - 30L * 86_400_000, false))
        fun revision() = runBlocking { graph.instruments.observeInstrument(instrument).first()!!.revision }
        commands.execute(SetInstrumentQuoteLink(id(), instrument, revision(), InstrumentQuoteLink("SPY.US", "SPY", true)))
        commands.execute(ApplyQuotedCloses(id(), instrument, revision(), QuoteProviderId.EODHD,
            listOf(QuotedClose(today - 60, 49_000_000), QuotedClose(today - 59, 49_500_000), QuotedClose(today - 58, 49_800_000))))
        commands.execute(ApplyQuotedCloses(id(), instrument, revision(), QuoteProviderId.FINNHUB,
            listOf(QuotedClose(today - 2, 50_010_000), QuotedClose(today - 1, 50_125_000)), replaceFrom = today - 2))
    }

    private fun page(content: @Composable () -> Unit) = rule.runOnUiThread {
        rule.activity.setContent {
            val config = Configuration(LocalConfiguration.current).apply { setLocales(LocaleList(zh)) }
            val context = LocalContext.current.createConfigurationContext(config)
            CompositionLocalProvider(LocalContext provides context, LocalConfiguration provides config,
                LocalResources provides context.resources, LocalPageTopBarHeight provides 56.dp) {
                ValnookTheme { Surface(Modifier.fillMaxSize()) {
                    Box(Modifier.padding(top = 56.dp).width(360.dp).height(720.dp)) { content() }
                } }
            }
        }
    }

    private fun showDetail(sync: Sync) {
        rule.runOnUiThread {
            val vm = InstrumentDetailViewModel(instrument, graph.overview, graph.investments, graph.instruments,
                SavedStateHandle(), graph.clock, graph.commands, quotes = sync)
            store.put("detail", vm)
        }
        page {
            InstrumentDetail(store["detail"] as InstrumentDetailViewModel, null, {}, { _, _, _ -> }, { _, _ -> }, { _, _ -> },
                onPriceSources = { settings++ })
        }
        rule.waitUntil(10_000) { rule.onAllNodesWithTag("instrument-summary").fetchSemanticsNodes().isNotEmpty() }
        rule.waitForIdle()
    }

    /** The day the pages show for the current close: its stored start, in the ledger time zone as they read it. */
    private fun closeDay() = shortDateText(runBlocking { graph.instruments.observeInstrument(instrument).first()!! }
        .priceUpdatedAtMs, zh, graph.clock.zone)

    private fun scrollTo(tag: String) = rule.onNodeWithTag("instrument-detail-list").performScrollToNode(hasTestTag(tag))

    private fun status(tag: String = "instrument-quote-status") = rule.onNodeWithTag(tag, useUnmergedTree = true)

    @Test fun a_daily_updated_instrument_shows_its_close_and_why_it_is_not_updating() {
        val sync = Sync(QuoteSyncStatus(available = true, savedKeys = QuoteProviderId.entries.toSet(),
            autoEnabled = true, instruments = mapOf(instrument to InstrumentQuoteStatus(today - 1,
                System.currentTimeMillis(), null))))
        showDetail(sync)
        // Set by Finnhub, not by hand: no update button, and the header names the day and the service.
        rule.onNodeWithTag("instrument-price-update").assertDoesNotExist()
        rule.onNodeWithTag("instrument-header-line", useUnmergedTree = true)
            .assertTextEquals(text(InvestR.string.instrument_price_close_daily, closeDay(), "Finnhub"))
        // A year's range holds closes from both services, named inside the chart's lower right corner.
        rule.onNodeWithTag("instrument-trend-source").assertTextEquals("Price data from EODHD, Finnhub")
        val chart = rule.onNodeWithTag("instrument-price-trend").fetchSemanticsNode().boundsInRoot
        val line = rule.onNodeWithTag("instrument-trend-source").fetchSemanticsNode().boundsInRoot
        assertTrue("$line in $chart", line.right <= chart.right && line.bottom <= chart.bottom &&
            line.left > chart.center.x - line.width / 2 && line.top > chart.center.y)
        scrollTo("instrument-quote")
        rule.onNodeWithTag("instrument-quote-codes", useUnmergedTree = true).assertTextEquals("Finnhub SPY · EODHD SPY.US")
        status().assertTextEquals(text(InvestR.string.instrument_quote_auto))
        rule.onNodeWithTag("instrument-quote-checked", useUnmergedTree = true).assertExists()
        rule.onNodeWithTag("instrument-quote-last", useUnmergedTree = true)
            .assertTextEquals(text(InvestR.string.instrument_quote_last, closeDay(), "Finnhub"))
        rule.onNodeWithTag("instrument-quote-next", useUnmergedTree = true).assertExists()
        rule.onNodeWithTag("instrument-quote-settings").assertDoesNotExist()
        // Each reason the price is not moving.
        rule.runOnIdle { sync.status.update { it.copy(autoEnabled = false) } }
        status().assertTextEquals(text(InvestR.string.instrument_quote_manual))
        rule.onNodeWithTag("instrument-quote-settings").assertDoesNotExist()
        rule.onNodeWithTag("instrument-quote-next", useUnmergedTree = true).assertDoesNotExist()
        rule.runOnIdle { sync.status.update { it.copy(autoEnabled = true, savedKeys = setOf(QuoteProviderId.EODHD)) } }
        status().assertTextEquals(text(InvestR.string.instrument_quote_no_key))
        rule.runOnIdle { sync.status.update { it.copy(savedKeys = QuoteProviderId.entries.toSet(),
            instruments = mapOf(instrument to InstrumentQuoteStatus(today - 1, System.currentTimeMillis(), QuoteSyncError.NOT_FOUND))) } }
        status().assertTextEquals(text(InvestR.string.instrument_quote_failed, text(DesignR.string.quote_error_not_found)))
        // The whole update stopped, which this instrument's own record does not say.
        rule.runOnIdle { sync.status.update { it.copy(lastError = QuoteSyncError.NETWORK, instruments = emptyMap()) } }
        status().assertTextEquals(text(InvestR.string.instrument_quote_run_failed, text(DesignR.string.quote_error_network)))
        // Days missed lead to the settings, where they can be filled in.
        rule.runOnIdle {
            sync.status.update { it.copy(lastError = null) }
            sync.gaps.value = listOf(QuoteGap(listOf(1), instrument, "Example index fund", listOf(today - 4, today - 3), "SPY.US"))
        }
        rule.waitForIdle()
        rule.onNodeWithTag("instrument-quote-missing", useUnmergedTree = true)
            .assertTextEquals(zhContext.resources.getQuantityString(InvestR.plurals.instrument_quote_missing, 2, 2))
        scrollTo("instrument-quote-settings")
        rule.onNodeWithTag("instrument-quote-settings").performClick()
        rule.runOnIdle { assertEquals(1, settings) }
        // A month back holds only Finnhub's close.
        rule.onNodeWithTag("instrument-detail-list").performScrollToNode(hasTestTag("instrument-trend-range"))
        rule.onNodeWithTag("instrument-trend-range-ONE_MONTH").performClick()
        rule.waitForIdle()
        rule.onNodeWithTag("instrument-trend-source").assertTextEquals("Price data from Finnhub")
    }

    @Test fun getting_past_closes_shows_the_calls_left_before_spending_one() {
        val sync = Sync(QuoteSyncStatus(available = true, savedKeys = QuoteProviderId.entries.toSet(), autoEnabled = true))
        sync.result = QuoteFetchResult(2, today - 3, today - 2, truncated = false)
        showDetail(sync)
        scrollTo("instrument-quote")
        rule.onNodeWithTag("instrument-history").performClick()
        rule.waitUntil(5_000) { rule.onAllNodesWithTag("eodhd-confirm").fetchSemanticsNodes().isNotEmpty() }
        // One call; 16 daily and 100 bonus calls left.
        rule.onNodeWithTag("eodhd-confirm-text", useUnmergedTree = true)
            .assertTextContains(zhContext.resources.getQuantityString(DesignR.plurals.quote_eodhd_calls_needed, 1, 1),
                substring = true)
            .assertTextContains("16", substring = true)
            .assertTextContains(text(DesignR.string.quote_eodhd_calls_extra, 100), substring = true)
        rule.onNodeWithTag("eodhd-confirm-cancel").performClick()
        rule.waitForIdle()
        assertEquals(listOf("account"), sync.calls)
        rule.onNodeWithTag("instrument-history").performClick()
        rule.waitUntil(5_000) { rule.onAllNodesWithTag("eodhd-confirm").fetchSemanticsNodes().isNotEmpty() }
        rule.onNodeWithTag("eodhd-confirm-ok").performClick()
        rule.waitUntil(5_000) { rule.onAllNodesWithTag("quote-result").fetchSemanticsNodes().isNotEmpty() }
        assertEquals(listOf("account", "account", "history:$instrument"), sync.calls)
        rule.onNodeWithTag("quote-result-text", useUnmergedTree = true).assertTextContains("2", substring = true)
        rule.onNodeWithTag("quote-result-ok").performClick()
        rule.waitForIdle()
        rule.onNodeWithTag("quote-result").assertDoesNotExist()
        // A request from before the page was opened again is still out.
        rule.runOnIdle { sync.status.update { it.copy(fetching = setOf(instrument)) } }
        rule.onNodeWithTag("instrument-history").assertIsNotEnabled()
        rule.onNodeWithTag("instrument-history-progress", useUnmergedTree = true)
            .assertTextEquals(text(InvestR.string.instrument_history_running))
        // Without an EODHD key the button stays, but cannot be used.
        rule.runOnIdle { sync.status.update { it.copy(savedKeys = setOf(QuoteProviderId.FINNHUB), fetching = emptySet()) } }
        rule.onNodeWithTag("instrument-history").assertIsNotEnabled()
        rule.onNodeWithTag("instrument-history-needs-key", useUnmergedTree = true).assertExists()
    }

    @Test fun the_library_the_trade_form_and_the_holdings_name_the_close() {
        // Library: per unit, with the close's day.
        rule.runOnUiThread { store.put("library", InstrumentLibraryViewModel(graph.overview, graph.investments)) }
        page { InstrumentLibrary(store["library"] as InstrumentLibraryViewModel, {}) }
        // The row is one button, so its lines are found in the unmerged tree.
        rule.waitUntil(10_000) {
            rule.onAllNodesWithTag("library-unit-$instrument", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
        }
        rule.onNodeWithTag("library-unit-$instrument", useUnmergedTree = true).assertTextEquals(text(InvestR.string.instrument_per_unit_close, closeDay()))
        // A new buy shows the last close and cannot set the price.
        rule.runOnUiThread {
            store.put("trade", TradeFormViewModel(account, TradeFormMode.CREATE, instrument, position, null, Direction.BUY,
                graph.investments, graph.instruments, graph.cash, graph.commands, graph.clock, SavedStateHandle()))
        }
        page { TradeForm(store["trade"] as TradeFormViewModel, {}) }
        rule.waitUntil(10_000) { rule.onAllNodesWithTag("trade-last-close").fetchSemanticsNodes().isNotEmpty() }
        rule.onNodeWithTag("trade-last-close").assertTextEquals(text(InvestR.string.trade_last_close, "501.25", closeDay()))
        rule.onNodeWithTag("trade-set-current-price").assertDoesNotExist()
        rule.onNodeWithTag("trade-price-synced").assertTextEquals(text(InvestR.string.trade_price_synced))
        // The account's holdings name the service of their current prices.
        rule.runOnUiThread { store.put("portfolio", PortfolioViewModel(graph.overview)) }
        page { AccountInvestments(store["portfolio"] as PortfolioViewModel, account, false, {}, {}, {}) }
        rule.waitUntil(10_000) { rule.onAllNodesWithTag("account-investments-sources").fetchSemanticsNodes().isNotEmpty() }
        rule.onNodeWithTag("account-investments-sources").assertTextEquals("Price data from Finnhub")
    }

    @Test fun holdings_name_the_services_with_a_key_and_those_their_prices_came_from() {
        val sync = Sync(QuoteSyncStatus(available = true, savedKeys = QuoteProviderId.entries.toSet()))
        rule.runOnUiThread { store.put("portfolio", PortfolioViewModel(graph.overview, sync)) }
        val vm = store["portfolio"] as PortfolioViewModel
        fun source(tag: String, expected: String) {
            rule.waitUntil(10_000) { rule.onAllNodes(hasTestTag(tag) and hasTextExactly(expected)).fetchSemanticsNodes().isNotEmpty() }
        }
        // The only price is Finnhub's, and EODHD is set up as well.
        page { InvestmentHome(vm, {}, trend = {}, onRealized = {}) { _, _ -> } }
        source("investment-home-sources", "Price data from EODHD, Finnhub")
        page { AccountInvestments(vm, account, false, {}, {}, {}) }
        source("account-investments-sources", "Price data from EODHD, Finnhub")
        // With Finnhub's key gone its price is still shown, so it is still named.
        sync.status.update { it.copy(savedKeys = setOf(QuoteProviderId.EODHD)) }
        rule.waitForIdle()
        source("account-investments-sources", "Price data from EODHD, Finnhub")
        sync.status.update { it.copy(savedKeys = emptySet()) }
        source("account-investments-sources", "Price data from Finnhub")
        // Typed by hand, no service is named, whatever keys there are.
        sync.status.update { it.copy(savedKeys = QuoteProviderId.entries.toSet()) }
        source("account-investments-sources", "Price data from EODHD, Finnhub")
        runBlocking {
            database.quotes().saveLocalState(QuoteLocalStateEntity(auto_enabled = false))
            val revision = graph.instruments.observeInstrument(instrument).first()!!.revision
            graph.commands.execute(UpdateInstrumentPrices(id(), listOf(InstrumentPriceChange(instrument, revision, 60_000_000))))
        }
        rule.waitUntil(10_000) { rule.onAllNodesWithTag("account-investments-sources").fetchSemanticsNodes().isEmpty() }
        page { InvestmentHome(vm, {}, trend = {}, onRealized = {}) { _, _ -> } }
        rule.waitUntil(10_000) { rule.onAllNodesWithText("Broker").fetchSemanticsNodes().isNotEmpty() }
        rule.onNodeWithTag("investment-home-sources").assertDoesNotExist()
    }

    /** Pictures of the header, the trend and the price sources card, for looking at by hand. */
    @Test fun screenshots() {
        assumeTrue(TestShots.enabled)
        val sync = Sync(QuoteSyncStatus(available = true, savedKeys = QuoteProviderId.entries.toSet(),
            autoEnabled = true, instruments = mapOf(instrument to InstrumentQuoteStatus(today - 1,
                System.currentTimeMillis(), null))))
        showDetail(sync)
        capture("top")
        rule.runOnIdle {
            sync.gaps.value = listOf(QuoteGap(listOf(1), instrument, "Example index fund", listOf(today - 4, today - 3), "SPY.US"))
        }
        scrollTo("instrument-quote")
        capture("card")
        rule.runOnIdle { sync.status.update { it.copy(savedKeys = setOf(QuoteProviderId.FINNHUB), autoEnabled = false) } }
        capture("off")
    }

    private fun capture(name: String) {
        rule.waitForIdle()
        // Idle compose is not yet a drawn frame on screen; the screen grab needs the frame to have reached the display.
        Thread.sleep(SHOT_SETTLE_MS)
        val bitmap = InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot() ?: return
        // The app's own external folder, which adb can read back without test services.
        val folder = java.io.File(rule.activity.getExternalFilesDir(null), "shots").apply { mkdirs() }
        java.io.File(folder, "quote-display-$name.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        bitmap.recycle()
    }

    private companion object {
        const val SHOT_SETTLE_MS = 600L
    }
}
