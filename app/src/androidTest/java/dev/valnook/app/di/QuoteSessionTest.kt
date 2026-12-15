package dev.valnook.app.di

import android.os.ParcelFileDescriptor
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.valnook.data.database.InstrumentPriceEntity
import dev.valnook.data.database.QuoteGapEntity
import dev.valnook.data.database.QuoteGapStatus
import dev.valnook.data.database.QuoteLocalStateEntity
import dev.valnook.data.database.ValnookDatabase
import dev.valnook.domain.model.DomainException
import dev.valnook.domain.model.ErrorCode
import dev.valnook.domain.quote.QuoteGap
import dev.valnook.domain.quote.QuoteKeySave
import dev.valnook.domain.quote.QuoteProviderId
import dev.valnook.domain.quote.QuoteSync
import dev.valnook.domain.quote.QuoteSyncException
import dev.valnook.domain.quote.QuoteSyncNotice
import dev.valnook.domain.quote.QuoteSyncStatus
import dev.valnook.domain.quote.UnavailableQuoteSync
import dev.valnook.domain.repository.SaveAccount
import dev.valnook.quote.QuoteSyncEngine
import dev.valnook.quote.QuoteSyncOutcome
import dev.valnook.quote.QuoteSyncTrigger
import dev.valnook.quote.QuoteWriteGate
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/** Price data belongs to the real data: the demo never goes online, and clearing data takes the keys and the state. */
@RunWith(AndroidJUnit4::class)
class QuoteSessionTest {
    /** Records what the session asks of the engine; its actions write through the session's gate and nothing else. */
    private class RecordingEngine : QuoteSyncEngine {
        val calls = mutableListOf<String>()
        lateinit var background: QuoteWriteGate
        override fun observeStatus(): Flow<QuoteSyncStatus> = flowOf(QuoteSyncStatus(available = true))
        override fun observeNotice(): Flow<QuoteSyncNotice?> = flowOf(null)
        override fun consumeNotice(id: String) { calls += "consume:$id" }
        override fun observeGaps(): Flow<List<QuoteGap>> = flowOf(emptyList())
        override fun attach(gate: QuoteWriteGate) { calls += "attach"; background = gate }
        override fun request(trigger: QuoteSyncTrigger) { calls += "request:$trigger" }
        override suspend fun sync(trigger: QuoteSyncTrigger): QuoteSyncOutcome {
            calls += "sync:$trigger"
            return QuoteSyncOutcome.SKIPPED
        }
        override fun actions(gate: QuoteWriteGate): QuoteSync = object : QuoteSync by UnavailableQuoteSync {
            override fun observeStatus() = this@RecordingEngine.observeStatus()
            override suspend fun setAutoEnabled(on: Boolean) = gate.write { calls += "switch:$on" }
            override suspend fun saveKey(provider: QuoteProviderId, key: String): QuoteKeySave {
                gate.write { calls += "key:$provider" }
                return QuoteKeySave()
            }
        }
    }

    private val context = ApplicationProvider.getApplicationContext<android.content.Context>()
    private val clock = Clock.fixed(Instant.parse("2026-12-08T23:00:00Z"), ZoneOffset.UTC)
    private lateinit var database: ValnookDatabase
    private lateinit var graph: DatabaseGraph
    private val engine = RecordingEngine()
    private lateinit var manager: AppSessionManager

    @Before
    fun prepare() {
        database = Room.inMemoryDatabaseBuilder(context, ValnookDatabase::class.java).addCallback(ValnookDatabase.seed).build()
        graph = createDatabaseGraph(context, database, clock, currentBuildInfo(), persistentPrivateCards = false)
        manager = AppSessionManager(context, graph, database, clock, quoteEngine = engine)
    }

    @After
    fun close() {
        runBlocking { manager.exitDemo() }
        database.close()
    }

    @Test
    fun the_real_session_asks_on_start_and_writes_through_its_gate() = runBlocking {
        assertEquals(listOf("attach"), engine.calls)
        manager.requestQuoteSync()
        val sync = manager.session.value.graph.quoteSync
        sync.setAutoEnabled(true)
        sync.saveKey(QuoteProviderId.FINNHUB, "synthetic")
        assertEquals(listOf("attach", "request:START", "switch:true", "key:FINNHUB"), engine.calls)
        assertTrue(sync.observeStatus().first().available)
    }

    @Test
    fun the_demo_never_asks_and_offers_no_action() = runBlocking {
        manager.enterDemo()
        engine.calls.clear()
        val demo = manager.session.value.graph.quoteSync
        manager.requestQuoteSync()
        demo.setAutoEnabled(true)
        demo.refreshNow()
        assertTrue(runCatching { demo.account() }.exceptionOrNull() is QuoteSyncException)
        assertTrue(runCatching { demo.fetchHistory(1) }.exceptionOrNull() is QuoteSyncException)
        assertTrue(engine.calls.toString(), engine.calls.isEmpty())
        assertFalse(demo.observeStatus().first().available)
    }

    @Test
    fun a_write_needs_the_current_session() = runBlocking {
        val stale = manager.session.value.graph.quoteSync
        manager.enterDemo()
        manager.exitDemo()
        val error = runCatching { stale.setAutoEnabled(true) }.exceptionOrNull()
        assertTrue(error.toString(), error is DomainException)
        assertFalse(engine.calls.any { it.startsWith("switch") })
    }

    private fun account(name: String) = SaveAccount(UUID.randomUUID().toString(), null, null, name, "", emptyList())

    /** A background update: it moves the data on, as a stored price does. */
    private suspend fun update(onWrite: () -> Unit = {}) = engine.background.write {
        onWrite()
        database.audit().advanceGeneration(clock.millis())
    }

    @Test
    fun an_update_waits_while_a_restore_asks_for_its_code() = runBlocking {
        val portability = manager.session.value.graph.portability
        val file = ByteArrayOutputStream().also { portability.createBackup(UUID.randomUUID().toString(), it) }.toByteArray()
        val preview = portability.prepareRestore(ByteArrayInputStream(file), "synthetic.val_backup")
        update()
        val challenge = portability.issueRestoreChallenge(preview.candidateId)
        var wrote = false
        val waiting = launch(Dispatchers.IO) { update { wrote = true } }
        delay(500)
        assertFalse(wrote)
        // The code still holds, and the update goes on once the restore is through.
        portability.commitRestore(preview.candidateId, challenge.value, challenge.value)
        withTimeout(10_000) { waiting.join() }
        assertTrue(wrote)

        // Cancelled instead of answered: it goes on as well.
        val current = manager.session.value.graph.portability
        val second = current.prepareRestore(ByteArrayInputStream(file), "synthetic.val_backup")
        current.issueRestoreChallenge(second.candidateId)
        val next = launch(Dispatchers.IO) { update() }
        delay(200)
        assertTrue(next.isActive)
        current.cancelRestore(second.candidateId)
        withTimeout(10_000) { next.join() }
    }

    @Test
    fun a_web_page_opened_before_an_update_can_still_be_saved() = runBlocking {
        manager.reserveWebAdminServer("server")
        val lease = manager.acquireWebWriteLease("web")
        update()
        update()
        val saved = manager.executeWebCommand("web", lease.dataGeneration, account("Synthetic web account"))
        // Behind another change made on the web itself, the page is out of date as before.
        val error = runCatching {
            manager.executeWebCommand("web", lease.dataGeneration, account("Synthetic late account"))
        }.exceptionOrNull()
        assertEquals(ErrorCode.STALE_RECORD, (error as DomainException).code)
        update()
        manager.executeWebCommand("web", saved.dataGeneration, account("Synthetic second account"))
        manager.releaseWebWriteLease("web")
        manager.releaseWebAdminServer("server")
    }

    @Test
    fun closes_are_dated_again_when_the_device_changes_its_time_zone() = runBlocking {
        val day = 20_430L
        // The start itself notes the zone; from there on only the change can date anything.
        withTimeout(10_000) { while (database.quotes().localState()?.closes_zone != "Z") delay(20) }
        database.openHelper.writableDatabase.apply {
            execSQL("INSERT INTO asset_types(id,name,normalized_name,created_at_ms,updated_at_ms) VALUES (91,'Synthetic','synthetic',1,1)")
            execSQL("""INSERT INTO instruments(id,asset_type_id,name,symbol,currency_code,current_price_e5,currency_locked,revision,
                symbol_locked,price_updated_at_ms,created_at_ms,updated_at_ms) VALUES (91,91,'Synthetic fund','SPY','USD',1,0,1,0,2,1,2)""")
        }
        // Dated in Shanghai, eight hours early, where the device was before.
        database.statistics().insertPrice(InstrumentPriceEntity(instrument_id = 91, price_e5 = 100, currency_code = "USD",
            effective_at_ms = day * 86_400_000 - 28_800_000, created_at_ms = 1, source = "FINNHUB", close_day = day))
        database.quotes().saveLocalState(QuoteLocalStateEntity(closes_zone = "Asia/Shanghai"))
        val automation = InstrumentationRegistry.getInstrumentation().uiAutomation
        fun shell(command: String) = ParcelFileDescriptor.AutoCloseInputStream(automation.executeShellCommand(command))
            .use { it.readBytes().decodeToString().trim() }
        val before = shell("getprop persist.sys.timezone")
        try {
            shell("cmd alarm set-timezone ${if (before == "Asia/Tokyo") "Asia/Seoul" else "Asia/Tokyo"}")
            // The session's own clock is at UTC, whichever zone the device went to.
            withTimeout(10_000) {
                while (database.quotes().latestPrice(91)!!.effective_at_ms != day * 86_400_000) delay(50)
            }
            assertEquals("Z", database.quotes().localState()!!.closes_zone)
            assertEquals(day * 86_400_000, database.instruments().instrument(91)!!.price_updated_at_ms)
        } finally {
            shell("cmd alarm set-timezone $before")
        }
    }

    @Test
    fun clearing_data_removes_both_keys_and_the_price_data_state() = runBlocking {
        graph.quoteKeys.write(QuoteProviderId.EODHD, "synthetic-eodhd")
        graph.quoteKeys.write(QuoteProviderId.FINNHUB, "synthetic-finnhub")
        database.quotes().saveLocalState(QuoteLocalStateEntity(auto_enabled = true, finnhub_key_verified = true,
            last_checked_day = 20_430))
        database.quotes().insertGaps(listOf(QuoteGapEntity(instrument_id = 1, from_day = 20_428, to_day = 20_429,
            status = QuoteGapStatus.PENDING, created_at_ms = 0)))
        val challenge = manager.issueClearChallenge()
        manager.clearRealData(challenge, challenge)
        assertTrue(graph.quoteKeys.saved.value.isEmpty())
        assertNull(graph.quoteKeys.read(QuoteProviderId.EODHD))
        assertNull(graph.quoteKeys.read(QuoteProviderId.FINNHUB))
        // The zone may be noted again as the app starts; nothing else is left.
        assertEquals(QuoteLocalStateEntity(), (database.quotes().localState() ?: QuoteLocalStateEntity()).copy(closes_zone = null))
        assertTrue(database.quotes().pendingGaps().isEmpty())
    }
}
