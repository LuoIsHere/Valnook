package dev.valnook.data.database

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey

// 3: trade executions back-fill valuation prices before the first manual price.
// 3：首个手动价格之前，以成交价作为估值价格。
// 4: each past day uses that day's stored exchange rate, else today's rate; a currency with neither is left out
//    and the day marked incomplete.
// 4：过去的每一天用当天记录的汇率，没有记录用今天的汇率；都没有的币种不计入，并把这一天标为不完整。
// 5: dividends are not valuation prices; within a day a manual price beats that day's executions.
// 5：派息不算估值价格；同一天内，手动价格优先于当天的成交价。
const val STATISTICS_RULE_VERSION = 5

/** Oldest rule whose saved state can be restored; its derived cache is rebuilt on read. */
const val MIN_RESTORABLE_STATISTICS_RULE_VERSION = 2

@Entity(
    tableName = "instrument_price_history",
    foreignKeys = [ForeignKey(
        entity = InstrumentEntity::class,
        parentColumns = ["id"],
        childColumns = ["instrument_id"],
        onDelete = ForeignKey.RESTRICT
    ), ForeignKey(entity = CurrencyEntity::class, parentColumns = ["code"],
        childColumns = ["currency_code"], onDelete = ForeignKey.RESTRICT)],
    indices = [Index(value = ["instrument_id", "is_deleted", "effective_at_ms", "id"]),
        // One close a trading day; typed prices have no close_day, and SQLite keeps any number of nulls apart.
        Index(value = ["instrument_id", "close_day"], unique = true),
        Index("currency_code")]
)
data class InstrumentPriceEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val instrument_id: Long,
    val price_e5: Long,
    val currency_code: String,
    val effective_at_ms: Long,
    val created_at_ms: Long,
    val updated_at_ms: Long = created_at_ms,
    val revision: Long = 1,
    val is_deleted: Boolean = false,
    /** A PriceSource name. Rows from before sources were recorded read as MANUAL. */
    @ColumnInfo(defaultValue = "'MANUAL'") val source: String = "MANUAL",
    /**
     * The trading day of a service's close, counted from 1970-01-01; null for any other price. This is the day that
     * counts: [effective_at_ms] is only its start in the device's time zone, set again whenever that zone changes.
     */
    val close_day: Long? = null,
)

@Entity(tableName = "statistics_state")
data class StatisticsStateEntity(
    @androidx.room.PrimaryKey val id: Int = 1,
    val source_revision: Long,
    val rule_version: Int = STATISTICS_RULE_VERSION,
    val baseline_at_ms: Long,
    val earliest_invalidated_epoch_day: Long?
)

@Entity(tableName = "statistics_baseline_items", primaryKeys = ["item_kind", "reference_id"])
data class StatisticsBaselineItemEntity(
    val item_kind: String,
    val reference_id: Long,
    val account_id: Long?,
    val instrument_id: Long?,
    val currency_code: String,
    val amount_long: Long,
    val secondary_long: Long?
)

@Entity(
    tableName = "statistics_cache",
    primaryKeys = ["metric", "epoch_day"],
    indices = [Index(value = ["source_revision", "epoch_day"])]
)
data class StatisticsCacheEntity(
    val metric: String,
    val epoch_day: Long,
    val value_decimal: String?,
    val reliable: Boolean,
    val source_revision: Long,
    val rule_version: Int,
    val computed_at_ms: Long,
    /** False when some currency had no rate that day and was left out of [value_decimal]. */
    @ColumnInfo(defaultValue = "1") val complete: Boolean = true
)

data class StatisticsPositionRow(
    val id: Long,
    val savings_account_id: Long,
    val instrument_id: Long,
    val currency_code: String
)

@Entity(tableName = "demo_labels", primaryKeys = ["entity_kind", "entity_id", "field_name"])
data class DemoLabelEntity(
    val entity_kind: String,
    val entity_id: Long,
    val field_name: String,
    val zh_hans: String,
    val english: String
)
