package dev.valnook.feature.investments

import androidx.lifecycle.*
import dev.valnook.domain.command.*
import dev.valnook.domain.coroutines.runCatchingCancellable
import dev.valnook.domain.model.*
import dev.valnook.domain.money.DecimalRules as R
import dev.valnook.domain.quote.PriceSource
import dev.valnook.domain.quote.QuoteSync
import dev.valnook.domain.quote.UnavailableQuoteSync
import dev.valnook.domain.repository.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import java.util.UUID

/** [symbolOnce]: traded without a symbol, from before one was required, so the one given now is fixed by saving it. */
data class InstrumentEditUiState(val name: String = "", val symbol: String = "", val typeId: Long? = null,
    val currency: Currency = Currency.of("CNY"), val priceInput: String = "", val expectedRevision: Long? = null,
    val currencyLocked: Boolean = false, val symbolLocked: Boolean = false, val symbolOnce: Boolean = false,
    val currencyPriceConfirmed: Boolean = false, val loaded: Boolean = false,
    val loadFailed: Boolean = false)

/** The instruments that already have the symbol and currency about to be saved: the first one's [name], and how many. */
data class SameSymbol(val name: String, val count: Int)

/**
 * Adds or edits an instrument, and links it to the price services in the same save: see [InstrumentQuoteEditor].
 */
class InstrumentEditViewModel(val instrumentId: Long?, private val instruments: InstrumentRepository,
    investments: InvestmentRepository, private val commands: FinancialCommands, private val saved: SavedStateHandle,
    quotes: QuoteSync = UnavailableQuoteSync) : ViewModel() {
    private val operationId = saved.get<String>("operationId") ?: UUID.randomUUID().toString().also { saved["operationId"] = it }
    private val linkOperationId = saved.get<String>("linkOperationId")
        ?: UUID.randomUUID().toString().also { saved["linkOperationId"] = it }
    val quote = InstrumentQuoteEditor(viewModelScope, quotes, saved, object : InstrumentQuoteEditor.QuoteFormAccess {
        override val isNew get() = instrumentId == null
        override fun symbol() = state.value.symbol
        override fun prefill(name: String, code: String, currency: Currency?, priceE5: Long?) = update { form ->
            // A price filled in for the code chosen before is dropped even while the new one's is not known yet.
            val price = priceE5?.let(::priceText) ?: if (currency != null) "" else form.priceInput
            form.copy(name = filled("name", form.name, name), symbol = filled("symbol", form.symbol, code),
                currency = currency ?: form.currency, priceInput = filled("price", form.priceInput, price))
        }

        /** [value] for a field that is empty or still as filled in before; otherwise what was typed. */
        private fun filled(field: String, current: String, value: String): String {
            if (current.isNotBlank() && current != saved.get<String>("filled.$field")) return current
            saved["filled.$field"] = value
            return value
        }
    })
    private val session = SubmissionSession(LinkingCommands(commands), viewModelScope,
        saved.get<String>("submission")?.let(SubmissionPhase::valueOf) ?: SubmissionPhase.IDLE) { saved["submission"] = it.name }
    val submission = session.state
    val types = investments.observe_types().map<List<AssetType>, AssetTypesState> { AssetTypesState.Ready(it) }
        .catch { emit(AssetTypesState.Failed) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(0), AssetTypesState.Loading)
    private val mutable = MutableStateFlow(InstrumentEditUiState(saved["name"] ?: "", saved["symbol"] ?: "",
        saved["typeId"], Currency.of(saved["currency"] ?: "CNY"), saved["price"] ?: "", saved["revision"],
        saved["locked"] ?: false, saved["symbolLocked"] ?: false, saved["symbolOnce"] ?: false,
        saved["confirmed"] ?: false, saved["loaded"] ?: false))
    val state = mutable.asStateFlow()
    private val mutableSameSymbol = MutableStateFlow<SameSymbol?>(null)
    /** Asks whether to save all the same; null when there is nothing to ask. */
    val sameSymbol = mutableSameSymbol.asStateFlow()
    init {
        if (!state.value.loaded) viewModelScope.launch {
            try {
                val instrument = instrumentId?.let { instruments.observeInstrument(it).first() ?: throw DomainException(ErrorCode.NOT_FOUND) }
                // Daily updates take over from prices typed by hand, which the editor says when they exist.
                if (instrument != null) quote.load(instrument.quoteLink, instruments.observePriceHistory(instrument.id, Int.MAX_VALUE)
                    .first().any { it.source == PriceSource.MANUAL || it.source == PriceSource.TRADE })
                saved["loadedPrice"] = instrument?.let { priceText(it.currentPriceE5) }
                saved["loadedSymbol"] = instrument?.symbol
                val traded = instrument?.symbolLocked == true
                updateInternal(if (instrument == null) state.value.copy(loaded = true) else InstrumentEditUiState(instrument.name,
                    instrument.symbol, instrument.typeId, instrument.currency,
                    priceText(instrument.currentPriceE5),
                    instrument.revision, instrument.currencyLocked, traded && instrument.symbol.isNotBlank(),
                    traded && instrument.symbol.isBlank(), false, true))
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { mutable.value = state.value.copy(loadFailed = true) }
        }
    }
    private fun updateInternal(value: InstrumentEditUiState) {
        mutable.value = value
        saved["name"] = value.name
        saved["symbol"] = value.symbol
        saved["typeId"] = value.typeId
        saved["currency"] = value.currency.code
        saved["price"] = value.priceInput
        saved["revision"] = value.expectedRevision
        saved["locked"] = value.currencyLocked
        saved["symbolLocked"] = value.symbolLocked
        saved["symbolOnce"] = value.symbolOnce
        saved["confirmed"] = value.currencyPriceConfirmed
        saved["loaded"] = value.loaded
    }
    fun update(transform: (InstrumentEditUiState) -> InstrumentEditUiState) {
        if (submission.value.editable) updateInternal(transform(state.value))
    }
    /** Saves, or asks first when other instruments have the same symbol and currency. */
    fun submit() {
        if (quote.state.value.blocking(state.value.currency) || sameSymbol.value != null) return
        viewModelScope.launch {
            val same = runCatchingCancellable { sameSymbol(state.value) }.getOrNull()
            if (same == null) save() else mutableSameSymbol.value = same
        }
    }

    fun confirmSameSymbol() {
        mutableSameSymbol.value = null
        save()
    }

    fun dismissSameSymbol() { mutableSameSymbol.value = null }

    private fun save() = session.submit { saveCommand() }

    /**
     * One code can name different things on different markets, so a repeated one is only asked about. Null when none
     * has it, when this one's is as it was, and once the first step of this save is stored: a retry would find itself.
     */
    private suspend fun sameSymbol(input: InstrumentEditUiState): SameSymbol? {
        val symbol = input.symbol.trim()
        if (symbol.isEmpty() || symbol == saved.get<String>("loadedSymbol")) return null
        if (commands.operationResult(operationId) != null) return null
        val same = instruments.observeInstruments().first().filter { it.id != instrumentId &&
            it.currency == input.currency && it.symbol.trim().equals(symbol, ignoreCase = true) }
        return same.firstOrNull()?.let { SameSymbol(it.name, same.size) }
    }

    private fun saveCommand(): SaveInstrument {
        val input = state.value
        if (input.symbol.isBlank()) throw DomainException(ErrorCode.SYMBOL_REQUIRED)
        return SaveInstrument(operationId, instrumentId, input.expectedRevision, input.name, input.symbol,
            input.typeId ?: throw DomainException(ErrorCode.NOT_FOUND), input.currency.code,
            R.parse_units(input.priceInput, 5), input.currencyPriceConfirmed)
    }

    /**
     * Saves the instrument and sets its link as one request, each step with its own operation so a retry after an
     * unknown result neither repeats nor skips one. Removing the link or its daily update goes first, as the price and
     * currency it locked may change in the same save; a new link goes after, once the instrument exists. Then a daily
     * update just turned on starts.
     *
     * A step that goes first still checks the revision the form was loaded with, so a close stored since then is a
     * conflict and not silently replaced by the form's older price.
     */
    private inner class LinkingCommands(private val real: FinancialCommands) : FinancialCommands {
        override suspend fun execute(command: FinancialCommand): OperationResult {
            val save = command as SaveInstrument
            val plan = quote.state.value
            val link = plan.link
            val result = if (!plan.changed) real.operationResult(save.operation_id) ?: real.execute(save) else {
                val original = plan.original
                val loosening = original != null && (link == null || (original.autoUpdate && !link.autoUpdate))
                val id = save.instrumentId
                if (loosening && id != null) {
                    if (real.operationResult(linkOperationId) == null) setLink(id, save.expectedRevision, link)
                    real.operationResult(save.operation_id) ?: real.execute(afterLoosening(save, stored(id)))
                } else (real.operationResult(save.operation_id) ?: real.execute(save)).also { result ->
                    if (real.operationResult(linkOperationId) == null) setLink(result.id, stored(result.id).revision, link)
                }
            }
            quote.afterSave(result.id, plan.autoTurningOn)
            return result
        }

        // Each step checks its own operation, so a retry always runs through them.
        override suspend fun operationResult(operationId: String): OperationResult? = null

        private suspend fun setLink(id: Long, revision: Long?, link: dev.valnook.domain.quote.InstrumentQuoteLink?) {
            real.execute(SetInstrumentQuoteLink(linkOperationId, id,
                revision ?: throw DomainException(ErrorCode.STALE_RECORD), link))
        }

        /** [save] on top of the link just changed: a price left as it was loaded follows what the change made of it. */
        private fun afterLoosening(save: SaveInstrument, now: Instrument) = save.copy(expectedRevision = now.revision,
            currentPriceE5 = if (state.value.priceInput == saved.get<String>("loadedPrice")) now.currentPriceE5
                else save.currentPriceE5)

        private suspend fun stored(id: Long): Instrument =
            instruments.observeInstrument(id).first() ?: throw DomainException(ErrorCode.NOT_FOUND)
    }

    /** True once the save succeeded and why its first daily update failed, if it did, has been seen. */
    fun consumeSuccess(): Boolean {
        if (quote.state.value.firstUpdateError != null) return false
        if (submission.value.phase != SubmissionPhase.SUCCEEDED || saved.get<Boolean>("consumed") == true) return false
        saved["consumed"] = true
        return true
    }
}
