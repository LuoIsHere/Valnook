package dev.valnook.data.ai

import dev.valnook.domain.ai.AiAccountChoice
import dev.valnook.domain.ai.AiSettings
import dev.valnook.domain.model.BillCategory
import dev.valnook.domain.model.BillCategoryKind
import dev.valnook.domain.model.BillTag
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import java.time.LocalDateTime

/** What every request starts with: stable, in a fixed order, and only what the design allows to be sent. */
class AiPromptTest {
    private fun category(id: Long, parent: Long?, name: String, kind: BillCategoryKind = BillCategoryKind.EXPENSE, hidden: Boolean = false) =
        BillCategory(id, kind, parent, null, name, "icon", "grey", id, hidden, null, 1)

    private val categories = listOf(
        category(12, null, "Food"), category(122, 12, "Lunch"), category(121, 12, "Breakfast"),
        category(13, null, "Old", hidden = true), category(131, 13, "Gone"),
        category(30, null, "Salary", BillCategoryKind.INCOME),
    )
    private val accounts = listOf(AiAccountChoice(9, "Synthetic Bank · Card", "USD", false, credit = true),
        AiAccountChoice(4, "Synthetic Bank · Savings", "CNY", true),
        AiAccountChoice(5, "Synthetic Bank · Hidden", "CNY", true, hidden = true))

    @Test fun categories_are_compact_by_id_without_hidden_ones() {
        val text = AiPrompt.categoryList(categories, english = true)
        assertTrue(text.contains("12 Food: 121 Breakfast, 122 Lunch"))
        assertTrue(text.contains("Income categories:\n30 Salary"))
        assertFalse(text.contains("Old"))
        assertFalse(text.contains("Gone"))
    }

    @Test fun every_shown_account_goes_with_favourites_marked_frequent() {
        assertEquals("Accounts (grouped under \"Group: <group>\" when the user put them in a custom group; " +
            "each line is id name currency type, then \"frequent\" for frequently used ones. " +
            "A name is \"account · sub-account\", or just the account when the sub-account has no name of its own):\n" +
            "4 Synthetic Bank · Savings CNY cash frequent\n9 Synthetic Bank · Card USD credit", AiPrompt.accountList(accounts))
        assertEquals("Accounts: none.", AiPrompt.accountList(emptyList()))
        assertEquals("Accounts: none.", AiPrompt.accountList(accounts.filter { it.hidden }))
    }

    @Test fun custom_account_groups_are_grouped_by_id_in_caller_order() {
        val grouped = listOf(
            AiAccountChoice(10, "Wallet", "CNY", true),
            AiAccountChoice(12, "Card A · CNY", "CNY", true, groupId = 2L, groupName = "Bank Alpha"),
            AiAccountChoice(13, "Card B · USD", "USD", false, credit = true, groupId = 2L, groupName = "Bank Alpha"),
            AiAccountChoice(14, "Card C", "CNY", false, groupId = 3L, groupName = "Bank Alpha"),
            AiAccountChoice(15, "Hidden", "CNY", false, hidden = true, groupId = 4L, groupName = "Empty Group"),
        )
        val text = AiPrompt.accountList(grouped)
        assertTrue(text.contains("\n10 Wallet CNY cash frequent\nGroup: Bank Alpha\n  12 Card A · CNY CNY cash frequent\n" +
            "  13 Card B · USD USD credit\nGroup: Bank Alpha\n  14 Card C CNY cash"))
        assertFalse(text.contains("Empty Group"))
    }

    @Test fun a_long_list_keeps_the_favourites_then_the_most_recently_used() {
        // 105 shown accounts: 1 is a favourite used longest ago, 2 was never used, the rest were used in id order.
        val many = (1L..105L).map { AiAccountChoice(it, "Synthetic $it", "CNY", it == 1L, lastUsedMs = if (it == 2L) null else it) } +
            AiAccountChoice(200, "Synthetic hidden", "CNY", true, hidden = true, lastUsedMs = 999)
        val sent = AiPrompt.sentAccounts(many).map { it.id }
        assertEquals(AiPrompt.ACCOUNT_LIMIT, sent.size)
        assertEquals(listOf(1L) + (7L..105L), sent)
        // Up to the limit nothing is dropped.
        assertEquals((1L..100L).toList(), AiPrompt.sentAccounts(many.filter { it.id <= 100 }).map { it.id })
    }

    @Test fun the_rules_say_what_amount_and_discount_mean_and_leave_refunds_to_the_bill() {
        val rules = AiPrompt.fixedRules(AiSettings(), english = false)
        assertTrue(rules.contains("set amount to the price and discount to everything taken off"))
        assertTrue(rules.contains("do not make a draft for the purchase they belong to"))
        assertTrue(rules.contains("make two drafts: the user's own share, not reimbursable"))
        assertTrue(rules.contains("evening (晚上) 19:00"))
        val tool = AiPrompt.billTool.toString()
        assertTrue(tool.contains("price before any discount"))
        assertFalse(tool.contains("amount paid"))
    }

    @Test fun the_parts_come_in_a_fixed_order_with_the_time_last() {
        val settings = AiSettings(myRules = "Coffee shops are drinks.", userNickname = "Sam", aiNickname = "Penny")
        val system = AiPrompt.system(settings, categories, accounts, LocalDateTime.of(2026, 11, 14, 8, 30), "CNY",
            english = false, zone = java.time.ZoneId.of("Asia/Shanghai"))
        val order = listOf("Rules v", "Call the user \"Sam\"", "Your name is \"Penny\"", "Coffee shops are drinks.",
            "Expense categories", "Accounts (",
            "Now: 2026-11-14 08:30, Saturday. Time zone: Asia/Shanghai (UTC+08:00); all dates and times here are in this zone. Base currency: CNY.")
        assertEquals(order.map { system.indexOf(it) }.sorted(), order.map { system.indexOf(it) })
        assertTrue(order.all { system.contains(it) })
        assertTrue(system.endsWith("Base currency: CNY."))
        assertTrue(system.contains("Simplified Chinese"))
        // Without rules or nicknames the section is left out rather than sent empty.
        assertNull(AiPrompt.personal(AiSettings()))
    }

    @Test fun accounts_are_matched_by_group_and_both_parts_of_their_names() {
        val rules = AiPrompt.fixedRules(AiSettings(), english = true)
        assertTrue(rules.contains("Rules v18:"))
        assertTrue(rules.contains("actual account currency charged or credited"))
        assertTrue(rules.contains("custom Group name"))
        assertTrue(rules.contains("account_candidates"))
        assertTrue(rules.contains("to_account_candidates"))
        val tool = AiPrompt.billTool.toString()
        assertTrue(tool.contains("account_currency"))
        assertTrue(tool.contains("account_candidates"))
        assertTrue(tool.contains("to_account_candidates"))
        assertTrue(tool.contains("\"repeat\""))
        assertTrue(rules.contains("You cannot change, pause or delete recurring bills"))
        // Questions cover a whole account or account group by listing its sub-accounts.
        val queries = AiPrompt.fixedRules(AiSettings(query = true), english = true, queries = true)
        assertTrue(queries.contains("account or account group"))
        assertTrue(queries.contains("call query_bills with the card in account_ids"))
        assertFalse(queries.contains("card's account_id"))
    }

    @Test fun shared_content_has_its_currency_read() {
        val rules = AiPrompt.fixedRules(AiSettings(), english = false)
        assertTrue(rules.contains("In screenshots, receipts and shared text, set currency on every bill"))
        assertTrue(AiPrompt.SHARE_INTRO.contains("currency"))
        // Plain yuan signs stay onshore; offshore yuan needs its own code or name.
        assertTrue(rules.contains("¥, 元, RMB -> CNY"))
        assertTrue(rules.contains("CNH only when it says CNH or offshore RMB (离岸人民币)"))
    }

    @Test fun chat_changes_only_how_much_is_said() {
        val quiet = AiPrompt.fixedRules(AiSettings(chat = false), english = true)
        val chatty = AiPrompt.fixedRules(AiSettings(chat = true), english = true)
        assertTrue(quiet.contains("one or two sentences"))
        assertTrue(chatty.contains("chat naturally"))
        assertTrue(chatty.contains("Never give investment or financial advice."))
    }

    @Test fun a_bill_request_has_the_draft_tool_and_a_limit_by_thinking() {
        val request = AiPrompt.billRequest("system", listOf(AiPrompt.message("user", "lunch 25")), thinking = false)
        assertEquals("create_bill_drafts", request["tools"]!!.jsonArray.single().jsonObject["function"]!!
            .jsonObject["name"]!!.jsonPrimitive.content)
        assertEquals(4096, request["max_tokens"]!!.jsonPrimitive.int)
        assertEquals(16384, AiPrompt.billRequest("s", emptyList(), thinking = true)["max_tokens"]!!.jsonPrimitive.int)
        assertEquals("system", request["messages"]!!.jsonArray.first().jsonObject["role"]!!.jsonPrimitive.content)
    }

    @Test fun questions_about_bills_bring_the_query_tools_and_their_rules() {
        fun names(request: JsonObject) = request["tools"]?.jsonArray.orEmpty().map {
            it.jsonObject["function"]!!.jsonObject["name"]!!.jsonPrimitive.content }
        val off = AiPrompt.fixedRules(AiSettings(), english = false)
        assertTrue(off.contains("You cannot look up the user's bills"))
        assertTrue(off.contains("AI 查询"))
        val on = AiPrompt.fixedRules(AiSettings(query = true), english = true, bills = true, queries = true)
        assertTrue(on.contains("call query_summary or query_bills"))
        assertTrue(on.contains("up to 3 rounds"))
        // How assets are spread can be asked, in shares only; amounts still cannot.
        assertTrue(on.contains("call query_distribution: it gives shares in percent only"))
        // Billing cycles can be asked, without what a card owes or its limit.
        assertTrue(on.contains("call query_credit_cycles"))
        // A cycle's bills are counted as the statistics count them, not as the cycle is.
        assertTrue(on.contains("so they need not add up to the cycle's amounts"))
        // Balances wait for their own switch, named as Settings names it; net worth never comes.
        assertTrue(on.contains("Balances, what a card owes and credit limits can be looked up once \"Send balances and credit limits\" is turned on"))
        assertTrue(on.contains("Net worth, holdings and investments cannot be looked up"))
        assertTrue(on.contains("Never give investment or financial advice."))
        assertTrue(off.contains("also need \"发送余额和信用额度\" turned on"))
        assertTrue(off.contains("how their assets are spread"))
        assertFalse(on.contains("You cannot look up the user's bills"))
        // Only questions: no drafts made in conversation, and the user is told where to turn them on.
        val onlyQueries = AiPrompt.fixedRules(AiSettings(billChat = false, query = true), english = false, bills = false, queries = true)
        assertTrue(onlyQueries.contains("Recording bills here is turned off"))
        assertTrue(onlyQueries.contains("AI 记账"))
        val conversation = listOf(AiPrompt.message("user", "How much on food this month?"))
        assertEquals(listOf("create_bill_drafts", "query_summary", "query_bills", "query_credit_cycles", "query_distribution"),
            names(AiPrompt.chatRequest("s", conversation, false, bills = true, queries = true)))
        assertEquals(listOf("query_summary", "query_bills", "query_credit_cycles", "query_distribution"),
            names(AiPrompt.chatRequest("s", conversation, false, bills = false, queries = true)))
        // Answering from results needs less room, and once the queries are used up no tool may be called.
        val answering = AiPrompt.chatRequest("s", conversation, false, bills = true, queries = true, toolsOff = true, afterQuery = true)
        assertEquals("none", answering["tool_choice"]!!.jsonPrimitive.content)
        assertEquals(2048, answering["max_tokens"]!!.jsonPrimitive.int)
        assertEquals(16384, AiPrompt.chatRequest("s", conversation, true, true, true, afterQuery = true)["max_tokens"]!!.jsonPrimitive.int)
        // The system message follows the switches unless told otherwise.
        val system = AiPrompt.system(AiSettings(query = true), categories, accounts, LocalDateTime.of(2026, 11, 20, 9, 0), "CNY", true)
        assertTrue(system.contains("call query_summary"))
        assertFalse(AiPrompt.system(AiSettings(query = true), categories, accounts, LocalDateTime.of(2026, 11, 20, 9, 0), "CNY", true,
            queries = false).contains("call query_summary"))
    }

    @Test fun sending_balances_brings_their_rules_with_the_query_tools_only() {
        val at = LocalDateTime.of(2026, 11, 20, 9, 0)
        val on = AiPrompt.system(AiSettings(query = true), categories, accounts, at, "CNY", english = true, balances = true)
        listOf("call query_balances", "call query_cash_plan and pass planned_amount", "call query_balances with on",
            "call query_balance_changes", "call query_credit_cycles with last", "pass it as actual_balance",
            "never recommend investments, loans, installments", "no minimum payments, interest, fees or installment plans",
            "Never answer from a balance, amount owed or limit in an earlier reply: query again",
            "a newly added account is not an increase in money", "Daily balances are not available",
            "end by saying the bank statement prevails", "Term deposit amounts, investments and net worth cannot be looked up")
            .forEach { assertTrue(it, on.contains(it)) }
        // The general no-advice rule gives way to the one that says what may be worked out; the shares stay.
        assertFalse(on.contains("Never give investment or financial advice."))
        assertFalse(on.contains("is turned on in Settings: say so when asked"))
        assertTrue(on.contains("call query_distribution: it gives shares in percent only."))
        // Without the query tools there is nothing to look balances up with.
        val noQueries = AiPrompt.system(AiSettings(query = true), categories, accounts, at, "CNY", english = true, queries = false,
            balances = true)
        assertFalse(noQueries.contains("call query_balances"))
        assertTrue(noQueries.contains("Never give investment or financial advice."))
        assertEquals(on.substringAfter("Rules v17:").lines().size,
            AiPrompt.system(AiSettings(query = true), categories, accounts, at, "CNY", english = true).substringAfter("Rules v17:").lines().size + 6)
        assertTrue(on.contains("query_cash_plan already includes recurring bills due within days."))
    }

    private fun tag(id: Long, name: String, hidden: Boolean = false, order: Long = id) = BillTag(id, name, "blue", order, hidden, 1)
    private val tags = listOf(tag(5, "Trip"), tag(3, "Client"), tag(7, "Old", hidden = true))
    private val at = LocalDateTime.of(2026, 11, 14, 8, 30)
    private fun request(settings: AiSettings, tags: List<BillTag>, habits: List<AiHabit> = emptyList(), queries: Boolean = false): String {
        val offer = AiPrompt.tagOffer(settings, tags, emptyMap(), bills = true, queries = queries)
        val system = AiPrompt.system(settings, categories, accounts, at, "CNY", english = true, habits, true, queries, false, offer)
        return AiPrompt.chatRequest(system, emptyList(), false, bills = true, queries = queries, tags = offer).toString()
    }

    @Test fun without_tags_or_the_switch_a_request_is_as_before_and_never_names_a_tag() {
        val habits = listOf(AiHabit("Synthetic coffee", 12, listOf(5)))
        val before = request(AiSettings(sendHabits = true), emptyList(), habits)
        // No tags at all: the switch adds nothing, not even a word on tags.
        assertEquals(before, request(AiSettings(sendHabits = true, autoTag = true), emptyList(), habits))
        assertFalse(Regex("\\btag", RegexOption.IGNORE_CASE).containsMatchIn(before))
        // Tags but the switch off: no names and no tag_ids, only that drafts cannot take them.
        val off = request(AiSettings(sendHabits = true), tags, habits)
        assertFalse(off.contains("Trip"))
        assertFalse(off.contains("tag_ids"))
        assertTrue(off.contains("You cannot set tags on drafts"))
        assertTrue(off.contains("Synthetic coffee -> 12\\n"))
    }

    @Test fun with_the_switch_on_the_shown_tags_are_listed_by_id_and_drafts_can_take_them() {
        val on = AiPrompt.system(AiSettings(autoTag = true, sendHabits = true), categories, accounts, at, "CNY", english = true,
            listOf(AiHabit("Synthetic coffee", 12, listOf(5, 7)), AiHabit("Synthetic bread", 12)), true, false, false,
            AiPrompt.tagOffer(AiSettings(autoTag = true), tags, emptyMap(), bills = true, queries = false))
        assertTrue(on.contains("Tags (id name), for tag_ids:\n3 Client\n5 Trip"))
        assertFalse(on.contains("Old"))
        // The list comes after the accounts and before the habits, which give the listed tags of each note.
        assertTrue(on.indexOf("Accounts (") < on.indexOf("Tags (id name)"))
        assertTrue(on.indexOf("Tags (id name)") < on.indexOf("Recent bills"))
        assertTrue(on.contains("Recent bills (note -> category id; tag ids), as hints:\nSynthetic coffee -> 12; tags 5\nSynthetic bread -> 12"))
        assertTrue(on.contains("- tag_ids: tags from the Tags list that clearly fit the bill"))
        assertFalse(on.contains("You cannot set tags"))
        val tool = AiPrompt.billTool(true).toString()
        assertTrue(tool.contains("\"tag_ids\""))
        assertEquals(AiPrompt.billTool.toString(), AiPrompt.billTool(false).toString())
        assertFalse(AiPrompt.billTool.toString().contains("tag_ids"))
    }

    @Test fun a_long_tag_list_keeps_the_most_recently_used() {
        val many = (1L..105L).map { tag(it, "Synthetic $it") } + tag(300, "Synthetic hidden", hidden = true)
        // 1 to 5 were never used; the rest in id order.
        val sent = AiPrompt.sentTags(many, (6L..105L).associateWith { it * 10 })
        assertEquals((6L..105L).toList(), sent.map { it.id })
        assertEquals((1L..100L).toList(), AiPrompt.sentTags(many.filter { it.id <= 100 }, emptyMap()).map { it.id })
    }

    @Test fun queries_name_tags_only_for_a_user_who_has_them() {
        val asked = request(AiSettings(query = true), tags, queries = true)
        assertTrue(asked.contains("When a question names one, pass its name in tags; to compare them, group by TAG."))
        assertTrue(AiQueryTools.summaryTool(true).toString().contains("\"TAG\""))
        assertTrue(AiQueryTools.billsTool(true).toString().contains("\"tags\""))
        val none = request(AiSettings(query = true), emptyList(), queries = true)
        assertFalse(none.contains("TAG"))
        assertFalse(none.contains("\"tags\""))
        assertEquals(18, AiPrompt.RULES_VERSION)
    }

    @Test fun recurring_query_tool_and_rule_appear_only_when_recurring_bills_exist() {
        fun toolNames(req: JsonObject) = req["tools"]?.jsonArray.orEmpty().map {
            it.jsonObject["function"]!!.jsonObject["name"]!!.jsonPrimitive.content }
        val without = AiPrompt.chatRequest("s", emptyList(), false, bills = true, queries = true, recurring = false)
        assertFalse("query_recurring" in toolNames(without))
        val with = AiPrompt.chatRequest("s", emptyList(), false, bills = true, queries = true, recurring = true)
        assertTrue("query_recurring" in toolNames(with))
        val rulesWithout = AiPrompt.fixedRules(AiSettings(query = true), english = true, queries = true, recurring = false)
        assertFalse(rulesWithout.contains("call query_recurring"))
        val rulesWith = AiPrompt.fixedRules(AiSettings(query = true), english = true, queries = true, recurring = true)
        assertTrue(rulesWith.contains("call query_recurring"))
    }
}
