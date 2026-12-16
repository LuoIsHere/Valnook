package dev.valnook.quote

import androidx.room.withTransaction
import dev.valnook.data.database.InstrumentQuoteLinkEntity
import dev.valnook.data.database.QuoteGapEntity
import dev.valnook.data.database.QuoteGapStatus
import dev.valnook.data.database.QuoteLocalStateEntity
import dev.valnook.data.database.ValnookDatabase
import dev.valnook.data.quote.QuoteKeyStore
import dev.valnook.domain.coroutines.runCatchingCancellable
import dev.valnook.domain.model.DomainException
import dev.valnook.domain.quote.QuoteError
import dev.valnook.domain.quote.QuoteException
import dev.valnook.domain.quote.QuoteGap
import dev.valnook.domain.quote.QuoteProviderId
import dev.valnook.domain.quote.QuoteRules
import dev.valnook.domain.quote.QuoteSync
import dev.valnook.domain.quote.QuoteSyncError
import dev.valnook.domain.quote.QuoteSyncNotice
import dev.valnook.domain.quote.QuoteSyncStatus
import dev.valnook.domain.quote.QuotedClose
import dev.valnook.domain.quote.UnavailableQuoteSync
import dev.valnook.domain.repository.ApplyQuotedCloses
import dev.valnook.domain.repository.CommandSource
import java.time.Clock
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

/**
 * Runs a write of price data under the session owner's write lock, so it never interleaves with restore, clear or
 * another local write. Requests to the services always happen outside it.
 */
fun interface QuoteWriteGate {
    suspend fun write(block: suspend () -> Unit)
}

/**
 * What started a daily update. [START] waits for a new trading day, and for 30 minutes after a failure. [ENABLED] (the
 * switch, a key or an instrument's daily update just turned on) runs at once. Both ask only about the instruments that
 * have no close for the latest trading day; [MANUAL] asks about all of them.
 */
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
 * Price data for the real data: the daily update, and the [QuoteActions] of each session.
 *
 * The daily update asks Finnhub once per instrument set to update daily, after 22:00 UTC, when the day's US close is
 * final. It stores the latest final close the answer holds: the day's own, or, while a later session is already
 * running, the one before it. Prices typed by hand or set from trades from that day on give way to it, as the price
 * follows Finnhub from the first close stored. Trading days since the last stored close are recorded as missing;
 * nothing is fetched to fill them: the user decides whether to spend EODHD calls on that.
 *
 * One instrument's failure never stops the others. A trading day counts as checked once every instrument has its close
 * or was refused by the service; until then a start-up more than 30 minutes later asks again about the rest.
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
    eodhd: EodhdClient,
    private val clock: Clock,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
) : QuoteSyncEngine {
    private val services = QuoteServices(db, keys, finnhub, eodhd, clock, scope)
    private val records = services.records
    private val running = MutableStateFlow(false)
    private val notice = MutableStateFlow<QuoteSyncNotice?>(null)
    private val singleFlight = Mutex()
    private val pending = AtomicReference<QuoteSyncTrigger?>(null)
    @Volatile private var gate = QuoteWriteGate { it() }

    override fun observeStatus(): Flow<QuoteSyncStatus> = combine(
        db.invalidationTracker.createFlow("quote_local_state", "instrument_quote_state", "instrument_quote_links")
            .map { records.status() },
        keys.saved,
        running,
        services.fetching,
    ) { status, saved, active, fetching -> status.copy(savedKeys = saved, running = active, fetching = fetching) }
        .flowOn(Dispatchers.IO)

    override fun observeNotice(): Flow<QuoteSyncNotice?> = notice

    override fun consumeNotice(id: String) {
        notice.update { if (it?.id == id) null else it }
    }

    override fun observeGaps(): Flow<List<QuoteGap>> =
        db.invalidationTracker.createFlow("quote_gaps", "instruments", "instrument_quote_links", "quote_local_state")
            .map { records.gaps() }.flowOn(Dispatchers.IO)

    override fun attach(gate: QuoteWriteGate) {
        this.gate = gate
    }

    override fun request(trigger: QuoteSyncTrigger) {
        scope.launch { runCatchingCancellable { sync(trigger) } }
    }

    override suspend fun sync(trigger: QuoteSyncTrigger): QuoteSyncOutcome {
        if (!singleFlight.tryLock()) {
            // The running update read the switch and the links before this arrived; run once more after it.
            if (trigger != QuoteSyncTrigger.START) pending.set(trigger)
            return QuoteSyncOutcome.SKIPPED
        }
        try {
            running.value = true
            val now = clock.millis()
            // A failure nothing below expects (the key store, the database) is recorded like any other, so the next
            // start-up waits its 30 minutes and the user sees that prices were not updated.
            return runCatchingCancellable { daily(trigger, now) }.getOrElse {
                runCatchingCancellable { stop(run(trigger, now), QuoteSyncError.STORAGE, checked = false) }
                    .getOrDefault(QuoteSyncOutcome.FAILED)
            }
        } finally {
            running.value = false
            singleFlight.unlock()
            pending.getAndSet(null)?.let(::request)
        }
    }

    override fun actions(gate: QuoteWriteGate): QuoteSync = QuoteActions(this, services, gate)

    /** One daily update: why it runs, the data it reads, when it started and the trading day it is for. */
    private class Run(val trigger: QuoteSyncTrigger, val restore: String?, val now: Long, val eligible: Long)

    private suspend fun run(trigger: QuoteSyncTrigger, now: Long) =
        Run(trigger, records.restoreId(), now, QuoteRules.eligibleTradingDay(now))

    /**
     * How one instrument came out: [DONE] needs nothing more today, nor does [CURRENCY], priced in another one, which
     * the user is told of; [LATER] is asked again, [GONE] ends the update.
     */
    private enum class Kept { DONE, CURRENCY, LATER, GONE }

    private suspend fun daily(trigger: QuoteSyncTrigger, now: Long): QuoteSyncOutcome {
        val state = db.quotes().localState()
        if (state?.auto_enabled != true) return QuoteSyncOutcome.SKIPPED
        val run = run(trigger, now)
        if (!due(trigger, state, run.eligible, now)) return QuoteSyncOutcome.SKIPPED
        val links = db.quotes().links().filter { it.auto_update && it.finnhub_symbol != null }
        if (links.isEmpty()) return finish(run, emptyMap(), checked = true, keyAccepted = false)
        val key = keys.read(QuoteProviderId.FINNHUB) ?: return stop(run, QuoteSyncError.NO_KEY, checked = true)
        val refused = linkedMapOf<String, QuoteSyncError>()
        var checked = true
        var answered = false
        for (link in links) {
            // Only the user asking for an update now asks twice for one day's close.
            if (trigger != QuoteSyncTrigger.MANUAL && settled(link, run.eligible)) continue
            // Turned off, cleared or restored since the last request: the rest is not asked any more.
            if (!records.autoEnabled() || records.restoreId() != run.restore) return QuoteSyncOutcome.DISCARDED
            if (!current(link)) continue
            val quote = try {
                finnhub.quote(key, link.finnhub_symbol.orEmpty(), background = true)
            } catch (error: QuoteException) {
                val reason = QuoteSyncError.of(error.error)
                when (error.error) {
                    QuoteError.NOT_FOUND, QuoteError.NOT_COVERED, QuoteError.CLIENT, QuoteError.PARSE -> {
                        answered = true
                        if (mark(run, link, reason) == Kept.GONE) return QuoteSyncOutcome.DISCARDED
                        db.instruments().instrument(link.instrument_id)?.let { refused[it.name] = reason }
                        continue
                    }
                    QuoteError.KEY_INVALID -> return stop(run, reason, checked = true, keyRefused = true)
                    else -> return stop(run, reason, checked = false)
                }
            }
            answered = true
            val close = QuoteRules.finalClose(quote, now)
            when (if (close == null) mark(run, link, null) else store(run, link, close)) {
                Kept.DONE -> if (close != null && close.epochDay < run.eligible) checked = false
                Kept.CURRENCY -> db.instruments().instrument(link.instrument_id)
                    ?.let { refused[it.name] = QuoteSyncError.CURRENCY }
                Kept.LATER -> checked = false
                Kept.GONE -> return QuoteSyncOutcome.DISCARDED
            }
        }
        return finish(run, refused, checked, answered)
    }

    /** Whether the instrument's price already is the close of [eligible]: stored, with nothing typed since. */
    private suspend fun settled(link: InstrumentQuoteLinkEntity, eligible: Long): Boolean {
        val lastDay = records.lastCloseDay(link.instrument_id) ?: return false
        return lastDay >= eligible && db.quotes().typedPricesFrom(link.instrument_id, records.startOf(lastDay)) == 0
    }

    /** Whether the instrument still updates daily from the code [link] names. */
    private suspend fun current(link: InstrumentQuoteLinkEntity): Boolean =
        db.quotes().link(link.instrument_id).let { it?.auto_update == true && it.finnhub_symbol == link.finnhub_symbol }

    /**
     * Stores [close] unless that day or a later one has a close already. A price typed since a close already stored, as
     * before daily updates were turned on, gives way to that close all the same.
     */
    private suspend fun store(run: Run, link: InstrumentQuoteLinkEntity, close: QuotedClose): Kept {
        var kept = Kept.GONE
        try {
            gate.write {
                db.withTransaction {
                    if (records.restoreId() != run.restore) return@withTransaction
                    kept = Kept.DONE
                    val instrument = db.instruments().instrument(link.instrument_id)
                    if (instrument == null || !current(link)) return@withTransaction
                    val day = close.epochDay
                    val lastDay = records.lastCloseDay(instrument.id)
                    if (lastDay == null || day > lastDay ||
                        (day == lastDay && db.quotes().typedPricesFrom(instrument.id, records.startOf(day)) > 0)) {
                        services.commands.execute(ApplyQuotedCloses(UUID.randomUUID().toString(), instrument.id,
                            instrument.revision, QuoteProviderId.FINNHUB, listOf(close), replaceFrom = day),
                            CommandSource.SYSTEM)
                        val missing = if (lastDay == null) emptyList() else QuoteRules.missingTradingDays(lastDay, day)
                        if (missing.isNotEmpty()) db.quotes().insertGaps(listOf(QuoteGapEntity(
                            instrument_id = instrument.id, from_day = missing.first(), to_day = missing.last(),
                            status = QuoteGapStatus.PENDING, created_at_ms = run.now)))
                    }
                    records.saveInstrument(instrument.id, maxOf(day, lastDay ?: day), run.now, null)
                }
            }
        } catch (error: DomainException) {
            val reason = QuoteRecords.refusal(error)
            if (reason == QuoteSyncError.CURRENCY) {
                return if (mark(run, link, reason) == Kept.GONE) Kept.GONE else Kept.CURRENCY
            }
            // The instrument changed in a way the command refuses; a later update tries again.
            return later(run, link, reason)
        } catch (_: android.database.SQLException) {
            return later(run, link, QuoteSyncError.STORAGE)
        }
        return kept
    }

    private suspend fun later(run: Run, link: InstrumentQuoteLinkEntity, error: QuoteSyncError): Kept =
        if (mark(run, link, error) == Kept.GONE) Kept.GONE else Kept.LATER

    /** Records how asking about the instrument ended. With no [error], the answer held no final close yet. */
    private suspend fun mark(run: Run, link: InstrumentQuoteLinkEntity, error: QuoteSyncError?): Kept {
        var recorded = false
        gate.write { recorded = records.mark(run.restore, link.instrument_id, run.now, error) }
        return when {
            !recorded -> Kept.GONE
            error == null -> Kept.LATER
            else -> Kept.DONE
        }
    }

    /** Records an update that asked about every instrument; [keyAccepted] when Finnhub answered, so the key works. */
    private suspend fun finish(run: Run, refused: Map<String, QuoteSyncError>, checked: Boolean,
        keyAccepted: Boolean): QuoteSyncOutcome {
        val recorded = record(run) { state ->
            state.copy(last_checked_day = if (checked) run.eligible else state.last_checked_day, last_run_at_ms = run.now,
                last_error = null, finnhub_key_verified = state.finnhub_key_verified || keyAccepted)
        }
        if (!recorded) return QuoteSyncOutcome.DISCARDED
        if (refused.isNotEmpty() && run.trigger != QuoteSyncTrigger.MANUAL) {
            notice.value = QuoteSyncNotice(UUID.randomUUID().toString(), null, refused)
        }
        return QuoteSyncOutcome.SUCCEEDED
    }

    /**
     * Records why the update stopped. [checked] when the day counts as checked all the same, so this stop is not met
     * (and reported) again before the next trading day: a missing or refused key. Other failures are tried again later.
     */
    private suspend fun stop(run: Run, error: QuoteSyncError, checked: Boolean, keyRefused: Boolean = false): QuoteSyncOutcome {
        val recorded = record(run) { state ->
            state.copy(last_checked_day = if (checked) run.eligible else state.last_checked_day, last_run_at_ms = run.now,
                last_error = error.name, finnhub_key_verified = state.finnhub_key_verified && !keyRefused)
        }
        if (!recorded) return QuoteSyncOutcome.DISCARDED
        if (run.trigger != QuoteSyncTrigger.MANUAL) {
            notice.value = QuoteSyncNotice(UUID.randomUUID().toString(), error, emptyMap())
        }
        return QuoteSyncOutcome.FAILED
    }

    /** False when the update no longer counts: the data was cleared or restored, or the switch turned off, meanwhile. */
    private suspend fun record(run: Run, change: (QuoteLocalStateEntity) -> QuoteLocalStateEntity): Boolean {
        var recorded = false
        gate.write {
            db.withTransaction {
                val state = db.quotes().localState()
                if (state?.auto_enabled != true || records.restoreId() != run.restore) return@withTransaction
                db.quotes().saveLocalState(change(state))
                recorded = true
            }
        }
        return recorded
    }

    companion object {
        const val RETRY_WAIT_MS = 30L * 60 * 1000
        const val MANUAL_DEBOUNCE_MS = 10_000L

        /**
         * Start-up updates run until the trading day is checked, waiting 30 minutes after one that failed or left
         * instruments without this day's close; a clock set back counts as the wait having passed. Manual updates are
         * spaced 10 seconds apart; turning the switch on always runs.
         */
        internal fun due(trigger: QuoteSyncTrigger, state: QuoteLocalStateEntity, eligible: Long, now: Long): Boolean {
            val lastRun = state.last_run_at_ms
            fun ranWithin(wait: Long) = lastRun != null && now - lastRun in 0 until wait
            return when (trigger) {
                QuoteSyncTrigger.START -> state.last_checked_day != eligible && !(ranWithin(RETRY_WAIT_MS) &&
                    (state.last_error != null || QuoteRules.eligibleTradingDay(lastRun ?: now) == eligible))
                QuoteSyncTrigger.MANUAL -> !ranWithin(MANUAL_DEBOUNCE_MS)
                QuoteSyncTrigger.ENABLED -> true
            }
        }
    }
}
