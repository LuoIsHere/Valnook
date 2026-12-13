package dev.valnook.feature.investments

import androidx.lifecycle.*
import dev.valnook.domain.command.*
import dev.valnook.domain.model.*
import dev.valnook.domain.money.DecimalRules as R
import dev.valnook.domain.quote.PriceSource
import dev.valnook.domain.quote.QuoteSync
import dev.valnook.domain.quote.UnavailableQuoteSync
import dev.valnook.domain.repository.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import java.util.UUID

data class InstrumentEditUiState(val name: String = "", val symbol: String = "", val typeId: Long? = null,
    val currency: Currency = Currency.of("CNY"), val priceInput: String = "", val expectedRevision: Long? = null,
    val currencyLocked: Boolean = false, val symbolLocked: Boolean = false,
    val currencyPriceConfirmed: Boolean = false, val loaded: Boolean = false,
    val loadFailed: Boolean = false)
/**
 * Adds or edits an instrument, and links it to the price services in the same save: see [InstrumentQuoteEditor].
 */
class InstrumentEditViewModel(val instrumentId: Long?, private val instruments: InstrumentRepository,
    investments: InvestmentRepository, commands: FinancialCommands, private val saved: SavedStateHandle,
    quotes: QuoteSync = UnavailableQuoteSync) : ViewModel() {
    private val operationId = saved.get<String>("operationId") ?: UUID.randomUUID().toString().also { saved["operationId"] = it }
    private val linkOperationId = saved.get<String>("linkOperationId")
        ?: UUID.randomUUID().toString().also { saved["linkOperationId"] = it }
    val quote = InstrumentQuoteEditor(viewModelScope, quotes, saved, object : InstrumentQuoteEditor.QuoteFormAccess {
        override val isNew get() = instrumentId == null
        override fun symbol() = state.value.symbol
        override fun prefill(name: String, code: String, currency: Currency?, priceE5: Long?) = update { form ->
            form.copy(name = form.name.ifBlank { name }, symbol = form.symbol.ifBlank { code },
                currency = currency ?: form.currency,
                priceInput = if (priceE5 != null && form.priceInput.isBlank()) priceText(priceE5) else form.priceInput)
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
        saved["locked"] ?: false, saved["symbolLocked"] ?: false,
        saved["confirmed"] ?: false, saved["loaded"] ?: false))
    val state = mutable.asStateFlow()
    init {
        if (!state.value.loaded) viewModelScope.launch {
            try {
                val instrument = instrumentId?.let { instruments.observeInstrument(it).first() ?: throw DomainException(ErrorCode.NOT_FOUND) }
                // Daily updates take over from prices typed by hand, which the editor says when they exist.
                if (instrument != null) quote.load(instrument.quoteLink, instruments.observePriceHistory(instrument.id, Int.MAX_VALUE)
                    .first().any { it.source == PriceSource.MANUAL || it.source == PriceSource.TRADE })
                updateInternal(if (instrument == null) state.value.copy(loaded = true) else InstrumentEditUiState(instrument.name,
                    instrument.symbol, instrument.typeId, instrument.currency,
                    priceText(instrument.currentPriceE5),
                    instrument.revision, instrument.currencyLocked, instrument.symbolLocked, false, true))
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
        saved["confirmed"] = value.currencyPriceConfirmed
        saved["loaded"] = value.loaded
    }
    fun update(transform: (InstrumentEditUiState) -> InstrumentEditUiState) {
        if (submission.value.editable) updateInternal(transform(state.value))
    }
    /** Saves; with the history chosen, the EODHD call is confirmed first and this runs again from the confirmation. */
    fun submit() {
        val link = quote.state.value
        if (link.blocking(state.value.currency)) return
        if (link.fetchHistory && !quote.historyConfirmed) {
            quote.askHistory()
            return
        }
        session.submit { saveCommand() }
    }

    /** Confirms the EODHD call asked about; a confirmed history goes on to save. */
    fun confirmQuoteAsk() {
        val history = quote.state.value.ask is QuoteEodhdAsk.History
        quote.confirmAsk()
        if (history) submit()
    }

    private fun saveCommand(): SaveInstrument {
        val input = state.value
        return SaveInstrument(operationId, instrumentId, input.expectedRevision, input.name, input.symbol,
            input.typeId ?: throw DomainException(ErrorCode.NOT_FOUND), input.currency.code,
            R.parse_units(input.priceInput, 5), input.currencyPriceConfirmed)
    }

    /**
     * Saves the instrument and sets its link as one request, each step with its own operation so a retry after an
     * unknown result neither repeats nor skips one. Removing the link or its daily update goes first, as the price and
     * currency it locked may change in the same save; a new link goes after, once the instrument exists. Then the
     * history is fetched once and a daily update just turned on starts.
     */
    private inner class LinkingCommands(private val real: FinancialCommands) : FinancialCommands {
        override suspend fun execute(command: FinancialCommand): OperationResult {
            val save = command as SaveInstrument
            val plan = quote.state.value
            val link = plan.link
            val saved = if (!plan.changed) real.operationResult(save.operation_id) ?: real.execute(save) else {
                val original = plan.original
                val loosening = original != null && (link == null || (original.autoUpdate && !link.autoUpdate))
                val id = save.instrumentId
                if (loosening && id != null) setLink(id, link)
                val result = real.operationResult(save.operation_id)
                    ?: real.execute(if (loosening && id != null) save.copy(expectedRevision = revision(id)) else save)
                if (!loosening || id == null) setLink(result.id, link)
                result
            }
            quote.afterSave(saved.id, plan.fetchHistory, plan.autoTurningOn)
            return saved
        }

        // Each step checks its own operation, so a retry always runs through them.
        override suspend fun operationResult(operationId: String): OperationResult? = null

        private suspend fun setLink(id: Long, link: dev.valnook.domain.quote.InstrumentQuoteLink?) {
            if (real.operationResult(linkOperationId) != null) return
            real.execute(SetInstrumentQuoteLink(linkOperationId, id, revision(id), link))
        }

        private suspend fun revision(id: Long) =
            (instruments.observeInstrument(id).first() ?: throw DomainException(ErrorCode.NOT_FOUND)).revision
    }

    /** True once the save succeeded and its history result, if any, has been seen. */
    fun consumeSuccess(): Boolean {
        if (quote.state.value.outcome != null) return false
        if (submission.value.phase != SubmissionPhase.SUCCEEDED || saved.get<Boolean>("consumed") == true) return false
        saved["consumed"] = true
        return true
    }
}
