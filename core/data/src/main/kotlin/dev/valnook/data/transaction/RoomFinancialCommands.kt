package dev.valnook.data.transaction

import androidx.room.withTransaction
import dev.valnook.data.audit.AuditRecorder
import dev.valnook.data.database.*
import dev.valnook.domain.model.*
import dev.valnook.domain.repository.*
import java.time.Clock
import java.util.UUID

enum class TransactionPoint { AFTER_BUSINESS, AFTER_COST, AFTER_CASH, BEFORE_RECEIPT }

/** All handlers run inside this single transaction. Fault hooks are no-op in production. */
class RoomFinancialCommands(private val db: ValnookDatabase, private val clock: Clock,
    /** The bill picture files; pictures bills stop holding are deleted from it once a command is in. */
    private val images: dev.valnook.data.image.BillImageStore? = null,
    private val fault: (TransactionPoint) -> Unit = {}) : FinancialCommands {
    private val cash = CashWriter(db, fault)
    private val accounts = AccountCommandHandler(db, cash, fault)
    private val deposits = DepositCommandHandler(db, cash, clock, fault)
    private val instruments = InstrumentCommandHandler(db, cash, fault)
    private val positions = PositionCommandHandler(db, cash, fault)
    private val instrumentDeletion = InstrumentDeletionHandler(db, clock, fault)
    private val types = AssetTypeWriter(db.instruments())
    private val groups = AccountGroupCommandHandler(db)
    private val audit = AuditRecorder(db, clock)
    private val deletion = AccountDeletionHandler(db, clock, fault)
    private val bills = BillCommandHandler(db, cash, fault, images?.let { store -> store::describe })
    private val recurring = RecurringBillCommandHandler(db, clock, bills, fault)
    override suspend fun previewAccountDeletion(accountId: Long, balanceAccountId: Long?) =
        db.withTransaction { deletion.preview(accountId, balanceAccountId) }
    override suspend fun cancelAccountDeletion(ticket: String) = db.withTransaction { deletion.cancel(ticket) }
    override suspend fun previewInstrumentDeletion(instrumentId: Long) =
        db.withTransaction { instrumentDeletion.preview(instrumentId) }
    override suspend fun cancelInstrumentDeletion(ticket: String) = db.withTransaction { instrumentDeletion.cancel(ticket) }

    override suspend fun operationResult(operationId: String): OperationResult? = db.operations().operation(operationId)?.let {
        if (it.result_kind == null || it.result_id == null) null else OperationResult(it.result_kind, it.result_id)
    }

    override suspend fun execute(command: FinancialCommand): OperationResult = execute(command, CommandSource.MOBILE)

    override suspend fun execute(command: FinancialCommand, source: CommandSource): OperationResult {
        try { UUID.fromString(command.operation_id) } catch (_: IllegalArgumentException) { throw DomainException(ErrorCode.FORMAT) }
        val (kind, digest) = CommandFingerprint.fingerprint(command)
        // A new account photo is decoded to check it before the transaction, so other saves do not wait on it.
        (command as? SaveAccount)?.iconChange?.let { change ->
            val image = change.image
            if (change.icon.type == dev.valnook.domain.model.AccountIconType.IMAGE && image != null &&
                !AccountIconImages.valid(change.icon.value, image)) throw DomainException(ErrorCode.FORMAT)
        }
        val released = mutableSetOf<String>()
        val outcome = db.withTransaction {
            val dao = db.operations()
            val old = dao.operation(command.operation_id)
            if (old != null) {
                if (old.kind != kind || old.request_fingerprint != digest) throw DomainException(ErrorCode.OPERATION_CONFLICT)
                return@withTransaction OperationResult(requireNotNull(old.result_kind), requireNotNull(old.result_id))
            }
            when (command) {
                is DeleteBalanceAccount -> deletion.validate(command.accountId, command.balanceAccountId, command.expectedRevision, command.confirmation)
                is DeleteAccount -> deletion.validate(command.accountId, null, command.expectedRevision, command.confirmation)
                is DeleteInstrument -> instrumentDeletion.validate(command)
                else -> Unit
            }
            val now = clock.millis()
            val invalidatedDay = earliestAffectedDay(command, now)
            // Such a command leaves no event and no receipt. It needs none: doing it twice changes nothing.
            val routine = command is ApplyQuotedCloses && instruments.isRoutine(command, clock.zone)
            val auditBefore = audit.captureBefore(command)
            if (!routine) dao.insert_operation(OperationEntity(command.operation_id, kind, digest, null, null, now))
            val result = when (command) {
                is SaveAssetType -> OperationResult("ASSET_TYPE", types.save(command.typeId, command.name, now))
                is DeleteAssetType -> {
                    // Databases created without the opening callback still need somewhere to move instruments to.
                    dev.valnook.data.database.ensureDefaultAssetType(db.openHelper.writableDatabase, now)
                    OperationResult("ASSET_TYPE", types.delete(command.typeId, now))
                }
                is SaveAccount -> accounts.save(command, now)
                is DeleteBalanceAccount -> deletion.deleteCash(command, now)
                is DeleteAccount -> deletion.deleteAccount(command)
                is DeleteInstrument -> instrumentDeletion.delete(command, now)
                is SaveInstrument -> instruments.save(command, now)
                is UpdateInstrumentPrices -> instruments.updatePrices(command, now)
                is SetInstrumentQuoteLink -> instruments.setQuoteLink(command, now)
                is ApplyQuotedCloses -> instruments.applyCloses(command, clock.zone, now)
                is CreateInvestmentPosition -> positions.create(command, now)
                is SetCashBalance -> accounts.setBalance(command, now)
                is EditCashEntry -> accounts.editEntry(command, now)
                is DeleteCashEntry -> accounts.deleteEntry(command, now)
                is OpenTermDeposit -> deposits.open(command, now)
                is CloseTermDeposit -> deposits.close(command, now)
                is EditTermDeposit -> deposits.edit(command, now)
                is DeleteTermDeposit -> deposits.delete(command, now)
                is RecordInvestmentTrade -> positions.record(command, now)
                is EditInvestmentTrade -> positions.edit(command, now)
                is RecordDividend -> positions.recordDividend(command, now)
                is EditDividend -> positions.editDividend(command, now)
                is DeleteInvestmentTrade -> positions.delete(command, now)
                is AccountGroupCommand -> groups.execute(command, now)
                is BillCommand -> bills.execute(command, now, released)
                is RecurringBillCommand -> recurring.execute(command, now)
            }
            fault(TransactionPoint.BEFORE_RECEIPT)
            invalidatedDay?.let { db.statistics().invalidate(it) }
            if (routine) check(db.audit().advanceGeneration(now) == 1) else {
                dao.complete_operation(command.operation_id, result.kind, result.id)
                audit.recordCommand(command, result, auditBefore, now, source)
            }
            result
        }
        images?.release(released)
        return outcome
    }

    private suspend fun earliestAffectedDay(command: FinancialCommand, now: Long): Long? {
        fun day(milliseconds: Long): Long = java.time.Instant.ofEpochMilli(milliseconds)
            .atZone(clock.zone).toLocalDate().toEpochDay()
        val baseline = db.statistics().state()?.baseline_at_ms?.let(::day) ?: day(now)
        return when (command) {
            is UpdateInstrumentPrices -> if (command.changes.any {
                db.instruments().instrument(it.instrumentId)?.current_price_e5 != it.priceE5
            }) day(now) else null
            // A class only groups what is shown now; no history depends on it.
            is SaveAssetType, is DeleteAssetType, is CreateInvestmentPosition, is AccountGroupCommand -> null
            // Categories and favourites change no balance.
            // Bills deleted with their category leave their cash where it is.
            is SaveBillCategory, is SetBillCategoryHidden, is ReorderBillCategories, is DeleteBillCategory,
            is SaveBillFavorites, is BillTagCommand,
            is SaveRecurringBill, is SetRecurringBillState, is DeleteRecurringBill -> null
            is RunRecurringBill -> day(command.billDraft.occurredAtMs).coerceAtLeast(baseline)
            is SaveBill -> {
                val old = command.billId?.let { db.bills().bill(it) }?.occurred_at_ms?.let(::day)
                listOfNotNull(old, day(command.draft.occurredAtMs)).min().coerceAtLeast(baseline)
            }
            // An expense goes with its refunds and reimbursements, which may have arrived on other days.
            is DeleteBill -> (listOfNotNull(db.bills().bill(command.billId)?.occurred_at_ms) +
                db.bills().children(command.billId).map { it.occurred_at_ms }).minOrNull()?.let(::day)
                ?.coerceAtLeast(baseline) ?: baseline
            is SettleBill -> day(command.draft.occurredAtMs).coerceAtLeast(baseline)
            is SettleBills -> day(command.occurredAtMs).coerceAtLeast(baseline)
            // Giving up on a reimbursement moves no money.
            is WaiveReimbursement -> null
            // Closes are dated by trading day, which is the local day they are recorded under.
            is ApplyQuotedCloses -> command.closes.firstOrNull()?.epochDay
                ?.let { first -> minOf(first, command.replaceFrom ?: first).coerceAtLeast(baseline) }
            // Only a replaced code changes prices: those it brought go, from the first of them.
            is SetInstrumentQuoteLink -> InstrumentCommandHandler
                .replacedSources(db, command.instrumentId, command.link)
                .mapNotNull { db.quotes().earliestCloseOf(command.instrumentId, it.name) }
                .minOrNull()?.coerceAtLeast(baseline)
            is SaveInstrument -> {
                val old = command.instrumentId?.let { db.instruments().instrument(it) }
                if (old == null || old.current_price_e5 != command.currentPriceE5 ||
                    old.currency_code != command.currencyCode) day(now) else null
            }
            is SaveAccount -> if (command.cashChanges.any { row ->
                row.includeInAvailableCash != null && row.cashAccountId?.let { db.cash().cashAccount(it)?.include_in_available_cash } != row.includeInAvailableCash
            }) baseline else if (cashBalanceChanges(command)) day(now) else null
            // Deleting an instrument takes its value out of every day it was held.
            is DeleteBalanceAccount, is DeleteAccount, is DeleteInstrument -> baseline
            is RecordInvestmentTrade -> day(command.occurred_at_ms).coerceAtLeast(baseline)
            is RecordDividend -> day(command.occurred_at_ms).coerceAtLeast(baseline)
            is EditDividend -> {
                val old = db.trades().trade(command.trade_id)?.occurred_at_ms?.let(::day) ?: day(command.occurred_at_ms)
                minOf(old, day(command.occurred_at_ms)).coerceAtLeast(baseline)
            }
            is EditInvestmentTrade -> {
                val old = db.trades().trade(command.trade_id)?.occurred_at_ms?.let(::day) ?: day(command.occurred_at_ms)
                minOf(old, day(command.occurred_at_ms)).coerceAtLeast(baseline)
            }
            is DeleteInvestmentTrade -> (db.trades().trade(command.trade_id)?.occurred_at_ms?.let(::day)
                ?: baseline).coerceAtLeast(baseline)
            is EditCashEntry -> {
                val old = db.cash().cash_entry(command.entry_id)?.occurred_at_ms?.let(::day) ?: day(command.occurred_at_ms)
                minOf(old, day(command.occurred_at_ms)).coerceAtLeast(baseline)
            }
            is DeleteCashEntry -> (db.cash().cash_entry(command.entry_id)?.occurred_at_ms?.let(::day)
                ?: baseline).coerceAtLeast(baseline)
            is SetCashBalance, is CloseTermDeposit -> day(now)
            is OpenTermDeposit -> command.start_epoch_day.coerceAtLeast(baseline)
            is EditTermDeposit -> {
                val old = db.deposits().deposit(command.deposit_id)
                    ?: throw DomainException(ErrorCode.NOT_FOUND)
                minOf(old.start_epoch_day, command.start_epoch_day).coerceAtLeast(baseline)
            }
            // Its cash and value leave every day from the start; a settled one's payout is later than that.
            is DeleteTermDeposit -> (db.deposits().deposit(command.deposit_id)?.start_epoch_day ?: baseline)
                .coerceAtLeast(baseline)
        }
    }

    private suspend fun cashBalanceChanges(command: SaveAccount): Boolean {
        if (command.accountId == null) return command.cashChanges.isNotEmpty()
        for (row in command.cashChanges) {
            val old = row.cashAccountId?.let { db.cash().cashAccount(it) }
            if (old == null || old.balance_minor != row.balanceMinor) return true
        }
        return false
    }
}
