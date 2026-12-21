package dev.valnook.data.database

import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey

/**
 * A recurring bill template and its scheduling cursor.
 * All date columns end in `epoch_day` so demo date shifting moves them automatically.
 * Foreign keys are RESTRICT; deletion handlers unlink or pause rows explicitly.
 */
@Entity(
    tableName = "recurring_bills",
    foreignKeys = [
        ForeignKey(
            entity = CurrencyEntity::class,
            parentColumns = ["code"],
            childColumns = ["currency_code"],
            onDelete = ForeignKey.RESTRICT,
        ),
        ForeignKey(
            entity = CashEntity::class,
            parentColumns = ["id"],
            childColumns = ["cash_account_id"],
            onDelete = ForeignKey.RESTRICT,
        ),
        ForeignKey(
            entity = CashEntity::class,
            parentColumns = ["id"],
            childColumns = ["to_cash_account_id"],
            onDelete = ForeignKey.RESTRICT,
        ),
        ForeignKey(
            entity = BillCategoryEntity::class,
            parentColumns = ["id"],
            childColumns = ["category_id"],
            onDelete = ForeignKey.RESTRICT,
        ),
        ForeignKey(
            entity = BillCategoryEntity::class,
            parentColumns = ["id"],
            childColumns = ["sub_category_id"],
            onDelete = ForeignKey.RESTRICT,
        ),
    ],
    indices = [
        Index(value = ["uid"], unique = true),
        Index("currency_code"),
        Index("cash_account_id"),
        Index("to_cash_account_id"),
        Index("category_id"),
        Index("sub_category_id"),
        Index(value = ["state", "next_due_epoch_day"]),
    ],
)
data class RecurringBillEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val uid: String,
    val name: String,
    val type: String,
    val amount_minor: Long,
    val currency_code: String,
    val cash_account_id: Long?,
    val to_cash_account_id: Long?,
    val transfer_kind: String?,
    val counterparty: String,
    val category_id: Long?,
    val sub_category_id: Long?,
    val note: String,
    val count_in_stats: Boolean,
    val reimbursable: Boolean,
    val repeat_unit: String,
    val repeat_every: Int,
    val anchor_epoch_day: Long,
    val month_end: Boolean,
    val time_minutes: Int,
    val end_epoch_day: Long?,
    val end_count: Int?,
    val next_index: Int,
    val next_due_epoch_day: Long?,
    val state: String,
    val pause_reason: String?,
    val last_error: String?,
    val revision: Long,
    val created_at_ms: Long,
    val updated_at_ms: Long,
)

@Entity(
    tableName = "recurring_bill_tags",
    primaryKeys = ["recurring_id", "tag_id"],
    foreignKeys = [
        ForeignKey(
            entity = RecurringBillEntity::class,
            parentColumns = ["id"],
            childColumns = ["recurring_id"],
            onDelete = ForeignKey.RESTRICT,
        ),
        ForeignKey(
            entity = BillTagEntity::class,
            parentColumns = ["id"],
            childColumns = ["tag_id"],
            onDelete = ForeignKey.RESTRICT,
        ),
    ],
    indices = [Index("tag_id")],
)
data class RecurringBillTagLinkEntity(
    val recurring_id: Long,
    val tag_id: Long,
)
