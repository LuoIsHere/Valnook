package dev.valnook.data.database

import androidx.room.*

@Entity(tableName = "savings_accounts")
data class AccountEntity(@PrimaryKey(autoGenerate = true) val id: Long = 0, val name: String,
    val note: String, val created_at_ms: Long, val updated_at_ms: Long,
    @ColumnInfo(defaultValue = "1") val revision: Long = 1,
    @ColumnInfo(defaultValue = "0") val display_order: Long = 0,
    @ColumnInfo(defaultValue = "'SYMBOL'") val icon_type: String = "SYMBOL",
    @ColumnInfo(defaultValue = "'account_balance'") val icon_value: String = "account_balance",
    @ColumnInfo(defaultValue = "1") val show_deposit_summary: Boolean = true,
    @ColumnInfo(defaultValue = "1") val show_investment_summary: Boolean = true,
    /** Position inside the group is display_order; see normalizeAccountOrder. */
    @ColumnInfo(defaultValue = "1") val group_id: Long = AccountGroupEntity.DEFAULT_ID)

@Entity(tableName = "account_icon_images")
data class AccountIconImageEntity(@PrimaryKey val id: String, val data: ByteArray)

@Entity(tableName = "currencies")
data class CurrencyEntity(@PrimaryKey val code: String, val fraction_digits: Int)

@Entity(tableName = "operations")
data class OperationEntity(@PrimaryKey val operation_id: String, val kind: String,
    val request_fingerprint: String, val result_kind: String?, val result_id: Long?, val created_at_ms: Long)

@Entity(tableName = "cash_accounts",
    foreignKeys = [
        ForeignKey(entity = AccountEntity::class, parentColumns = ["id"], childColumns = ["savings_account_id"], onDelete = ForeignKey.RESTRICT),
        ForeignKey(entity = CurrencyEntity::class, parentColumns = ["code"], childColumns = ["currency_code"], onDelete = ForeignKey.RESTRICT)
    ], indices = [Index(value = ["savings_account_id", "currency_code", "id"]), Index("currency_code")])
data class CashEntity(val savings_account_id: Long, val currency_code: String, val balance_minor: Long,
    val revision: Long, val updated_at_ms: Long, @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val name: String = currency_code, val note: String = "", val currency_locked: Boolean = true,
    val created_at_ms: Long = updated_at_ms,
    @ColumnInfo(defaultValue = "0") val display_order: Long = 0,
    @ColumnInfo(defaultValue = "1") val include_in_available_cash: Boolean = true,
    @ColumnInfo(defaultValue = "1") val show_on_accounts_page: Boolean = true,
    /** Pinned at the top of the bill account picker, in [favorite_order]. */
    @ColumnInfo(defaultValue = "0") val is_favorite: Boolean = false,
    @ColumnInfo(defaultValue = "0") val favorite_order: Long = 0)

@Entity(tableName = "credit_account_profiles",
    foreignKeys = [
        ForeignKey(entity = CashEntity::class, parentColumns = ["id"], childColumns = ["account_id"], onDelete = ForeignKey.RESTRICT),
        ForeignKey(entity = CashEntity::class, parentColumns = ["id"], childColumns = ["limit_source_account_id"], onDelete = ForeignKey.RESTRICT)
    ], indices = [Index("limit_source_account_id")])
data class CreditAccountProfileEntity(
    @PrimaryKey val account_id: Long,
    val credit_limit_minor: Long?,
    val statement_day: Int,
    val due_rule_type: String,
    val due_rule_value: Int,
    val limit_source_account_id: Long?,
    /** Whether the statement day's own spending goes on that day's statement; see CreditAccountProfile. */
    @ColumnInfo(defaultValue = "1") val statement_day_included: Boolean = true,
    /** See CreditAccountProfile.limitRatioE8; set only with [limit_source_account_id]. */
    val limit_ratio_e8: Long? = null,
    /** Temporary limit increase added on top of [credit_limit_minor]; paired with [temp_limit_end_epoch_day]. */
    val temp_limit_delta_minor: Long? = null,
    /** Inclusive end date (ledger epoch day) of the temporary limit increase. */
    val temp_limit_end_epoch_day: Long? = null
)

@Entity(tableName = "term_deposits", foreignKeys = [ForeignKey(entity = AccountEntity::class, parentColumns = ["id"], childColumns = ["savings_account_id"], onDelete = ForeignKey.RESTRICT), ForeignKey(entity = CurrencyEntity::class, parentColumns = ["code"], childColumns = ["currency_code"], onDelete = ForeignKey.RESTRICT),
    ForeignKey(entity = OperationEntity::class, parentColumns = ["operation_id"], childColumns = ["open_operation_id"], onDelete = ForeignKey.RESTRICT), ForeignKey(entity = OperationEntity::class, parentColumns = ["operation_id"], childColumns = ["close_operation_id"], onDelete = ForeignKey.RESTRICT),
    ForeignKey(entity = CashEntity::class, parentColumns = ["id"], childColumns = ["open_cash_account_id"], onDelete = ForeignKey.RESTRICT),
    ForeignKey(entity = CashEntity::class, parentColumns = ["id"], childColumns = ["close_cash_account_id"], onDelete = ForeignKey.RESTRICT)],
    indices = [Index(value = ["savings_account_id", "status", "end_epoch_day", "id"]),
        Index(value = ["savings_account_id", "status", "start_epoch_day", "id"], orders = [Index.Order.ASC,Index.Order.ASC,Index.Order.DESC,Index.Order.DESC]),
        Index("currency_code"), Index(value = ["open_operation_id"], unique = true),
        Index(value = ["close_operation_id"], unique = true), Index("open_cash_account_id"), Index("close_cash_account_id")])
data class DepositEntity(@PrimaryKey(autoGenerate = true) val id: Long = 0,
    val savings_account_id: Long, val currency_code: String, val principal_minor: Long,
    val annual_rate_percent_e8: Long, val start_epoch_day: Long, val end_epoch_day: Long,
    val interest_rule: String = "ACT_365F_SIMPLE", val calculation_version: Int = 1,
    val rounding_mode: String = "HALF_UP", val expected_interest_minor: Long,
    val status: String = "OPEN", val open_cash_linked: Boolean, val close_cash_linked: Boolean? = null,
    val open_cash_account_id: Long? = null, val close_cash_account_id: Long? = null,
    val open_operation_id: String, val close_operation_id: String? = null, val closed_at_ms: Long? = null,
    val created_at_ms: Long, val updated_at_ms: Long,
    @ColumnInfo(defaultValue = "1") val revision: Long = 1)

@Entity(tableName = "asset_types", indices = [Index(value = ["normalized_name"], unique = true)])
data class TypeEntity(@PrimaryKey(autoGenerate = true) val id: Long = 0, val name: String,
    val normalized_name: String, val created_at_ms: Long, val updated_at_ms: Long)

@Entity(tableName = "investments", foreignKeys = [ForeignKey(entity = AccountEntity::class, parentColumns = ["id"], childColumns = ["savings_account_id"], onDelete = ForeignKey.RESTRICT),
    ForeignKey(entity = InstrumentEntity::class, parentColumns = ["id"], childColumns = ["instrument_id"], onDelete = ForeignKey.RESTRICT)],
    indices = [Index(value = ["savings_account_id", "instrument_id"], unique = true),
        Index(value = ["instrument_id", "savings_account_id"]),
        Index(value = ["savings_account_id", "position_state", "last_activity_at_ms", "id"], orders = [Index.Order.ASC,Index.Order.ASC,Index.Order.DESC,Index.Order.DESC]),
    ])
data class InvestmentEntity(@PrimaryKey(autoGenerate = true) val id: Long = 0,
    val savings_account_id: Long, val instrument_id: Long,
    @ColumnInfo(name = "opening_quantity_e8") val legacy_opening_quantity_e8: Long = 0,
    val holding_quantity_e8: Long, val revision: Long,
    val created_at_ms: Long, val updated_at_ms: Long,
    @ColumnInfo(name = "opening_cost_price_e8") val legacy_opening_cost_price_e8: Long? = null,
    @ColumnInfo(name = "opening_at_ms") val legacy_opening_at_ms: Long = 0,
    val remaining_cost: String?, val realized_profit: String?,
    val chronology_valid: Boolean, val algorithm_version: Int,
    @ColumnInfo(defaultValue = "'PENDING'") val position_state: String = "PENDING",
    @ColumnInfo(defaultValue = "0") val last_activity_at_ms: Long = 0)
data class InvestmentWithType(@Embedded val asset: InvestmentEntity, val type_name: String,
    val asset_type_id: Long, val name: String, val symbol: String, val currency_code: String,
    val current_price_e5: Long, val price_updated_at_ms: Long)

@Entity(tableName = "investment_trades", foreignKeys = [
    ForeignKey(entity = InvestmentEntity::class, parentColumns = ["id"], childColumns = ["investment_id"], onDelete = ForeignKey.RESTRICT),
    ForeignKey(entity = OperationEntity::class, parentColumns = ["operation_id"], childColumns = ["operation_id"], onDelete = ForeignKey.RESTRICT), ForeignKey(entity = CurrencyEntity::class, parentColumns = ["code"], childColumns = ["currency_code"], onDelete = ForeignKey.RESTRICT),
    ForeignKey(entity = CashEntity::class, parentColumns = ["id"], childColumns = ["cash_account_id"], onDelete = ForeignKey.RESTRICT)],
    indices = [Index(value = ["investment_id", "is_deleted", "occurred_at_ms", "id"], orders = [Index.Order.ASC, Index.Order.ASC, Index.Order.DESC, Index.Order.DESC]),
        Index(value = ["operation_id"], unique = true), Index("currency_code"), Index("cash_account_id")])
data class TradeEntity(@PrimaryKey(autoGenerate = true) val id: Long = 0, val investment_id: Long,
    val operation_id: String, val direction: String, val quantity_e8: Long, val execution_price_e8: Long,
    val amount_minor: Long, val currency_code: String, val cash_linked: Boolean, val cash_account_id: Long? = null,
    val occurred_at_ms: Long, val created_at_ms: Long,
    @ColumnInfo(defaultValue = "1") val revision: Long = 1,
    @ColumnInfo(defaultValue = "0") val is_deleted: Boolean = false,
    @ColumnInfo(defaultValue = "0") val updated_at_ms: Long = 0,
    @ColumnInfo(defaultValue = "0") val fee_minor: Long = 0)

@Entity(tableName = "cash_entries", foreignKeys = [
    ForeignKey(entity = CashEntity::class, parentColumns = ["id"], childColumns = ["cash_account_id"], onDelete = ForeignKey.RESTRICT),
    ForeignKey(entity = OperationEntity::class, parentColumns = ["operation_id"],
        childColumns = ["original_operation_id"], onDelete = ForeignKey.RESTRICT)],
    indices = [Index(value = ["original_operation_id", "cash_account_id"], unique = true),
        Index(value = ["source_kind", "source_id"], unique = true),
        Index(value = ["cash_account_id", "is_deleted", "occurred_at_ms", "id"],
            orders = [Index.Order.ASC,Index.Order.ASC,Index.Order.DESC,Index.Order.DESC]),
        Index(value = ["savings_account_id", "currency_code"])])
data class CashEntryEntity(@PrimaryKey(autoGenerate = true) val id: Long = 0,
    val original_operation_id: String, val savings_account_id: Long, val currency_code: String,
    val cash_account_id: Long, val source_kind: String, val source_id: Long?, val delta_minor: Long,
    val occurred_at_ms: Long, val note: String, val revision: Long,
    val is_deleted: Boolean, val created_at_ms: Long, val updated_at_ms: Long)

/** [CashDao.creditCycleTotals]: positive minor units in the sub-account's currency. */
data class CreditCycleTotalsRow(val spent: Long, val refunded: Long, val repaid: Long)

data class CashEntryWithSource(@Embedded val entry: CashEntryEntity, val investment_id: Long?,
    val cash_account_name: String)

/**
 * The trade or dividend behind a TRADE or DIVIDEND entry and its instrument, read as trade_* columns (see
 * [CashDao.cashAccountMonthPage]); Room leaves it null when they are all null, as for every other source.
 */
data class CashEntryTradeColumns(val direction: String, val quantity_e8: Long, val price_e8: Long, val amount_minor: Long,
    val fee_minor: Long, val currency_code: String, val instrument_name: String, val instrument_symbol: String)

/** One entry with its trade, for the entry's own page. */
data class CashEntryWithTrade(@Embedded val entry: CashEntryEntity, val investment_id: Long?,
    val cash_account_name: String, @Embedded(prefix = "trade_") val trade: CashEntryTradeColumns?)

/** A month page row with the sub-account's balance right after it (see [CashDao.cashAccountMonthPage]). */
data class CashEntryWithBalance(@Embedded val entry: CashEntryEntity, val investment_id: Long?,
    val cash_account_name: String, val balance_after_minor: Long,
    // The bill behind a BILL or BILL_TRANSFER_IN entry; all null for other sources.
    val bill_type: String? = null, val bill_note: String? = null, val bill_transfer_kind: String? = null,
    val bill_counterparty: String? = null, val bill_category_key: String? = null, val bill_category_name: String? = null,
    val bill_sub_key: String? = null, val bill_sub_name: String? = null, val bill_from_account: String? = null,
    val bill_from_cash: String? = null, val bill_to_account: String? = null, val bill_to_cash: String? = null,
    val bill_parent_note: String? = null,
    @Embedded(prefix = "trade_") val trade: CashEntryTradeColumns? = null)

@Entity(tableName = "cash_movements", foreignKeys = [ForeignKey(entity = OperationEntity::class, parentColumns = ["operation_id"], childColumns = ["operation_id"], onDelete = ForeignKey.RESTRICT),
    ForeignKey(entity = CashEntity::class, parentColumns = ["id"], childColumns = ["cash_account_id"], onDelete = ForeignKey.RESTRICT)],
    indices = [Index(value = ["operation_id", "cash_account_id"], unique = true), Index(value = ["cash_account_id", "id"]),
        Index(value = ["savings_account_id", "currency_code"])])
data class MovementEntity(@PrimaryKey(autoGenerate = true) val id: Long = 0, val operation_id: String,
    val savings_account_id: Long, val currency_code: String, val cash_account_id: Long,
    val reason: String, val delta_minor: Long,
    val balance_before_minor: Long, val balance_after_minor: Long, val created_at_ms: Long)
