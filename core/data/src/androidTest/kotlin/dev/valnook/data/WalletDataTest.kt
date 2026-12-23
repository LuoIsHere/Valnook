package dev.valnook.data

import android.graphics.Bitmap
import androidx.room.Room
import androidx.room.withTransaction
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.valnook.data.database.*
import dev.valnook.data.image.WalletImages
import dev.valnook.data.portability.*
import dev.valnook.data.repository.*
import dev.valnook.data.transaction.RoomFinancialCommands
import dev.valnook.domain.model.*
import dev.valnook.domain.portability.PortabilityErrorCode
import dev.valnook.domain.repository.*
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import java.io.*
import java.time.*
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class WalletDataTest {
    private val clock=Clock.fixed(Instant.parse("2026-10-08T12:00:00Z"),ZoneId.of("Asia/Hong_Kong"))
    private lateinit var db:ValnookDatabase
    private lateinit var wallet:RoomWallet
    private lateinit var commands:RoomFinancialCommands
    @Before fun prepare(){db=Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(),ValnookDatabase::class.java).addCallback(ValnookDatabase.seed).build();wallet=RoomWallet(db,clock);commands=RoomFinancialCommands(db,clock)}
    @After fun close(){db.close()}
    private fun image(noisy:Boolean=false,color:Int=0xff556677.toInt(),start:Int=1000):WalletImage {
        // Same output contract as the wallet editor (card aspect, static WebP, size cap) without a feature dependency.
        var width=if(noisy)1600 else start
        while(true) {
            val height=Math.round(width/WalletRules.ASPECT)
            val bitmap=Bitmap.createBitmap(width,height,Bitmap.Config.ARGB_8888)
            try {
                if(noisy){val random=java.util.Random(42);val pixels=IntArray(width*height){0xff000000.toInt() or random.nextInt(0x1000000)};bitmap.setPixels(pixels,0,width,0,0,width,height)}
                else bitmap.eraseColor(color)
                for(quality in listOf(92,85,78)) {
                    val out=ByteArrayOutputStream();check(bitmap.compress(Bitmap.CompressFormat.WEBP_LOSSY,quality,out))
                    val bytes=out.toByteArray()
                    if(bytes.size<=WalletRules.MAX_IMAGE_BYTES)return WalletImage(WalletImageFormat.digest(bytes),bytes,width,height,0xff556677L)
                }
            } finally { bitmap.recycle() }
            width=(width*.8f).toInt()
        }
    }
    @Test fun images_are_reference_safe_and_stale_edits_and_sorts_roll_back()=runBlocking {
        val image=image();assertTrue(WalletImages.valid(image))
        val first=wallet.save(null,null," First ",null,image.key,image)
        val second=wallet.save(null,null,"Second",null,image.key)
        val cards=wallet.observeCards().first();assertEquals("First",cards.first().name)
        wallet.reorder(listOf(first,second),listOf(second,first))
        expectDomainError(ErrorCode.STALE_RECORD){wallet.reorder(listOf(first,second),listOf(second,first))}
        wallet.save(first,1,"Edited",null,image.key)
        expectDomainError(ErrorCode.STALE_RECORD){wallet.save(first,1,"Stale",null,null)}
        wallet.delete(first,2);assertNotNull(wallet.image(image.key));wallet.delete(second,1);assertNotNull(wallet.image(image.key))
        assertTrue(wallet.observeCards().first().isEmpty())
    }
    @Test fun replaced_and_deleted_faces_stay_in_the_library_until_deleted_there()=runBlocking {
        val first=image();val second=image(color=0xff884422.toInt())
        val card=wallet.save(null,null," Daily ",null,first.key,first)
        assertEquals(listOf("Daily"),wallet.observeFaces().first().single().cardNames)
        assertEquals("Daily",wallet.observeFaces().first().single().label)
        assertEquals(clock.millis(),wallet.observeFaces().first().single().addedAtMs)
        wallet.save(card,1,"Renamed",null,second.key,second)
        var faces=wallet.observeFaces().first().associateBy{it.key}
        assertEquals(setOf(first.key,second.key),faces.keys)
        assertFalse(faces.getValue(first.key).inUse);assertEquals(listOf("Renamed"),faces.getValue(second.key).cardNames)
        // A face that comes back keeps its library name.
        wallet.save(card,2,"Back",null,first.key,first)
        assertEquals("Daily",wallet.observeFaces().first().single{it.key==first.key}.label)
        val generation=db.audit().generation()
        expectDomainError(ErrorCode.WALLET_FACE_IN_USE){wallet.deleteFace(first.key)}
        assertEquals(generation,db.audit().generation())
        wallet.deleteFace(second.key);assertNull(wallet.image(second.key));assertTrue(db.audit().generation()>generation)
        expectDomainError(ErrorCode.NOT_FOUND){wallet.deleteFace(second.key)}
        wallet.delete(card,3)
        faces=wallet.observeFaces().first().associateBy{it.key}
        assertEquals(setOf(first.key),faces.keys);assertFalse(faces.getValue(first.key).inUse)
        wallet.deleteFace(first.key);assertTrue(wallet.observeFaces().first().isEmpty())
    }
    @Test fun uploads_are_named_validated_unique_and_capped_at_limit()=runBlocking {
        val upload=image()
        expectFailure<IllegalArgumentException>{wallet.addFace("   ",upload)}
        expectDomainError(ErrorCode.FORMAT){wallet.addFace("Bad",upload.copy(key="0".repeat(64)))}
        assertTrue(wallet.observeFaces().first().isEmpty())
        wallet.addFace(" Travel ",upload)
        val face=wallet.observeFaces().first().single();assertEquals("Travel",face.label);assertFalse(face.inUse)
        expectDomainError(ErrorCode.WALLET_FACE_DUPLICATE){wallet.addFace("Again",upload)}
        // Applying a library face to a card needs no image bytes.
        val card=wallet.save(null,null,"Card",null,upload.key)
        assertEquals(listOf("Card"),wallet.observeFaces().first().single().cardNames)
        repeat(WalletRules.MAX_FACES-1){wallet.addFace("Face $it",image(color=0xff000000.toInt() or (it*4999+1),start=200))}
        assertEquals(WalletRules.MAX_FACES,wallet.observeFaces().first().size)
        val extra=image(color=0xff123456.toInt(),start=200)
        expectDomainError(ErrorCode.WALLET_FACE_LIBRARY_FULL){wallet.addFace("Extra",extra)}
        expectDomainError(ErrorCode.WALLET_FACE_LIBRARY_FULL){wallet.save(card,1,"Card",null,extra.key,extra)}
        assertEquals(upload.key,wallet.observeCards().first().single().imageKey)
        // A full library still lets cards switch between the faces it holds.
        val held=wallet.observeFaces().first().first{!it.inUse}.key
        wallet.save(card,1,"Card",null,held)
        assertEquals(WalletRules.MAX_FACES,wallet.observeFaces().first().size)
    }
    @Test fun cards_are_capped_at_limit_while_edits_and_deletions_still_work()=runBlocking {
        repeat(WalletRules.MAX_CARDS){wallet.save(null,null,"Card $it",null,null)}
        val saved=wallet.observeCards().first()
        assertEquals(WalletRules.MAX_CARDS,saved.size)
        val extraFace=image(color=0xff445566.toInt(),start=200)
        expectDomainError(ErrorCode.WALLET_CARD_LIMIT){wallet.save(null,null,"Overflow",null,extraFace.key,extraFace)}
        assertTrue(wallet.observeFaces().first().isEmpty())
        val first=saved.first()
        wallet.save(first.id,first.revision,"Renamed",null,null)
        assertEquals("Renamed",wallet.observeCards().first().first{it.id==first.id}.name)
        val updated=wallet.observeCards().first().first{it.id==first.id}
        wallet.delete(updated.id,updated.revision)
        wallet.save(null,null,"Replacement",null,null)
        assertEquals(WalletRules.MAX_CARDS,wallet.observeCards().first().size)
    }
    @Test fun deleting_bound_account_preserves_cards_without_changing_other_accounts()=runBlocking {
        val account=commands.testAccount("A");commands.execute(SetCashBalance(testOperationId(),account,"USD",100,null))
        val cash=RoomOverview(db).snapshot().cash.single()
        wallet.save(null,null,"One",cash.id,null);wallet.save(null,null,"Two",cash.id,null)
        val preview=commands.previewAccountDeletion(account,cash.id)
        commands.execute(DeleteBalanceAccount(testOperationId(),account,cash.id,cash.revision,DeletionConfirmation(preview.ticket,preview.code)))
        val cards=wallet.observeCards().first();assertEquals(2,cards.size);assertTrue(cards.all{it.boundCashAccountId==null&&it.bindingLost})
    }
    @Test fun backup_restores_images_links_and_order_without_duplicate_balances()=runBlocking {
        val account=commands.testAccount("A");commands.execute(SetCashBalance(testOperationId(),account,"USD",12345,null))
        val cash=RoomOverview(db).snapshot().cash.single();val image=image(noisy=true)
        assertTrue(image.bytes.size>128*1024);assertTrue(image.bytes.size<=512*1024)
        val first=wallet.save(null,null,"Linked",cash.id,image.key,image);val second=wallet.save(null,null,"Collection",null,null)
        wallet.reorder(listOf(first,second),listOf(second,first))
        val unused=image(color=0xff336699.toInt());wallet.addFace("Spare",unused)
        val engine=RoomPortabilityEngine(ApplicationProvider.getApplicationContext(),db,clock,testBuild())
        val out=ByteArrayOutputStream();engine.createBackup(UUID.randomUUID().toString(),out){}
        wallet.delete(first,1);wallet.deleteFace(unused.key)
        val staged=engine.prepareRestore(ByteArrayInputStream(out.toByteArray()),"wallet.val_backup"){}
        try{engine.commitRestore(staged){}}finally{engine.close(staged)}
        val restored=wallet.observeCards().first();assertEquals(listOf(second,first),restored.map{it.id})
        assertEquals(cash.id,restored.last().boundCashAccountId);assertArrayEquals(image.bytes,wallet.image(image.key)!!.bytes)
        val faces=wallet.observeFaces().first().associateBy{it.key}
        assertEquals("Spare",faces.getValue(unused.key).label);assertFalse(faces.getValue(unused.key).inUse)
        assertEquals("Linked",faces.getValue(image.key).label);assertEquals(listOf("Linked"),faces.getValue(image.key).cardNames)
        assertEquals(12345L,RoomOverview(db).snapshot().cash.single().balance_minor)
        val corrupt=out.toByteArray().copyOf(out.size()/2)
        expectPortabilityError(PortabilityErrorCode.INVALID_ARCHIVE){engine.prepareRestore(ByteArrayInputStream(corrupt),"broken.val_backup") {}}
        assertEquals(restored,wallet.observeCards().first())
    }
    @Test fun styles_round_trip_backup_and_legacy_cards_restore_without_style()=runBlocking {
        val style=WalletFaceStyle(WalletFaceBackground.RADIAL,WalletFaceGeometry.BLOCKS)
        val id=wallet.save(null,null,"Geometry",null,null,faceStyle=style)
        val engine=RoomPortabilityEngine(ApplicationProvider.getApplicationContext(),db,clock,testBuild())
        val output=ByteArrayOutputStream();engine.createBackup(UUID.randomUUID().toString(),output){}
        wallet.save(id,1,"Changed",null,null)
        restore(engine,output.toByteArray());assertEquals(style,wallet.observeCards().first().single().faceStyle)
        restore(engine,rewriteFaceStyle(output.toByteArray(),legacy=true))
        assertNull(wallet.observeCards().first().single().faceStyle)
        assertEquals("Geometry",wallet.observeCards().first().single().name)
        val before=wallet.observeCards().first()
        expectPortabilityError(PortabilityErrorCode.INVALID_DATA){restore(engine,rewriteFaceStyle(output.toByteArray(),legacy=false))}
        assertEquals(before,wallet.observeCards().first())
    }
    private suspend fun restore(engine:RoomPortabilityEngine,bytes:ByteArray) {
        val staged=engine.prepareRestore(ByteArrayInputStream(bytes),"test.val_backup"){}
        try{engine.commitRestore(staged){}}finally{engine.close(staged)}
    }
    /** Turns a backup into a version 6 one without card styles ([legacy]), or gives its cards an invalid style. */
    private fun rewriteFaceStyle(bytes:ByteArray,legacy:Boolean):ByteArray=rewriteArchive(bytes){files,manifest->
        files.rewriteJsonl("data/wallet_cards.jsonl"){if(legacy)it.remove("face_style")else it.put("face_style","invalid")}
        if(legacy) {
            // A version 6 archive has none of the files or columns later versions added.
            val allowed=BackupContract.payloadPathsFor(6)
            files.keys.retainAll{it=="manifest.json"||it in allowed}
            files.keepCurrenciesOf(6,manifest)
            BackupContract.tablesFor(6).filter{it.path in files}.forEach{table->
                val columns=table.columns.map{it.name}.toSet()
                files.rewriteJsonl(table.path){row->row.keys().asSequence().toList().filter{it !in columns}.forEach{row.remove(it)}}
            }
            val declared=manifest.getJSONArray("files")
            manifest.put("files",JSONArray((0 until declared.length()).map{declared.getJSONObject(it)}.filter{it.getString("path") in allowed}))
            manifest.put("dataSchemaVersion",6)
            val old=manifest.getJSONArray("requiredFeatures")
            manifest.put("requiredFeatures",JSONArray((0 until old.length()).map{old.getString(it)}.filter{it!="wallet-face-style-v1"}))
            files["preferences/appearance.json"]=JSONObject(files.getValue("preferences/appearance.json")
                .toString(Charsets.UTF_8)).apply{listOf("theme","liquidGlass","pageGlow","classicOnPowerSave",
                "glassStrength","customGlass").forEach{remove(it)}}.toString().toByteArray()
        }
    }
    // Enough same-millisecond rows for several pages; the card limit has its own test.
    @Test fun same_millisecond_rows_page_through_the_selected_month_once_each()=runBlocking {
        val account=commands.testAccount("A");commands.execute(SetCashBalance(testOperationId(),account,"USD",1,null))
        val cash=RoomOverview(db).snapshot().cash.single();val source=db.cash().cashAccountMonthPage(cash.id,0,Long.MAX_VALUE,null,null,1).single().entry
        val month=LedgerMonth(YearMonth.of(2024,2),ZoneId.of("Asia/Hong_Kong"))
        db.withTransaction {
            suspend fun entry(index:Int,time:Long) {
                val operation="wallet-perf-$index"
                db.openHelper.writableDatabase.execSQL("INSERT INTO operations SELECT ?,kind,request_fingerprint,result_kind,result_id,created_at_ms FROM operations WHERE operation_id=?",arrayOf(operation,source.original_operation_id))
                db.ledger().insert_entry(source.copy(id=0,original_operation_id=operation,occurred_at_ms=time,source_id=null))
            }
            repeat(120){entry(it,month.startMs)}
            entry(120,month.endMs-1);entry(121,month.endMs)
        }
        val repository=RoomCash(db.cash());val ids=mutableSetOf<Long>();var cursor:LedgerCursor?=null
        do{val rows=repository.cashAccountMonthPage(cash.id,month,cursor,50)
            assertTrue(rows.all{it.occurred_at_ms>=month.startMs&&it.occurred_at_ms<month.endMs})
            rows.forEach{assertTrue(ids.add(it.id))};cursor=rows.lastOrNull()?.let{LedgerCursor(it.occurred_at_ms,it.id)}
        }while(cursor!=null)
        assertEquals(121,ids.size)
        assertTrue(repository.cashAccountMonthPage(cash.id,LedgerMonth(YearMonth.of(2024,1),month.zone),null,50).isEmpty())
        assertEquals(month.startMs,repository.observeMonthBounds(cash.id).first().firstMs)
    }

    @Test fun parent_account_binding_enforces_mutual_exclusion_and_tracks_deletion() = runBlocking {
        val account = commands.testAccount("Main Bank")
        commands.execute(SetCashBalance(testOperationId(), account, "CNY", 1000, null))
        val cash = RoomOverview(db).snapshot().cash.single()
        val cardId = wallet.save(null, null, "Bank Card", cashAccountId = null, imageKey = null, accountId = account)
        assertEquals(account, wallet.observeCards().first().single().boundAccountId)
        assertNull(wallet.observeCards().first().single().boundCashAccountId)

        var rejected = false
        try {
            wallet.save(cardId, 1, "Bank Card", cashAccountId = cash.id, imageKey = null, accountId = account)
        } catch (_: IllegalArgumentException) {
            rejected = true
        }
        assertTrue(rejected)

        val preview = commands.previewAccountDeletion(account)
        commands.execute(DeleteAccount(testOperationId(), account, preview.revision, DeletionConfirmation(preview.ticket, preview.code)))
        val after = wallet.observeCards().first().single()
        assertNull(after.boundAccountId)
        assertNull(after.boundCashAccountId)
        assertTrue(after.bindingLost)
    }

    @Test fun account_month_page_computes_per_subaccount_balance_independently() = runBlocking {
        val account = commands.testAccount("Multi")
        commands.execute(SetCashBalance(testOperationId(), account, "CNY", 1000, null))
        commands.execute(SetCashBalance(testOperationId(), account, "USD", 500, null))
        val cashRows = RoomOverview(db).snapshot().cash
        val cnyCash = cashRows.first { it.currency.code == "CNY" }
        val usdCash = cashRows.first { it.currency.code == "USD" }
        val month = LedgerMonth(YearMonth.of(2025, 3), ZoneId.of("Asia/Hong_Kong"))
        val template = db.cash().cashAccountMonthPage(cnyCash.id, 0, Long.MAX_VALUE, null, null, 1).single().entry
        db.withTransaction {
            suspend fun insertEntry(tag: String, cashId: Long, currency: String, delta: Long, time: Long) {
                val op = "acct-page-$tag"
                db.openHelper.writableDatabase.execSQL(
                    "INSERT INTO operations SELECT ?,kind,request_fingerprint,result_kind,result_id,created_at_ms FROM operations WHERE operation_id=?",
                    arrayOf(op, template.original_operation_id),
                )
                db.ledger().insert_entry(
                    template.copy(id = 0, original_operation_id = op, cash_account_id = cashId,
                        currency_code = currency, delta_minor = delta, occurred_at_ms = time, source_id = null),
                )
            }
            insertEntry("cny1", cnyCash.id, "CNY", 200, month.startMs + 10)
            insertEntry("usd1", usdCash.id, "USD", 100, month.startMs + 20)
            insertEntry("cny2", cnyCash.id, "CNY", 300, month.startMs + 30)
        }
        val repo = RoomCash(db.cash())
        val firstPage = repo.accountMonthPage(account, month, null, 2)
        val secondPage = repo.accountMonthPage(account, month, firstPage.last().let { LedgerCursor(it.occurred_at_ms, it.id) }, 10)
        val all = firstPage + secondPage
        assertEquals(3, all.size)
        val cnyLatest = all.first { it.cashAccountId == cnyCash.id }
        val cnyOlder = all.last { it.cashAccountId == cnyCash.id }
        val usdLatest = all.first { it.cashAccountId == usdCash.id }
        assertEquals(1000L, cnyLatest.balanceAfterMinor)
        assertEquals(700L, cnyOlder.balanceAfterMinor)
        assertEquals(500L, usdLatest.balanceAfterMinor)
    }
}
