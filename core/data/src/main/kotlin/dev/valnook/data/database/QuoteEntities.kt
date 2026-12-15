package dev.valnook.data.database

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey

/**
 * An instrument's codes at the price services. Backed up with the instrument; at least one code is set, and
 * [auto_update] needs [finnhub_symbol]. An instrument without a row has no link.
 */
@Entity(tableName = "instrument_quote_links",
    foreignKeys = [ForeignKey(entity = InstrumentEntity::class, parentColumns = ["id"], childColumns = ["instrument_id"],
        onDelete = ForeignKey.RESTRICT)])
data class InstrumentQuoteLinkEntity(
    @PrimaryKey val instrument_id: Long,
    val eodhd_symbol: String?,
    val finnhub_symbol: String?,
    val auto_update: Boolean,
    val revision: Long = 1,
    val updated_at_ms: Long,
    /** The currency EODHD prices its code in; null when not known, as in links from before it was kept. */
    val eodhd_currency: String? = null,
)

/**
 * This device's price data switch and daily-update record, one row with id 1 once anything is written. Never backed
 * up: whether the keys were checked and which trading day was checked last belong to this device.
 */
@Entity(tableName = "quote_local_state")
data class QuoteLocalStateEntity(
    @PrimaryKey val id: Int = 1,
    @ColumnInfo(defaultValue = "0") val auto_enabled: Boolean = false,
    @ColumnInfo(defaultValue = "0") val notice_dismissed: Boolean = false,
    @ColumnInfo(defaultValue = "0") val eodhd_key_verified: Boolean = false,
    @ColumnInfo(defaultValue = "0") val finnhub_key_verified: Boolean = false,
    /** The latest trading day whose closes were asked for, counted from 1970-01-01. */
    val last_checked_day: Long? = null,
    val last_run_at_ms: Long? = null,
    /** Why the last daily update stopped, by name; null after one that finished. */
    val last_error: String? = null,
    /**
     * The time zone whose day starts the stored closes are dated at, and whose days the statistics were worked out for;
     * null when not known, so both are done again.
     */
    val closes_zone: String? = null,
)

/**
 * Each linked instrument's daily-update record on this device. Never backed up, and without a foreign key: rows of
 * an instrument that is gone are removed with it, and a restore starts the table empty.
 */
@Entity(tableName = "instrument_quote_state")
data class InstrumentQuoteStateEntity(
    @PrimaryKey val instrument_id: Long,
    /** The latest trading day a close was stored for. */
    val last_close_day: Long? = null,
    val last_checked_at_ms: Long? = null,
    /** Why the last request for this instrument failed, by name; null after a success. */
    val last_error: String? = null,
)

/**
 * Weekdays from [from_day] to [to_day] with no close, found when a later close arrived. Some are market holidays,
 * so they are only possibly missing. [status] is PENDING until filled from EODHD (FILLED) or dismissed (IGNORED).
 * Never backed up, and without a foreign key, like [InstrumentQuoteStateEntity].
 */
@Entity(tableName = "quote_gaps", indices = [Index(value = ["status", "instrument_id"]), Index("instrument_id")])
data class QuoteGapEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val instrument_id: Long,
    val from_day: Long,
    val to_day: Long,
    val status: String,
    val created_at_ms: Long,
)
