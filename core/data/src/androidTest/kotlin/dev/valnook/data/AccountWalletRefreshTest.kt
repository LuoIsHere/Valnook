package dev.valnook.data

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import dev.valnook.data.database.*
import dev.valnook.data.repository.*
import dev.valnook.data.transaction.RoomFinancialCommands
import dev.valnook.data.portability.*
import dev.valnook.domain.model.*
import dev.valnook.domain.portability.PortabilityErrorCode
import dev.valnook.domain.repository.*
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.*
import org.junit.Assert.*
import java.io.*
import java.time.*
import java.math.BigInteger
import java.util.UUID
import org.json.*

class AccountWalletRefreshTest {
    private val context=ApplicationProvider.getApplicationContext<Context>()
    private val clock=Clock.fixed(Instant.parse("2026-10-11T12:00:00Z"),ZoneId.of("Asia/Hong_Kong"))
    private lateinit var db:ValnookDatabase
    @Before fun setup(){db=Room.inMemoryDatabaseBuilder(context,ValnookDatabase::class.java).addCallback(ValnookDatabase.seed).build()}
    @After fun close(){db.close()}
    private fun engine()=RoomPortabilityEngine(context,db,clock,testBuild())
    private suspend fun restore(engine:RoomPortabilityEngine,bytes:ByteArray) {
        val staged=engine.prepareRestore(ByteArrayInputStream(bytes),"test.val_backup"){}
        try{engine.commitRestore(staged){}}finally{engine.close(staged)}
    }
    @Test fun styles_round_trip_backup_and_legacy_cards_restore_without_style()=runBlocking {
        val wallet=RoomWallet(db,clock);val style=WalletFaceStyle(WalletFaceBackground.RADIAL,WalletFaceGeometry.BLOCKS)
        val id=wallet.save(null,null,"Geometry",null,null,faceStyle=style)
        val engine=engine();val output=ByteArrayOutputStream();engine.createBackup(UUID.randomUUID().toString(),output){}
        wallet.save(id,1,"Changed",null,null)
        restore(engine,output.toByteArray());assertEquals(style,wallet.observeCards().first().single().faceStyle)
        restore(engine,rewrite(output.toByteArray(),legacy=true))
        assertNull(wallet.observeCards().first().single().faceStyle)
        assertEquals("Geometry",wallet.observeCards().first().single().name)
        val before=wallet.observeCards().first()
        // A face style this version cannot read is reported as a hash mismatch.
        expectPortabilityError(PortabilityErrorCode.HASH_MISMATCH){restore(engine,rewrite(output.toByteArray(),legacy=false))}
        assertEquals(before,wallet.observeCards().first())
    }
    private fun rewrite(bytes:ByteArray,legacy:Boolean):ByteArray=rewriteArchive(bytes){files,manifest->
        files.rewriteJsonl("data/wallet_cards.jsonl"){if(legacy)it.remove("face_style")else it.put("face_style","invalid")}
        if(legacy) {
            // A version 6 archive has none of the files or columns later versions added.
            val allowed=dev.valnook.data.portability.BackupContract.payloadPathsFor(6)
            files.keys.retainAll{it=="manifest.json"||it in allowed}
            dev.valnook.data.portability.BackupContract.tablesFor(6).filter{it.path in files}.forEach{table->
                val columns=table.columns.map{it.name}.toSet()
                files.rewriteJsonl(table.path){row->row.keys().asSequence().toList().filter{it !in columns}.forEach{row.remove(it)}}
            }
            val declared=manifest.getJSONArray("files")
            manifest.put("files",JSONArray((0 until declared.length()).map{declared.getJSONObject(it)}.filter{it.getString("path") in allowed}))
            manifest.put("dataSchemaVersion",6)
            val old=manifest.getJSONArray("requiredFeatures")
            manifest.put("requiredFeatures",JSONArray((0 until old.length()).map{old.getString(it)}.filter{it!="wallet-face-style-v1"}))
        }
    }
    @Test fun trend_query_and_adjustment_note_follow_atomic_ledger_edits()=runBlocking {
        val commands=RoomFinancialCommands(db,clock);val parent=commands.testAccount("Trends")
        commands.execute(SetCashBalance(testOperationId(),parent,"USD",10000,null))
        val cash=RoomOverview(db).snapshot().cash.single()
        val first=db.cash().cashAccountMonthPage(cash.id,0,Long.MAX_VALUE,null,null,10).single().entry
        val early=Instant.parse("2026-01-01T00:00:00Z").toEpochMilli()
        db.openHelper.writableDatabase.apply {
            execSQL("UPDATE cash_accounts SET created_at_ms=? WHERE id=?",arrayOf(early,cash.id))
            execSQL("UPDATE cash_entries SET occurred_at_ms=? WHERE id=?",arrayOf(early,first.id))
            execSQL("UPDATE statistics_state SET baseline_at_ms=?",arrayOf(early))
        }
        val operation=testOperationId()
        val command=SetCashBalance(operation,parent,"USD",12500,cash.revision,cash.id,entryNote=" Adjustment ")
        val result=commands.execute(command);assertEquals(result,commands.execute(command))
        val repository=RoomCash(db.cash())
        assertEquals("Adjustment",repository.observeCashEntry(cash.id,result.id).first()!!.note)
        val points=repository.observeTrends(parent,clock.instant(),clock.zone).first().getValue(cash.id)
        assertEquals(LocalDate.of(2026,7,11),points.first().date)
        assertEquals(LocalDate.of(2026,10,11),points.last().date)
        assertEquals(93,points.size)
        assertTrue(points.dropLast(1).all{it.balanceMinor==BigInteger.valueOf(10000)})
        assertEquals(BigInteger.valueOf(12500),points.last().balanceMinor)
        expectDomainError(ErrorCode.STALE_BALANCE){commands.execute(command.copy(operation_id=testOperationId(),balance_minor=15000))}
        assertEquals(12500L,repository.observeCashAccount(cash.id).first()!!.balance_minor)
    }
    @Test fun closed_read_model_keeps_account_identity_and_excludes_pending_positions()=runBlocking {
        val commands=RoomFinancialCommands(db,clock)
        val a=commands.testAccount("A");val b=commands.testAccount("B");val type=commands.testType()
        suspend fun closed(parent:Long,name:String):Long {
            val id=commands.testInvestment(parent,name,name,type,"USD",100000000,100000000,100000000)
            commands.execute(RecordInvestmentTrade(testOperationId(),id,Direction.SELL,100000000,100000000,clock.millis(),false))
            return id
        }
        val own=closed(a,"Own");val other=closed(b,"Other")
        val pending=commands.testInvestment(a,"Pending","Pending",type,"USD",0,100000000,null)
        val rows=RoomOverview(db).snapshot().positions
        assertEquals(listOf(own),rows.filter{it.account_id==a&&it.isClosed}.map{it.id})
        assertTrue(rows.single{it.id==other}.isClosed)
        assertFalse(rows.single{it.id==pending}.isClosed)
        assertEquals(2,rows.count{it.isClosed})
    }
}
