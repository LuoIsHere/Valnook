package dev.valnook.data.transaction

import dev.valnook.data.database.CreditAccountProfileEntity
import dev.valnook.data.database.ValnookDatabase
import dev.valnook.domain.calculation.CreditLimitRatio
import dev.valnook.domain.model.*
import dev.valnook.domain.repository.*
import java.security.SecureRandom
import java.time.Clock
import java.util.UUID

/** Called only inside the financial command transaction, including preview and validation. */
internal class AccountDeletionHandler(private val db: ValnookDatabase, private val clock: Clock,
    private val fault: (TransactionPoint) -> Unit) {
    private data class Pending(val preview: AccountDeletionPreview, val generation: Long, val expires: Long)
    private val pending = linkedMapOf<String, Pending>()
    private val random = SecureRandom()
    private val deletions = db.accountDeletion()

    suspend fun preview(accountId: Long, cashId: Long?): AccountDeletionPreview {
        val parent = db.accounts().account(accountId) ?: throw DomainException(ErrorCode.NOT_FOUND)
        val cash = cashId?.let { db.cash().cashAccount(it)?.takeIf { it.savings_account_id == accountId }
            ?: throw DomainException(ErrorCode.NOT_FOUND) }
        val transfers = releasedCards(if (cashId == null) db.cash().accountIds(accountId) else listOf(cashId))
            .map { it.second }
        val cashIds = if (cashId == null) db.cash().accountIds(accountId) else listOf(cashId)
        val value = AccountDeletionPreview(UUID.randomUUID().toString(),
            random.nextInt(1_000_000).toString().padStart(6, '0'), accountId, cashId,
            cash?.name ?: parent.name, cash?.revision ?: parent.revision, cash?.currency_code, cash?.balance_minor,
            if (cashId == null) deletions.subAccountCount(accountId) else 1,
            if (cashId == null) deletions.accountEntryCount(accountId) else deletions.subAccountEntryCount(cashId),
            if (cashId == null) deletions.accountDepositCount(accountId) else deletions.subAccountDepositCount(cashId),
            if (cashId == null) deletions.accountTradeCount(accountId) else deletions.subAccountTradeCount(cashId), transfers,
            keptBills(cashIds),
            affectedRecurringCount(cashIds),
            affectedRecurringNames(cashIds))
        pending.entries.removeAll { it.value.expires <= clock.millis() }
        while (pending.size >= 32) pending.remove(pending.keys.first())
        pending[value.ticket] = Pending(value, db.audit().generation(), clock.millis() + 300_000)
        return value
    }

    fun cancel(ticket: String) { pending.remove(ticket) }

    suspend fun validate(accountId: Long, cashId: Long?, revision: Long, confirmation: DeletionConfirmation?) {
        val c = confirmation ?: throw DomainException(ErrorCode.FORMAT)
        val p = pending[c.ticket] ?: throw DomainException(ErrorCode.STALE_RECORD)
        if (p.preview.code != c.code) throw DomainException(ErrorCode.FORMAT)
        if (p.preview.accountId != accountId || p.preview.balanceAccountId != cashId ||
            p.preview.revision != revision || p.expires <= clock.millis() || p.generation != db.audit().generation())
            throw DomainException(ErrorCode.STALE_RECORD)
    }

    suspend fun deleteCash(command: DeleteBalanceAccount, now: Long): OperationResult {
        val id = command.balanceAccountId
        val row = db.cash().cashAccount(id)?.takeIf { it.savings_account_id == command.accountId }
            ?: throw DomainException(ErrorCode.NOT_FOUND)
        if (row.revision != command.expectedRevision) throw DomainException(ErrorCode.STALE_BALANCE)
        keepBills(listOf(id), now)
        pauseAndUnlinkRecurring(listOf(id), now)
        releaseCards(listOf(id), now)
        deletions.touchPositionsTradedFrom(id, now)
        deletions.unlinkTrades(id, now)
        deletions.unlinkDepositOpenings(id, now)
        deletions.unlinkDepositClosings(id, now)
        deletions.deleteSubAccountEntries(id)
        deletions.deleteSubAccountMovements(id)
        deletions.deleteSubAccountBaselineItems(id)
        db.wallet().unbind(id, now)
        db.credit().delete(id)
        deletions.deleteSubAccount(id)
        deletions.deleteSubAccountDemoLabels(id)
        deletions.touchAccount(command.accountId, now)
        fault(TransactionPoint.AFTER_BUSINESS)
        // Spent once used, as for instruments: a code never serves a second deletion.
        command.confirmation?.let { pending.remove(it.ticket) }
        return OperationResult("BALANCE_ACCOUNT", id)
    }

    suspend fun deleteAccount(command: DeleteAccount): OperationResult {
        val id = command.accountId
        val parent = db.accounts().account(id) ?: throw DomainException(ErrorCode.NOT_FOUND)
        if (parent.revision != command.expectedRevision) throw DomainException(ErrorCode.STALE_RECORD)
        val cashIds = db.cash().accountIds(id)
        val now = clock.millis()
        keepBills(cashIds, now)
        pauseAndUnlinkRecurring(cashIds, now)
        // Before its profiles go: a card elsewhere sharing one of their limits would otherwise block the deletion.
        releaseCards(cashIds, now)
        // Keep global instrument/type/price events and events shared with other accounts.
        deletions.deleteAccountEvents(id)
        deletions.deleteAccountEventLinks(id)
        deletions.deleteAccountBaselineItems(id)
        deletions.deleteAccountEntries(id)
        deletions.deleteAccountMovements(id)
        deletions.deleteAccountTrades(id)
        deletions.deleteAccountDeposits(id)
        deletions.deleteAccountPositions(id)
        deletions.deleteAccountCreditProfiles(id)
        deletions.deleteSubAccountDemoLabelsOf(id)
        val unbindNow = clock.millis()
        db.cash().accountIds(id).forEach { db.wallet().unbind(it, unbindNow) }
        db.wallet().unbindAccount(id, unbindNow)
        deletions.deleteSubAccountsOf(id)
        deletions.deleteAccountDemoLabels(id)
        deletions.deleteAccount(id)
        if (parent.icon_type == "IMAGE") deletions.deleteIconImageIfUnused(parent.icon_value)
        // Operation receipts contain only IDs/digests and must remain to prevent old requests replaying.
        fault(TransactionPoint.AFTER_BUSINESS)
        pending.remove(command.confirmation.ticket)
        return OperationResult("ACCOUNT", id)
    }

    /**
     * Cards that share the limit of one of [cashIds] and are not deleted with them, in any main account, each with
     * what it keeps on its own: the source's limit in the same currency, or the source's limit over its ratio, rounded
     * down, in another.
     */
    private suspend fun releasedCards(cashIds: List<Long>): List<Pair<CreditAccountProfileEntity, CreditLimitTransfer>> =
        cashIds.flatMap { sourceId ->
            val dependents = db.credit().dependents(sourceId).filter { it.account_id !in cashIds }
            if (dependents.isEmpty()) return@flatMap emptyList()
            val source = requireNotNull(db.cash().cashAccount(sourceId))
            val sourceLimit = requireNotNull(db.credit().profile(sourceId)?.credit_limit_minor)
            dependents.map { dependent ->
                val card = requireNotNull(db.cash().cashAccount(dependent.account_id))
                val limit = CreditLimitRatio.limitFor(sourceLimit, Currency.of(source.currency_code),
                    Currency.of(card.currency_code), dependent.limit_ratio_e8)
                // A card in another main account is named with it, as the limit source picker shows it.
                val name = if (card.savings_account_id == source.savings_account_id) card.name else
                    listOf(db.accounts().account(card.savings_account_id)?.name.orEmpty(), card.name)
                        .filter { it.isNotBlank() }.joinToString(" · ")
                dependent to CreditLimitTransfer(name, card.currency_code, limit)
            }
        }

    /** Gives every card of [releasedCards] its own limit; its debt stays as it is. */
    private suspend fun releaseCards(cashIds: List<Long>, now: Long) {
        releasedCards(cashIds).forEach { (dependent, transfer) ->
            db.credit().upsert(dependent.copy(limit_source_account_id = null, credit_limit_minor = transfer.limitMinor,
                limit_ratio_e8 = null, temp_limit_delta_minor = null, temp_limit_end_epoch_day = null))
            deletions.touchSubAccount(dependent.account_id, now)
        }
    }

    /** Bills on [cashIds] that stay after they are deleted: all but transfers with no side of the user's left. */
    private suspend fun keptBills(cashIds: List<Long>): Int = if (cashIds.isEmpty()) 0 else
        db.bills().billsOnAccounts(cashIds).count { bill ->
            !bill.is_deleted && !(bill.type == BillType.TRANSFER.name &&
                listOfNotNull(bill.cash_account_id, bill.to_cash_account_id).all { it in cashIds })
        }

    /**
     * Bills are spending history, so they outlive the sub-accounts [cashIds]: an expense or income shows its account
     * as deleted, a transfer with one side there becomes a transfer to or from an outside account named after it, and a
     * transfer left with no side of the user's is deleted. Their cash entries go with the accounts.
     */
    private suspend fun keepBills(cashIds: List<Long>, now: Long) {
        if (cashIds.isEmpty()) return
        val bills = db.bills()
        val names = cashIds.associateWith { cashId ->
            val cash = requireNotNull(db.cash().cashAccount(cashId))
            val account = db.accounts().account(cash.savings_account_id)?.name.orEmpty()
            listOf(account, cash.name).filter { it.isNotBlank() }.distinct().joinToString(" · ")
                .let { BillRules.counterpartyOrTruncated(it) }
        }
        bills.billsOnAccounts(cashIds).forEach { bill ->
            val fromGone = bill.cash_account_id in cashIds
            val toGone = bill.to_cash_account_id in cashIds
            var next = bill.copy(revision = bill.revision + 1, updated_at_ms = now)
            next = if (bill.type != BillType.TRANSFER.name) next.copy(cash_account_id = null, account_deleted = true)
            else when {
                // Nothing of the user's is left on either side.
                (fromGone || bill.cash_account_id == null) && (toGone || bill.to_cash_account_id == null) ->
                    next.copy(cash_account_id = null, to_cash_account_id = null, is_deleted = true)
                fromGone -> next.copy(cash_account_id = null, transfer_kind = TransferKind.FROM_EXTERNAL.name,
                    counterparty = names.getValue(requireNotNull(bill.cash_account_id)),
                    currency_code = requireNotNull(bill.to_currency_code), account_currency_code = bill.to_currency_code,
                    amount_minor = requireNotNull(bill.to_amount_minor), account_amount_minor = bill.to_amount_minor,
                    rate = "1", rate_source = BillRateSource.SAME.name, fee_minor = 0)
                else -> next.copy(to_cash_account_id = null, to_currency_code = null, to_amount_minor = null,
                    transfer_kind = TransferKind.TO_EXTERNAL.name,
                    counterparty = names.getValue(requireNotNull(bill.to_cash_account_id)),
                    rate = "1", rate_source = BillRateSource.SAME.name)
            }
            check(bills.updateBill(next) == 1)
            // A deleted bill has no tags.
            if (next.is_deleted) bills.deleteTagLinks(bill.id)
        }
        bills.forgetAccounts(cashIds)
    }

    private suspend fun affectedRecurringCount(cashIds: List<Long>): Int = if (cashIds.isEmpty()) 0 else
        db.recurring().onAccounts(cashIds).count { it.state != RecurringState.ENDED.name }

    private suspend fun affectedRecurringNames(cashIds: List<Long>): List<String> = if (cashIds.isEmpty()) emptyList() else
        db.recurring().onAccounts(cashIds)
            .filter { it.state != RecurringState.ENDED.name }
            .sortedWith(compareBy({ it.name }, { it.id }))
            .take(3)
            .map { it.name }

    /**
     * Unlinks deleted sub-accounts from all recurring bills (including ENDED, to satisfy FK RESTRICT).
     * Only ACTIVE and PAUSED items switch to PAUSED / ACCOUNT_DELETED.
     */
    private suspend fun pauseAndUnlinkRecurring(cashIds: List<Long>, now: Long) {
        if (cashIds.isEmpty()) return
        val recurring = db.recurring()
        recurring.onAccounts(cashIds).forEach { row ->
            val fromGone = row.cash_account_id in cashIds
            val toGone = row.to_cash_account_id in cashIds
            val ended = row.state == RecurringState.ENDED.name
            val next = row.copy(
                cash_account_id = if (fromGone) null else row.cash_account_id,
                to_cash_account_id = if (toGone) null else row.to_cash_account_id,
                state = if (ended) row.state else RecurringState.PAUSED.name,
                pause_reason = if (ended) null else RecurringPauseReason.ACCOUNT_DELETED.name,
                last_error = null,
                revision = row.revision + 1,
                updated_at_ms = now,
            )
            check(recurring.update(next) == 1)
        }
    }
}
