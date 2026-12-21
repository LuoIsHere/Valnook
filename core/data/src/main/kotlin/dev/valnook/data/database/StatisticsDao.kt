package dev.valnook.data.database

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import kotlinx.coroutines.flow.Flow

@Dao
interface StatisticsDao {
    @Query("SELECT source_revision FROM statistics_state WHERE id=1")
    fun observeRevision(): Flow<Long?>

    @Query("SELECT * FROM statistics_state WHERE id=1")
    suspend fun state(): StatisticsStateEntity?

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insertState(value: StatisticsStateEntity)

    @Query("""UPDATE statistics_state SET source_revision=source_revision+1,
        earliest_invalidated_epoch_day=CASE
            WHEN earliest_invalidated_epoch_day IS NULL THEN :epochDay
            WHEN earliest_invalidated_epoch_day>:epochDay THEN :epochDay
            ELSE earliest_invalidated_epoch_day END WHERE id=1""")
    suspend fun markInvalid(epochDay: Long): Int


    @Query("""DELETE FROM statistics_cache
        WHERE epoch_day>=(SELECT earliest_invalidated_epoch_day FROM statistics_state WHERE id=1)""")
    suspend fun deleteInvalidatedCache(): Int

    /**
     * Days from [epochDay] on are dropped; earlier rows stay valid as they are, without rewriting them on every
     * command. A value computed before this change cannot be stored after it: [StatisticsCacheEntity] rows are
     * committed only while the state still has the revision they were computed at.
     */
    @androidx.room.Transaction
    suspend fun invalidate(epochDay: Long) {
        markInvalid(epochDay)
        deleteInvalidatedCache()
    }

    @Query("UPDATE statistics_state SET earliest_invalidated_epoch_day=NULL WHERE id=1 AND source_revision=:revision")
    suspend fun markValid(revision: Long): Int

    @Query("""UPDATE statistics_state SET rule_version=:ruleVersion,source_revision=source_revision+1,
        earliest_invalidated_epoch_day=:epochDay WHERE id=1 AND rule_version<:ruleVersion""")
    suspend fun upgradeRule(ruleVersion: Int, epochDay: Long): Int

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertCache(values: List<StatisticsCacheEntity>)

    // Rows are never newer than the state: any row left after the invalidations is valid at [revision].
    @Query("""SELECT * FROM statistics_cache WHERE metric=:metric AND epoch_day BETWEEN :firstDay AND :lastDay
        AND source_revision<=:revision AND rule_version=:ruleVersion ORDER BY epoch_day""")
    suspend fun cached(metric: String, firstDay: Long, lastDay: Long, revision: Long,
        ruleVersion: Int): List<StatisticsCacheEntity>

    @Query("DELETE FROM statistics_cache WHERE epoch_day>=:epochDay")
    suspend fun deleteCacheFrom(epochDay: Long)

    @Query("DELETE FROM statistics_cache")
    suspend fun clearCache()

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertPrice(value: InstrumentPriceEntity): Long

    @Query("SELECT * FROM instrument_price_history WHERE is_deleted=0 ORDER BY instrument_id,effective_at_ms,id")
    suspend fun prices(): List<InstrumentPriceEntity>
    /** Every price of one instrument, newest first; the trend keeps one a day, so no row count can stand for its days. */
    @Query("""SELECT * FROM instrument_price_history WHERE instrument_id=:instrumentId AND is_deleted=0
        ORDER BY effective_at_ms DESC,id DESC""")
    fun pricesNewestFirst(instrumentId: Long): Flow<List<InstrumentPriceEntity>>

    @Query("""SELECT * FROM instrument_price_history WHERE instrument_id=:instrumentId AND is_deleted=0
        AND effective_at_ms<=:now ORDER BY effective_at_ms DESC,id DESC LIMIT 1""")
    suspend fun latestPrice(instrumentId: Long, now: Long): InstrumentPriceEntity?

    @Query("SELECT * FROM cash_entries WHERE is_deleted=0 ORDER BY occurred_at_ms,id")
    suspend fun cashEntries(): List<CashEntryEntity>

    @Query("SELECT * FROM cash_accounts ORDER BY id")
    suspend fun currentCash(): List<CashEntity>

    @Query("SELECT * FROM credit_account_profiles ORDER BY account_id")
    suspend fun creditProfiles(): List<CreditAccountProfileEntity>

    @Query("SELECT * FROM term_deposits ORDER BY start_epoch_day,id")
    suspend fun deposits(): List<DepositEntity>

    @Query("""SELECT p.id,p.savings_account_id,p.instrument_id,s.currency_code FROM investments p
        JOIN instruments s ON s.id=p.instrument_id ORDER BY p.id""")
    suspend fun positions(): List<StatisticsPositionRow>

    @Query("SELECT * FROM investment_trades WHERE is_deleted=0 ORDER BY investment_id,occurred_at_ms,id")
    suspend fun trades(): List<TradeEntity>

    // One account's trend reads only what it needs: its cash, entries and deposits, and every account's positions,
    // trades and prices of the instruments it holds, as any account's trade prices them.
    @Query("SELECT * FROM cash_accounts WHERE savings_account_id=:accountId ORDER BY id")
    suspend fun currentCashOf(accountId: Long): List<CashEntity>

    @Query("""SELECT e.* FROM cash_entries e JOIN cash_accounts c ON c.id=e.cash_account_id
        WHERE c.savings_account_id=:accountId AND e.is_deleted=0 ORDER BY e.occurred_at_ms,e.id""")
    suspend fun cashEntriesOf(accountId: Long): List<CashEntryEntity>

    @Query("SELECT * FROM term_deposits WHERE savings_account_id=:accountId ORDER BY start_epoch_day,id")
    suspend fun depositsOf(accountId: Long): List<DepositEntity>

    @Query("""SELECT p.id,p.savings_account_id,p.instrument_id,s.currency_code FROM investments p
        JOIN instruments s ON s.id=p.instrument_id
        WHERE p.instrument_id IN (SELECT instrument_id FROM investments WHERE savings_account_id=:accountId) ORDER BY p.id""")
    suspend fun positionsOfInstrumentsHeldBy(accountId: Long): List<StatisticsPositionRow>

    @Query("""SELECT t.* FROM investment_trades t JOIN investments p ON p.id=t.investment_id WHERE t.is_deleted=0
        AND p.instrument_id IN (SELECT instrument_id FROM investments WHERE savings_account_id=:accountId)
        ORDER BY t.investment_id,t.occurred_at_ms,t.id""")
    suspend fun tradesOfInstrumentsHeldBy(accountId: Long): List<TradeEntity>

    /**
     * The prices that value days from [fromMs] on: every price from then, and each instrument's last price before it,
     * which stands until the next one. A price service can bring decades of closes, so the statistics read only
     * these rather than every price. Both halves go through the (instrument, is_deleted, time) index; CROSS JOIN
     * keeps SQLite starting from the instruments, where a plain join would scan the whole index for its order.
     */
    @Query("""SELECT h.* FROM instruments s CROSS JOIN instrument_price_history h ON h.instrument_id=s.id
        WHERE h.is_deleted=0 AND h.effective_at_ms>=:fromMs
        UNION ALL
        SELECT h.* FROM instruments s JOIN instrument_price_history h ON h.id=(SELECT p.id FROM instrument_price_history p
            WHERE p.instrument_id=s.id AND p.is_deleted=0 AND p.effective_at_ms<:fromMs
            ORDER BY p.effective_at_ms DESC,p.id DESC LIMIT 1)
        ORDER BY instrument_id,effective_at_ms,id""")
    suspend fun pricesFrom(fromMs: Long): List<InstrumentPriceEntity>

    /** [pricesFrom] for the instruments one account holds. */
    @Query("""SELECT h.* FROM instruments s JOIN instrument_price_history h ON h.instrument_id=s.id
        WHERE s.id IN (SELECT instrument_id FROM investments WHERE savings_account_id=:accountId)
        AND h.is_deleted=0 AND h.effective_at_ms>=:fromMs
        UNION ALL
        SELECT h.* FROM instruments s JOIN instrument_price_history h ON h.id=(SELECT p.id FROM instrument_price_history p
            WHERE p.instrument_id=s.id AND p.is_deleted=0 AND p.effective_at_ms<:fromMs
            ORDER BY p.effective_at_ms DESC,p.id DESC LIMIT 1)
        WHERE s.id IN (SELECT instrument_id FROM investments WHERE savings_account_id=:accountId)
        ORDER BY instrument_id,effective_at_ms,id""")
    suspend fun pricesOfInstrumentsHeldByFrom(accountId: Long, fromMs: Long): List<InstrumentPriceEntity>

    @Query("SELECT * FROM app_settings WHERE id=1")
    suspend fun settings(): SettingsEntity?

    @Query("SELECT * FROM fx_rates ORDER BY source_currency,target_currency")
    suspend fun rates(): List<FxRateEntity>

    @Query("DELETE FROM statistics_baseline_items")
    suspend fun clearBaselineItems()

    @Query("""INSERT INTO statistics_baseline_items(item_kind,reference_id,account_id,instrument_id,currency_code,amount_long,secondary_long)
        SELECT 'CASH',id,savings_account_id,NULL,currency_code,balance_minor,NULL FROM cash_accounts""")
    suspend fun captureCashBaseline()

    @Query("""INSERT INTO statistics_baseline_items(item_kind,reference_id,account_id,instrument_id,currency_code,amount_long,secondary_long)
        SELECT 'DEPOSIT',id,savings_account_id,NULL,currency_code,principal_minor,NULL FROM term_deposits WHERE status='OPEN'""")
    suspend fun captureDepositBaseline()

    @Query("""INSERT INTO statistics_baseline_items(item_kind,reference_id,account_id,instrument_id,currency_code,amount_long,secondary_long)
        SELECT 'POSITION',p.id,p.savings_account_id,p.instrument_id,s.currency_code,p.holding_quantity_e8,s.current_price_e5
        FROM investments p JOIN instruments s ON s.id=p.instrument_id""")
    suspend fun capturePositionBaseline()

    @Query("DELETE FROM statistics_state")
    suspend fun clearState()

    @Query("DELETE FROM instrument_price_history")
    suspend fun clearPrices()

    /** Service closes for [instrumentIds] inside [fromDay]..[toDay], ordered by trading day. */
    @Query("""SELECT * FROM instrument_price_history
        WHERE is_deleted=0 AND instrument_id IN (:instrumentIds)
        AND source IN ('FINNHUB','EODHD') AND close_day BETWEEN :fromDay AND :toDay
        ORDER BY instrument_id, close_day, id""")
    suspend fun serviceClosesInRange(instrumentIds: List<Long>, fromDay: Long, toDay: Long): List<InstrumentPriceEntity>

    /** Each instrument's latest service close strictly before [beforeDay], for the previous-close baseline. */
    @Query("""SELECT h.* FROM instruments s JOIN instrument_price_history h ON h.id=(
        SELECT p.id FROM instrument_price_history p
        WHERE p.instrument_id=s.id AND p.is_deleted=0
        AND p.source IN ('FINNHUB','EODHD') AND p.close_day IS NOT NULL AND p.close_day<:beforeDay
        ORDER BY p.close_day DESC, p.id DESC LIMIT 1)
        WHERE s.id IN (:instrumentIds)
        ORDER BY h.instrument_id""")
    suspend fun latestServiceClosesBefore(instrumentIds: List<Long>, beforeDay: Long): List<InstrumentPriceEntity>

    /** Non-deleted trades across all accounts for [instrumentIds] occurring before [endMsExclusive]. */
    @Query("""SELECT p.instrument_id, t.direction, t.quantity_e8, t.execution_price_e8, t.amount_minor,
        t.fee_minor, t.occurred_at_ms
        FROM investment_trades t JOIN investments p ON p.id=t.investment_id
        WHERE t.is_deleted=0 AND p.instrument_id IN (:instrumentIds) AND t.occurred_at_ms<:endMsExclusive
        ORDER BY p.instrument_id, t.occurred_at_ms, t.id""")
    suspend fun tradesForInstrumentsUpTo(instrumentIds: List<Long>, endMsExclusive: Long): List<CalendarTradeRow>
}

data class CalendarTradeRow(
    val instrument_id: Long,
    val direction: String,
    val quantity_e8: Long,
    val execution_price_e8: Long,
    val amount_minor: Long,
    val fee_minor: Long,
    val occurred_at_ms: Long,
)
