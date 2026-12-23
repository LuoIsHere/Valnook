package dev.valnook.data.transaction

import dev.valnook.data.database.RecurringBillEntity
import dev.valnook.data.database.RecurringBillTagLinkEntity
import dev.valnook.data.database.ValnookDatabase
import dev.valnook.domain.model.BillCategoryKind
import dev.valnook.domain.model.BillCategoryPresets
import dev.valnook.domain.model.BillRules
import dev.valnook.domain.model.BillTagRules
import dev.valnook.domain.model.BillType
import dev.valnook.domain.model.Currency
import dev.valnook.domain.model.DomainException
import dev.valnook.domain.model.ErrorCode
import dev.valnook.domain.model.RecurringBillDraft
import dev.valnook.domain.model.RecurringBillRules
import dev.valnook.domain.model.RecurringPauseReason
import dev.valnook.domain.model.RecurringSchedule
import dev.valnook.domain.model.RecurringState
import dev.valnook.domain.model.RepeatRule
import dev.valnook.domain.model.RepeatUnit
import dev.valnook.domain.model.TransferKind
import dev.valnook.domain.model.OperationResult
import dev.valnook.domain.money.DecimalRules as R
import dev.valnook.domain.repository.DeleteRecurringBill
import dev.valnook.domain.repository.RecurringBillCommand
import dev.valnook.domain.repository.RecurringStateAction
import dev.valnook.domain.repository.RunRecurringBill
import dev.valnook.domain.repository.SaveRecurringBill
import dev.valnook.domain.repository.SetRecurringBillState
import java.time.Clock
import java.time.LocalDate
import java.util.UUID

/**
 * Handles recurring bill templates, state changes, deletion, and system bill generation.
 * Runs only inside RoomFinancialCommands' transaction.
 */
internal class RecurringBillCommandHandler(
    private val db: ValnookDatabase,
    private val clock: Clock,
    private val bills: BillCommandHandler,
    private val fault: (TransactionPoint) -> Unit,
) {
    private val dao = db.recurring()
    private val billDao = db.bills()

    suspend fun execute(command: RecurringBillCommand, now: Long): OperationResult = when (command) {
        is SaveRecurringBill -> save(command, now)
        is SetRecurringBillState -> setState(command, now)
        is DeleteRecurringBill -> delete(command)
        is RunRecurringBill -> run(command, now)
    }

    private suspend fun save(command: SaveRecurringBill, now: Long): OperationResult {
        val draft = command.draft
        val name = RecurringBillRules.name(draft.name)
        if (!RecurringBillRules.isSupportedType(draft.type)) throw DomainException(ErrorCode.FORMAT)
        RecurringBillRules.validateRule(draft.rule)
        val note = BillRules.note(draft.note)
        val validated = validateTemplate(draft, note)

        val old = command.recurringId?.let { id ->
            val expected = command.expectedRevision ?: throw DomainException(ErrorCode.FORMAT)
            dao.get(id)?.takeIf { it.revision == expected } ?: throw DomainException(ErrorCode.STALE_RECORD)
        }
        if (old == null && (command.recurringId != null || command.expectedRevision != null)) {
            throw DomainException(ErrorCode.FORMAT)
        }
        if (old == null && dao.count() >= RecurringBillRules.MAX_ITEMS) {
            throw DomainException(ErrorCode.RECURRING_LIMIT)
        }

        val id = if (old == null) {
            createNew(command, name, validated, now)
        } else {
            updateExisting(old, command, name, validated, now)
        }
        draft.tagIds?.let { writeTags(id, it) }
        fault(TransactionPoint.AFTER_BUSINESS)
        return OperationResult(KIND, id)
    }

    private suspend fun createNew(
        command: SaveRecurringBill,
        name: String,
        v: ValidatedTemplate,
        now: Long,
    ): Long {
        val draft = command.draft
        val startBill = draft.startFromBillId?.let { billId ->
            val row = billDao.bill(billId) ?: throw DomainException(ErrorCode.NOT_FOUND)
            if (row.is_deleted || row.recurring_id != null || !RecurringBillRules.isSupportedType(BillType.valueOf(row.type))) {
                throw DomainException(ErrorCode.FORMAT)
            }
            row
        }
        val baseIndex = if (startBill != null) 1 else 0
        val nextOcc = if (draft.backfill || draft.rule.anchorEpochDay >= command.todayEpochDay) {
            RecurringSchedule.occurrenceAt(draft.rule, baseIndex)
        } else {
            RecurringSchedule.firstOnOrAfter(draft.rule, baseIndex, command.todayEpochDay)
        }
        val state = if (nextOcc == null) RecurringState.ENDED else RecurringState.ACTIVE
        val entity = RecurringBillEntity(
            uid = UUID.randomUUID().toString(),
            name = name,
            type = draft.type.name,
            amount_minor = draft.amountMinor,
            currency_code = v.currency.code,
            cash_account_id = v.cashAccountId,
            to_cash_account_id = v.toCashAccountId,
            transfer_kind = v.transferKind?.name,
            counterparty = v.counterparty,
            category_id = v.categoryId,
            sub_category_id = v.subCategoryId,
            note = v.note,
            count_in_stats = v.countInStats,
            reimbursable = v.reimbursable,
            repeat_unit = draft.rule.unit.name,
            repeat_every = draft.rule.every,
            anchor_epoch_day = draft.rule.anchorEpochDay,
            month_end = draft.rule.monthEnd,
            time_minutes = draft.rule.timeMinutes,
            end_epoch_day = draft.rule.endEpochDay,
            end_count = draft.rule.endCount,
            next_index = nextOcc?.index ?: baseIndex,
            next_due_epoch_day = nextOcc?.epochDay,
            state = state.name,
            pause_reason = null,
            last_error = null,
            revision = 1,
            created_at_ms = now,
            updated_at_ms = now,
        )
        val id = dao.insert(entity)
        if (startBill != null) {
            check(dao.attachBillSource(startBill.id, id, 0, now) == 1)
        }
        return id
    }

    private suspend fun updateExisting(
        old: RecurringBillEntity,
        command: SaveRecurringBill,
        name: String,
        v: ValidatedTemplate,
        now: Long,
    ): Long {
        val draft = command.draft
        if (draft.startFromBillId != null) throw DomainException(ErrorCode.FORMAT)
        val oldRule = RepeatRule(
            unit = RepeatUnit.valueOf(old.repeat_unit),
            every = old.repeat_every,
            anchorEpochDay = old.anchor_epoch_day,
            monthEnd = old.month_end,
            timeMinutes = old.time_minutes,
            endEpochDay = old.end_epoch_day,
            endCount = old.end_count,
        )
        val sameSchedule = RecurringBillRules.sameSchedule(oldRule, draft.rule)
        val nextOcc = if (sameSchedule) {
            RecurringSchedule.occurrenceAt(draft.rule, old.next_index)
        } else {
            val minDay = if (recordedToday(old.id, command.todayEpochDay)) {
                command.todayEpochDay + 1L
            } else {
                command.todayEpochDay
            }
            RecurringSchedule.firstOnOrAfter(draft.rule, 0, minDay)
        }
        val oldState = RecurringState.valueOf(old.state)
        val shouldResume = oldState == RecurringState.PAUSED && command.resumeAfterSave
        val effectiveNextOcc = if (shouldResume) {
            val minDay = if (recordedToday(old.id, command.todayEpochDay)) {
                command.todayEpochDay + 1L
            } else {
                command.todayEpochDay
            }
            RecurringSchedule.firstOnOrAfter(draft.rule, if (sameSchedule) old.next_index else 0, minDay)
        } else {
            nextOcc
        }
        val (newState, newReason, newError) = when {
            effectiveNextOcc == null -> Triple(RecurringState.ENDED, null, null)
            oldState == RecurringState.ENDED || shouldResume -> Triple(RecurringState.ACTIVE, null, null)
            oldState == RecurringState.PAUSED -> Triple(RecurringState.PAUSED, RecurringPauseReason.USER, null)
            else -> Triple(RecurringState.ACTIVE, null, null)
        }
        val updated = old.copy(
            name = name,
            type = draft.type.name,
            amount_minor = draft.amountMinor,
            currency_code = v.currency.code,
            cash_account_id = v.cashAccountId,
            to_cash_account_id = v.toCashAccountId,
            transfer_kind = v.transferKind?.name,
            counterparty = v.counterparty,
            category_id = v.categoryId,
            sub_category_id = v.subCategoryId,
            note = v.note,
            count_in_stats = v.countInStats,
            reimbursable = v.reimbursable,
            repeat_unit = draft.rule.unit.name,
            repeat_every = draft.rule.every,
            anchor_epoch_day = draft.rule.anchorEpochDay,
            month_end = draft.rule.monthEnd,
            time_minutes = draft.rule.timeMinutes,
            end_epoch_day = draft.rule.endEpochDay,
            end_count = draft.rule.endCount,
            next_index = effectiveNextOcc?.index ?: old.next_index,
            next_due_epoch_day = effectiveNextOcc?.epochDay,
            state = newState.name,
            pause_reason = newReason?.name,
            last_error = newError,
            revision = R.add(old.revision, 1),
            updated_at_ms = now,
        )
        if (dao.update(updated) != 1) throw DomainException(ErrorCode.STALE_RECORD)
        return old.id
    }

    private suspend fun setState(command: SetRecurringBillState, now: Long): OperationResult {
        val old = dao.get(command.recurringId)?.takeIf { it.revision == command.expectedRevision }
            ?: throw DomainException(ErrorCode.STALE_RECORD)
        val oldState = RecurringState.valueOf(old.state)
        val rule = old.toRule()
        val updated = when (command.action) {
            RecurringStateAction.PAUSE -> {
                if (oldState != RecurringState.ACTIVE) throw DomainException(ErrorCode.FORMAT)
                old.copy(
                    state = RecurringState.PAUSED.name,
                    pause_reason = RecurringPauseReason.USER.name,
                    last_error = null,
                    revision = R.add(old.revision, 1),
                    updated_at_ms = now,
                )
            }
            RecurringStateAction.RESUME -> {
                if (oldState != RecurringState.PAUSED) throw DomainException(ErrorCode.FORMAT)
                if (old.pause_reason == RecurringPauseReason.ACCOUNT_DELETED.name) {
                    throw DomainException(ErrorCode.WRONG_CASH_ACCOUNT)
                }
                ensureResumable(old)
                val minDay = if (recordedToday(old.id, command.todayEpochDay)) {
                    command.todayEpochDay + 1L
                } else {
                    command.todayEpochDay
                }
                val nextOcc = RecurringSchedule.firstOnOrAfter(rule, old.next_index, minDay)
                old.copy(
                    next_index = nextOcc?.index ?: old.next_index,
                    next_due_epoch_day = nextOcc?.epochDay,
                    state = if (nextOcc == null) RecurringState.ENDED.name else RecurringState.ACTIVE.name,
                    pause_reason = null,
                    last_error = null,
                    revision = R.add(old.revision, 1),
                    updated_at_ms = now,
                )
            }
            RecurringStateAction.SKIP_NEXT -> {
                if (oldState == RecurringState.ENDED) throw DomainException(ErrorCode.FORMAT)
                val after = RecurringSchedule.occurrenceAt(rule, old.next_index + 1)
                old.copy(
                    next_index = old.next_index + 1,
                    next_due_epoch_day = after?.epochDay,
                    state = if (after == null) RecurringState.ENDED.name else old.state,
                    pause_reason = if (after == null) null else old.pause_reason,
                    last_error = null,
                    revision = R.add(old.revision, 1),
                    updated_at_ms = now,
                )
            }
        }
        if (dao.update(updated) != 1) throw DomainException(ErrorCode.STALE_RECORD)
        fault(TransactionPoint.AFTER_BUSINESS)
        return OperationResult(KIND, old.id)
    }

    private suspend fun delete(command: DeleteRecurringBill): OperationResult {
        val old = dao.get(command.recurringId)?.takeIf { it.revision == command.expectedRevision }
            ?: throw DomainException(ErrorCode.STALE_RECORD)
        // Foreign key is RESTRICT, so clear source markers on ALL bill rows (including deleted ones) first.
        dao.clearBillSources(old.id)
        dao.deleteTagLinks(old.id)
        dao.deleteDemoLabels(old.id)
        if (dao.delete(old.id) != 1) throw DomainException(ErrorCode.STALE_RECORD)
        fault(TransactionPoint.AFTER_BUSINESS)
        return OperationResult(KIND, old.id)
    }

    private suspend fun run(command: RunRecurringBill, now: Long): OperationResult {
        val old = dao.get(command.recurringId) ?: return OperationResult(KIND, command.recurringId)
        if (old.state != RecurringState.ACTIVE.name ||
            old.next_index != command.expectedIndex ||
            old.revision != command.expectedRevision
        ) {
            return OperationResult(KIND, old.id)
        }
        val tagIds = dao.tagIdsOf(old.id)
        val draft = command.billDraft.copy(tagIds = tagIds, images = emptyList())
        bills.insertFromRecurring(command.operation_id, draft, old.id, command.expectedIndex, now)
        val rule = old.toRule()
        val nextOcc = RecurringSchedule.occurrenceAt(rule, command.expectedIndex + 1)
        val updated = old.copy(
            next_index = command.expectedIndex + 1,
            next_due_epoch_day = nextOcc?.epochDay,
            state = if (nextOcc == null) RecurringState.ENDED.name else RecurringState.ACTIVE.name,
            pause_reason = null,
            last_error = null,
            revision = R.add(old.revision, 1),
            updated_at_ms = now,
        )
        if (dao.update(updated) != 1) throw DomainException(ErrorCode.STALE_RECORD)
        return OperationResult(KIND, old.id)
    }

    private suspend fun ensureResumable(item: RecurringBillEntity) {
        when (BillType.valueOf(item.type)) {
            BillType.EXPENSE, BillType.INCOME -> {
                if (item.category_id == null || billDao.category(item.category_id) == null) {
                    throw DomainException(ErrorCode.NOT_FOUND)
                }
                if (item.cash_account_id != null && db.cash().cashAccount(item.cash_account_id) == null) {
                    throw DomainException(ErrorCode.WRONG_CASH_ACCOUNT)
                }
            }
            BillType.TRANSFER -> when (item.transfer_kind?.let(TransferKind::valueOf)) {
                TransferKind.INTERNAL -> {
                    if (item.cash_account_id == null || item.to_cash_account_id == null) {
                        throw DomainException(ErrorCode.WRONG_CASH_ACCOUNT)
                    }
                    if (db.cash().cashAccount(item.cash_account_id) == null ||
                        db.cash().cashAccount(item.to_cash_account_id) == null
                    ) {
                        throw DomainException(ErrorCode.WRONG_CASH_ACCOUNT)
                    }
                }
                TransferKind.TO_EXTERNAL -> {
                    if (item.cash_account_id == null || db.cash().cashAccount(item.cash_account_id) == null) {
                        throw DomainException(ErrorCode.WRONG_CASH_ACCOUNT)
                    }
                }
                TransferKind.FROM_EXTERNAL -> {
                    if (item.to_cash_account_id == null || db.cash().cashAccount(item.to_cash_account_id) == null) {
                        throw DomainException(ErrorCode.WRONG_CASH_ACCOUNT)
                    }
                }
                null -> throw DomainException(ErrorCode.FORMAT)
            }
            else -> throw DomainException(ErrorCode.FORMAT)
        }
    }

    private suspend fun writeTags(recurringId: Long, wanted: List<Long>) {
        if (wanted.size > BillTagRules.MAX_PER_BILL || wanted.toSet().size != wanted.size) {
            throw DomainException(ErrorCode.FORMAT)
        }
        val existing = dao.tagIdsOf(recurringId)
        if (existing.toSet() == wanted.toSet()) return
        if (wanted.any { billDao.tag(it) == null }) throw DomainException(ErrorCode.NOT_FOUND)
        dao.deleteTagLinks(recurringId)
        if (wanted.isNotEmpty()) {
            dao.insertTagLinks(wanted.map { RecurringBillTagLinkEntity(recurringId, it) })
        }
    }

    private suspend fun recordedToday(recurringId: Long, todayEpochDay: Long): Boolean {
        val zone = clock.zone
        val start = LocalDate.ofEpochDay(todayEpochDay).atStartOfDay(zone).toInstant().toEpochMilli()
        val end = LocalDate.ofEpochDay(todayEpochDay + 1L).atStartOfDay(zone).toInstant().toEpochMilli()
        return dao.hasBillInRange(recurringId, start, end)
    }

    private data class ValidatedTemplate(
        val currency: Currency,
        val cashAccountId: Long?,
        val toCashAccountId: Long?,
        val transferKind: TransferKind?,
        val counterparty: String,
        val categoryId: Long?,
        val subCategoryId: Long?,
        val note: String,
        val countInStats: Boolean,
        val reimbursable: Boolean,
    )

    private suspend fun validateTemplate(draft: RecurringBillDraft, note: String): ValidatedTemplate {
        R.check_nonnegative(draft.amountMinor, positive = true)
        val currency = Currency.of(draft.currencyCode)
        return when (draft.type) {
            BillType.EXPENSE, BillType.INCOME -> validateSpendingTemplate(draft, currency, note)
            BillType.TRANSFER -> validateTransferTemplate(draft, currency, note)
            else -> throw DomainException(ErrorCode.FORMAT)
        }
    }

    private suspend fun validateSpendingTemplate(
        draft: RecurringBillDraft,
        currency: Currency,
        note: String,
    ): ValidatedTemplate {
        if (draft.transferKind != null || draft.toCashAccountId != null) {
            throw DomainException(ErrorCode.FORMAT)
        }
        if (draft.reimbursable && draft.type != BillType.EXPENSE) throw DomainException(ErrorCode.FORMAT)
        if (!draft.reimbursable && draft.counterparty.isNotBlank()) throw DomainException(ErrorCode.FORMAT)
        val counterparty = BillRules.counterparty(draft.counterparty)
        val account = draft.cashAccountId?.let { id ->
            db.cash().cashAccount(id) ?: throw DomainException(ErrorCode.WRONG_CASH_ACCOUNT)
        }
        val kind = if (draft.type == BillType.EXPENSE) BillCategoryKind.EXPENSE else BillCategoryKind.INCOME
        val category = billDao.category(draft.categoryId ?: throw DomainException(ErrorCode.FORMAT))
            ?: throw DomainException(ErrorCode.NOT_FOUND)
        if (category.kind != kind.name || category.parent_id != null) throw DomainException(ErrorCode.FORMAT)
        draft.subCategoryId?.let { subId ->
            val sub = billDao.category(subId) ?: throw DomainException(ErrorCode.NOT_FOUND)
            if (sub.parent_id != category.id) throw DomainException(ErrorCode.FORMAT)
        }
        return ValidatedTemplate(
            currency = currency,
            cashAccountId = account?.id,
            toCashAccountId = null,
            transferKind = null,
            counterparty = counterparty,
            categoryId = category.id,
            subCategoryId = draft.subCategoryId,
            note = note,
            countInStats = draft.countInStats,
            reimbursable = draft.reimbursable,
        )
    }

    private suspend fun validateTransferTemplate(
        draft: RecurringBillDraft,
        currency: Currency,
        note: String,
    ): ValidatedTemplate {
        if (draft.reimbursable || draft.categoryId != null || draft.subCategoryId != null) {
            throw DomainException(ErrorCode.FORMAT)
        }
        val kind = draft.transferKind ?: throw DomainException(ErrorCode.FORMAT)
        val counterparty = BillRules.counterparty(draft.counterparty)
        return when (kind) {
            TransferKind.INTERNAL -> {
                if (counterparty.isNotEmpty()) throw DomainException(ErrorCode.FORMAT)
                val from = db.cash().cashAccount(
                    draft.cashAccountId ?: throw DomainException(ErrorCode.WRONG_CASH_ACCOUNT),
                ) ?: throw DomainException(ErrorCode.WRONG_CASH_ACCOUNT)
                val to = db.cash().cashAccount(
                    draft.toCashAccountId ?: throw DomainException(ErrorCode.WRONG_CASH_ACCOUNT),
                ) ?: throw DomainException(ErrorCode.WRONG_CASH_ACCOUNT)
                if (from.id == to.id) throw DomainException(ErrorCode.WRONG_CASH_ACCOUNT)
                if (currency.code != from.currency_code) throw DomainException(ErrorCode.CURRENCY)
                ValidatedTemplate(currency, from.id, to.id, kind, "", null, null, note, false, false)
            }
            TransferKind.TO_EXTERNAL -> {
                if (draft.toCashAccountId != null) throw DomainException(ErrorCode.FORMAT)
                val from = db.cash().cashAccount(
                    draft.cashAccountId ?: throw DomainException(ErrorCode.WRONG_CASH_ACCOUNT),
                ) ?: throw DomainException(ErrorCode.WRONG_CASH_ACCOUNT)
                if (currency.code != from.currency_code) throw DomainException(ErrorCode.CURRENCY)
                ValidatedTemplate(currency, from.id, null, kind, counterparty, null, null, note, false, false)
            }
            TransferKind.FROM_EXTERNAL -> {
                if (draft.cashAccountId != null) throw DomainException(ErrorCode.FORMAT)
                val to = db.cash().cashAccount(
                    draft.toCashAccountId ?: throw DomainException(ErrorCode.WRONG_CASH_ACCOUNT),
                ) ?: throw DomainException(ErrorCode.WRONG_CASH_ACCOUNT)
                if (currency.code != to.currency_code) throw DomainException(ErrorCode.CURRENCY)
                ValidatedTemplate(currency, null, to.id, kind, counterparty, null, null, note, false, false)
            }
        }
    }

    private fun RecurringBillEntity.toRule() = RepeatRule(
        unit = RepeatUnit.valueOf(repeat_unit),
        every = repeat_every,
        anchorEpochDay = anchor_epoch_day,
        monthEnd = month_end,
        timeMinutes = time_minutes,
        endEpochDay = end_epoch_day,
        endCount = end_count,
    )

    companion object {
        const val KIND = "RECURRING_BILL"

        /** Updates recurring bills referencing a category that is being deleted. */
        suspend fun onCategoryDeleted(
            db: ValnookDatabase,
            oldCategoryId: Long,
            oldKind: String,
            deleteBills: Boolean,
            targetCategoryId: Long?,
            targetSubId: Long?,
            now: Long,
        ) {
            val recurring = db.recurring()
            val rows = recurring.onCategory(oldCategoryId)
            if (rows.isEmpty()) return
            if (deleteBills) {
                val (topKey, subKey) = BillCategoryPresets.fallback(BillCategoryKind.valueOf(oldKind))
                val topId = db.bills().presetId(topKey) ?: throw DomainException(ErrorCode.NOT_FOUND)
                val subId = subKey?.let { db.bills().presetId(it) ?: throw DomainException(ErrorCode.NOT_FOUND) }
                rows.forEach { row ->
                    val ended = row.state == RecurringState.ENDED.name
                    val next = row.copy(
                        category_id = topId,
                        sub_category_id = subId,
                        state = if (ended) row.state else RecurringState.PAUSED.name,
                        pause_reason = if (ended) null else RecurringPauseReason.CATEGORY_DELETED.name,
                        last_error = null,
                        revision = R.add(row.revision, 1),
                        updated_at_ms = now,
                    )
                    check(recurring.update(next) == 1)
                }
            } else {
                val catId = requireNotNull(targetCategoryId)
                rows.forEach { row ->
                    val next = row.copy(
                        category_id = catId,
                        sub_category_id = targetSubId,
                        revision = R.add(row.revision, 1),
                        updated_at_ms = now,
                    )
                    check(recurring.update(next) == 1)
                }
            }
        }
    }
}
