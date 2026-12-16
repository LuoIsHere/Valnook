package dev.valnook.feature.investments

import androidx.lifecycle.SavedStateHandle
import dev.valnook.domain.coroutines.runCatchingCancellable
import dev.valnook.domain.model.Currency
import dev.valnook.domain.quote.InstrumentQuoteLink
import dev.valnook.domain.quote.QuoteAccount
import dev.valnook.domain.quote.QuoteProviderId
import dev.valnook.domain.quote.QuoteRules
import dev.valnook.domain.quote.QuoteSearchResult
import dev.valnook.domain.quote.QuoteSync
import dev.valnook.domain.quote.QuoteSyncError
import dev.valnook.domain.quote.QuoteSyncException
import dev.valnook.domain.quote.QuoteSyncStatus
import dev.valnook.domain.quote.QuotedClose
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * The instrument a search found, as it would be linked: [eodhdSymbol] and [finnhubSymbol] are the codes to store,
 * [close] the latest close shown before linking. [dailyUpdates] is false for listings Finnhub does not update daily:
 * other markets and US mutual funds.
 */
data class QuoteCandidate(val eodhdSymbol: String?, val finnhubSymbol: String?, val name: String, val code: String,
    val type: String, val exchange: String, val currency: String?, val close: QuotedClose?, val dailyUpdates: Boolean)

/** A confirmation before spending an EODHD call, with the calls left read just before (null when unknown). */
sealed interface QuoteEodhdAsk {
    data object Checking : QuoteEodhdAsk
    data class Search(val query: String, val account: QuoteAccount?) : QuoteEodhdAsk
}

/**
 * The instrument editor's price sources section. [on] links the instrument; [candidate] is a new code chosen from a search,
 * otherwise [original], the link it had, stays. [results] is null before any search. [typedPrices] is set when the
 * instrument has prices typed by hand or set from trades, which daily updates will follow.
 */
data class QuoteEditState(
    val status: QuoteSyncStatus = QuoteSyncStatus(),
    val original: InstrumentQuoteLink? = null,
    val typedPrices: Boolean = false,
    val on: Boolean = false,
    val query: String = "",
    /** Searching for another code than the one linked; the link stays until a result is chosen. */
    val picking: Boolean = false,
    val searching: Boolean = false,
    val results: List<QuoteSearchResult>? = null,
    /** The service [results] or [searchError] came from. */
    val searched: QuoteProviderId? = null,
    val searchError: QuoteSyncError? = null,
    val candidate: QuoteCandidate? = null,
    val loadingClose: Boolean = false,
    val closeError: QuoteSyncError? = null,
    val auto: Boolean = false,
    val ask: QuoteEodhdAsk? = null,
    /** Saved with daily updates on, but the first one brought no close; shown before the page closes. */
    val firstUpdateError: QuoteSyncError? = null,
) {
    private val eodhdSymbol get() = candidate?.eodhdSymbol ?: original?.eodhdSymbol.takeIf { candidate == null }
    private val finnhubSymbol get() = candidate?.finnhubSymbol ?: original?.finnhubSymbol.takeIf { candidate == null }

    /** Whether the section can be used: the real data, with a key or a link to show. */
    val shown: Boolean get() = status.available && (status.savedKeys.isNotEmpty() || original != null)

    /** Daily updates need a Finnhub code for a listing Finnhub updates, and the Finnhub key. */
    val autoAllowed: Boolean get() = finnhubSymbol != null && candidate?.dailyUpdates != false &&
        QuoteProviderId.FINNHUB in status.savedKeys

    /** The link as it would be saved; null removes it, or keeps none. */
    val link: InstrumentQuoteLink? get() {
        if (!on || (eodhdSymbol == null && finnhubSymbol == null)) return null
        val currency = if (candidate == null) original?.eodhdCurrency else candidate.currency
        return InstrumentQuoteLink(eodhdSymbol, finnhubSymbol, auto && finnhubSymbol != null,
            currency.takeIf { eodhdSymbol != null })
    }

    val changed: Boolean get() = link != original
    /** The chosen code takes another one's place at a service, whose closes are then deleted on saving. */
    val replacesCode: Boolean get() {
        fun other(old: String?, new: String?) = old != null && new != null && old != new
        return on && candidate != null && (other(original?.eodhdSymbol, candidate.eodhdSymbol) ||
            other(original?.finnhubSymbol, candidate.finnhubSymbol))
    }
    /**
     * Whether the instrument updates daily as it would be saved. With the settings' switch off none does, and [auto]
     * only keeps what the instrument is set to for when it is on again.
     */
    val autoShown: Boolean get() = auto && status.autoEnabled
    /** Turning daily updates on, which hands the price over to Finnhub from then on. */
    val autoTurningOn: Boolean get() = link?.autoUpdate == true && original?.autoUpdate != true
    /** The stored price comes from Finnhub daily and stays that way, so it cannot be typed. */
    val priceLocked: Boolean get() = status.autoEnabled && original?.autoUpdate == true && link?.autoUpdate == true
    /**
     * A saved link keeps the currency the services price it in until it is removed. A code only chosen is checked
     * against the currency instead, which can still change to match it.
     */
    val currencyLocked: Boolean get() = original != null && on

    /** The chosen code prices the instrument in another currency than [currency], so it cannot be linked. */
    fun currencyMismatch(currency: Currency): String? =
        candidate?.currency?.takeIf { on && !it.equals(currency.code, ignoreCase = true) }

    /** The service does not know the chosen code or its market, so it cannot be linked. */
    val codeRefused: Boolean get() = closeError == QuoteSyncError.NOT_FOUND || closeError == QuoteSyncError.NOT_COVERED

    /** Why saving would link the wrong thing: another currency, or a code the service does not know. */
    fun blocking(currency: Currency): Boolean = on && candidate != null && (currencyMismatch(currency) != null ||
        codeRefused || loadingClose)
}

/**
 * The price sources section's actions: searching each service, choosing a result and the daily update. Searching
 * Finnhub and reading its quote are free; an EODHD search costs one call and is confirmed first. Kept in [saved] so a
 * recreated page keeps what was chosen.
 */
class InstrumentQuoteEditor(private val scope: CoroutineScope, private val quotes: QuoteSync,
    private val saved: SavedStateHandle, private val form: QuoteFormAccess,
    private val now: () -> Long = System::currentTimeMillis) {
    /**
     * The parts of the instrument form a chosen result fills in for a new instrument: the empty ones, and those an
     * earlier choice filled in and nobody edited since. A null value leaves its field alone.
     */
    interface QuoteFormAccess {
        val isNew: Boolean
        fun symbol(): String
        fun prefill(name: String, code: String, currency: Currency?, priceE5: Long?)
    }

    val isNew: Boolean get() = form.isNew
    private val mutable = MutableStateFlow(restore())
    val state: StateFlow<QuoteEditState> = mutable.asStateFlow()

    init {
        scope.launch {
            quotes.observeStatus().catch { emit(QuoteSyncStatus()) }.collect { status -> mutable.update { it.copy(status = status) } }
        }
    }

    /** The link the instrument has and whether it has typed prices, read once when the page first opens. */
    fun load(original: InstrumentQuoteLink?, typedPrices: Boolean) = change {
        it.copy(original = original, typedPrices = typedPrices, on = original != null, auto = original?.autoUpdate == true)
    }

    fun setOn(on: Boolean) = change {
        it.copy(on = on, query = it.query.ifBlank { QuoteRules.searchTextFor(form.symbol()) })
    }

    fun setQuery(value: String) = change { it.copy(query = value) }
    fun setAuto(on: Boolean) = change { it.copy(auto = on && it.autoAllowed) }

    /** Searches Finnhub's US listings; free. */
    fun searchFinnhub() {
        val query = state.value.query.trim()
        if (query.isEmpty() || state.value.searching) return
        run(QuoteProviderId.FINNHUB, query) { quotes.searchFinnhub(query) }
    }

    /** Asks to spend an EODHD call on searching every market. */
    fun askSearchEodhd() {
        val query = state.value.query.trim()
        if (query.isEmpty() || state.value.ask != null) return
        ask { QuoteEodhdAsk.Search(query, it) }
    }

    fun confirmAsk() {
        val ask = state.value.ask as? QuoteEodhdAsk.Search ?: return
        change { it.copy(ask = null) }
        run(QuoteProviderId.EODHD, ask.query) { quotes.searchEodhd(ask.query) }
    }

    fun dismissAsk() = change { it.copy(ask = null) }

    /** Searches again for another code, leaving the link as it was until a result is chosen. */
    fun searchAgain() = change {
        it.copy(candidate = null, loadingClose = false, closeError = null, results = null, searchError = null, picking = true)
    }

    /** Stops looking for another code and stays with the one linked. */
    fun keepCurrent() = change {
        it.copy(candidate = null, loadingClose = false, closeError = null, results = null, searchError = null, picking = false,
            auto = it.original?.autoUpdate == true)
    }

    fun choose(result: QuoteSearchResult) {
        val us = result.provider == QuoteProviderId.FINNHUB || result.symbol.uppercase().endsWith(".US")
        val finnhub = if (result.provider == QuoteProviderId.FINNHUB) result.symbol else QuoteRules.finnhubSymbolFor(result.symbol)
        val eodhd = if (result.provider == QuoteProviderId.EODHD) result.symbol else QuoteRules.eodhdSymbolFor(result.symbol)
        // Finnhub's free plan covers US stocks and ETFs, not mutual funds, and no other market.
        val daily = us && finnhub != null && !result.type.contains("fund", ignoreCase = true)
        val currency = if (result.provider == QuoteProviderId.FINNHUB) QuoteRules.FINNHUB_CURRENCY else result.currency
        val candidate = QuoteCandidate(eodhd, finnhub, result.name, result.code, result.type, result.exchange, currency,
            result.previousClose, daily)
        change { it.copy(candidate = candidate, results = null, closeError = null, auto = it.auto && daily, picking = false,
            loadingClose = result.provider == QuoteProviderId.FINNHUB) }
        if (form.isNew) form.prefill(result.name, result.code, currency?.let { code -> runCatching { Currency.of(code) }.getOrNull() },
            candidate.close?.priceE5)
        if (result.provider == QuoteProviderId.FINNHUB) scope.launch {
            val quote = runCatchingCancellable { quotes.finnhubQuote(result.symbol) }
            // While a session runs, the latest close is the day's before it.
            val close = quote.getOrNull()?.let { QuoteRules.finalClose(it, now()) }
            // Another result was chosen meanwhile: this one's price is not its.
            if (state.value.candidate != candidate) return@launch
            change { it.copy(candidate = candidate.copy(close = close), loadingClose = false,
                closeError = quote.exceptionOrNull()?.let(::errorOf)) }
            if (form.isNew && close != null) form.prefill(result.name, result.code, null, close.priceE5)
        }
    }

    /** After the instrument and its link are saved: start a daily update just turned on, once. */
    suspend fun afterSave(instrumentId: Long, autoTurnedOn: Boolean) {
        if (!autoTurnedOn || saved.get<Boolean>("q.dailyDone") == true) return
        val error = runCatchingCancellable { quotes.startDaily(instrumentId) }.fold({ it }, ::errorOf)
        saved["q.dailyDone"] = true
        if (error != null) change { it.copy(firstUpdateError = error) }
    }

    fun dismissFirstUpdateError() = change { it.copy(firstUpdateError = null) }

    private fun run(provider: QuoteProviderId, query: String, search: suspend () -> List<QuoteSearchResult>) {
        change { it.copy(searching = true, searched = provider, results = null, searchError = null) }
        scope.launch {
            val result = runCatchingCancellable { search() }
            val rows = result.getOrNull()
            change { it.copy(searching = false, results = rows, searchError = result.exceptionOrNull()?.let(::errorOf)) }
            // One result that is exactly the code typed is the one meant.
            rows?.singleOrNull { row -> row.code.equals(query, ignoreCase = true) || row.symbol.equals(query, ignoreCase = true) }
                ?.takeIf { rows.size == 1 }?.let(::choose)
        }
    }

    private fun ask(build: (QuoteAccount?) -> QuoteEodhdAsk) {
        change { it.copy(ask = QuoteEodhdAsk.Checking) }
        scope.launch {
            val account = runCatchingCancellable { quotes.account() }.getOrNull()
            change { if (it.ask == QuoteEodhdAsk.Checking) it.copy(ask = build(account)) else it }
        }
    }

    private fun errorOf(error: Throwable) = (error as? QuoteSyncException)?.error ?: QuoteSyncError.SERVICE

    private fun change(transform: (QuoteEditState) -> QuoteEditState) {
        mutable.update(transform)
        persist(state.value)
    }

    private fun persist(value: QuoteEditState) {
        saved["q.loaded"] = true
        saved["q.origE"] = value.original?.eodhdSymbol
        saved["q.origF"] = value.original?.finnhubSymbol
        saved["q.origA"] = value.original?.autoUpdate
        saved["q.origC"] = value.original?.eodhdCurrency
        saved["q.typed"] = value.typedPrices
        saved["q.on"] = value.on
        saved["q.query"] = value.query
        saved["q.auto"] = value.auto
        saved["q.picking"] = value.picking
        val candidate = value.candidate
        saved["q.cand"] = candidate != null
        saved["q.cE"] = candidate?.eodhdSymbol
        saved["q.cF"] = candidate?.finnhubSymbol
        saved["q.cName"] = candidate?.name
        saved["q.cCode"] = candidate?.code
        saved["q.cType"] = candidate?.type
        saved["q.cExchange"] = candidate?.exchange
        saved["q.cCurrency"] = candidate?.currency
        saved["q.cDay"] = candidate?.close?.epochDay
        saved["q.cPrice"] = candidate?.close?.priceE5
        saved["q.cDaily"] = candidate?.dailyUpdates
    }

    private fun restore(): QuoteEditState {
        if (saved.get<Boolean>("q.loaded") != true) return QuoteEditState()
        val e = saved.get<String>("q.origE")
        val f = saved.get<String>("q.origF")
        val original = if (e != null || f != null) InstrumentQuoteLink(e, f, saved["q.origA"] ?: false,
            saved["q.origC"]) else null
        val day = saved.get<Long>("q.cDay")
        val price = saved.get<Long>("q.cPrice")
        val candidate = if (saved.get<Boolean>("q.cand") == true) QuoteCandidate(saved["q.cE"], saved["q.cF"],
            saved["q.cName"] ?: "", saved["q.cCode"] ?: "", saved["q.cType"] ?: "", saved["q.cExchange"] ?: "",
            saved["q.cCurrency"], if (day != null && price != null) QuotedClose(day, price) else null,
            saved["q.cDaily"] ?: false) else null
        return QuoteEditState(original = original, typedPrices = saved["q.typed"] ?: false, on = saved["q.on"] ?: false,
            query = saved["q.query"] ?: "", picking = saved["q.picking"] ?: false, candidate = candidate,
            auto = saved["q.auto"] ?: false)
    }
}
