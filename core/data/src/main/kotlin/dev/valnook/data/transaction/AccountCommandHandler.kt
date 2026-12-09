package dev.valnook.data.transaction

import dev.valnook.data.database.AccountEntity
import dev.valnook.data.database.AccountGroupEntity
import dev.valnook.data.database.ValnookDatabase
import dev.valnook.data.database.appendAccountsToGroup
import dev.valnook.data.database.normalizeAccountOrder
import dev.valnook.data.repository.valid_name
import dev.valnook.domain.model.CashSource
import dev.valnook.domain.model.DomainException
import dev.valnook.domain.model.ErrorCode
import dev.valnook.domain.model.OperationResult
import dev.valnook.domain.money.DecimalRules as R
import dev.valnook.domain.repository.DeleteCashEntry
import dev.valnook.domain.repository.EditCashEntry
import dev.valnook.domain.repository.SaveAccount
import dev.valnook.domain.repository.SetCashBalance

internal class AccountCommandHandler(
    private val db: ValnookDatabase,
    private val cash: CashWriter,
    private val fault: (TransactionPoint) -> Unit
) {
    private val credit = CreditAccountWriter(db)

    suspend fun save(command: SaveAccount, now: Long): OperationResult {
        val accountName = valid_name(command.name)
        if (command.note.length > 2000) throw DomainException(ErrorCode.FORMAT)
        if (command.cashChanges.mapNotNull { it.cashAccountId }.distinct().size !=
            command.cashChanges.count { it.cashAccountId != null }) {
            throw DomainException(ErrorCode.OPERATION_CONFLICT)
        }
        if (command.cashChanges.any { it.displayOrder != null } &&
            command.cashChanges.map { it.displayOrder } != command.cashChanges.indices.map { it.toLong() }) {
            throw DomainException(ErrorCode.OPERATION_CONFLICT)
        }
        val oldAccount = command.accountId?.let {
            db.accounts().account(it) ?: throw DomainException(ErrorCode.NOT_FOUND)
        }
        if (oldAccount?.revision != command.expectedRevision) throw DomainException(ErrorCode.STALE_RECORD)
        if (oldAccount != null && command.cashChanges.any { it.displayOrder != null } &&
            command.cashChanges.mapNotNull { it.cashAccountId }.toSet() != db.cash().accountIds(oldAccount.id).toSet()) {
            throw DomainException(ErrorCode.STALE_RECORD)
        }
        // A group chosen on a form may have been deleted since; the default group always counts as there.
        command.groupId?.let { groupId ->
            if (groupId != AccountGroupEntity.DEFAULT_ID && db.accountGroups().group(groupId) == null)
                throw DomainException(ErrorCode.STALE_RECORD)
        }
        // A new account joins its group, the default one unless chosen; the largest order places it last there once
        // normalized.
        val accountId = oldAccount?.id ?: db.accounts().insert_account(AccountEntity(name = accountName,
            note = command.note, created_at_ms = now, updated_at_ms = now,
            display_order = db.accounts().nextDisplayOrder(),
            group_id = command.groupId ?: AccountGroupEntity.DEFAULT_ID)).also { db.normalizeAccountOrder() }

        db.accounts().setVisibility(accountId, command.showDepositSummary ?: oldAccount?.show_deposit_summary ?: true,
            command.showInvestmentSummary ?: oldAccount?.show_investment_summary ?: true)
        val validated = command.cashChanges.map { row ->
            val currency = cash.currency(row.currencyCode)
            val name = valid_name(row.name)
            if (row.note.length > 2000) throw DomainException(ErrorCode.FORMAT)
            val old = row.cashAccountId?.let {
                cash.requireCashAccount(it, accountId, currency.code)
            }
            if (old?.revision != row.expectedRevision) throw DomainException(ErrorCode.STALE_BALANCE)
            val profile = old?.let { db.credit().profile(it.id) }
            if (old != null && ((profile == null) != (row.type == dev.valnook.domain.model.BalanceAccountType.SAVINGS))) {
                throw DomainException(ErrorCode.INVALID_ACCOUNT_TYPE)
            }
            ValidatedCashChange(row, name, currency.code, old, profile)
        }

        if (oldAccount != null) {
            R.add(oldAccount.revision, 1)
            if (db.accounts().edit_account(accountId, accountName, command.note, now) != 1) {
                throw DomainException(ErrorCode.STALE_RECORD)
            }
            // Like accounts moved into a group, it goes to the end of the new one.
            command.groupId?.takeIf { it != oldAccount.group_id }?.let { groupId ->
                db.appendAccountsToGroup(groupId, listOf(accountId))
                db.normalizeAccountOrder()
            }
        }
        command.iconChange?.let { change ->
            val icon = change.icon
            when (icon.type) {
                dev.valnook.domain.model.AccountIconType.SYMBOL -> {
                    if (icon.value !in dev.valnook.domain.model.AccountSymbols.keys || change.image != null)
                        throw DomainException(ErrorCode.FORMAT)
                }
                dev.valnook.domain.model.AccountIconType.IMAGE -> {
                    val bytes = change.image ?: db.accounts().iconImage(icon.value)
                        ?: throw DomainException(ErrorCode.FORMAT)
                    // A new photo was checked before the transaction; one already stored is checked here.
                    if (change.image == null && !AccountIconImages.valid(icon.value, bytes)) throw DomainException(ErrorCode.FORMAT)
                    db.accounts().insertIconImage(dev.valnook.data.database.AccountIconImageEntity(icon.value, bytes))
                }
            }
            db.accounts().setIcon(accountId, icon.type.name, icon.value)
            // The replaced photo goes once no account shows it, as when an account is deleted; else every backup keeps it.
            val replaced = oldAccount?.takeIf { it.icon_type == "IMAGE" }?.icon_value
            if (replaced != null && (icon.type != dev.valnook.domain.model.AccountIconType.IMAGE || icon.value != replaced)) {
                db.openHelper.writableDatabase.execSQL("DELETE FROM account_icon_images WHERE id=? AND NOT EXISTS " +
                    "(SELECT 1 FROM savings_accounts WHERE icon_type='IMAGE' AND icon_value=?)", arrayOf(replaced, replaced))
            }
        }
        fault(TransactionPoint.AFTER_BUSINESS)

        validated.forEach { value ->
            val old = value.old
            if (old == null) {
                val created = cash.createAccount(command.operation_id, accountId, value.name, value.row.note,
                    value.currencyCode, value.row.balanceMinor, now)
                value.row.displayOrder?.let { db.cash().setDisplayOrder(accountId, created.id, it) }
                db.cash().setPresentation(created.id, value.row.includeInAvailableCash ?: true, value.row.showOnAccountsPage ?: true)
                credit.save(credit.validateAndBuild(created.id, value.currencyCode, value.row.type,
                    value.row.credit, existingAccount = false))
                cash.entry(command.operation_id, created.id, CashSource.CASH_SET.name, null,
                    value.row.balanceMinor, now, now)
            } else {
                value.row.displayOrder?.let { db.cash().setDisplayOrder(accountId, old.id, it) }
                val nextProfile = credit.validateAndBuild(old.id, value.currencyCode, value.row.type,
                    value.row.credit, existingAccount = true)
                val metadataChanged = old.name != value.name || old.note != value.row.note ||
                    (value.row.includeInAvailableCash != null && value.row.includeInAvailableCash != old.include_in_available_cash) ||
                    (value.row.showOnAccountsPage != null && value.row.showOnAccountsPage != old.show_on_accounts_page)
                val balanceChanged = old.balance_minor != value.row.balanceMinor
                val profileChanged = value.profile != nextProfile
                if (metadataChanged || balanceChanged || profileChanged) {
                    if (db.cash().updateCashAccount(old.id, old.revision, value.name, value.row.note,
                            value.row.balanceMinor, now) != 1) throw DomainException(ErrorCode.STALE_BALANCE)
                    db.cash().setPresentation(old.id, value.row.includeInAvailableCash ?: old.include_in_available_cash,
                        value.row.showOnAccountsPage ?: old.show_on_accounts_page)
                    credit.save(nextProfile)
                    if (balanceChanged) {
                        val delta = R.replace_contribution(value.row.balanceMinor, old.balance_minor, 0)
                        db.cash().insert_movement(dev.valnook.data.database.MovementEntity(
                            operation_id = command.operation_id, savings_account_id = accountId,
                            currency_code = old.currency_code, cash_account_id = old.id, reason = "CASH_SET",
                            delta_minor = delta, balance_before_minor = old.balance_minor,
                            balance_after_minor = value.row.balanceMinor, created_at_ms = now))
                        fault(TransactionPoint.AFTER_CASH)
                        cash.entry(command.operation_id, old.id, CashSource.CASH_SET.name, null, delta, now, now)
                    }
                }
            }
        }
        return OperationResult("ACCOUNT", accountId)
    }

    suspend fun setBalance(command: SetCashBalance, now: Long): OperationResult {
        if (command.entryNote.length > 2000) throw DomainException(ErrorCode.FORMAT)
        cash.requireAccount(command.account_id)
        val code = cash.currency(command.currency_code).code
        // Without a sub-account named, only the one of that currency may be meant; with several, say so instead of
        // quietly opening another, as linking cash does.
        val candidates = if (command.cashAccountId == null) db.cash().cashCandidates(command.account_id, code) else emptyList()
        if (candidates.size > 1) throw DomainException(ErrorCode.WRONG_CASH_ACCOUNT)
        val old = command.cashAccountId?.let { cash.requireCashAccount(it, command.account_id, code) }
            ?: candidates.singleOrNull()
        if (old == null) {
            val created = cash.createAccount(command.operation_id, command.account_id,
                command.name.ifBlank { code }, command.note, code, command.balance_minor, now)
            val entryId = cash.entry(command.operation_id, created.id, CashSource.CASH_SET.name, null,
                command.balance_minor, now, now, command.entryNote.trim())
            fault(TransactionPoint.AFTER_BUSINESS)
            return OperationResult("CASH_ENTRY", entryId)
        }
        if (old.revision != command.expected_revision) throw DomainException(ErrorCode.STALE_BALANCE)
        val delta = R.replace_contribution(command.balance_minor, old.balance_minor, 0)
        cash.change(command.operation_id, old.id, delta, "CASH_SET", now)
        val id = cash.entry(command.operation_id, old.id, CashSource.CASH_SET.name, null, delta, now, now, command.entryNote.trim())
        fault(TransactionPoint.AFTER_BUSINESS)
        return OperationResult("CASH_ENTRY", id)
    }

    suspend fun editEntry(command: EditCashEntry, now: Long): OperationResult {
        val old = db.cash().cash_entry(command.entry_id) ?: throw DomainException(ErrorCode.NOT_FOUND)
        if (old.is_deleted || old.revision != command.expected_revision) throw DomainException(ErrorCode.STALE_RECORD)
        if (old.source_kind != CashSource.CASH_SET.name) throw DomainException(ErrorCode.SOURCE_RECORD)
        if (command.note.length > 2000) throw DomainException(ErrorCode.FORMAT)
        val account = db.cash().cashAccount(old.cash_account_id) ?: throw DomainException(ErrorCode.NOT_FOUND)
        R.add(old.revision, 1)
        if (db.cash().editEntry(old.id, old.revision, account.id, account.savings_account_id,
                account.currency_code, command.delta_minor, command.occurred_at_ms, command.note.trim(), false, now) != 1) {
            throw DomainException(ErrorCode.STALE_RECORD)
        }
        fault(TransactionPoint.AFTER_BUSINESS)
        cash.change(command.operation_id, account.id,
            R.replace_contribution(0, old.delta_minor, command.delta_minor), "CASH_EDIT", now)
        return OperationResult("CASH_ENTRY", old.id)
    }

    /** Only a hand-made change; any other entry goes with its own record. Same as editing its amount to zero. */
    suspend fun deleteEntry(command: DeleteCashEntry, now: Long): OperationResult {
        val old = db.cash().cash_entry(command.entry_id) ?: throw DomainException(ErrorCode.NOT_FOUND)
        if (old.is_deleted || old.revision != command.expected_revision) throw DomainException(ErrorCode.STALE_RECORD)
        if (old.source_kind != CashSource.CASH_SET.name) throw DomainException(ErrorCode.SOURCE_RECORD)
        val account = db.cash().cashAccount(old.cash_account_id) ?: throw DomainException(ErrorCode.NOT_FOUND)
        R.add(old.revision, 1)
        if (db.cash().editEntry(old.id, old.revision, account.id, account.savings_account_id,
                account.currency_code, old.delta_minor, old.occurred_at_ms, old.note, true, now) != 1) {
            throw DomainException(ErrorCode.STALE_RECORD)
        }
        fault(TransactionPoint.AFTER_BUSINESS)
        cash.change(command.operation_id, account.id, R.replace_contribution(0, old.delta_minor, 0), "CASH_EDIT", now)
        return OperationResult("CASH_ENTRY", old.id)
    }

    private data class ValidatedCashChange(
        val row: dev.valnook.domain.repository.CashBalanceChange,
        val name: String,
        val currencyCode: String,
        val old: dev.valnook.data.database.CashEntity?,
        val profile: dev.valnook.data.database.CreditAccountProfileEntity?
    )
}
