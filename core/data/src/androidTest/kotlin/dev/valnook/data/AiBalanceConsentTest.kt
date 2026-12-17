package dev.valnook.data

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.valnook.data.ai.*
import dev.valnook.data.database.SettingsEntity
import dev.valnook.data.database.ValnookDatabase
import dev.valnook.data.repository.RoomBills
import dev.valnook.data.repository.RoomCash
import dev.valnook.data.repository.RoomOverview
import dev.valnook.data.repository.RoomSettings
import dev.valnook.domain.ai.*
import dev.valnook.domain.repository.BillCounter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import java.time.*

/**
 * Sending balances is a consent for one address, taken back with AI queries or a new address; a conversation that
 * looked them up cannot go on without it. Against a scripted service; no real data.
 */
@RunWith(AndroidJUnit4::class)
class AiBalanceConsentTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val zone = ZoneId.of("Asia/Shanghai")
    private val clock = Clock.fixed(Instant.parse("2026-11-20T04:00:00Z"), zone)
    private val url = "https://api.example.test"
    private val otherUrl = "https://other.example.test"
    private lateinit var db: ValnookDatabase
    private lateinit var chat: AiChatDatabase
    private lateinit var service: RoomAiService
    private lateinit var assistant: RoomAiAssistant
    private val checks = MemoryAiCheckStore()
    private val keys = MemoryAiKeyStore("test-key")
    private val consents = MemoryAiBalanceConsentStore()
    private val requests = mutableListOf<JsonObject>()
    private val replies = ArrayDeque<suspend () -> AiHttpResponse>()

    private val transport = AiTransport { request ->
        requests += AiJson.format.parseToJsonElement(String(request.body!!)).jsonObject
        (replies.removeFirstOrNull() ?: error("no reply scripted"))()
    }
    private val pictures = object : AiPictureSource, AiPicturePins {
        override suspend fun forModel(key: String) = byteArrayOf(1)
        override suspend fun thumbnail(key: String) = byteArrayOf(2)
        override fun pin(keys: Collection<String>) {}
        override suspend fun release(keys: Collection<String>) {}
    }

    @Before fun prepare() = runBlocking {
        db = ValnookDatabase.inMemory(context)
        if (db.overview().settings() == null) db.overview().insertSettings(SettingsEntity(base_currency = "CNY", revision = 1))
        chat = AiChatDatabase.inMemory(context)
        val client = AiClient(transport)
        service = RoomAiService(db, keys, checks, clock, { true }, client, consents = consents)
        connect(url)
        service.setEnabled(true)
        service.saveQuery(true)
        val bills = RoomBills(db)
        val queries = AiBillQueries(bills, BillCounter(bills, RoomSettings(db, clock).observeSettings(),
            RoomOverview(db).observeFxContext(), zone), zone,
            cycles = AiCycleSource({ RoomOverview(db).snapshot().cash }, RoomCash(db.cash())))
        assistant = RoomAiAssistant(db, chat, service, keys, clock, { true }, pictures, pictures, client, queries)
    }

    @After fun close() { db.close(); chat.close() }

    /** Saves [address] with [model] and a passed check for it, as the settings page would after a check. */
    private suspend fun connect(address: String, model: String = "model-a") {
        service.saveConnection(AiConnection(null, address, model), null)
        val connection = service.observeSettings().first().connection
        checks.save(AiCheckReport(connection.fingerprint, clock.millis(), mapOf(AiCheckItem.CONNECT to AiCheck(AiCheckState.PASSED),
            AiCheckItem.TOOLS to AiCheck(AiCheckState.PASSED))))
    }
    private suspend fun balances() = service.observeFeatures().first().balances
    private suspend fun offByAddress() = service.observeBalancesOffByAddress().first()
    private suspend fun readOnly(id: Long) = assistant.observeConversations().first().single { it.id == id }.readOnly
    private fun text(words: String): suspend () -> AiHttpResponse = {
        AiHttpResponse(200, """{"choices":[{"message":{"role":"assistant","content":"$words"}}],
            "usage":{"prompt_tokens":200,"completion_tokens":20,"total_tokens":220}}""")
    }
    private suspend fun conversation(words: String): Long {
        replies += text("Noted.")
        return assistant.send(null, words, emptyList())
    }

    @Test fun balances_are_off_until_turned_on_and_go_off_with_queries_or_a_new_address() = runBlocking {
        assertFalse(balances())
        service.saveBalances(true)
        assertTrue(balances())
        assertEquals(AiBalanceConsent(url, AiRules.BALANCE_NOTICE), consents.consent.value)
        // Off with AI queries, and turning those on again does not bring balances back without the notice.
        service.saveQuery(false)
        assertFalse(balances())
        assertNull(consents.consent.value)
        service.saveQuery(true)
        assertFalse(balances())
        assertFalse(offByAddress())
        // Not without AI queries.
        service.saveQuery(false)
        assertThrows(IllegalArgumentException::class.java) { runBlocking { service.saveBalances(true) } }
        assertNull(consents.consent.value)
        service.saveQuery(true)

        // Another model on the same address keeps it once checked; another address takes it back and says why.
        service.saveBalances(true)
        connect(url, model = "model-b")
        assertTrue(balances())
        assertFalse(offByAddress())
        connect(otherUrl, model = "model-b")
        assertFalse(balances())
        assertTrue(offByAddress())
        assertNull(consents.consent.value)
        // Back to the first address it stays off: only a new consent turns it on, and ends the note.
        connect(url, model = "model-b")
        assertFalse(balances())
        assertTrue(offByAddress())
        service.saveBalances(true)
        assertTrue(balances())
        assertFalse(offByAddress())
        // Turning AI queries off ends the note too.
        connect(otherUrl)
        assertTrue(offByAddress())
        service.saveQuery(false)
        assertFalse(offByAddress())
        service.saveQuery(true)
        service.saveBalances(true)
        service.saveBalances(false)
        assertFalse(balances())
        assertNull(consents.consent.value)
    }

    @Test fun a_conversation_that_looked_up_balances_is_read_only_while_they_are_off() = runBlocking {
        val plain = conversation("Lunch 25")
        val looked = conversation("How much is left to pay on my cards?")
        chat.chat().setBalanceAddress(looked, url)
        val asked = requests.size
        assertEquals(AiReadOnly.BALANCES_OFF, readOnly(looked))
        assertNull(readOnly(plain))
        // Neither sent to, shared into nor sent again; nothing is stored and nothing goes out.
        assertThrows(IllegalStateException::class.java) { runBlocking { assistant.send(looked, "And now?", emptyList()) } }
        assertThrows(IllegalStateException::class.java) { runBlocking { assistant.sendShared(looked, "Taxi 30", emptyList()) } }
        assertThrows(IllegalStateException::class.java) { runBlocking { assistant.retry(looked) } }
        assertEquals(asked, requests.size)
        assertEquals(2, assistant.observeMessages(looked).first().size)
        // The latest conversation is not taken up again: the page starts a new one.
        assertNull(assistant.conversationToContinue())
        // The others go on as before.
        replies += text("Noted too.")
        assistant.send(plain, "Coffee 12", emptyList())
        assertEquals(asked + 1, requests.size)

        // On again for the same address: it goes on.
        service.saveBalances(true)
        assertNull(readOnly(looked))
        assertEquals(looked, assistant.conversationToContinue())
        // Through another address, even with balances on there, it stays read-only.
        connect(otherUrl)
        service.saveBalances(true)
        assertEquals(AiReadOnly.OTHER_ADDRESS, readOnly(looked))
        assertThrows(IllegalStateException::class.java) { runBlocking { assistant.send(looked, "And now?", emptyList()) } }
        assertNull(assistant.conversationToContinue())
        // Back at the first address it needs a new consent, then goes on.
        connect(url)
        assertEquals(AiReadOnly.BALANCES_OFF, readOnly(looked))
        service.saveBalances(true)
        replies += text("Ask away.")
        assistant.send(looked, "And now?", emptyList())
        assertEquals(AiMessageKind.ASSISTANT, assistant.observeMessages(looked).first().last().kind)
    }

    @Test fun turning_balances_off_while_answering_ends_the_answer_as_cancelled() = runBlocking {
        service.saveBalances(true)
        val call = """{"id":"q1","type":"function","function":{"name":"query_summary","arguments":
            ${JsonPrimitive("""{"bill_type":"EXPENSE","from":"2026-11-01","to":"2026-11-30"}""")}}}"""
        replies += {
            // Turned off while the model was writing its first reply.
            service.saveBalances(false)
            AiHttpResponse(200, """{"choices":[{"finish_reason":"tool_calls","message":{"role":"assistant","content":"",
                "tool_calls":[$call]}}],"usage":{"prompt_tokens":100,"completion_tokens":10,"total_tokens":110}}""")
        }
        val id = assistant.send(null, "How much did I spend this month?", emptyList())
        // The query is not run and no second request goes out; the round ends like a cancel, its usage kept.
        assertEquals(1, requests.size)
        val last = assistant.observeMessages(id).first().last()
        assertEquals(AiMessageKind.ERROR, last.kind)
        assertNull(last.problem)
        assertEquals(1, last.usage!!.calls)
        assertTrue(assistant.observeMessages(id).first().all { it.queries.isEmpty() })
        assertNull(assistant.observeQuerying().first())
    }
}
