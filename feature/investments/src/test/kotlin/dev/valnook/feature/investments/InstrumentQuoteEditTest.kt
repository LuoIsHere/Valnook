package dev.valnook.feature.investments

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import dev.valnook.domain.command.SubmissionPhase
import dev.valnook.domain.model.*
import dev.valnook.domain.quote.FinnhubQuote
import dev.valnook.domain.quote.InstrumentQuoteLink
import dev.valnook.domain.quote.QuoteAccount
import dev.valnook.domain.quote.QuoteProviderId
import dev.valnook.domain.quote.QuoteSearchResult
import dev.valnook.domain.quote.QuoteSync
import dev.valnook.domain.quote.QuoteSyncError
import dev.valnook.domain.quote.QuoteSyncStatus
import dev.valnook.domain.quote.QuotedClose
import dev.valnook.domain.quote.UnavailableQuoteSync
import dev.valnook.domain.repository.*
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.job
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** Linking an instrument from its editor: the search, the checks, and the order the save runs its steps in. */
@OptIn(ExperimentalCoroutinesApi::class)
class InstrumentQuoteEditTest {
    private val dispatcher = StandardTestDispatcher()
    @Before fun prepare() = Dispatchers.setMain(dispatcher)
    @After fun close() = Dispatchers.resetMain()

    private val types = object : InvestmentRepository {
        override suspend fun get_trade(id: Long): Trade? = null
        override fun observe_trade(account_id: Long, id: Long) = flowOf<Trade?>(null)
        override fun observe_investment(id: Long) = flowOf<Investment?>(null)
        override fun observe_investments(account_id: Long, limit: Int, section: InvestmentSection) = flowOf(emptyList<Investment>())
        override fun observe_profit(id: Long) = flowOf<InvestmentProfit?>(null)
        override fun observe_types() = flowOf(listOf(AssetType(1, "ETF")))
        override fun observe_trade_revision(investment_id: Long) = flowOf(0L)
        override suspend fun trade_page(investment_id: Long, cursor: TradeCursor?, limit: Int) = emptyList<Trade>()
    }

    /** One stored instrument whose revision moves with every command, as the real ones do. */
    private class Store(var instrument: Instrument) : InstrumentRepository, FinancialCommands {
        val executed = mutableListOf<FinancialCommand>()
        private val results = mutableMapOf<String, OperationResult>()
        var failLinkOnce = false
        /** The price left once another code's closes are gone. */
        var priceAfterLink: Long? = null
        /** The settings' switch for every instrument's daily update. */
        var dailyOn = true
        var others = emptyList<Instrument>()
        override fun observeInstruments() = flowOf(others + instrument)
        override fun observeInstrument(id: Long) = flowOf<Instrument?>(instrument)
        override fun observePriceHistory(instrumentId: Long, limit: Int) =
            flowOf(listOf(InstrumentPricePoint(0, instrument.currentPriceE5)))
        override suspend fun operationResult(operationId: String) = results[operationId]
        override suspend fun execute(command: FinancialCommand): OperationResult {
            results[command.operation_id]?.let { return it }
            when (command) {
                is SaveInstrument -> {
                    if (command.instrumentId != null && command.expectedRevision != instrument.revision)
                        throw DomainException(ErrorCode.STALE_RECORD)
                    if (dailyOn && instrument.quoteLink?.autoUpdate == true && command.currentPriceE5 != instrument.currentPriceE5)
                        throw DomainException(ErrorCode.PRICE_SYNCED)
                    instrument = instrument.copy(name = command.name, symbol = command.symbol,
                        currency = Currency.of(command.currencyCode), currentPriceE5 = command.currentPriceE5,
                        revision = instrument.revision + 1)
                }
                is SetInstrumentQuoteLink -> {
                    if (command.expectedRevision != instrument.revision) throw DomainException(ErrorCode.STALE_RECORD)
                    if (failLinkOnce) {
                        failLinkOnce = false
                        throw IllegalStateException("lost")
                    }
                    instrument = instrument.copy(quoteLink = command.link, revision = instrument.revision + 1,
                        currentPriceE5 = priceAfterLink ?: instrument.currentPriceE5)
                }
                else -> error("unexpected")
            }
            executed += command
            return OperationResult("INSTRUMENT", instrument.id).also { results[command.operation_id] = it }
        }
    }

    private class Quotes(keys: Set<QuoteProviderId>) : QuoteSync by UnavailableQuoteSync {
        val calls = mutableListOf<String>()
        val status = MutableStateFlow(QuoteSyncStatus(available = true, savedKeys = keys, autoEnabled = true))
        var finnhub = listOf(QuoteSearchResult(QuoteProviderId.FINNHUB, "SPY", "SPY", "SPDR S&P 500 ETF", "ETP", "US", "USD"))
        var eodhd = listOf(QuoteSearchResult(QuoteProviderId.EODHD, "600519.SHG", "600519", "Kweichow Moutai", "Common Stock",
            "SHG", "CNY", QuotedClose(20_430, 150_000_000)))
        var dailyError: QuoteSyncError? = null
        /** Holds a quote back until completed. */
        var held: CompletableDeferred<Unit>? = null
        override fun observeStatus() = status
        override suspend fun account(): QuoteAccount { calls += "account"; return QuoteAccount(false, 1, 20, 0) }
        override suspend fun searchFinnhub(query: String): List<QuoteSearchResult> { calls += "finnhub:$query"; return finnhub }
        override suspend fun searchEodhd(query: String): List<QuoteSearchResult> { calls += "eodhd:$query"; return eodhd }
        override suspend fun finnhubQuote(symbol: String): FinnhubQuote {
            calls += "quote:$symbol"
            held?.await()
            return FinnhubQuote(68_125_000, 20_431L * 86_400 + 72_000)
        }
        override suspend fun startDaily(instrumentId: Long): QuoteSyncError? {
            calls += "daily:$instrumentId"
            return dailyError
        }
    }

    private val existing = Instrument(7, "Moutai", "600519.SH", 1, "ETF", Currency.of("CNY"), 140_000_000, false, 3, 0)

    private fun TestScope.editor(store: Store, quotes: Quotes, id: Long? = store.instrument.id) =
        InstrumentEditViewModel(id, store, types, store, SavedStateHandle(), quotes).also { runCurrent() }

    private suspend fun InstrumentEditViewModel.end() = viewModelScope.coroutineContext.job.cancelAndJoin()

    @Test fun a_new_instrument_from_finnhub_is_filled_in_saved_then_linked_and_updated() = runTest(dispatcher) {
        val store = Store(existing.copy(id = 9, name = "", symbol = "", revision = 0))
        val quotes = Quotes(QuoteProviderId.entries.toSet())
        val vm = editor(store, quotes, id = null)
        vm.quote.setOn(true)
        vm.quote.setQuery("spy")
        vm.quote.searchFinnhub(); runCurrent()
        // One exact match is chosen; its quote fills the price, and the form takes its name, code and currency.
        val q = vm.quote.state.value
        assertEquals("SPY.US", q.candidate?.eodhdSymbol)
        assertEquals(QuotedClose(20_431, 68_125_000), q.candidate?.close)
        assertEquals(listOf("finnhub:spy", "quote:SPY"), quotes.calls)
        assertEquals("SPDR S&P 500 ETF", vm.state.value.name)
        assertEquals("SPY", vm.state.value.symbol)
        assertEquals("USD", vm.state.value.currency.code)
        assertEquals("681.25", vm.state.value.priceInput)
        vm.quote.setAuto(true)
        assertTrue(vm.quote.state.value.autoTurningOn)
        vm.update { it.copy(typeId = 1) }
        vm.submit(); runCurrent()
        assertEquals(SubmissionPhase.SUCCEEDED, vm.submission.value.phase)
        // Saved first, as the link needs the instrument; linked at the revision the save left.
        assertTrue(store.executed[0] is SaveInstrument)
        val link = store.executed[1] as SetInstrumentQuoteLink
        assertEquals(InstrumentQuoteLink("SPY.US", "SPY", true, "USD"), link.link)
        assertEquals(1L, link.expectedRevision)
        assertEquals("daily:9", quotes.calls.last())
        assertTrue(vm.consumeSuccess())
        vm.end()
    }

    @Test fun choosing_another_result_replaces_what_the_first_one_filled_in_but_nothing_typed() = runTest(dispatcher) {
        val store = Store(existing.copy(id = 9, name = "", symbol = "", revision = 0))
        val quotes = Quotes(QuoteProviderId.entries.toSet()).apply { held = CompletableDeferred() }
        val vm = editor(store, quotes, id = null)
        vm.quote.setOn(true)
        vm.quote.choose(quotes.finnhub.single()); runCurrent()
        assertEquals("SPY", vm.state.value.symbol)
        vm.update { it.copy(name = "My fund") }
        vm.quote.searchAgain()
        vm.quote.choose(quotes.eodhd.single()); runCurrent()
        assertEquals("My fund", vm.state.value.name)
        assertEquals("600519", vm.state.value.symbol)
        assertEquals("CNY", vm.state.value.currency.code)
        assertEquals("1500", vm.state.value.priceInput)
        // The first one's quote arrives late: neither the form nor the chosen result takes it.
        quotes.held!!.complete(Unit); runCurrent()
        assertEquals("1500", vm.state.value.priceInput)
        assertEquals(QuotedClose(20_430, 150_000_000), vm.quote.state.value.candidate?.close)
        vm.end()
    }

    @Test fun a_first_update_that_brings_no_close_is_said_before_leaving() = runTest(dispatcher) {
        val store = Store(existing.copy(symbol = "SPY", currency = Currency.of("USD")))
        val quotes = Quotes(setOf(QuoteProviderId.FINNHUB)).apply { dailyError = QuoteSyncError.NETWORK }
        val vm = editor(store, quotes)
        vm.quote.setOn(true)
        vm.quote.searchFinnhub(); runCurrent()
        vm.quote.setAuto(true)
        vm.submit(); runCurrent()
        assertEquals(SubmissionPhase.SUCCEEDED, vm.submission.value.phase)
        assertEquals(QuoteSyncError.NETWORK, vm.quote.state.value.firstUpdateError)
        assertFalse(vm.consumeSuccess())
        vm.quote.dismissFirstUpdateError()
        assertTrue(vm.consumeSuccess())
        vm.end()
    }

    @Test fun a_daily_update_can_be_turned_off_without_its_key_and_a_newer_close_is_never_overwritten() = runTest(dispatcher) {
        val linked = existing.copy(symbol = "SPY", currency = Currency.of("USD"),
            quoteLink = InstrumentQuoteLink("SPY.US", "SPY", true))
        val store = Store(linked)
        val vm = editor(store, Quotes(emptySet()))
        // No key: it cannot be turned on, but it shows as on and turning it off unlocks the price.
        assertFalse(vm.quote.state.value.autoAllowed)
        assertTrue(vm.quote.state.value.auto)
        vm.quote.setAuto(false)
        assertFalse(vm.quote.state.value.priceLocked)
        // A close arrived after the form was loaded: saving its older price is a conflict.
        store.instrument = linked.copy(currentPriceE5 = 141_000_000, revision = 4)
        vm.submit(); runCurrent()
        assertEquals(ErrorCode.STALE_RECORD, vm.submission.value.error)
        assertTrue(store.executed.isEmpty())
        assertEquals(141_000_000L, store.instrument.currentPriceE5)
        vm.end()
    }

    @Test fun with_the_settings_switch_off_the_price_is_typed_and_the_instruments_own_setting_stays() = runTest(dispatcher) {
        val store = Store(existing.copy(symbol = "SPY", currency = Currency.of("USD"),
            quoteLink = InstrumentQuoteLink("SPY.US", "SPY", true))).apply { dailyOn = false }
        val quotes = Quotes(QuoteProviderId.entries.toSet())
        quotes.status.value = quotes.status.value.copy(autoEnabled = false)
        val vm = editor(store, quotes)
        assertFalse(vm.quote.state.value.autoShown)
        assertFalse(vm.quote.state.value.priceLocked)
        vm.update { it.copy(priceInput = "690") }
        vm.submit(); runCurrent()
        assertEquals(SubmissionPhase.SUCCEEDED, vm.submission.value.phase)
        assertEquals(69_000_000L, store.instrument.currentPriceE5)
        assertTrue(store.executed.single() is SaveInstrument)
        assertEquals(InstrumentQuoteLink("SPY.US", "SPY", true), store.instrument.quoteLink)
        vm.end()
    }

    @Test fun an_instrument_is_not_saved_without_a_symbol() = runTest(dispatcher) {
        val store = Store(existing.copy(symbol = "", symbolLocked = true))
        val vm = editor(store, Quotes(emptySet()))
        // Traded before a symbol was required: it can still be given, once.
        assertFalse(vm.state.value.symbolLocked)
        assertTrue(vm.state.value.symbolOnce)
        vm.submit(); runCurrent()
        assertEquals(ErrorCode.SYMBOL_REQUIRED, vm.submission.value.error)
        assertTrue(store.executed.isEmpty())
        vm.update { it.copy(symbol = "SYN") }
        vm.submit(); runCurrent()
        assertEquals("SYN", store.instrument.symbol)
        vm.end()
    }

    @Test fun a_symbol_others_have_is_asked_about_only_when_it_is_new_or_changed() = runTest(dispatcher) {
        val other = existing.copy(id = 20, name = "Other fund", symbol = "SPY", currency = Currency.of("USD"))
        val store = Store(existing.copy(currency = Currency.of("USD"))).apply {
            others = listOf(other, other.copy(id = 21), other.copy(id = 22, currency = Currency.of("CNY")))
        }
        val vm = editor(store, Quotes(QuoteProviderId.entries.toSet()))
        vm.update { it.copy(symbol = " spy ") }
        vm.submit(); runCurrent()
        assertEquals(SameSymbol("Other fund", 2), vm.sameSymbol.value)
        assertTrue(store.executed.isEmpty())
        vm.dismissSameSymbol(); runCurrent()
        assertTrue(store.executed.isEmpty())
        vm.submit(); runCurrent()
        vm.confirmSameSymbol(); runCurrent()
        assertEquals(SubmissionPhase.SUCCEEDED, vm.submission.value.phase)
        assertNull(vm.sameSymbol.value)
        vm.end()
        // Left as it was, another currency's, or a new instrument's whose first try was stored already.
        store.instrument = other.copy(id = 7)
        val again = editor(store, Quotes(emptySet()))
        again.update { it.copy(name = "Renamed") }
        again.submit(); runCurrent()
        assertEquals(SubmissionPhase.SUCCEEDED, again.submission.value.phase)
        again.end()
        val retried = Store(existing.copy(id = 9, name = "", symbol = "", revision = 0)).apply { failLinkOnce = true }
        val quotes = Quotes(QuoteProviderId.entries.toSet())
        val new = editor(retried, quotes, id = null)
        new.quote.setOn(true)
        new.quote.choose(quotes.finnhub.single()); runCurrent()
        new.update { it.copy(typeId = 1) }
        new.submit(); runCurrent()
        assertEquals(SubmissionPhase.UNKNOWN, new.submission.value.phase)
        new.submit(); runCurrent()
        assertNull(new.sameSymbol.value)
        assertEquals(SubmissionPhase.SUCCEEDED, new.submission.value.phase)
        new.end()
    }

    @Test fun a_price_left_alone_follows_what_changing_the_link_makes_of_it() = runTest(dispatcher) {
        val store = Store(existing.copy(symbol = "SPY", currency = Currency.of("USD"),
            quoteLink = InstrumentQuoteLink("SPY.US", "SPY", true))).apply { priceAfterLink = 120_000_000 }
        val vm = editor(store, Quotes(QuoteProviderId.entries.toSet()))
        vm.quote.setAuto(false)
        vm.update { it.copy(name = "Index fund") }
        vm.submit(); runCurrent()
        assertEquals(SubmissionPhase.SUCCEEDED, vm.submission.value.phase)
        assertEquals("Index fund", store.instrument.name)
        assertEquals(120_000_000L, store.instrument.currentPriceE5)
        vm.end()
    }

    @Test fun removing_a_daily_link_goes_before_the_price_it_unlocks() = runTest(dispatcher) {
        val store = Store(existing.copy(symbol = "SPY", currency = Currency.of("USD"),
            quoteLink = InstrumentQuoteLink("SPY.US", "SPY", true)))
        val vm = editor(store, Quotes(QuoteProviderId.entries.toSet()))
        assertTrue(vm.quote.state.value.priceLocked)
        assertTrue(vm.quote.state.value.currencyLocked)
        vm.quote.setOn(false)
        assertFalse(vm.quote.state.value.priceLocked)
        vm.update { it.copy(priceInput = "690") }
        vm.submit(); runCurrent()
        assertEquals(SubmissionPhase.SUCCEEDED, vm.submission.value.phase)
        assertNull((store.executed[0] as SetInstrumentQuoteLink).link)
        assertEquals(4L, (store.executed[1] as SaveInstrument).expectedRevision)
        assertEquals(69_000_000L, store.instrument.currentPriceE5)
        vm.end()
    }

    @Test fun a_retry_after_an_unknown_result_neither_repeats_nor_skips_a_step() = runTest(dispatcher) {
        val store = Store(existing.copy(symbol = "SPY", currency = Currency.of("USD"))).apply { failLinkOnce = true }
        val vm = editor(store, Quotes(QuoteProviderId.entries.toSet()))
        vm.quote.setOn(true)
        vm.quote.searchFinnhub(); runCurrent()
        vm.submit(); runCurrent()
        assertEquals(SubmissionPhase.UNKNOWN, vm.submission.value.phase)
        assertEquals(1, store.executed.size)
        vm.submit(); runCurrent()
        assertEquals(SubmissionPhase.SUCCEEDED, vm.submission.value.phase)
        assertEquals(listOf(SaveInstrument::class, SetInstrumentQuoteLink::class), store.executed.map { it::class })
        assertEquals(InstrumentQuoteLink("SPY.US", "SPY", false, "USD"), store.instrument.quoteLink)
        vm.end()
    }

    @Test fun changing_the_code_can_be_called_off_and_says_when_it_drops_the_old_closes() = runTest(dispatcher) {
        val store = Store(existing.copy(quoteLink = InstrumentQuoteLink("600519.SHG", null, false)))
        val quotes = Quotes(QuoteProviderId.entries.toSet())
        val vm = editor(store, quotes)
        vm.quote.searchAgain()
        assertTrue(vm.quote.state.value.picking)
        vm.quote.keepCurrent()
        assertFalse(vm.quote.state.value.picking)
        assertFalse(vm.quote.state.value.changed)
        // The same code again replaces nothing; another one at the same service does.
        vm.quote.choose(quotes.eodhd.single())
        assertFalse(vm.quote.state.value.replacesCode)
        vm.quote.choose(quotes.eodhd.single().copy(symbol = "000858.SHE", code = "000858"))
        assertTrue(vm.quote.state.value.replacesCode)
        vm.quote.keepCurrent()
        vm.submit(); runCurrent()
        assertEquals(InstrumentQuoteLink("600519.SHG", null, false), store.instrument.quoteLink)
        assertTrue(store.executed.none { it is SetInstrumentQuoteLink })
        vm.end()
    }

    @Test fun another_currency_cannot_be_linked_and_eodhd_searches_are_confirmed() = runTest(dispatcher) {
        val store = Store(existing.copy(currency = Currency.of("HKD")))
        val quotes = Quotes(setOf(QuoteProviderId.EODHD))
        val vm = editor(store, quotes)
        vm.quote.setOn(true)
        assertEquals("600519", vm.quote.state.value.query)
        // The search itself is a call, so it asks first.
        vm.quote.askSearchEodhd(); runCurrent()
        assertEquals(QuoteEodhdAsk.Search("600519", QuoteAccount(false, 1, 20, 0)), vm.quote.state.value.ask)
        vm.quote.confirmAsk(); runCurrent()
        assertEquals(listOf("account", "eodhd:600519"), quotes.calls)
        vm.quote.choose(quotes.eodhd.single())
        assertEquals("CNY", vm.quote.state.value.currencyMismatch(vm.state.value.currency))
        assertTrue(vm.quote.state.value.blocking(vm.state.value.currency))
        vm.submit(); runCurrent()
        assertTrue(store.executed.isEmpty())
        vm.end()
    }
}
