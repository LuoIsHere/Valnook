package dev.valnook.data.transaction

import dev.valnook.data.database.BillAttachmentEntity
import dev.valnook.data.database.BillCategoryEntity
import dev.valnook.data.database.BillEntryEntity
import dev.valnook.data.database.CashEntryEntity
import dev.valnook.data.database.ValnookDatabase
import dev.valnook.domain.model.*
import dev.valnook.domain.money.DecimalRules as R
import dev.valnook.domain.repository.*
import java.math.BigDecimal

/**
 * Bills and their categories. Runs only inside RoomFinancialCommands' transaction.
 *
 * A bill moves money through its own cash entries (source BILL for its own side, BILL_TRANSFER_IN for a transfer's
 * receiving side). An edit that keeps the same sides updates them in place; one that changes a side replaces them.
 */
internal class BillCommandHandler(
    private val db: ValnookDatabase,
    private val cash: CashWriter,
    private val fault: (TransactionPoint) -> Unit,
    /** Checks a picture newly put on a bill is stored here; without it (tests) the draft's figures are taken as given. */
    private val describeImage: (suspend (String) -> BillImage?)? = null,
) {
    private val dao = db.bills()
    private val tags = BillTagCommandHandler(db)

    /** [released] collects the pictures bills stopped holding, to delete once the transaction is in. */
    suspend fun execute(command: BillCommand, now: Long, released: MutableSet<String>): OperationResult = when (command) {
        is SaveBill -> save(command, now, released)
        is DeleteBill -> delete(command, now, released)
        is SaveBillCategory -> saveCategory(command, now)
        is SetBillCategoryHidden -> setHidden(command, now)
        is ReorderBillCategories -> reorder(command, now)
        is DeleteBillCategory -> deleteCategory(command, now, released)
        is SaveBillFavorites -> saveFavorites(command)
        is SettleBill -> settle(command, now)
        is SettleBills -> settleBatch(command, now)
        is WaiveReimbursement -> waive(command, now)
        is BillTagCommand -> tags.execute(command, now)
    }

    /** One cash entry the bill should have. */
    private data class Leg(val kind: CashSource, val cashAccountId: Long, val delta: Long)

    private data class Resolved(val entity: BillEntryEntity, val legs: List<Leg>)

    private suspend fun save(command: SaveBill, now: Long, released: MutableSet<String>): OperationResult {
        val old = command.billId?.let { active(it, command.expectedRevision ?: throw DomainException(ErrorCode.FORMAT)) }
        if (old == null && (command.billId != null || command.expectedRevision != null)) throw DomainException(ErrorCode.FORMAT)
        val resolved = resolve(command.draft)
        val settled = old?.let { dao.children(it.id) }.orEmpty()
        val refunded = settled.filter { it.type == BillType.REFUND.name }.sumOf { it.amount_minor }
        val reimbursed = settled.filter { it.type == BillType.REIMBURSEMENT.name }.sumOf { it.amount_minor }
        resolved.entity.let { next ->
            // What came back was counted in this expense's currency against what it paid, so those stay put. Refunds
            // never give back more than it paid; reimbursements may, as when they are added.
            if (settled.isNotEmpty() && (next.type != BillType.EXPENSE.name || next.currency_code != old?.currency_code ||
                    next.amount_minor - next.discount_minor < refunded || (!next.reimbursable && reimbursed > 0)))
                throw DomainException(ErrorCode.BILL_SETTLED)
        }
        val entity = resolved.entity.copy(
            id = old?.id ?: 0,
            operation_id = old?.operation_id ?: command.operation_id,
            recurring_id = old?.recurring_id,
            recurring_index = old?.recurring_index,
            reimburse_state = BillSettlement.state(resolved.entity.reimbursable,
                old?.reimburse_state == ReimburseState.WAIVED.name, resolved.entity.amount_minor - resolved.entity.discount_minor,
                refunded, reimbursed).name,
            revision = old?.let { R.add(it.revision, 1) } ?: 1,
            created_at_ms = old?.created_at_ms ?: now,
            updated_at_ms = now,
        )
        val id = if (old == null) dao.insertBill(entity) else {
            if (dao.updateBill(entity) != 1) throw DomainException(ErrorCode.STALE_RECORD)
            old.id
        }
        command.draft.images?.let { writeImages(id, it, now, released) }
        command.draft.tagIds?.let { tags.write(entity.copy(id = id), it) }
        fault(TransactionPoint.AFTER_BUSINESS)
        syncLegs(id, entity.operation_id, command.operation_id, resolved.legs, entity.occurred_at_ms, now,
            if (old == null) "BILL" else "BILL_EDIT")
        // Refunds and reimbursements carry their bill's category, so they follow it.
        settled.filter { it.category_id != entity.category_id || it.sub_category_id != entity.sub_category_id ||
            it.count_in_stats != entity.count_in_stats }.forEach { child ->
            if (dao.updateBill(child.copy(category_id = entity.category_id, sub_category_id = entity.sub_category_id,
                    count_in_stats = entity.count_in_stats, revision = R.add(child.revision, 1), updated_at_ms = now)) != 1)
                throw DomainException(ErrorCode.STALE_RECORD)
        }
        // The account a category was last used with (none included) only follows new bills.
        if (old == null && entity.category_id != null) {
            dao.rememberAccount(entity.category_id, entity.cash_account_id)
            entity.sub_category_id?.let { dao.rememberAccount(it, entity.cash_account_id) }
        }
        return OperationResult("BILL", id)
    }

    /** Inserts a bill produced by a recurring bill, tagging its source and moving its cash legs. */
    suspend fun insertFromRecurring(
        operationId: String,
        draft: BillDraft,
        recurringId: Long,
        recurringIndex: Int,
        now: Long,
    ): Long {
        val resolved = resolve(draft)
        val entity = resolved.entity.copy(
            operation_id = operationId,
            recurring_id = recurringId,
            recurring_index = recurringIndex,
            reimburse_state = BillSettlement.state(
                resolved.entity.reimbursable,
                waived = false,
                resolved.entity.amount_minor - resolved.entity.discount_minor,
                refundedMinor = 0,
                reimbursedMinor = 0,
            ).name,
            revision = 1,
            created_at_ms = now,
            updated_at_ms = now,
        )
        val id = dao.insertBill(entity)
        draft.tagIds?.let { tags.write(entity.copy(id = id), it) }
        fault(TransactionPoint.AFTER_BUSINESS)
        syncLegs(id, operationId, operationId, resolved.legs, entity.occurred_at_ms, now, "BILL")
        return id
    }

    private suspend fun delete(command: DeleteBill, now: Long, released: MutableSet<String>): OperationResult {
        val old = current(command.billId, command.expectedRevision)
        remove(old, command.operation_id, now, released)
        // Undoing a refund or reimbursement puts it back among what is left of its bill.
        old.parent_id?.let { refresh(it, now) }
        return OperationResult("BILL", old.id)
    }

    // Refunds and reimbursements

    private suspend fun settle(command: SettleBill, now: Long): OperationResult {
        if (command.type != BillType.REFUND && command.type != BillType.REIMBURSEMENT) throw DomainException(ErrorCode.FORMAT)
        val parent = expense(command.parentId, command.parentRevision)
        val id = addSettlement(parent, command.type, command.draft, command.operation_id, null, now)
        fault(TransactionPoint.AFTER_BUSINESS)
        cash.applyChanges(command.operation_id, listOf(command.draft.cashAccountId to command.draft.accountAmountMinor),
            "BILL_SETTLE", now)
        refresh(parent.id, now)
        return OperationResult("BILL", id)
    }

    /**
     * Each reimbursement is a bill of its own, so each gets its own operation (derived from the command's, recorded
     * as done); the account moves once by their sum under the command's operation.
     */
    private suspend fun settleBatch(command: SettleBills, now: Long): OperationResult {
        val items = command.items
        if (items.isEmpty() || items.map { it.parentId }.toSet().size != items.size) throw DomainException(ErrorCode.FORMAT)
        val account = account(command.cashAccountId)
        val operations = db.operations()
        val ids = items.mapIndexed { index, item ->
            val parent = expense(item.parentId, item.parentRevision)
            val operation = java.util.UUID.nameUUIDFromBytes("${command.operation_id}/$index".toByteArray()).toString()
            operations.insert_operation(dev.valnook.data.database.OperationEntity(operation, "BILL_SETTLE_ITEM",
                command.operation_id, null, null, now))
            val id = addSettlement(parent, BillType.REIMBURSEMENT, SettlementDraft(command.occurredAtMs, item.amountMinor,
                account.id, item.accountAmountMinor, item.rate, item.rateSource), operation, command.operation_id, now)
            operations.complete_operation(operation, "BILL", id)
            refresh(parent.id, now)
            id
        }
        fault(TransactionPoint.AFTER_BUSINESS)
        cash.applyChanges(command.operation_id, listOf(account.id to items.fold(0L) { sum, item -> R.add(sum, item.accountAmountMinor) }),
            "BILL_SETTLE", now)
        return OperationResult("BILL", ids.first())
    }

    /** Writes a refund or reimbursement of [parent] and its cash entry; the caller moves the balance. */
    private suspend fun addSettlement(parent: BillEntryEntity, type: BillType, draft: SettlementDraft, operation: String,
        batch: String?, now: Long): Long {
        if (type == BillType.REIMBURSEMENT && (!parent.reimbursable || parent.reimburse_state == ReimburseState.WAIVED.name))
            throw DomainException(ErrorCode.FORMAT)
        R.check_nonnegative(draft.amountMinor, positive = true)
        // A refund gives back only what is left of what was paid. A reimbursement may go beyond it: a coupon the bill
        // does not record can leave the full price paid back.
        if (type == BillType.REFUND) {
            val left = parent.amount_minor - parent.discount_minor - dao.children(parent.id).sumOf { it.amount_minor }
            if (draft.amountMinor > left) throw DomainException(ErrorCode.SETTLEMENT_LIMIT)
        }
        val account = account(draft.cashAccountId)
        val currency = cash.currency(parent.currency_code)
        val accountCurrency = cash.currency(account.currency_code)
        val (rate, source) = checkedRate(draft.amountMinor, currency, draft.accountAmountMinor, accountCurrency, draft.rate, draft.rateSource)
        val id = dao.insertBill(BillEntryEntity(operation_id = operation, type = type.name, occurred_at_ms = draft.occurredAtMs,
            amount_minor = draft.amountMinor, currency_code = currency.code, discount_minor = 0, cash_account_id = account.id,
            account_currency_code = accountCurrency.code, account_amount_minor = draft.accountAmountMinor, rate = rate,
            rate_source = source.name, transfer_kind = null, to_cash_account_id = null, to_currency_code = null,
            to_amount_minor = null, fee_minor = 0, counterparty = "", category_id = parent.category_id,
            sub_category_id = parent.sub_category_id, count_in_stats = parent.count_in_stats, reimbursable = false,
            reimburse_state = ReimburseState.NONE.name, parent_id = parent.id, batch_id = batch, note = BillRules.note(draft.note),
            revision = 1, is_deleted = false, created_at_ms = now, updated_at_ms = now))
        cash.entry(operation, account.id, CashSource.BILL.name, id, draft.accountAmountMinor, draft.occurredAtMs, now)
        return id
    }

    private suspend fun waive(command: WaiveReimbursement, now: Long): OperationResult {
        val bill = expense(command.billId, command.expectedRevision)
        val children = dao.children(bill.id)
        val refunded = children.filter { it.type == BillType.REFUND.name }.sumOf { it.amount_minor }
        val reimbursed = children.filter { it.type == BillType.REIMBURSEMENT.name }.sumOf { it.amount_minor }
        val before = ReimburseState.valueOf(bill.reimburse_state)
        // Only something still owed can be given up, and only a waiver taken back.
        if (!bill.reimbursable || (command.waived && before !in setOf(ReimburseState.PENDING, ReimburseState.PARTIAL)) ||
            (!command.waived && before != ReimburseState.WAIVED)) throw DomainException(ErrorCode.FORMAT)
        val state = BillSettlement.state(true, command.waived, bill.amount_minor - bill.discount_minor, refunded, reimbursed)
        if (dao.updateBill(bill.copy(reimburse_state = state.name, revision = R.add(bill.revision, 1), updated_at_ms = now)) != 1)
            throw DomainException(ErrorCode.STALE_RECORD)
        return OperationResult("BILL", bill.id)
    }

    /** Works [parentId]'s state out again from what came back for it, as one more revision of it. */
    private suspend fun refresh(parentId: Long, now: Long) {
        val parent = dao.bill(parentId) ?: throw DomainException(ErrorCode.NOT_FOUND)
        if (parent.is_deleted) return
        val children = dao.children(parentId)
        val state = BillSettlement.state(parent.reimbursable, parent.reimburse_state == ReimburseState.WAIVED.name,
            parent.amount_minor - parent.discount_minor,
            children.filter { it.type == BillType.REFUND.name }.sumOf { it.amount_minor },
            children.filter { it.type == BillType.REIMBURSEMENT.name }.sumOf { it.amount_minor })
        if (dao.updateBill(parent.copy(reimburse_state = state.name, revision = R.add(parent.revision, 1), updated_at_ms = now)) != 1)
            throw DomainException(ErrorCode.STALE_RECORD)
    }

    /** An expense still in place, as last read at [revision]. */
    private suspend fun expense(id: Long, revision: Long): BillEntryEntity =
        current(id, revision).also { if (it.type != BillType.EXPENSE.name) throw DomainException(ErrorCode.FORMAT) }

    /**
     * Deletes [bill] with its refunds and reimbursements, and moves their accounts back by what they moved them.
     * The caller has checked [bill] is the row it read.
     */
    private suspend fun remove(bill: BillEntryEntity, operation: String, now: Long, released: MutableSet<String>) {
        val rows = listOf(bill) + dao.children(bill.id)
        dropImages(bill.id, released)
        tags.drop(bill.id)
        rows.forEach { row ->
            if (dao.updateBill(row.copy(is_deleted = true, revision = R.add(row.revision, 1), updated_at_ms = now)) != 1) {
                throw DomainException(ErrorCode.STALE_RECORD)
            }
        }
        fault(TransactionPoint.AFTER_BUSINESS)
        val live = rows.flatMap { row -> dao.legs(row.id).filter { !it.is_deleted } }
        live.forEach { leg ->
            if (dao.updateLeg(leg.id, leg.revision, leg.delta_minor, leg.occurred_at_ms, true, now) != 1) {
                throw DomainException(ErrorCode.STALE_RECORD)
            }
        }
        cash.applyChanges(operation, live.map { it.cash_account_id to -it.delta_minor }, "BILL_DELETE", now)
    }

    /**
     * Deletes [bill] with its refunds and reimbursements but leaves balances as they are: their cash entries stay,
     * as BILL_REMOVED noted [note]. Only deleting a bill on its own moves its accounts back.
     */
    private suspend fun retire(bill: BillEntryEntity, note: String, now: Long, released: MutableSet<String>) {
        val rows = listOf(bill) + dao.children(bill.id)
        dropImages(bill.id, released)
        tags.drop(bill.id)
        rows.forEach { row ->
            if (dao.updateBill(row.copy(is_deleted = true, revision = R.add(row.revision, 1), updated_at_ms = now)) != 1) {
                throw DomainException(ErrorCode.STALE_RECORD)
            }
            dao.legs(row.id).forEach { leg ->
                // An entry deleted before has no money in the balance; it simply goes.
                if (leg.is_deleted) dao.deleteLeg(leg.id)
                else if (dao.retireLeg(leg.id, leg.revision, note, now) != 1) throw DomainException(ErrorCode.STALE_RECORD)
            }
        }
    }

    /**
     * Puts [wanted] on bill [billId] in that order. A picture the bill already holds keeps its figures; a new one must
     * be stored here, and its figures are read from the file. Pictures the bill no longer holds go to [released].
     */
    private suspend fun writeImages(billId: Long, wanted: List<BillImage>, now: Long, released: MutableSet<String>) {
        if (wanted.size > BillImageRules.MAX_PER_BILL || wanted.map { it.key }.toSet().size != wanted.size ||
            wanted.any { !BillImageRules.validKey(it.key) }) throw DomainException(ErrorCode.FORMAT)
        val existing = dao.attachments(billId)
        if (existing.map { it.image_key } == wanted.map { it.key }) return
        val held = existing.associateBy { it.image_key }
        val rows = wanted.mapIndexed { index, image ->
            held[image.key]?.let { return@mapIndexed it.copy(id = 0, sort_order = index.toLong()) }
            val stored = describeImage?.let { describe -> describe(image.key) ?: throw DomainException(ErrorCode.FORMAT) }
                ?: image.takeIf(BillImageRules::valid) ?: throw DomainException(ErrorCode.FORMAT)
            BillAttachmentEntity(bill_id = billId, image_key = stored.key, byte_size = stored.byteSize,
                width = stored.width.toLong(), height = stored.height.toLong(), sort_order = index.toLong(), created_at_ms = now)
        }
        dao.deleteAttachments(billId)
        if (rows.isNotEmpty()) dao.insertAttachments(rows)
        released += existing.map { it.image_key }.filter { key -> wanted.none { it.key == key } }
    }

    /** A deleted bill holds no pictures; refunds and reimbursements never have any. */
    private suspend fun dropImages(billId: Long, released: MutableSet<String>) {
        val held = dao.attachments(billId)
        if (held.isEmpty()) return
        dao.deleteAttachments(billId)
        released += held.map { it.image_key }
    }

    /** A bill that can be edited: refunds and reimbursements are only added and undone, never edited. */
    private suspend fun active(id: Long, expectedRevision: Long): BillEntryEntity =
        current(id, expectedRevision).also { if (it.type !in EDITABLE) throw DomainException(ErrorCode.SOURCE_RECORD) }

    private suspend fun current(id: Long, expectedRevision: Long): BillEntryEntity {
        val bill = dao.bill(id) ?: throw DomainException(ErrorCode.NOT_FOUND)
        if (bill.is_deleted || bill.revision != expectedRevision) throw DomainException(ErrorCode.STALE_RECORD)
        return bill
    }

    private suspend fun syncLegs(billId: Long, billOperation: String, operation: String, wanted: List<Leg>,
        occurred: Long, now: Long, reason: String) {
        val existing = dao.legs(billId)
        val live = existing.filter { !it.is_deleted }
        val sameSides = live.size == wanted.size && wanted.all { leg ->
            live.count { it.source_kind == leg.kind.name && it.cash_account_id == leg.cashAccountId } == 1
        }
        if (sameSides) {
            wanted.forEach { leg ->
                val row = live.single { it.source_kind == leg.kind.name && it.cash_account_id == leg.cashAccountId }
                if (dao.updateLeg(row.id, row.revision, leg.delta, occurred, false, now) != 1) {
                    throw DomainException(ErrorCode.STALE_RECORD)
                }
            }
        } else {
            // A side moved to another sub-account or appeared or went: its old rows give way to new ones (under the
            // bill's own operation, as unique per sub-account), so a side never lingers on the wrong account.
            existing.forEach { dao.deleteLeg(it.id) }
            wanted.forEach { leg -> cash.entry(billOperation, leg.cashAccountId, leg.kind.name, billId, leg.delta, occurred, now) }
        }
        cash.applyChanges(operation, live.map { it.cash_account_id to -it.delta_minor } +
            wanted.map { it.cashAccountId to it.delta }, reason, now)
    }

    /** Checks [draft] and works out the stored row (without identity or revision) and the cash entries it needs. */
    private suspend fun resolve(draft: BillDraft): Resolved {
        val note = BillRules.note(draft.note)
        return when (draft.type) {
            BillType.EXPENSE, BillType.INCOME -> resolveSpending(draft, note)
            BillType.TRANSFER -> resolveTransfer(draft, note)
            BillType.REFUND, BillType.REIMBURSEMENT -> throw DomainException(ErrorCode.FORMAT)
        }
    }

    private suspend fun resolveSpending(draft: BillDraft, note: String): Resolved {
        if (draft.transferKind != null || draft.toCashAccountId != null || draft.toAmountMinor != null ||
            draft.feeMinor != 0L) throw DomainException(ErrorCode.FORMAT)
        // Only an expense someone is to pay back has someone to name.
        if (draft.reimbursable && draft.type != BillType.EXPENSE) throw DomainException(ErrorCode.FORMAT)
        if (!draft.reimbursable && draft.counterparty.isNotBlank()) throw DomainException(ErrorCode.FORMAT)
        val counterparty = BillRules.counterparty(draft.counterparty)
        // No account: the bill is kept on its own and moves no balance.
        val account = draft.cashAccountId?.let { account(it) }
        val currency = cash.currency(draft.currencyCode)
        val accountCurrency = account?.let { cash.currency(it.currency_code) } ?: currency
        R.check_nonnegative(draft.amountMinor, positive = true)
        if (draft.discountMinor < 0 || draft.discountMinor >= draft.amountMinor) throw DomainException(ErrorCode.FORMAT)
        val paid = draft.amountMinor - draft.discountMinor
        val (rate, source) = checkedRate(paid, currency, draft.accountAmountMinor, accountCurrency, draft.rate, draft.rateSource)
        val kind = if (draft.type == BillType.EXPENSE) BillCategoryKind.EXPENSE else BillCategoryKind.INCOME
        val category = dao.category(draft.categoryId ?: throw DomainException(ErrorCode.FORMAT))
            ?: throw DomainException(ErrorCode.NOT_FOUND)
        if (category.kind != kind.name || category.parent_id != null) throw DomainException(ErrorCode.FORMAT)
        draft.subCategoryId?.let { id ->
            val sub = dao.category(id) ?: throw DomainException(ErrorCode.NOT_FOUND)
            if (sub.parent_id != category.id) throw DomainException(ErrorCode.FORMAT)
        }
        val delta = if (draft.type == BillType.EXPENSE) -draft.accountAmountMinor else draft.accountAmountMinor
        return Resolved(entity(draft, note).copy(
            currency_code = currency.code, cash_account_id = account?.id, account_currency_code = accountCurrency.code,
            rate = rate, rate_source = source.name, category_id = category.id, sub_category_id = draft.subCategoryId,
            count_in_stats = draft.countInStats, reimbursable = draft.reimbursable, counterparty = counterparty,
        ), listOfNotNull(account?.let { Leg(CashSource.BILL, it.id, delta) }))
    }

    private suspend fun resolveTransfer(draft: BillDraft, note: String): Resolved {
        if (draft.reimbursable) throw DomainException(ErrorCode.FORMAT)
        if (draft.categoryId != null || draft.subCategoryId != null || draft.discountMinor != 0L)
            throw DomainException(ErrorCode.FORMAT)
        R.check_nonnegative(draft.amountMinor, positive = true)
        if (draft.accountAmountMinor != draft.amountMinor) throw DomainException(ErrorCode.FORMAT)
        // A fee may be negative (a discount on the transfer) but never takes the whole amount out of it.
        if (draft.feeMinor <= -draft.amountMinor) throw DomainException(ErrorCode.POSITIVE)
        val counterparty = BillRules.counterparty(draft.counterparty)
        val kind = draft.transferKind ?: throw DomainException(ErrorCode.FORMAT)
        val base = entity(draft, note).copy(transfer_kind = kind.name, count_in_stats = false)
        return when (kind) {
            TransferKind.INTERNAL -> {
                if (counterparty.isNotEmpty()) throw DomainException(ErrorCode.FORMAT)
                val from = account(draft.cashAccountId ?: throw DomainException(ErrorCode.WRONG_CASH_ACCOUNT))
                val to = account(draft.toCashAccountId ?: throw DomainException(ErrorCode.WRONG_CASH_ACCOUNT))
                if (from.id == to.id) throw DomainException(ErrorCode.WRONG_CASH_ACCOUNT)
                val fromCurrency = cash.currency(from.currency_code)
                val toCurrency = cash.currency(to.currency_code)
                if (draft.currencyCode != fromCurrency.code) throw DomainException(ErrorCode.CURRENCY)
                val received = draft.toAmountMinor ?: throw DomainException(ErrorCode.FORMAT)
                val (rate, source) = checkedRate(draft.amountMinor, fromCurrency, received, toCurrency, draft.rate, draft.rateSource)
                Resolved(base.copy(currency_code = fromCurrency.code, cash_account_id = from.id,
                    account_currency_code = fromCurrency.code, rate = rate, rate_source = source.name,
                    to_cash_account_id = to.id, to_currency_code = toCurrency.code, to_amount_minor = received,
                    fee_minor = draft.feeMinor), listOf(
                    Leg(CashSource.BILL, from.id, -R.add(draft.amountMinor, draft.feeMinor)),
                    Leg(CashSource.BILL_TRANSFER_IN, to.id, received)))
            }
            TransferKind.TO_EXTERNAL -> {
                if (draft.toCashAccountId != null || draft.toAmountMinor != null) throw DomainException(ErrorCode.FORMAT)
                val from = account(draft.cashAccountId ?: throw DomainException(ErrorCode.WRONG_CASH_ACCOUNT))
                val currency = cash.currency(from.currency_code)
                if (draft.currencyCode != currency.code) throw DomainException(ErrorCode.CURRENCY)
                checkedRate(draft.amountMinor, currency, draft.amountMinor, currency, draft.rate, draft.rateSource)
                Resolved(base.copy(currency_code = currency.code, cash_account_id = from.id,
                    account_currency_code = currency.code, counterparty = counterparty, fee_minor = draft.feeMinor),
                    listOf(Leg(CashSource.BILL, from.id, -R.add(draft.amountMinor, draft.feeMinor))))
            }
            TransferKind.FROM_EXTERNAL -> {
                if (draft.cashAccountId != null || draft.feeMinor != 0L) throw DomainException(ErrorCode.FORMAT)
                val to = account(draft.toCashAccountId ?: throw DomainException(ErrorCode.WRONG_CASH_ACCOUNT))
                val currency = cash.currency(to.currency_code)
                if (draft.currencyCode != currency.code || draft.toAmountMinor != draft.amountMinor)
                    throw DomainException(ErrorCode.FORMAT)
                checkedRate(draft.amountMinor, currency, draft.amountMinor, currency, draft.rate, draft.rateSource)
                Resolved(base.copy(currency_code = currency.code, account_currency_code = currency.code,
                    to_cash_account_id = to.id, to_currency_code = currency.code, to_amount_minor = draft.amountMinor,
                    counterparty = counterparty), listOf(Leg(CashSource.BILL_TRANSFER_IN, to.id, draft.amountMinor)))
            }
        }
    }

    /**
     * The stored rate text and source for turning [fromMinor] of [from] into [toMinor] of [to]: 1 and SAME for one
     * currency; otherwise [toMinor] must be [fromMinor] at [rate] rounded half up, or, for a rate worked out from
     * the amount actually moved, [rate] must be that amount's rate.
     */
    private fun checkedRate(fromMinor: Long, from: Currency, toMinor: Long, to: Currency, rate: BigDecimal,
        source: BillRateSource): Pair<String, BillRateSource> {
        R.check_nonnegative(toMinor, positive = true)
        if (from == to) {
            if (rate.compareTo(BigDecimal.ONE) != 0 || toMinor != fromMinor) throw DomainException(ErrorCode.FORMAT)
            return "1" to BillRateSource.SAME
        }
        if (rate.signum() <= 0) throw DomainException(ErrorCode.POSITIVE)
        if (rate.stripTrailingZeros().scale() > BillRules.RATE_SCALE) throw DomainException(ErrorCode.PRECISION)
        if (rate.precision() > 40) throw DomainException(ErrorCode.OVERFLOW)
        when (source) {
            BillRateSource.SAME -> throw DomainException(ErrorCode.FORMAT)
            BillRateSource.DERIVED ->
                if (BillRules.derivedRate(fromMinor, from, toMinor, to).compareTo(rate) != 0) throw DomainException(ErrorCode.FORMAT)
            else -> if (BillRules.convert(fromMinor, from, to, rate) != toMinor) throw DomainException(ErrorCode.FORMAT)
        }
        return rate.stripTrailingZeros().toPlainString() to source
    }

    private suspend fun account(id: Long) = db.cash().cashAccount(id) ?: throw DomainException(ErrorCode.WRONG_CASH_ACCOUNT)

    /** The fields every bill type shares; the rest are filled in by type. */
    private fun entity(draft: BillDraft, note: String) = BillEntryEntity(
        operation_id = "", type = draft.type.name, occurred_at_ms = draft.occurredAtMs, amount_minor = draft.amountMinor,
        currency_code = draft.currencyCode, discount_minor = draft.discountMinor, cash_account_id = null,
        account_currency_code = draft.currencyCode, account_amount_minor = draft.accountAmountMinor, rate = "1",
        rate_source = BillRateSource.SAME.name, transfer_kind = null, to_cash_account_id = null, to_currency_code = null,
        to_amount_minor = null, fee_minor = 0, counterparty = "", category_id = null, sub_category_id = null,
        count_in_stats = draft.countInStats, reimbursable = false, reimburse_state = ReimburseState.NONE.name,
        parent_id = null, batch_id = null, note = note, revision = 1, is_deleted = false, created_at_ms = 0,
        updated_at_ms = 0)

    // Categories

    private suspend fun saveCategory(command: SaveBillCategory, now: Long): OperationResult {
        if (command.colorKey !in BillColors.keys || !ICON_KEY.matches(command.iconKey)) throw DomainException(ErrorCode.FORMAT)
        command.parentId?.let { parentId ->
            val parent = dao.category(parentId) ?: throw DomainException(ErrorCode.NOT_FOUND)
            if (parent.kind != command.kind.name || parent.parent_id != null) throw DomainException(ErrorCode.FORMAT)
        }
        val old = command.categoryId?.let { id ->
            dao.category(id)?.takeIf { it.revision == command.expectedRevision } ?: throw DomainException(ErrorCode.STALE_RECORD)
        }
        if (old == null) {
            if (command.categoryId != null || command.expectedRevision != null) throw DomainException(ErrorCode.FORMAT)
            val name = BillRules.categoryName(command.name ?: throw DomainException(ErrorCode.NAME))
            val id = dao.insertCategory(BillCategoryEntity(kind = command.kind.name, parent_id = command.parentId,
                builtin_key = null, custom_name = name, icon_key = command.iconKey, color_key = command.colorKey,
                sort_order = dao.nextSortOrder(command.kind.name, command.parentId), hidden = false,
                last_cash_account_id = null, revision = 1, created_at_ms = now, updated_at_ms = now))
            return OperationResult("BILL_CATEGORY", id)
        }
        if (old.kind != command.kind.name || old.parent_id != command.parentId) throw DomainException(ErrorCode.FORMAT)
        val name = when {
            command.name != null -> BillRules.categoryName(command.name!!)
            old.builtin_key != null -> null
            else -> throw DomainException(ErrorCode.NAME)
        }
        if (dao.updateCategory(old.copy(custom_name = name, icon_key = command.iconKey, color_key = command.colorKey,
                revision = R.add(old.revision, 1), updated_at_ms = now)) != 1) throw DomainException(ErrorCode.STALE_RECORD)
        return OperationResult("BILL_CATEGORY", old.id)
    }

    private suspend fun setHidden(command: SetBillCategoryHidden, now: Long): OperationResult {
        val old = dao.category(command.categoryId)?.takeIf { it.revision == command.expectedRevision }
            ?: throw DomainException(ErrorCode.STALE_RECORD)
        if (dao.updateCategory(old.copy(hidden = command.hidden, revision = R.add(old.revision, 1), updated_at_ms = now)) != 1)
            throw DomainException(ErrorCode.STALE_RECORD)
        return OperationResult("BILL_CATEGORY", old.id)
    }

    private suspend fun reorder(command: ReorderBillCategories, now: Long): OperationResult {
        val siblings = dao.siblings(command.kind.name, command.parentId)
        if (command.orderedIds.size != siblings.size || command.orderedIds.toSet() != siblings.map { it.id }.toSet())
            throw DomainException(ErrorCode.STALE_RECORD)
        command.orderedIds.forEachIndexed { index, id ->
            if (siblings.single { it.id == id }.sort_order != index.toLong()) dao.setCategoryOrder(id, index.toLong(), now)
        }
        return OperationResult("BILL_CATEGORY", command.parentId ?: command.orderedIds.firstOrNull() ?: 0)
    }

    private suspend fun deleteCategory(command: DeleteBillCategory, now: Long, released: MutableSet<String>): OperationResult {
        val old = dao.category(command.categoryId)?.takeIf { it.revision == command.expectedRevision }
            ?: throw DomainException(ErrorCode.STALE_RECORD)
        if (old.builtin_key in BillCategoryPresets.PROTECTED) throw DomainException(ErrorCode.CATEGORY_PROTECTED)
        // Hidden subcategories count: they still hold bills and would otherwise be left without a parent.
        if (old.parent_id == null && dao.siblings(old.kind, old.id).isNotEmpty())
            throw DomainException(ErrorCode.CATEGORY_HAS_SUBCATEGORIES)
        val column = if (old.parent_id == null) "category_id" else "sub_category_id"
        val sql = db.openHelper.writableDatabase
        val bills = dao.billsOnCategory(old.id)
        val recurringCount = db.recurring().categoryUsage(old.id)
        val activeRecurringCount = db.recurring().activeCategoryUsage(old.id)
        var targetCategoryId: Long? = null
        var targetSubId: Long? = null
        when {
            command.deleteBills -> {
                if (command.moveToCategoryId != null) throw DomainException(ErrorCode.FORMAT)
                val title = BillRules.note(command.billTitle)
                bills.forEach { retire(it, it.note.ifBlank { title }, now, released) }
            }
            bills.isNotEmpty() || activeRecurringCount > 0 -> {
                val target = dao.category(command.moveToCategoryId ?: throw DomainException(ErrorCode.FORMAT))
                    ?: throw DomainException(ErrorCode.NOT_FOUND)
                if (target.kind != old.kind || target.id == old.id) throw DomainException(ErrorCode.FORMAT)
                val (category, sub) = if (target.parent_id == null) target.id to null else target.parent_id to target.id
                targetCategoryId = category
                targetSubId = sub
                if (bills.isNotEmpty()) {
                    // Refunds and reimbursements carry their bill's category, so they move with it.
                    sql.execSQL("""UPDATE bill_entries SET category_id=?,sub_category_id=?,revision=revision+1,updated_at_ms=?
                        WHERE is_deleted=0 AND $column=?""", arrayOf(category, sub, now, old.id))
                }
            }
            command.moveToCategoryId != null -> throw DomainException(ErrorCode.FORMAT)
        }
        if (recurringCount > 0) {
            val useFallback = command.deleteBills || targetCategoryId == null
            RecurringBillCommandHandler.onCategoryDeleted(
                db = db,
                oldCategoryId = old.id,
                oldKind = old.kind,
                deleteBills = useFallback,
                targetCategoryId = targetCategoryId,
                targetSubId = targetSubId,
                now = now,
            )
        }
        // Bills deleted before still name the category; they are filed under the kind's catch-all, which always stays.
        if (dao.categoryReferences(old.id) > 0) {
            val (top, sub) = BillCategoryPresets.fallback(BillCategoryKind.valueOf(old.kind))
            val topId = dao.presetId(top) ?: throw DomainException(ErrorCode.NOT_FOUND)
            val subId = sub?.let { dao.presetId(it) ?: throw DomainException(ErrorCode.NOT_FOUND) }
            sql.execSQL("UPDATE bill_entries SET category_id=?,sub_category_id=? WHERE is_deleted=1 AND $column=?",
                arrayOf(topId, subId, old.id))
        }
        if (dao.deleteCategory(old.id) != 1) throw DomainException(ErrorCode.STALE_RECORD)
        // Close the gap the category leaves among its siblings.
        dao.siblings(old.kind, old.parent_id).forEachIndexed { index, row ->
            if (row.sort_order != index.toLong()) dao.setCategoryOrder(row.id, index.toLong(), now)
        }
        return OperationResult("BILL_CATEGORY", old.id)
    }

    private suspend fun saveFavorites(command: SaveBillFavorites): OperationResult {
        val ids = command.orderedCashAccountIds
        if (ids.size != ids.toSet().size) throw DomainException(ErrorCode.FORMAT)
        ids.forEach { account(it) }
        dao.clearFavorites()
        ids.forEachIndexed { index, id -> dao.setFavorite(id, index.toLong()) }
        return OperationResult("BALANCE_ACCOUNT", ids.firstOrNull() ?: 0)
    }

    private companion object {
        val EDITABLE = setOf(BillType.EXPENSE.name, BillType.INCOME.name, BillType.TRANSFER.name)
        val ICON_KEY = Regex("[a-z0-9][a-z0-9-]{0,47}")
    }
}

/** A bill's sides as cash entries, for checks outside the handler. */
internal fun CashEntryEntity.isBillLeg(): Boolean =
    source_kind == CashSource.BILL.name || source_kind == CashSource.BILL_TRANSFER_IN.name
