package dev.valnook.feature.investments

import androidx.lifecycle.*
import dev.valnook.domain.calculation.AssetValuation
import dev.valnook.domain.calculation.InvestmentProfitCalculator
import dev.valnook.domain.calculation.PriceRange
import dev.valnook.domain.calculation.PriceSummary
import dev.valnook.domain.calculation.PriceTrend
import dev.valnook.domain.command.SubmissionPhase
import dev.valnook.domain.command.SubmissionSession
import dev.valnook.domain.coroutines.runCatchingCancellable
import dev.valnook.domain.model.*
import dev.valnook.domain.money.DecimalRules
import dev.valnook.domain.quote.PriceSource
import dev.valnook.domain.quote.QuoteAccount
import dev.valnook.domain.quote.QuoteFetchResult
import dev.valnook.domain.quote.QuoteSync
import dev.valnook.domain.quote.QuoteSyncError
import dev.valnook.domain.quote.QuoteSyncException
import dev.valnook.domain.quote.QuoteSyncStatus
import dev.valnook.domain.quote.UnavailableQuoteSync
import dev.valnook.domain.repository.*
import kotlinx.coroutines.launch
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.*
import java.math.BigDecimal
import java.math.RoundingMode
import java.time.Clock
import java.time.YearMonth

/** One account's position in the instrument; a closed one still counts for what it realized. */
data class InstrumentHolding(val account: SavingsAccount, val position: Investment, val profit: InvestmentProfit,
    val marketValue: BigDecimal)

/** Sums over every account. One instrument has one currency, so the amounts add up as they are. */
data class InstrumentTotals(val quantityE8: Long, val marketValue: BigDecimal, val cost: BigDecimal?,
    val average: BigDecimal?, val realized: BigDecimal?, val unrealized: BigDecimal?, val unrealizedPercent: BigDecimal?,
    val dividends: BigDecimal = BigDecimal.ZERO)

sealed interface InstrumentDetailState {
    data object Loading : InstrumentDetailState
    data object Failed : InstrumentDetailState
    data object Missing : InstrumentDetailState
    /**
     * [accounts] are every account, in their order, for choosing where to buy. [prices] are the last price of each
     * recorded day, newest first; [trend] is what the chart draws of them.
     */
    data class Ready(val instrument: Instrument, val holdings: List<InstrumentHolding>, val accounts: List<SavingsAccount>,
        val totals: InstrumentTotals, val prices: List<InstrumentPricePoint>,
        val trend: PriceTrendView = PriceTrendView.EMPTY) : InstrumentDetailState
}

/**
 * The price trend as drawn: [range] is the one shown, which is [PriceRange.ALL] when the chosen range holds fewer than
 * two prices; [points] are oldest first and thinned to at most [PriceTrend.MAX_DRAWN_POINTS]; [summary] covers every
 * price in the range, so thinning never changes what is read out. [choosable] is false while one price is all there is
 * and every range would look the same. [tradingDays] spaces the points evenly, as market closes come one per trading
 * day and weekends would otherwise show as gaps; it is set when the range holds a close from a service. [sources] are
 * where the range's prices came from, for naming the services.
 */
data class PriceTrendView(val range: PriceRange, val points: List<InstrumentPricePoint>, val summary: PriceSummary?,
    val choosable: Boolean, val tradingDays: Boolean = false, val sources: Set<PriceSource> = emptySet()) {
    companion object { val EMPTY = PriceTrendView(PriceRange.ALL, emptyList(), null, false) }
}

/** Which range each instrument's price trend showed last. Kept on this device only, never in a backup. */
interface PriceRangeMemory {
    fun read(instrumentId: Long): PriceRange?
    fun write(instrumentId: Long, range: PriceRange)

    /** Remembers nothing: every visit opens at [DEFAULT_PRICE_RANGE]. */
    object None : PriceRangeMemory {
        override fun read(instrumentId: Long): PriceRange? = null
        override fun write(instrumentId: Long, range: PriceRange) = Unit
    }
}

/** The range a trend opens at before one is chosen for the instrument. */
val DEFAULT_PRICE_RANGE = PriceRange.ONE_YEAR

/** Where getting the instrument's past closes from EODHD stands. */
sealed interface HistoryStep {
    data object Idle : HistoryStep
    /** Reading the calls left before asking; free. */
    data object Checking : HistoryStep
    /** [account] is null when the calls left could not be read; the user may still go on. */
    data class Confirm(val account: QuoteAccount?) : HistoryStep
    data object Running : HistoryStep
    data class Done(val result: QuoteFetchResult) : HistoryStep
    data class Failed(val error: QuoteSyncError) : HistoryStep
}

/** The price dialog's input and its one request. */
class PriceEditor(val operationId: String, val instrument: Instrument, val session: SubmissionSession) {
    val input = MutableStateFlow(priceText(instrument.currentPriceE5))
    fun update(value: String) { if (session.state.value.editable) input.value = value }
}

data class InstrumentTradesState(val rows: List<Trade> = emptyList(), val hasMore: Boolean = false,
    val loaded: Boolean = false, val failed: Boolean = false)

/**
 * The one page of an instrument, whichever way it was opened: its totals over every account, each account's share,
 * its recent prices and its trades a month at a time, all accounts or one.
 */
class InstrumentDetailViewModel(val instrumentId: Long, overview: OverviewRepository,
    private val investments: InvestmentRepository, instruments: InstrumentRepository,
    private val saved: SavedStateHandle, private val clock: Clock,
    private val commands: FinancialCommands? = null, private val ranges: PriceRangeMemory = PriceRangeMemory.None,
    private val quotes: QuoteSync = UnavailableQuoteSync,
    private val ledgerZone: StateFlow<java.time.ZoneId> = MutableStateFlow(clock.zone)) : ViewModel() {
    val month = saved.getStateFlow("ledgerMonth", YearMonth.now(clock).toString())
    /** The account whose trades are shown, or null for all of them. */
    val accountFilter = saved.getStateFlow<Long?>("accountFilter", null)
    fun selectMonth(value: YearMonth) { saved["ledgerMonth"] = value.toString() }
    fun selectAccount(id: Long?) { saved["accountFilter"] = id }

    /** The range chosen for this instrument's trend; the trend itself may fall back to every price. */
    val priceRange = MutableStateFlow(ranges.read(instrumentId) ?: DEFAULT_PRICE_RANGE)
    fun selectPriceRange(range: PriceRange) {
        priceRange.value = range
        ranges.write(instrumentId, range)
    }

    // Read once per change for both the page and the account filter. A failure travels as a value: shared flows
    // do not pass errors on, and the page shows it as Failed.
    private val snapshots = overview.observeSnapshot().map { Result.success(it) }.catch { emit(Result.failure(it)) }
        .shareIn(viewModelScope, SharingStarted.WhileSubscribed(0), replay = 1)

    // Every recorded day: the chosen range is cut from them here, not in the query.
    val state: StateFlow<InstrumentDetailState> = combine(snapshots.map { it.getOrThrow() },
        instruments.observePriceHistory(instrumentId, Int.MAX_VALUE).catch { emit(emptyList()) },
        investments.observeInstrumentDividends(instrumentId).catch { emit(0L) }, priceRange) { snapshot, prices, dividends, range ->
        build(snapshot, prices, dividends, range)
    }.flowOn(Dispatchers.Default).catch { emit(InstrumentDetailState.Failed) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(0), InstrumentDetailState.Loading)

    private fun build(snapshot: AssetSnapshot, prices: List<InstrumentPricePoint>, dividendsMinor: Long,
        range: PriceRange): InstrumentDetailState {
        val instrument = snapshot.instruments.firstOrNull { it.id == instrumentId } ?: return InstrumentDetailState.Missing
        val order = snapshot.accounts.withIndex().associate { it.value.id to it.index }
        val accounts = snapshot.accounts.associateBy { it.id }
        val holdings = snapshot.positions.filter { it.instrumentId == instrumentId && (it.holding_quantity_e8 > 0 || it.isClosed) }
            .mapNotNull { position -> accounts[position.account_id]?.let { account ->
                InstrumentHolding(account, position, InvestmentProfitCalculator.fromReadModel(position),
                    if (position.holding_quantity_e8 > 0) AssetValuation.marketValue(position) else BigDecimal.ZERO)
            } }
            // Held first, largest first; closed ones after, in the accounts' order.
            .sortedWith(compareByDescending<InstrumentHolding> { it.position.holding_quantity_e8 > 0 }
                .thenByDescending { it.marketValue }.thenBy { order[it.account.id] ?: Int.MAX_VALUE })
        return InstrumentDetailState.Ready(instrument, holdings, snapshot.accounts,
            totals(holdings).copy(dividends = BigDecimal.valueOf(dividendsMinor, instrument.currency.fraction_digits)), prices,
            trend(instrument, prices, range))
    }

    private fun trend(instrument: Instrument, prices: List<InstrumentPricePoint>, range: PriceRange): PriceTrendView {
        // Before any recorded price, today's price stands alone. Reversed before a stable sort, so prices at one
        // moment keep their record order.
        val oldestFirst = prices.ifEmpty { listOf(InstrumentPricePoint(instrument.priceUpdatedAtMs, instrument.currentPriceE5)) }
            .asReversed().sortedBy { it.atMs }
        val window = PriceTrend.window(oldestFirst, range, clock.millis())
        val sources = window.points.mapTo(mutableSetOf()) { it.source }
        return PriceTrendView(window.range, PriceTrend.sample(window.points), PriceTrend.summary(window.points),
            choosable = oldestFirst.size >= 2,
            tradingDays = PriceSource.EODHD in sources || PriceSource.FINNHUB in sources, sources = sources)
    }

    private fun totals(holdings: List<InstrumentHolding>): InstrumentTotals {
        val held = holdings.filter { it.position.holding_quantity_e8 > 0 }
        fun sum(values: List<BigDecimal?>): BigDecimal? =
            if (values.any { it == null }) null else values.fold(BigDecimal.ZERO) { total, value -> total + value!! }
        val quantity = held.fold(0L) { total, it -> Math.addExact(total, it.position.holding_quantity_e8) }
        val cost = sum(held.map { it.profit.remainingCost })
        val unrealized = sum(held.map { it.profit.unrealized })
        return InstrumentTotals(quantity, held.fold(BigDecimal.ZERO) { total, it -> total + it.marketValue }, cost,
            cost?.takeIf { quantity > 0 }?.divide(BigDecimal.valueOf(quantity, 8), 10, RoundingMode.HALF_UP),
            sum(holdings.map { it.profit.realized }), unrealized,
            if (cost != null && unrealized != null && cost.signum() > 0)
                unrealized.multiply(BigDecimal(100)).divide(cost, 6, RoundingMode.HALF_UP) else null)
    }

    /** The filtered account's position; [NO_POSITION] when it has none, so nothing is shown. */
    private val source = combine(accountFilter, snapshots.mapNotNull { it.getOrNull() }) { filter, snapshot ->
        filter?.let { id -> snapshot.positions.firstOrNull { it.instrumentId == instrumentId && it.account_id == id }?.id ?: NO_POSITION }
    }.distinctUntilChanged()

    private val requests = MutableStateFlow(0)
    private var loadedKey: String? = null
    private var loadedRequest = 0
    private var loadedTrades = emptyList<Trade>()
    private var hasMore = false

    @OptIn(ExperimentalCoroutinesApi::class)
    val trades: StateFlow<InstrumentTradesState> = combine(source.flatMapLatest { position ->
        when (position) {
            null -> investments.observeInstrumentTradeRevision(instrumentId)
            NO_POSITION -> flowOf("")
            else -> investments.observe_trade_revision(position).map { it.toString() }
        }.map { position to it }
    }, requests, month, ledgerZone) { (position, revision), request, month, zone ->
        val range = LedgerMonth(YearMonth.parse(month), zone)
        suspend fun page(cursor: TradeCursor?): List<Trade> = when (position) {
            null -> investments.instrumentTradeMonthPage(instrumentId, range, cursor, PAGE_SIZE)
            NO_POSITION -> emptyList()
            else -> investments.tradeMonthPage(position, range, cursor, PAGE_SIZE)
        }
        val key = "$position|$revision|$month|${zone.id}"
        if (key != loadedKey) {
            loadedTrades = page(null)
            loadedKey = key
            loadedRequest = request
            hasMore = loadedTrades.size == PAGE_SIZE
        } else if (request != loadedRequest && hasMore) {
            val next = loadedTrades.lastOrNull()?.let { page(TradeCursor(it.occurred_at_ms, it.id)) }.orEmpty()
            loadedTrades = (loadedTrades + next).distinctBy { it.id }
            loadedRequest = request
            hasMore = next.size == PAGE_SIZE
        }
        InstrumentTradesState(loadedTrades, hasMore, true)
    }.catch { emit(InstrumentTradesState(loaded = true, failed = true)) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(0), InstrumentTradesState())

    fun loadMore() { requests.value++ }

    /** The keys, the daily update's switch and each linked instrument's last update, for the price sources card. */
    val quoteStatus: StateFlow<QuoteSyncStatus> = quotes.observeStatus().catch { emit(QuoteSyncStatus()) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(0), QuoteSyncStatus())

    /** How many trading days the daily update missed for this instrument. */
    val missingDays: StateFlow<Int> = quotes.observeGaps().map { gaps ->
        gaps.filter { it.instrumentId == instrumentId }.sumOf { it.days.size }
    }.catch { emit(0) }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(0), 0)

    val history = MutableStateFlow<HistoryStep>(HistoryStep.Idle)

    /** Reads the calls left, then asks to confirm; see [confirmHistory]. */
    fun askHistory() {
        if (history.value != HistoryStep.Idle) return
        history.value = HistoryStep.Checking
        viewModelScope.launch {
            history.value = HistoryStep.Confirm(runCatchingCancellable { quotes.account() }.getOrNull())
        }
    }

    /** Gets every close EODHD has. It runs to its end and is stored even after this page is closed. */
    fun confirmHistory() {
        if (history.value !is HistoryStep.Confirm) return
        history.value = HistoryStep.Running
        viewModelScope.launch {
            val result = runCatchingCancellable { quotes.fetchHistory(instrumentId) }
            history.value = result.fold({ HistoryStep.Done(it) }, {
                HistoryStep.Failed((it as? QuoteSyncException)?.error ?: QuoteSyncError.STORAGE)
            })
        }
    }

    /** Cancels the confirmation or closes the result; a request on its way is left to finish. */
    fun dismissHistory() {
        if (history.value != HistoryStep.Running) history.value = HistoryStep.Idle
    }

    /** Open while the price dialog is shown; each opening is a new request. */
    val priceEditor = MutableStateFlow<PriceEditor?>(null)

    fun openPriceEditor() {
        val ready = state.value as? InstrumentDetailState.Ready ?: return
        // Its price comes from Finnhub every day and cannot be set by hand.
        if (ready.instrument.priceSynced) return
        val commands = commands ?: return
        priceEditor.value = PriceEditor(java.util.UUID.randomUUID().toString(), ready.instrument,
            SubmissionSession(commands, viewModelScope))
    }

    /** Kept open while saving, so an answer is not lost. */
    fun closePriceEditor() {
        if (priceEditor.value?.session?.state?.value?.phase != SubmissionPhase.WORKING) priceEditor.value = null
    }

    fun savePrice() {
        val editor = priceEditor.value ?: return
        editor.session.submit {
            // Saved by hand, so the same price still counts as today's update and is drawn.
            UpdateInstrumentPrices(editor.operationId, listOf(InstrumentPriceChange(editor.instrument.id,
                editor.instrument.revision, DecimalRules.parse_units(editor.input.value.trim(), 5))), recordUnchanged = true)
        }
    }

    companion object {
        const val PAGE_SIZE = 50
        private const val NO_POSITION = -1L
    }
}
