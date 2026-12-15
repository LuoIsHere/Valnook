package dev.valnook.data.transaction

import dev.valnook.data.database.*
import dev.valnook.data.repository.valid_name
import dev.valnook.domain.model.*
import dev.valnook.domain.money.DecimalRules as R
import dev.valnook.domain.quote.InstrumentQuoteLink
import dev.valnook.domain.quote.PriceSource
import dev.valnook.domain.quote.QuoteProviderId
import dev.valnook.domain.repository.*
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import org.json.JSONObject

internal class InstrumentCommandHandler(private val db: ValnookDatabase, private val cash: CashWriter,
    private val fault: (TransactionPoint) -> Unit) {
    suspend fun save(command: SaveInstrument, now: Long): OperationResult {
        val name = valid_name(command.name)
        if (command.symbol.length > 100) throw DomainException(ErrorCode.FORMAT)
        if (db.instruments().type(command.typeId) == null) throw DomainException(ErrorCode.NOT_FOUND)
        val currency = cash.currency(command.currencyCode)
        R.check_nonnegative(command.currentPriceE5)
        // The legacy presentation projection uses E8; keep that conversion bounded as well.
        R.exact_long(java.math.BigDecimal.valueOf(command.currentPriceE5).multiply(java.math.BigDecimal("1000")))
        val old = command.instrumentId?.let { db.instruments().instrument(it) ?: throw DomainException(ErrorCode.NOT_FOUND) }
        if (old?.revision != command.expectedRevision) throw DomainException(ErrorCode.STALE_RECORD)
        val link = old?.let { db.quotes().link(it.id) }
        if (link?.auto_update == true && old.current_price_e5 != command.currentPriceE5) {
            throw DomainException(ErrorCode.PRICE_SYNCED)
        }
        if (old != null && old.currency_code != currency.code) {
            // The services price it in their currency, so a linked instrument keeps that one.
            if (old.currency_locked || link != null) throw DomainException(ErrorCode.CURRENCY_LOCKED)
            if (!command.currencyPriceConfirmed) throw DomainException(ErrorCode.PRICE_CONFIRMATION)
        }
        if (old != null && old.symbol_locked && old.symbol != command.symbol.trim()) {
            throw DomainException(ErrorCode.SYMBOL_LOCKED)
        }
        val value = InstrumentEntity(id = old?.id ?: 0, asset_type_id = command.typeId, name = name,
            symbol = command.symbol.trim(), currency_code = currency.code, current_price_e5 = command.currentPriceE5,
            currency_locked = old?.currency_locked ?: false, revision = R.add(old?.revision ?: 0, 1),
            symbol_locked = old?.symbol_locked ?: false,
            price_updated_at_ms = if (old?.current_price_e5 == command.currentPriceE5 && old.currency_code == currency.code)
                old.price_updated_at_ms else now,
            created_at_ms = old?.created_at_ms ?: now, updated_at_ms = now)
        val id = if (old == null) db.instruments().insertInstrument(value) else {
            if (db.instruments().updateInstrument(value) != 1) throw DomainException(ErrorCode.STALE_RECORD)
            old.id
        }
        if (old == null || old.current_price_e5 != value.current_price_e5 || old.currency_code != value.currency_code) {
            db.statistics().insertPrice(InstrumentPriceEntity(instrument_id = id,
                price_e5 = value.current_price_e5, currency_code = value.currency_code,
                effective_at_ms = now, created_at_ms = now))
        }
        fault(TransactionPoint.AFTER_BUSINESS)
        return OperationResult("INSTRUMENT", id)
    }

    suspend fun updatePrices(command: UpdateInstrumentPrices, now: Long): OperationResult {
        if (command.changes.isEmpty() ||
            command.changes.map { it.instrumentId }.distinct().size != command.changes.size) {
            throw DomainException(ErrorCode.FORMAT)
        }
        val rows = command.changes.map { change ->
            val old = db.instruments().instrument(change.instrumentId) ?: throw DomainException(ErrorCode.NOT_FOUND)
            if (old.revision != change.expectedRevision) throw DomainException(ErrorCode.STALE_RECORD)
            if (db.quotes().link(old.id)?.auto_update == true &&
                (old.current_price_e5 != change.priceE5 || command.recordUnchanged)) {
                throw DomainException(ErrorCode.PRICE_SYNCED)
            }
            R.check_nonnegative(change.priceE5)
            R.exact_long(java.math.BigDecimal.valueOf(change.priceE5).multiply(java.math.BigDecimal("1000")))
            change to old
        }
        rows.forEach { (change, old) ->
            if (old.current_price_e5 != change.priceE5) {
                // Reuse price-history and revision rules without accepting metadata from the client.
                save(SaveInstrument(command.operation_id, old.id, old.revision, old.name, old.symbol,
                    old.asset_type_id, old.currency_code, change.priceE5), now)
            } else if (command.recordUnchanged) {
                // Saved by hand at the same price: it is still today's price, so date it and record it.
                if (db.instruments().updateCurrentPriceFromHistory(old.id, old.current_price_e5, now, now) != 1)
                    throw DomainException(ErrorCode.STALE_RECORD)
                db.statistics().insertPrice(InstrumentPriceEntity(instrument_id = old.id, price_e5 = old.current_price_e5,
                    currency_code = old.currency_code, effective_at_ms = now, created_at_ms = now))
            }
        }
        return OperationResult("INSTRUMENT_PRICES", 0)
    }

    suspend fun setQuoteLink(command: SetInstrumentQuoteLink, zone: ZoneId, now: Long): OperationResult {
        val old = db.instruments().instrument(command.instrumentId) ?: throw DomainException(ErrorCode.NOT_FOUND)
        if (old.revision != command.expectedRevision) throw DomainException(ErrorCode.STALE_RECORD)
        val link = command.link
        if (link != null && listOfNotNull(link.eodhdSymbol, link.finnhubSymbol).any { it.length > MAX_SYMBOL }) {
            throw DomainException(ErrorCode.FORMAT)
        }
        val before = db.quotes().link(old.id)
        // A code replaced by another takes the prices it brought: they were another instrument's.
        val replaced = replacedSources(db, old.id, link)
        replaced.forEach { db.quotes().deletePricesOf(old.id, it.name) }
        if (link == null) {
            db.quotes().deleteLink(old.id)
            db.quotes().deleteInstrumentState(old.id)
        } else {
            db.quotes().saveLink(InstrumentQuoteLinkEntity(old.id, link.eodhdSymbol, link.finnhubSymbol, link.autoUpdate,
                revision = R.add(before?.revision ?: 0, 1), updated_at_ms = now))
        }
        // The fetch record described the old code too: it goes back to the latest close still here.
        if (link != null && replaced.isNotEmpty()) {
            val last = db.quotes().latestQuotedPriceAt(old.id)?.let { Instant.ofEpochMilli(it).atZone(zone).toLocalDate().toEpochDay() }
            db.quotes().saveInstrumentState(InstrumentQuoteStateEntity(old.id, last_close_day = last))
        }
        // Days found missing were for the daily update of the code that had them; without both there is nothing to fill.
        if (link?.autoUpdate != true || replaced.isNotEmpty()) db.quotes().deleteGaps(old.id)
        if (db.instruments().touch(old.id, old.revision, now) != 1) throw DomainException(ErrorCode.STALE_RECORD)
        if (replaced.isNotEmpty()) followNewestPrice(old.id, now)
        fault(TransactionPoint.AFTER_BUSINESS)
        return OperationResult("INSTRUMENT", old.id)
    }

    suspend fun applyCloses(command: ApplyQuotedCloses, zone: ZoneId, now: Long): OperationResult {
        val old = db.instruments().instrument(command.instrumentId) ?: throw DomainException(ErrorCode.NOT_FOUND)
        if (old.revision != command.expectedRevision) throw DomainException(ErrorCode.STALE_RECORD)
        val closes = command.closes
        if (closes.isEmpty() || closes.zipWithNext().any { (a, b) -> a.epochDay >= b.epochDay } ||
            closes.any { it.priceE5 <= 0 } || (command.replaceFrom ?: Long.MIN_VALUE) > closes.first().epochDay) {
            throw DomainException(ErrorCode.FORMAT)
        }
        closes.forEach { R.exact_long(java.math.BigDecimal.valueOf(it.priceE5).multiply(java.math.BigDecimal("1000"))) }
        // The link may have changed while the closes were being fetched: they count only for the code still set.
        val link = db.quotes().link(old.id) ?: throw DomainException(ErrorCode.STALE_RECORD)
        val code = when (command.provider) {
            QuoteProviderId.EODHD -> link.eodhd_symbol
            QuoteProviderId.FINNHUB -> link.finnhub_symbol
        }
        if (code == null) throw DomainException(ErrorCode.STALE_RECORD)
        fun start(day: Long) = LocalDate.ofEpochDay(day).atStartOfDay(zone).toInstant().toEpochMilli()
        command.replaceFrom?.let { db.quotes().deleteTypedPricesFrom(old.id, start(it)) }
        val source = PriceSource.of(command.provider).name
        closes.forEach { close ->
            db.quotes().deleteQuotedPrices(old.id, start(close.epochDay), start(close.epochDay + 1))
            db.statistics().insertPrice(InstrumentPriceEntity(instrument_id = old.id, price_e5 = close.priceE5,
                currency_code = old.currency_code, effective_at_ms = start(close.epochDay), created_at_ms = now,
                source = source))
        }
        followNewestPrice(old.id, now)
        fault(TransactionPoint.AFTER_BUSINESS)
        return OperationResult("INSTRUMENT", old.id)
    }

    /** The current price becomes the newest price left in the history, dated as that price is. */
    private suspend fun followNewestPrice(instrumentId: Long, now: Long) {
        val current = db.instruments().instrument(instrumentId) ?: throw DomainException(ErrorCode.NOT_FOUND)
        val newest = db.quotes().latestPrice(instrumentId) ?: return
        if (newest.price_e5 == current.current_price_e5 && newest.effective_at_ms == current.price_updated_at_ms) return
        if (db.instruments().updateCurrentPriceFromHistory(instrumentId, newest.price_e5, newest.effective_at_ms, now) != 1)
            throw DomainException(ErrorCode.STALE_RECORD)
    }

    companion object {
        /** The longest code either service is asked for, as long as an instrument's own symbol may be. */
        const val MAX_SYMBOL = 100

        /**
         * The services whose closes here belong to another code than the one [link] sets: the code being replaced, or,
         * when the instrument has none now, the last one it had. Dropping a code keeps its closes, so linking again to
         * a different one would otherwise mix two instruments' prices. The last code is known from the audit trail; with
         * its event gone (the history was cleared), the closes stay.
         */
        suspend fun replacedSources(db: ValnookDatabase, instrumentId: Long, link: InstrumentQuoteLink?): List<PriceSource> {
            val before = db.quotes().link(instrumentId)
            return listOf(
                Triple(PriceSource.EODHD, before?.eodhd_symbol, link?.eodhdSymbol),
                Triple(PriceSource.FINNHUB, before?.finnhub_symbol, link?.finnhubSymbol),
            ).filter { (source, current, next) ->
                if (next == null) return@filter false
                val previous = current ?: lastCode(db, instrumentId, source)
                previous != null && previous != next
            }.map { it.first }
        }

        private suspend fun lastCode(db: ValnookDatabase, instrumentId: Long, source: PriceSource): String? {
            if (db.quotes().earliestPriceOf(instrumentId, source.name) == null) return null
            val field = if (source == PriceSource.EODHD) "eodhd_symbol" else "finnhub_symbol"
            return db.quotes().formerLinks(instrumentId.toString()).firstNotNullOfOrNull { record ->
                JSONObject(record).getJSONObject("quote_link").let { if (it.isNull(field)) null else it.getString(field) }
            }
        }
    }
}
