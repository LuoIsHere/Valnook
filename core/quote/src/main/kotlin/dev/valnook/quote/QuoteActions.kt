package dev.valnook.quote

import androidx.room.withTransaction
import dev.valnook.data.database.QuoteGapEntity
import dev.valnook.data.database.QuoteGapStatus
import dev.valnook.data.database.ValnookDatabase
import dev.valnook.data.quote.QuoteKeyStore
import dev.valnook.data.transaction.RoomFinancialCommands
import dev.valnook.domain.coroutines.runCatchingCancellable
import dev.valnook.domain.model.DomainException
import dev.valnook.domain.quote.FinnhubQuote
import dev.valnook.domain.quote.QuoteAccount
import dev.valnook.domain.quote.QuoteConnection
import dev.valnook.domain.quote.QuoteError
import dev.valnook.domain.quote.QuoteException
import dev.valnook.domain.quote.QuoteFetchResult
import dev.valnook.domain.quote.QuoteGapFill
import dev.valnook.domain.quote.QuoteKeySave
import dev.valnook.domain.quote.QuoteProviderId
import dev.valnook.domain.quote.QuoteRules
import dev.valnook.domain.quote.QuoteSearchResult
import dev.valnook.domain.quote.QuoteSync
import dev.valnook.domain.quote.QuoteSyncError
import dev.valnook.domain.quote.QuoteSyncException
import dev.valnook.domain.quote.QuotedSeries
import dev.valnook.domain.repository.ApplyQuotedCloses
import dev.valnook.domain.repository.CommandSource
import java.time.Clock
import java.util.UUID
import kotlin.time.TimeSource
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** What the daily update and every session's [QuoteActions] work with; one for the app. */
internal class QuoteServices(
    val db: ValnookDatabase,
    val keys: QuoteKeyStore,
    val finnhub: FinnhubClient,
    val eodhd: EodhdClient,
    val clock: Clock,
    /** Outlives every screen, for requests that are paid for once sent. */
    val scope: CoroutineScope,
) {
    val records = QuoteRecords(db, clock)
    val commands = RoomFinancialCommands(db, clock)
    /** EODHD actions one at a time, so a second tap never spends a second call on the same days. */
    val eodhdFlight = Mutex()
    /** The instruments whose history is being fetched. */
    val fetching = MutableStateFlow<Set<Long>>(emptySet())
}

/**
 * The user's price data actions, writing through [gate], which checks the session they were started from.
 *
 * Fetching closes from EODHD spends a call the moment the request is sent, so it runs to its end and stores what came
 * back even when the screen that asked is gone; how it failed is kept with the instrument.
 */
internal class QuoteActions(private val engine: QuoteSyncEngine, private val services: QuoteServices,
    private val gate: QuoteWriteGate) : QuoteSync {
    private val db = services.db
    private val keys = services.keys
    private val records = services.records

    override fun observeStatus() = engine.observeStatus()
    override fun observeNotice() = engine.observeNotice()
    override suspend fun consumeNotice(id: String) = engine.consumeNotice(id)
    override fun observeGaps() = engine.observeGaps()

    override suspend fun saveKey(provider: QuoteProviderId, key: String): QuoteKeySave {
        val text = key.trim()
        if (!QuoteRules.isKey(text)) throw QuoteSyncException(QuoteSyncError.KEY_INVALID)
        var account: QuoteAccount? = null
        val unchecked = try {
            account = check(provider, text)
            null
        } catch (error: QuoteException) {
            QuoteSyncError.of(error.error).also { reason ->
                if (reason == QuoteSyncError.KEY_INVALID || provider in keys.saved.value) throw QuoteSyncException(reason)
            }
        }
        gate.write {
            onDevice { keys.write(provider, text) }
            records.update { QuoteRecords.keyChanged(it, provider, verified = unchecked == null) }
        }
        if (unchecked == null) updateIfEnabled(provider)
        return QuoteKeySave(unchecked, account)
    }

    override suspend fun clearKey(provider: QuoteProviderId) = gate.write {
        onDevice { keys.clear(provider) }
        records.update { state ->
            QuoteRecords.keyChanged(state, provider, verified = false)
                .copy(auto_enabled = state.auto_enabled && provider != QuoteProviderId.FINNHUB)
        }
    }

    override suspend fun checkConnection(provider: QuoteProviderId): QuoteConnection {
        val key = onDevice { keys.read(provider) }
        val start = TimeSource.Monotonic.markNow()
        var account: QuoteAccount? = null
        val accepted = try {
            account = check(provider, key.orEmpty())
            true
        } catch (error: QuoteException) {
            if (error.error != QuoteError.KEY_INVALID) throw QuoteSyncException(QuoteSyncError.of(error.error))
            false
        }
        val millis = start.elapsedNow().inWholeMilliseconds
        if (key == null) return QuoteConnection(millis)
        gate.write {
            records.update {
                if (accepted) QuoteRecords.keyChanged(it, provider, verified = true) else QuoteRecords.keyRefused(it, provider)
            }
        }
        if (accepted) updateIfEnabled(provider)
        return QuoteConnection(millis, accepted, account)
    }

    override suspend fun setAutoEnabled(on: Boolean) {
        gate.write { records.update { it.copy(auto_enabled = on) } }
        if (on) engine.request(QuoteSyncTrigger.ENABLED)
    }

    override suspend fun dismissNotice() = gate.write { records.update { it.copy(notice_dismissed = true) } }

    override suspend fun refreshNow() {
        gate.write {}
        engine.sync(QuoteSyncTrigger.MANUAL)
    }

    override suspend fun startDaily(instrumentId: Long): QuoteSyncError? {
        gate.write {}
        if (engine.sync(QuoteSyncTrigger.ENABLED) == QuoteSyncOutcome.SKIPPED) return null
        val status = records.status()
        return status.instruments[instrumentId]?.lastError ?: status.lastError
    }

    override suspend fun account(): QuoteAccount = call(QuoteProviderId.EODHD) { key -> services.eodhd.user(key) }

    override suspend fun searchFinnhub(query: String): List<QuoteSearchResult> =
        call(QuoteProviderId.FINNHUB) { key -> services.finnhub.search(key, query) }

    override suspend fun searchEodhd(query: String): List<QuoteSearchResult> =
        call(QuoteProviderId.EODHD) { key -> services.eodhd.search(key, query) }

    override suspend fun finnhubQuote(symbol: String): FinnhubQuote =
        call(QuoteProviderId.FINNHUB) { key -> services.finnhub.quote(key, symbol) }

    override suspend fun fetchHistory(instrumentId: Long): QuoteFetchResult = paid {
        services.fetching.update { it + instrumentId }
        try {
            fetch(instrumentId, replace = true) { key, symbol -> services.eodhd.eod(key, symbol, HISTORY_FROM_DAY) }
        } finally {
            services.fetching.update { it - instrumentId }
        }
    }

    override suspend fun fillGaps(ids: List<Long>): QuoteGapFill = paid {
        // Instruments without an EODHD code can only be ignored; the screen does not offer them here.
        val wanted = db.quotes().pendingGaps(ids).groupBy { it.instrument_id }
            .filterKeys { db.quotes().link(it)?.eodhd_symbol != null }
        var filled = 0
        var total = QuoteFetchResult(0, null, null, false)
        var failed: QuoteSyncException? = null
        for ((instrumentId, gaps) in wanted) {
            try {
                total += fetch(instrumentId, replace = false, gaps) { key, symbol ->
                    services.eodhd.eod(key, symbol, gaps.minOf { it.from_day }, gaps.maxOf { it.to_day })
                }
                filled++
            } catch (error: QuoteSyncException) {
                failed = failed ?: error
                // Only a problem with this instrument's code leaves the next one worth asking about.
                if (error.error !in ONE_INSTRUMENT) break
            }
        }
        if (filled == 0) failed?.let { throw it }
        QuoteGapFill(filled, wanted.size - filled, total, failed?.error)
    }

    override suspend fun ignoreGaps(ids: List<Long>) = gate.write {
        db.quotes().setGapStatus(ids, QuoteGapStatus.IGNORED)
        Unit
    }

    /** One free request that only a wrong key fails: EODHD's account, or Finnhub's quote for a code always listed. */
    private suspend fun check(provider: QuoteProviderId, key: String): QuoteAccount? = when (provider) {
        QuoteProviderId.EODHD -> services.eodhd.user(key)
        QuoteProviderId.FINNHUB -> try {
            services.finnhub.quote(key, CHECK_SYMBOL)
            null
        } catch (error: QuoteException) {
            if (error.error != QuoteError.NOT_FOUND && error.error != QuoteError.NOT_COVERED) throw error
            null
        }
    }

    private suspend fun updateIfEnabled(provider: QuoteProviderId) {
        if (provider == QuoteProviderId.FINNHUB && records.autoEnabled()) engine.request(QuoteSyncTrigger.ENABLED)
    }

    private suspend fun <T> paid(block: suspend () -> T): T =
        services.scope.async { services.eodhdFlight.withLock { block() } }.await()

    /** Asks EODHD for the instrument's closes with [request] and stores them; a failure is recorded with it. */
    private suspend fun fetch(instrumentId: Long, replace: Boolean, gaps: List<QuoteGapEntity> = emptyList(),
        request: suspend (key: String, symbol: String) -> QuotedSeries): QuoteFetchResult {
        val restore = records.restoreId()
        val symbol = db.quotes().link(instrumentId)?.eodhd_symbol ?: throw QuoteSyncException(QuoteSyncError.CHANGED)
        return try {
            store(restore, instrumentId, symbol, call(QuoteProviderId.EODHD) { key -> request(key, symbol) }, replace, gaps)
        } catch (error: QuoteSyncException) {
            runCatchingCancellable {
                gate.write { records.mark(restore, instrumentId, services.clock.millis(), error.error) }
            }
            throw error
        }
    }

    /**
     * Stores [series] for the instrument. With [replace] the typed prices from its first day on go; otherwise only the
     * days missing in [gaps] are stored, as one request also brings the days between two gaps. [gaps] are settled by
     * whatever came back, since a day EODHD has no close for had none, except those before the first day of an answer
     * that stopped short.
     */
    private suspend fun store(restore: String?, instrumentId: Long, symbol: String, series: QuotedSeries,
        replace: Boolean, gaps: List<QuoteGapEntity>): QuoteFetchResult {
        val now = services.clock.millis()
        val servedAt = series.servedAtMs ?: now
        // Asia's close can come before the day has begun in the Americas. Dated ahead of now it would outrank every
        // price until then, so it is left for the next time.
        val served = QuoteRecords.finalCloses(series.closes, symbol, servedAt)
            .filter { records.startOf(it.epochDay) <= servedAt }
        val settled = if (!series.truncated) gaps
            else gaps.filter { gap -> served.isNotEmpty() && gap.from_day >= served.first().epochDay }
        val closes = if (replace) served
            else served.filter { close -> gaps.any { close.epochDay in it.from_day..it.to_day } }
        try {
            gate.write {
                db.withTransaction {
                    val instrument = db.instruments().instrument(instrumentId)
                    if (records.restoreId() != restore || instrument == null ||
                        db.quotes().link(instrumentId)?.eodhd_symbol != symbol) {
                        throw QuoteSyncException(QuoteSyncError.CHANGED)
                    }
                    if (closes.isNotEmpty()) {
                        services.commands.execute(ApplyQuotedCloses(UUID.randomUUID().toString(), instrumentId,
                            instrument.revision, QuoteProviderId.EODHD, closes,
                            replaceFrom = closes.first().epochDay.takeIf { replace }), CommandSource.SYSTEM)
                        if (replace)
                            db.quotes().fillGapsWithin(instrumentId, closes.first().epochDay, closes.last().epochDay)
                    }
                    if (settled.isNotEmpty()) db.quotes().setGapStatus(settled.map { it.id }, QuoteGapStatus.FILLED)
                    val previous = db.quotes().instrumentState(instrumentId)?.last_close_day
                    records.saveInstrument(instrumentId,
                        listOfNotNull(previous, closes.lastOrNull()?.epochDay).maxOrNull(), now, null)
                }
            }
        } catch (error: DomainException) {
            throw QuoteSyncException(QuoteRecords.refusal(error))
        } catch (_: android.database.SQLException) {
            throw QuoteSyncException(QuoteSyncError.STORAGE)
        }
        return QuoteFetchResult(closes.size, closes.firstOrNull()?.epochDay, closes.lastOrNull()?.epochDay,
            series.truncated)
    }

    /** Runs one request with [provider]'s key; a refused key is marked unchecked before the error goes on. */
    private suspend fun <T> call(provider: QuoteProviderId, block: suspend (String) -> T): T {
        val key = onDevice { keys.read(provider) } ?: throw QuoteSyncException(QuoteSyncError.NO_KEY)
        return try {
            block(key)
        } catch (error: QuoteException) {
            val reason = QuoteSyncError.of(error.error)
            if (reason == QuoteSyncError.KEY_INVALID) {
                runCatchingCancellable {
                    gate.write { records.update { QuoteRecords.keyRefused(it, provider) } }
                }
            }
            throw QuoteSyncException(reason)
        }
    }

    /** Reads or writes a stored key; the key store's own errors are [QuoteSyncError.STORAGE] here. */
    private inline fun <T> onDevice(block: () -> T): T =
        runCatching(block).getOrElse { throw QuoteSyncException(QuoteSyncError.STORAGE) }

    private operator fun QuoteFetchResult.plus(other: QuoteFetchResult) = QuoteFetchResult(stored + other.stored,
        listOfNotNull(firstDay, other.firstDay).minOrNull(), listOfNotNull(lastDay, other.lastDay).maxOrNull(),
        truncated || other.truncated)

    private companion object {
        /**
         * 1900-01-01, the start asked for with all of an instrument's history. EODHD says a free account's answer
         * stops at one year only when the start asked for is before that; asked with no start, it says nothing.
         */
        const val HISTORY_FROM_DAY = -25_567L
        /** Asked to check a Finnhub key: always listed, so only a refused key fails. */
        const val CHECK_SYMBOL = "SPY"
        /** Failures that say something about one instrument's code, not about the service or the key. */
        val ONE_INSTRUMENT = setOf(QuoteSyncError.NOT_FOUND, QuoteSyncError.NOT_COVERED, QuoteSyncError.PARSE,
            QuoteSyncError.CURRENCY, QuoteSyncError.CHANGED)
    }
}
