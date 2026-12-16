package dev.valnook.app

import android.content.Context
import android.content.res.Configuration
import android.graphics.Bitmap
import android.os.LocaleList
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.semantics.SemanticsProperties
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
import dev.valnook.designsystem.LocalPageTopBarHeight
import dev.valnook.designsystem.ValnookTheme
import dev.valnook.designsystem.shortDayText
import dev.valnook.domain.model.Currency
import dev.valnook.domain.quote.FinnhubQuote
import dev.valnook.domain.quote.InstrumentQuoteLink
import dev.valnook.domain.quote.QuoteAccount
import dev.valnook.domain.quote.QuoteProviderId
import dev.valnook.domain.quote.QuoteSearchResult
import dev.valnook.domain.quote.QuoteSync
import dev.valnook.domain.quote.QuoteSyncError
import dev.valnook.domain.quote.QuoteSyncException
import dev.valnook.domain.quote.QuoteSyncStatus
import dev.valnook.domain.quote.QuotedClose
import dev.valnook.domain.quote.UnavailableQuoteSync
import dev.valnook.domain.repository.*
import dev.valnook.feature.investments.InstrumentEditSaveAction
import dev.valnook.feature.investments.InstrumentEditScreen
import dev.valnook.feature.investments.InstrumentEditToolbarState
import dev.valnook.feature.investments.InstrumentEditViewModel
import dev.valnook.feature.investments.R as InvestR
import java.time.LocalDate
import java.util.Collections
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
 * Linking an instrument to the price services from its editor: each key combination, the free Finnhub search, the
 * EODHD searches confirmed first, the checks against what is recorded, and saving the link. The data is real; the price
 * data service is a recording fake, so nothing goes online.
 */
@HiltAndroidTest
class InstrumentQuoteLinkUiTest {
    @get:Rule(order = 0) val hilt = HiltAndroidRule(this)
    @get:Rule(order = 1) val rule = createAndroidComposeRule<ComponentActivity>()
    @Inject lateinit var sessions: AppSessionManager
    private val store = ViewModelStore()
    private val graph get() = sessions.session.value.graph
    private val zh = Locale.SIMPLIFIED_CHINESE
    private var type = 0L
    @Volatile private var closed = false

    private class Sync(keys: Set<QuoteProviderId>) : QuoteSync by UnavailableQuoteSync {
        val status = MutableStateFlow(QuoteSyncStatus(available = true, savedKeys = keys, autoEnabled = true))
        val calls: MutableList<String> = Collections.synchronizedList(mutableListOf())
        /** Null when the account cannot be read, so the calls left are unknown. */
        var account: QuoteAccount? = QuoteAccount(paid = false, usedToday = 4, dailyLimit = 20, extraLeft = 100)
        var finnhub = listOf(US_FUND, US_GROWTH)
        var eodhd = listOf(A_SHARE)
        override fun observeStatus() = status
        override suspend fun account(): QuoteAccount {
            calls += "account"
            return account ?: throw QuoteSyncException(QuoteSyncError.SERVICE)
        }
        override suspend fun searchFinnhub(query: String): List<QuoteSearchResult> { calls += "finnhub:$query"; return finnhub }
        override suspend fun searchEodhd(query: String): List<QuoteSearchResult> { calls += "eodhd:$query"; return eodhd }
        override suspend fun finnhubQuote(symbol: String): FinnhubQuote {
            calls += "quote:$symbol"
            return FinnhubQuote(68_125_000, CLOSE_DAY * 86_400 + 72_000)
        }
        override suspend fun startDaily(instrumentId: Long): QuoteSyncError? {
            calls += "daily"
            return null
        }
    }

    @Before fun prepare() {
        hilt.inject(); rule.useAppWindow(); rule.waitForIdle()
        type = runBlocking { graph.commands.execute(SaveAssetType(id(), null, "ETF")).id }
    }
    @After fun close() { rule.runOnUiThread { store.clear() } }

    private fun id() = UUID.randomUUID().toString()
    private val zhContext: Context by lazy {
        val target = InstrumentationRegistry.getInstrumentation().targetContext
        target.createConfigurationContext(Configuration(target.resources.configuration).apply { setLocales(LocaleList(zh)) })
    }
    private fun text(res: Int, vararg args: Any) = zhContext.getString(res, *args)

    private fun instrument(name: String, symbol: String, currency: String, priceE5: Long,
        link: InstrumentQuoteLink? = null): Long = runBlocking {
        val commands = graph.commands
        val id = commands.execute(SaveInstrument(id(), null, null, name, symbol, type, currency, priceE5)).id
        if (link != null) commands.execute(SetInstrumentQuoteLink(id(), id, stored(id).revision, link))
        id
    }

    private fun stored(id: Long) = runBlocking { graph.instruments.observeInstrument(id).first()!! }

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

    /** The editor with its title bar's save action above it, as the navigation shows them. */
    private fun open(instrumentId: Long?, sync: Sync): InstrumentEditViewModel {
        closed = false
        rule.runOnUiThread {
            store.put("edit", InstrumentEditViewModel(instrumentId, graph.instruments, graph.investments, graph.commands,
                SavedStateHandle(), sync))
        }
        val vm = store["edit"] as InstrumentEditViewModel
        page {
            var toolbar by remember { mutableStateOf<InstrumentEditToolbarState?>(null) }
            Column {
                InstrumentEditSaveAction(toolbar)
                InstrumentEditScreen(vm, { closed = true }) { toolbar = it }
            }
        }
        rule.waitUntil(10_000) { rule.onAllNodesWithTag("instrument-edit-price").fetchSemanticsNodes().isNotEmpty() }
        rule.waitForIdle()
        return vm
    }

    /** The text box inside a labelled field; a disabled one has no text action, so it is found by its text. */
    private fun input(tag: String) =
        rule.onNode(SemanticsMatcher.keyIsDefined(SemanticsProperties.EditableText) and hasAnyAncestor(hasTestTag(tag)))
    private fun node(tag: String) = rule.onNodeWithTag(tag).performScrollTo()
    private fun waitFor(tag: String) =
        rule.waitUntil(5_000) { rule.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty() }
    private fun confirmText() = rule.onNodeWithTag("eodhd-confirm-text", useUnmergedTree = true)
    private fun oneCall() = zhContext.resources.getQuantityString(DesignR.plurals.quote_eodhd_calls_needed, 1, 1)

    /** Ends typing, so the keyboard closing does not move what is tapped next. */
    private fun finishInput() {
        val focused = rule.onAllNodes(isFocused() and hasSetTextAction())
        if (focused.fetchSemanticsNodes().isNotEmpty()) focused[0].performImeAction()
        rule.waitForIdle()
    }

    private fun save() {
        finishInput()
        rule.onNodeWithTag("instrument-edit-save").assertIsEnabled().performClick()
    }

    @Test fun a_new_instrument_is_found_at_finnhub_filled_in_and_linked() {
        val sync = Sync(QuoteProviderId.entries.toSet())
        val vm = open(null, sync)
        rule.runOnIdle { vm.update { it.copy(typeId = type) } }
        node("instrument-quote-on").performClick()
        input("instrument-quote-code").performTextReplacement("spy")
        finishInput()
        node("instrument-quote-search-finnhub").performClick()
        waitFor("instrument-quote-result-1")
        assertEquals(listOf("finnhub:spy"), sync.calls.toList())
        // Searching EODHD as well costs a call, so it is confirmed with the calls left: 16 daily and 100 bonus.
        node("instrument-quote-search-eodhd").performClick()
        waitFor("eodhd-confirm")
        confirmText().assertTextContains(oneCall(), substring = true).assertTextContains("16", substring = true)
            .assertTextContains(text(DesignR.string.quote_eodhd_calls_extra, 100), substring = true)
            .assertTextContains(text(InvestR.string.instrument_quote_search_detail, "spy"), substring = true)
        rule.onNodeWithTag("eodhd-confirm-cancel").performClick()
        rule.waitForIdle()
        assertEquals(listOf("finnhub:spy", "account"), sync.calls.toList())
        // Chosen: Finnhub's quote is the close shown, and the new instrument takes its name, code, currency and price.
        node("instrument-quote-result-0").performClick()
        rule.waitUntil(5_000) { "quote:SPY" in sync.calls }
        node("instrument-quote-close").assertTextEquals(text(InvestR.string.trade_last_close, "681.25", shortDayText(CLOSE_DAY, zh)))
        rule.runOnIdle {
            val form = vm.state.value
            assertEquals(listOf(US_FUND.name, "SPY", "USD", "681.25"), listOf(form.name, form.symbol, form.currency.code, form.priceInput))
        }
        rule.onNodeWithTag("instrument-quote-price-far").assertDoesNotExist()
        // The price was filled in from that close, so there is none of the user's to compare.
        rule.onNodeWithTag("instrument-quote-your-price").assertDoesNotExist()
        // Daily updates hand the price to Finnhub, which is said before saving; nothing was typed to replace.
        rule.onNodeWithTag("instrument-quote-overwrite").assertDoesNotExist()
        node("instrument-quote-auto").assertIsEnabled().performClick()
        node("instrument-quote-overwrite").assertTextEquals(text(InvestR.string.instrument_quote_overwrite))
        rule.onNodeWithTag("instrument-quote-overwrite-typed").assertDoesNotExist()
        save()
        rule.waitUntil(10_000) { closed }
        val saved = stored(vm.submission.value.result!!.id)
        assertEquals(InstrumentQuoteLink("SPY.US", "SPY", true, "USD"), saved.quoteLink)
        assertEquals(68_125_000L, saved.currentPriceE5)
        assertEquals("daily", sync.calls.last())
    }

    @Test fun with_only_eodhd_every_search_is_confirmed_and_the_currency_must_match() {
        val sync = Sync(setOf(QuoteProviderId.EODHD)).apply { account = null }
        val id = instrument("Example A share", "600519.SH", "HKD", 100_000_000)
        val vm = open(id, sync)
        node("instrument-quote-on").performClick()
        rule.runOnIdle { assertEquals("600519", vm.quote.state.value.query) }
        rule.onNodeWithTag("instrument-quote-search-finnhub").assertDoesNotExist()
        node("instrument-quote-search-eodhd").performClick()
        waitFor("eodhd-confirm")
        // The account could not be read, so the calls left are not known.
        confirmText().assertTextContains(oneCall(), substring = true)
            .assertTextContains(text(DesignR.string.quote_eodhd_calls_unknown), substring = true)
        rule.onNodeWithTag("eodhd-confirm-ok").performClick()
        // One exact match is chosen without a tap.
        waitFor("instrument-quote-candidate")
        assertEquals(listOf("account", "eodhd:600519"), sync.calls.toList())
        node("instrument-quote-currency-mismatch").assertTextEquals(text(InvestR.string.instrument_quote_currency_change, "CNY"))
        // Amounts in two currencies are not compared.
        rule.onNodeWithTag("instrument-quote-price-far").assertDoesNotExist()
        rule.onNodeWithTag("instrument-edit-save").assertIsNotEnabled()
        node("instrument-quote-auto").assertIsNotEnabled()
            .assertTextContains(text(InvestR.string.instrument_quote_auto_not_us), substring = true)
        // Nothing is linked yet, so the currency can still change to match.
        rule.runOnIdle { vm.update { it.copy(currency = Currency.of("CNY"), currencyPriceConfirmed = true, priceInput = "1021.5") } }
        rule.onNodeWithTag("instrument-quote-currency-mismatch").assertDoesNotExist()
        // Exactly half of the close, as after a two-for-one split.
        node("instrument-quote-price-far").assertTextEquals(text(InvestR.string.instrument_quote_price_far))
        rule.runOnIdle { vm.update { it.copy(priceInput = "2043") } }
        rule.onNodeWithTag("instrument-quote-price-far").assertDoesNotExist()
        // Saving asks for nothing more: past closes are fetched from the instrument's page.
        node("instrument-quote-history-hint").assertExists()
        save()
        rule.waitUntil(10_000) { closed }
        assertEquals(listOf("account", "eodhd:600519"), sync.calls.toList())
        val saved = stored(id)
        assertEquals(InstrumentQuoteLink("600519.SHG", null, false, "CNY"), saved.quoteLink)
        assertEquals("CNY", saved.currency.code)
    }

    @Test fun turning_daily_updates_on_later_warns_and_unlinking_unlocks_the_price() {
        val sync = Sync(QuoteProviderId.entries.toSet())
        val id = instrument("Example index fund", "SPY", "USD", 50_000_000, InstrumentQuoteLink("SPY.US", "SPY", false))
        open(id, sync)
        node("instrument-quote-on").assertIsOn()
        node("instrument-quote-linked").assertTextEquals("Finnhub SPY · EODHD SPY.US")
        input("instrument-edit-price").assertIsEnabled()
        // The price typed when it was added is replaced too, which the warning adds.
        node("instrument-quote-auto").assertIsOff().performClick()
        node("instrument-quote-overwrite").assertTextEquals(text(InvestR.string.instrument_quote_overwrite))
        node("instrument-quote-overwrite-typed").assertTextEquals(text(InvestR.string.instrument_quote_overwrite_typed))
        save()
        rule.waitUntil(10_000) { closed }
        assertEquals(InstrumentQuoteLink("SPY.US", "SPY", true), stored(id).quoteLink)
        assertEquals("daily", sync.calls.last())
        // Opened again, Finnhub sets the price; removing the link lets it be typed in the same save.
        open(id, sync)
        input("instrument-edit-price").assertIsNotEnabled()
        node("instrument-edit-price-synced").assertTextEquals(text(InvestR.string.instrument_price_synced_note))
        node("instrument-edit-currency-linked").assertTextEquals(text(InvestR.string.instrument_currency_linked))
        node("instrument-quote-on").performClick().assertIsOff()
        node("instrument-quote-unlink").assertTextEquals(text(InvestR.string.instrument_quote_unlink))
        input("instrument-edit-price").assertIsEnabled().performTextReplacement("505")
        save()
        rule.waitUntil(10_000) { closed }
        val saved = stored(id)
        assertEquals(null, saved.quoteLink)
        assertEquals(50_500_000L, saved.currentPriceE5)
    }

    @Test fun with_the_settings_switch_off_daily_updates_are_greyed_out_and_their_setting_is_kept() {
        val sync = Sync(QuoteProviderId.entries.toSet())
        sync.status.update { it.copy(autoEnabled = false) }
        val id = instrument("Example index fund", "SPY", "USD", 50_000_000, InstrumentQuoteLink("SPY.US", "SPY", true))
        open(id, sync)
        node("instrument-quote-auto").assertIsOff().assertIsNotEnabled()
            .assertTextContains(text(InvestR.string.instrument_quote_auto_switch_off), substring = true)
        rule.onNodeWithTag("instrument-edit-price-synced").assertDoesNotExist()
        input("instrument-edit-price").performScrollTo().assertIsEnabled().performTextReplacement("505")
        save()
        rule.waitUntil(10_000) { closed }
        val saved = stored(id)
        assertEquals(50_500_000L, saved.currentPriceE5)
        assertEquals(InstrumentQuoteLink("SPY.US", "SPY", true), saved.quoteLink)
        assertTrue("daily" !in sync.calls)
    }

    @Test fun a_symbol_is_required_and_one_already_used_is_asked_about() {
        instrument("Example fund", "SYN1", "CNY", 1_000_000)
        val vm = open(null, Sync(emptySet()))
        rule.runOnIdle { vm.update { it.copy(typeId = type, name = "Another fund", priceInput = "10") } }
        val symbol = "input-" + text(InvestR.string.instrument_symbol)
        save()
        rule.waitForIdle()
        rule.onNodeWithText(text(DesignR.string.error_symbol_required), useUnmergedTree = true).assertIsDisplayed()
        rule.onNodeWithTag(symbol).performTextReplacement("syn1")
        save()
        waitFor("instrument-same-symbol")
        rule.onNodeWithTag("instrument-same-symbol-text", useUnmergedTree = true)
            .assertTextEquals(text(InvestR.string.instrument_same_symbol, "Example fund"))
        rule.onNodeWithTag("instrument-same-symbol-cancel").performClick()
        rule.waitForIdle()
        fun count() = runBlocking { graph.instruments.observeInstruments().first().size }
        assertEquals(1, count())
        save()
        waitFor("instrument-same-symbol")
        rule.onNodeWithTag("instrument-same-symbol-ok").performClick()
        rule.waitUntil(10_000) { closed }
        assertEquals(2, count())
    }

    @Test fun each_option_says_which_key_it_needs() {
        val sync = Sync(emptySet())
        // No key and no link: nothing to offer.
        open(instrument("Example bond fund", "BND", "USD", 7_000_000), sync)
        rule.onNodeWithTag("instrument-quote-on").assertDoesNotExist()
        // A link stays visible without keys, and each option names the key it needs.
        val linked = instrument("Example index fund", "SPY", "USD", 50_000_000, InstrumentQuoteLink("SPY.US", "SPY", false))
        open(linked, sync)
        node("instrument-quote-on").assertIsOn()
            .assertTextContains(text(InvestR.string.instrument_quote_link_needs_key), substring = true)
        node("instrument-quote-auto").assertIsNotEnabled()
            .assertTextContains(text(InvestR.string.instrument_quote_auto_needs_key), substring = true)
        node("instrument-quote-change").assertIsNotEnabled()
        // Turned off by mistake, the link can be turned on again.
        node("instrument-quote-on").performClick().assertIsOff()
        node("instrument-quote-on").assertIsEnabled().performClick().assertIsOn()
        // Finnhub only: daily updates and a search that stays free.
        rule.runOnIdle { sync.status.update { it.copy(savedKeys = setOf(QuoteProviderId.FINNHUB)) } }
        node("instrument-quote-auto").assertIsEnabled()
        node("instrument-quote-change").performClick()
        node("instrument-quote-search-finnhub").assertExists()
        rule.onNodeWithTag("instrument-quote-search-eodhd").assertDoesNotExist()
        assertTrue(sync.calls.isEmpty())
    }

    @Test fun another_code_says_what_it_replaces_and_the_current_one_can_be_kept() {
        val sync = Sync(QuoteProviderId.entries.toSet()).apply { finnhub = emptyList() }
        val id = instrument("Example index fund", "SPY", "USD", 50_000_000, InstrumentQuoteLink("SPY.US", "SPY", false))
        val vm = open(id, sync)
        node("instrument-quote-change").performClick()
        node("instrument-quote-linked")
            .assertTextEquals(text(InvestR.string.instrument_quote_current, "Finnhub SPY · EODHD SPY.US"))
        // Nothing at Finnhub points to EODHD, which has the other markets.
        input("instrument-quote-code").performTextReplacement("600519")
        finishInput()
        node("instrument-quote-search-finnhub").performClick()
        waitFor("instrument-quote-none")
        node("instrument-quote-none").assertTextEquals(text(InvestR.string.instrument_quote_none_finnhub))
        // The link's currency stays, so a code priced in another one cannot take its place.
        rule.runOnIdle { vm.quote.choose(A_SHARE) }
        node("instrument-quote-replaced").assertTextEquals(text(InvestR.string.instrument_quote_replaced))
        node("instrument-quote-currency-mismatch")
            .assertTextEquals(text(InvestR.string.instrument_quote_currency_mismatch, "USD", "CNY"))
        node("instrument-quote-keep").performClick()
        node("instrument-quote-linked").assertTextEquals("Finnhub SPY · EODHD SPY.US")
        rule.onNodeWithTag("instrument-quote-candidate").assertDoesNotExist()
        save()
        rule.waitUntil(10_000) { closed }
        assertEquals(InstrumentQuoteLink("SPY.US", "SPY", false), stored(id).quoteLink)
    }

    /** Pictures of the section in Chinese, for looking at by hand. */
    @Test fun screenshots() {
        assumeTrue(TestShots.enabled)
        val sync = Sync(QuoteProviderId.entries.toSet())
        val vm = open(null, sync)
        rule.runOnIdle { vm.update { it.copy(typeId = type) } }
        node("instrument-quote-on").performClick()
        input("instrument-quote-code").performTextReplacement("spy")
        finishInput()
        node("instrument-quote-search-finnhub").performClick()
        waitFor("instrument-quote-result-1")
        node("instrument-quote-result-1")
        capture("results")
        node("instrument-quote-result-0").performClick()
        rule.waitUntil(5_000) { "quote:SPY" in sync.calls }
        node("instrument-quote-auto").performClick()
        node("instrument-quote-overwrite")
        capture("candidate-daily")
        val other = instrument("Example A share", "600519.SH", "HKD", 100_000_000)
        val edit = open(other, Sync(setOf(QuoteProviderId.EODHD)))
        node("instrument-quote-on").performClick()
        rule.runOnIdle { edit.quote.choose(A_SHARE) }
        node("instrument-quote-currency-mismatch")
        capture("mismatch")
        rule.runOnIdle { edit.update { it.copy(currency = Currency.of("CNY"), currencyPriceConfirmed = true, priceInput = "2043") } }
        node("instrument-quote-history-hint")
        capture("linked")
    }

    private fun capture(name: String) {
        rule.waitForIdle()
        // Idle compose is not yet a drawn frame on screen; the screen grab needs the frame to have reached the display.
        Thread.sleep(SHOT_SETTLE_MS)
        val bitmap = InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot() ?: return
        // The app's own external folder, which adb can read back without test services.
        val folder = java.io.File(rule.activity.getExternalFilesDir(null), "shots").apply { mkdirs() }
        java.io.File(folder, "quote-link-$name.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        bitmap.recycle()
    }

    private companion object {
        const val SHOT_SETTLE_MS = 600L
        val CLOSE_DAY: Long = LocalDate.of(2026, 10, 2).toEpochDay()
        val US_FUND = QuoteSearchResult(QuoteProviderId.FINNHUB, "SPY", "SPY", "Example index fund", "ETP", "US", "USD")
        val US_GROWTH = QuoteSearchResult(QuoteProviderId.FINNHUB, "SPYG", "SPYG", "Example growth fund", "ETP", "US", "USD")
        val A_SHARE = QuoteSearchResult(QuoteProviderId.EODHD, "600519.SHG", "600519", "Example A share", "Common Stock", "SHG",
            "CNY", QuotedClose(LocalDate.of(2026, 10, 2).toEpochDay(), 204_300_000))
    }
}
