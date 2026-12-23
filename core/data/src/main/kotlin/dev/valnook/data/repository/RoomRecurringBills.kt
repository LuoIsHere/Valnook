package dev.valnook.data.repository

import dev.valnook.data.database.RecurringBillEntity
import dev.valnook.data.database.RecurringBillRow
import dev.valnook.data.database.ValnookDatabase
import dev.valnook.domain.model.Bill
import dev.valnook.domain.model.BillType
import dev.valnook.domain.model.Currency
import dev.valnook.domain.model.RecurringBill
import dev.valnook.domain.model.RecurringPauseReason
import dev.valnook.domain.model.RecurringState
import dev.valnook.domain.model.RepeatRule
import dev.valnook.domain.model.RepeatUnit
import dev.valnook.domain.model.TransferKind
import dev.valnook.domain.repository.RecurringBillRepository
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

class RoomRecurringBills(private val db: ValnookDatabase) : RecurringBillRepository {
    private val dao = db.recurring()

    override fun observeAll(): Flow<List<RecurringBill>> =
        dao.observeAll().map { rows -> rows.map { it.toModel() } }.distinctUntilChanged()

    override fun observe(id: Long): Flow<RecurringBill?> =
        dao.observe(id).map { it?.toModel() }.distinctUntilChanged()

    override fun observeForAccount(cashAccountId: Long): Flow<List<RecurringBill>> =
        dao.observeForAccount(cashAccountId).map { rows -> rows.map { it.toModel() } }.distinctUntilChanged()

    override fun observeBills(recurringId: Long, limit: Int): Flow<List<Bill>> =
        dao.observeBills(recurringId, limit).map { rows -> rows.map { it.toModel() } }.distinctUntilChanged()

    override suspend fun all(): List<RecurringBill> = dao.all().map { it.toModel() }

    override suspend fun activeCount(): Int = dao.activeCount()

    override suspend fun categoryUsage(categoryId: Long): Int = dao.categoryUsage(categoryId)

    override suspend fun activeCategoryUsage(categoryId: Long): Int = dao.activeCategoryUsage(categoryId)

    override suspend fun activeCategoryNames(categoryId: Long, limit: Int): List<String> =
        dao.activeCategoryNames(categoryId, limit)

    override suspend fun due(todayEpochDay: Long): List<RecurringBill> = dao.due(todayEpochDay).map { it.toModel() }

    override suspend fun nextDue(): RecurringBill? = dao.nextDue()?.toModel()
}

internal fun RecurringBillRow.toModel(): RecurringBill = recurring.toModel(
    tagIds = tag_ids?.split(',')?.mapNotNull { it.trim().toLongOrNull() }?.sorted().orEmpty(),
    recordedCount = recorded_count.toInt(),
)

internal fun RecurringBillEntity.toModel(
    tagIds: List<Long> = emptyList(),
    recordedCount: Int = 0,
): RecurringBill = RecurringBill(
    id = id,
    uid = uid,
    name = name,
    type = BillType.valueOf(type),
    amountMinor = amount_minor,
    currency = Currency.of(currency_code),
    cashAccountId = cash_account_id,
    toCashAccountId = to_cash_account_id,
    transferKind = transfer_kind?.let(TransferKind::valueOf),
    counterparty = counterparty,
    categoryId = category_id,
    subCategoryId = sub_category_id,
    note = note,
    countInStats = count_in_stats,
    reimbursable = reimbursable,
    rule = RepeatRule(
        unit = RepeatUnit.valueOf(repeat_unit),
        every = repeat_every,
        anchorEpochDay = anchor_epoch_day,
        monthEnd = month_end,
        timeMinutes = time_minutes,
        endEpochDay = end_epoch_day,
        endCount = end_count,
    ),
    nextIndex = next_index,
    nextDueEpochDay = next_due_epoch_day,
    state = RecurringState.valueOf(state),
    pauseReason = pause_reason?.let(RecurringPauseReason::valueOf),
    lastError = last_error,
    revision = revision,
    createdAtMs = created_at_ms,
    updatedAtMs = updated_at_ms,
    tagIds = tagIds,
    recordedCount = recordedCount,
)
