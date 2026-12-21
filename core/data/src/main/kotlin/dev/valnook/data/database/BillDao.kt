package dev.valnook.data.database

import androidx.room.*
import kotlinx.coroutines.flow.Flow

/** A sub-account with what the bill account picker shows; credit fields are null for savings sub-accounts. */
/** [bill_id]: the latest bill with the note, whose category (and tags) it gives. */
data class BillHabitRow(val note: String, val category_id: Long, val at: Long, val bill_id: Long = 0)

data class BillAccountRow(
    val id: Long,
    val savings_account_id: Long,
    val account_name: String,
    val name: String,
    val currency_code: String,
    val balance_minor: Long,
    val is_favorite: Boolean,
    val favorite_order: Long,
    val show_on_accounts_page: Boolean,
    val account_order: Long,
    val display_order: Long,
    val icon_type: String,
    val icon_value: String,
    val is_credit: Boolean,
    val credit_limit_minor: Long?,
    val limit_source_account_id: Long?,
    val statement_day: Int? = null,
    val due_rule_type: String? = null,
    val due_rule_value: Int? = null,
    val statement_day_included: Boolean? = null,
    val limit_ratio_e8: Long? = null,
    val temp_limit_delta_minor: Long? = null,
    val temp_limit_end_epoch_day: Long? = null,
    val group_id: Long = 1L,
    val group_name: String = "",
)

/** A sub-account's latest bill, paying or receiving. */
data class AccountUseRow(val id: Long, val last_ms: Long)

/** When a tag was last put on a bill. */
data class TagUseRow(val id: Long, val last_ms: Long)

/** One tag's name on one bill. */
data class BillTagNameRow(val bill_id: Long, val name: String)

/** Pictures bills hold that are only on this device, and those only in OneDrive. */
data class BillImageCounts(val not_uploaded: Int, val only_in_cloud: Int, val on_device: Int, val missing: Int)

/** Room bills' pictures take here, and where the rest are. */
data class BillImageUsageRow(val on_device: Int, val on_device_bytes: Long, val only_in_cloud: Int, val not_uploaded: Int)

/**
 * The start of every query that reads [BillRow]s: a bill ("b") with what came back for it, its own bill ("p") for
 * the note, its picture count and its tags (its bill's for a refund or reimbursement). A query adds WHERE and ORDER BY.
 */
internal const val BILL_ROWS = """SELECT b.*,
        (SELECT COALESCE(SUM(c.amount_minor),0) FROM bill_entries c WHERE c.parent_id=b.id AND c.is_deleted=0 AND c.type='REFUND') AS refunded_minor,
        (SELECT COALESCE(SUM(c.amount_minor),0) FROM bill_entries c WHERE c.parent_id=b.id AND c.is_deleted=0 AND c.type='REIMBURSEMENT') AS reimbursed_minor,
        p.note AS parent_note,
        (SELECT COUNT(*) FROM bill_attachments a WHERE a.bill_id=b.id) AS image_count,
        (SELECT GROUP_CONCAT(l.tag_id) FROM bill_tag_links l WHERE l.bill_id=COALESCE(b.parent_id,b.id)) AS tag_ids,
        r.name AS recurring_name
        FROM bill_entries b LEFT JOIN bill_entries p ON p.id=b.parent_id
        LEFT JOIN recurring_bills r ON r.id=b.recurring_id"""

/** A bill with what came back for it so far (in its own currency) and, for a refund or reimbursement, its bill's note. */
data class BillRow(
    @Embedded val bill: BillEntryEntity,
    val refunded_minor: Long,
    val reimbursed_minor: Long,
    val parent_note: String?,
    val image_count: Long,
    /** Its tag ids joined by commas in no particular order, or null without any. */
    val tag_ids: String?,
    val recurring_name: String? = null,
)

/** How many bills still in place have the tag [tag_id]. */
data class BillTagUsageRow(val tag_id: Long, val bills: Int)

@Dao
interface BillDao {
    @Query("SELECT * FROM bill_categories ORDER BY kind,parent_id IS NOT NULL,sort_order,id")
    fun observeCategories(): Flow<List<BillCategoryEntity>>

    @Query("SELECT * FROM bill_categories ORDER BY kind,parent_id IS NOT NULL,sort_order,id")
    suspend fun categories(): List<BillCategoryEntity>

    @Query("SELECT * FROM bill_categories WHERE id=:id")
    suspend fun category(id: Long): BillCategoryEntity?

    @Query("SELECT * FROM bill_categories WHERE kind=:kind AND parent_id IS :parentId ORDER BY sort_order,id")
    suspend fun siblings(kind: String, parentId: Long?): List<BillCategoryEntity>

    @Query("SELECT COALESCE(MAX(sort_order),-1)+1 FROM bill_categories WHERE kind=:kind AND parent_id IS :parentId")
    suspend fun nextSortOrder(kind: String, parentId: Long?): Long

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insertCategory(value: BillCategoryEntity): Long

    @Update
    suspend fun updateCategory(value: BillCategoryEntity): Int

    @Query("UPDATE bill_categories SET sort_order=:order,revision=revision+1,updated_at_ms=:now WHERE id=:id")
    suspend fun setCategoryOrder(id: Long, order: Long, now: Long): Int

    /** The account a category was last used with; null when that bill was on no account. */
    @Query("UPDATE bill_categories SET last_cash_account_id=:cashAccountId WHERE id=:id")
    suspend fun rememberAccount(id: Long, cashAccountId: Long?): Int

    @Query("DELETE FROM bill_categories WHERE id=:id")
    suspend fun deleteCategory(id: Long): Int

    /** Bills that name [id], deleted ones included (they still refer to it). */
    @Query("SELECT COUNT(*) FROM bill_entries WHERE category_id=:id OR sub_category_id=:id")
    suspend fun categoryReferences(id: Long): Int

    /** Bills on [id] or its subcategories; refunds and reimbursements go with their bill and are not counted. */
    @Query("""SELECT COUNT(*) FROM bill_entries WHERE is_deleted=0 AND parent_id IS NULL
        AND (category_id=:id OR sub_category_id=:id)""")
    suspend fun categoryUsage(id: Long): Int

    /** The bills (not their refunds or reimbursements) that name [id]. */
    @Query("""SELECT * FROM bill_entries WHERE is_deleted=0 AND parent_id IS NULL AND (category_id=:id OR sub_category_id=:id)
        ORDER BY id""")
    suspend fun billsOnCategory(id: Long): List<BillEntryEntity>

    @Query("SELECT id FROM bill_categories WHERE builtin_key=:key")
    suspend fun presetId(key: String): Long?

    // Tags

    @Query("SELECT * FROM bill_tags ORDER BY sort_order,id")
    fun observeTags(): Flow<List<BillTagEntity>>

    @Query("SELECT * FROM bill_tags ORDER BY sort_order,id")
    suspend fun tags(): List<BillTagEntity>

    @Query("SELECT * FROM bill_tags WHERE id=:id")
    suspend fun tag(id: Long): BillTagEntity?

    @Query("SELECT * FROM bill_tags WHERE normalized_name=:normalized")
    suspend fun tagNamed(normalized: String): BillTagEntity?

    @Query("SELECT COUNT(*) FROM bill_tags")
    suspend fun tagCount(): Int

    @Query("SELECT COALESCE(MAX(sort_order),-1)+1 FROM bill_tags")
    suspend fun nextTagOrder(): Long

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insertTag(value: BillTagEntity): Long

    @Update
    suspend fun updateTag(value: BillTagEntity): Int

    @Query("UPDATE bill_tags SET sort_order=:order,revision=revision+1,updated_at_ms=:now WHERE id=:id")
    suspend fun setTagOrder(id: Long, order: Long, now: Long): Int

    @Query("DELETE FROM bill_tags WHERE id=:id")
    suspend fun deleteTag(id: Long): Int

    @Query("SELECT tag_id FROM bill_tag_links WHERE bill_id=:billId")
    suspend fun tagIdsOf(billId: Long): List<Long>

    @Query("DELETE FROM bill_tag_links WHERE bill_id=:billId")
    suspend fun deleteTagLinks(billId: Long): Int

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insertTagLinks(values: List<BillTagLinkEntity>)

    /** Gives every bill with tag [from] the tag [into] as well; one that has both already is left as it is. */
    @Query("INSERT OR IGNORE INTO bill_tag_links(bill_id,tag_id) SELECT bill_id,:into FROM bill_tag_links WHERE tag_id=:from")
    suspend fun copyTagLinks(from: Long, into: Long)

    @Query("DELETE FROM bill_tag_links WHERE tag_id=:tagId")
    suspend fun deleteLinksOfTag(tagId: Long): Int

    @Query("""SELECT l.tag_id AS tag_id, COUNT(*) AS bills FROM bill_tag_links l JOIN bill_entries b ON b.id=l.bill_id
        WHERE b.is_deleted=0 GROUP BY l.tag_id""")
    fun observeTagUsage(): Flow<List<BillTagUsageRow>>

    /** A bill's refunds and reimbursements still in place. */
    @Query("SELECT * FROM bill_entries WHERE parent_id=:parentId AND is_deleted=0 ORDER BY occurred_at_ms,id")
    suspend fun children(parentId: Long): List<BillEntryEntity>

    @Query("SELECT * FROM bill_entries WHERE id=:id")
    suspend fun bill(id: Long): BillEntryEntity?

    @Query(BILL_ROWS + """ WHERE b.id=:id AND b.is_deleted=0""")
    fun observeBill(id: Long): Flow<BillRow?>

    /** An expense's refunds and reimbursements still in place, oldest first. */
    @Query(BILL_ROWS + """ WHERE b.parent_id=:parentId AND b.is_deleted=0 ORDER BY b.occurred_at_ms,b.id""")
    fun observeChildren(parentId: Long): Flow<List<BillRow>>

    /** Every expense marked to be paid back, newest first. */
    @Query(BILL_ROWS + """ WHERE b.is_deleted=0 AND b.type='EXPENSE' AND b.reimbursable<>0
        ORDER BY b.occurred_at_ms DESC,b.id DESC""")
    fun observeReimbursable(): Flow<List<BillRow>>

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insertBill(value: BillEntryEntity): Long

    @Update
    suspend fun updateBill(value: BillEntryEntity): Int

    @Query(BILL_ROWS + """ WHERE b.is_deleted=0 AND b.occurred_at_ms>=:startMs AND b.occurred_at_ms<:endMs
        ORDER BY b.occurred_at_ms DESC,b.id DESC""")
    fun observeRange(startMs: Long, endMs: Long): Flow<List<BillRow>>

    /**
     * Bills with tag [tagId], a refund or reimbursement by its bill's, dated from [startMs] up to before [endMs] (either
     * open when null), newest first. Starts from the tag's links, so a tag on few bills reads few rows.
     */
    @Query(BILL_ROWS + """ WHERE b.is_deleted=0
        AND (b.id IN (SELECT bill_id FROM bill_tag_links WHERE tag_id=:tagId)
            OR b.parent_id IN (SELECT bill_id FROM bill_tag_links WHERE tag_id=:tagId))
        AND (:startMs IS NULL OR b.occurred_at_ms>=:startMs) AND (:endMs IS NULL OR b.occurred_at_ms<:endMs)
        ORDER BY b.occurred_at_ms DESC,b.id DESC""")
    fun observeTagged(tagId: Long, startMs: Long?, endMs: Long?): Flow<List<BillRow>>

    /** Bills whose note holds [escaped], or one of whose tags' names does; a refund or reimbursement goes by its bill's. */
    @Query(BILL_ROWS + """ WHERE b.is_deleted=0 AND (b.note LIKE '%' || :escaped || '%' ESCAPE '\'
            OR EXISTS (SELECT 1 FROM bill_tag_links l JOIN bill_tags t ON t.id=l.tag_id
                WHERE l.bill_id=COALESCE(b.parent_id,b.id) AND t.name LIKE '%' || :escaped || '%' ESCAPE '\'))
        AND (:startMs IS NULL OR b.occurred_at_ms>=:startMs) AND (:endMs IS NULL OR b.occurred_at_ms<:endMs)
        ORDER BY b.occurred_at_ms DESC,b.id DESC LIMIT :limit""")
    fun observeSearch(escaped: String, startMs: Long?, endMs: Long?, limit: Int): Flow<List<BillRow>>

    // Pictures

    @Query("SELECT * FROM bill_attachments WHERE bill_id=:billId ORDER BY sort_order")
    suspend fun attachments(billId: Long): List<BillAttachmentEntity>

    @Query("SELECT * FROM bill_attachments WHERE bill_id=:billId ORDER BY sort_order")
    fun observeAttachments(billId: Long): Flow<List<BillAttachmentEntity>>

    @Query("DELETE FROM bill_attachments WHERE bill_id=:billId")
    suspend fun deleteAttachments(billId: Long): Int

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insertAttachments(values: List<BillAttachmentEntity>)

    /** Whether any bill holds the picture [key]. */
    @Query("SELECT EXISTS(SELECT 1 FROM bill_attachments WHERE image_key=:key)")
    suspend fun imageInUse(key: String): Boolean

    @Query("SELECT DISTINCT image_key FROM bill_attachments")
    suspend fun imageKeysInUse(): List<String>

    @Query("SELECT * FROM bill_image_files WHERE image_key=:key")
    suspend fun imageFile(key: String): BillImageFileEntity?

    @Query("SELECT * FROM bill_image_files")
    suspend fun imageFiles(): List<BillImageFileEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun putImageFile(value: BillImageFileEntity)

    @Query("DELETE FROM bill_image_files WHERE image_key=:key")
    suspend fun deleteImageFile(key: String): Int

    @Query("""SELECT
        (SELECT COUNT(DISTINCT a.image_key) FROM bill_attachments a JOIN bill_image_files f ON f.image_key=a.image_key
            WHERE f.local_saved_at_ms IS NOT NULL AND f.cloud_size IS NULL) AS not_uploaded,
        (SELECT COUNT(DISTINCT a.image_key) FROM bill_attachments a JOIN bill_image_files f ON f.image_key=a.image_key
            WHERE f.local_saved_at_ms IS NULL AND f.cloud_size IS NOT NULL) AS only_in_cloud,
        (SELECT COUNT(DISTINCT a.image_key) FROM bill_attachments a JOIN bill_image_files f ON f.image_key=a.image_key
            WHERE f.local_saved_at_ms IS NOT NULL) AS on_device,
        (SELECT COUNT(DISTINCT a.image_key) FROM bill_attachments a LEFT JOIN bill_image_files f ON f.image_key=a.image_key
            WHERE f.image_key IS NULL OR (f.local_saved_at_ms IS NULL AND f.cloud_size IS NULL)) AS missing""")
    fun observeImageCounts(): Flow<BillImageCounts>

    @Query("""SELECT
        (SELECT COUNT(DISTINCT a.image_key) FROM bill_attachments a JOIN bill_image_files f ON f.image_key=a.image_key
            WHERE f.local_saved_at_ms IS NOT NULL) AS on_device,
        (SELECT COALESCE(SUM(size),0) FROM (SELECT MAX(a.byte_size) AS size FROM bill_attachments a
            JOIN bill_image_files f ON f.image_key=a.image_key WHERE f.local_saved_at_ms IS NOT NULL GROUP BY a.image_key)) AS on_device_bytes,
        (SELECT COUNT(DISTINCT a.image_key) FROM bill_attachments a JOIN bill_image_files f ON f.image_key=a.image_key
            WHERE f.local_saved_at_ms IS NULL AND f.cloud_size IS NOT NULL) AS only_in_cloud,
        (SELECT COUNT(DISTINCT a.image_key) FROM bill_attachments a JOIN bill_image_files f ON f.image_key=a.image_key
            WHERE f.local_saved_at_ms IS NOT NULL AND f.cloud_size IS NULL) AS not_uploaded""")
    fun observeImageUsage(): Flow<BillImageUsageRow>

    /** Records of bills' pictures saved on this device before [beforeMs] (all when null). */
    @Query("""SELECT * FROM bill_image_files f WHERE f.local_saved_at_ms IS NOT NULL
        AND (:beforeMs IS NULL OR f.local_saved_at_ms<:beforeMs)
        AND EXISTS(SELECT 1 FROM bill_attachments a WHERE a.image_key=f.image_key)""")
    suspend fun imagesSavedBefore(beforeMs: Long?): List<BillImageFileEntity>

    @Query("DELETE FROM bill_attachments WHERE image_key IN (:keys)")
    suspend fun deleteAttachmentsOf(keys: List<String>): Int

    /** Pictures bills hold, put on them since [sinceMs] (all when null). */
    @Query("SELECT DISTINCT image_key FROM bill_attachments WHERE :sinceMs IS NULL OR created_at_ms>=:sinceMs")
    suspend fun imageKeysAttachedSince(sinceMs: Long?): List<String>

    /** Forgets everything known about OneDrive's copies, as when the connection goes. */
    @Query("""UPDATE bill_image_files SET cloud_size=NULL,cloud_quick_xor=NULL,cloud_seen_at_ms=NULL,
        cloud_delete_requested_at_ms=NULL,cloud_pool=NULL""")
    suspend fun forgetCloudCopies(): Int

    @Query("DELETE FROM bill_image_files WHERE local_saved_at_ms IS NULL AND cloud_size IS NULL AND cloud_delete_requested_at_ms IS NULL")
    suspend fun dropEmptyImageRecords(): Int

    @Query("""SELECT cash_account_id FROM bill_entries WHERE is_deleted=0 AND cash_account_id IS NOT NULL
        AND type IN ('EXPENSE','INCOME') ORDER BY created_at_ms DESC,id DESC LIMIT 1""")
    suspend fun lastUsedCashAccountId(): Long?

    /** The newest distinct notes of expenses and income with the category of their latest use, for AI hints. */
    @Query("""SELECT note, COALESCE(sub_category_id, category_id) AS category_id, MAX(created_at_ms) AS at, id AS bill_id
        FROM bill_entries WHERE is_deleted=0 AND note<>'' AND category_id IS NOT NULL AND type IN ('EXPENSE','INCOME')
        GROUP BY note ORDER BY at DESC LIMIT :limit""")
    suspend fun recentHabits(limit: Int): List<BillHabitRow>

    /** The tags of [billIds], expenses, income and transfers (a refund has none of its own). */
    @Query("SELECT bill_id, tag_id FROM bill_tag_links WHERE bill_id IN (:billIds) ORDER BY bill_id, tag_id")
    suspend fun tagLinksOf(billIds: List<Long>): List<BillTagLinkEntity>

    /** Every bill's tag names, in the tags' own order: for the workbook, which reads off the main thread. */
    @Query("""SELECT l.bill_id AS bill_id, t.name AS name FROM bill_tag_links l JOIN bill_tags t ON t.id=l.tag_id
        ORDER BY l.bill_id, t.sort_order, t.id""")
    fun tagNamesByBill(): List<BillTagNameRow>

    /** When each tag was last put on a bill still there, by when the bill was recorded. */
    @Query("""SELECT l.tag_id AS id, MAX(b.created_at_ms) AS last_ms FROM bill_tag_links l
        JOIN bill_entries b ON b.id=l.bill_id WHERE b.is_deleted=0 GROUP BY l.tag_id""")
    suspend fun tagLastUse(): List<TagUseRow>

    @Query("SELECT MIN(occurred_at_ms) FROM bill_entries WHERE is_deleted=0")
    fun observeFirstBillAt(): Flow<Long?>

    /** Notes of bills on exactly this category: a subcategory's own, or a top-level one's without a subcategory. */
    @Query("""SELECT note FROM bill_entries WHERE is_deleted=0 AND note<>'' AND category_id=:categoryId
        AND ((:subCategoryId IS NULL AND sub_category_id IS NULL) OR sub_category_id=:subCategoryId)
        GROUP BY note ORDER BY COUNT(*) DESC,MAX(occurred_at_ms) DESC LIMIT :limit""")
    fun observeRecentNotes(categoryId: Long, subCategoryId: Long?, limit: Int): Flow<List<String>>

    /** The cash entries a bill moves, deleted ones included. */
    @Query("SELECT * FROM cash_entries WHERE source_kind IN ('BILL','BILL_TRANSFER_IN') AND source_id=:billId ORDER BY id")
    suspend fun legs(billId: Long): List<CashEntryEntity>

    /** Keeps a deleted bill's cash entry, and the balance it moved, as no longer pointing at the bill. */
    @Query("""UPDATE cash_entries SET source_kind='BILL_REMOVED',source_id=NULL,note=:note,revision=revision+1,
        updated_at_ms=:now WHERE id=:id AND revision=:revision""")
    suspend fun retireLeg(id: Long, revision: Long, note: String, now: Long): Int

    @Query("DELETE FROM cash_entries WHERE id=:id")
    suspend fun deleteLeg(id: Long): Int

    @Query("""UPDATE cash_entries SET delta_minor=:delta,occurred_at_ms=:occurred,is_deleted=:deleted,
        revision=revision+1,updated_at_ms=:now WHERE id=:id AND revision=:revision""")
    suspend fun updateLeg(id: Long, revision: Long, delta: Long, occurred: Long, deleted: Boolean, now: Long): Int

    @Query("""SELECT c.id,c.savings_account_id,a.name AS account_name,c.name,c.currency_code,c.balance_minor,
        c.is_favorite,c.favorite_order,c.show_on_accounts_page,a.display_order AS account_order,c.display_order,
        a.icon_type,a.icon_value,(p.account_id IS NOT NULL) AS is_credit,p.credit_limit_minor,p.limit_source_account_id,
        p.statement_day,p.due_rule_type,p.due_rule_value,p.statement_day_included,p.limit_ratio_e8,
        p.temp_limit_delta_minor,p.temp_limit_end_epoch_day,
        g.id AS group_id,g.name AS group_name
        FROM cash_accounts c JOIN savings_accounts a ON a.id=c.savings_account_id
        JOIN account_groups g ON g.id=a.group_id
        LEFT JOIN credit_account_profiles p ON p.account_id=c.id
        ORDER BY g.display_order,g.id,a.display_order,a.id,c.display_order,c.id""")
    fun observeAccountRows(): Flow<List<BillAccountRow>>

    @Query("""SELECT id,MAX(t) AS last_ms FROM (
        SELECT cash_account_id AS id,occurred_at_ms AS t FROM bill_entries WHERE is_deleted=0 AND cash_account_id IS NOT NULL
        UNION ALL
        SELECT to_cash_account_id AS id,occurred_at_ms AS t FROM bill_entries WHERE is_deleted=0 AND to_cash_account_id IS NOT NULL
        ) GROUP BY id""")
    suspend fun accountLastUse(): List<AccountUseRow>

    @Query("UPDATE cash_accounts SET is_favorite=0,favorite_order=0 WHERE is_favorite<>0")
    suspend fun clearFavorites(): Int

    @Query("UPDATE cash_accounts SET is_favorite=1,favorite_order=:order WHERE id=:id")
    suspend fun setFavorite(id: Long, order: Long): Int

    /** Bills whose own or receiving side is one of [cashIds], deleted ones included. */
    @Query("SELECT * FROM bill_entries WHERE cash_account_id IN (:cashIds) OR to_cash_account_id IN (:cashIds)")
    suspend fun billsOnAccounts(cashIds: List<Long>): List<BillEntryEntity>

    @Query("UPDATE bill_categories SET last_cash_account_id=NULL WHERE last_cash_account_id IN (:cashIds)")
    suspend fun forgetAccounts(cashIds: List<Long>): Int
}
