package dev.valnook.domain.repository

import dev.valnook.domain.model.*
import kotlinx.coroutines.flow.Flow

interface AccountRepository {
    fun observe_accounts(): Flow<List<SavingsAccount>>
}
interface CashRepository {
    fun observeTrends(accountId: Long, now: java.time.Instant, zone: java.time.ZoneId): Flow<Map<Long, List<CashTrendPoint>>> =
        kotlinx.coroutines.flow.flowOf(emptyMap())
    fun observe_cash(account_id: Long): Flow<List<CashAccount>>
    fun observeCashAccount(cashAccountId: Long): Flow<CashAccount?>
    fun observeCashEntries(cashAccountId: Long, limit: Int): Flow<List<CashEntry>>
    fun observeCashEntry(cashAccountId: Long, entryId: Long): Flow<CashEntry?>
    fun observe_entries(account_id: Long, currency_code: String, limit: Int): Flow<List<CashEntry>>
    fun observe_entry(account_id: Long, entry_id: Long): Flow<CashEntry?>
}
interface DepositRepository {
    suspend fun get_deposit(id: Long): TermDeposit?
    fun observe_deposit(account_id: Long, id: Long): Flow<TermDeposit?>
    fun observe_deposits(account_id: Long, limit: Int, closed: Boolean = false): Flow<List<TermDeposit>>
}
interface InvestmentRepository {
    /** The dividends received on an instrument across accounts, in its currency's minor units. */
    fun observeInstrumentDividends(instrumentId: Long): Flow<Long> = kotlinx.coroutines.flow.flowOf(0L)
    suspend fun tradeMonthPage(positionId: Long, month: LedgerMonth, cursor: TradeCursor?, size: Int): List<Trade> =
        readMonthPage(month.period, cursor, size, { it: Trade -> it.occurred_at_ms },
            { TradeCursor(it.occurred_at_ms, it.id) }) { next, limit -> trade_page(positionId, next, limit) }

    /** One month of an instrument's trades across every account holding it, newest first. */
    suspend fun instrumentTradeMonthPage(instrumentId: Long, month: LedgerMonth, cursor: TradeCursor?, size: Int): List<Trade> =
        readMonthPage(month.period, cursor, size, { it: Trade -> it.occurred_at_ms },
            { TradeCursor(it.occurred_at_ms, it.id) }) { next, limit -> instrumentTradePage(instrumentId, next, limit) }
    suspend fun instrumentTradePage(instrumentId: Long, cursor: TradeCursor?, limit: Int = 50): List<Trade> = emptyList()
    /** Changes whenever a position of the instrument does, including a new one. */
    fun observeInstrumentTradeRevision(instrumentId: Long): Flow<String> = kotlinx.coroutines.flow.flowOf("")

    suspend fun get_trade(id: Long): Trade?
    fun observe_trade(account_id: Long, id: Long): Flow<Trade?>
    fun observe_investment(id: Long): Flow<Investment?>
    fun observe_investments(account_id: Long, limit: Int, section: InvestmentSection = InvestmentSection.HOLDING): Flow<List<Investment>>
    fun observe_profit(id: Long): Flow<InvestmentProfit?>
    fun observe_types(): Flow<List<AssetType>>
    fun observe_trade_revision(investment_id: Long): Flow<Long>
    suspend fun trade_page(investment_id: Long, cursor: TradeCursor?, limit: Int = 50): List<Trade>
}
/** Each command is committed as ONE transaction by the implementation. */
interface FinancialCommands {
    suspend fun previewAccountDeletion(accountId: Long, balanceAccountId: Long? = null): AccountDeletionPreview =
        throw UnsupportedOperationException()
    suspend fun cancelAccountDeletion(ticket: String) {}
    suspend fun previewInstrumentDeletion(instrumentId: Long): InstrumentDeletionPreview =
        throw UnsupportedOperationException()
    suspend fun cancelInstrumentDeletion(ticket: String) {}

    suspend fun execute(command: FinancialCommand): OperationResult
    suspend fun execute(command: FinancialCommand, source: CommandSource): OperationResult = execute(command)
    /** Reconcile a possibly committed request using the original operation ID. */
    suspend fun operationResult(operationId: String): OperationResult? = null
}

/** Who asked for a command: the user on the phone or in the web admin, or the app itself (prices fetched daily). */
enum class CommandSource { MOBILE, WEB_ADMIN, SYSTEM }

sealed interface FinancialCommand { val operation_id: String }
data class SetCashBalance(override val operation_id: String, val account_id: Long,
    val currency_code: String, val balance_minor: Long, val expected_revision: Long?,
    val cashAccountId: Long? = null, val name: String = "", val note: String = "", val entryNote: String = "") : FinancialCommand
data class OpenTermDeposit(override val operation_id: String, val account_id: Long,
    val currency_code: String, val principal_minor: Long, val annual_rate_percent_e8: Long,
    val start_epoch_day: Long, val end_epoch_day: Long, val cash_linked: Boolean,
    val cashAccountId: Long? = null) : FinancialCommand
data class CloseTermDeposit(override val operation_id: String, val deposit_id: Long,
    val cash_linked: Boolean, val cashAccountId: Long? = null) : FinancialCommand
data class EditTermDeposit(override val operation_id: String, val deposit_id: Long, val expected_revision: Long,
    val principal_minor: Long, val annual_rate_percent_e8: Long, val start_epoch_day: Long,
    val end_epoch_day: Long, val open_cash_linked: Boolean, val close_cash_linked: Boolean?,
    val openCashAccountId: Long? = null, val closeCashAccountId: Long? = null) : FinancialCommand
/**
 * Removes an open or settled deposit and takes back the cash it moved: the principal taken at opening returns, and
 * the principal and interest paid in at settling come out again.
 */
data class DeleteTermDeposit(override val operation_id: String, val deposit_id: Long,
    val expected_revision: Long) : FinancialCommand
/**
 * With [setAsCurrentPrice] the execution price, at the instrument's five decimals, also becomes its current price,
 * recorded at the trade's time like a price saved by hand, even when unchanged. Only a trade no older than the
 * current price may do so. The price record stands on its own: editing or deleting the trade leaves it.
 */
data class RecordInvestmentTrade(override val operation_id: String, val investment_id: Long,
    val direction: Direction, val quantity_e8: Long, val execution_price_e8: Long,
    val occurred_at_ms: Long, val cash_linked: Boolean, val cashAccountId: Long? = null,
    val fee_minor: Long = 0, val accountId: Long? = null, val instrumentId: Long? = null,
    val setAsCurrentPrice: Boolean = false) : FinancialCommand

data class EditInvestmentTrade(override val operation_id: String, val trade_id: Long,
    val expected_revision: Long, val direction: Direction, val quantity_e8: Long,
    val execution_price_e8: Long, val occurred_at_ms: Long, val cash_linked: Boolean,
    val cashAccountId: Long? = null, val fee_minor: Long = 0) : FinancialCommand

data class DeleteInvestmentTrade(override val operation_id: String, val trade_id: Long,
    val expected_revision: Long) : FinancialCommand

/** Income received on a position, net of tax, in the instrument's currency; it adds to realized profit. */
data class RecordDividend(override val operation_id: String, val investment_id: Long, val amount_minor: Long,
    val occurred_at_ms: Long, val cash_linked: Boolean, val cashAccountId: Long? = null) : FinancialCommand

data class EditDividend(override val operation_id: String, val trade_id: Long, val expected_revision: Long,
    val amount_minor: Long, val occurred_at_ms: Long, val cash_linked: Boolean,
    val cashAccountId: Long? = null) : FinancialCommand

data class EditCashEntry(override val operation_id: String, val entry_id: Long,
    val expected_revision: Long, val delta_minor: Long, val occurred_at_ms: Long,
    val note: String) : FinancialCommand

/** Takes back a hand-made balance change: the entry no longer lists and the balance moves back by its amount. */
data class DeleteCashEntry(override val operation_id: String, val entry_id: Long,
    val expected_revision: Long) : FinancialCommand
