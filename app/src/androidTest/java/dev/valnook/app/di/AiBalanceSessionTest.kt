package dev.valnook.app.di

import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.valnook.data.database.ValnookDatabase
import dev.valnook.domain.ai.AiBalanceConsent
import dev.valnook.domain.ai.AiRules
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * The consent to send balances to the AI stays on this device: a restored backup, whose AI settings may name the same
 * address, does not bring it back, and clearing all data takes it.
 */
@RunWith(AndroidJUnit4::class)
class AiBalanceSessionTest {
    private val context = ApplicationProvider.getApplicationContext<android.content.Context>()
    private val clock = Clock.fixed(Instant.parse("2026-12-17T02:00:00Z"), ZoneOffset.UTC)
    private val consent = AiBalanceConsent("https://api.example.test", AiRules.BALANCE_NOTICE)
    private lateinit var database: ValnookDatabase
    private lateinit var graph: DatabaseGraph
    private lateinit var manager: AppSessionManager

    @Before
    fun prepare() {
        database = Room.inMemoryDatabaseBuilder(context, ValnookDatabase::class.java).addCallback(ValnookDatabase.seed).build()
        graph = createDatabaseGraph(context, database, clock, currentBuildInfo(), persistentPrivateCards = false)
        manager = AppSessionManager(context, graph, database, clock)
    }

    @After
    fun close() {
        runBlocking { manager.exitDemo() }
        database.close()
    }

    @Test
    fun restoring_a_backup_and_clearing_data_take_back_the_consent() = runBlocking {
        graph.aiBalances.save(consent)
        val portability = manager.session.value.graph.portability
        val file = ByteArrayOutputStream().also { portability.createBackup(UUID.randomUUID().toString(), it) }.toByteArray()
        val preview = portability.prepareRestore(ByteArrayInputStream(file), "synthetic.val_backup")
        val challenge = portability.issueRestoreChallenge(preview.candidateId)
        portability.commitRestore(preview.candidateId, challenge.value, challenge.value)
        assertNull(graph.aiBalances.consent.value)

        graph.aiBalances.save(consent)
        val code = manager.issueClearChallenge()
        manager.clearRealData(code, code)
        assertNull(graph.aiBalances.consent.value)
    }
}
