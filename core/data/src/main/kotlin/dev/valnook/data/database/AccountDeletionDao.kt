package dev.valnook.data.database

import androidx.room.Dao
import androidx.room.Query

/**
 * What deleting a main account or one of its sub-accounts counts, unlinks and deletes, so every table and column is
 * checked when the app is built. Called only inside the financial command transaction, in the order the deletion
 * needs: what points at a row goes before the row.
 */
@Dao
interface AccountDeletionDao {
    @Query("SELECT COUNT(*) FROM cash_accounts WHERE savings_account_id=:accountId")
    suspend fun subAccountCount(accountId: Long): Int

    @Query("SELECT COUNT(*) FROM cash_entries WHERE savings_account_id=:accountId AND is_deleted=0")
    suspend fun accountEntryCount(accountId: Long): Int

    @Query("SELECT COUNT(*) FROM cash_entries WHERE cash_account_id=:cashId AND is_deleted=0")
    suspend fun subAccountEntryCount(cashId: Long): Int

    @Query("SELECT COUNT(*) FROM term_deposits WHERE savings_account_id=:accountId")
    suspend fun accountDepositCount(accountId: Long): Int

    @Query("SELECT COUNT(*) FROM term_deposits WHERE open_cash_account_id=:cashId OR close_cash_account_id=:cashId")
    suspend fun subAccountDepositCount(cashId: Long): Int

    @Query("""SELECT COUNT(*) FROM investment_trades WHERE is_deleted=0
        AND investment_id IN (SELECT id FROM investments WHERE savings_account_id=:accountId)""")
    suspend fun accountTradeCount(accountId: Long): Int

    @Query("SELECT COUNT(*) FROM investment_trades WHERE cash_account_id=:cashId AND is_deleted=0")
    suspend fun subAccountTradeCount(cashId: Long): Int

    // A sub-account: positions and deposits elsewhere stop pointing at it, its own rows go.

    @Query("""UPDATE investments SET revision=revision+1,updated_at_ms=:now
        WHERE id IN (SELECT investment_id FROM investment_trades WHERE cash_account_id=:cashId)""")
    suspend fun touchPositionsTradedFrom(cashId: Long, now: Long)

    @Query("""UPDATE investment_trades SET cash_account_id=NULL,cash_linked=0,revision=revision+1,updated_at_ms=:now
        WHERE cash_account_id=:cashId""")
    suspend fun unlinkTrades(cashId: Long, now: Long)

    @Query("""UPDATE term_deposits SET open_cash_account_id=NULL,open_cash_linked=0,revision=revision+1,updated_at_ms=:now
        WHERE open_cash_account_id=:cashId""")
    suspend fun unlinkDepositOpenings(cashId: Long, now: Long)

    @Query("""UPDATE term_deposits SET close_cash_account_id=NULL,close_cash_linked=0,revision=revision+1,updated_at_ms=:now
        WHERE close_cash_account_id=:cashId""")
    suspend fun unlinkDepositClosings(cashId: Long, now: Long)

    @Query("DELETE FROM cash_entries WHERE cash_account_id=:cashId")
    suspend fun deleteSubAccountEntries(cashId: Long)

    @Query("DELETE FROM cash_movements WHERE cash_account_id=:cashId")
    suspend fun deleteSubAccountMovements(cashId: Long)

    @Query("DELETE FROM statistics_baseline_items WHERE item_kind='CASH' AND reference_id=:cashId")
    suspend fun deleteSubAccountBaselineItems(cashId: Long)

    @Query("DELETE FROM cash_accounts WHERE id=:cashId")
    suspend fun deleteSubAccount(cashId: Long)

    @Query("DELETE FROM demo_labels WHERE entity_kind='CASH' AND entity_id=:cashId")
    suspend fun deleteSubAccountDemoLabels(cashId: Long)

    @Query("UPDATE cash_accounts SET revision=revision+1,updated_at_ms=:now WHERE id=:cashId")
    suspend fun touchSubAccount(cashId: Long, now: Long)

    @Query("UPDATE savings_accounts SET revision=revision+1,updated_at_ms=:now WHERE id=:accountId")
    suspend fun touchAccount(accountId: Long, now: Long)

    // A main account with everything under it. Events of instruments, types and prices, and events shared with
    // another account, stay.

    @Query("""DELETE FROM audit_events WHERE event_id IN (SELECT event_id FROM audit_event_accounts WHERE account_id=:accountId)
        AND entity_kind IN ('ACCOUNT','BALANCE_ACCOUNT','CASH_ENTRY','TERM_DEPOSIT','INVESTMENT','INVESTMENT_TRADE')
        AND NOT EXISTS (SELECT 1 FROM audit_event_accounts a WHERE a.event_id=audit_events.event_id AND a.account_id!=:accountId)""")
    suspend fun deleteAccountEvents(accountId: Long)

    @Query("DELETE FROM audit_event_accounts WHERE account_id=:accountId")
    suspend fun deleteAccountEventLinks(accountId: Long)

    @Query("DELETE FROM statistics_baseline_items WHERE account_id=:accountId")
    suspend fun deleteAccountBaselineItems(accountId: Long)

    @Query("DELETE FROM cash_entries WHERE savings_account_id=:accountId")
    suspend fun deleteAccountEntries(accountId: Long)

    @Query("DELETE FROM cash_movements WHERE savings_account_id=:accountId")
    suspend fun deleteAccountMovements(accountId: Long)

    @Query("DELETE FROM investment_trades WHERE investment_id IN (SELECT id FROM investments WHERE savings_account_id=:accountId)")
    suspend fun deleteAccountTrades(accountId: Long)

    @Query("DELETE FROM term_deposits WHERE savings_account_id=:accountId")
    suspend fun deleteAccountDeposits(accountId: Long)

    @Query("DELETE FROM investments WHERE savings_account_id=:accountId")
    suspend fun deleteAccountPositions(accountId: Long)

    @Query("DELETE FROM credit_account_profiles WHERE account_id IN (SELECT id FROM cash_accounts WHERE savings_account_id=:accountId)")
    suspend fun deleteAccountCreditProfiles(accountId: Long)

    @Query("""DELETE FROM demo_labels WHERE entity_kind='CASH'
        AND entity_id IN (SELECT id FROM cash_accounts WHERE savings_account_id=:accountId)""")
    suspend fun deleteSubAccountDemoLabelsOf(accountId: Long)

    @Query("DELETE FROM cash_accounts WHERE savings_account_id=:accountId")
    suspend fun deleteSubAccountsOf(accountId: Long)

    @Query("DELETE FROM demo_labels WHERE entity_kind='ACCOUNT' AND entity_id=:accountId")
    suspend fun deleteAccountDemoLabels(accountId: Long)

    @Query("DELETE FROM savings_accounts WHERE id=:accountId")
    suspend fun deleteAccount(accountId: Long)

    /** Run after the account is gone: the picture stays while another account still shows it. */
    @Query("""DELETE FROM account_icon_images WHERE id=:imageId
        AND NOT EXISTS (SELECT 1 FROM savings_accounts WHERE icon_type='IMAGE' AND icon_value=:imageId)""")
    suspend fun deleteIconImageIfUnused(imageId: String)
}
