package dev.valnook.quote

import androidx.room.withTransaction
import dev.valnook.data.database.InstrumentQuoteStateEntity
import dev.valnook.data.database.QuoteLocalStateEntity
import dev.valnook.data.database.ValnookDatabase
import dev.valnook.data.quote.CloseDates
import dev.valnook.domain.model.DomainException
import dev.valnook.domain.model.ErrorCode
import dev.valnook.domain.quote.InstrumentQuoteStatus
import dev.valnook.domain.quote.QuoteGap
import dev.valnook.domain.quote.QuoteProviderId
import dev.valnook.domain.quote.QuoteRules
import dev.valnook.domain.quote.QuoteSyncError
import dev.valnook.domain.quote.QuoteSyncStatus
import dev.valnook.domain.quote.QuotedClose
import dev.valnook.domain.quote.UsMarketCalendar
import java.time.Clock

/**
 * This device's records of fetching prices, as the daily update and the user's actions share them: the switch and how
 * the last update ended, each instrument's last close and error, and the missing days. Callers that write are already
 * under the session's write lock.
 */
internal class QuoteRecords(private val db: ValnookDatabase, private val clock: Clock) {
    /** Names the data the records describe: another value means a restore replaced it meanwhile. */
    suspend fun restoreId(): String? = db.audit().maintenanceState().last_restore_attempt_id

    suspend fun autoEnabled(): Boolean = db.quotes().localState()?.auto_enabled == true

    suspend fun update(change: (QuoteLocalStateEntity) -> QuoteLocalStateEntity) {
        db.withTransaction { db.quotes().saveLocalState(change(db.quotes().localState() ?: QuoteLocalStateEntity())) }
    }

    /** The latest trading day with a close from either service: what this device recorded, or what the data holds. */
    suspend fun lastCloseDay(instrumentId: Long): Long? {
        val recorded = db.quotes().instrumentState(instrumentId)?.last_close_day
        val stored = db.quotes().latestCloseDay(instrumentId)
        return listOfNotNull(recorded, stored).maxOrNull()
    }

    /** When [epochDay]'s close takes effect: the start of that day on this device, as the closes are stored. */
    fun startOf(epochDay: Long): Long = CloseDates.startOf(epochDay, clock.zone)

    suspend fun saveInstrument(instrumentId: Long, lastCloseDay: Long?, now: Long, error: QuoteSyncError?) {
        db.quotes().saveInstrumentState(InstrumentQuoteStateEntity(instrumentId, lastCloseDay, now, error?.name))
    }

    /** Records how asking about the instrument ended, while the data is still [restore]'s; false once it is not. */
    suspend fun mark(restore: String?, instrumentId: Long, now: Long, error: QuoteSyncError?): Boolean =
        db.withTransaction {
            if (restoreId() != restore) return@withTransaction false
            if (db.quotes().link(instrumentId) != null) {
                saveInstrument(instrumentId, db.quotes().instrumentState(instrumentId)?.last_close_day, now, error)
            }
            true
        }

    suspend fun status(): QuoteSyncStatus {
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
            daily = db.quotes().links().filter { it.auto_update && it.finnhub_symbol != null }
                .mapTo(mutableSetOf()) { it.instrument_id },
        )
    }

    /**
     * The pending gaps by instrument, without the days that were holidays or have a close by now. None while the switch
     * is off: prices are then typed by hand, and the days are asked about again once it is on.
     */
    suspend fun gaps(): List<QuoteGap> = (if (autoEnabled()) db.quotes().pendingGaps() else emptyList())
        .groupBy { it.instrument_id }.mapNotNull { (instrumentId, gaps) ->
            val instrument = db.instruments().instrument(instrumentId) ?: return@mapNotNull null
            val closed = db.quotes().closeDays(instrumentId, gaps.minOf { it.from_day }, gaps.maxOf { it.to_day })
                .toHashSet()
            val days = gaps.flatMap { (it.from_day..it.to_day).filter(UsMarketCalendar::isTradingDay) }
                .filterNot { it in closed }.distinct().sorted()
            if (days.isEmpty()) null else QuoteGap(gaps.map { it.id }, instrumentId, instrument.name, days,
                db.quotes().link(instrumentId)?.eodhd_symbol)
        }

    companion object {
        /** What it means that the command storing closes was refused with [error]. */
        fun refusal(error: DomainException): QuoteSyncError =
            if (error.code == ErrorCode.QUOTE_CURRENCY) QuoteSyncError.CURRENCY else QuoteSyncError.CHANGED

        /**
         * The closes that are final at [now]: none after today (UTC), and for a US code none of a day before 22:00
         * UTC, when EODHD may still be showing the session in progress. Other markets close earlier in UTC terms.
         */
        fun finalCloses(closes: List<QuotedClose>, symbol: String, now: Long): List<QuotedClose> {
            val today = QuoteRules.utcDay(now)
            val us = symbol.endsWith(".US", ignoreCase = true)
            return closes.filter { it.epochDay <= today && (!us || QuoteRules.isFinal(it.epochDay, now)) }
        }

        /** [provider] refused the saved key. What the daily update stopped on stays, so it is not met again today. */
        fun keyRefused(state: QuoteLocalStateEntity, provider: QuoteProviderId) = when (provider) {
            QuoteProviderId.EODHD -> state.copy(eodhd_key_verified = false)
            QuoteProviderId.FINNHUB -> state.copy(finnhub_key_verified = false)
        }

        /** The key-related fields after [provider]'s key was saved, cleared or accepted. */
        fun keyChanged(state: QuoteLocalStateEntity, provider: QuoteProviderId, verified: Boolean) = when (provider) {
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
