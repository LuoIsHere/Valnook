package dev.valnook.data.database

import androidx.room.Dao
import androidx.room.Embedded
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Update
import kotlinx.coroutines.flow.Flow

internal const val RECURRING_ROWS = """SELECT r.*,
    (SELECT GROUP_CONCAT(l.tag_id) FROM recurring_bill_tags l WHERE l.recurring_id=r.id) AS tag_ids,
    (SELECT COUNT(*) FROM bill_entries b WHERE b.recurring_id=r.id AND b.is_deleted=0) AS recorded_count
    FROM recurring_bills r"""

data class RecurringBillRow(
    @Embedded val recurring: RecurringBillEntity,
    val tag_ids: String?,
    val recorded_count: Long,
)

@Dao
interface RecurringBillDao {
    @Query(RECURRING_ROWS + " ORDER BY r.state, r.next_due_epoch_day IS NULL, r.next_due_epoch_day, r.name, r.id")
    fun observeAll(): Flow<List<RecurringBillRow>>

    @Query(RECURRING_ROWS + " WHERE r.id=:id")
    fun observe(id: Long): Flow<RecurringBillRow?>

    @Query(
        RECURRING_ROWS + """ WHERE r.cash_account_id=:cashAccountId OR r.to_cash_account_id=:cashAccountId
        ORDER BY r.state, r.next_due_epoch_day IS NULL, r.next_due_epoch_day, r.name, r.id""",
    )
    fun observeForAccount(cashAccountId: Long): Flow<List<RecurringBillRow>>

    @Query(RECURRING_ROWS + " ORDER BY r.id")
    suspend fun all(): List<RecurringBillRow>

    @Query("SELECT * FROM recurring_bills WHERE id=:id")
    suspend fun get(id: Long): RecurringBillEntity?

    @Query("SELECT COUNT(*) FROM recurring_bills")
    suspend fun count(): Int

    @Query("SELECT COUNT(*) FROM recurring_bills WHERE state='ACTIVE'")
    suspend fun activeCount(): Int

    @Query(
        RECURRING_ROWS + """ WHERE r.state='ACTIVE' AND r.next_due_epoch_day IS NOT NULL
        AND r.next_due_epoch_day<=:todayEpochDay ORDER BY r.next_due_epoch_day, r.time_minutes, r.id""",
    )
    suspend fun due(todayEpochDay: Long): List<RecurringBillRow>

    @Query(
        RECURRING_ROWS + """ WHERE r.state='ACTIVE' AND r.next_due_epoch_day IS NOT NULL
        ORDER BY r.next_due_epoch_day, r.time_minutes, r.id LIMIT 1""",
    )
    suspend fun nextDue(): RecurringBillRow?

    @Query("SELECT COUNT(*) FROM recurring_bills WHERE state='PAUSED' AND pause_reason<>'USER'")
    suspend fun errorPausedCount(): Int

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insert(value: RecurringBillEntity): Long

    @Update
    suspend fun update(value: RecurringBillEntity): Int

    @Query("DELETE FROM recurring_bills WHERE id=:id")
    suspend fun delete(id: Long): Int

    @Query(
        """UPDATE recurring_bills SET state='PAUSED', pause_reason=:reason, last_error=:error,
        revision=revision+1, updated_at_ms=:now WHERE id=:id AND revision=:revision""",
    )
    suspend fun pauseWithError(id: Long, revision: Long, reason: String, error: String?, now: Long): Int

    // Tags

    @Query("SELECT tag_id FROM recurring_bill_tags WHERE recurring_id=:recurringId")
    suspend fun tagIdsOf(recurringId: Long): List<Long>

    @Query("DELETE FROM recurring_bill_tags WHERE recurring_id=:recurringId")
    suspend fun deleteTagLinks(recurringId: Long): Int

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insertTagLinks(values: List<RecurringBillTagLinkEntity>)

    @Query(
        """INSERT OR IGNORE INTO recurring_bill_tags(recurring_id, tag_id)
        SELECT recurring_id, :into FROM recurring_bill_tags WHERE tag_id=:from""",
    )
    suspend fun copyTagLinks(from: Long, into: Long)

    @Query("DELETE FROM recurring_bill_tags WHERE tag_id=:tagId")
    suspend fun deleteLinksOfTag(tagId: Long): Int

    // Recorded bills linked to this recurring item

    @Query(
        BILL_ROWS + """ WHERE b.recurring_id=:recurringId AND b.is_deleted=0
        ORDER BY b.occurred_at_ms DESC, b.id DESC LIMIT :limit""",
    )
    fun observeBills(recurringId: Long, limit: Int): Flow<List<BillRow>>

    @Query("SELECT EXISTS(SELECT 1 FROM bill_entries WHERE recurring_id=:recurringId AND occurred_at_ms>=:startMs AND occurred_at_ms<:endMs)")
    suspend fun hasBillInRange(recurringId: Long, startMs: Long, endMs: Long): Boolean

    @Query("UPDATE bill_entries SET recurring_id=NULL, recurring_index=NULL WHERE recurring_id=:recurringId")
    suspend fun clearBillSources(recurringId: Long): Int

    @Query("UPDATE bill_entries SET recurring_id=:recurringId, recurring_index=:index, revision=revision+1, updated_at_ms=:now WHERE id=:billId")
    suspend fun attachBillSource(billId: Long, recurringId: Long, index: Int, now: Long): Int

    @Query("DELETE FROM demo_labels WHERE entity_kind='RECURRING_BILL' AND entity_id=:recurringId")
    suspend fun deleteDemoLabels(recurringId: Long): Int

    // Account & category interlocks

    @Query("SELECT * FROM recurring_bills WHERE cash_account_id IN (:cashIds) OR to_cash_account_id IN (:cashIds)")
    suspend fun onAccounts(cashIds: List<Long>): List<RecurringBillEntity>

    @Query("SELECT COUNT(*) FROM recurring_bills WHERE category_id=:categoryId OR sub_category_id=:categoryId")
    suspend fun categoryUsage(categoryId: Long): Int

    @Query("SELECT COUNT(*) FROM recurring_bills WHERE state<>'ENDED' AND (category_id=:categoryId OR sub_category_id=:categoryId)")
    suspend fun activeCategoryUsage(categoryId: Long): Int

    @Query(
        """SELECT name FROM recurring_bills WHERE state<>'ENDED' AND (category_id=:categoryId OR sub_category_id=:categoryId)
        ORDER BY name, id LIMIT :limit""",
    )
    suspend fun activeCategoryNames(categoryId: Long, limit: Int): List<String>

    @Query("SELECT * FROM recurring_bills WHERE category_id=:categoryId OR sub_category_id=:categoryId ORDER BY id")
    suspend fun onCategory(categoryId: Long): List<RecurringBillEntity>

    @Query(
        """SELECT r.id AS recurring_id, t.name AS name FROM recurring_bill_tags l
        JOIN recurring_bills r ON r.id=l.recurring_id JOIN bill_tags t ON t.id=l.tag_id
        ORDER BY r.id, t.sort_order, t.id""",
    )
    fun tagNamesByRecurring(): List<RecurringTagNameRow>

    @Query("SELECT * FROM bill_entries WHERE recurring_id IS NOT NULL OR recurring_index IS NOT NULL")
    suspend fun billsWithRecurringSource(): List<BillEntryEntity>
    @Query(
        """SELECT id, recurring_id, recurring_index FROM bill_entries
        WHERE is_deleted=0 AND recurring_id IS NOT NULL AND recurring_index IS NOT NULL""",
    )
    suspend fun recordedOccurrences(): List<RecordedRecurringRow>
}

data class RecordedRecurringRow(
    val id: Long,
    val recurring_id: Long,
    val recurring_index: Int,
)

data class RecurringTagNameRow(val recurring_id: Long, val name: String)
