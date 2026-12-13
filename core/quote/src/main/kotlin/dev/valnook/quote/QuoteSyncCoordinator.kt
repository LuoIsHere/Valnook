package dev.valnook.quote

import androidx.room.withTransaction
import dev.valnook.data.database.InstrumentQuoteLinkEntity
import dev.valnook.data.database.InstrumentQuoteStateEntity
import dev.valnook.data.database.QuoteGapEntity
import dev.valnook.data.database.QuoteGapStatus
import dev.valnook.data.database.QuoteLocalStateEntity
import dev.valnook.data.database.ValnookDatabase
import dev.valnook.data.quote.QuoteKeyStore
import dev.valnook.data.transaction.RoomFinancialCommands
import dev.valnook.domain.coroutines.runCatchingCancellable
import dev.valnook.domain.model.DomainException
import dev.valnook.domain.quote.FinnhubQuote
import dev.valnook.domain.quote.InstrumentQuoteStatus
import dev.valnook.domain.quote.QuoteAccount
import dev.valnook.domain.quote.QuoteException
import dev.valnook.domain.quote.QuoteFetchResult
import dev.valnook.domain.quote.QuoteGap
import dev.valnook.domain.quote.QuoteProviderId
import dev.valnook.domain.quote.QuoteRules
import dev.valnook.domain.quote.QuoteSearchResult
import dev.valnook.domain.quote.QuoteSync
import dev.valnook.domain.quote.QuoteSyncError
import dev.valnook.domain.quote.QuoteSyncException
import dev.valnook.domain.quote.QuoteSyncNotice
import dev.valnook.domain.quote.QuoteSyncStatus
import dev.valnook.domain.quote.QuotedClose
import dev.valnook.domain.quote.QuotedSeries
import dev.valnook.domain.quote.UnavailableQuoteSync
import dev.valnook.domain.repository.ApplyQuotedCloses
import dev.valnook.domain.repository.CommandSource
import java.time.Clock
import java.time.Instant
import java.util.UUID
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Runs a write of price data under the session owner's write lock, so it never interleaves with restore, clear or
 * another local write. Requests to the services always happen outside it.
 */
fun interface QuoteWriteGate {
    suspend fun write(block: suspend () -> Unit)
}

/** What started a daily update. Only [START] waits for a new trading day and for 30 minutes after a failure. */
enum class QuoteSyncTrigger { START, ENABLED, MANUAL }

enum class QuoteSyncOutcome { SKIPPED, SUCCEEDED, FAILED, DISCARDED }

/** The session manager's view of price data for the real data. */
interface QuoteSyncEngine {
    fun observeStatus(): Flow<QuoteSyncStatus>
    fun observeNotice(): Flow<QuoteSyncNotice?>
    fun consumeNotice(id: String)
    fun observeGaps(): Flow<List<QuoteGap>>
    /** Supplies the gate for the daily update's writes. Called once by the session owner. */
    fun attach(gate: QuoteWriteGate)
    /** Starts a daily update in the background; failures end up in the status and a notice. */
    fun request(trigger: QuoteSyncTrigger)
    suspend fun sync(trigger: QuoteSyncTrigger): QuoteSyncOutcome
    /** The user's actions, writing through [gate], which checks the caller's session. */
    fun actions(gate: QuoteWriteGate): QuoteSync
}

object DisabledQuoteSyncEngine : QuoteSyncEngine {
    override fun observeStatus(): Flow<QuoteSyncStatus> = flowOf(QuoteSyncStatus())
    override fun observeNotice(): Flow<QuoteSyncNotice?> = flowOf(null)
    override fun consumeNotice(id: String) = Unit
    override fun observeGaps(): Flow<List<QuoteGap>> = flowOf(emptyList())
    override fun attach(gate: QuoteWriteGate) = Unit
    override fun request(trigger: QuoteSyncTrigger) = Unit
    override suspend fun sync(trigger: QuoteSyncTrigger) = QuoteSyncOutcome.SKIPPED
    override fun actions(gate: QuoteWriteGate): QuoteSync = UnavailableQuoteSync
}

fun createQuoteSyncCoordinator(database: ValnookDatabase, keys: QuoteKeyStore, clock: Clock): QuoteSyncEngine {
    val http = QuoteHttp()
    return QuoteSyncCoordinator(database, keys, FinnhubClient(http), EodhdClient(http), clock)
}

/**
 * Price data for the real data.
 *
 * The daily update asks Finnhub once per instrument set to update daily, after 22:00 UTC, when the day's US close is
 * final. It stores the close of the trading day Finnhub's time names, unless that day is not final yet or already
 * stored, and records the weekdays since the last stored close as possibly missing. Nothing is fetched to fill them:
 * the user decides whether to spend EODHD calls on that.
 *
 * EODHD is only asked when the user acts, after confirming. Its closes replace the typed prices from their first day
 * on, except when filling gaps, which only adds days.
 *
 * Every write runs [ApplyQuotedCloses] as a system command and is dropped when a restore, the instrument's codes or
 * the instrument itself changed while the request was out.
 */
internal class QuoteSyncCoordinator(
    private val db: ValnookDatabase,
    private val keys: QuoteKeyStore,
    private val finnhub: FinnhubClient,
    private val eodhd: EodhdClient,
    private val clock: Clock,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
) : QuoteSyncEngine {
    private val running = MutableStateFlow(false)
    private val notice = MutableStateFlow<QuoteSyncNotice?>(null)
    private val singleFlight = Mutex()
    /** EODHD actions one at a time, so a second tap never spends a second call on the same days. */
    private val eodhdFlight = Mutex()
    private val pending = AtomicReference<QuoteSyncTrigger?>(null)
    private val commands = RoomFinancialCommands(db, clock)
    @Volatile private var gate = QuoteWriteGate { it() }

    override fun observeStatus(): Flow<QuoteSyncStatus> = combine(
        db.invalidationTracker.createFlow("quote_local_state", "instrument_quote_state").map { readStatus() },
        keys.saved,
        running,
    ) { status, saved, active -> status.copy(savedKeys = saved, running = active) }.flowOn(Dispatchers.IO)

    override fun observeNotice(): Flow<QuoteSyncNotice?> = notice

    override fun consumeNotice(id: String) {
        notice.update { if (it?.id == id) null else it }
    }

    override fun observeGaps(): Flow<List<QuoteGap>> =
        db.invalidationTracker.createFlow("quote_gaps", "instruments", "instrument_quote_links")
            .map { readGaps() }.flowOn(Dispatchers.IO)

    override fun attach(gate: QuoteWriteGate) {
        this.gate = gate
    }

    override fun request(trigger: QuoteSyncTrigger) {
        scope.launch { runCatching { sync(trigger) } }
    }

    override suspend fun sync(trigger: QuoteSyncTrigger): QuoteSyncOutcome {
        if (!singleFlight.tryLock()) {
            // The running update read the switch and the links before this arrived; run once more after it.
            if (trigger != QuoteSyncTrigger.START) pending.set(trigger)
            return QuoteSyncOutcome.SKIPPED
        }
        try {
            running.value = true
            return daily(trigger)
        } finally {
            running.value = false
            singleFlight.unlock()
            pending.getAndSet(null)?.let(::request)
        }
    }

    override fun actions(gate: QuoteWriteGate): QuoteSync = Actions(gate)

    // ---- Daily update (Finnhub) ----

    private suspend fun daily(trigger: QuoteSyncTrigger): QuoteSyncOutcome {
        val now = clock.millis()
        val state = db.quotes().localState() ?: QuoteLocalStateEntity()
        if (!state.auto_enabled) return QuoteSyncOutcome.SKIPPED
        val eligible = QuoteRules.eligibleTradingDay(now)
        if (!due(trigger, state, eligible, now)) return QuoteSyncOutcome.SKIPPED
        val restore = restoreId()
        val links = db.quotes().links().filter { it.auto_update && it.finnhub_symbol != null }
        if (links.isEmpty()) return finish(restore, eligible, now, emptyMap(), trigger, keyAccepted = false)
        val key = keys.read(QuoteProviderId.FINNHUB)
            ?: return stop(trigger, restore, now, QuoteSyncError.NO_KEY, checkedDay = eligible)
        val refused = linkedMapOf<String, QuoteSyncError>()
        for (link in links) {
            val symbol = link.finnhub_symbol ?: continue
            val quote = try {
                finnhub.quote(key, symbol)
            } catch (error: QuoteException) {
                when (val reason = QuoteSyncError.of(error.error)) {
                    QuoteSyncError.NOT_FOUND, QuoteSyncError.NOT_COVERED -> {
                        if (!markInstrument(restore, link.instrument_id, now, reason)) return QuoteSyncOutcome.DISCARDED
                        db.instruments().instrument(link.instrument_id)?.let { refused[it.name] = reason }
                        continue
                    }
                    QuoteSyncError.KEY_INVALID ->
                        return stop(trigger, restore, now, reason, checkedDay = eligible, keyRefused = true)
                    else -> return stop(trigger, restore, now, reason, checkedDay = null)
                }
            }
            val day = QuoteRules.closeDay(quote.tSeconds)
            // A time on a day whose close is not final yet is a price from a session still running: not stored.
            val stored = if (QuoteRules.isFinal(day, now)) storeDaily(restore, link, symbol, day, quote, now)
                else markInstrument(restore, link.instrument_id, now, null)
            if (!stored) return QuoteSyncOutcome.DISCARDED
        }
        return finish(restore, eligible, now, refused, trigger, keyAccepted = true)
    }

    /** Stores Finnhub's close for [day] unless a close for it or a later day is there already. */
    private suspend fun storeDaily(restore: String?, link: InstrumentQuoteLinkEntity, symbol: String, day: Long,
        quote: FinnhubQuote, now: Long): Boolean {
        var stored = false
        try {
            gate.write {
                db.withTransaction {
                    if (restoreId() != restore) return@withTransaction
                    val current = db.quotes().link(link.instrument_id)
                    val instrument = db.instruments().instrument(link.instrument_id)
                    if (current?.finnhub_symbol != symbol || !current.auto_update || instrument == null) {
                        stored = true
                        return@withTransaction
                    }
                    val lastDay = lastCloseDay(link.instrument_id)
                    if (lastDay == null || day > lastDay) {
                        commands.execute(ApplyQuotedCloses(UUID.randomUUID().toString(), instrument.id,
                            instrument.revision, QuoteProviderId.FINNHUB, listOf(QuotedClose(day, quote.priceE5))),
                            CommandSource.SYSTEM)
                        val missing = if (lastDay == null) emptyList() else QuoteRules.missingWeekdays(lastDay, day)
                        if (missing.isNotEmpty()) db.quotes().insertGaps(listOf(QuoteGapEntity(
                            instrument_id = instrument.id, from_day = missing.first(), to_day = missing.last(),
                            status = QuoteGapStatus.PENDING, created_at_ms = now)))
                    }
                    saveInstrumentState(instrument.id, maxOf(day, lastDay ?: day), now, null)
                    stored = true
                }
            }
        } catch (_: DomainException) {
            // The instrument changed in a way the command refuses; the next update tries again.
            return markInstrument(restore, link.instrument_id, now, QuoteSyncError.CHANGED)
        } catch (_: android.database.SQLException) {
            return markInstrument(restore, link.instrument_id, now, QuoteSyncError.STORAGE)
        }
        return stored
    }

    private suspend fun markInstrument(restore: String?, instrumentId: Long, now: Long, error: QuoteSyncError?): Boolean {
        var recorded = false
        gate.write {
            db.withTransaction {
                if (restoreId() != restore) return@withTransaction
                if (db.quotes().link(instrumentId) != null) {
                    saveInstrumentState(instrumentId, db.quotes().instrumentState(instrumentId)?.last_close_day, now, error)
                }
                recorded = true
            }
        }
        return recorded
    }

    /** Records a finished update; [keyAccepted] when Finnhub answered its requests, which shows the key works. */
    private suspend fun finish(restore: String?, eligible: Long, now: Long, refused: Map<String, QuoteSyncError>,
        trigger: QuoteSyncTrigger, keyAccepted: Boolean): QuoteSyncOutcome {
        var recorded = false
        gate.write {
            db.withTransaction {
                if (restoreId() != restore) return@withTransaction
                val state = db.quotes().localState() ?: QuoteLocalStateEntity()
                db.quotes().saveLocalState(state.copy(last_checked_day = eligible, last_run_at_ms = now,
                    last_error = null, finnhub_key_verified = state.finnhub_key_verified || keyAccepted))
                recorded = true
            }
        }
        if (!recorded) return QuoteSyncOutcome.DISCARDED
        if (refused.isNotEmpty() && trigger != QuoteSyncTrigger.MANUAL) {
            notice.value = QuoteSyncNotice(UUID.randomUUID().toString(), null, refused)
        }
        return QuoteSyncOutcome.SUCCEEDED
    }

    /**
     * Records why the update stopped. With [checkedDay] the day counts as checked, so the same stop is not met (and
     * reported) again before the next trading day: a missing or refused key. Other failures are tried again later.
     */
    private suspend fun stop(trigger: QuoteSyncTrigger, restore: String?, now: Long, error: QuoteSyncError,
        checkedDay: Long?, keyRefused: Boolean = false): QuoteSyncOutcome {
        var recorded = false
        gate.write {
            db.withTransaction {
                if (restoreId() != restore) return@withTransaction
                val state = db.quotes().localState() ?: QuoteLocalStateEntity()
                db.quotes().saveLocalState(state.copy(last_run_at_ms = now, last_error = error.name,
                    last_checked_day = checkedDay ?: state.last_checked_day,
                    finnhub_key_verified = state.finnhub_key_verified && !keyRefused))
                recorded = true
            }
        }
        if (!recorded) return QuoteSyncOutcome.DISCARDED
        if (trigger != QuoteSyncTrigger.MANUAL) notice.value = QuoteSyncNotice(UUID.randomUUID().toString(), error, emptyMap())
        return QuoteSyncOutcome.FAILED
    }

    // ---- The user's actions ----

    private inner class Actions(private val userGate: QuoteWriteGate) : QuoteSync {
        override fun observeStatus() = this@QuoteSyncCoordinator.observeStatus()
        override fun observeNotice() = this@QuoteSyncCoordinator.observeNotice()
        override suspend fun consumeNotice(id: String) = this@QuoteSyncCoordinator.consumeNotice(id)
        override fun observeGaps() = this@QuoteSyncCoordinator.observeGaps()

        override suspend fun saveKey(provider: QuoteProviderId, key: String) {
            val text = key.trim()
            if (text.isEmpty() || text.length > MAX_KEY || text.any { it.isWhitespace() }) {
                throw QuoteSyncException(QuoteSyncError.KEY_INVALID)
            }
            userGate.write {
                keys.write(provider, text)
                updateState { state -> keyChanged(state, provider, verified = false) }
            }
            if (provider == QuoteProviderId.FINNHUB && autoEnabled()) request(QuoteSyncTrigger.ENABLED)
        }

        override suspend fun clearKey(provider: QuoteProviderId) = userGate.write {
            keys.clear(provider)
            updateState { state -> keyChanged(state, provider, verified = false) }
        }

        override suspend fun verifyKey(provider: QuoteProviderId): QuoteAccount? {
            val account = when (provider) {
                QuoteProviderId.EODHD -> call(provider) { key -> eodhd.user(key) }
                QuoteProviderId.FINNHUB -> {
                    try {
                        call(provider) { key -> finnhub.quote(key, CHECK_SYMBOL) }
                    } catch (error: QuoteSyncException) {
                        // Any answer but 401 shows the key was taken.
                        if (error.error != QuoteSyncError.NOT_FOUND && error.error != QuoteSyncError.NOT_COVERED) throw error
                    }
                    null
                }
            }
            userGate.write { updateState { state -> keyChanged(state, provider, verified = true) } }
            if (provider == QuoteProviderId.FINNHUB && autoEnabled()) request(QuoteSyncTrigger.ENABLED)
            return account
        }

        override suspend fun setAutoEnabled(on: Boolean) {
            userGate.write { updateState { it.copy(auto_enabled = on) } }
            if (on) request(QuoteSyncTrigger.ENABLED)
        }

        override suspend fun dismissNotice() = userGate.write { updateState { it.copy(notice_dismissed = true) } }

        override suspend fun refreshNow() {
            userGate.write {}
            sync(QuoteSyncTrigger.MANUAL)
        }

        override suspend fun account(): QuoteAccount = call(QuoteProviderId.EODHD) { key -> eodhd.user(key) }

        override suspend fun searchFinnhub(query: String): List<QuoteSearchResult> =
            call(QuoteProviderId.FINNHUB) { key -> finnhub.search(key, query) }

        override suspend fun searchEodhd(query: String): List<QuoteSearchResult> =
            call(QuoteProviderId.EODHD) { key -> eodhd.search(key, query) }

        override suspend fun finnhubQuote(symbol: String): FinnhubQuote =
            call(QuoteProviderId.FINNHUB) { key -> finnhub.quote(key, symbol) }

        override suspend fun fetchHistory(instrumentId: Long): QuoteFetchResult = eodhdFlight.withLock {
            val (restore, symbol) = eodhdTarget(instrumentId)
            val series = call(QuoteProviderId.EODHD) { key -> eodhd.eod(key, symbol, HISTORY_FROM_DAY) }
            store(restore, instrumentId, symbol, series, replace = true, gapIds = emptyList())
        }

        override suspend fun updateFromEodhd(instrumentId: Long): QuoteFetchResult = eodhdFlight.withLock {
            val (restore, symbol) = eodhdTarget(instrumentId)
            val from = lastCloseDay(instrumentId)?.plus(1)
            if (from != null && from > QuoteRules.utcDay(clock.millis())) return@withLock QuoteFetchResult(0, null, null, false)
            val series = call(QuoteProviderId.EODHD) { key -> eodhd.eod(key, symbol, from) }
            store(restore, instrumentId, symbol, series, replace = true, gapIds = emptyList())
        }

        override suspend fun fillGaps(ids: List<Long>): QuoteFetchResult = eodhdFlight.withLock {
            var total = QuoteFetchResult(0, null, null, false)
            for ((instrumentId, gaps) in db.quotes().pendingGaps(ids).groupBy { it.instrument_id }) {
                // Instruments without an EODHD code can only be ignored; the screen does not offer them here.
                if (db.quotes().link(instrumentId)?.eodhd_symbol == null) continue
                val (restore, symbol) = eodhdTarget(instrumentId)
                val from = gaps.minOf { it.from_day }
                val to = gaps.maxOf { it.to_day }
                val series = call(QuoteProviderId.EODHD) { key -> eodhd.eod(key, symbol, from, to) }
                val part = store(restore, instrumentId, symbol, series, replace = false, gapIds = gaps.map { it.id })
                total = QuoteFetchResult(total.stored + part.stored,
                    listOfNotNull(total.firstDay, part.firstDay).minOrNull(),
                    listOfNotNull(total.lastDay, part.lastDay).maxOrNull(), total.truncated || part.truncated)
            }
            total
        }

        override suspend fun ignoreGaps(ids: List<Long>) = userGate.write {
            db.quotes().setGapStatus(ids, QuoteGapStatus.IGNORED)
            Unit
        }

        private suspend fun eodhdTarget(instrumentId: Long): Pair<String?, String> {
            val restore = restoreId()
            val symbol = db.quotes().link(instrumentId)?.eodhd_symbol ?: throw QuoteSyncException(QuoteSyncError.CHANGED)
            return restore to symbol
        }

        /**
         * Stores [series] for the instrument. With [replace] the typed prices from its first day on go; [gapIds] are
         * marked filled whatever came back, since a weekday EODHD has no close for was a holiday.
         */
        private suspend fun store(restore: String?, instrumentId: Long, symbol: String, series: QuotedSeries,
            replace: Boolean, gapIds: List<Long>): QuoteFetchResult {
            val now = clock.millis()
            val closes = finalCloses(series.closes, symbol, now)
            try {
                userGate.write {
                    db.withTransaction {
                        if (restoreId() != restore) throw QuoteSyncException(QuoteSyncError.CHANGED)
                        if (db.quotes().link(instrumentId)?.eodhd_symbol != symbol) {
                            throw QuoteSyncException(QuoteSyncError.CHANGED)
                        }
                        val instrument = db.instruments().instrument(instrumentId)
                            ?: throw QuoteSyncException(QuoteSyncError.CHANGED)
                        if (closes.isNotEmpty()) {
                            commands.execute(ApplyQuotedCloses(UUID.randomUUID().toString(), instrumentId,
                                instrument.revision, QuoteProviderId.EODHD, closes,
                                replaceFrom = closes.first().epochDay.takeIf { replace }), CommandSource.SYSTEM)
                            db.quotes().fillGapsWithin(instrumentId, closes.first().epochDay, closes.last().epochDay)
                        }
                        if (gapIds.isNotEmpty()) db.quotes().setGapStatus(gapIds, QuoteGapStatus.FILLED)
                        val previous = db.quotes().instrumentState(instrumentId)?.last_close_day
                        val last = listOfNotNull(previous, closes.lastOrNull()?.epochDay).maxOrNull()
                        saveInstrumentState(instrumentId, last, now, null)
                    }
                }
            } catch (_: DomainException) {
                throw QuoteSyncException(QuoteSyncError.CHANGED)
            } catch (_: android.database.SQLException) {
                throw QuoteSyncException(QuoteSyncError.STORAGE)
            }
            return QuoteFetchResult(closes.size, closes.firstOrNull()?.epochDay, closes.lastOrNull()?.epochDay,
                series.truncated)
        }

        /** Runs one request with [provider]'s key; a refused key is marked unchecked before the error goes on. */
        private suspend fun <T> call(provider: QuoteProviderId, block: suspend (String) -> T): T {
            val key = keys.read(provider) ?: throw QuoteSyncException(QuoteSyncError.NO_KEY)
            return try {
                block(key)
            } catch (error: QuoteException) {
                val reason = QuoteSyncError.of(error.error)
                if (reason == QuoteSyncError.KEY_INVALID) {
                    runCatchingCancellable {
                        userGate.write { updateState { state -> keyChanged(state, provider, verified = false) } }
                    }
                }
                throw QuoteSyncException(reason)
            }
        }

        private suspend fun updateState(change: (QuoteLocalStateEntity) -> QuoteLocalStateEntity) {
            db.withTransaction { db.quotes().saveLocalState(change(db.quotes().localState() ?: QuoteLocalStateEntity())) }
        }
    }

    // ---- Shared ----

    private suspend fun autoEnabled() = db.quotes().localState()?.auto_enabled == true

    private suspend fun restoreId(): String? = db.audit().maintenanceState().last_restore_attempt_id

    /** The latest trading day with a close from either service: what this device recorded, or what the data holds. */
    private suspend fun lastCloseDay(instrumentId: Long): Long? {
        val recorded = db.quotes().instrumentState(instrumentId)?.last_close_day
        val stored = db.quotes().latestQuotedPriceAt(instrumentId)?.let {
            Instant.ofEpochMilli(it).atZone(clock.zone).toLocalDate().toEpochDay()
        }
        return listOfNotNull(recorded, stored).maxOrNull()
    }

    private suspend fun saveInstrumentState(instrumentId: Long, lastCloseDay: Long?, now: Long, error: QuoteSyncError?) {
        db.quotes().saveInstrumentState(InstrumentQuoteStateEntity(instrumentId, lastCloseDay, now, error?.name))
    }

    private suspend fun readStatus(): QuoteSyncStatus {
        val state = db.quotes().localState() ?: QuoteLocalStateEntity()
        return QuoteSyncStatus(
            available = true,
            verifiedKeys = buildSet {
                if (state.eodhd_key_verified) add(QuoteProviderId.EODHD)
                if (state.finnhub_key_verified) add(QuoteProviderId.FINNHUB)
            },
            autoEnabled = state.auto_enabled,
            noticeDismissed = state.notice_dismissed,
            lastCheckedDay = state.last_checked_day,
            lastRunAtMs = state.last_run_at_ms,
            lastError = QuoteSyncError.named(state.last_error),
            instruments = db.quotes().instrumentStates().associate {
                it.instrument_id to InstrumentQuoteStatus(it.last_close_day, it.last_checked_at_ms,
                    QuoteSyncError.named(it.last_error))
            },
        )
    }

    private suspend fun readGaps(): List<QuoteGap> = db.quotes().pendingGaps().groupBy { it.instrument_id }
        .mapNotNull { (instrumentId, gaps) ->
            val instrument = db.instruments().instrument(instrumentId) ?: return@mapNotNull null
            val days = gaps.flatMap { (it.from_day..it.to_day).filter(QuoteRules::isWeekday) }.distinct().sorted()
            QuoteGap(gaps.map { it.id }, instrumentId, instrument.name, days, db.quotes().link(instrumentId)?.eodhd_symbol)
        }

    companion object {
        const val RETRY_WAIT_MS = 30L * 60 * 1000
        const val MANUAL_DEBOUNCE_MS = 10_000L
        /**
         * 1900-01-01, the start asked for with all of an instrument's history. EODHD says a free account's answer
         * stops at one year only when the start asked for is before that; asked with no start, it says nothing.
         */
        const val HISTORY_FROM_DAY = -25_567L
        private const val MAX_KEY = 256
        /** Asked to check a Finnhub key: always listed, so only a refused key fails. */
        private const val CHECK_SYMBOL = "SPY"

        /**
         * Start-up updates run once per trading day and wait 30 minutes after a failure; a clock set back counts as
         * the wait having passed. Manual updates are spaced 10 seconds apart; turning the switch on always runs.
         */
        internal fun due(trigger: QuoteSyncTrigger, state: QuoteLocalStateEntity, eligible: Long, now: Long): Boolean {
            val sinceRun = state.last_run_at_ms?.let { now - it }
            return when (trigger) {
                QuoteSyncTrigger.START -> state.last_checked_day != eligible &&
                    !(state.last_error != null && sinceRun != null && sinceRun in 0 until RETRY_WAIT_MS)
                QuoteSyncTrigger.MANUAL -> !(sinceRun != null && sinceRun in 0 until MANUAL_DEBOUNCE_MS)
                QuoteSyncTrigger.ENABLED -> true
            }
        }

        /**
         * The closes that are final at [now]: none after today (UTC), and for a US code none of a day before 22:00
         * UTC, when EODHD may still be showing the session in progress. Other markets close earlier in UTC terms.
         */
        internal fun finalCloses(closes: List<QuotedClose>, symbol: String, now: Long): List<QuotedClose> {
            val today = QuoteRules.utcDay(now)
            val us = symbol.endsWith(".US", ignoreCase = true)
            return closes.filter { it.epochDay <= today && (!us || QuoteRules.isFinal(it.epochDay, now)) }
        }

        /** The key-related fields after [provider]'s key was saved, cleared or checked. */
        private fun keyChanged(state: QuoteLocalStateEntity, provider: QuoteProviderId, verified: Boolean) =
            when (provider) {
                QuoteProviderId.EODHD -> state.copy(eodhd_key_verified = verified)
                // A key problem the daily update stopped on is solved or changed: let the next start-up try again.
                QuoteProviderId.FINNHUB -> {
                    val keyStop = state.last_error == QuoteSyncError.NO_KEY.name ||
                        state.last_error == QuoteSyncError.KEY_INVALID.name
                    state.copy(finnhub_key_verified = verified,
                        last_error = if (keyStop) null else state.last_error,
                        last_checked_day = if (keyStop) null else state.last_checked_day)
                }
            }
    }
}
