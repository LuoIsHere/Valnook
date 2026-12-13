package dev.valnook.data.database

import androidx.room.Dao
import androidx.room.Query

/** The positions of the instrument `:instrumentId`, in every account. */
private const val POSITIONS = "SELECT id FROM investments WHERE instrument_id=:instrumentId"

/** The trades of those positions. */
private const val TRADES = """SELECT t.id FROM investment_trades t JOIN investments p ON p.id=t.investment_id
    WHERE p.instrument_id=:instrumentId"""

/** Audit events about the instrument, its positions, their trades and its prices (entity ids are stored as text). */
private const val EVENTS = """(entity_kind='INSTRUMENT' AND entity_id=CAST(:instrumentId AS TEXT))
    OR (entity_kind='INVESTMENT' AND entity_id IN (SELECT CAST(id AS TEXT) FROM investments WHERE instrument_id=:instrumentId))
    OR (entity_kind='INVESTMENT_TRADE' AND entity_id IN (SELECT CAST(t.id AS TEXT) FROM investment_trades t
        JOIN investments p ON p.id=t.investment_id WHERE p.instrument_id=:instrumentId))
    OR (entity_kind='INSTRUMENT_PRICE' AND entity_id IN
        (SELECT CAST(id AS TEXT) FROM instrument_price_history WHERE instrument_id=:instrumentId))"""

/**
 * What deleting an instrument counts and deletes in every account, so every table and column is checked when the app
 * is built. Called only inside the financial command transaction, in the order the deletion needs.
 */
@Dao
interface InstrumentDeletionDao {
    @Query("SELECT COALESCE(SUM(holding_quantity_e8),0) FROM investments WHERE instrument_id=:instrumentId")
    suspend fun holdingE8(instrumentId: Long): Long

    @Query("SELECT COUNT(DISTINCT savings_account_id) FROM investments WHERE instrument_id=:instrumentId")
    suspend fun accountCount(instrumentId: Long): Int

    @Query("SELECT COUNT(*) FROM investment_trades WHERE is_deleted=0 AND investment_id IN ($POSITIONS)")
    suspend fun activeTradeCount(instrumentId: Long): Int

    @Query("SELECT COUNT(*) FROM instrument_price_history WHERE instrument_id=:instrumentId AND is_deleted=0")
    suspend fun priceCount(instrumentId: Long): Int

    @Query("""SELECT COUNT(*) FROM cash_entries WHERE source_kind IN ('TRADE','DIVIDEND') AND is_deleted=0
        AND source_id IN ($TRADES)""")
    suspend fun cashEntryCount(instrumentId: Long): Int

    /** Entries of [source] made by the trades keep their amounts but point at nothing, marked [removed]. */
    @Query("""UPDATE cash_entries SET source_kind=:removed,source_id=NULL,revision=revision+1,updated_at_ms=:now
        WHERE source_kind=:source AND source_id IN ($TRADES)""")
    suspend fun detachCashEntries(instrumentId: Long, source: String, removed: String, now: Long)

    @Query("DELETE FROM audit_event_accounts WHERE event_id IN (SELECT event_id FROM audit_events WHERE $EVENTS)")
    suspend fun deleteEventLinks(instrumentId: Long)

    @Query("DELETE FROM audit_events WHERE $EVENTS")
    suspend fun deleteEvents(instrumentId: Long)

    @Query("""DELETE FROM statistics_baseline_items WHERE instrument_id=:instrumentId
        OR (item_kind='POSITION' AND reference_id IN ($POSITIONS))""")
    suspend fun deleteBaselineItems(instrumentId: Long)

    @Query("DELETE FROM demo_labels WHERE entity_kind='INSTRUMENT' AND entity_id=:instrumentId")
    suspend fun deleteDemoLabels(instrumentId: Long)

    @Query("DELETE FROM instrument_price_history WHERE instrument_id=:instrumentId")
    suspend fun deletePrices(instrumentId: Long)

    /** Its codes at the price services; backed up like the instrument, so they go with it. */
    @Query("DELETE FROM instrument_quote_links WHERE instrument_id=:instrumentId")
    suspend fun deleteQuoteLink(instrumentId: Long)

    /** This device's fetch record and possibly missing days of it, which have no foreign key to hold them back. */
    @Query("DELETE FROM instrument_quote_state WHERE instrument_id=:instrumentId")
    suspend fun deleteQuoteState(instrumentId: Long)

    @Query("DELETE FROM quote_gaps WHERE instrument_id=:instrumentId")
    suspend fun deleteQuoteGaps(instrumentId: Long)

    @Query("DELETE FROM investment_trades WHERE investment_id IN ($POSITIONS)")
    suspend fun deleteTrades(instrumentId: Long)

    @Query("DELETE FROM investments WHERE instrument_id=:instrumentId")
    suspend fun deletePositions(instrumentId: Long)

    @Query("DELETE FROM instruments WHERE id=:instrumentId")
    suspend fun deleteInstrument(instrumentId: Long)
}
