package dev.valnook.data.transaction

import dev.valnook.data.database.*
import dev.valnook.data.quote.CloseDates
import dev.valnook.data.repository.valid_name
import dev.valnook.domain.model.*
import dev.valnook.domain.money.DecimalRules as R
import dev.valnook.domain.quote.InstrumentQuoteLink
import dev.valnook.domain.quote.PriceSource
import dev.valnook.domain.quote.QuoteProviderId
import dev.valnook.domain.quote.QuoteRules
import dev.valnook.domain.repository.*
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
        if (old != null && old.current_price_e5 != command.currentPriceE5 && db.quotes().priceSynced(old.id)) {
            throw DomainException(ErrorCode.PRICE_SYNCED)
        }
        if (old != null && old.currency_code != currency.code) {
            // The services price it in their currency, so a linked instrument keeps that one.
            if (old.currency_locked || db.quotes().link(old.id) != null) throw DomainException(ErrorCode.CURRENCY_LOCKED)
            if (!command.currencyPriceConfirmed) throw DomainException(ErrorCode.PRICE_CONFIRMATION)
        }
        val symbol = command.symbol.trim()
        checkSymbol(old, symbol)
        val value = InstrumentEntity(id = old?.id ?: 0, asset_type_id = command.typeId, name = name,
            symbol = symbol, currency_code = currency.code, current_price_e5 = command.currentPriceE5,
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

    /**
     * Every instrument has a code, fixed by its first trade. One saved without a code, before codes were required, may
     * stay so through other changes and be given one at any time: there is nothing yet for a trade to have fixed.
     */
    private fun checkSymbol(old: InstrumentEntity?, symbol: String) {
        val before = old?.symbol.orEmpty()
        if (symbol.isEmpty() && (old == null || before.isNotEmpty())) throw DomainException(ErrorCode.SYMBOL_REQUIRED)
        if (old?.symbol_locked == true && before.isNotEmpty() && before != symbol) throw DomainException(ErrorCode.SYMBOL_LOCKED)
    }

    suspend fun updatePrices(command: UpdateInstrumentPrices, now: Long): OperationResult {
        if (command.changes.isEmpty() ||
            command.changes.map { it.instrumentId }.distinct().size != command.changes.size) {
            throw DomainException(ErrorCode.FORMAT)
        }
        val rows = command.changes.map { change ->
            val old = db.instruments().instrument(change.instrumentId) ?: throw DomainException(ErrorCode.NOT_FOUND)
            if (old.revision != change.expectedRevision) throw DomainException(ErrorCode.STALE_RECORD)
            if ((old.current_price_e5 != change.priceE5 || command.recordUnchanged) && db.quotes().priceSynced(old.id)) {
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

    suspend fun setQuoteLink(command: SetInstrumentQuoteLink, now: Long): OperationResult {
        val old = db.instruments().instrument(command.instrumentId) ?: throw DomainException(ErrorCode.NOT_FOUND)
        if (old.revision != command.expectedRevision) throw DomainException(ErrorCode.STALE_RECORD)
        val link = command.link
        val before = db.quotes().link(old.id)
        // Only what this sets is checked, so a link that is already there can always be loosened or removed.
        if (link != null && ((link.finnhubSymbol != null && link.finnhubSymbol != before?.finnhub_symbol &&
                old.currency_code != QuoteRules.FINNHUB_CURRENCY) || (link.eodhdCurrency != null &&
                old.currency_code != link.eodhdCurrency &&
                (link.eodhdSymbol != before?.eodhd_symbol || link.eodhdCurrency != before?.eodhd_currency)))) {
            throw DomainException(ErrorCode.QUOTE_CURRENCY)
        }
        // A code replaced by another takes the prices it brought: they were another instrument's.
        val replaced = replacedSources(db, old.id, link)
        replaced.forEach { db.quotes().deletePricesOf(old.id, it.name) }
        if (link == null) {
            db.quotes().deleteLink(old.id)
            db.quotes().deleteInstrumentState(old.id)
        } else {
            db.quotes().saveLink(InstrumentQuoteLinkEntity(old.id, link.eodhdSymbol, link.finnhubSymbol, link.autoUpdate,
                revision = R.add(before?.revision ?: 0, 1), updated_at_ms = now, eodhd_currency = link.eodhdCurrency))
        }
        // The fetch record described the old code too: it goes back to the latest close still here.
        if (link != null && replaced.isNotEmpty()) {
            db.quotes().saveInstrumentState(InstrumentQuoteStateEntity(old.id,
                last_close_day = db.quotes().latestCloseDay(old.id)))
        }
        // Days found missing were for the daily update of the code that had them; without both there is nothing to fill.
        if (link?.autoUpdate != true || replaced.isNotEmpty()) db.quotes().deleteGaps(old.id)
        if (db.instruments().touch(old.id, old.revision, now) != 1) throw DomainException(ErrorCode.STALE_RECORD)
        if (replaced.isNotEmpty()) followNewestPrice(db, old.id, now)
        fault(TransactionPoint.AFTER_BUSINESS)
        return OperationResult("INSTRUMENT", old.id)
    }

    /**
     * Whether [command] only stores a daily close, replacing nothing anyone typed. Its price row then tells everything
     * there is to tell (the service, the trading day and when it came), so it needs no event in the history: one for
     * every instrument on every trading day would soon outnumber what the user did.
     */
    suspend fun isRoutine(command: ApplyQuotedCloses, zone: ZoneId): Boolean =
        command.provider == QuoteProviderId.FINNHUB && command.replaceFrom.let { from ->
            from == null || db.quotes().typedPricesFrom(command.instrumentId, CloseDates.startOf(from, zone)) == 0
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
        val currency = when (command.provider) {
            QuoteProviderId.EODHD -> link.eodhd_currency
            QuoteProviderId.FINNHUB -> QuoteRules.FINNHUB_CURRENCY
        }
        if (currency != null && currency != old.currency_code) throw DomainException(ErrorCode.QUOTE_CURRENCY)
        command.replaceFrom?.let { db.quotes().deleteTypedPricesFrom(old.id, CloseDates.startOf(it, zone)) }
        val source = PriceSource.of(command.provider).name
        // A close already there for the day, from either service, is replaced: (instrument, close_day) is unique.
        closes.forEach { close ->
            db.statistics().insertPrice(InstrumentPriceEntity(instrument_id = old.id, price_e5 = close.priceE5,
                currency_code = old.currency_code, effective_at_ms = CloseDates.startOf(close.epochDay, zone),
                created_at_ms = now, source = source, close_day = close.epochDay))
        }
        // The zone has changed and the earlier closes do not follow it yet: all of them are checked next time.
        db.quotes().localState()?.let { state ->
            if (state.closes_zone != null && state.closes_zone != zone.id)
                db.quotes().saveLocalState(state.copy(closes_zone = null))
        }
        followNewestPrice(db, old.id, now)
        fault(TransactionPoint.AFTER_BUSINESS)
        return OperationResult("INSTRUMENT", old.id)
    }

    companion object {
        /** The current price becomes the newest price left in the history, dated as that price is. */
        suspend fun followNewestPrice(db: ValnookDatabase, instrumentId: Long, now: Long) {
            val current = db.instruments().instrument(instrumentId) ?: throw DomainException(ErrorCode.NOT_FOUND)
            val newest = db.quotes().latestPrice(instrumentId) ?: return
            if (newest.price_e5 == current.current_price_e5 && newest.effective_at_ms == current.price_updated_at_ms) return
            if (db.instruments().updateCurrentPriceFromHistory(instrumentId, newest.price_e5, newest.effective_at_ms, now) != 1)
                throw DomainException(ErrorCode.STALE_RECORD)
        }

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
            if (db.quotes().earliestCloseOf(instrumentId, source.name) == null) return null
            val field = if (source == PriceSource.EODHD) "eodhd_symbol" else "finnhub_symbol"
            return db.quotes().formerLinks(instrumentId.toString()).firstNotNullOfOrNull { record ->
                JSONObject(record).getJSONObject("quote_link").let { if (it.isNull(field)) null else it.getString(field) }
            }
        }
    }
}
