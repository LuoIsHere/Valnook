package dev.valnook.data.database

import androidx.room.*

/** Bill categories, two levels deep. A preset keeps its [builtin_key]; its name follows the language while [custom_name] is null. */
@Entity(tableName = "bill_categories",
    foreignKeys = [
        ForeignKey(entity = BillCategoryEntity::class, parentColumns = ["id"], childColumns = ["parent_id"], onDelete = ForeignKey.RESTRICT),
        ForeignKey(entity = CashEntity::class, parentColumns = ["id"], childColumns = ["last_cash_account_id"], onDelete = ForeignKey.RESTRICT)
    ],
    indices = [Index(value = ["kind", "parent_id", "sort_order"]), Index("parent_id"),
        Index(value = ["builtin_key"], unique = true), Index("last_cash_account_id")])
data class BillCategoryEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val kind: String,
    val parent_id: Long?,
    val builtin_key: String?,
    val custom_name: String?,
    val icon_key: String,
    val color_key: String,
    val sort_order: Long,
    val hidden: Boolean,
    val last_cash_account_id: Long?,
    val revision: Long,
    val created_at_ms: Long,
    val updated_at_ms: Long,
)

/**
 * One bill: an expense, income, transfer, refund or reimbursement. Its money moves through cash_entries rows with
 * source_kind BILL (its own side) and BILL_TRANSFER_IN (a transfer's receiving side), source_id = [id].
 * Amounts are minor units; [rate] is decimal text.
 */
@Entity(tableName = "bill_entries",
    foreignKeys = [
        ForeignKey(entity = OperationEntity::class, parentColumns = ["operation_id"], childColumns = ["operation_id"], onDelete = ForeignKey.RESTRICT),
        ForeignKey(entity = CurrencyEntity::class, parentColumns = ["code"], childColumns = ["currency_code"], onDelete = ForeignKey.RESTRICT),
        ForeignKey(entity = CurrencyEntity::class, parentColumns = ["code"], childColumns = ["account_currency_code"], onDelete = ForeignKey.RESTRICT),
        ForeignKey(entity = CurrencyEntity::class, parentColumns = ["code"], childColumns = ["to_currency_code"], onDelete = ForeignKey.RESTRICT),
        ForeignKey(entity = CashEntity::class, parentColumns = ["id"], childColumns = ["cash_account_id"], onDelete = ForeignKey.RESTRICT),
        ForeignKey(entity = CashEntity::class, parentColumns = ["id"], childColumns = ["to_cash_account_id"], onDelete = ForeignKey.RESTRICT),
        ForeignKey(entity = BillCategoryEntity::class, parentColumns = ["id"], childColumns = ["category_id"], onDelete = ForeignKey.RESTRICT),
        ForeignKey(entity = BillCategoryEntity::class, parentColumns = ["id"], childColumns = ["sub_category_id"], onDelete = ForeignKey.RESTRICT),
        ForeignKey(entity = BillEntryEntity::class, parentColumns = ["id"], childColumns = ["parent_id"], onDelete = ForeignKey.RESTRICT),
        ForeignKey(entity = RecurringBillEntity::class, parentColumns = ["id"], childColumns = ["recurring_id"], onDelete = ForeignKey.RESTRICT)
    ],
    indices = [Index(value = ["operation_id"], unique = true),
        Index(value = ["is_deleted", "occurred_at_ms", "id"], orders = [Index.Order.ASC, Index.Order.DESC, Index.Order.DESC]),
        Index("currency_code"), Index("account_currency_code"), Index("to_currency_code"),
        Index("cash_account_id"), Index("to_cash_account_id"), Index("category_id"), Index("sub_category_id"),
        Index("parent_id"), Index(value = ["recurring_id", "recurring_index"], unique = true)])
data class BillEntryEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val operation_id: String,
    val type: String,
    val occurred_at_ms: Long,
    val amount_minor: Long,
    val currency_code: String,
    val discount_minor: Long,
    val cash_account_id: Long?,
    val account_currency_code: String,
    val account_amount_minor: Long,
    val rate: String,
    val rate_source: String,
    val transfer_kind: String?,
    val to_cash_account_id: Long?,
    val to_currency_code: String?,
    val to_amount_minor: Long?,
    val fee_minor: Long,
    val counterparty: String,
    val category_id: Long?,
    val sub_category_id: Long?,
    val count_in_stats: Boolean,
    val reimbursable: Boolean,
    val reimburse_state: String,
    val parent_id: Long?,
    val batch_id: String?,
    val note: String,
    val revision: Long,
    val is_deleted: Boolean,
    val created_at_ms: Long,
    val updated_at_ms: Long,
    /**
     * Set when [cash_account_id] was emptied because its sub-account was deleted (schema 26). An expense or income
     * whose account is empty without it was recorded on no account at all.
     */
    @ColumnInfo(defaultValue = "0") val account_deleted: Boolean = false,
    val recurring_id: Long? = null,
    val recurring_index: Int? = null,
)

/**
 * A bill tag. [normalized_name] is the name in NFKC lower case, unique, so names that differ only in case or width
 * are one tag. Shown in [sort_order] everywhere.
 */
@Entity(tableName = "bill_tags", indices = [Index(value = ["normalized_name"], unique = true)])
data class BillTagEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val name: String,
    val normalized_name: String,
    val color_key: String,
    val sort_order: Long,
    val hidden: Boolean,
    val revision: Long,
    val created_at_ms: Long,
    val updated_at_ms: Long,
)

/**
 * A tag on a bill. Only expenses, income and transfers have rows here; refunds and reimbursements read their bill's.
 * A deleted bill has none. Backed up with the bill.
 */
@Entity(tableName = "bill_tag_links", primaryKeys = ["bill_id", "tag_id"],
    foreignKeys = [
        ForeignKey(entity = BillEntryEntity::class, parentColumns = ["id"], childColumns = ["bill_id"], onDelete = ForeignKey.RESTRICT),
        ForeignKey(entity = BillTagEntity::class, parentColumns = ["id"], childColumns = ["tag_id"], onDelete = ForeignKey.RESTRICT)
    ],
    indices = [Index("tag_id")])
data class BillTagLinkEntity(
    val bill_id: Long,
    val tag_id: Long,
)

/**
 * A picture on a bill, in its place [sort_order] (0 first). The file is named by [image_key], the SHA-256 of its bytes,
 * so bills holding the same picture share one file. Backed up with the bill; the file itself is not in the archive.
 */
@Entity(tableName = "bill_attachments",
    foreignKeys = [ForeignKey(entity = BillEntryEntity::class, parentColumns = ["id"], childColumns = ["bill_id"],
        onDelete = ForeignKey.RESTRICT)],
    indices = [Index(value = ["bill_id", "sort_order"], unique = true), Index(value = ["bill_id", "image_key"], unique = true),
        Index("image_key")])
data class BillAttachmentEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val bill_id: Long,
    val image_key: String,
    val byte_size: Long,
    val width: Long,
    val height: Long,
    val sort_order: Long,
    val created_at_ms: Long,
)

/**
 * What this device knows about one picture file; never backed up or restored. [local_saved_at_ms] is when the file
 * was saved here or fetched back (null while it is not on the device); the cloud columns are what OneDrive last showed
 * for it, in the picture folder [cloud_pool] names (null: the plain folder; else the id of the image key whose
 * encrypted folder holds it; see dev.valnook.data.cloud.ImagePool); [cloud_delete_requested_at_ms] asks the next
 * backup to delete it there.
 */
@Entity(tableName = "bill_image_files")
data class BillImageFileEntity(
    @PrimaryKey val image_key: String,
    val local_saved_at_ms: Long?,
    val cloud_size: Long?,
    val cloud_quick_xor: String?,
    val cloud_seen_at_ms: Long?,
    val cloud_delete_requested_at_ms: Long?,
    val cloud_pool: String? = null,
)
