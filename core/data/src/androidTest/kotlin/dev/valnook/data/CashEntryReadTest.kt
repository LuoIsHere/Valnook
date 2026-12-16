package dev.valnook.data

import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.valnook.data.database.ValnookDatabase
import dev.valnook.data.repository.*
import dev.valnook.data.transaction.RoomFinancialCommands
import dev.valnook.domain.model.CashEntryTrade
import dev.valnook.domain.model.CashSource
import dev.valnook.domain.model.Currency
import dev.valnook.domain.model.Direction
import dev.valnook.domain.model.ErrorCode
import dev.valnook.domain.model.TradeCursor
import dev.valnook.domain.repository.*
import dev.valnook.domain.money.DecimalRules as R
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import java.time.*
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class CashEntryReadTest {
    private lateinit var db:ValnookDatabase
    private lateinit var cash:RoomCash
    private lateinit var commands:RoomFinancialCommands
    private val clock=Clock.fixed(Instant.parse("2026-09-30T12:00:00Z"),ZoneOffset.UTC)
    private fun id()=UUID.randomUUID().toString()
    @Before fun prepare() {
        db=Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(),ValnookDatabase::class.java)
            .addCallback(ValnookDatabase.seed).build()
        cash=RoomCash(db.ledger());commands=RoomFinancialCommands(db,clock)
    }
    @After fun close(){db.close()}

    @Test fun detail_is_account_scoped_live_and_independent_of_list_page()=runBlocking {
        val account=commands.testAccount("A");val other=commands.testAccount("B")
        commands.execute(SetCashBalance(id(),account,"USD",10000,null))
        val entry=cash.observe_entries(account,"USD",50).first().single()
        repeat(60){index->commands.execute(SetCashBalance(id(),account,"USD",10001L+index,1L+index))}
        assertFalse(cash.observe_entries(account,"USD",50).first().any{it.id==entry.id})
        assertEquals(entry,cash.observe_entry(account,entry.id).first())
        assertNull(cash.observe_entry(other,entry.id).first())
        assertNull(cash.observe_entry(account,Long.MAX_VALUE).first())
        val update=async(start=CoroutineStart.UNDISPATCHED) {
            withTimeout(10000){cash.observe_entry(account,entry.id).first{it?.revision==2L}}
        }
        commands.execute(EditCashEntry(id(),entry.id,1,9000,clock.millis()-86400000,"updated"))
        assertEquals("updated",update.await()!!.note)
        assertEquals(9000L,cash.observe_entry(account,entry.id).first()!!.delta_minor)
    }

    @Test fun linked_detail_follows_source_and_disappears_after_unlink_or_delete()=runBlocking {
        val account=commands.testAccount("A")
        commands.execute(SetCashBalance(id(),account,"USD",10000,null))
        val type=commands.testType("基金")
        val asset=commands.testInvestment(account,"QQQ","SYN",type,"USD",0,R.parse_e8("10"),null)
        val trade=commands.execute(RecordInvestmentTrade(id(),asset,Direction.BUY,R.parse_e8("1"),R.parse_e8("10"),clock.millis(),true)).id
        val entry=db.ledger().source_entry("TRADE",trade)!!.id
        assertEquals(asset,cash.observe_entry(account,entry).first()!!.investment_id)
        commands.execute(EditInvestmentTrade(id(),trade,1,Direction.BUY,R.parse_e8("2"),R.parse_e8("10"),clock.millis(),true))
        assertEquals(-2000L,cash.observe_entry(account,entry).first()!!.delta_minor)
        commands.execute(EditInvestmentTrade(id(),trade,2,Direction.BUY,R.parse_e8("2"),R.parse_e8("10"),clock.millis(),false))
        assertNull(cash.observe_entry(account,entry).first())
        commands.execute(EditInvestmentTrade(id(),trade,3,Direction.BUY,R.parse_e8("2"),R.parse_e8("10"),clock.millis(),true))
        assertNotNull(cash.observe_entry(account,entry).first())
        commands.execute(DeleteInvestmentTrade(id(),trade,4))
        assertNull(cash.observe_entry(account,entry).first())
    }

    @Test fun a_trade_entry_reads_as_its_trade_on_the_month_page_and_on_its_own()=runBlocking {
        val parent=commands.execute(SaveAccount(id(),null,null,"Bank","",listOf(CashBalanceChange("CNY",1000000,null,name="A")))).id
        val a=RoomOverview(db).snapshot().cash.single{it.account_id==parent}
        val type=commands.execute(SaveAssetType(id(),null,"Fund")).id
        val instrument=commands.execute(SaveInstrument(id(),null,null,"Synthetic Fund","SYN",type,"CNY",1000000)).id
        val buy=commands.execute(RecordInvestmentTrade(id(),0,Direction.BUY,R.parse_e8("2"),R.parse_e8("10.5"),clock.millis(),
            true,a.id,35,parent,instrument)).id
        commands.execute(RecordDividend(id(),db.trades().trade(buy)!!.investment_id,1234,clock.millis(),true,a.id))
        val page=cash.cashAccountMonthPage(a.id,LedgerMonth(YearMonth.of(2026,9),clock.zone),null,50)
        val bought=page.single{it.source==CashSource.TRADE}
        assertEquals(CashEntryTrade(Direction.BUY,"Synthetic Fund","SYN",R.parse_e8("2"),R.parse_e8("10.5"),2100,35,
            Currency.of("CNY")),bought.trade)
        val dividend=page.single{it.source==CashSource.DIVIDEND}.trade!!
        assertEquals(Direction.DIVIDEND to 1234L,dividend.direction to dividend.amountMinor)
        // The entry's own page reads the same trade; the opening balance has none.
        assertEquals(bought.trade,cash.observeCashEntry(a.id,bought.id).first()!!.trade)
        assertNull(page.single{it.source==CashSource.CASH_SET}.trade)
    }

    @Test fun deleting_a_hand_made_change_moves_the_balance_back_and_hides_it()=runBlocking {
        val account=commands.testAccount("A")
        commands.execute(SetCashBalance(id(),account,"USD",10000,null))
        val first=cash.observe_entries(account,"USD",50).first().single()
        val balanceAccount=first.cashAccountId
        commands.execute(SetCashBalance(id(),account,"USD",12500,db.cash().cashAccount(balanceAccount)!!.revision,balanceAccount))
        val raise=cash.observe_entries(account,"USD",50).first().first{it.delta_minor==2500L}
        // A stale revision or another record's entry is refused and changes nothing.
        try { commands.execute(DeleteCashEntry(id(),raise.id,raise.revision+1)); fail() }
        catch(error:dev.valnook.domain.model.DomainException){assertEquals(dev.valnook.domain.model.ErrorCode.STALE_RECORD,error.code)}
        val operation=id()
        commands.execute(DeleteCashEntry(operation,raise.id,raise.revision))
        assertEquals(10000L,db.cash().cashAccount(balanceAccount)!!.balance_minor)
        assertNull(cash.observe_entry(account,raise.id).first())
        assertEquals(listOf(first.id),cash.observe_entries(account,"USD",50).first().map{it.id})
        // The same operation again is the one already done, not a second take-back.
        commands.execute(DeleteCashEntry(operation,raise.id,raise.revision))
        assertEquals(10000L,db.cash().cashAccount(balanceAccount)!!.balance_minor)
        db.openHelper.readableDatabase.query("SELECT action,entity_kind FROM audit_events WHERE operation_id=?",arrayOf(operation)).use {
            assertTrue(it.moveToFirst());assertEquals("DELETE",it.getString(0));assertEquals("CASH_ENTRY",it.getString(1))
        }
        val type=commands.testType("基金")
        val asset=commands.testInvestment(account,"QQQ","SYN",type,"USD",0,R.parse_e8("10"),null)
        val trade=commands.execute(RecordInvestmentTrade(id(),asset,Direction.BUY,R.parse_e8("1"),R.parse_e8("10"),clock.millis(),true)).id
        val tradeEntry=db.ledger().source_entry("TRADE",trade)!!
        try { commands.execute(DeleteCashEntry(id(),tradeEntry.id,tradeEntry.revision)); fail() }
        catch(error:dev.valnook.domain.model.DomainException){assertEquals(dev.valnook.domain.model.ErrorCode.SOURCE_RECORD,error.code)}
        assertEquals(9000L,db.cash().cashAccount(balanceAccount)!!.balance_minor)
    }

    @Test fun trend_query_and_adjustment_note_follow_atomic_ledger_edits()=runBlocking {
        val parent=commands.testAccount("Trends")
        commands.execute(SetCashBalance(id(),parent,"USD",10000,null))
        val balance=RoomOverview(db).snapshot().cash.single()
        val first=db.cash().cashAccountMonthPage(balance.id,0,Long.MAX_VALUE,null,null,10).single().entry
        val early=Instant.parse("2026-01-01T00:00:00Z").toEpochMilli()
        db.openHelper.writableDatabase.apply {
            execSQL("UPDATE cash_accounts SET created_at_ms=? WHERE id=?",arrayOf(early,balance.id))
            execSQL("UPDATE cash_entries SET occurred_at_ms=? WHERE id=?",arrayOf(early,first.id))
            execSQL("UPDATE statistics_state SET baseline_at_ms=?",arrayOf(early))
        }
        val command=SetCashBalance(id(),parent,"USD",12500,balance.revision,balance.id,entryNote=" Adjustment ")
        val result=commands.execute(command);assertEquals(result,commands.execute(command))
        assertEquals("Adjustment",cash.observeCashEntry(balance.id,result.id).first()!!.note)
        val points=cash.observeTrends(parent,clock.instant(),clock.zone).first().getValue(balance.id)
        assertEquals(LocalDate.of(2026,6,30),points.first().date)
        assertEquals(LocalDate.of(2026,9,30),points.last().date)
        assertEquals(93,points.size)
        assertTrue(points.dropLast(1).all{it.balanceMinor==java.math.BigInteger.valueOf(10000)})
        assertEquals(java.math.BigInteger.valueOf(12500),points.last().balanceMinor)
        expectDomainError(ErrorCode.STALE_BALANCE){commands.execute(command.copy(operation_id=id(),balance_minor=15000))}
        assertEquals(12500L,cash.observeCashAccount(balance.id).first()!!.balance_minor)
    }

    @Test fun month_pages_use_business_dates_stable_ties_and_exclusive_end()=runBlocking {
        // Opened in October, so September holds only the cash entries of the trades below.
        val opening=RoomFinancialCommands(db,Clock.fixed(Instant.parse("2026-10-08T04:00:00Z"),ZoneOffset.UTC))
        val parent=opening.execute(SaveAccount(id(),null,null,"Bank","",listOf(CashBalanceChange("CNY",1000000,null,name="A")))).id
        val a=RoomOverview(db).snapshot().cash.single{it.account_id==parent}
        val type=commands.execute(SaveAssetType(id(),null,"Stock")).id
        val instrument=commands.execute(SaveInstrument(id(),null,null,"Stock","AAA",type,"CNY",1000000)).id
        suspend fun buy(time:Long)=
            commands.execute(RecordInvestmentTrade(id(),0,Direction.BUY,200000000,1000000000,time,true,a.id,35,parent,instrument)).id
        val september=LedgerMonth(YearMonth.of(2026,9),clock.zone)
        val august=buy(september.startMs-1)
        repeat(55){buy(september.startMs)}
        val october=buy(september.endMs)
        val position=db.trades().trade(october)!!.investment_id
        val trades=RoomInvestments(db)
        val firstPage=trades.tradeMonthPage(position,september,null,50)
        val last=firstPage.last();val second=trades.tradeMonthPage(position,september,TradeCursor(last.occurred_at_ms,last.id),50)
        assertEquals(50,firstPage.size);assertEquals(5,second.size);assertEquals(55,(firstPage+second).map{it.id}.toSet().size)
        assertFalse((firstPage+second).any{it.id==august||it.id==october})
        assertEquals(55,cash.cashAccountMonthPage(a.id,september,null,100).size)
        val moved=firstPage.first();commands.execute(EditInvestmentTrade(id(),moved.id,moved.revision,Direction.BUY,moved.quantity_e8,
            moved.execution_price_e8,september.endMs,true,a.id,moved.fee_minor))
        assertEquals(54,cash.cashAccountMonthPage(a.id,september,null,100).size)
        assertEquals(0,trades.tradeMonthPage(position,LedgerMonth(YearMonth.of(2025,12),clock.zone),null,100).size)
    }
}
