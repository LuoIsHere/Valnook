package dev.valnook.data

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.valnook.data.ai.*
import dev.valnook.data.database.SettingsEntity
import dev.valnook.data.database.StatisticsStateEntity
import dev.valnook.data.database.ValnookDatabase
import dev.valnook.data.repository.RoomBills
import dev.valnook.data.repository.RoomCash
import dev.valnook.data.repository.RoomOverview
import dev.valnook.data.repository.RoomSettings
import dev.valnook.data.transaction.RoomFinancialCommands
import dev.valnook.domain.ai.*
import dev.valnook.domain.model.BalanceAccountType
import dev.valnook.domain.model.BillDraft
import dev.valnook.domain.model.BillType
import dev.valnook.domain.model.CreditAccountInput
import dev.valnook.domain.model.CreditDueRule
import dev.valnook.domain.model.TransferKind
import dev.valnook.domain.repository.*
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import java.math.BigDecimal
import java.time.*
import java.util.UUID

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
    private var reimbursed = AiReimbursements(0, BigDecimal.ZERO, emptyList())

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
            RoomOverview(db).observeFxContext(), zone), zone, assets = { RoomOverview(db).snapshot() },
            cycles = AiCycleSource({ RoomOverview(db).snapshot().cash }, RoomCash(db.cash())), clock = clock,
            reimbursements = { reimbursed }, history = RoomAiHistory(db, clock))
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
    private fun call(id: String, name: String, arguments: String) =
        """{"id":"$id","type":"function","function":{"name":"$name","arguments":${JsonPrimitive(arguments)}}}"""
    private fun calls(vararg calls: String): suspend () -> AiHttpResponse = {
        AiHttpResponse(200, """{"choices":[{"finish_reason":"tool_calls","message":{"role":"assistant","content":"",
            "tool_calls":[${calls.joinToString(",")}]}}],"usage":{"prompt_tokens":100,"completion_tokens":10,"total_tokens":110}}""")
    }
    private fun toolNames(request: JsonObject) = request["tools"]?.jsonArray.orEmpty()
        .map { it.jsonObject["function"]!!.jsonObject["name"]!!.jsonPrimitive.content }
    private fun results(request: JsonObject) = request["messages"]!!.jsonArray.map { it.jsonObject }
        .filter { it["role"]!!.jsonPrimitive.content == "tool" }.map { it["content"]!!.jsonPrimitive.content }
    private fun money(minor: Long) = BigDecimal.valueOf(minor, 2).toPlainString()
    private fun at(month: Int, day: Int) = LocalDate.of(2026, month, day).atTime(12, 0).atZone(zone).toInstant().toEpochMilli()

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

    @Test fun balances_and_what_cards_owe_agree_with_the_app_and_mark_the_conversation() = runBlocking {
        // Synthetic: savings, and a card with its statement on the 7th that existed before the last statement.
        val commands = RoomFinancialCommands(db, clock)
        val bank = commands.execute(SaveAccount(UUID.randomUUID().toString(), null, null, "Synthetic Bank", "",
            listOf(CashBalanceChange("CNY", 1_000_000, null, name = "Savings")))).id
        val cardBank = commands.execute(SaveAccount(UUID.randomUUID().toString(), null, null, "Synthetic Card Bank", "",
            listOf(CashBalanceChange("CNY", -123_456, null, name = "Card", type = BalanceAccountType.CREDIT,
                credit = CreditAccountInput(5_000_000, 7, CreditDueRule.AfterStatementDays(20), null))))).id
        val savings = RoomOverview(db).snapshot().cash.single { it.account_id == bank }.id
        val card = RoomOverview(db).snapshot().cash.single { it.account_id == cardBank }.id
        db.openHelper.writableDatabase.execSQL("UPDATE cash_accounts SET created_at_ms=? WHERE id=?", arrayOf<Any>(at(10, 1), card))
        val food = db.openHelper.readableDatabase.query("SELECT id FROM bill_categories WHERE builtin_key='food'")
            .use { it.moveToFirst(); it.getLong(0) }
        commands.execute(SaveBill(UUID.randomUUID().toString(), null, null, BillDraft(BillType.EXPENSE, at(11, 3), 60_000,
            "CNY", 0, card, 60_000, categoryId = food, note = "Synthetic dinner")))
        commands.execute(SaveBill(UUID.randomUUID().toString(), null, null, BillDraft(BillType.TRANSFER, at(11, 10), 20_000,
            "CNY", 0, savings, 20_000, transferKind = TransferKind.INTERNAL, toCashAccountId = card, toAmountMinor = 20_000)))
        service.saveBalances(true)

        replies += calls(call("b1", "query_balances", "{}"), call("c1", "query_credit_cycles", "{}"))
        replies += text("Noted.")
        val id = assistant.send(null, "How much do my cards owe?", emptyList())
        assertEquals(listOf("create_bill_drafts", "query_summary", "query_bills", "query_credit_cycles", "query_distribution",
            "query_balances", "query_cash_plan", "query_balance_changes"), toolNames(requests[0]))
        fun system(request: JsonObject) = request["messages"]!!.jsonArray[0].jsonObject["content"]!!.jsonPrimitive.content
        assertTrue(system(requests[0]).contains("call query_cash_plan and pass planned_amount"))
        // The full prompt shown in Settings is what a conversation sends, with sending balances on and off.
        val preview = AiJson.format.parseToJsonElement(service.promptPreview()).jsonObject
        assertEquals(toolNames(requests[0]), toolNames(preview))
        assertTrue(system(preview).contains("call query_cash_plan and pass planned_amount"))
        service.saveBalances(false)
        val previewOff = AiJson.format.parseToJsonElement(service.promptPreview()).jsonObject
        assertFalse("query_balances" in toolNames(previewOff))
        assertTrue(system(previewOff).contains("is turned on in Settings: say so when asked"))
        service.saveBalances(true)
        val (balances, cycles) = results(requests[1])
        // As the Accounts page shows it: the balances now and the card's limit.
        val now = RoomOverview(db).snapshot().cash.associateBy { it.id }
        assertTrue(balances, balances.startsWith("As of 2026-11-20 12:00, from the records in the app."))
        assertTrue(balances, balances.contains("$savings Synthetic Bank · Savings CNY | ${money(now.getValue(savings).balance_minor)} | counts as available cash"))
        assertTrue(balances, balances.contains("$card Synthetic Card Bank · Card CNY | owes ${money(-now.getValue(card).balance_minor)} | " +
            "total 50000.00, used ${money(-now.getValue(card).balance_minor)}"))
        // As the card's page works it out.
        val page = RoomCash(db.cash()).observeCreditCycleSummary(card, requireNotNull(now.getValue(card).creditProfile),
            LocalDate.of(2026, 11, 20), zone).first()
        assertEquals(20_000L, page.previousRepaidMinor)
        assertTrue(cycles, cycles.contains("- last statement 2026-11-07: owed ${money(page.previousOwedMinor!!)} at the statement, " +
            "paid 200.00 since, left to pay ${money(page.previousRemainingMinor!!)}, due 2026-11-27 (in 7 days)"))
        assertTrue(cycles, cycles.contains("Left to pay on the last statements: CNY ${money(page.previousRemainingMinor!!)}"))
        // The conversation now holds balances: marked for this address, and later rounds get a dated summary only.
        assertEquals(url, chat.chat().conversation(id)!!.balance_address)
        assertNull(readOnly(id))
        replies += text("Ok.")
        assistant.send(id, "Thanks", emptyList())
        val later = results(requests.last())
        assertEquals(listOf("Gave 2 row(s) at 2026-11-20 12:00; not repeated here, and balances may have changed since.",
            "Gave 2 row(s) at 2026-11-20 12:00; not repeated here, and balances may have changed since."), later)
        service.saveBalances(false)
        assertEquals(AiReadOnly.BALANCES_OFF, readOnly(id))

        // A question about bills alone leaves a conversation unmarked, even with balances on.
        service.saveBalances(true)
        replies += calls(call("s1", "query_summary", """{"bill_type":"EXPENSE","from":"2026-11-01","to":"2026-11-30"}"""))
        replies += text("Spent 600.00.")
        val plain = assistant.send(null, "Spending this month?", emptyList())
        assertNull(chat.chat().conversation(plain)!!.balance_address)
    }

    @Test fun a_cash_plan_averages_full_months_as_the_statistics_page_counts_them() = runBlocking {
        val commands = RoomFinancialCommands(db, clock)
        val bank = commands.execute(SaveAccount(UUID.randomUUID().toString(), null, null, "Synthetic Bank", "",
            listOf(CashBalanceChange("CNY", 1_000_000, null, name = "Savings")))).id
        val savings = RoomOverview(db).snapshot().cash.single { it.account_id == bank }.id
        fun category(key: String) = db.openHelper.readableDatabase.query("SELECT id FROM bill_categories WHERE builtin_key=?",
            arrayOf(key)).use { it.moveToFirst(); it.getLong(0) }
        // Records start in mid-September; this month's spending is not a full month and is left out.
        listOf(at(9, 15) to 30_000L, at(10, 3) to 50_000L, at(11, 2) to 70_000L).forEach { (time, amount) ->
            commands.execute(SaveBill(UUID.randomUUID().toString(), null, null, BillDraft(BillType.EXPENSE, time, amount, "CNY",
                0, savings, amount, categoryId = category("food"), note = "Synthetic groceries")))
        }
        commands.execute(SaveBill(UUID.randomUUID().toString(), null, null, BillDraft(BillType.INCOME, at(10, 20), 200_000,
            "CNY", 0, savings, 200_000, categoryId = category("income.pay"), note = "Synthetic pay")))
        reimbursed = AiReimbursements(2, BigDecimal("150.00"), emptyList())
        service.saveBalances(true)

        replies += calls(call("p1", "query_cash_plan", """{"planned_amount":"1000"}"""))
        replies += text("Noted.")
        val id = assistant.send(null, "Can I spend 1000?", emptyList())
        val plan = results(requests[1]).single()
        val bills = RoomBills(db)
        val months = BillCounter(bills, RoomSettings(db, clock).observeSettings(), RoomOverview(db).observeFxContext(), zone)
            .observe(bills.observeRange(LocalDate.of(2026, 9, 1), LocalDate.of(2026, 11, 1), zone).first()).first().totals()
        assertEquals(BigDecimal("800.00"), months.expense)
        assertTrue(plan, plan.contains("Monthly average over 2 full month(s), 2026-09 to 2026-10, as the statistics page counts: " +
            "spending 400.00, income 1000.00 CNY; the records cover fewer than 3 full months."))
        assertTrue(plan, plan.contains("Records start on 2026-09-15, so 2026-09 may be incomplete."))
        val available = RoomOverview(db).snapshot().cash.single { it.id == savings }.balance_minor
        assertTrue(plan, plan.contains("- CNY: available cash ${money(available)}"))
        assertTrue(plan, plan.contains("Planned spending 1000.00 CNY: after it, available cash: ${money(available - 100_000)} CNY left"))
        assertTrue(plan, plan.contains("To be paid back: 2 expense(s), 150.00 CNY, as the Reimbursements page counts"))
        assertEquals(url, chat.chat().conversation(id)!!.balance_address)
    }

    @Test fun past_balances_and_statements_agree_with_the_ledger() = runBlocking {
        // Synthetic: savings and a card from August, statistics from January; spending on the card in September,
        // a repayment in October, and a bill dated after today.
        if (db.statistics().state() == null) db.statistics().insertState(StatisticsStateEntity(source_revision = 1,
            baseline_at_ms = at(1, 1), earliest_invalidated_epoch_day = null))
        else db.openHelper.writableDatabase.execSQL("UPDATE statistics_state SET baseline_at_ms=? WHERE id=1", arrayOf<Any>(at(1, 1)))
        val commands = RoomFinancialCommands(db, clock)
        val bank = commands.execute(SaveAccount(UUID.randomUUID().toString(), null, null, "Synthetic Bank", "",
            listOf(CashBalanceChange("CNY", 1_000_000, null, name = "Savings")))).id
        val cardBank = commands.execute(SaveAccount(UUID.randomUUID().toString(), null, null, "Synthetic Card Bank", "",
            listOf(CashBalanceChange("CNY", 0, null, name = "Card", type = BalanceAccountType.CREDIT,
                credit = CreditAccountInput(5_000_000, 7, CreditDueRule.AfterStatementDays(20), null))))).id
        val savings = RoomOverview(db).snapshot().cash.single { it.account_id == bank }.id
        val card = RoomOverview(db).snapshot().cash.single { it.account_id == cardBank }.id
        db.openHelper.writableDatabase.execSQL("UPDATE cash_accounts SET created_at_ms=? WHERE id IN (?,?)", arrayOf<Any>(at(8, 1), savings, card))
        db.openHelper.writableDatabase.execSQL("UPDATE cash_entries SET occurred_at_ms=? WHERE cash_account_id IN (?,?)", arrayOf<Any>(at(8, 1), savings, card))
        val food = db.openHelper.readableDatabase.query("SELECT id FROM bill_categories WHERE builtin_key='food'").use { it.moveToFirst(); it.getLong(0) }
        suspend fun expense(account: Long, time: Long, amount: Long) = commands.execute(SaveBill(UUID.randomUUID().toString(), null, null,
            BillDraft(BillType.EXPENSE, time, amount, "CNY", 0, account, amount, categoryId = food, note = "Synthetic dinner")))
        expense(card, at(9, 20), 180_000)
        expense(card, at(10, 12), 40_000)
        commands.execute(SaveBill(UUID.randomUUID().toString(), null, null, BillDraft(BillType.TRANSFER, at(10, 15), 150_000,
            "CNY", 0, savings, 150_000, transferKind = TransferKind.INTERNAL, toCashAccountId = card, toAmountMinor = 150_000)))
        expense(savings, at(11, 25), 10_000)
        service.saveBalances(true)

        replies += calls(call("p1", "query_balances", """{"on":"2026-09-30"}"""),
            call("h1", "query_balance_changes", """{"from":"2026-09-01","to":"2026-10-31","account_ids":[$savings,$card]}"""),
            call("c1", "query_credit_cycles", """{"account_id":$card,"last":3}"""))
        replies += text("Noted.")
        val id = assistant.send(null, "How did my balances change?", emptyList())
        val (past, changes, statements) = results(requests[1])
        suspend fun before(account: Long, month: Int, day: Int) = requireNotNull(db.cash().balanceBefore(account,
            LocalDate.of(2026, month, day).atStartOfDay(zone).toInstant().toEpochMilli()).first())
        // A past day as the ledger works it back; later bills, the one dated after today too, are not in it.
        assertTrue(past, past.contains("$savings Synthetic Bank · Savings CNY | ${money(before(savings, 10, 1))} | counts as available cash"))
        assertTrue(past, past.contains("$card Synthetic Card Bank · Card CNY | owes ${money(-before(card, 10, 1))}"))
        // The range starts and ends where the ledger has them; the transfer into the card is a repayment.
        assertTrue(changes, changes.contains("$savings Synthetic Bank · Savings CNY: start ${money(before(savings, 9, 1))}, " +
            "end ${money(before(savings, 11, 1))}, change -1500.00;"))
        assertTrue(changes, changes.contains("changes: credit card repayments -1500.00"))
        assertTrue(changes, changes.contains("$card Synthetic Card Bank · Card CNY: start 0.00, end -700.00, change -700.00;"))
        // Each statement owes what the balance before the next cycle leaves, as the card's page has the latest.
        val page = RoomCash(db.cash()).observeCreditCycleSummary(card, requireNotNull(RoomOverview(db).snapshot().cash
            .single { it.id == card }.creditProfile), LocalDate.of(2026, 11, 20), zone).first()
        assertTrue(statements, statements.contains("- statement 2026-09-07, due 2026-09-27: owed ${money(-before(card, 9, 8))}"))
        assertTrue(statements, statements.contains("- statement 2026-10-07, due 2026-10-27: owed ${money(-before(card, 10, 8))}; " +
            "net spent 1800.00; next cycle repaid 1500.00"))
        assertTrue(statements, statements.contains("- statement 2026-11-07, due 2026-11-27: owed ${money(page.previousOwedMinor!!)}; " +
            "net spent 400.00; repaid since 0.00, other changes 0.00 (current cycle, to date); left to pay ${money(page.previousRemainingMinor!!)}"))
        assertEquals(url, chat.chat().conversation(id)!!.balance_address)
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
