package dev.valnook.app.webadmin

import android.util.Log
import android.view.WindowManager
import androidx.test.core.app.ActivityScenario
import androidx.lifecycle.Lifecycle
import dev.valnook.app.MainActivity
import dagger.hilt.android.testing.HiltAndroidRule
import dagger.hilt.android.testing.HiltAndroidTest
import dev.valnook.app.di.AppSessionManager
import dev.valnook.app.di.DataMode
import dev.valnook.data.database.QuoteLocalStateEntity
import dev.valnook.data.database.ValnookDatabase
import dev.valnook.data.repository.RoomOverview
import dev.valnook.data.transaction.RoomFinancialCommands
import dev.valnook.data.transaction.TransactionPoint
import dev.valnook.domain.repository.*
import dev.valnook.domain.model.*
import dev.valnook.domain.quote.InstrumentQuoteLink
import dev.valnook.domain.quote.QuoteProviderId
import dev.valnook.domain.quote.QuotedClose
import dev.valnook.domain.webadmin.WebAdminPhase
import dev.valnook.domain.webadmin.WebAdminError
import dev.valnook.domain.webadmin.WEB_DEFAULT_PORT
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.net.Socket
import java.net.ServerSocket
import java.net.InetSocketAddress
import java.net.URI
import java.security.SecureRandom
import java.util.Base64
import java.util.UUID
import javax.inject.Inject

@HiltAndroidTest
class WebAdminEndToEndTest {
    @get:Rule val hilt = HiltAndroidRule(this)
    @Inject lateinit var web: AppWebAdminCoordinator
    @Inject lateinit var database: ValnookDatabase
    @Inject lateinit var sessions: AppSessionManager

    @Before fun inject() = hilt.inject()
    @After fun stop() = runBlocking {
        step("cleanup")
        web.stop()
        if (sessions.session.value.mode == DataMode.DEMO) sessions.exitDemo()
    }

    @Test fun fixed_port_reports_conflict_and_recovers_without_losing_the_write_lease() = runBlocking<Unit> {
        web.start()
        val endpoint = URI(requireNotNull(web.state.value.url))
        assertEquals(WEB_DEFAULT_PORT, endpoint.port)
        assertEquals(200, http(endpoint, "GET", "/").status)
        web.stop()
        ServerSocket().use { occupied ->
            occupied.reuseAddress = true
            occupied.bind(InetSocketAddress(endpoint.host, WEB_DEFAULT_PORT))
            web.start()
            assertEquals(WebAdminPhase.CLOSED, web.state.value.phase)
            assertEquals(WebAdminError.PORT_IN_USE, web.state.value.error)
            assertEquals(null, web.state.value.url)
        }
        repeat(2) {
            web.start()
            assertEquals(WebAdminPhase.WAITING, web.state.value.phase)
            assertEquals(endpoint, URI(requireNotNull(web.state.value.url)))
            assertEquals(200, http(endpoint, "GET", "/").status)
            web.stop()
        }
    }

    @Test fun subaccount_name_note_and_append_preserve_existing_order_and_ledger_over_http() = runBlocking<Unit> {
        val commands = RoomFinancialCommands(database, java.time.Clock.systemUTC())
        val accountId = commands.execute(SaveAccount(UUID.randomUUID().toString(), null, null, "Parent", "", listOf(
            CashBalanceChange("USD", 10000, null, name = "First"),
            CashBalanceChange("USD", 20000, null, name = "Second")
        ))).id
        web.start()
        val endpoint = URI(requireNotNull(web.state.value.url))
        val origin = "http://${endpoint.host}:${endpoint.port}"
        val paired = http(endpoint, "POST", "/api/v1/pair/code", origin = origin,
            body = JSONObject().put("code", web.state.value.pairingCode).toString())
        val cookie = paired.headers["set-cookie"].orEmpty().substringBefore(';')
        val csrf = JSONObject(paired.body).getString("csrfToken")
        openWebSocket(endpoint, origin, cookie).use {
            awaitPhase(WebAdminPhase.ACTIVE)
            fun detail() = JSONObject(http(endpoint, "GET", "/api/v1/accounts/$accountId", cookie = cookie).body)
            val before = detail()
            val cashBefore = before.getJSONArray("cash")
            val recordsBefore = JSONObject(http(endpoint, "GET", "/api/v1/records", cookie = cookie).body).getJSONArray("items").toString()
            val changes = org.json.JSONArray()
            // Reverse request order: editing by stable ID must not reorder the existing accounts.
            for (index in 1 downTo 0) {
                val row = cashBefore.getJSONObject(index)
                changes.put(JSONObject().put("cashAccountId", row.getLong("id"))
                    .put("expectedRevision", row.getLong("revision")).put("currencyCode", "USD")
                    .put("balance", row.getString("balance")).put("name", if (index == 0) "Renamed 储蓄" else row.getString("name"))
                    .put("note", if (index == 0) "First line\n第二行" else ""))
            }
            val body = JSONObject().put("operationId", UUID.randomUUID().toString()).put("dataGeneration", before.getLong("dataGeneration"))
                .put("expectedRevision", before.getJSONObject("account").getLong("revision"))
                .put("name", "Parent").put("cashChanges", changes)
            val saved = http(endpoint, "PUT", "/api/v1/accounts/$accountId", origin = origin, cookie = cookie, csrf = csrf, body = body.toString())
            assertEquals(saved.body, 200, saved.status)
            val edited = detail()
            val cashEdited = edited.getJSONArray("cash")
            assertEquals(2, cashEdited.length())
            for (index in 0..1) {
                assertEquals(cashBefore.getJSONObject(index).getLong("id"), cashEdited.getJSONObject(index).getLong("id"))
                assertEquals(cashBefore.getJSONObject(index).getString("balance"), cashEdited.getJSONObject(index).getString("balance"))
            }
            assertEquals("Renamed 储蓄", cashEdited.getJSONObject(0).getString("name"))
            assertEquals("First line\n第二行", cashEdited.getJSONObject(0).getString("note"))
            // Query raw ledger rows: names in the HTTP read model legitimately change after renaming.
            val recordsAfter = JSONObject(http(endpoint, "GET", "/api/v1/records", cookie = cookie).body).getJSONArray("items")
            val original = org.json.JSONArray(recordsBefore)
            assertEquals(original.length(), recordsAfter.length())
            for (index in 0 until original.length()) {
                for (key in listOf("id", "amount", "businessAtMs", "revision")) {
                    assertEquals(original.getJSONObject(index).get(key), recordsAfter.getJSONObject(index).get(key))
                }
            }
            body.put("operationId", UUID.randomUUID().toString()).put("dataGeneration", edited.getLong("dataGeneration"))
                .put("expectedRevision", edited.getJSONObject("account").getLong("revision"))
                .put("cashChanges", org.json.JSONArray().put(JSONObject().put("currencyCode", "USD").put("balance", "0").put("name", "Third")))
            val added = http(endpoint, "PUT", "/api/v1/accounts/$accountId", origin = origin, cookie = cookie, csrf = csrf, body = body.toString())
            assertEquals(added.body, 200, added.status)
            val finalCash = detail().getJSONArray("cash")
            assertEquals(3, finalCash.length())
            assertEquals("Third", finalCash.getJSONObject(2).getString("name"))
            for (index in 0..1) assertEquals(cashBefore.getJSONObject(index).getLong("id"), finalCash.getJSONObject(index).getLong("id"))
        }
    }

    @Test fun demo_account_deletion_changes_only_temporary_copy_and_reentry_restores_seed() = runBlocking<Unit> {
        val real=sessions.session.value.graph
        real.commands.execute(SaveAccount(UUID.randomUUID().toString(),null,null,"Real test account","",emptyList()))
        val realBefore=real.overview.snapshot()
        sessions.enterDemo()
        val demo=sessions.session.value.graph
        val clean=demo.overview.snapshot()
        assertTrue(clean.accounts.isNotEmpty());assertTrue(clean.cash.isNotEmpty())
        val cash=clean.cash.first()
        val childPreview=demo.commands.previewAccountDeletion(cash.account_id,cash.id)
        demo.commands.execute(DeleteBalanceAccount(UUID.randomUUID().toString(),cash.account_id,cash.id,childPreview.revision,
            DeletionConfirmation(childPreview.ticket,childPreview.code)))
        assertTrue(demo.overview.snapshot().cash.none{it.id==cash.id})
        val parent=clean.accounts.first().id
        val mainPreview=demo.commands.previewAccountDeletion(parent)
        demo.commands.execute(DeleteAccount(UUID.randomUUID().toString(),parent,mainPreview.revision,
            DeletionConfirmation(mainPreview.ticket,mainPreview.code)))
        assertTrue(demo.overview.snapshot().accounts.none{it.id==parent})
        assertEquals(clean.instruments,demo.overview.snapshot().instruments)
        sessions.exitDemo()
        assertEquals(realBefore,sessions.session.value.graph.overview.snapshot())
        sessions.enterDemo()
        val reset=sessions.session.value.graph.overview.snapshot()
        assertEquals(clean,reset)
        sessions.exitDemo()
        assertEquals(realBefore,sessions.session.value.graph.overview.snapshot())
    }

    @Test fun account_deletion_requires_preview_code_and_preserves_global_instruments_over_http() = runBlocking<Unit> {
        val commands=RoomFinancialCommands(database,java.time.Clock.systemUTC())
        fun id()=UUID.randomUUID().toString()
        val parent=commands.execute(SaveAccount(id(),null,null,"Delete test","",listOf(CashBalanceChange("USD",-100,null,name="Cash")))).id
        val cash=RoomOverview(database).snapshot().cash.single().id
        val type=commands.execute(SaveAssetType(id(),null,"Stocks")).id
        val instrument=commands.execute(SaveInstrument(id(),null,null,"Apple","AAPL",type,"USD",1000000)).id
        web.start()
        val endpoint=URI(requireNotNull(web.state.value.url));val origin="http://${endpoint.host}:${endpoint.port}"
        val paired=http(endpoint,"POST","/api/v1/pair/code",origin=origin,body=JSONObject().put("code",web.state.value.pairingCode).toString())
        val cookie=paired.headers["set-cookie"].orEmpty().substringBefore(';');val csrf=JSONObject(paired.body).getString("csrfToken")
        openWebSocket(endpoint,origin,cookie).use {
            awaitPhase(WebAdminPhase.ACTIVE)
            fun post(path:String,body:JSONObject,method:String="POST")=http(endpoint,method,path,origin=origin,cookie=cookie,csrf=csrf,body=body.toString())
            val bypass=post("/api/v1/balance-accounts/$cash",JSONObject().put("operationId",id()).put("accountId",parent).put("expectedRevision",1)
                .put("dataGeneration",database.audit().generation()),"DELETE")
            assertEquals(400,bypass.status)
            val preview=post("/api/v1/account-deletion-preview",JSONObject().put("accountId",parent).put("balanceAccountId",cash))
            assertEquals(200,preview.status)
            val p=JSONObject(preview.body)
            val body=JSONObject().put("operationId",id()).put("dataGeneration",p.getLong("dataGeneration"))
                .put("accountId",parent).put("expectedRevision",p.getLong("revision")).put("ticket",p.getString("ticket")).put("code","bad")
            assertEquals(400,post("/api/v1/balance-accounts/$cash",body,"DELETE").status)
            body.put("code",p.getString("code"))
            assertEquals(200,post("/api/v1/balance-accounts/$cash",body,"DELETE").status)
            assertTrue(RoomOverview(database).snapshot().cash.isEmpty())
            val main=JSONObject(post("/api/v1/account-deletion-preview",JSONObject().put("accountId",parent)).body)
            val result=post("/api/v1/accounts/$parent",JSONObject().put("operationId",id()).put("dataGeneration",main.getLong("dataGeneration"))
                .put("expectedRevision",main.getLong("revision")).put("ticket",main.getString("ticket")).put("code",main.getString("code")),"DELETE")
            assertEquals(result.body,200,result.status)
            assertTrue(RoomOverview(database).snapshot().accounts.isEmpty())
            assertNotNull(database.instruments().instrument(instrument))
        }
    }

    @Test fun account_preferences_and_direct_first_trade_round_trip_over_http() = runBlocking<Unit> {
        val commands=RoomFinancialCommands(database,java.time.Clock.systemUTC())
        fun id()=UUID.randomUUID().toString()
        val type=commands.execute(SaveAssetType(id(),null,"Stocks")).id
        val instrument=commands.execute(SaveInstrument(id(),null,null,"Apple","AAPL",type,"USD",1000000)).id
        web.start()
        val endpoint=URI(requireNotNull(web.state.value.url))
        val origin="http://${endpoint.host}:${endpoint.port}"
        val paired=http(endpoint,"POST","/api/v1/pair/code",origin=origin,body=JSONObject().put("code",web.state.value.pairingCode).toString())
        val cookie=paired.headers["set-cookie"].orEmpty().substringBefore(';')
        val csrf=JSONObject(paired.body).getString("csrfToken")
        openWebSocket(endpoint,origin,cookie).use {
            awaitPhase(WebAdminPhase.ACTIVE)
            var generation=database.audit().generation()
            fun save(path:String,body:JSONObject,method:String="POST"):JSONObject {
                body.put("operationId",id()).put("dataGeneration",generation)
                val response=http(endpoint,method,path,origin=origin,cookie=cookie,csrf=csrf,body=body.toString())
                assertEquals(response.body,200,response.status)
                return JSONObject(response.body).also { generation=it.getLong("dataGeneration") }
            }
            val row=JSONObject().put("currencyCode","USD").put("balance","100").put("name","Reserve")
                .put("includeInAvailableCash",false).put("showOnAccountsPage",false)
            val account=save("/api/v1/accounts",JSONObject().put("name","Broker").put("showDepositSummary",false)
                .put("cashChanges",org.json.JSONArray().put(row))).getLong("id")
            var detail=JSONObject(http(endpoint,"GET","/api/v1/accounts/$account",cookie=cookie).body)
            val cashId=detail.getJSONArray("cash").getJSONObject(0).getLong("id")
            assertFalse(detail.getJSONObject("account").getBoolean("showDepositSummary"))
            assertFalse(detail.getJSONArray("cash").getJSONObject(0).getBoolean("includeInAvailableCash"))
            assertFalse(detail.getJSONArray("cash").getJSONObject(0).getBoolean("showOnAccountsPage"))
            save("/api/v1/accounts/$account",JSONObject().put("name","Renamed").put("expectedRevision",detail.getJSONObject("account").getLong("revision")),"PUT")
            detail=JSONObject(http(endpoint,"GET","/api/v1/accounts/$account",cookie=cookie).body)
            assertFalse(detail.getJSONObject("account").getBoolean("showDepositSummary"))
            val credit=JSONObject().put("currencyCode","USD").put("balance","0").put("name","Card").put("type","CREDIT")
                .put("credit",JSONObject().put("creditLimit","0").put("statementDay",12)
                    .put("dueRule",JSONObject().put("type","AFTER_STATEMENT_DAYS").put("value",20)))
            save("/api/v1/accounts/$account",JSONObject().put("name","Renamed").put("expectedRevision",detail.getJSONObject("account").getLong("revision"))
                .put("cashChanges",org.json.JSONArray().put(credit)),"PUT")
            val trade=JSONObject().put("accountId",account).put("instrumentId",instrument).put("currencyCode","USD")
                .put("direction","BUY").put("quantity","2").put("executionPrice","10").put("fee","0.5")
                .put("occurredAtMs",System.currentTimeMillis()).put("cashLinked",true).put("cashAccountId",cashId)
            save("/api/v1/trades",trade)
            val retry=http(endpoint,"POST","/api/v1/trades",origin=origin,cookie=cookie,csrf=csrf,body=trade.toString())
            assertEquals(409,retry.status) // A stale generation is reconciled through the existing receipt endpoint.
            assertEquals(200,http(endpoint,"GET","/api/v1/operations/${trade.getString("operationId")}",cookie=cookie).status)
            val snapshot=RoomOverview(database).snapshot()
            assertEquals(1,snapshot.positions.size)
            assertEquals(200000000L,snapshot.positions.single().holding_quantity_e8)
            assertEquals(7950L,snapshot.cash.first { it.id==cashId }.balance_minor)
        }
    }

    /** The default class and a deleted instrument's cash read safely over HTTP; the default class keeps its name. */
    @Test fun default_class_and_deleted_instrument_cash_are_served_over_http() = runBlocking<Unit> {
        val commands=RoomFinancialCommands(database,java.time.Clock.systemUTC())
        fun id()=UUID.randomUUID().toString()
        val account=commands.execute(SaveAccount(id(),null,null,"Synthetic broker","",emptyList())).id
        commands.execute(SetCashBalance(id(),account,"CNY",100_000,null))
        val type=commands.execute(SaveAssetType(id(),null,"Synthetic funds")).id
        val instrument=commands.execute(SaveInstrument(id(),null,null,"Synthetic fund","SYNW",type,"CNY",1000000)).id
        val position=commands.execute(CreateInvestmentPosition(id(),account,instrument)).id
        commands.execute(RecordInvestmentTrade(id(),position,dev.valnook.domain.model.Direction.BUY,
            200000000,1000000000,System.currentTimeMillis(),true))
        val preview=commands.previewInstrumentDeletion(instrument)
        commands.execute(DeleteInstrument(id(),instrument,preview.revision,DeletionConfirmation(preview.ticket,preview.code)))
        web.start()
        val endpoint=URI(requireNotNull(web.state.value.url))
        val origin="http://${endpoint.host}:${endpoint.port}"
        val paired=http(endpoint,"POST","/api/v1/pair/code",origin=origin,body=JSONObject().put("code",web.state.value.pairingCode).toString())
        val cookie=paired.headers["set-cookie"].orEmpty().substringBefore(';')
        val csrf=JSONObject(paired.body).getString("csrfToken")
        openWebSocket(endpoint,origin,cookie).use {
            awaitPhase(WebAdminPhase.ACTIVE)
            val types=JSONObject(http(endpoint,"GET","/api/v1/asset-types",cookie=cookie).body)
            val items=(0 until types.getJSONArray("items").length()).map { types.getJSONArray("items").getJSONObject(it) }
            val default=items.single { it.getBoolean("isDefault") }
            assertEquals("未分类",default.getString("name"))
            assertFalse(items.single { it.getString("name")=="Synthetic funds" }.getBoolean("isDefault"))
            val rename=http(endpoint,"PUT","/api/v1/asset-types/${default.getLong("id")}",origin=origin,cookie=cookie,csrf=csrf,
                body=JSONObject().put("operationId",id()).put("dataGeneration",types.getLong("dataGeneration")).put("name","Other").toString())
            assertEquals(rename.body,400,rename.status)
            assertEquals("DEFAULT_TYPE",JSONObject(rename.body).getJSONObject("error").getString("code"))
            // The deleted position is gone; its cash is still listed, as a deleted instrument's trade.
            assertEquals(404,http(endpoint,"GET","/api/v1/positions/$position",cookie=cookie).status)
            val records=http(endpoint,"GET","/api/v1/records",cookie=cookie)
            assertEquals(records.body,200,records.status)
            val listed=JSONObject(records.body).getJSONArray("items")
            assertTrue(records.body,(0 until listed.length()).any { listed.getJSONObject(it).optString("action")=="TRADE_REMOVED" })
        }
    }

    /** Dividends are listed over HTTP, with their amount and cash, but cannot be submitted from the browser. */
    @Test fun dividends_are_shown_but_not_submitted_over_http() = runBlocking<Unit> {
        val commands=RoomFinancialCommands(database,java.time.Clock.systemUTC())
        fun id()=UUID.randomUUID().toString()
        val account=commands.execute(SaveAccount(id(),null,null,"Synthetic broker","",emptyList())).id
        commands.execute(SetCashBalance(id(),account,"CNY",100_000,null))
        val type=commands.execute(SaveAssetType(id(),null,"Synthetic funds")).id
        val instrument=commands.execute(SaveInstrument(id(),null,null,"Synthetic income fund","SYNI",type,"CNY",1000000)).id
        val position=commands.execute(CreateInvestmentPosition(id(),account,instrument)).id
        commands.execute(RecordInvestmentTrade(id(),position,dev.valnook.domain.model.Direction.BUY,
            200000000,1000000000,System.currentTimeMillis()-60_000,false))
        commands.execute(RecordDividend(id(),position,1234,System.currentTimeMillis(),true))
        web.start()
        val endpoint=URI(requireNotNull(web.state.value.url) { "web admin did not start: ${web.state.value}" })
        val origin="http://${endpoint.host}:${endpoint.port}"
        val paired=http(endpoint,"POST","/api/v1/pair/code",origin=origin,body=JSONObject().put("code",web.state.value.pairingCode).toString())
        val cookie=paired.headers["set-cookie"].orEmpty().substringBefore(';')
        val csrf=JSONObject(paired.body).getString("csrfToken")
        openWebSocket(endpoint,origin,cookie).use {
            awaitPhase(WebAdminPhase.ACTIVE)
            val records=JSONObject(http(endpoint,"GET","/api/v1/records",cookie=cookie).body).getJSONArray("items")
            val listed=(0 until records.length()).map { records.getJSONObject(it) }
            val trade=listed.single { it.getString("kind")=="TRADE" && it.getString("action")=="DIVIDEND" }
            assertEquals("12.34",trade.getString("amount"))
            assertEquals("Synthetic income fund",listed.single { it.getString("kind")=="CASH" && it.getString("action")=="DIVIDEND" }
                .getString("objectName"))
            val detail=JSONObject(http(endpoint,"GET","/api/v1/positions/$position",cookie=cookie).body)
            assertTrue(detail.toString(),(0 until detail.getJSONArray("trades").length())
                .any { detail.getJSONArray("trades").getJSONObject(it).getString("action")=="DIVIDEND" })
            // The browser cannot submit a dividend as a trade, even with units and a price that would pass as one.
            val generation=JSONObject(http(endpoint,"GET","/api/v1/asset-types",cookie=cookie).body).getLong("dataGeneration")
            val refused=http(endpoint,"POST","/api/v1/trades",origin=origin,cookie=cookie,csrf=csrf,body=JSONObject()
                .put("operationId",id()).put("dataGeneration",generation).put("accountId",account).put("instrumentId",instrument)
                .put("currencyCode","CNY").put("direction","DIVIDEND").put("quantity","1").put("executionPrice","10").put("fee","0")
                .put("occurredAtMs",System.currentTimeMillis()).put("cashLinked",false).toString())
            assertEquals(refused.body,400,refused.status)
            assertEquals("FORMAT",JSONObject(refused.body).getJSONObject("error").getString("code"))
            // A new buy can set its price as the current one, as on the phone.
            val generationNow=JSONObject(http(endpoint,"GET","/api/v1/asset-types",cookie=cookie).body).getLong("dataGeneration")
            val priced=http(endpoint,"POST","/api/v1/positions/$position/trades",origin=origin,cookie=cookie,csrf=csrf,body=JSONObject()
                .put("operationId",id()).put("dataGeneration",generationNow).put("currencyCode","CNY").put("direction","BUY")
                .put("quantity","1").put("executionPrice","12.5").put("fee","0").put("occurredAtMs",System.currentTimeMillis())
                .put("cashLinked",false).put("setAsCurrentPrice",true).toString())
            assertTrue(priced.body,priced.status in 200..299)
            assertEquals(1_250_000L,database.instruments().instrument(instrument)!!.current_price_e5)
        }
    }

    /**
     * An instrument Finnhub updates daily is listed with its codes and the close's trading day, and none of the
     * browser's three ways to set a price changes it; one with only an EODHD code still takes a typed price.
     */
    @Test fun daily_updated_prices_are_listed_and_refused_over_http() = runBlocking<Unit> {
        // The app dates closes in the device's zone, which the listed close day is read back in.
        val commands=RoomFinancialCommands(database,java.time.Clock.systemDefaultZone())
        fun id()=UUID.randomUUID().toString()
        suspend fun revision(instrument:Long)=database.instruments().instrument(instrument)!!.revision
        val account=commands.execute(SaveAccount(id(),null,null,"Synthetic broker","",emptyList())).id
        val type=commands.execute(SaveAssetType(id(),null,"Synthetic funds")).id
        val daily=commands.execute(SaveInstrument(id(),null,null,"Example index fund","SPY",type,"USD",50_000_000)).id
        val linked=commands.execute(SaveInstrument(id(),null,null,"Example A share","600519",type,"CNY",150_000_000)).id
        val typed=commands.execute(SaveInstrument(id(),null,null,"Example bond fund","SYNB",type,"CNY",1_000_000)).id
        val position=commands.execute(CreateInvestmentPosition(id(),account,daily)).id
        val today=java.time.LocalDate.now().toEpochDay()
        commands.execute(SetInstrumentQuoteLink(id(),daily,revision(daily),InstrumentQuoteLink("SPY.US","SPY",true)))
        database.quotes().saveLocalState(QuoteLocalStateEntity(auto_enabled=true))
        commands.execute(ApplyQuotedCloses(id(),daily,revision(daily),QuoteProviderId.EODHD,listOf(QuotedClose(today-3,49_000_000))))
        // The latest close replaces the price typed when the instrument was added.
        commands.execute(ApplyQuotedCloses(id(),daily,revision(daily),QuoteProviderId.FINNHUB,
            listOf(QuotedClose(today-2,50_125_000)),replaceFrom=today-2))
        commands.execute(SetInstrumentQuoteLink(id(),linked,revision(linked),InstrumentQuoteLink("600519.SHG",null,false)))
        web.start()
        val endpoint=URI(requireNotNull(web.state.value.url) { "web admin did not start: ${web.state.value}" })
        val origin="http://${endpoint.host}:${endpoint.port}"
        val paired=http(endpoint,"POST","/api/v1/pair/code",origin=origin,body=JSONObject().put("code",web.state.value.pairingCode).toString())
        val cookie=paired.headers["set-cookie"].orEmpty().substringBefore(';')
        val csrf=JSONObject(paired.body).getString("csrfToken")
        openWebSocket(endpoint,origin,cookie).use {
            awaitPhase(WebAdminPhase.ACTIVE)
            fun list(path:String)=JSONObject(http(endpoint,"GET",path,cookie=cookie).body).getJSONArray("items")
                .let { a -> (0 until a.length()).map(a::getJSONObject) }
            val items=list("/api/v1/instruments").associateBy { it.getLong("id") }
            items.getValue(daily).let {
                assertEquals("AUTO",it.getString("priceSource"))
                assertEquals("SPY",it.getString("finnhubSymbol")); assertEquals("SPY.US",it.getString("eodhdSymbol"))
                assertEquals("FINNHUB",it.getString("closeSource"))
                assertEquals(java.time.LocalDate.ofEpochDay(today-2).toString(),it.getString("closeDate"))
                assertEquals("501.25000",it.getString("currentPrice"))
            }
            items.getValue(linked).let {
                assertEquals("LINKED",it.getString("priceSource")); assertEquals("600519.SHG",it.getString("eodhdSymbol"))
                assertTrue(it.isNull("finnhubSymbol")); assertTrue(it.isNull("closeSource")); assertTrue(it.isNull("closeDate"))
            }
            items.getValue(typed).let {
                assertEquals("MANUAL",it.getString("priceSource")); assertTrue(it.isNull("eodhdSymbol")); assertTrue(it.isNull("closeDate"))
            }
            assertEquals(listOf("EODHD","FINNHUB"),list("/api/v1/instruments/$daily/prices").map { it.getString("source") })
            suspend fun write(method:String,path:String,body:JSONObject)=http(endpoint,method,path,origin=origin,cookie=cookie,csrf=csrf,
                body=body.put("operationId",id()).put("dataGeneration",database.audit().generation()).toString())
            fun assertSynced(result:HttpResult) {
                assertEquals(result.body,409,result.status)
                assertEquals("PRICE_SYNCED",JSONObject(result.body).getJSONObject("error").getString("code"))
            }
            suspend fun instrument(value:Long,name:String,price:String)=JSONObject().put("expectedRevision",revision(value)).put("name",name)
                .put("symbol",database.instruments().instrument(value)!!.symbol).put("typeId",type)
                .put("currencyCode",database.instruments().instrument(value)!!.currency_code).put("currentPrice",price)
            assertSynced(write("PUT","/api/v1/instrument-prices",JSONObject().put("changes",org.json.JSONArray()
                .put(JSONObject().put("instrumentId",daily).put("expectedRevision",revision(daily)).put("price","510")))))
            assertSynced(write("PUT","/api/v1/instruments/$daily",instrument(daily,"Example index fund","510")))
            assertSynced(write("POST","/api/v1/positions/$position/trades",JSONObject().put("currencyCode","USD").put("direction","BUY")
                .put("quantity","1").put("executionPrice","510").put("fee","0").put("occurredAtMs",System.currentTimeMillis())
                .put("cashLinked",false).put("setAsCurrentPrice",true)))
            assertEquals(50_125_000L,database.instruments().instrument(daily)!!.current_price_e5)
            assertEquals(0,database.trades().replayTrades(position).size)
            // Its name still changes when the price is sent back as it was.
            val renamed=write("PUT","/api/v1/instruments/$daily",instrument(daily,"Example index fund A","501.25"))
            assertEquals(renamed.body,200,renamed.status)
            assertEquals("Example index fund A",database.instruments().instrument(daily)!!.name)
            // Only an EODHD code: the price is typed as before.
            val typedPrice=write("PUT","/api/v1/instrument-prices",JSONObject().put("changes",org.json.JSONArray()
                .put(JSONObject().put("instrumentId",linked).put("expectedRevision",revision(linked)).put("price","1600"))))
            assertEquals(typedPrice.body,200,typedPrice.status)
            assertEquals(160_000_000L,database.instruments().instrument(linked)!!.current_price_e5)
            // With the phone's switch for all daily updates off, this one is typed too, and stays set to update daily.
            database.quotes().saveLocalState(QuoteLocalStateEntity(auto_enabled=false))
            assertEquals("LINKED",list("/api/v1/instruments").single { it.getLong("id")==daily }.getString("priceSource"))
            val unlocked=write("PUT","/api/v1/instruments/$daily",instrument(daily,"Example index fund A","510"))
            assertEquals(unlocked.body,200,unlocked.status)
            assertEquals(51_000_000L,database.instruments().instrument(daily)!!.current_price_e5)
            assertTrue(database.quotes().link(daily)!!.auto_update)
            // A code can be shared, but not left out or taken away.
            fun code(result:HttpResult)=JSONObject(result.body).getJSONObject("error").getString("code")
            val added=JSONObject().put("name","Example fund").put("typeId",type).put("currencyCode","CNY").put("currentPrice","1")
            assertEquals("SYMBOL_REQUIRED",code(write("POST","/api/v1/instruments",JSONObject(added.toString()).put("symbol"," "))))
            assertEquals("SYMBOL_REQUIRED",code(write("PUT","/api/v1/instruments/$linked",
                instrument(linked,"Example A share","1600").put("symbol",""))))
            val repeated=write("POST","/api/v1/instruments",JSONObject(added.toString()).put("symbol","600519"))
            assertTrue(repeated.body,repeated.status in 200..201)
        }
    }

    @Test fun account_groups_are_listed_and_managed_over_http() = runBlocking<Unit> {
        val commands = RoomFinancialCommands(database, java.time.Clock.systemUTC())
        fun id() = UUID.randomUUID().toString()
        val first = commands.execute(SaveAccount(id(), null, null, "Grouped A", "", emptyList())).id
        val second = commands.execute(SaveAccount(id(), null, null, "Grouped B", "", emptyList())).id
        web.start()
        val endpoint = URI(requireNotNull(web.state.value.url))
        val origin = "http://${endpoint.host}:${endpoint.port}"
        val paired = http(endpoint, "POST", "/api/v1/pair/code", origin = origin,
            body = JSONObject().put("code", web.state.value.pairingCode).toString())
        val cookie = paired.headers["set-cookie"].orEmpty().substringBefore(';')
        val csrf = JSONObject(paired.body).getString("csrfToken")
        openWebSocket(endpoint, origin, cookie).use {
            awaitPhase(WebAdminPhase.ACTIVE)
            var generation = database.audit().generation()
            fun send(method: String, path: String, body: JSONObject) = http(endpoint, method, path, origin = origin,
                cookie = cookie, csrf = csrf, body = body.put("dataGeneration", body.optLong("dataGeneration", generation))
                    .put("operationId", body.optString("operationId").ifEmpty { id() }).toString())
            fun save(method: String, path: String, body: JSONObject): JSONObject {
                val response = send(method, path, body)
                assertEquals(response.body, 200, response.status)
                return JSONObject(response.body).also { assertTrue(it.getLong("dataGeneration") > generation); generation = it.getLong("dataGeneration") }
            }
            fun ids(values: org.json.JSONArray) = List(values.length()) { values.getLong(it) }
            fun listed() = JSONObject(http(endpoint, "GET", "/api/v1/accounts", cookie = cookie).body)
            fun groups() = listed().getJSONArray("groups").let { values -> List(values.length()) { values.getJSONObject(it) } }

            val create = JSONObject().put("name", " Brokers ")
            val group = save("POST", "/api/v1/account-groups", create).getLong("id")
            save("POST", "/api/v1/account-groups/$group/accounts", JSONObject().put("accountIds", org.json.JSONArray().put(second).put(first)))
            groups().single { it.getLong("id") == group }.let {
                assertEquals("Brokers", it.getString("name")); assertFalse(it.getBoolean("isDefault"))
                assertEquals(listOf(second, first), ids(it.getJSONArray("accountIds"))); assertEquals("0", it.getString("total"))
            }
            listed().getJSONArray("items").let { items -> List(items.length()) { items.getJSONObject(it) } }
                .filter { it.getLong("id") in setOf(first, second) }.forEach { assertEquals(group, it.getLong("groupId")) }

            save("PUT", "/api/v1/account-groups/$group/accounts/order", JSONObject().put("accountIds", org.json.JSONArray().put(first).put(second)))
            val order = listOf(group) + groups().map { it.getLong("id") }.filter { it != group }
            save("PUT", "/api/v1/account-groups/order", JSONObject().put("groupIds", org.json.JSONArray(order)))
            save("PUT", "/api/v1/account-groups/$group", JSONObject().put("name", "Cards"))
            groups().first().let {
                assertEquals(group, it.getLong("id")); assertEquals("Cards", it.getString("name"))
                assertEquals(listOf(first, second), ids(it.getJSONArray("accountIds")))
            }
            // The account list itself follows the grouped order.
            assertEquals(listOf(first, second), listed().getJSONArray("items").let { items -> List(items.length()) { items.getJSONObject(it).getLong("id") } }.take(2))

            val replay = send("POST", "/api/v1/account-groups", create)
            assertEquals(409, replay.status) // Its generation is stale; the receipt still answers.
            val receipt = JSONObject(http(endpoint, "GET", "/api/v1/operations/${create.getString("operationId")}", cookie = cookie).body)
            assertEquals(group, receipt.getLong("id"))
            assertEquals(409, send("PUT", "/api/v1/account-groups/${AccountGroup.DEFAULT_ID}", JSONObject().put("name", "X")).status)
            assertEquals(400, send("POST", "/api/v1/account-groups", JSONObject().put("name", "   ")).status)
            assertEquals(409, send("PUT", "/api/v1/account-groups/order", JSONObject().put("groupIds", org.json.JSONArray().put(group))).status)
            assertEquals(404, http(endpoint, "GET", "/api/v1/account-groups/$group", cookie = cookie).status)

            save("DELETE", "/api/v1/account-groups/$group", JSONObject())
            assertTrue(groups().none { it.getLong("id") == group })
            assertEquals(listOf(first, second), ids(groups().single { it.getBoolean("isDefault") }.getJSONArray("accountIds")).takeLast(2))
        }
    }

    @Test fun account_group_is_chosen_when_an_account_is_created_or_edited_over_http() = runBlocking<Unit> {
        val commands = RoomFinancialCommands(database, java.time.Clock.systemUTC())
        fun id() = UUID.randomUUID().toString()
        val first = commands.execute(SaveAccount(id(), null, null, "Grouped A", "", emptyList())).id
        web.start()
        val endpoint = URI(requireNotNull(web.state.value.url))
        val origin = "http://${endpoint.host}:${endpoint.port}"
        val paired = http(endpoint, "POST", "/api/v1/pair/code", origin = origin,
            body = JSONObject().put("code", web.state.value.pairingCode).toString())
        val cookie = paired.headers["set-cookie"].orEmpty().substringBefore(';')
        val csrf = JSONObject(paired.body).getString("csrfToken")
        openWebSocket(endpoint, origin, cookie).use {
            awaitPhase(WebAdminPhase.ACTIVE)
            var generation = database.audit().generation()
            fun send(method: String, path: String, body: JSONObject) = http(endpoint, method, path, origin = origin,
                cookie = cookie, csrf = csrf, body = body.put("dataGeneration", generation).put("operationId", id()).toString())
            fun save(method: String, path: String, body: JSONObject): JSONObject {
                val response = send(method, path, body)
                assertEquals(response.body, 200, response.status)
                return JSONObject(response.body).also { generation = it.getLong("dataGeneration") }
            }
            fun detail(account: Long) = JSONObject(http(endpoint, "GET", "/api/v1/accounts/$account", cookie = cookie).body)
                .getJSONObject("account")
            fun members(group: Long) = JSONObject(http(endpoint, "GET", "/api/v1/accounts", cookie = cookie).body)
                .getJSONArray("groups").let { values -> List(values.length()) { values.getJSONObject(it) } }
                .single { it.getLong("id") == group }.getJSONArray("accountIds").let { ids -> List(ids.length()) { ids.getLong(it) } }
            fun edit(account: Long, groupId: Long?) = detail(account).let { old ->
                JSONObject().put("expectedRevision", old.getLong("revision")).put("name", old.getString("name"))
                    .put("note", "edited").put("cashChanges", org.json.JSONArray()).also { if (groupId != null) it.put("groupId", groupId) }
            }

            val group = save("POST", "/api/v1/account-groups", JSONObject().put("name", "Savings")).getLong("id")
            val created = save("POST", "/api/v1/accounts", JSONObject().put("name", "Grouped B").put("groupId", group)).getLong("id")
            assertEquals(group, detail(created).getLong("groupId"))
            val plain = save("POST", "/api/v1/accounts", JSONObject().put("name", "Grouped C")).getLong("id")
            assertEquals(AccountGroup.DEFAULT_ID, detail(plain).getLong("groupId"))
            assertEquals(AccountGroup.DEFAULT_ID, detail(first).getLong("groupId"))

            save("PUT", "/api/v1/accounts/$first", edit(first, group)) // To the end of the chosen group.
            assertEquals(listOf(created, first), members(group))
            save("PUT", "/api/v1/accounts/$first", edit(first, null)) // No group sent: it stays.
            assertEquals(group, detail(first).getLong("groupId"))
            assertEquals(listOf(created, first), members(group))

            save("DELETE", "/api/v1/account-groups/$group", JSONObject())
            val refused = send("POST", "/api/v1/accounts", JSONObject().put("name", "Grouped D").put("groupId", group))
            assertEquals(refused.body, 409, refused.status)
            assertEquals("STALE_RECORD", JSONObject(refused.body).getJSONObject("error").getString("code"))
            JSONObject(http(endpoint, "GET", "/api/v1/accounts", cookie = cookie).body).getJSONArray("items").let { items ->
                assertTrue(List(items.length()) { items.getJSONObject(it).getString("name") }.none { it == "Grouped D" })
            }
        }
    }

    @Test fun batch_price_transaction_rolls_back_and_retries_without_changing_costs() = runBlocking<Unit> {
        val clock = java.time.Clock.systemUTC()
        val commands = RoomFinancialCommands(database, clock)
        fun id() = UUID.randomUUID().toString()
        val type = commands.execute(SaveAssetType(id(), null, "Stocks")).id
        val a = commands.execute(SaveInstrument(id(), null, null, "Apple", "AAPL", type, "USD", 10_000_000)).id
        val b = commands.execute(SaveInstrument(id(), null, null, "Tencent", "00700", type, "HKD", 40_000_000)).id
        repeat(2) { index ->
            val account = commands.execute(SaveAccount(id(), null, null, "Synthetic $index", "", emptyList())).id
            val position = commands.execute(CreateInvestmentPosition(id(), account, a)).id
            commands.execute(RecordInvestmentTrade(id(), position, Direction.BUY, 200_000_000, 10_000_000_000,
                clock.millis(), false, fee_minor = 150))
        }
        val before = RoomOverview(database).snapshot()
        val generation = database.audit().generation()
        fun historyCount() = database.openHelper.readableDatabase.query("SELECT COUNT(*) FROM instrument_price_history").use {
            it.moveToFirst(); it.getLong(0)
        }
        val pricesBefore = historyCount()
        val update = UpdateInstrumentPrices(id(), listOf(InstrumentPriceChange(a, 1, 11_123_456), InstrumentPriceChange(b, 1, 0)))
        val faulty = RoomFinancialCommands(database, clock) { if (it == TransactionPoint.AFTER_BUSINESS) error("Injected failure") }
        assertTrue(runCatching { faulty.execute(update) }.isFailure)
        assertEquals(before.instruments, RoomOverview(database).snapshot().instruments)
        assertEquals(generation, database.audit().generation())
        assertEquals(pricesBefore, historyCount())
        assertEquals(null, commands.operationResult(update.operation_id))
        suspend fun rejected(command: UpdateInstrumentPrices, code: ErrorCode) {
            val error = runCatching { commands.execute(command) }.exceptionOrNull()
            assertTrue(error is DomainException)
            assertEquals(code, (error as DomainException).code)
            assertEquals(generation, database.audit().generation())
            assertEquals(pricesBefore, historyCount())
        }
        rejected(update.copy(operation_id = id(), changes = update.changes.map {
            if (it.instrumentId == b) it.copy(expectedRevision = 99) else it }), ErrorCode.STALE_RECORD)
        rejected(update.copy(operation_id = id(), changes = listOf(update.changes[0], update.changes[0])), ErrorCode.FORMAT)
        rejected(update.copy(operation_id = id(), changes = emptyList()), ErrorCode.FORMAT)
        rejected(update.copy(operation_id = id(), changes = listOf(InstrumentPriceChange(a, 1, -1))), ErrorCode.POSITIVE)
        rejected(update.copy(operation_id = id(), changes = listOf(InstrumentPriceChange(a, 1, Long.MAX_VALUE))), ErrorCode.OVERFLOW)
        rejected(update.copy(operation_id = id(), changes = listOf(InstrumentPriceChange(Long.MAX_VALUE, 1, 0))), ErrorCode.NOT_FOUND)
        val receipt = commands.execute(update, CommandSource.WEB_ADMIN)
        assertEquals(receipt, commands.execute(update.copy(changes = update.changes.reversed()), CommandSource.WEB_ADMIN))
        assertEquals(generation + 1, database.audit().generation())
        assertEquals(pricesBefore + 2, historyCount())
        val after = RoomOverview(database).snapshot()
        assertEquals(11_123_456L, after.instruments.single { it.id == a }.currentPriceE5)
        assertEquals(0L, after.instruments.single { it.id == b }.currentPriceE5)
        assertEquals(before.cash, after.cash)
        after.positions.forEach { position ->
            val old = before.positions.single { it.id == position.id }
            val oldProfit = dev.valnook.domain.calculation.InvestmentProfitCalculator.fromReadModel(old)
            val profit = dev.valnook.domain.calculation.InvestmentProfitCalculator.fromReadModel(position)
            assertEquals(oldProfit.average_cost, profit.average_cost)
            assertEquals(oldProfit.realized, profit.realized)
            assertNotEquals(oldProfit.unrealized, profit.unrealized)
        }
        val audit = requireNotNull(database.audit().eventForOperation(update.operation_id))
        assertEquals("WEB_ADMIN", audit.source)
        assertTrue(audit.before_json!!.contains("10000000"))
        assertTrue(audit.after_json!!.contains("11123456"))
        val conflict = runCatching { commands.execute(update.copy(changes = listOf(InstrumentPriceChange(a, 2, 1)))) }.exceptionOrNull()
        assertEquals(ErrorCode.OPERATION_CONFLICT, (conflict as DomainException).code)
        commands.execute(UpdateInstrumentPrices(id(), listOf(InstrumentPriceChange(a, 2, 11_123_456))))
        assertEquals(pricesBefore + 2, historyCount())
        assertEquals(2L, RoomOverview(database).snapshot().instruments.single { it.id == a }.revision)
    }

    @Test fun batch_price_endpoint_validates_and_exposes_recoverable_receipt() = runBlocking<Unit> {
        val commands = RoomFinancialCommands(database, java.time.Clock.systemUTC())
        val type = commands.execute(SaveAssetType(UUID.randomUUID().toString(), null, "Stocks")).id
        val ids = listOf("Apple", "Tencent").map {
            commands.execute(SaveInstrument(UUID.randomUUID().toString(), null, null, it, it, type, "USD", 1_000_000)).id
        }
        web.start()
        val endpoint = URI(requireNotNull(web.state.value.url))
        val origin = "http://${endpoint.host}:${endpoint.port}"
        val paired = http(endpoint, "POST", "/api/v1/pair/code", origin = origin,
            body = JSONObject().put("code", web.state.value.pairingCode).toString())
        assertEquals(200, paired.status)
        val cookie = paired.headers["set-cookie"].orEmpty().substringBefore(';')
        val csrf = JSONObject(paired.body).getString("csrfToken")
        openWebSocket(endpoint, origin, cookie).use { socket ->
            awaitPhase(WebAdminPhase.ACTIVE)
            listOf("decimal", "theme-boot", "ui", "layout", "router", "forms", "page-accounts", "page-bills", "page-records", "page-investments", "page-stats").forEach {
                assertEquals(200, http(endpoint, "GET", "/$it.js").status)
            }
            val generation = database.audit().generation()
            fun payload(price: String, revision: Long = 1) = JSONObject()
                .put("operationId", UUID.randomUUID().toString()).put("dataGeneration", generation)
                .put("changes", org.json.JSONArray(ids.mapIndexed { index, id ->
                    JSONObject().put("instrumentId", id).put("expectedRevision", if (index == 0) 1 else revision)
                        .put("price", if (index == 0) "20.12345" else price)
                }))
            fun send(body: JSONObject) = http(endpoint, "PUT", "/api/v1/instrument-prices",
                origin = origin, cookie = cookie, csrf = csrf, body = body.toString())
            assertEquals(401, http(endpoint, "PUT", "/api/v1/instrument-prices", origin = origin, body = "{}").status)
            val invalid = send(payload("1.123456"))
            assertEquals(400, invalid.status)
            assertTrue(invalid.body.contains("PRECISION"))
            // A refused value names its field, so the page can point at the input.
            assertEquals("price", JSONObject(invalid.body).getJSONObject("error").getString("field"))
            val separated = JSONObject(send(payload("1,000")).body).getJSONObject("error")
            assertEquals("FORMAT", separated.getString("code"))
            assertEquals("price", separated.getString("field"))
            assertEquals(409, send(payload("2", 99)).status)
            assertEquals(generation, database.audit().generation())
            val body = payload("0")
            val saved = send(body)
            assertEquals(saved.body, 200, saved.status)
            val committed = database.audit().generation()
            sendMaskedText(socket, "{\"type\":\"heartbeat\"}")
            // A repeated HTTP write may hit the generation gate: the operation lookup resolves it.
            assertEquals(409, send(body).status)
            val receipt = http(endpoint, "GET", "/api/v1/operations/${body.getString("operationId")}", cookie = cookie)
            assertEquals(receipt.body, 200, receipt.status)
            assertEquals(committed, database.audit().generation())
            assertEquals(listOf(20_12345L, 0L), RoomOverview(database).snapshot().instruments.map { it.currentPriceE5 })
            // The price trend, oldest first. The saved price is dated by the app's clock, fixed in tests before the
            // day the instrument was made with the real clock, so it comes first.
            val trend = http(endpoint, "GET", "/api/v1/instruments/${ids[0]}/prices", cookie = cookie)
            assertEquals(trend.body, 200, trend.status)
            val points = JSONObject(trend.body).getJSONArray("items").let { a -> (0 until a.length()).map(a::getJSONObject) }
            assertEquals(listOf("20.12345", "10.00000"), points.map { it.getString("price") })
            assertTrue(points.zipWithNext().all { (a, b) -> a.getLong("atMs") < b.getLong("atMs") })
            assertEquals(404, http(endpoint, "GET", "/api/v1/instruments/999999/prices", cookie = cookie).status)
        }
    }

    @Test fun pairing_security_websocket_write_and_revocation_work_over_real_server() = runBlocking<Unit> {
        step("start")
        web.start()
        val waiting = web.state.value
        assertEquals(waiting.error?.name, WebAdminPhase.WAITING, waiting.phase)
        val endpoint = URI(requireNotNull(waiting.url))
        val origin = "http://${endpoint.host}:${endpoint.port}"

        step("static-security")
        val index = http(endpoint, "GET", "/")
        assertEquals(200, index.status)
        assertTrue(index.headers["content-security-policy"].orEmpty().contains("connect-src 'self' ws://${endpoint.host}:${endpoint.port}"))
        assertFalse(index.body.contains("https://"))
        assertEquals("DENY", index.headers["x-frame-options"])
        assertEquals("nosniff", index.headers["x-content-type-options"])
        listOf("app", "core", "session", "icons", "symbols", "ui", "theme-boot").forEach {
            val asset = http(endpoint, "GET", "/$it.js")
            assertEquals(200, asset.status)
            assertTrue(asset.headers["content-type"].orEmpty().contains("javascript"))
        }
        assertEquals(401, http(endpoint, "GET", "/api/v1/account-icons/" + "a".repeat(64)).status)

        assertEquals(401, http(endpoint, "GET", "/api/v1/accounts").status)
        assertEquals(401, http(endpoint, "POST", "/api/v1/accounts", origin = origin, body = "{}").status)
        assertEquals(400, http(endpoint, "GET", "/", host = "evil.example").status)
        assertEquals(403, http(endpoint, "POST", "/api/v1/pair/code",
            body = "{\"code\":\"000000\"}").status)
        assertEquals(400, http(endpoint, "POST", "/api/v1/pair/code", origin = origin, body = "{").status)

        step("pairing")
        val firstCode = requireNotNull(web.state.value.pairingCode)
        val wrongCode = if (firstCode == "000000") "000001" else "000000"
        // A stray wrong code leaves the code on the phone valid; a few in a row change it.
        repeat(dev.valnook.webadmin.WRONG_CODES_BEFORE_ROTATION - 1) {
            val miss = http(endpoint, "POST", "/api/v1/pair/code", origin = origin, body = "{\"code\":\"$wrongCode\"}")
            assertEquals(401, miss.status)
            assertTrue(miss.body, miss.body.contains("PAIR_INVALID"))
            assertEquals(firstCode, web.state.value.pairingCode)
        }
        val wrong = http(endpoint, "POST", "/api/v1/pair/code", origin = origin,
            body = "{\"code\":\"$wrongCode\"}")
        assertEquals(401, wrong.status)
        assertTrue(wrong.body.contains("PAIR_CODE_ROTATED"))
        val currentCode = requireNotNull(web.state.value.pairingCode)
        assertNotEquals(firstCode, currentCode)

        val paired = http(endpoint, "POST", "/api/v1/pair/code", origin = origin,
            body = "{\"code\":\"$currentCode\"}")
        assertEquals(200, paired.status)
        val cookie = paired.headers["set-cookie"].orEmpty().substringBefore(';')
        assertTrue(paired.headers["set-cookie"].orEmpty().contains("HttpOnly"))
        assertTrue(paired.headers["set-cookie"].orEmpty().contains("SameSite=Lax"))
        val csrf = JSONObject(paired.body).getString("csrfToken")

        step("websocket")
        val socket = openWebSocket(endpoint, origin, cookie)
        awaitPhase(WebAdminPhase.ACTIVE)
        sendMaskedText(socket, "{\"type\":\"heartbeat\"}")
        assertEquals(409, http(endpoint, "POST", "/api/v1/pair/code", origin = origin,
            body = "{\"code\":\"123456\"}").status)

        step("write")
        val session = http(endpoint, "GET", "/api/v1/session", cookie = cookie)
        assertEquals(200, session.status)
        assertEquals("REAL", JSONObject(session.body).getString("dataMode"))
        assertEquals(200, http(endpoint, "GET",
            "/api/v1/statistics/history?granularity=DAILY&metric=TOTAL_ASSETS", cookie = cookie).status)
        val distribution = http(endpoint, "GET", "/api/v1/statistics/distribution", cookie = cookie)
        assertEquals(distribution.body, 200, distribution.status)
        assertTrue(JSONObject(distribution.body).has("currencies"))
        // A currency also carries its own amount; accounts are in the base currency only.
        JSONObject(distribution.body).let { body ->
            val currencies = body.getJSONArray("currencies"); val accounts = body.getJSONArray("accounts")
            assertTrue((0 until currencies.length()).all { currencies.getJSONObject(it).has("native") })
            assertTrue((0 until accounts.length()).none { accounts.getJSONObject(it).has("native") })
        }
        val generation = JSONObject(session.body).getLong("dataGeneration")
        val operationId = UUID.randomUUID().toString()
        val createBody = JSONObject().put("operationId", operationId).put("dataGeneration", generation)
            .put("expectedRevision", JSONObject.NULL).put("name", "<script>alert(1)</script>")
            .put("note", "<img src=x onerror=alert(1)>").put("cashChanges", org.json.JSONArray())
            .put("iconChange", JSONObject().put("type", "SYMBOL").put("value", "savings")).toString()
        assertEquals(401, http(endpoint, "POST", "/api/v1/accounts", origin = origin,
            cookie = cookie, body = createBody).status)
        val saved = http(endpoint, "POST", "/api/v1/accounts", origin = origin,
            cookie = cookie, csrf = csrf, body = createBody)
        assertEquals(saved.body, 200, saved.status)
        assertEquals("WEB_ADMIN", database.audit().eventForOperation(operationId)?.source)
        val savedJson = JSONObject(saved.body)
        val details = JSONObject(http(endpoint, "GET", "/api/v1/accounts/${savedJson.getLong("id")}", cookie = cookie).body)
        assertEquals("savings", details.getJSONObject("account").getJSONObject("icon").getString("value"))
        assertEquals(200, http(endpoint, "GET", "/api/v1/operations/$operationId", cookie = cookie).status)
        val staleBody = JSONObject(createBody)
            .put("operationId", UUID.randomUUID().toString())
            .put("dataGeneration", savedJson.getLong("dataGeneration"))
            .put("expectedRevision", 0)
            .put("name", "stale update")
            .toString()
        val stale = http(endpoint, "PUT", "/api/v1/accounts/${savedJson.getLong("id")}", origin = origin,
            cookie = cookie, csrf = csrf, body = staleBody)
        assertEquals(409, stale.status)
        assertTrue(stale.body.contains("STALE_RECORD"))
        val accounts = http(endpoint, "GET", "/api/v1/accounts", cookie = cookie)
        assertTrue(accounts.body.contains("<script>alert(1)</script>"))

        step("limits")
        val oversized = http(endpoint, "POST", "/api/v1/accounts", origin = origin,
            cookie = cookie, csrf = csrf, declaredLength = 262_145)
        assertEquals(413, oversized.status)

        step("disconnect")
        socket.close()
        delay(500)
        assertEquals(WebAdminPhase.ACTIVE, web.state.value.phase)
        assertEquals(200, http(endpoint, "GET", "/api/v1/accounts", cookie = cookie).status)
        assertEquals(200, http(endpoint, "POST", "/api/v1/session/end", origin = origin,
            cookie = cookie, csrf = csrf, body = "{}").status)
        awaitPhase(WebAdminPhase.WAITING)
        assertEquals(401, http(endpoint, "GET", "/api/v1/accounts", cookie = cookie).status)
        step("complete")
    }

    @Test fun demo_mode_serves_and_mutates_only_the_disposable_demo_database() = runBlocking<Unit> {
        val realNames = RoomOverview(database).snapshot().accounts.map { it.name }
        sessions.enterDemo()
        web.start()
        val waiting = web.state.value
        assertEquals(waiting.error?.name, WebAdminPhase.WAITING, waiting.phase)
        val endpoint = URI(requireNotNull(waiting.url))
        val origin = "http://${endpoint.host}:${endpoint.port}"

        val paired = http(endpoint, "POST", "/api/v1/pair/code", origin = origin,
            body = "{\"code\":\"${requireNotNull(waiting.pairingCode)}\"}")
        assertEquals(200, paired.status)
        val cookie = paired.headers["set-cookie"].orEmpty().substringBefore(';')
        val csrf = JSONObject(paired.body).getString("csrfToken")
        val socket = openWebSocket(endpoint, origin, cookie)
        awaitPhase(WebAdminPhase.ACTIVE)

        val session = JSONObject(http(endpoint, "GET", "/api/v1/session", cookie = cookie).body)
        assertEquals("DEMO", session.getString("dataMode"))
        val operationId = UUID.randomUUID().toString()
        val body = JSONObject().put("operationId", operationId)
            .put("dataGeneration", session.getLong("dataGeneration"))
            .put("expectedRevision", JSONObject.NULL)
            .put("name", "Demo browser account")
            .put("note", "Disposable Web data")
            .put("cashChanges", org.json.JSONArray()).toString()
        val saved = http(endpoint, "POST", "/api/v1/accounts", origin = origin,
            cookie = cookie, csrf = csrf, body = body)
        assertEquals(saved.body, 200, saved.status)
        assertTrue(sessions.session.value.graph.overview.snapshot().accounts.any {
            it.name == "Demo browser account"
        })
        assertEquals(realNames, RoomOverview(database).snapshot().accounts.map { it.name })

        socket.close()
        web.stop()
        sessions.exitDemo()
        assertEquals(realNames, RoomOverview(database).snapshot().accounts.map { it.name })
    }

    @Test fun credit_accounts_round_trip_through_web_commands_and_reject_invalid_relations() = runBlocking<Unit> {
        web.start()
        val waiting = web.state.value
        val endpoint = URI(requireNotNull(waiting.url))
        val origin = "http://${endpoint.host}:${endpoint.port}"
        val paired = http(endpoint, "POST", "/api/v1/pair/code", origin = origin,
            body = "{\"code\":\"${requireNotNull(waiting.pairingCode)}\"}")
        assertEquals(200, paired.status)
        val cookie = paired.headers["set-cookie"].orEmpty().substringBefore(';')
        val csrf = JSONObject(paired.body).getString("csrfToken")
        val socket = openWebSocket(endpoint, origin, cookie)
        awaitPhase(WebAdminPhase.ACTIVE)
        var generation = JSONObject(http(endpoint, "GET", "/api/v1/session", cookie = cookie).body)
            .getLong("dataGeneration")

        fun creditChange(name: String, balance: String, sourceId: Long? = null,
            limit: String = "5000.00", cashId: Long? = null, revision: Long? = null, included: Boolean? = null,
            currency: String = "CNY", ratio: String? = null, ratioLimit: String? = null) =
            JSONObject().put("cashAccountId", cashId ?: JSONObject.NULL)
                .put("expectedRevision", revision ?: JSONObject.NULL)
                .put("currencyCode", currency).put("balance", balance).put("name", name).put("note", "Web credit")
                .put("type", "CREDIT").put("credit", JSONObject()
                    .put("limitSourceAccountId", sourceId ?: JSONObject.NULL)
                    .put("creditLimit", if (sourceId == null) limit else JSONObject.NULL)
                    .put("statementDay", 25)
                    .apply { if (included != null) put("statementDayIncluded", included) }
                    .apply { if (ratio != null) put("limitRatio", ratio) }
                    .apply { if (ratioLimit != null) put("ratioLimit", ratioLimit) }
                    .put("dueRule", JSONObject().put("type", "AFTER_STATEMENT_DAYS").put("value", 20)))

        fun createParent(name: String, change: JSONObject): JSONObject {
            val body = JSONObject().put("operationId", UUID.randomUUID().toString())
                .put("dataGeneration", generation).put("expectedRevision", JSONObject.NULL)
                .put("name", name).put("note", "Credit relation test")
                .put("cashChanges", org.json.JSONArray().put(change))
            val response = http(endpoint, "POST", "/api/v1/accounts", origin = origin,
                cookie = cookie, csrf = csrf, body = body.toString())
            assertEquals(response.body, 200, response.status)
            return JSONObject(response.body).also { generation = it.getLong("dataGeneration") }
        }

        // Statement-day spending on the next statement for the root card.
        val rootParent = createParent("Web credit root", creditChange("Root card", "-1200.00", included = false))
        var rootDetail = JSONObject(http(endpoint, "GET", "/api/v1/accounts/${rootParent.getLong("id")}",
            cookie = cookie).body)
        val rootCash = rootDetail.getJSONArray("cash").getJSONObject(0)
        assertEquals("CREDIT", rootCash.getString("type"))
        assertEquals("5000.00", rootCash.getJSONObject("credit").getString("creditLimit"))
        assertEquals("1200", rootCash.getJSONObject("credit").getString("used"))
        assertFalse(rootCash.getJSONObject("credit").getBoolean("statementDayIncluded"))
        // Its billing cycles as the card's page counts them, on the app's clock: nothing spent yet, and no statement
        // before it existed.
        val cycle = rootCash.getJSONObject("credit").getJSONObject("cycle")
        val today = java.time.LocalDate.now(sessions.session.value.graph.clock)
        val expected = dev.valnook.domain.calculation.CreditBillingCalendar.currentCycle(today, 25,
            dev.valnook.domain.model.CreditDueRule.AfterStatementDays(20), statementDayIncluded = false)
        assertEquals(expected.start.toString(), cycle.getJSONObject("current").getString("start"))
        assertEquals(expected.end.toString(), cycle.getJSONObject("current").getString("end"))
        assertEquals(expected.due.toString(), cycle.getJSONObject("current").getString("due"))
        assertEquals("0.00", cycle.getJSONObject("current").getString("netSpent"))
        assertEquals(expected.start.minusDays(1).toString(), cycle.getJSONObject("previous").getString("end"))
        assertTrue(cycle.getJSONObject("previous").isNull("owed"))
        assertTrue(cycle.getJSONObject("previous").isNull("remaining"))

        var rootAccount = rootDetail.getJSONObject("account")
        val addChild = JSONObject().put("operationId", UUID.randomUUID().toString())
            .put("dataGeneration", generation).put("expectedRevision", rootAccount.getLong("revision"))
            .put("name", rootAccount.getString("name")).put("note", rootAccount.getString("note"))
            .put("cashChanges", org.json.JSONArray().put(
                creditChange("Supplementary card", "-300.00", rootCash.getLong("id"))))
        val addedChild = http(endpoint, "PUT", "/api/v1/accounts/${rootParent.getLong("id")}", origin = origin,
            cookie = cookie, csrf = csrf, body = addChild.toString())
        assertEquals(addedChild.body, 200, addedChild.status)
        generation = JSONObject(addedChild.body).getLong("dataGeneration")
        rootDetail = JSONObject(http(endpoint, "GET", "/api/v1/accounts/${rootParent.getLong("id")}",
            cookie = cookie).body)
        val rootCashRows = rootDetail.getJSONArray("cash")
        val childCash = (0 until rootCashRows.length()).map(rootCashRows::getJSONObject)
            .single { it.getString("name") == "Supplementary card" }
        assertEquals(rootCash.getLong("id"), childCash.getJSONObject("credit").getLong("limitSourceAccountId"))
        // Sent without the switch: a new card starts with it on.
        assertTrue(childCash.getJSONObject("credit").getBoolean("statementDayIncluded"))

        fun detail(accountId: Long) = JSONObject(http(endpoint, "GET", "/api/v1/accounts/$accountId",
            cookie = cookie).body)
        fun amount(text: String) = java.math.BigDecimal(text)
        fun rejected(change: JSONObject, code: String) {
            val body = JSONObject().put("operationId", UUID.randomUUID().toString())
                .put("dataGeneration", generation).put("expectedRevision", JSONObject.NULL)
                .put("name", "Rejected shared credit").put("note", "")
                .put("cashChanges", org.json.JSONArray().put(change))
            val response = http(endpoint, "POST", "/api/v1/accounts", origin = origin,
                cookie = cookie, csrf = csrf, body = body.toString())
            assertEquals(response.body, 409, response.status)
            assertTrue(response.body, response.body.contains(code))
        }
        // A ratio only goes with a source in another currency, and such a source needs one.
        rejected(creditChange("Same currency card", "0", rootCash.getLong("id"), ratio = "2"), "CREDIT_SOURCE_CURRENCY")
        rejected(creditChange("Unconverted card", "0", rootCash.getLong("id"), currency = "USD"), "CREDIT_SOURCE_CURRENCY")

        // Another main account shares the root's limit in USD, the ratio given as this card's limit:
        // 5000.00 CNY over 800.00 USD is 1 USD to 6.25 CNY.
        val crossId = createParent("Web credit travel", creditChange("Travel card", "-10.00", rootCash.getLong("id"),
            currency = "USD", ratioLimit = "800.00")).getLong("id")
        var crossDetail = detail(crossId)
        val candidates = crossDetail.getJSONArray("creditSourceCandidates")
        val candidateList = (0 until candidates.length()).map(candidates::getJSONObject)
        val rootCandidate = candidateList.single { it.getLong("id") == rootCash.getLong("id") }
        assertEquals("Web credit root · Root card", rootCandidate.getString("label"))
        assertEquals("CNY", rootCandidate.getString("currencyCode"))
        assertEquals("5000.00", rootCandidate.getString("creditLimit"))
        // A card that shares a limit is never offered as a source.
        assertTrue(candidateList.none { it.getLong("id") == childCash.getLong("id") })
        // The account list offers the same cards, for a new account's first subaccount.
        val listed = JSONObject(http(endpoint, "GET", "/api/v1/accounts", cookie = cookie).body)
            .getJSONArray("creditSourceCandidates").let { rows -> (0 until rows.length()).map { rows.getJSONObject(it).getLong("id") } }
        assertTrue(rootCash.getLong("id") in listed)
        assertTrue(childCash.getLong("id") !in listed)
        var travel = crossDetail.getJSONArray("cash").getJSONObject(0)
        var travelCredit = travel.getJSONObject("credit")
        assertEquals("6.25", travelCredit.getString("limitRatio"))
        assertEquals("Web credit root · Root card", travelCredit.getString("limitSourceName"))
        assertEquals("CNY", travelCredit.getString("limitSourceCurrencyCode"))
        // Used: 1200 + 300 + 10.00 USD x 6.25 = 1562.50 CNY of 5000.00, so 250.00 USD of 800.00.
        assertEquals(0, amount("800").compareTo(amount(travelCredit.getString("totalLimit"))))
        assertEquals(0, amount("250").compareTo(amount(travelCredit.getString("used"))))
        assertEquals(0, amount("550").compareTo(amount(travelCredit.getString("available"))))
        val sharedRoot = detail(rootParent.getLong("id")).getJSONArray("cash").let { rows ->
            (0 until rows.length()).map(rows::getJSONObject).single { it.getLong("id") == rootCash.getLong("id") }
        }.getJSONObject("credit")
        assertEquals(2, sharedRoot.getInt("sharedCount"))
        assertEquals(0, amount("1562.5").compareTo(amount(sharedRoot.getString("used"))))
        val conversion = sharedRoot.getJSONArray("conversions").getJSONObject(0)
        assertEquals("USD", conversion.getString("currencyCode"))
        assertEquals("6.25", conversion.getString("ratio"))

        fun saveTravel(ratio: String?) {
            val account = crossDetail.getJSONObject("account")
            val body = JSONObject().put("operationId", UUID.randomUUID().toString())
                .put("dataGeneration", generation).put("expectedRevision", account.getLong("revision"))
                .put("name", account.getString("name")).put("note", account.getString("note"))
                .put("cashChanges", org.json.JSONArray().put(creditChange("Travel card", "-10.00",
                    rootCash.getLong("id"), cashId = travel.getLong("id"), revision = travel.getLong("revision"),
                    currency = "USD", ratio = ratio)))
            val response = http(endpoint, "PUT", "/api/v1/accounts/$crossId", origin = origin,
                cookie = cookie, csrf = csrf, body = body.toString())
            assertEquals(response.body, 200, response.status)
            generation = JSONObject(response.body).getLong("dataGeneration")
            crossDetail = detail(crossId)
            travel = crossDetail.getJSONArray("cash").getJSONObject(0)
            travelCredit = travel.getJSONObject("credit")
        }
        // Saved without a ratio, as a page that does not touch it sends the card: it keeps the one it has.
        saveTravel(null)
        assertEquals("6.25", travelCredit.getString("limitRatio"))
        // Typed as the ratio itself.
        saveTravel("6.4")
        assertEquals("6.4", travelCredit.getString("limitRatio"))

        rootAccount = rootDetail.getJSONObject("account")
        val invalidChain = JSONObject().put("operationId", UUID.randomUUID().toString())
            .put("dataGeneration", generation).put("expectedRevision", rootAccount.getLong("revision"))
            .put("name", rootAccount.getString("name")).put("note", rootAccount.getString("note"))
            .put("cashChanges", org.json.JSONArray().put(
                creditChange("Invalid chained card", "0", childCash.getLong("id"))))
        val invalidResponse = http(endpoint, "PUT", "/api/v1/accounts/${rootParent.getLong("id")}", origin = origin,
            cookie = cookie, csrf = csrf, body = invalidChain.toString())
        assertEquals(invalidResponse.body, 409, invalidResponse.status)
        assertTrue(invalidResponse.body.contains("CREDIT_SOURCE_CHAIN"))

        rootAccount = rootDetail.getJSONObject("account")
        val edit = JSONObject().put("operationId", UUID.randomUUID().toString())
            .put("dataGeneration", generation).put("expectedRevision", rootAccount.getLong("revision"))
            .put("name", rootAccount.getString("name")).put("note", rootAccount.getString("note"))
            .put("cashChanges", org.json.JSONArray().put(creditChange("Root card", "-1200.00",
                limit = "6000.00", cashId = rootCash.getLong("id"), revision = rootCash.getLong("revision"))))
        val edited = http(endpoint, "PUT", "/api/v1/accounts/${rootParent.getLong("id")}", origin = origin,
            cookie = cookie, csrf = csrf, body = edit.toString())
        assertEquals(edited.body, 200, edited.status)
        generation = JSONObject(edited.body).getLong("dataGeneration")
        rootDetail = JSONObject(http(endpoint, "GET", "/api/v1/accounts/${rootParent.getLong("id")}",
            cookie = cookie).body)
        assertEquals("6000.00", rootDetail.getJSONArray("cash").getJSONObject(0)
            .getJSONObject("credit").getString("creditLimit"))
        // That edit came without the statement-day switch, as an older page sends it: the card keeps it off.
        assertFalse(rootDetail.getJSONArray("cash").getJSONObject(0).getJSONObject("credit").getBoolean("statementDayIncluded"))

        val stale = JSONObject(edit.toString()).put("operationId", UUID.randomUUID().toString())
            .put("dataGeneration", generation)
        val staleResponse = http(endpoint, "PUT", "/api/v1/accounts/${rootParent.getLong("id")}", origin = origin,
            cookie = cookie, csrf = csrf, body = stale.toString())
        assertEquals(staleResponse.body, 409, staleResponse.status)
        assertTrue(JSONObject(staleResponse.body).getJSONObject("error").getBoolean("refreshRequired"))

        // Deleting a shared limit source needs the confirmation code; dependents keep its full limit, a card in another
        // currency over its ratio (6000.00 CNY / 6.4 = 937.50 USD), named with its main account when that differs.
        val previewResponse = http(endpoint, "POST", "/api/v1/account-deletion-preview", origin = origin,
            cookie = cookie, csrf = csrf, body = JSONObject().put("accountId", rootParent.getLong("id"))
                .put("balanceAccountId", rootCash.getLong("id")).toString())
        assertEquals(previewResponse.body, 200, previewResponse.status)
        val preview = JSONObject(previewResponse.body)
        val transfers = preview.getJSONArray("transfers").let { rows ->
            (0 until rows.length()).map(rows::getJSONObject).associateBy { it.getString("name") }
        }
        assertEquals(setOf("Supplementary card", "Web credit travel · Travel card"), transfers.keys)
        assertEquals("6000.00", transfers.getValue("Supplementary card").getString("limit"))
        assertEquals("937.50", transfers.getValue("Web credit travel · Travel card").getString("limit"))
        assertEquals("USD", transfers.getValue("Web credit travel · Travel card").getString("currencyCode"))
        val confirmedDelete = JSONObject().put("operationId", UUID.randomUUID().toString())
            .put("dataGeneration", preview.getLong("dataGeneration")).put("accountId", rootParent.getLong("id"))
            .put("expectedRevision", preview.getLong("revision"))
            .put("ticket", preview.getString("ticket")).put("code", preview.getString("code"))
        val deleteResponse = http(endpoint, "DELETE", "/api/v1/balance-accounts/${rootCash.getLong("id")}",
            origin = origin, cookie = cookie, csrf = csrf, body = confirmedDelete.toString())
        assertEquals(deleteResponse.body, 200, deleteResponse.status)
        rootDetail = JSONObject(http(endpoint, "GET", "/api/v1/accounts/${rootParent.getLong("id")}",
            cookie = cookie).body)
        val remaining = rootDetail.getJSONArray("cash")
        assertEquals(1, remaining.length())
        val inherited = remaining.getJSONObject(0).getJSONObject("credit")
        assertEquals(childCash.getLong("id"), remaining.getJSONObject(0).getLong("id"))
        assertTrue(inherited.isNull("limitSourceAccountId"))
        assertEquals("6000.00", inherited.getString("creditLimit"))
        val released = detail(crossId).getJSONArray("cash").getJSONObject(0).getJSONObject("credit")
        assertTrue(released.isNull("limitSourceAccountId"))
        assertTrue(released.isNull("limitRatio"))
        assertEquals("937.50", released.getString("creditLimit"))
        socket.close()
    }

    @Test fun mobile_browser_bearer_reconnects_without_cookie_or_repairing() = runBlocking<Unit> {
        web.start()
        val waiting = web.state.value
        val endpoint = URI(requireNotNull(waiting.url))
        val origin = "http://${endpoint.host}:${endpoint.port}"
        val paired = http(endpoint, "POST", "/api/v1/pair/code", origin = origin,
            body = "{\"code\":\"${requireNotNull(waiting.pairingCode)}\"}")
        assertEquals(200, paired.status)
        assertTrue(paired.headers["set-cookie"].orEmpty().contains("SameSite=Lax"))
        val pairedBody = JSONObject(paired.body)
        val csrf = pairedBody.getString("csrfToken")
        val sessionToken = pairedBody.getString("sessionToken")
        fun ticket(): String {
            val issued = http(endpoint, "POST", "/api/v1/session/socket-ticket", origin = origin,
                bearer = sessionToken, csrf = csrf, body = "{}")
            assertEquals(200, issued.status)
            return JSONObject(issued.body).getString("ticket")
        }

        // The session secret itself no longer opens a WebSocket from the URL, and a ticket needs the CSRF token.
        assertRefused(openWebSocket(endpoint, origin, cookie = "", ticket = sessionToken))
        assertEquals(401, http(endpoint, "POST", "/api/v1/session/socket-ticket", origin = origin,
            bearer = sessionToken, body = "{}").status)
        // A ticket is issued while the session still waits for its first WebSocket, and opens one connection only.
        val firstTicket = ticket()
        val first = openWebSocket(endpoint, origin, cookie = "", ticket = firstTicket)
        awaitPhase(WebAdminPhase.ACTIVE)
        assertRefused(openWebSocket(endpoint, origin, cookie = "", ticket = firstTicket))
        val replacement = openWebSocket(endpoint, origin, cookie = "", ticket = ticket())
        delay(500)
        assertEquals(WebAdminPhase.ACTIVE, web.state.value.phase)
        assertEquals(200, http(endpoint, "GET", "/api/v1/session", bearer = sessionToken).status)

        first.close()
        replacement.close()
        delay(500)
        assertEquals(WebAdminPhase.ACTIVE, web.state.value.phase)
        assertEquals(200, http(endpoint, "GET", "/api/v1/session", bearer = sessionToken).status)

        val restored = http(endpoint, "POST", "/api/v1/session/resume", origin = origin,
            bearer = sessionToken, body = "{}")
        assertEquals(200, restored.status)
        assertEquals(csrf, JSONObject(restored.body).getString("csrfToken"))
        assertEquals(401, http(endpoint, "POST", "/api/v1/session/resume", origin = origin,
            bearer = "wrong-session-token-that-is-long-enough", body = "{}").status)

        val resumed = openWebSocket(endpoint, origin, cookie = "", ticket = ticket())
        delay(500)
        assertEquals(WebAdminPhase.ACTIVE, web.state.value.phase)
        assertEquals(200, http(endpoint, "GET", "/api/v1/session", bearer = sessionToken).status)
        assertEquals(200, http(endpoint, "POST", "/api/v1/session/end", origin = origin,
            bearer = sessionToken, csrf = csrf, body = "{}").status)
        awaitPhase(WebAdminPhase.WAITING)
        resumed.close()
    }

    @Test fun backgrounding_while_waiting_stops_pairing_before_a_browser_can_activate() = runBlocking<Unit> {
        ActivityScenario.launch(MainActivity::class.java).use { activity ->
            web.start()
            awaitPhase(WebAdminPhase.WAITING)
            activity.moveToState(Lifecycle.State.CREATED)
            awaitPhase(WebAdminPhase.CLOSED)
        }
    }

    @Test fun account_photo_round_trip_preserves_existing_image_and_rejects_invalid_symbols() = runBlocking<Unit> {
        web.start()
        val waiting = web.state.value
        val endpoint = URI(requireNotNull(waiting.url))
        val origin = "http://${endpoint.host}:${endpoint.port}"
        val paired = http(endpoint, "POST", "/api/v1/pair/code", origin = origin,
            body = JSONObject().put("code", waiting.pairingCode).toString())
        val cookie = paired.headers["set-cookie"].orEmpty().substringBefore(';')
        val csrf = JSONObject(paired.body).getString("csrfToken")
        val socket = openWebSocket(endpoint, origin, cookie)
        awaitPhase(WebAdminPhase.ACTIVE)
        val bitmap = android.graphics.Bitmap.createBitmap(256, 256, android.graphics.Bitmap.Config.ARGB_8888)
        bitmap.eraseColor(android.graphics.Color.GRAY)
        val image = ByteArrayOutputStream().also { bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }.toByteArray()
        bitmap.recycle()
        val generation = JSONObject(http(endpoint, "GET", "/api/v1/session", cookie = cookie).body).getLong("dataGeneration")
        val create = JSONObject().put("operationId", UUID.randomUUID().toString()).put("dataGeneration", generation)
            .put("name", "Photo account").put("cashChanges", org.json.JSONArray())
            .put("iconChange", JSONObject().put("type", "IMAGE").put("imageBase64", Base64.getEncoder().encodeToString(image)))
        val response = http(endpoint, "POST", "/api/v1/accounts", origin = origin, cookie = cookie, csrf = csrf, body = create.toString())
        assertEquals(response.body, 200, response.status)
        val receipt = JSONObject(response.body)
        val id = receipt.getLong("id")
        val detail = JSONObject(http(endpoint, "GET", "/api/v1/accounts/$id", cookie = cookie).body).getJSONObject("account")
        val key = detail.getJSONObject("icon").getString("value")
        assertEquals("IMAGE", detail.getJSONObject("icon").getString("type"))
        val photo = http(endpoint, "GET", "/api/v1/account-icons/$key", cookie = cookie)
        assertEquals(200, photo.status)
        assertEquals("image/png", photo.headers["content-type"])
        assertEquals(401, http(endpoint, "GET", "/api/v1/account-icons/$key").status)
        val edit = JSONObject().put("operationId", UUID.randomUUID().toString())
            .put("dataGeneration", receipt.getLong("dataGeneration")).put("expectedRevision", detail.getLong("revision"))
            .put("name", "Renamed photo account").put("cashChanges", org.json.JSONArray())
        val edited = http(endpoint, "PUT", "/api/v1/accounts/$id", origin = origin, cookie = cookie, csrf = csrf, body = edit.toString())
        assertEquals(200, edited.status)
        val preserved = JSONObject(http(endpoint, "GET", "/api/v1/accounts/$id", cookie = cookie).body).getJSONObject("account")
        assertEquals(key, preserved.getJSONObject("icon").getString("value"))
        val invalid = JSONObject(edit.toString()).put("operationId", UUID.randomUUID().toString())
            .put("dataGeneration", JSONObject(edited.body).getLong("dataGeneration"))
            .put("expectedRevision", preserved.getLong("revision"))
            .put("iconChange", JSONObject().put("type", "SYMBOL").put("value", "../arbitrary"))
        assertEquals(400, http(endpoint, "PUT", "/api/v1/accounts/$id", origin = origin, cookie = cookie, csrf = csrf, body = invalid.toString()).status)
        socket.close()
    }

    /**
     * The lock screen ends the session from a scope that is disposed when the phone gets its writes back (the data
     * session is republished). Cancelling the caller at that moment must still close the service, and it must start
     * again afterwards.
     */
    @Test fun stop_finishes_when_its_caller_is_cancelled_midway() = runBlocking<Unit> {
        val (endpoint, origin, cookie) = pairedSession()
        val socket = openWebSocket(endpoint, origin, cookie)
        awaitPhase(WebAdminPhase.ACTIVE)
        val before = sessions.session.value.id
        val stopper = CoroutineScope(Dispatchers.Default).launch { web.stop() }
        withTimeout(5_000) { sessions.session.first { it.id != before } }
        stopper.cancel()
        awaitPhase(WebAdminPhase.CLOSED)
        socket.close()
        web.start()
        awaitPhase(WebAdminPhase.WAITING)
    }

    /** A browser leaving the page (close code 1001) gets a short wait for a reload, not the one for a dropped network. */
    @Test fun closing_the_page_returns_to_waiting_after_a_short_wait() = runBlocking<Unit> {
        val (endpoint, origin, cookie) = pairedSession()
        val socket = openWebSocket(endpoint, origin, cookie)
        awaitPhase(WebAdminPhase.ACTIVE)
        sendMaskedFrame(socket, 0x8, byteArrayOf(0x03, 0xE9.toByte()))
        delay(3_000)
        assertEquals(WebAdminPhase.ACTIVE, web.state.value.phase)
        withTimeout(15_000) { web.state.first { it.phase == WebAdminPhase.WAITING } }
        socket.close()
    }

    private suspend fun pairedSession(): Triple<URI, String, String> {
        web.start()
        val waiting = web.state.value
        val endpoint = URI(requireNotNull(waiting.url))
        val origin = "http://${endpoint.host}:${endpoint.port}"
        val paired = http(endpoint, "POST", "/api/v1/pair/code", origin = origin,
            body = JSONObject().put("code", waiting.pairingCode).toString())
        assertEquals(200, paired.status)
        return Triple(endpoint, origin, paired.headers["set-cookie"].orEmpty().substringBefore(';'))
    }

    @Test fun phone_stays_awake_while_a_session_is_open_and_background_ends_it() = runBlocking<Unit> {
        ActivityScenario.launch(MainActivity::class.java).use { activity ->
            web.start()
            val waiting = web.state.value
            val endpoint = URI(requireNotNull(waiting.url))
            val origin = "http://${endpoint.host}:${endpoint.port}"
            val paired = http(endpoint, "POST", "/api/v1/pair/code", origin = origin,
                body = JSONObject().put("code", waiting.pairingCode).toString())
            val cookie = paired.headers["set-cookie"].orEmpty().substringBefore(';')
            val socket = openWebSocket(endpoint, origin, cookie)
            awaitPhase(WebAdminPhase.ACTIVE)
            delay(1_000)
            activity.onActivity { assertTrue(it.window.attributes.flags and WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON != 0) }
            activity.recreate()
            delay(1_000)
            assertEquals(WebAdminPhase.ACTIVE, web.state.value.phase)
            activity.onActivity { assertTrue(it.window.attributes.flags and WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON != 0) }
            val responder = launch(Dispatchers.IO) { runCatching { respondToProtocolPings(socket) } }
            if (androidx.test.platform.app.InstrumentationRegistry.getArguments().getString("webIdle") == "true") {
                // The production five-minute timer, with heartbeats but no user activity: only with `-e webIdle true`.
                // The idle rule itself is checked with a fake clock in PairingCoordinatorTest.
                repeat(60) {
                    if (web.state.value.phase == WebAdminPhase.ACTIVE) runCatching { sendMaskedText(socket, "heartbeat") }
                    delay(5_000)
                }
            } else web.stop()
            awaitPhase(WebAdminPhase.CLOSED)
            activity.onActivity { assertEquals(0, it.window.attributes.flags and WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) }
            socket.close(); responder.cancelAndJoin()
            web.start()
            val next = web.state.value
            val nextEndpoint = URI(requireNotNull(next.url))
            val nextOrigin = "http://${nextEndpoint.host}:${nextEndpoint.port}"
            val nextPair = http(nextEndpoint, "POST", "/api/v1/pair/code", origin = nextOrigin,
                body = JSONObject().put("code", next.pairingCode).toString())
            val nextSocket = openWebSocket(nextEndpoint, nextOrigin, nextPair.headers["set-cookie"].orEmpty().substringBefore(';'))
            awaitPhase(WebAdminPhase.ACTIVE)
            activity.moveToState(Lifecycle.State.CREATED)
            awaitPhase(WebAdminPhase.CLOSED)
            nextSocket.close()
        }
    }

    /**
     * Bills are read over HTTP as the phone counts them (refunds off the expense, an expense not counted left out) and
     * cannot be written: every write to a bill path answers 404 and changes nothing. All data is synthetic, in March
     * 2025 so other tests' bills stay out of the month.
     */
    @Test fun bills_are_listed_counted_and_read_only_over_http() = runBlocking<Unit> {
        val clock = java.time.Clock.systemDefaultZone()
        val commands = RoomFinancialCommands(database, clock)
        fun id() = UUID.randomUUID().toString()
        val settingsRepo = dev.valnook.data.repository.RoomSettings(database, clock)
        val settings = settingsRepo.observeSettings().first()
        if (settings.baseCurrency == null) settingsRepo.applyChange(SaveFinancialSettings(settings.revision, Currency.of("CNY"), emptyList()))
        val account = commands.execute(SaveAccount(id(), null, null, "Synthetic web bills", "", listOf(
            CashBalanceChange("CNY", 1_000_000, null, name = "Main")))).id
        val cash = RoomOverview(database).snapshot().cash.single { it.account_id == account }.id
        fun category(key: String) = database.openHelper.readableDatabase.query("SELECT id FROM bill_categories WHERE builtin_key=?",
            arrayOf(key)).use { it.moveToFirst(); it.getLong(0) }
        val food = category("food"); val lunch = category("food.lunch"); val shopping = category("shopping")
        val business = category("business"); val pay = category("income.pay")
        val zone = clock.zone
        fun at(month: Int, day: Int) = java.time.LocalDate.of(2025, month, day).atTime(12, 0).atZone(zone).toInstant().toEpochMilli()
        suspend fun save(draft: BillDraft) = commands.execute(SaveBill(id(), null, null, draft)).id
        // Lunch has one tag and the coat two, so the tags add up to more than the month's expense.
        val travel = commands.execute(dev.valnook.domain.repository.SaveBillTag(id(), null, null, "Synthetic travel", "blue")).id
        val client = commands.execute(dev.valnook.domain.repository.SaveBillTag(id(), null, null, "Synthetic client", "green")).id
        val lunchBill = save(BillDraft(BillType.EXPENSE, at(3, 3), 10_500, "CNY", 500, cash, 10_000,
            categoryId = food, subCategoryId = lunch, note = "Synthetic web lunch", tagIds = listOf(travel)))
        val coat = save(BillDraft(BillType.EXPENSE, at(3, 5), 30_000, "CNY", 0, cash, 30_000, categoryId = shopping, note = "Synthetic coat",
            tagIds = listOf(client, travel)))
        val bills = dev.valnook.data.repository.RoomBills(database)
        commands.execute(SettleBill(id(), coat, bills.observeBill(coat).first()!!.revision, BillType.REFUND,
            SettlementDraft(at(3, 9), 10_000, cash, 10_000)))
        val trip = save(BillDraft(BillType.EXPENSE, at(3, 7), 20_000, "CNY", 0, cash, 20_000, categoryId = business,
            countInStats = false, reimbursable = true, counterparty = "Synthetic employer", note = "Synthetic trip"))
        commands.execute(SettleBill(id(), trip, bills.observeBill(trip).first()!!.revision, BillType.REIMBURSEMENT,
            SettlementDraft(at(3, 20), 5_000, cash, 5_000)))
        save(BillDraft(BillType.INCOME, at(3, 10), 100_000, "CNY", 0, cash, 100_000, categoryId = pay, note = "Synthetic pay"))
        save(BillDraft(BillType.TRANSFER, at(3, 12), 2_000, "CNY", 0, cash, 2_000, transferKind = TransferKind.TO_EXTERNAL,
            counterparty = "Synthetic family", note = "Synthetic gift"))
        save(BillDraft(BillType.EXPENSE, at(2, 14), 5_000, "CNY", 0, cash, 5_000, categoryId = food, note = "Synthetic February"))
        web.start()
        val endpoint = URI(requireNotNull(web.state.value.url) { "web admin did not start: ${web.state.value}" })
        val origin = "http://${endpoint.host}:${endpoint.port}"
        val paired = http(endpoint, "POST", "/api/v1/pair/code", origin = origin, body = JSONObject().put("code", web.state.value.pairingCode).toString())
        val cookie = paired.headers["set-cookie"].orEmpty().substringBefore(';')
        val csrf = JSONObject(paired.body).getString("csrfToken")
        openWebSocket(endpoint, origin, cookie).use {
            awaitPhase(WebAdminPhase.ACTIVE)
            fun get(path: String) = http(endpoint, "GET", path, cookie = cookie).also { assertEquals(it.body, 200, it.status) }.body.let(::JSONObject)
            fun notes(value: JSONObject) = value.getJSONArray("items").let { items -> (0 until items.length()).map { items.getJSONObject(it).getString("note") } }
            val march = get("/api/v1/bills?month=2025-03")
            // Fields the page reads.
            listOf("dataGeneration", "month", "baseCurrency", "firstMonth", "lastMonth", "monthCount", "filtered", "totals",
                "previous", "savings", "pending", "items", "days", "cashAccounts").forEach { assertTrue(it, march.has(it)) }
            assertFalse(march.getBoolean("filtered"))
            val totals = march.getJSONObject("totals")
            // 100 for lunch and 300 - 100 refunded for the coat; the trip is not counted.
            assertEquals("300.00", totals.getString("expense")); assertEquals("1000.00", totals.getString("income"))
            assertEquals("700.00", totals.getString("balance"))
            assertEquals("50.00", march.getJSONObject("previous").getString("expense"))
            assertEquals("5.00", march.getString("savings"))
            val coatJson = (0 until march.getJSONArray("items").length()).map { march.getJSONArray("items").getJSONObject(it) }
                .single { it.getLong("id") == coat }
            listOf("type", "occurredAtMs", "amount", "paid", "currencyCode", "cashAccountId", "accountAmount", "categoryId",
                "subCategoryId", "counted", "reimburseState", "refunded", "remaining", "imageCount", "value", "note", "tagIds").forEach {
                assertTrue(it, coatJson.has(it)) }
            assertEquals("100.00", coatJson.getString("refunded")); assertEquals("200.00", coatJson.getString("value"))
            coatJson.getJSONArray("tagIds").let { ids -> assertEquals(setOf(client, travel), (0 until ids.length()).map(ids::getLong).toSet()) }
            // A tag keeps its bills, the coat's refund with them, and counts only them; "none" keeps the untagged.
            val travelled = get("/api/v1/bills?month=2025-03&tag=$travel")
            assertEquals(listOf("", "Synthetic coat", "Synthetic web lunch"), notes(travelled))
            assertTrue(travelled.getBoolean("filtered")); assertEquals("300.00", travelled.getJSONObject("totals").getString("expense"))
            assertEquals(listOf("", "Synthetic gift", "Synthetic pay", "Synthetic trip"), notes(get("/api/v1/bills?month=2025-03&tag=none")))
            assertTrue(notes(get("/api/v1/bills?month=2025-03&query=synthetic%20client")).contains("Synthetic coat"))
            assertEquals(400, http(endpoint, "GET", "/api/v1/bills?month=2025-03&tag=travel", cookie = cookie).status)
            val tags = get("/api/v1/bill-tags").getJSONArray("items")
            assertEquals(setOf("Synthetic travel", "Synthetic client"), (0 until tags.length()).map { tags.getJSONObject(it).getString("name") }.toSet())
            assertEquals(listOf("Synthetic pay"), notes(get("/api/v1/bills?month=2025-03&type=income")))
            // Expense lists the refund and the reimbursement its total nets out, newest first; the total stays.
            fun types(value: JSONObject) = value.getJSONArray("items")
                .let { items -> (0 until items.length()).map { items.getJSONObject(it).getString("type") } }
            val expenses = get("/api/v1/bills?month=2025-03&type=expense")
            assertEquals(listOf("REIMBURSEMENT", "REFUND", "EXPENSE", "EXPENSE", "EXPENSE"), types(expenses))
            assertEquals("300.00", expenses.getJSONObject("totals").getString("expense"))
            assertEquals(listOf("REFUND", "EXPENSE"), types(get("/api/v1/bills?month=2025-03&type=expense&categoryId=$shopping")))
            val foodOnly = get("/api/v1/bills?month=2025-03&categoryId=$food")
            assertEquals(listOf("Synthetic web lunch"), notes(foodOnly))
            // A filter narrows the summary to the bills it keeps, last month's through the same filter.
            assertTrue(foodOnly.getBoolean("filtered"))
            assertEquals("100.00", foodOnly.getJSONObject("totals").getString("expense"))
            assertEquals("0.00", foodOnly.getJSONObject("totals").getString("income"))
            assertEquals("50.00", foodOnly.getJSONObject("previous").getString("expense"))
            assertEquals("5.00", foodOnly.getString("savings"))
            // A search keeps the whole month's summary.
            val searched = get("/api/v1/bills?month=2025-03&categoryId=$food&query=web%20lunch")
            assertFalse(searched.getBoolean("filtered"))
            assertEquals("300.00", searched.getJSONObject("totals").getString("expense"))
            // As on the phone, the reimbursement (no note of its own) is not counted either.
            assertEquals(listOf("", "Synthetic trip"), notes(get("/api/v1/bills?month=2025-03&counted=false")))
            assertEquals(listOf("Synthetic web lunch"), notes(get("/api/v1/bills?month=2025-03&query=web%20lunch")))
            // Searching every month finds February too; searching March alone does not.
            assertEquals(listOf("Synthetic February"), notes(get("/api/v1/bills?month=2025-03&query=Synthetic%20February&scope=all")))
            assertEquals(emptyList<String>(), notes(get("/api/v1/bills?month=2025-03&query=Synthetic%20February")))
            val detail = get("/api/v1/bills/$coat")
            assertEquals("REFUND", detail.getJSONArray("children").getJSONObject(0).getString("type"))
            val refundId = detail.getJSONArray("children").getJSONObject(0).getLong("id")
            assertEquals(coat, get("/api/v1/bills/$refundId").getJSONObject("parent").getLong("id"))
            val trip200 = get("/api/v1/bills/$trip").getJSONObject("bill")
            assertEquals("PARTIAL", trip200.getString("reimburseState")); assertEquals("150.00", trip200.getString("remaining"))
            val stats = get("/api/v1/statistics/bills?month=2025-03")
            // The month range comes along, so a page opened at the statistics can step back to the first bill.
            assertEquals("2025-02", stats.getString("firstMonth"))
            val expense = stats.getJSONObject("expense")
            assertEquals("300.00", stats.getJSONObject("totals").getString("expense"))
            assertEquals("9.68", expense.getString("average")) // 300 over the 31 days of a past month
            val foodShare = (0 until expense.getJSONArray("categories").length()).map { expense.getJSONArray("categories").getJSONObject(it) }
                .single { it.getLong("categoryId") == food }
            assertEquals("100.00", foodShare.getString("value"))
            assertEquals(lunch, foodShare.getJSONArray("subcategories").getJSONObject(0).getLong("categoryId"))
            // Each tag counts every bill it is on: 100 + 200 for travel, 200 for the client; no counted expense is untagged.
            val tagShares = expense.getJSONArray("tags").let { list -> (0 until list.length()).map { list.getJSONObject(it) } }
            assertEquals(listOf(travel to "300.00", client to "200.00"), tagShares.map { it.getLong("tagId") to it.getString("value") })
            assertTrue(expense.getBoolean("tagsOverlap"))
            val categories = get("/api/v1/bill-categories").getJSONArray("items")
            val foodCategory = (0 until categories.length()).map { categories.getJSONObject(it) }.single { it.getLong("id") == food }
            assertEquals("餐饮", foodCategory.getString("nameZh")); assertEquals("Food & drink", foodCategory.getString("nameEn"))
            assertEquals(400, http(endpoint, "GET", "/api/v1/bills?month=2025-13", cookie = cookie).status)
            assertEquals(404, http(endpoint, "GET", "/api/v1/bills/999999999", cookie = cookie).status)
            assertEquals(401, http(endpoint, "GET", "/api/v1/bills").status)
            // No write reaches a bill.
            val generation = march.getLong("dataGeneration")
            val write = JSONObject().put("operationId", id()).put("dataGeneration", generation).put("expectedRevision", 1).toString()
            listOf("POST" to "/api/v1/bills", "PUT" to "/api/v1/bills/$coat", "DELETE" to "/api/v1/bills/$coat").forEach { (method, path) ->
                val refused = http(endpoint, method, path, origin = origin, cookie = cookie, csrf = csrf, body = write)
                assertEquals("$method $path", 404, refused.status)
            }
            assertEquals(generation, database.audit().generation())
            assertNotNull(bills.observeBill(coat).first())
        }
    }

    /** A hand-made balance adjustment is deleted over HTTP like on the phone; a bill's own cash entry is not. */
    @Test fun balance_adjustment_is_deleted_over_http_but_a_bill_entry_is_not() = runBlocking<Unit> {
        val commands = RoomFinancialCommands(database, java.time.Clock.systemUTC())
        fun id() = UUID.randomUUID().toString()
        val account = commands.execute(SaveAccount(id(), null, null, "Synthetic web adjustments", "", emptyList())).id
        commands.execute(SetCashBalance(id(), account, "CNY", 20_000, null))
        val cash = RoomOverview(database).snapshot().cash.single { it.account_id == account }.id
        commands.execute(SaveBill(id(), null, null, BillDraft(BillType.EXPENSE, System.currentTimeMillis() - 60_000, 1_500, "CNY", 0,
            cash, 1_500, categoryId = database.openHelper.readableDatabase.query("SELECT id FROM bill_categories WHERE builtin_key='food'")
                .use { it.moveToFirst(); it.getLong(0) }, note = "Synthetic adjustment bill")))
        web.start()
        val endpoint = URI(requireNotNull(web.state.value.url) { "web admin did not start: ${web.state.value}" })
        val origin = "http://${endpoint.host}:${endpoint.port}"
        val paired = http(endpoint, "POST", "/api/v1/pair/code", origin = origin, body = JSONObject().put("code", web.state.value.pairingCode).toString())
        val cookie = paired.headers["set-cookie"].orEmpty().substringBefore(';')
        val csrf = JSONObject(paired.body).getString("csrfToken")
        openWebSocket(endpoint, origin, cookie).use {
            awaitPhase(WebAdminPhase.ACTIVE)
            val listed = JSONObject(http(endpoint, "GET", "/api/v1/records?accountId=$account", cookie = cookie).body).getJSONArray("items")
                .let { items -> (0 until items.length()).map { items.getJSONObject(it) } }
            val adjustment = listed.single { it.getString("action") == "CASH_SET" }
            val billEntry = listed.single { it.getString("action") == "BILL" }
            suspend fun delete(record: JSONObject, revision: Long) = http(endpoint, "DELETE", "/api/v1/cash-entries/${record.getLong("id")}",
                origin = origin, cookie = cookie, csrf = csrf, body = JSONObject().put("operationId", id())
                    .put("dataGeneration", database.audit().generation()).put("expectedRevision", revision).toString())
            assertEquals(409, delete(adjustment, adjustment.getLong("revision") + 5).status)
            val refused = delete(billEntry, billEntry.getLong("revision"))
            assertEquals(refused.body, 400, refused.status)
            assertEquals("SOURCE_RECORD", JSONObject(refused.body).getJSONObject("error").getString("code"))
            val deleted = delete(adjustment, adjustment.getLong("revision"))
            assertEquals(deleted.body, 200, deleted.status)
            // The 200.00 set by hand is gone; the bill's 15.00 is still taken.
            assertEquals(-1_500L, RoomOverview(database).snapshot().cash.single { it.id == cash }.balance_minor)
        }
    }

    @Test fun deposit_is_deleted_over_http_with_its_cash_moved_back() = runBlocking<Unit> {
        val commands = RoomFinancialCommands(database, java.time.Clock.systemUTC())
        fun id() = UUID.randomUUID().toString()
        val account = commands.execute(SaveAccount(id(), null, null, "Synthetic web deposits", "", emptyList())).id
        commands.execute(SetCashBalance(id(), account, "CNY", 50_000, null))
        val cash = RoomOverview(database).snapshot().cash.single { it.account_id == account }.id
        val today = java.time.LocalDate.now(java.time.ZoneOffset.UTC).toEpochDay()
        val deposit = commands.execute(OpenTermDeposit(id(), account, "CNY", 30_000, dev.valnook.domain.money.DecimalRules.parse_e8("2"),
            today - 10, today + 80, true, cash)).id
        web.start()
        val endpoint = URI(requireNotNull(web.state.value.url) { "web admin did not start: ${web.state.value}" })
        val origin = "http://${endpoint.host}:${endpoint.port}"
        val paired = http(endpoint, "POST", "/api/v1/pair/code", origin = origin, body = JSONObject().put("code", web.state.value.pairingCode).toString())
        val cookie = paired.headers["set-cookie"].orEmpty().substringBefore(';')
        val csrf = JSONObject(paired.body).getString("csrfToken")
        openWebSocket(endpoint, origin, cookie).use {
            awaitPhase(WebAdminPhase.ACTIVE)
            val listed = JSONObject(http(endpoint, "GET", "/api/v1/accounts/$account", cookie = cookie).body).getJSONArray("deposits")
            assertEquals(1, listed.length())
            val revision = listed.getJSONObject(0).getLong("revision")
            suspend fun body(revision: Long, operationId: String = id()) = JSONObject().put("operationId", operationId)
                .put("dataGeneration", database.audit().generation()).put("expectedRevision", revision).toString()
            val stale = http(endpoint, "DELETE", "/api/v1/deposits/$deposit", origin = origin, cookie = cookie, csrf = csrf, body = body(revision + 1))
            assertEquals(stale.body, 409, stale.status)
            assertEquals(20_000L, RoomOverview(database).snapshot().cash.single { it.id == cash }.balance_minor)
            val operationId = id()
            val deleted = http(endpoint, "DELETE", "/api/v1/deposits/$deposit", origin = origin, cookie = cookie, csrf = csrf,
                body = body(revision, operationId))
            assertEquals(deleted.body, 200, deleted.status)
            // The principal taken at opening is back, and the account lists no deposit.
            assertEquals(50_000L, RoomOverview(database).snapshot().cash.single { it.id == cash }.balance_minor)
            assertEquals(0, JSONObject(http(endpoint, "GET", "/api/v1/accounts/$account", cookie = cookie).body)
                .getJSONArray("deposits").length())
            val receipt = JSONObject(http(endpoint, "GET", "/api/v1/operations/$operationId", cookie = cookie).body)
            assertEquals("TERM_DEPOSIT", receipt.getString("kind"))
            assertEquals(deposit, receipt.getLong("id"))
        }
    }

    private fun step(name: String) = Log.i("WebAdminE2E", "STEP $name")

    private suspend fun awaitPhase(expected: WebAdminPhase) {
        repeat(100) {
            if (web.state.value.phase == expected) return
            delay(50)
        }
        throw AssertionError("Expected $expected but was ${web.state.value}")
    }

    private fun http(
        endpoint: URI,
        method: String,
        path: String,
        origin: String? = null,
        cookie: String? = null,
        bearer: String? = null,
        csrf: String? = null,
        body: String = "",
        host: String = "${endpoint.host}:${endpoint.port}",
        declaredLength: Int? = null
    ): HttpResult = Socket(endpoint.host, endpoint.port).use { socket ->
        socket.soTimeout = 10_000
        val bytes = body.toByteArray(Charsets.UTF_8)
        val request = buildString {
            append("$method $path HTTP/1.1\r\nHost: $host\r\nConnection: close\r\n")
            origin?.let { append("Origin: $it\r\n") }
            cookie?.let { append("Cookie: $it\r\n") }
            bearer?.let { append("Authorization: Bearer $it\r\n") }
            csrf?.let { append("X-Valnook-CSRF: $it\r\n") }
            if (method != "GET") append("Content-Type: application/json\r\nContent-Length: ${declaredLength ?: bytes.size}\r\n")
            append("\r\n")
        }.toByteArray(Charsets.US_ASCII)
        socket.getOutputStream().write(request)
        if (declaredLength == null && bytes.isNotEmpty()) socket.getOutputStream().write(bytes)
        socket.getOutputStream().flush()
        readHttp(socket)
    }

    private fun readHttp(socket: Socket): HttpResult {
        val input = socket.getInputStream()
        val headerBytes = ByteArrayOutputStream()
        var tail = ""
        while (!tail.endsWith("\r\n\r\n")) {
            val next = input.read()
            if (next < 0) throw AssertionError("Incomplete HTTP response")
            headerBytes.write(next)
            tail = (tail + next.toChar()).takeLast(4)
        }
        val head = headerBytes.toString(Charsets.ISO_8859_1.name()).removeSuffix("\r\n\r\n").split("\r\n")
        val headers = head.drop(1).mapNotNull { line -> line.indexOf(':').takeIf { it > 0 }?.let {
            line.substring(0, it).lowercase() to line.substring(it + 1).trim()
        } }.toMap()
        val length = headers["content-length"]?.toIntOrNull() ?: 0
        val body = ByteArray(length)
        var offset = 0
        while (offset < body.size) {
            val count = input.read(body, offset, body.size - offset)
            if (count < 0) throw AssertionError("Incomplete HTTP body")
            offset += count
        }
        return HttpResult(head.first().split(' ')[1].toInt(), headers, body.toString(Charsets.UTF_8))
    }

    private fun openWebSocket(endpoint: URI, origin: String, cookie: String, ticket: String? = null): Socket {
        val socket = Socket(endpoint.host, endpoint.port).apply { soTimeout = 10_000 }
        val key = Base64.getEncoder().encodeToString(ByteArray(16).also(SecureRandom()::nextBytes))
        val target = "/ws/v1/session" + ticket?.let { "?ticket=$it" }.orEmpty()
        val request = "GET $target HTTP/1.1\r\nHost: ${endpoint.host}:${endpoint.port}\r\n" +
            "Origin: $origin\r\n" + cookie.takeIf { it.isNotBlank() }?.let { "Cookie: $it\r\n" }.orEmpty() +
            "Upgrade: websocket\r\nConnection: Upgrade\r\n" +
            "Sec-WebSocket-Key: $key\r\nSec-WebSocket-Version: 13\r\n\r\n"
        socket.getOutputStream().write(request.toByteArray(Charsets.US_ASCII)); socket.getOutputStream().flush()
        val header = ByteArrayOutputStream()
        var tail = ""
        while (!tail.endsWith("\r\n\r\n")) {
            val next = socket.getInputStream().read()
            if (next < 0) break
            header.write(next); tail = (tail + next.toChar()).takeLast(4)
        }
        assertTrue(header.toString(Charsets.ISO_8859_1.name()).startsWith("HTTP/1.1 101"))
        return socket
    }

    /** A refused session still completes the upgrade, then the server closes at once with a policy close. */
    private fun assertRefused(socket: Socket) = socket.use {
        val input = it.getInputStream()
        val first = input.read()
        val payload = ByteArray(input.read() and 0x7f).also { value -> readFully(input, value) }
        assertEquals(0x8, first and 0x0f)
        assertEquals(1008, ((payload[0].toInt() and 0xff) shl 8) or (payload[1].toInt() and 0xff))
    }

    private fun sendMaskedText(socket: Socket, value: String) {
        val payload = value.toByteArray(Charsets.UTF_8)
        sendMaskedFrame(socket, 0x1, payload)
    }

    private fun respondToProtocolPings(socket: Socket) {
        val input = socket.getInputStream()
        while (!Thread.currentThread().isInterrupted) {
            val first = input.read()
            if (first < 0) return
            val second = input.read()
            if (second < 0) return
            val masked = second and 0x80 != 0
            val baseLength = second and 0x7f
            val length = when (baseLength) {
                126 -> (input.read() shl 8) or input.read()
                127 -> {
                    var value = 0L
                    repeat(8) { value = (value shl 8) or input.read().toLong() }
                    require(value <= Int.MAX_VALUE)
                    value.toInt()
                }
                else -> baseLength
            }
            val mask = if (masked) ByteArray(4).also { readFully(input, it) } else null
            val payload = ByteArray(length).also { readFully(input, it) }
            mask?.let { key -> payload.indices.forEach { payload[it] =
                (payload[it].toInt() xor key[it % key.size].toInt()).toByte() } }
            when (first and 0x0f) {
                0x9 -> sendMaskedFrame(socket, 0xA, payload)
                0x8 -> return
            }
        }
    }

    private fun readFully(input: java.io.InputStream, target: ByteArray) {
        var offset = 0
        while (offset < target.size) {
            val count = input.read(target, offset, target.size - offset)
            if (count < 0) throw java.io.EOFException()
            offset += count
        }
    }

    private fun sendMaskedFrame(socket: Socket, opcode: Int, payload: ByteArray) {
        val mask = ByteArray(4).also(SecureRandom()::nextBytes)
        require(payload.size < 126)
        val frame = ByteArray(2 + 4 + payload.size)
        frame[0] = (0x80 or opcode).toByte(); frame[1] = (0x80 or payload.size).toByte()
        mask.copyInto(frame, 2)
        payload.indices.forEach { frame[6 + it] = (payload[it].toInt() xor mask[it % 4].toInt()).toByte() }
        socket.getOutputStream().write(frame); socket.getOutputStream().flush()
    }

    private data class HttpResult(val status: Int, val headers: Map<String, String>, val body: String)
}
