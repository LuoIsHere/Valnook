package dev.valnook.data.repository

import dev.valnook.data.database.CashEntryWithSource
import dev.valnook.data.database.CashDao
import dev.valnook.domain.model.*
import dev.valnook.domain.repository.CashRepository
import dev.valnook.domain.repository.PagedCashRepository
import dev.valnook.domain.repository.LedgerCursor
import kotlinx.coroutines.flow.map

private fun CashEntryWithSource.to_model():CashEntry {
    val e=entry
    return CashEntry(e.id,e.savings_account_id,Currency.of(e.currency_code),e.delta_minor,e.occurred_at_ms,
        CashSource.valueOf(e.source_kind),e.source_id,investment_id,e.note,e.revision,e.cash_account_id,cash_account_name)
}

private fun dev.valnook.data.database.CashEntryTradeColumns.to_model() = CashEntryTrade(Direction.valueOf(direction),
    instrument_name,instrument_symbol,quantity_e8,price_e8,amount_minor,fee_minor,Currency.of(currency_code))

private fun dev.valnook.data.database.CashEntryWithTrade.to_model():CashEntry =
    CashEntryWithSource(entry,investment_id,cash_account_name).to_model().copy(trade=trade?.to_model())

private fun dev.valnook.data.database.CashEntryWithBalance.to_model():CashEntry =
    CashEntryWithSource(entry,investment_id,cash_account_name).to_model().copy(balanceAfterMinor=balance_after_minor,
        trade=trade?.to_model(),
        bill=bill_type?.let { type ->
            // As the bill picker labels a sub-account: the account alone when the sub-account carries its name.
            fun side(account:String?,cash:String?)=account?.let { if (cash.isNullOrBlank() || cash==account) it else "$it · $cash" }
            CashEntryBill(bill_note.orEmpty(),type==BillType.TRANSFER.name,bill_category_key,bill_category_name,
                bill_sub_key,bill_sub_name,side(bill_from_account,bill_from_cash),side(bill_to_account,bill_to_cash),
                bill_transfer_kind==TransferKind.FROM_EXTERNAL.name,bill_transfer_kind==TransferKind.TO_EXTERNAL.name,
                bill_counterparty.orEmpty(),
                BillType.valueOf(type).takeIf { it == BillType.REFUND || it == BillType.REIMBURSEMENT },
                bill_parent_note.orEmpty())
        })

class RoomCash(private val dao:CashDao):CashRepository, PagedCashRepository {
    override fun observeTrends(accountId:Long,now:java.time.Instant,zone:java.time.ZoneId) =
        dao.trends(accountId,CashTrendRules.dates(now,zone).first().atStartOfDay(zone).toInstant().toEpochMilli())
            .map { rows -> kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) {
                rows.groupBy { it.cashId }.mapValues { (_,group) ->
                    val first=group.first()
                    CashTrendRules.calculate(first.balance,group.mapNotNull { row ->
                        row.occurredAt?.let { CashTrendChange(it,requireNotNull(row.delta)) }
                    },maxOf(first.createdAt,first.baseline?:now.toEpochMilli()),now,zone)
                }
            } }

    override fun observeMonthBounds(cashAccountId: Long) = dao.monthBounds(cashAccountId)
    override suspend fun cashAccountMonthPage(cashAccountId: Long, month: dev.valnook.domain.repository.LedgerMonth, cursor: LedgerCursor?, size: Int) =
        cashAccountPeriodPage(cashAccountId, month.period, cursor, size)
    override suspend fun cashAccountPeriodPage(cashAccountId: Long, period: dev.valnook.domain.repository.LedgerPeriod, cursor: LedgerCursor?, size: Int) =
        dao.cashAccountMonthPage(cashAccountId, period.startMs, period.endMs, cursor?.time, cursor?.id, size.coerceIn(1,100)).map { it.to_model() }
    override fun observeCycleTotals(cashAccountId: Long, period: dev.valnook.domain.repository.LedgerPeriod) =
        dao.creditCycleTotals(cashAccountId, period.startMs, period.endMs).map { CreditCycleTotals(it.spent, it.refunded, it.repaid) }
    override fun observeBalanceBefore(cashAccountId: Long, timeMs: Long) = dao.balanceBefore(cashAccountId, timeMs)

    override fun observeRevision(accountId:Long,currencyCode:String)=dao.ledgerRevision(accountId,currencyCode)
    override suspend fun page(accountId:Long,currencyCode:String,cursor:LedgerCursor?,size:Int)=
        dao.ledgerPage(accountId,currencyCode,cursor?.time,cursor?.id,size.coerceIn(1,100)).map{it.to_model()}
    override fun observeAccountMonthBounds(accountId: Long) = dao.accountMonthBounds(accountId)
    override fun observeAccountRevision(accountId: Long) = dao.accountRevision(accountId)
    override suspend fun accountMonthPage(
        accountId: Long,
        month: dev.valnook.domain.repository.LedgerMonth,
        cursor: LedgerCursor?,
        size: Int,
    ) = dao.accountMonthPage(
        accountId, month.period.startMs, month.period.endMs, cursor?.time, cursor?.id, size.coerceIn(1, 100),
    ).map { it.to_model() }
    override fun observeCashAccountRevision(cashAccountId:Long)=dao.cashAccountRevision(cashAccountId)
    override suspend fun cashAccountPage(cashAccountId:Long,cursor:LedgerCursor?,size:Int)=
        dao.cashAccountLedgerPage(cashAccountId,cursor?.time,cursor?.id,size.coerceIn(1,100)).map{it.to_model()}
    override fun observe_cash(account_id:Long)=dao.cash(account_id).map { rows->rows.map { it.toModel() } }
    override fun observeCashAccount(cashAccountId:Long)=dao.observeCashAccount(cashAccountId).map { it?.toModel() }
    override fun observeCashEntries(cashAccountId:Long,limit:Int)=
        dao.cashAccountEntries(cashAccountId,limit.coerceIn(1,10000)).map { rows->rows.map{it.to_model()} }
    override fun observeCashEntry(cashAccountId:Long,entryId:Long)=
        dao.observeCashAccountEntry(cashAccountId,entryId).map{it?.to_model()}
    override fun observe_entries(account_id:Long,currency_code:String,limit:Int)=
        dao.cash_entries(account_id,Currency.of(currency_code).code,limit.coerceIn(1,10000))
            .map { rows->rows.map{it.to_model()} }
    // Details remain live even when the record moves beyond the list's current page.
    override fun observe_entry(account_id:Long,entry_id:Long)=
        dao.observe_cash_entry(account_id,entry_id).map{it?.to_model()}
}
