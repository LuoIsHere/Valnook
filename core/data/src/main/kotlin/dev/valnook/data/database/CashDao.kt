package dev.valnook.data.database

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.Query
import kotlinx.coroutines.flow.Flow

/** [CashEntryTradeColumns] as trade_* columns, from the trade `t` and the instrument [TRADE_INSTRUMENT] joins. */
internal const val TRADE_COLUMNS = """t.direction AS trade_direction,t.quantity_e8 AS trade_quantity_e8,
    t.execution_price_e8 AS trade_price_e8,t.amount_minor AS trade_amount_minor,t.fee_minor AS trade_fee_minor,
    t.currency_code AS trade_currency_code,ins.name AS trade_instrument_name,ins.symbol AS trade_instrument_symbol"""

/** The instrument `ins` behind the trade `t` of a ledger entry; nothing for other sources. */
internal const val TRADE_INSTRUMENT = """LEFT JOIN investments iv ON iv.id=t.investment_id
    LEFT JOIN instruments ins ON ins.id=iv.instrument_id"""

@Dao
interface CashDao {
    // One snapshot for all subaccounts; no per-row history query or audit movement double counting.
    @Query("""SELECT c.id AS cashId,c.balance_minor AS balance,c.created_at_ms AS createdAt,
        (SELECT baseline_at_ms FROM statistics_state WHERE id=1) AS baseline,
        e.occurred_at_ms AS occurredAt,e.delta_minor AS delta
        FROM cash_accounts c LEFT JOIN cash_entries e ON e.cash_account_id=c.id
        AND e.is_deleted=0 AND e.occurred_at_ms>=:startMs
        WHERE c.savings_account_id=:accountId ORDER BY c.id,e.occurred_at_ms,e.id""")
    fun trends(accountId:Long,startMs:Long):Flow<List<CashTrendRow>>

    @Query("SELECT MIN(occurred_at_ms) AS firstMs,MAX(occurred_at_ms) AS lastMs FROM cash_entries WHERE cash_account_id=:id AND is_deleted=0")
    fun monthBounds(id: Long): Flow<dev.valnook.domain.repository.LedgerBounds>

    @Query(
        "SELECT MIN(occurred_at_ms) AS firstMs,MAX(occurred_at_ms) AS lastMs " +
            "FROM cash_entries WHERE savings_account_id=:accountId AND is_deleted=0",
    )
    fun accountMonthBounds(accountId: Long): Flow<dev.valnook.domain.repository.LedgerBounds>

    /** Changes whenever any sub-account, cash entry, or linked bill under [accountId] changes. */
    @Query("""SELECT COALESCE((SELECT SUM(revision) FROM cash_accounts WHERE savings_account_id=:accountId),0)
        +COALESCE((SELECT COUNT(*)*1000003+SUM(revision)+MAX(id)*31 FROM cash_entries WHERE savings_account_id=:accountId),0)
        +COALESCE((SELECT SUM(b.revision) FROM cash_entries e JOIN bill_entries b ON b.id=e.source_id
            WHERE e.savings_account_id=:accountId AND e.source_kind IN ('BILL','BILL_TRANSFER_IN')),0)""")
    fun accountRevision(accountId: Long): Flow<Long>

    /**
     * Newest first across all sub-accounts of [accountId] within [startMs, endMs).
     * balance_after_minor is computed strictly per cash_account_id using PARTITION BY so multi-currency
     * sub-accounts never mix balances.
     */
    @Query("""SELECT p.*,(SELECT c2.balance_minor FROM cash_accounts c2 WHERE c2.id=p.cash_account_id)
        -COALESCE((SELECT SUM(n.delta_minor) FROM cash_entries n WHERE n.cash_account_id=p.cash_account_id AND n.is_deleted=0
            AND (CASE WHEN :time IS NULL THEN n.occurred_at_ms>=:endMs
                ELSE n.occurred_at_ms>:time OR (n.occurred_at_ms=:time AND n.id>=:id) END)),0)
        -COALESCE(SUM(p.delta_minor) OVER (PARTITION BY p.cash_account_id ORDER BY p.occurred_at_ms DESC,p.id DESC
            ROWS BETWEEN UNBOUNDED PRECEDING AND 1 PRECEDING),0) AS balance_after_minor
        FROM (SELECT e.*,t.investment_id,c.name AS cash_account_name,
            b.type AS bill_type,b.note AS bill_note,b.transfer_kind AS bill_transfer_kind,b.counterparty AS bill_counterparty,
            bc.builtin_key AS bill_category_key,bc.custom_name AS bill_category_name,
            bs.builtin_key AS bill_sub_key,bs.custom_name AS bill_sub_name,
            fa.name AS bill_from_account,fc.name AS bill_from_cash,ta.name AS bill_to_account,tc.name AS bill_to_cash,
            pb.note AS bill_parent_note,$TRADE_COLUMNS
        FROM cash_entries e
        JOIN cash_accounts c ON c.id=e.cash_account_id
        LEFT JOIN investment_trades t ON e.source_kind IN ('TRADE','DIVIDEND') AND t.id=e.source_id
        $TRADE_INSTRUMENT
        LEFT JOIN bill_entries b ON e.source_kind IN ('BILL','BILL_TRANSFER_IN') AND b.id=e.source_id
        LEFT JOIN bill_entries pb ON pb.id=b.parent_id
        LEFT JOIN bill_categories bc ON bc.id=b.category_id
        LEFT JOIN bill_categories bs ON bs.id=b.sub_category_id
        LEFT JOIN cash_accounts fc ON fc.id=b.cash_account_id
        LEFT JOIN savings_accounts fa ON fa.id=fc.savings_account_id
        LEFT JOIN cash_accounts tc ON tc.id=b.to_cash_account_id
        LEFT JOIN savings_accounts ta ON ta.id=tc.savings_account_id
        WHERE e.savings_account_id=:accountId AND e.is_deleted=0
        AND e.occurred_at_ms>=:startMs AND e.occurred_at_ms<:endMs
        AND (:time IS NULL OR e.occurred_at_ms<:time OR (e.occurred_at_ms=:time AND e.id<:id))
        ORDER BY e.occurred_at_ms DESC,e.id DESC LIMIT :size) p
        ORDER BY p.occurred_at_ms DESC,p.id DESC""")
    suspend fun accountMonthPage(accountId: Long, startMs: Long, endMs: Long, time: Long?, id: Long?, size: Int): List<CashEntryWithBalance>

    @Query("SELECT COALESCE(SUM(revision),0) FROM cash_accounts WHERE savings_account_id=:accountId AND currency_code=:code")
    fun ledgerRevision(accountId: Long, code: String): Flow<Long>

    /**
     * Changes whenever the sub-account's ledger would read differently: its balance, any of its entries (added,
     * removed, moved or edited, which bumps the entry's revision even when the amount stays) and the bills behind
     * them (a new note or category). A bill edit that keeps the amount leaves the account row untouched.
     */
    @Query("""SELECT COALESCE((SELECT revision FROM cash_accounts WHERE id=:cashAccountId),0)
        +COALESCE((SELECT COUNT(*)*1000003+SUM(revision)+MAX(id)*31 FROM cash_entries WHERE cash_account_id=:cashAccountId),0)
        +COALESCE((SELECT SUM(b.revision) FROM cash_entries e JOIN bill_entries b ON b.id=e.source_id
            WHERE e.cash_account_id=:cashAccountId AND e.source_kind IN ('BILL','BILL_TRANSFER_IN')),0)""")
    fun cashAccountRevision(cashAccountId: Long): Flow<Long>

    /**
     * A credit sub-account's bills within [startMs, endMs), as positive amounts: what left it, refunds and
     * reimbursements that came back, and everything else a bill brought in. Entries not made by a bill are left out.
     */
    @Query("""SELECT
        COALESCE(SUM(CASE WHEN e.source_kind='BILL' AND e.delta_minor<0 THEN -e.delta_minor ELSE 0 END),0) AS spent,
        COALESCE(SUM(CASE WHEN e.delta_minor>0 AND b.type IN ('REFUND','REIMBURSEMENT') THEN e.delta_minor ELSE 0 END),0) AS refunded,
        COALESCE(SUM(CASE WHEN e.delta_minor>0 AND b.type NOT IN ('REFUND','REIMBURSEMENT') THEN e.delta_minor ELSE 0 END),0) AS repaid
        FROM cash_entries e
        JOIN bill_entries b ON e.source_kind IN ('BILL','BILL_TRANSFER_IN') AND b.id=e.source_id
        WHERE e.cash_account_id=:cashAccountId AND e.is_deleted=0
        AND e.occurred_at_ms>=:startMs AND e.occurred_at_ms<:endMs""")
    fun creditCycleTotals(cashAccountId: Long, startMs: Long, endMs: Long): Flow<CreditCycleTotalsRow>

    /**
     * The balance just before [timeMs]: today's balance less every entry from then on, as the ledger works out each
     * row's balance. Null when the sub-account was created at or after [timeMs] (or does not exist).
     */
    @Query("""SELECT c.balance_minor-COALESCE((SELECT SUM(n.delta_minor) FROM cash_entries n
            WHERE n.cash_account_id=c.id AND n.is_deleted=0 AND n.occurred_at_ms>=:timeMs),0)
        FROM cash_accounts c WHERE c.id=:cashAccountId AND c.created_at_ms<:timeMs""")
    fun balanceBefore(cashAccountId: Long, timeMs: Long): Flow<Long?>

    /**
     * Every entry of the sub-accounts [ids] from [startMs] on, oldest first, with what made it: the bill's type, and
     * whether the bill moves money into a credit card. Balances over a range are worked back from these, as
     * [balanceBefore] does for one moment, so a long range needs one read rather than one per day or month.
     */
    @Query("""SELECT e.cash_account_id AS cashId,e.occurred_at_ms AS occurredAt,e.delta_minor AS delta,
        e.source_kind AS source,b.type AS billType,
        EXISTS(SELECT 1 FROM credit_account_profiles p WHERE p.account_id=b.to_cash_account_id) AS toCard
        FROM cash_entries e
        LEFT JOIN bill_entries b ON e.source_kind IN ('BILL','BILL_TRANSFER_IN') AND b.id=e.source_id
        WHERE e.cash_account_id IN (:ids) AND e.is_deleted=0 AND e.occurred_at_ms>=:startMs
        ORDER BY e.occurred_at_ms,e.id""")
    suspend fun historyEntries(ids: List<Long>, startMs: Long): List<HistoryEntryRow>

    /**
     * What the entries of each of [ids] from [timeMs] on add up to, so a balance on a past day is today's balance less
     * it without reading the entries; sub-accounts with none are absent.
     */
    @Query("""SELECT cash_account_id AS cashId,SUM(delta_minor) AS total FROM cash_entries
        WHERE cash_account_id IN (:ids) AND is_deleted=0 AND occurred_at_ms>=:timeMs GROUP BY cash_account_id""")
    suspend fun historySumsFrom(ids: List<Long>, timeMs: Long): List<HistorySumRow>

    /** When each of [ids] was added, and the statistics baseline: past balances are known from the later of the two. */
    @Query("""SELECT id AS cashId,created_at_ms AS createdAt,
        (SELECT baseline_at_ms FROM statistics_state WHERE id=1) AS baseline FROM cash_accounts WHERE id IN (:ids)""")
    suspend fun historyStarts(ids: List<Long>): List<HistoryStartRow>

    @Query("""SELECT e.*,t.investment_id,c.name AS cash_account_name FROM cash_entries e
        JOIN cash_accounts c ON c.id=e.cash_account_id
        LEFT JOIN investment_trades t ON e.source_kind IN ('TRADE','DIVIDEND') AND t.id=e.source_id
        WHERE e.savings_account_id=:accountId AND e.currency_code=:code AND e.is_deleted=0
        AND (:time IS NULL OR e.occurred_at_ms<:time OR (e.occurred_at_ms=:time AND e.id<:id))
        ORDER BY e.occurred_at_ms DESC,e.id DESC LIMIT :size""")
    suspend fun ledgerPage(accountId: Long, code: String, time: Long?, id: Long?, size: Int): List<CashEntryWithSource>

    @Query("""SELECT e.*,t.investment_id,c.name AS cash_account_name FROM cash_entries e
        JOIN cash_accounts c ON c.id=e.cash_account_id
        LEFT JOIN investment_trades t ON e.source_kind IN ('TRADE','DIVIDEND') AND t.id=e.source_id
        WHERE e.cash_account_id=:cashAccountId AND e.is_deleted=0
        AND (:time IS NULL OR e.occurred_at_ms<:time OR (e.occurred_at_ms=:time AND e.id<:id))
        ORDER BY e.occurred_at_ms DESC,e.id DESC LIMIT :size""")
    suspend fun cashAccountLedgerPage(cashAccountId: Long, time: Long?, id: Long?, size: Int): List<CashEntryWithSource>

    /**
     * Newest first, with the balance right after each row: the current balance less every later entry. The later
     * entries are those newer than the page (from the cursor on, or from the next month when there is no cursor) plus
     * the rows above it on the page. One statement, so the balance and the rows are read together. cash_entries is
     * canonical; cash_movements keeps the balance as it was written and goes stale once older entries change.
     */
    @Query("""SELECT p.*,(SELECT balance_minor FROM cash_accounts WHERE id=:cashAccountId)
        -COALESCE((SELECT SUM(n.delta_minor) FROM cash_entries n WHERE n.cash_account_id=:cashAccountId AND n.is_deleted=0
            AND (CASE WHEN :time IS NULL THEN n.occurred_at_ms>=:endMs
                ELSE n.occurred_at_ms>:time OR (n.occurred_at_ms=:time AND n.id>=:id) END)),0)
        -COALESCE(SUM(p.delta_minor) OVER (ORDER BY p.occurred_at_ms DESC,p.id DESC
            ROWS BETWEEN UNBOUNDED PRECEDING AND 1 PRECEDING),0) AS balance_after_minor
        FROM (SELECT e.*,t.investment_id,c.name AS cash_account_name,
            b.type AS bill_type,b.note AS bill_note,b.transfer_kind AS bill_transfer_kind,b.counterparty AS bill_counterparty,
            bc.builtin_key AS bill_category_key,bc.custom_name AS bill_category_name,
            bs.builtin_key AS bill_sub_key,bs.custom_name AS bill_sub_name,
            fa.name AS bill_from_account,fc.name AS bill_from_cash,ta.name AS bill_to_account,tc.name AS bill_to_cash,
            pb.note AS bill_parent_note,$TRADE_COLUMNS
        FROM cash_entries e
        JOIN cash_accounts c ON c.id=e.cash_account_id
        LEFT JOIN investment_trades t ON e.source_kind IN ('TRADE','DIVIDEND') AND t.id=e.source_id
        $TRADE_INSTRUMENT
        LEFT JOIN bill_entries b ON e.source_kind IN ('BILL','BILL_TRANSFER_IN') AND b.id=e.source_id
        LEFT JOIN bill_entries pb ON pb.id=b.parent_id
        LEFT JOIN bill_categories bc ON bc.id=b.category_id
        LEFT JOIN bill_categories bs ON bs.id=b.sub_category_id
        LEFT JOIN cash_accounts fc ON fc.id=b.cash_account_id
        LEFT JOIN savings_accounts fa ON fa.id=fc.savings_account_id
        LEFT JOIN cash_accounts tc ON tc.id=b.to_cash_account_id
        LEFT JOIN savings_accounts ta ON ta.id=tc.savings_account_id
        WHERE e.cash_account_id=:cashAccountId AND e.is_deleted=0
        AND e.occurred_at_ms>=:startMs AND e.occurred_at_ms<:endMs
        AND (:time IS NULL OR e.occurred_at_ms<:time OR (e.occurred_at_ms=:time AND e.id<:id))
        ORDER BY e.occurred_at_ms DESC,e.id DESC LIMIT :size) p
        ORDER BY p.occurred_at_ms DESC,p.id DESC""")
    suspend fun cashAccountMonthPage(cashAccountId: Long, startMs: Long, endMs: Long, time: Long?, id: Long?, size: Int): List<CashEntryWithBalance>

    @Query("""SELECT c.*,p.account_id AS profile_account_id,p.credit_limit_minor,p.statement_day,
        p.due_rule_type,p.due_rule_value,p.limit_source_account_id,p.statement_day_included,p.limit_ratio_e8,
        p.temp_limit_delta_minor,p.temp_limit_end_epoch_day FROM cash_accounts c
        LEFT JOIN credit_account_profiles p ON p.account_id=c.id
        WHERE c.savings_account_id=:accountId ORDER BY c.display_order,c.id""")
    fun cash(accountId: Long): Flow<List<BalanceAccountRow>>

    @Query("SELECT COALESCE(MAX(display_order),-1)+1 FROM cash_accounts WHERE savings_account_id=:accountId")
    suspend fun nextDisplayOrder(accountId: Long): Long

    @Query("SELECT id FROM cash_accounts WHERE savings_account_id=:accountId")
    suspend fun accountIds(accountId: Long): List<Long>

    @Query("UPDATE cash_accounts SET display_order=:order WHERE id=:id AND savings_account_id=:accountId")
    suspend fun setDisplayOrder(accountId: Long, id: Long, order: Long): Int

    @Query("SELECT * FROM cash_accounts WHERE savings_account_id=:accountId AND currency_code=:code ORDER BY id LIMIT 1")
    suspend fun cash_one(accountId: Long, code: String): CashEntity?

    @Query("SELECT * FROM cash_accounts WHERE id=:cashAccountId")
    suspend fun cashAccount(cashAccountId: Long): CashEntity?

    @Query("""SELECT c.*,p.account_id AS profile_account_id,p.credit_limit_minor,p.statement_day,
        p.due_rule_type,p.due_rule_value,p.limit_source_account_id,p.statement_day_included,p.limit_ratio_e8,
        p.temp_limit_delta_minor,p.temp_limit_end_epoch_day FROM cash_accounts c
        LEFT JOIN credit_account_profiles p ON p.account_id=c.id WHERE c.id=:cashAccountId""")
    fun observeCashAccount(cashAccountId: Long): Flow<BalanceAccountRow?>

    @Query("""SELECT c.* FROM cash_accounts c LEFT JOIN credit_account_profiles p ON p.account_id=c.id
        WHERE c.savings_account_id=:accountId AND c.currency_code=:code AND p.account_id IS NULL ORDER BY c.name,c.id""")
    suspend fun cashCandidates(accountId: Long, code: String): List<CashEntity>

    @Insert
    suspend fun insert_cash(value: CashEntity): Long

    @Query("""UPDATE cash_accounts SET balance_minor=:balance,revision=:revision,updated_at_ms=:now
        WHERE id=:cashAccountId AND revision=:oldRevision""")
    suspend fun updateCashBalance(cashAccountId: Long, balance: Long, revision: Long, oldRevision: Long, now: Long): Int

    @Query("""UPDATE cash_accounts SET name=:name,note=:note,revision=revision+1,updated_at_ms=:now
        WHERE id=:cashAccountId AND revision=:oldRevision""")
    suspend fun updateCashMetadata(cashAccountId: Long, oldRevision: Long, name: String, note: String, now: Long): Int

    @Query("""UPDATE cash_accounts SET name=:name,note=:note,balance_minor=:balance,
        revision=revision+1,updated_at_ms=:now WHERE id=:cashAccountId AND revision=:oldRevision""")
    suspend fun updateCashAccount(cashAccountId: Long, oldRevision: Long, name: String, note: String,
        balance: Long, now: Long): Int

    @Query("""SELECT e.*,t.investment_id,c.name AS cash_account_name FROM cash_entries e
        JOIN cash_accounts c ON c.id=e.cash_account_id
        LEFT JOIN investment_trades t ON e.source_kind IN ('TRADE','DIVIDEND') AND t.id=e.source_id
        WHERE e.cash_account_id=:cashAccountId AND e.is_deleted=0
        ORDER BY e.occurred_at_ms DESC,e.id DESC LIMIT :limit""")
    fun cashAccountEntries(cashAccountId: Long, limit: Int): Flow<List<CashEntryWithSource>>

    @Query("""SELECT e.*,t.investment_id,c.name AS cash_account_name FROM cash_entries e
        JOIN cash_accounts c ON c.id=e.cash_account_id
        LEFT JOIN investment_trades t ON e.source_kind IN ('TRADE','DIVIDEND') AND t.id=e.source_id
        WHERE e.savings_account_id=:accountId AND e.currency_code=:code AND e.is_deleted=0
        ORDER BY e.occurred_at_ms DESC,e.id DESC LIMIT :limit""")
    fun cash_entries(accountId: Long, code: String, limit: Int): Flow<List<CashEntryWithSource>>

    @Query("""SELECT e.*,t.investment_id,c.name AS cash_account_name,$TRADE_COLUMNS FROM cash_entries e
        JOIN cash_accounts c ON c.id=e.cash_account_id
        LEFT JOIN investment_trades t ON e.source_kind IN ('TRADE','DIVIDEND') AND t.id=e.source_id
        $TRADE_INSTRUMENT
        WHERE e.cash_account_id=:cashAccountId AND e.id=:entryId AND e.is_deleted=0""")
    fun observeCashAccountEntry(cashAccountId: Long, entryId: Long): Flow<CashEntryWithTrade?>

    @Query("""SELECT e.*,t.investment_id,c.name AS cash_account_name FROM cash_entries e
        JOIN cash_accounts c ON c.id=e.cash_account_id
        LEFT JOIN investment_trades t ON e.source_kind IN ('TRADE','DIVIDEND') AND t.id=e.source_id
        WHERE e.savings_account_id=:accountId AND e.id=:entryId AND e.is_deleted=0""")
    fun observe_cash_entry(accountId: Long, entryId: Long): Flow<CashEntryWithSource?>

    @Query("SELECT * FROM cash_entries WHERE id=:id")
    suspend fun cash_entry(id: Long): CashEntryEntity?

    @Query("SELECT * FROM cash_entries WHERE source_kind=:kind AND source_id=:sourceId")
    suspend fun source_entry(kind: String, sourceId: Long): CashEntryEntity?

    @Query("SELECT COUNT(*) FROM cash_entries WHERE cash_account_id=:cashAccountId")
    suspend fun cashEntryCount(cashAccountId: Long): Int

    @Query("""SELECT COUNT(*) FROM cash_entries WHERE cash_account_id=:cashAccountId AND
        (source_kind!='CASH_SET' OR delta_minor!=0 OR is_deleted!=0)""")
    suspend fun meaningfulCashEntryCount(cashAccountId: Long): Int

    @Query("SELECT COUNT(*) FROM cash_movements WHERE cash_account_id=:cashAccountId AND delta_minor!=0")
    suspend fun meaningfulMovementCount(cashAccountId: Long): Int

    @Query("SELECT COUNT(*) FROM term_deposits WHERE open_cash_account_id=:cashAccountId OR close_cash_account_id=:cashAccountId")
    suspend fun depositReferenceCount(cashAccountId: Long): Int

    @Query("SELECT COUNT(*) FROM investment_trades WHERE cash_account_id=:cashAccountId")
    suspend fun tradeReferenceCount(cashAccountId: Long): Int

    @Query("DELETE FROM cash_entries WHERE cash_account_id=:cashAccountId AND source_kind='CASH_SET' AND delta_minor=0")
    suspend fun deleteZeroInitializationEntries(cashAccountId: Long): Int

    @Query("DELETE FROM cash_movements WHERE cash_account_id=:cashAccountId AND delta_minor=0")
    suspend fun deleteZeroInitializationMovements(cashAccountId: Long): Int

    @Query("DELETE FROM cash_accounts WHERE id=:cashAccountId AND revision=:expectedRevision AND balance_minor=0")
    suspend fun deleteEmptyCashAccount(cashAccountId: Long, expectedRevision: Long): Int

    @Query("UPDATE cash_accounts SET include_in_available_cash=:available, show_on_accounts_page=:visible WHERE id=:id")
    suspend fun setPresentation(id: Long, available: Boolean, visible: Boolean)

    @Insert
    suspend fun insert_entry(value: CashEntryEntity): Long

    @Query("""UPDATE cash_entries SET cash_account_id=:cashAccountId,savings_account_id=:accountId,currency_code=:code,
        delta_minor=:delta,occurred_at_ms=:occurred,note=:note,is_deleted=:deleted,revision=revision+1,updated_at_ms=:now
        WHERE id=:id AND revision=:oldRevision""")
    suspend fun editEntry(id: Long, oldRevision: Long, cashAccountId: Long, accountId: Long, code: String,
        delta: Long, occurred: Long, note: String, deleted: Boolean, now: Long): Int

    /**
     * Keeps a deleted record's cash entry as removed and no longer pointing at the record. Its id may be given again
     * (after a restore the sequence starts from the highest id kept), and a new record must be able to take the
     * same source kind and id.
     */
    @Query("""UPDATE cash_entries SET is_deleted=1,source_id=NULL,revision=revision+1,updated_at_ms=:now
        WHERE id=:id AND revision=:oldRevision""")
    suspend fun detachRemovedEntry(id: Long, oldRevision: Long, now: Long): Int

    @Insert
    suspend fun insert_movement(value: MovementEntity): Long
}

data class BalanceAccountRow(
    @androidx.room.Embedded val account: CashEntity,
    val profile_account_id: Long?,
    val credit_limit_minor: Long?,
    val statement_day: Int?,
    val due_rule_type: String?,
    val due_rule_value: Int?,
    val limit_source_account_id: Long?,
    val statement_day_included: Boolean?,
    val limit_ratio_e8: Long? = null,
    val temp_limit_delta_minor: Long? = null,
    val temp_limit_end_epoch_day: Long? = null
)

data class CashTrendRow(val cashId:Long,val balance:Long,val createdAt:Long,val baseline:Long?,val occurredAt:Long?,val delta:Long?)

data class HistoryEntryRow(val cashId: Long, val occurredAt: Long, val delta: Long, val source: String, val billType: String?,
    val toCard: Boolean)

data class HistorySumRow(val cashId: Long, val total: Long)

data class HistoryStartRow(val cashId: Long, val createdAt: Long, val baseline: Long?)
