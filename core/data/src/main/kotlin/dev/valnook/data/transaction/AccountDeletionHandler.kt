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
    private val sql get() = db.openHelper.writableDatabase

    suspend fun preview(accountId: Long, cashId: Long?): AccountDeletionPreview {
        val parent = db.accounts().account(accountId) ?: throw DomainException(ErrorCode.NOT_FOUND)
        val cash = cashId?.let { db.cash().cashAccount(it)?.takeIf { it.savings_account_id == accountId }
            ?: throw DomainException(ErrorCode.NOT_FOUND) }
        val scope = if (cashId == null) "savings_account_id" else "cash_account_id"
        val target = cashId ?: accountId
        val transfers = releasedCards(if (cashId == null) db.cash().accountIds(accountId) else listOf(cashId))
            .map { it.second }
        val value = AccountDeletionPreview(UUID.randomUUID().toString(),
            random.nextInt(1_000_000).toString().padStart(6, '0'), accountId, cashId,
            cash?.name ?: parent.name, cash?.revision ?: parent.revision, cash?.currency_code, cash?.balance_minor,
            if (cashId == null) count("SELECT COUNT(*) FROM cash_accounts WHERE savings_account_id=?", accountId) else 1,
            count("SELECT COUNT(*) FROM cash_entries WHERE $scope=? AND is_deleted=0", target),
            if (cashId == null) count("SELECT COUNT(*) FROM term_deposits WHERE savings_account_id=?", accountId)
            else count("SELECT COUNT(*) FROM term_deposits WHERE open_cash_account_id=? OR close_cash_account_id=?", cashId, cashId),
            if (cashId == null) count("SELECT COUNT(*) FROM investment_trades WHERE is_deleted=0 AND investment_id IN (SELECT id FROM investments WHERE savings_account_id=?)", accountId)
            else count("SELECT COUNT(*) FROM investment_trades WHERE cash_account_id=? AND is_deleted=0", cashId), transfers,
            keptBills(if (cashId == null) db.cash().accountIds(accountId) else listOf(cashId)))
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
        releaseCards(listOf(id), now)
        exec("UPDATE investments SET revision=revision+1,updated_at_ms=? WHERE id IN (SELECT investment_id FROM investment_trades WHERE cash_account_id=?)", now, id)
        exec("UPDATE investment_trades SET cash_account_id=NULL,cash_linked=0,revision=revision+1,updated_at_ms=? WHERE cash_account_id=?", now, id)
        exec("UPDATE term_deposits SET open_cash_account_id=NULL,open_cash_linked=0,revision=revision+1,updated_at_ms=? WHERE open_cash_account_id=?", now, id)
        exec("UPDATE term_deposits SET close_cash_account_id=NULL,close_cash_linked=0,revision=revision+1,updated_at_ms=? WHERE close_cash_account_id=?", now, id)
        exec("DELETE FROM cash_entries WHERE cash_account_id=?", id)
        exec("DELETE FROM cash_movements WHERE cash_account_id=?", id)
        exec("DELETE FROM statistics_baseline_items WHERE item_kind='CASH' AND reference_id=?", id)
        db.wallet().unbind(id,now)
        db.credit().delete(id)
        exec("DELETE FROM cash_accounts WHERE id=?", id)
        exec("DELETE FROM demo_labels WHERE entity_kind='CASH' AND entity_id=?", id)
        exec("UPDATE savings_accounts SET revision=revision+1,updated_at_ms=? WHERE id=?", now, command.accountId)
        fault(TransactionPoint.AFTER_BUSINESS)
        // Spent once used, as for instruments: a code never serves a second deletion.
        command.confirmation?.let { pending.remove(it.ticket) }
        return OperationResult("BALANCE_ACCOUNT", id)
    }

    suspend fun deleteAccount(command: DeleteAccount): OperationResult {
        val id = command.accountId
        val parent = db.accounts().account(id) ?: throw DomainException(ErrorCode.NOT_FOUND)
        if (parent.revision != command.expectedRevision) throw DomainException(ErrorCode.STALE_RECORD)
        keepBills(db.cash().accountIds(id), clock.millis())
        // Before its profiles go: a card elsewhere sharing one of their limits would otherwise block the deletion.
        releaseCards(db.cash().accountIds(id), clock.millis())
        // Keep global instrument/type/price events and events shared with other accounts.
        exec("""DELETE FROM audit_events WHERE event_id IN
            (SELECT event_id FROM audit_event_accounts WHERE account_id=?)
            AND entity_kind IN ('ACCOUNT','BALANCE_ACCOUNT','CASH_ENTRY','TERM_DEPOSIT','INVESTMENT','INVESTMENT_TRADE')
            AND NOT EXISTS (SELECT 1 FROM audit_event_accounts a WHERE a.event_id=audit_events.event_id AND a.account_id!=?)""", id, id)
        exec("DELETE FROM audit_event_accounts WHERE account_id=?", id)
        exec("DELETE FROM statistics_baseline_items WHERE account_id=?", id)
        exec("DELETE FROM cash_entries WHERE savings_account_id=?", id)
        exec("DELETE FROM cash_movements WHERE savings_account_id=?", id)
        exec("DELETE FROM investment_trades WHERE investment_id IN (SELECT id FROM investments WHERE savings_account_id=?)", id)
        exec("DELETE FROM term_deposits WHERE savings_account_id=?", id)
        exec("DELETE FROM investments WHERE savings_account_id=?", id)
        exec("DELETE FROM credit_account_profiles WHERE account_id IN (SELECT id FROM cash_accounts WHERE savings_account_id=?)", id)
        exec("DELETE FROM demo_labels WHERE entity_kind='CASH' AND entity_id IN (SELECT id FROM cash_accounts WHERE savings_account_id=?)", id)
        db.cash().accountIds(id).forEach { db.wallet().unbind(it,clock.millis()) }
        exec("DELETE FROM cash_accounts WHERE savings_account_id=?", id)
        exec("DELETE FROM demo_labels WHERE entity_kind='ACCOUNT' AND entity_id=?", id)
        exec("DELETE FROM savings_accounts WHERE id=?", id)
        if (parent.icon_type == "IMAGE") exec("DELETE FROM account_icon_images WHERE id=? AND NOT EXISTS (SELECT 1 FROM savings_accounts WHERE icon_type='IMAGE' AND icon_value=?)", parent.icon_value, parent.icon_value)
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
                limit_ratio_e8 = null))
            exec("UPDATE cash_accounts SET revision=revision+1,updated_at_ms=? WHERE id=?", now, dependent.account_id)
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
        }
        bills.forgetAccounts(cashIds)
    }

    private fun exec(statement: String, vararg args: Any) = sql.execSQL(statement, args)
    private fun count(statement: String, vararg args: Any): Int = sql.query(statement, args).use {
        check(it.moveToFirst()); it.getInt(0)
    }
}
