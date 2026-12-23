package dev.valnook.data.ai

import dev.valnook.domain.ai.AiBillDraft
import dev.valnook.domain.ai.AiDraftFlag
import dev.valnook.domain.ai.AiQueryCall
import dev.valnook.domain.ai.AiQueryGroup
import dev.valnook.domain.ai.AiQueryRecord
import dev.valnook.domain.ai.AiQuerySort
import dev.valnook.domain.ai.AiQueryTag
import dev.valnook.domain.model.BillImage
import dev.valnook.domain.model.BillType
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import java.time.LocalDate
import java.time.LocalDateTime

/** What earlier rounds send, and how drafts and pictures are kept. */
class AiConversationsTest {
    private var nextId = 1L
    private fun user(text: String) = message("USER", text, null)
    private fun reply(raw: String) = message("ASSISTANT", "", raw)
    private fun error() = message("ERROR", "", null)
    private fun message(kind: String, text: String, raw: String?) = AiMessageEntity(nextId++, 1, kind, text, raw, null, null,
        null, null, null, null, 1, null, false, "[]", 0)
    private fun draft(message: Long, label: String, state: String) =
        AiDraftEntity(0, 1, message, label, "{}", state, null, "op", "[]", true)

    @Test fun replies_go_back_unchanged_with_a_result_for_every_tool_call() {
        val ask = user("Breakfast 8, lunch 68")
        val raw = """{"role":"assistant","content":"","reasoning_content":"two bills","tool_calls":[
            {"id":"c1","type":"function","function":{"name":"create_bill_drafts","arguments":"{}"}},
            {"id":"c2","type":"function","function":{"name":"create_bill_drafts","arguments":"{}"}}]}"""
        val answer = reply(raw)
        val failed = user("Coffee")
        val history = AiConversations.history(listOf(ask, answer, failed, error()),
            listOf(draft(answer.id, "d1", "CONFIRMED"), draft(answer.id, "d2", "PENDING")), mapOf(ask.id to 2))
        assertEquals(listOf("user", "assistant", "tool", "tool", "user"), history.map { it["role"]!!.jsonPrimitive.content })
        // The reply exactly as received, thinking included.
        assertEquals(AiJson.format.parseToJsonElement(raw), history[1])
        assertEquals("c1", history[2]["tool_call_id"]!!.jsonPrimitive.content)
        val status = history[2]["content"]!!.jsonPrimitive.content
        assertTrue(status, status.contains("d1 saved by the user"))
        assertTrue(status, status.contains("d2 waiting for the user to confirm"))
        assertEquals("Done.", history[3]["content"]!!.jsonPrimitive.content)
        // Pictures are mentioned, not sent again; a message that failed is still there, its error is not.
        assertEquals("Breakfast 8, lunch 68\n[2 picture(s) sent earlier, not repeated]", history[0]["content"]!!.jsonPrimitive.content)
        assertEquals("Coffee", history[4]["content"]!!.jsonPrimitive.content)
    }

    @Test fun only_the_last_six_rounds_are_sent() {
        val messages = (1..8).flatMap { listOf(user("m$it"), reply("""{"role":"assistant","content":"r$it"}""")) }
        val history = AiConversations.history(messages, emptyList(), emptyMap())
        assertEquals(12, history.size)
        assertEquals("m3", history.first()["content"]!!.jsonPrimitive.content)
        assertTrue(AiConversations.history(emptyList(), emptyList(), emptyMap()).isEmpty())
    }

    @Test fun pictures_go_one_per_draft_when_the_counts_match_otherwise_all_with_the_first() {
        val a = BillImage("a".repeat(64), 1, 1, 1)
        val b = BillImage("b".repeat(64), 1, 1, 1)
        assertEquals(listOf(listOf(a), listOf(b)), AiConversations.assignPictures(listOf(a, b), 2))
        assertEquals(listOf(listOf(a, b), emptyList(), emptyList()), AiConversations.assignPictures(listOf(a, b), 3))
        assertEquals(listOf(listOf(a, b)), AiConversations.assignPictures(listOf(a, b), 1))
        assertTrue(AiConversations.assignPictures(listOf(a), 0).isEmpty())
    }

    @Test fun pictures_are_sent_as_data_urls_after_the_words() {
        val message = AiConversations.userMessage("Lunch", listOf(byteArrayOf(1, 2, 3)))
        val parts = message["content"]!!.jsonArray
        assertEquals("Lunch", parts[0].jsonObject["text"]!!.jsonPrimitive.content)
        assertEquals("data:image/jpeg;base64,AQID", parts[1].jsonObject["image_url"]!!.jsonObject["url"]!!.jsonPrimitive.content)
        assertEquals("Lunch", AiConversations.userMessage("Lunch", emptyList())["content"]!!.jsonPrimitive.content)
    }

    @Test fun labels_titles_and_reply_text() {
        assertEquals("d1", AiConversations.nextLabel(emptyList()))
        assertEquals("d5", AiConversations.nextLabel(listOf(draft(1, "d3", "PENDING"), draft(1, "x", "PENDING")), taken = 1))
        assertEquals("Breakfast", AiConversations.title("\n Breakfast \nmore", 0, true))
        assertEquals("一二三四五六七八九十一二三四五六…", AiConversations.title("一二三四五六七八九十一二三四五六七", 0, false))
        assertEquals("图片", AiConversations.title(" ", 2, false))
        assertEquals("Saved two\nAnything else?", AiConversations.replyText(" Saved two ", listOf("Saved two", "Anything else?", "")))
    }

    @Test fun drafts_and_pictures_survive_being_stored() {
        val time = LocalDateTime.of(2026, 11, 1, 9, 0)
        val draft = AiBillDraft(BillType.TRANSFER, 1200, "USD", 0, null, null, null, 7, time,
            "Rent", "Landlord", false, setOf(AiDraftFlag.TIME, AiDraftFlag.ACCOUNT),
            occurredAtMs = time.toInstant(java.time.ZoneOffset.UTC).toEpochMilli())
        assertEquals(draft, AiConversations.decodeDraft(AiConversations.encodeDraft(draft)))
        val missing = draft.copy(type = BillType.EXPENSE, amountMinor = null, categoryId = 3, subCategoryId = 31, flags = emptySet())
        assertEquals(missing, AiConversations.decodeDraft(AiConversations.encodeDraft(missing)))
        val received = draft.copy(amountMinor = null, toAmountMinor = 1000)
        assertEquals(received, AiConversations.decodeDraft(AiConversations.encodeDraft(received)))
        val rated = missing.copy(amountMinor = 300, rate = java.math.BigDecimal("0.9"))
        assertEquals(rated, AiConversations.decodeDraft(AiConversations.encodeDraft(rated)))
        val charged = missing.copy(amountMinor = 300, accountAmountMinor = 243)
        assertEquals(charged, AiConversations.decodeDraft(AiConversations.encodeDraft(charged)))
        assertNull(AiConversations.decodeDraft("{"))
        val images = listOf(BillImage("c".repeat(64), 1000, 30, 40))
        assertEquals(images, AiConversations.decodeImages(AiConversations.encodeImages(images)))
        assertEquals(listOf(4L, 9L), AiConversations.decodeIds(AiConversations.encodeIds(listOf(4, 9))))
    }

    @Test fun an_answers_query_steps_go_back_before_it_with_summaries_only() {
        val ask = user("Lunch 30. And what did food cost this month?")
        val answer = reply("""{"role":"assistant","content":"Food came to 469.00."}""")
        val stepRaw = """{"role":"assistant","content":"","tool_calls":[
            {"id":"b1","type":"function","function":{"name":"create_bill_drafts","arguments":"{}"}},
            {"id":"q1","type":"function","function":{"name":"query_summary","arguments":"{}"}},
            {"id":"q2","type":"function","function":{"name":"query_bills","arguments":"{}"}}]}"""
        val call = AiQueryCall(true, BillType.EXPENSE, LocalDate.parse("2026-11-01"), LocalDate.parse("2026-11-30"), AiQueryGroup.CATEGORY)
        val step = AiQueryStepEntity(answer.id, 1, stepRaw, AiConversations.encodeStepCalls(listOf(
            AiStepCall("b1", "create_bill_drafts"),
            AiStepCall("q1", "query_summary", "Gave 3 row(s); not repeated here.", AiQueryRecord(1, call, 3, false)),
            AiStepCall("q2", "query_bills", "Error: from is required.", AiQueryRecord(1, null, 0, true)))))
        val history = AiConversations.history(listOf(ask, answer), listOf(draft(answer.id, "d1", "PENDING")), emptyMap(), listOf(step))
        assertEquals(listOf("user", "assistant", "tool", "tool", "tool", "assistant"), history.map { it["role"]!!.jsonPrimitive.content })
        assertEquals(AiJson.format.parseToJsonElement(stepRaw), history[1])
        assertTrue(history[2]["content"]!!.jsonPrimitive.content.contains("d1 waiting for the user to confirm"))
        assertEquals("Gave 3 row(s); not repeated here.", history[3]["content"]!!.jsonPrimitive.content)
        assertEquals("Error: from is required.", history[4]["content"]!!.jsonPrimitive.content)
        assertEquals("Food came to 469.00.", history[5]["content"]!!.jsonPrimitive.content)
        // What the page lists, in order.
        assertEquals(listOf(AiQueryRecord(1, call, 3, false), AiQueryRecord(1, null, 0, true)), AiConversations.queryRecords(listOf(step)))
    }

    @Test fun a_query_left_unrun_in_the_last_reply_is_said_so_and_queries_survive_storing() {
        val ask = user("More?")
        val answer = reply("""{"role":"assistant","content":"That is all I found.","tool_calls":[
            {"id":"q9","type":"function","function":{"name":"query_bills","arguments":"{}"}}]}""")
        val history = AiConversations.history(listOf(ask, answer), emptyList(), emptyMap())
        assertEquals("Not run: the queries of this answer were used up.", history.last()["content"]!!.jsonPrimitive.content)
        val call = AiQueryCall(false, null, LocalDate.parse("2025-11-01"), LocalDate.parse("2026-11-30"), categoryId = 12,
            accountIds = listOf(4, 6), keyword = "lunch", sort = AiQuerySort.AMOUNT_DESC, limit = 5, shortened = true)
        assertEquals(call, AiConversations.decodeQuery(AiConversations.encodeQuery(call)))
        // A query stored with one account before account_ids reads as that account.
        val older = AiConversations.encodeQuery(call.copy(accountIds = emptyList())).let { JsonObject(it + ("account" to JsonPrimitive(4))) }
        assertEquals(call.copy(accountIds = listOf(4)), AiConversations.decodeQuery(older))
    }

    @Test fun tags_survive_storing_and_a_waiting_draft_tells_the_model_which_it_has_now() {
        val draft = AiBillDraft(BillType.EXPENSE, 1200, "CNY", occurredAt = LocalDateTime.of(2026, 11, 1, 9, 0),
            tagIds = listOf(5, 3))
        val utc = java.time.ZoneOffset.UTC
        val shanghai = java.time.ZoneId.of("Asia/Shanghai")
        val ny = java.time.ZoneId.of("America/New_York")
        val expectedMs = draft.occurredAt.atZone(shanghai).toInstant().toEpochMilli()
        val encoded = AiConversations.encodeDraft(draft, shanghai)
        assertTrue(encoded.contains("\"at_ms\":$expectedMs"))
        assertEquals(draft.copy(occurredAtMs = expectedMs), AiConversations.decodeDraft(encoded, shanghai))
        // Reading the same draft in another zone preserves the UTC instant and converts the local wall time.
        val inNy = AiConversations.decodeDraft(encoded, ny)!!
        assertEquals(expectedMs, inNy.occurredAtMs)
        assertEquals(java.time.Instant.ofEpochMilli(expectedMs).atZone(ny).toLocalDateTime(), inNy.occurredAt)
        // Legacy JSON without at_ms falls back to parsing the time string in the current zone.
        val legacyJson = encoded.replace(Regex("\"at_ms\":-?\\d+,"), "")
        val decodedLegacyTime = AiConversations.decodeDraft(legacyJson, shanghai)!!
        assertEquals(expectedMs, decodedLegacyTime.occurredAtMs)
        assertEquals(draft.occurredAt, decodedLegacyTime.occurredAt)
        // A draft stored before tags has none.
        assertEquals(emptyList<Long>(), AiConversations.decodeDraft(AiConversations.encodeDraft(draft.copy(tagIds = emptyList()), utc))!!.tagIds)
        val waiting = draft(1, "d1", "PENDING").copy(payload = AiConversations.encodeDraft(draft, shanghai))
        val bare = draft(1, "d2", "PENDING").copy(payload = AiConversations.encodeDraft(draft.copy(tagIds = emptyList()), shanghai))
        assertEquals("Drafts d1 waiting for the user to confirm; tags now: 5, 3; pass its draft_id to change it; " +
            "d2 waiting for the user to confirm; tags now: none; pass its draft_id to change it.",
            AiConversations.status(listOf(waiting, bare), tags = true))
        // Without tags offered, the state reads as before.
        assertEquals("Drafts d1 waiting for the user to confirm; pass its draft_id to change it.",
            AiConversations.status(listOf(waiting)))
        val call = AiQueryCall(true, BillType.EXPENSE, LocalDate.parse("2026-11-01"), LocalDate.parse("2026-11-30"),
            AiQueryGroup.TAG, tags = listOf(AiQueryTag(5, "Trip")))
        assertEquals(call, AiConversations.decodeQuery(AiConversations.encodeQuery(call)))
    }

    @Test fun account_candidates_survive_storing_and_appear_in_waiting_draft_status() {
        val draft = AiBillDraft(BillType.TRANSFER, 500, "CNY", occurredAt = LocalDateTime.of(2026, 11, 1, 9, 0),
            accountCandidates = listOf(12L, 13L), toAccountCandidates = listOf(21L, 22L))
        val expectedMs = draft.occurredAt.toInstant(java.time.ZoneOffset.UTC).toEpochMilli()
        assertEquals(draft.copy(occurredAtMs = expectedMs), AiConversations.decodeDraft(AiConversations.encodeDraft(draft)))
        // Legacy JSON without candidate keys decodes cleanly with empty lists.
        val legacy = AiConversations.encodeDraft(draft.copy(accountCandidates = emptyList(), toAccountCandidates = emptyList()))
        assertFalse(legacy.contains("account_candidates"))
        val decodedLegacy = AiConversations.decodeDraft(legacy)!!
        assertEquals(emptyList<Long>(), decodedLegacy.accountCandidates)
        assertEquals(emptyList<Long>(), decodedLegacy.toAccountCandidates)

        val waiting = draft(1, "d1", "PENDING").copy(payload = AiConversations.encodeDraft(draft))
        val status = AiConversations.status(listOf(waiting))
        assertTrue(status, status.contains("account: unpicked (candidates: 12, 13);"))
        assertTrue(status, status.contains("to_account: unpicked (candidates: 21, 22);"))
    }

    @Test fun repeat_and_query_recurring_survive_storing_and_report_removal_in_status() {
        val repeat = dev.valnook.domain.ai.AiRepeatDraft(
            unit = dev.valnook.domain.model.RepeatUnit.MONTH,
            every = 3,
            monthEnd = true,
            endCount = 4,
            name = "Cloud",
        )
        val draft = AiBillDraft(BillType.EXPENSE, 3000, "CNY", occurredAt = LocalDateTime.of(2026, 11, 1, 9, 0),
            repeat = repeat)
        val expectedMs = draft.occurredAt.toInstant(java.time.ZoneOffset.UTC).toEpochMilli()
        val encoded = AiConversations.encodeDraft(draft)
        assertEquals(draft.copy(occurredAtMs = expectedMs), AiConversations.decodeDraft(encoded))
        assertTrue(AiConversations.status(listOf(draft(1, "d1", "PENDING").copy(payload = encoded)))
            .contains("repeat: MONTH every 3;"))

        val cleared = AiConversations.encodeDraft(draft.copy(repeat = null), repeatCleared = true)
        assertTrue(AiConversations.isRepeatCleared(cleared))
        assertTrue(AiConversations.status(listOf(draft(1, "d1", "PENDING").copy(payload = cleared)))
            .contains("repeat: removed by the user;"))

        val call = AiQueryCall(true, null, LocalDate.parse("2026-11-20"), LocalDate.parse("2026-12-20"),
            recurring = true, recurringDays = 30, recurringIncludeStopped = true)
        assertEquals(call, AiConversations.decodeQuery(AiConversations.encodeQuery(call)))
    }

    @Test fun stated_settlement_fields_survive_storing_and_appear_in_waiting_draft_status() {
        val draft = AiBillDraft(
            type = BillType.EXPENSE,
            amountMinor = 2099,
            currencyCode = "USD",
            occurredAt = LocalDateTime.of(2026, 12, 20, 10, 0),
            accountCandidates = listOf(10L, 11L),
            statedAccountAmount = "167",
            statedAccountCurrency = "HKD",
            statedRate = "7.95",
        )
        val expectedMs = draft.occurredAt.toInstant(java.time.ZoneOffset.UTC).toEpochMilli()
        val encoded = AiConversations.encodeDraft(draft)
        assertEquals(draft.copy(occurredAtMs = expectedMs), AiConversations.decodeDraft(encoded))

        val legacy = AiConversations.encodeDraft(
            draft.copy(statedAccountAmount = null, statedAccountCurrency = null, statedRate = null),
        )
        assertFalse(legacy.contains("stated_account_amount"))
        val decodedLegacy = AiConversations.decodeDraft(legacy)!!
        assertNull(decodedLegacy.statedAccountAmount)
        assertNull(decodedLegacy.statedAccountCurrency)
        assertNull(decodedLegacy.statedRate)

        val status = AiConversations.status(listOf(draft(1, "d1", "PENDING").copy(payload = encoded)))
        assertTrue(status, status.contains("account_amount: 167 HKD;"))
    }
}
