package dev.valnook.data.transaction

import dev.valnook.data.database.ValnookDatabase
import dev.valnook.domain.model.*
import dev.valnook.domain.repository.*
import java.math.BigDecimal
import java.security.SecureRandom
import java.time.Clock
import java.util.UUID

/**
 * Deletes an instrument with its positions, trades and prices in every account. Cash is not given back: what the
 * trades moved stays in the ledger, no longer pointing at them. Called only inside the command transaction.
 */
internal class InstrumentDeletionHandler(private val db: ValnookDatabase, private val clock: Clock,
    private val fault: (TransactionPoint) -> Unit) {
    private data class Pending(val preview: InstrumentDeletionPreview, val generation: Long, val expires: Long)
    private val pending = linkedMapOf<String, Pending>()
    private val random = SecureRandom()
    private val deletions = db.instrumentDeletion()

    suspend fun preview(instrumentId: Long): InstrumentDeletionPreview {
        val instrument = db.instruments().instrument(instrumentId) ?: throw DomainException(ErrorCode.NOT_FOUND)
        val tradeCount = deletions.activeTradeCount(instrumentId)
        val holding = deletions.holdingE8(instrumentId)
        val value = InstrumentDeletionPreview(UUID.randomUUID().toString(),
            if (tradeCount > 0) random.nextInt(1_000_000).toString().padStart(6, '0') else "",
            instrumentId, instrument.name, instrument.revision, instrument.currency_code,
            deletions.accountCount(instrumentId),
            tradeCount,
            deletions.priceCount(instrumentId),
            deletions.cashEntryCount(instrumentId),
            holding, BigDecimal.valueOf(holding, 8).multiply(BigDecimal.valueOf(instrument.current_price_e5, 5)))
        pending.entries.removeAll { it.value.expires <= clock.millis() }
        while (pending.size >= 32) pending.remove(pending.keys.first())
        pending[value.ticket] = Pending(value, db.audit().generation(), clock.millis() + 300_000)
        return value
    }

    fun cancel(ticket: String) { pending.remove(ticket) }

    /** An instrument with trades needs the code its preview showed; one without may also go without a preview. */
    suspend fun validate(command: DeleteInstrument) {
        val instrument = db.instruments().instrument(command.instrumentId) ?: throw DomainException(ErrorCode.NOT_FOUND)
        if (instrument.revision != command.expectedRevision) throw DomainException(ErrorCode.STALE_RECORD)
        val tradeCount = deletions.activeTradeCount(command.instrumentId)
        val c = command.confirmation
        if (c == null) {
            if (tradeCount > 0) throw DomainException(ErrorCode.FORMAT)
            return
        }
        val p = pending[c.ticket] ?: throw DomainException(ErrorCode.STALE_RECORD)
        if (p.preview.code != c.code) throw DomainException(ErrorCode.FORMAT)
        if (p.preview.instrumentId != command.instrumentId || p.preview.revision != command.expectedRevision ||
            p.expires <= clock.millis() || p.generation != db.audit().generation() ||
            (tradeCount > 0 && p.preview.code.isEmpty())) throw DomainException(ErrorCode.STALE_RECORD)
    }

    suspend fun delete(command: DeleteInstrument, now: Long): OperationResult {
        val id = command.instrumentId
        // Cash keeps what the trades moved, so balances stay; the entries just stop pointing at the trades.
        deletions.detachCashEntries(id, CashSource.TRADE.name, CashSource.TRADE_REMOVED.name, now)
        deletions.detachCashEntries(id, CashSource.DIVIDEND.name, CashSource.DIVIDEND_REMOVED.name, now)
        // The history of the instrument goes with it; the event recording this deletion keeps only IDs.
        deletions.deleteEventLinks(id)
        deletions.deleteEvents(id)
        deletions.deleteBaselineItems(id)
        deletions.deleteDemoLabels(id)
        deletions.deletePrices(id)
        deletions.deleteQuoteLink(id)
        deletions.deleteQuoteState(id)
        deletions.deleteQuoteGaps(id)
        deletions.deleteTrades(id)
        deletions.deletePositions(id)
        deletions.deleteInstrument(id)
        fault(TransactionPoint.AFTER_BUSINESS)
        command.confirmation?.let { pending.remove(it.ticket) }
        return OperationResult("INSTRUMENT", id)
    }
}
