package dev.valnook.data.ai

import dev.valnook.domain.ai.AiAccountChoice
import dev.valnook.domain.ai.AiQueryCall
import dev.valnook.domain.calculation.CreditBillingCalendar
import dev.valnook.domain.calculation.CreditCycleSummary
import dev.valnook.domain.model.*
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.*
import org.junit.Test
import java.math.BigDecimal
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.YearMonth

/** Balances and what cards owe, worked out as the Accounts page and a card's page show them. Synthetic data only. */
class AiBalancesTest {
    private val cny = Currency.of("CNY")
    private val usd = Currency.of("USD")
    private val now = LocalDateTime.parse("2026-11-20T12:00")
    private val rule = CreditDueRule.AfterStatementDays(20)
    private fun card(id: Long, balance: Long, limit: Long?, source: Long? = null, shown: Boolean = true) =
        CashAccount(2, cny, balance, 1, id = id, name = "Card $id", creditProfile = CreditAccountProfile(limit, 7, rule, source),
            showOnAccountsPage = shown)

    private val accounts = listOf(
        CashAccount(1, cny, 950_000, 1, id = 11, name = "Savings"),
        CashAccount(1, cny, 50_000, 1, id = 12, name = "Reserve", includeInAvailableCash = false),
        CashAccount(1, usd, 10_000, 1, id = 13, name = "Dollars"),
        CashAccount(1, cny, 777_700, 1, id = 14, name = "Hidden savings", showOnAccountsPage = false),
        card(21, -318_000, 5_000_000), card(22, 2_000, null, source = 21), card(23, -100_000, null, source = 21, shown = false))
    private val sent = listOf(
        AiAccountChoice(11, "Synthetic Bank · Savings", "CNY", favorite = true),
        AiAccountChoice(12, "Synthetic Bank · Reserve", "CNY", favorite = false),
        AiAccountChoice(13, "Synthetic Bank · Dollars", "USD", favorite = false),
        AiAccountChoice(21, "Synthetic Card · A", "CNY", favorite = false, credit = true),
        AiAccountChoice(22, "Synthetic Card · B", "CNY", favorite = false, credit = true))
    private fun snapshot(cash: List<CashAccount> = accounts, settings: AppSettings =
        AppSettings(cny, listOf(FxRate(usd, cny, BigDecimal("7.0"))))) = AssetSnapshot(
        listOf(SavingsAccount(1, "Synthetic Bank", ""), SavingsAccount(2, "Synthetic Card", "")),
        cash, emptyList(), emptyList(), emptyList(), settings)
    private val today = LocalDate.parse("2026-11-20")
    private fun call(ids: List<Long> = emptyList(), actual: Long? = null) =
        AiQueryCall(true, null, today, today, accountIds = ids, balances = true, actualBalanceMinor = actual)

    @Test fun balances_give_totals_first_and_each_listed_account_as_the_accounts_page_does() {
        val result = AiBalanceText.balances(call(), snapshot(), sent, now)
        val text = result.text
        assertTrue(text, text.startsWith("As of 2026-11-20 12:00, from the records in the app."))
        assertTrue(text, text.contains("- CNY: cash accounts 10000.00, of which available cash 9500.00; " +
            "credit cards owe 3180.00 and hold 20.00 in credit balances"))
        assertTrue(text, text.contains("- USD: cash accounts 100.00, of which available cash 100.00"))
        assertTrue(text, text.contains("In CNY at today's rates: cash accounts 10700.00, available cash 10200.00; credit cards owe 3180.00."))
        assertTrue(text.indexOf("Totals by currency") < text.indexOf("11 Synthetic Bank · Savings"))
        assertTrue(text, text.contains("12 Synthetic Bank · Reserve CNY | 500.00 | not counted as available cash"))
        // The shared limit counts the hidden card's debt, as the Accounts page does, without naming it.
        assertTrue(text, text.contains("21 Synthetic Card · A CNY | owes 3180.00 | total 50000.00, used 4180.00, " +
            "available 45840.00, shared with 2 other card(s)"))
        assertTrue(text, text.contains("22 Synthetic Card · B CNY | credit balance 20.00 | total 50000.00"))
        assertFalse(text.contains("Hidden") || text.contains("7777") || text.contains("Card 23"))
        assertTrue(text, text.contains("2 sub-account(s) not shown on the Accounts page are left out of these totals, " +
            "so available cash may differ from what the app shows."))
        assertEquals(5, result.rows)
    }

    @Test fun a_balance_from_the_bank_is_compared_with_the_record() {
        val savings = AiBalanceText.balances(call(listOf(11), actual = 960_000), snapshot(), sent, now).text
        assertTrue(savings, savings.contains("it shows 9600.00 balance; the app records 9500.00 balance, 100.00 less than the bank's."))
        // Only the account asked about: no other rows, and nothing said about what the totals leave out.
        assertFalse(savings.contains("Reserve") || savings.contains("left out"))
        val card = AiBalanceText.balances(call(listOf(21), actual = 318_000), snapshot(), sent, now).text
        assertTrue(card, card.contains("it shows 3180.00 owed; the app records 3180.00 owed, the same."))
    }

    @Test fun without_a_base_currency_or_a_rate_the_totals_say_so() {
        val noBase = AiBalanceText.balances(call(), snapshot(settings = AppSettings()), sent, now).text
        assertTrue(noBase, noBase.contains("No base currency is set in the app, so there is no total in one currency."))
        assertTrue(noBase.contains("- USD: cash accounts 100.00"))
        val noRate = AiBalanceText.balances(call(), snapshot(settings = AppSettings(cny, emptyList())), sent, now).text
        assertTrue(noRate, noRate.contains("In CNY at today's rates: cash accounts 10000.00, available cash 9500.00; " +
            "credit cards owe 3180.00. Left out, no exchange rate to CNY: USD."))
    }

    @Test fun past_sixty_accounts_the_rest_are_counted_but_not_listed() {
        val many = (1L..65L).map { CashAccount(1, cny, 100, 1, id = it, name = "S$it") }
        val result = AiBalanceText.balances(call(), snapshot(many), many.map { AiAccountChoice(it.id, it.name, "CNY", false) }, now)
        assertEquals(60, result.rows)
        assertTrue(result.text, result.text.contains("- CNY: cash accounts 65.00"))
        assertTrue(result.text.contains("5 more accounts not listed; ask with account_ids for them."))
    }

    @Test fun the_balance_tool_is_read_only_while_sending_balances_is_on() {
        val off = AiQueryReader(emptyList(), sent, today)
        assertThrows(AiQueryError::class.java) { off.read(AiBalanceTools.BALANCES, "{}") }
        val on = AiQueryReader(emptyList(), sent, today, balances = true)
        assertEquals(call(), on.read(AiBalanceTools.BALANCES, ""))
        assertEquals(call(listOf(11), 320_050), on.read(AiBalanceTools.BALANCES, """{"account_ids":[11],"actual_balance":"3,200.5"}"""))
        listOf("""{"actual_balance":"1.00"}""", """{"account_ids":[11,12],"actual_balance":"1.00"}""",
            """{"account_ids":[11],"actual_balance":"1.005"}""", """{"account_ids":[14]}""").forEach {
            assertThrows(it, AiQueryError::class.java) { on.read(AiBalanceTools.BALANCES, it) }
        }
        // Stored with the answer and read back as run.
        val stored = call(listOf(21), 318_000)
        assertEquals(stored, AiConversations.decodeQuery(AiConversations.encodeQuery(stored)))
        assertTrue(stored.touchesBalances(balancesOn = false))
    }

    @Test fun the_tools_change_only_while_sending_balances_is_on() {
        fun tools(balances: Boolean) = AiPrompt.chatRequest("", emptyList(), false, bills = true, queries = true, balances = balances)["tools"]!!
            .jsonArray.map { it.jsonObject["function"]!!.jsonObject }
        val off = tools(false)
        assertEquals(listOf("create_bill_drafts", "query_summary", "query_bills", "query_credit_cycles", "query_distribution"),
            off.map { it["name"]!!.jsonPrimitive.content })
        assertTrue(off[3]["description"]!!.jsonPrimitive.content.endsWith("Gives no balances, amounts owed or limits."))
        val on = tools(true)
        assertEquals(listOf("create_bill_drafts", "query_summary", "query_bills", "query_credit_cycles", "query_distribution",
            "query_balances", "query_cash_plan", "query_balance_changes"), on.map { it["name"]!!.jsonPrimitive.content })
        assertTrue(on[3]["description"]!!.jsonPrimitive.content.contains("what is left to pay"))
    }

    @Test fun cycles_with_balances_give_what_each_last_statement_left_to_pay() {
        val current = CreditBillingCalendar.cycle(YearMonth.of(2026, 12), 7, rule)
        val previous = CreditBillingCalendar.cycle(YearMonth.of(2026, 11), 7, rule)
        val none = CreditCycleTotals(0, 0, 0)
        fun summary(owedAtStatement: Long?, repaid: Long = 0) =
            CreditCycleSummary.of(current, CreditCycleTotals(0, 0, repaid), previous, owedAtStatement?.let { -it })
        val cards = listOf(card(21, -298_000, 5_000_000), card(22, -20_000, 1_000_000), card(24, -5_000, 1_000_000),
            card(25, -50_000, 1_000_000))
        val owed = mapOf(
            // Paid 200.00 of 3180.00, and the statement before it was due after this one came out.
            21L to AiBalanceText.CardOwed(summary(318_000, repaid = 20_000), -298_000, LocalDate.parse("2026-11-10")),
            // Repaid by editing the balance by hand: still 1000.00 left to pay, yet only 200.00 owed now.
            22L to AiBalanceText.CardOwed(summary(100_000), -20_000, LocalDate.parse("2026-10-27")),
            // Added after the last statement.
            24L to AiBalanceText.CardOwed(summary(null), -5_000, null),
            // Statement settings that give no cycles.
            25L to AiBalanceText.CardOwed(null, -50_000, null))
        val runner = AiQueryRunner(emptyList(), cards.map { AiAccountChoice(it.id, it.name, "CNY", false, credit = true) },
            english = true, balances = true)
        val result = runner.cycles(AiQueryCall(true, null, today, today, cycles = true),
            cards.map { it to if (it.id == 25L) null else listOf(current to none, previous to none) },
            AiBalanceText.CycleOwed(now, owed, cny) { if (it == "CNY") BigDecimal.ONE else null })
        val text = result.text
        assertTrue(text, text.startsWith("As of 2026-11-20 12:00, from the records in the app."))
        assertTrue(text, text.contains("Left to pay on the last statements: CNY 3980.00; in CNY at today's rates 3980.00."))
        assertTrue(text, text.contains("Cards whose statement settings give no cycles owe now: CNY 500.00."))
        assertTrue(text, text.contains("- last statement 2026-11-07: owed 3180.00 at the statement, paid 200.00 since, " +
            "left to pay 2980.00, due 2026-11-27 (in 7 days); current cycle due 2026-12-27 (in 37 days); owes 2980.00 now"))
        assertTrue(text, text.contains("- part of what the last statement left owing may be due earlier: the statement before it was due 2026-11-10"))
        assertTrue(text, text.contains("- it owes only 200.00 now: balance edits by hand are not counted as repayments"))
        assertTrue(text, text.contains("- last statement 2026-11-07: no record, as the card was added after it; owes 50.00 now"))
        assertTrue(text, text.contains("- its statement settings give no cycles\n- owes 500.00 now"))
        assertFalse(text.contains("Balances, amounts owed and limits are not available."))
        // Cycles count as before: two for each card with cycles.
        assertEquals(6, result.rows)
    }

    // A cash plan on 2026-11-20 with CNY as the base currency, 7 CNY to the dollar.
    private val planCards = listOf(card(21, -298_000, 5_000_000), card(22, -120_000, 1_000_000), card(25, -50_000, 1_000_000),
        CashAccount(2, usd, -1_000, 1, id = 26, name = "Card 26", creditProfile = CreditAccountProfile(100_000, 7, rule, null)))
    private val planSent = sent.take(3) + planCards.map { AiAccountChoice(it.id, "Synthetic Card · ${it.id}", it.currency.code, false, credit = true) }
    private fun cycle(month: Int, days: Int = 20) = CreditBillingCalendar.cycle(YearMonth.of(2026, month), 7, CreditDueRule.AfterStatementDays(days))
    private val planOwed = mapOf(
        // 2980.00 left of the last statement, due in 7 days; 400.00 spent since, due after 30 days.
        21L to AiBalanceText.CardOwed(CreditCycleSummary.of(cycle(12), CreditCycleTotals(50_000, 10_000, 20_000), cycle(11), -318_000), -298_000, null),
        // Due 5 days after its statement: 1000.00 past due, and 200.00 spent since, due 2026-12-12.
        22L to AiBalanceText.CardOwed(CreditCycleSummary.of(cycle(12, 5), CreditCycleTotals(20_000, 0, 0), cycle(11, 5), -100_000), -120_000, null),
        // Statement settings that give no cycles.
        25L to AiBalanceText.CardOwed(null, -50_000, null),
        // Added after its last statement.
        26L to AiBalanceText.CardOwed(CreditCycleSummary.of(cycle(12), CreditCycleTotals(1_000, 0, 0), cycle(11), null), -1_000, null))
    private val twoMonths = AiMonthlyTotals(2, YearMonth.of(2026, 9), YearMonth.of(2026, 10), BigDecimal("8000.00"),
        BigDecimal("12000.00"), false, LocalDate.parse("2026-09-15"))
    private fun plan(days: Int? = null, planned: Long? = null, currency: String? = null, settings: AppSettings =
        AppSettings(cny, listOf(FxRate(usd, cny, BigDecimal("7.0")))), monthly: AiMonthlyTotals? = twoMonths,
        reimbursements: AiReimbursements? = AiReimbursements(3, BigDecimal("428.00"), listOf(cny to 40_000L, usd to 400L))) =
        AiCashPlanText.format(AiQueryCall(true, null, today, today, cashPlanDays = days, plannedMinor = planned, plannedCurrency = currency),
            snapshot(accounts.take(3) + planCards, settings), planSent, planOwed, monthly, reimbursements, now)

    @Test fun a_cash_plan_sets_what_falls_due_against_available_cash() {
        val result = plan(planned = 100_000, currency = "USD")
        val text = result.text
        assertTrue(text, text.startsWith("As of 2026-11-20 12:00, from the records in the app.\nCash plan for the next 30 days, to 2026-12-20"))
        assertTrue(text, text.contains("- CNY: available cash 9500.00; due 3980.00 (past due 1000.00); after it: 5520.00 left; " +
            "current cycles 200.00; all that cards owe 4680.00 (500.00 of it on cards whose statement settings give no cycles); " +
            "after it: 4820.00 left"))
        assertTrue(text, text.contains("- USD: available cash 100.00; due 0.00; after it: 100.00 left; current cycles 0.00; " +
            "all that cards owe 10.00; after it: 90.00 left"))
        assertTrue(text, text.contains("In CNY at today's rates: available cash 10200.00; due 3980.00 (past due 1000.00); " +
            "after it: 6220.00 left; current cycles 200.00; all that cards owe 4750.00; after it: 5450.00 left."))
        assertTrue(text, text.contains("21 Synthetic Card · 21 CNY | statement 2026-11-07: 2980.00 left to pay, due 2026-11-27 " +
            "(in 7 days) | 400.00 spent so far, statement 2026-12-07, due 2026-12-27, after these days | owes 2980.00"))
        assertTrue(text, text.contains("22 Synthetic Card · 22 CNY | statement 2026-11-07: 1000.00 left to pay, due 2026-11-12 " +
            "(past due by 8 days) | 200.00 spent so far, statement 2026-12-07, due 2026-12-12 | owes 1200.00"))
        assertTrue(text, text.contains("25 Synthetic Card · 25 CNY | its statement settings give no cycles | - | owes 500.00"))
        assertTrue(text, text.contains("26 Synthetic Card · 26 USD | statement 2026-11-07: no record, as the card was added after it"))
        assertTrue(text, text.contains("Planned spending 1000.00 USD (7000.00 CNY at today's rate): after it, available cash: " +
            "3200.00 CNY left; after it and what is due: short by 780.00 CNY."))
        assertTrue(text, text.contains("Monthly average over 2 full month(s), 2026-09 to 2026-10, as the statistics page counts: " +
            "spending 4000.00, income 6000.00 CNY; the records cover fewer than 3 full months."))
        assertTrue(text, text.contains("Records start on 2026-09-15, so 2026-09 may be incomplete."))
        assertTrue(text, text.contains("Available cash covers about 2.5 months of that spending."))
        assertTrue(text, text.contains("To be paid back: 3 expense(s), 428.00 CNY, as the Reimbursements page counts; " +
            "after what is due, counting them: 6648.00 CNY left."))
        // The reserve is not available cash, and hidden sub-accounts are named only as left out.
        assertFalse(text.contains("Reserve") || text.contains("Hidden"))
        assertEquals(6, result.rows)
        // Looking further ahead counts the current cycles that fall due by then.
        assertTrue(plan(days = 40).text.contains("- CNY: available cash 9500.00; due 3980.00 (past due 1000.00); after it: 5520.00 left; current cycles 600.00"))
    }

    @Test fun a_cash_plan_without_a_base_currency_or_a_rate_keeps_to_one_currency() {
        val noBase = plan(planned = 100_000, currency = "CNY", settings = AppSettings(),
            reimbursements = AiReimbursements(3, null, listOf(cny to 40_000L, usd to 400L))).text
        assertTrue(noBase, noBase.contains("No base currency is set in the app, so there is no total in one currency and no monthly average."))
        assertTrue(noBase, noBase.contains("Planned spending 1000.00 CNY, set against CNY amounts only, as no base currency is set: " +
            "after it, available cash: 8500.00 CNY left; after it and what is due: 4520.00 CNY left."))
        assertTrue(noBase, noBase.contains("To be paid back: 3 expense(s): 400.00 CNY + 4.00 USD."))
        assertFalse(noBase.contains("Monthly average"))
        val noRate = plan(planned = 20_000, currency = "USD", settings = AppSettings(cny, emptyList()),
            monthly = AiMonthlyTotals(0, null, null, BigDecimal.ZERO, BigDecimal.ZERO, false)).text
        assertTrue(noRate, noRate.contains("Left out, no exchange rate to CNY: USD."))
        assertTrue(noRate, noRate.contains("Planned spending 200.00 USD, set against USD amounts only, as USD has no exchange rate " +
            "to CNY: after it, available cash: short by 100.00 USD; after it and what is due: short by 100.00 USD."))
        assertTrue(noRate, noRate.contains("No full month of bills yet, so there is no monthly average."))
    }

    @Test fun the_cash_plan_tool_reads_its_days_and_planned_spending() {
        assertThrows(AiQueryError::class.java) { AiQueryReader(emptyList(), sent, today).read(AiBalanceTools.CASH_PLAN, "{}") }
        val on = AiQueryReader(emptyList(), sent, today, balances = true, base = "CNY")
        fun call(days: Int, planned: Long? = null, currency: String? = null) =
            AiQueryCall(true, null, today, today, cashPlanDays = days, plannedMinor = planned, plannedCurrency = currency)
        assertEquals(call(30), on.read(AiBalanceTools.CASH_PLAN, "{}"))
        assertEquals(call(90, 500_000, "CNY"), on.read(AiBalanceTools.CASH_PLAN, """{"days":90,"planned_amount":"5,000"}"""))
        assertEquals(call(7, 1_000, "USD"), on.read(AiBalanceTools.CASH_PLAN, """{"days":"7","planned_amount":"10","currency":"usd"}"""))
        listOf("""{"days":0}""", """{"days":91}""", """{"days":"soon"}""", """{"currency":"USD"}""",
            """{"planned_amount":"-5"}""", """{"planned_amount":"5","currency":"XYZ"}""", """{"planned_amount":"0.001"}""").forEach {
            assertThrows(it, AiQueryError::class.java) { on.read(AiBalanceTools.CASH_PLAN, it) }
        }
        assertThrows(AiQueryError::class.java) {
            AiQueryReader(emptyList(), sent, today, balances = true).read(AiBalanceTools.CASH_PLAN, """{"planned_amount":"5"}""")
        }
        val stored = call(45, 1_000, "USD")
        assertEquals(stored, AiConversations.decodeQuery(AiConversations.encodeQuery(stored)))
        assertTrue(stored.touchesBalances(balancesOn = false))
    }
}
