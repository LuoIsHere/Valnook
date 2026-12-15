package dev.valnook.data.database

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Upsert
import kotlinx.coroutines.flow.Flow

/** Gap statuses as stored in [QuoteGapEntity.status]. */
object QuoteGapStatus {
    const val PENDING = "PENDING"
    const val FILLED = "FILLED"
    const val IGNORED = "IGNORED"
}

/** Instruments' codes at the price services, and this device's record of fetching from them. */
@Dao
interface QuoteDao {
    @Query("SELECT * FROM instrument_quote_links WHERE instrument_id=:instrumentId")
    suspend fun link(instrumentId: Long): InstrumentQuoteLinkEntity?

    @Query("SELECT * FROM instrument_quote_links ORDER BY instrument_id")
    suspend fun links(): List<InstrumentQuoteLinkEntity>

    @Query("SELECT * FROM instrument_quote_links ORDER BY instrument_id")
    fun observeLinks(): Flow<List<InstrumentQuoteLinkEntity>>

    @Upsert
    suspend fun saveLink(value: InstrumentQuoteLinkEntity)

    @Query("DELETE FROM instrument_quote_links WHERE instrument_id=:instrumentId")
    suspend fun deleteLink(instrumentId: Long): Int

    /** Null until something is saved; read as [QuoteLocalStateEntity] defaults. */
    @Query("SELECT * FROM quote_local_state WHERE id=1")
    suspend fun localState(): QuoteLocalStateEntity?

    @Query("SELECT * FROM quote_local_state WHERE id=1")
    fun observeLocalState(): Flow<QuoteLocalStateEntity?>

    @Upsert
    suspend fun saveLocalState(value: QuoteLocalStateEntity)

    @Query("SELECT * FROM instrument_quote_state WHERE instrument_id=:instrumentId")
    suspend fun instrumentState(instrumentId: Long): InstrumentQuoteStateEntity?

    @Query("SELECT * FROM instrument_quote_state ORDER BY instrument_id")
    fun observeInstrumentStates(): Flow<List<InstrumentQuoteStateEntity>>

    @Query("SELECT * FROM instrument_quote_state ORDER BY instrument_id")
    suspend fun instrumentStates(): List<InstrumentQuoteStateEntity>

    @Upsert
    suspend fun saveInstrumentState(value: InstrumentQuoteStateEntity)

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insertGaps(rows: List<QuoteGapEntity>)

    @Query("SELECT * FROM quote_gaps WHERE status='PENDING' ORDER BY instrument_id,from_day")
    fun observePendingGaps(): Flow<List<QuoteGapEntity>>

    @Query("SELECT * FROM quote_gaps WHERE status='PENDING' ORDER BY instrument_id,from_day")
    suspend fun pendingGaps(): List<QuoteGapEntity>

    @Query("SELECT * FROM quote_gaps WHERE id IN (:ids) AND status='PENDING' ORDER BY instrument_id,from_day")
    suspend fun pendingGaps(ids: List<Long>): List<QuoteGapEntity>

    /** Pending gaps of one instrument lying wholly within [fromDay]..[toDay], once closes for those days came in. */
    @Query("""UPDATE quote_gaps SET status='FILLED' WHERE instrument_id=:instrumentId AND status='PENDING'
        AND from_day>=:fromDay AND to_day<=:toDay""")
    suspend fun fillGapsWithin(instrumentId: Long, fromDay: Long, toDay: Long): Int

    /** Only pending gaps change, so a gap filled or dismissed elsewhere meanwhile keeps its status. */
    @Query("UPDATE quote_gaps SET status=:status WHERE id IN (:ids) AND status='PENDING'")
    suspend fun setGapStatus(ids: List<Long>, status: String): Int

    /** After a restore: when and how the last update ran described the replaced data. The switch and notice stay. */
    @Query("UPDATE quote_local_state SET last_checked_day=NULL,last_run_at_ms=NULL,last_error=NULL WHERE id=1")
    suspend fun clearSyncRecord()

    /** The keys were replaced (by a restore): neither counts as verified until checked again. */
    @Query("UPDATE quote_local_state SET eodhd_key_verified=0,finnhub_key_verified=0 WHERE id=1")
    suspend fun forgetKeyChecks()

    /**
     * The prices either service gave for one day, [fromMs] inclusive to [toMs] exclusive. `is_deleted IN (0,1)`
     * matches every row; it is there so the (instrument, is_deleted, time) index narrows to the day. Without it only
     * the instrument part of the index applies, and storing a long history, one day at a time, rereads the
     * instrument's every price for each day.
     */
    @Query("""DELETE FROM instrument_price_history WHERE instrument_id=:instrumentId AND is_deleted IN (0,1)
        AND source IN ('EODHD','FINNHUB') AND effective_at_ms>=:fromMs AND effective_at_ms<:toMs""")
    suspend fun deleteQuotedPrices(instrumentId: Long, fromMs: Long, toMs: Long): Int

    /** The prices typed by hand or set from trades at [fromMs] and after. */
    @Query("""DELETE FROM instrument_price_history WHERE instrument_id=:instrumentId
        AND source IN ('MANUAL','TRADE') AND effective_at_ms>=:fromMs""")
    suspend fun deleteTypedPricesFrom(instrumentId: Long, fromMs: Long): Int

    /** Every price one source gave; used when the code that fetched them is replaced. */
    @Query("DELETE FROM instrument_price_history WHERE instrument_id=:instrumentId AND source=:source")
    suspend fun deletePricesOf(instrumentId: Long, source: String): Int

    @Query("SELECT MIN(effective_at_ms) FROM instrument_price_history WHERE instrument_id=:instrumentId AND source=:source")
    suspend fun earliestPriceOf(instrumentId: Long, source: String): Long?

    /** How many prices typed by hand or set from trades take effect at [fromMs] or after. */
    @Query("""SELECT COUNT(*) FROM instrument_price_history WHERE instrument_id=:instrumentId AND is_deleted=0
        AND source IN ('MANUAL','TRADE') AND effective_at_ms>=:fromMs""")
    suspend fun typedPricesFrom(instrumentId: Long, fromMs: Long): Int

    /** When each close from either service takes effect, from [fromMs] inclusive to [toMs] exclusive. */
    @Query("""SELECT effective_at_ms FROM instrument_price_history WHERE instrument_id=:instrumentId AND is_deleted=0
        AND source IN ('EODHD','FINNHUB') AND effective_at_ms>=:fromMs AND effective_at_ms<:toMs""")
    suspend fun quotedPriceTimes(instrumentId: Long, fromMs: Long, toMs: Long): List<Long>

    /**
     * The records of the instrument as it was before each change of its codes that started with some, latest first;
     * each holds them in its `quote_link` object.
     */
    @Query("""SELECT before_json FROM audit_events WHERE entity_kind='INSTRUMENT' AND entity_id=:instrumentId
        AND before_json LIKE '%"quote_link":{%' ORDER BY recorded_at_ms DESC,rowid DESC LIMIT 20""")
    suspend fun formerLinks(instrumentId: String): List<String>

    /** The newest price left, which the current price follows. */
    @Query("""SELECT * FROM instrument_price_history WHERE instrument_id=:instrumentId AND is_deleted=0
        ORDER BY effective_at_ms DESC,id DESC LIMIT 1""")
    suspend fun latestPrice(instrumentId: Long): InstrumentPriceEntity?

    /** When the newest close from either service takes effect; null when the instrument has none. */
    @Query("""SELECT MAX(effective_at_ms) FROM instrument_price_history WHERE instrument_id=:instrumentId
        AND is_deleted=0 AND source IN ('EODHD','FINNHUB')""")
    suspend fun latestQuotedPriceAt(instrumentId: Long): Long?

    @Query("DELETE FROM instrument_quote_state WHERE instrument_id=:instrumentId")
    suspend fun deleteInstrumentState(instrumentId: Long): Int

    @Query("DELETE FROM quote_gaps WHERE instrument_id=:instrumentId")
    suspend fun deleteGaps(instrumentId: Long): Int

    /** Prices whose source this version does not know; a restore refuses an archive with any. */
    @Query("SELECT COUNT(*) FROM instrument_price_history WHERE source NOT IN ('MANUAL','TRADE','EODHD','FINNHUB')")
    suspend fun unknownPriceSources(): Int

    @Query("DELETE FROM instrument_quote_links")
    suspend fun clearLinks()

    @Query("DELETE FROM quote_local_state")
    suspend fun clearLocalState()

    @Query("DELETE FROM instrument_quote_state")
    suspend fun clearInstrumentStates()

    @Query("DELETE FROM quote_gaps")
    suspend fun clearGaps()
}
