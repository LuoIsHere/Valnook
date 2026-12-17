package dev.valnook.data.ai

import dev.valnook.domain.ai.AiAccountChoice
import dev.valnook.domain.ai.AiQueryCall
import dev.valnook.domain.ai.AiQueryGroup
import dev.valnook.domain.calculation.CreditBillingCalendar
import dev.valnook.domain.calculation.CreditCycleSummary
import dev.valnook.domain.model.*
import org.junit.Assert.*
import org.junit.Test
import java.math.BigDecimal
import java.math.BigInteger
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.YearMonth
import java.time.ZoneId

/** Past balances worked back as the app works them out everywhere. Synthetic data only. */
class AiBalanceHistoryTest {
    private val zone = ZoneId.of("Asia/Shanghai")
    private val today = LocalDate.parse("2026-11-20")
    private val now = LocalDateTime.parse("2026-11-20T12:00")
    private val cny = Currency.of("CNY")
    private val usd = Currency.of("USD")
    private val rule = CreditDueRule.AfterStatementDays(20)
    private fun at(day: String, hour: Int = 12) = LocalDate.parse(day).atTime(hour, 0).atZone(zone).toInstant().toEpochMilli()
    private fun entry(id: Long, day: String, delta: Long, kind: AiChangeKind) = AiHistoryEntry(id, at(day), delta, kind)

    private val savings = AiHistoryAccount(CashAccount(1, cny, 1_000_000, 1, id = 1, name = "Savings"), at("2026-01-01", 0))
    private val card = AiHistoryAccount(CashAccount(2, cny, -150_000, 1, id = 2, name = "Card",
        creditProfile = CreditAccountProfile(5_000_000, 7, rule, null)), at("2026-01-01", 0))
    // Added on 2026-09-10 at noon, with a bill dated before it.
    private val dollars = AiHistoryAccount(CashAccount(1, usd, 50_000, 1, id = 3, name = "Dollars"), at("2026-09-10"))
    private val entries = listOf(
        entry(1, "2026-08-05", 500_000, AiChangeKind.INCOME),
        entry(1, "2026-08-10", -20_000, AiChangeKind.EXPENSE),
        entry(2, "2026-08-20", -150_000, AiChangeKind.EXPENSE),
        entry(1, "2026-09-01", -100_000, AiChangeKind.CARD_REPAYMENT),
        entry(2, "2026-09-01", 100_000, AiChangeKind.CARD_REPAYMENT),
        entry(3, "2026-09-01", -5_000, AiChangeKind.EXPENSE),
        entry(2, "2026-09-03", 5_000, AiChangeKind.REFUNDS),
        entry(3, "2026-09-10", 45_000, AiChangeKind.MANUAL),
        entry(1, "2026-09-15", 3_000, AiChangeKind.MANUAL),
        entry(2, "2026-10-02", -1_000, AiChangeKind.MANUAL),
        entry(3, "2026-10-05", 10_000, AiChangeKind.INCOME),
        entry(1, "2026-10-31", -50_000, AiChangeKind.EXPENSE),
        entry(2, "2026-11-10", 50_000, AiChangeKind.CARD_REPAYMENT),
        // Dated after today: in today's balance, never in a past day's.
        entry(1, "2026-11-25", -10_000, AiChangeKind.EXPENSE),
    ).sortedBy { it.atMs }
    private val accounts = listOf(savings, card, dollars)
    private val sent = listOf(AiAccountChoice(1, "Synthetic Bank · Savings", "CNY", false),
        AiAccountChoice(2, "Synthetic Card · A", "CNY", false, credit = true), AiAccountChoice(3, "Synthetic Bank · Dollars", "USD", false))
    private fun data(settings: AppSettings = AppSettings(cny, listOf(FxRate(usd, cny, BigDecimal("7.0"))))) = AiHistoryData(
        AssetSnapshot(listOf(SavingsAccount(1, "Synthetic Bank", ""), SavingsAccount(2, "Synthetic Card", "")),
            accounts.map { it.account }, emptyList(), emptyList(), emptyList(), settings), accounts, entries)
    private fun rates(settings: AppSettings): (String, LocalDate) -> BigDecimal? =
        { code, _ -> if (code == settings.baseCurrency?.code) BigDecimal.ONE else settings.rates.firstOrNull { it.sourceCurrency.code == code }?.rate }
    private fun changes(ids: List<Long> = emptyList(), group: AiQueryGroup = AiQueryGroup.NONE, from: String = "2026-08-01",
        to: String = "2026-10-31", settings: AppSettings = AppSettings(cny, listOf(FxRate(usd, cny, BigDecimal("7.0"))))): String {
        val call = AiQueryCall(true, null, LocalDate.parse(from), LocalDate.parse(to), group, accountIds = ids, balanceChanges = true)
        return AiHistoryText.changes(call, data(settings), sent, call.from, call.to, today, zone, now, rates(settings)).text
    }

    @Test fun each_day_matches_the_balance_chart() {
        val dates = CashTrendRules.dates(now.atZone(zone).toInstant(), zone)
        accounts.forEach { account ->
            val chart = CashTrendRules.calculate(account.account.balance_minor,
                entries.filter { it.accountId == account.account.id && it.atMs >= AiBalanceHistory.startOf(dates.first(), zone) }
                    .map { CashTrendChange(it.atMs, it.deltaMinor) }, account.knownFromMs, now.atZone(zone).toInstant(), zone)
            val ours = AiBalanceHistory.daily(account, entries, dates.first(), today, today, zone).drop(1)
            assertEquals(chart.map { it.date }, ours.map { it.first })
            chart.zip(ours).forEach { (point, day) ->
                // The chart draws days before an account's records as zero; here they are unknown.
                assertEquals("${account.account.name} ${point.date}", point.balanceMinor, day.second?.let(BigInteger::valueOf) ?: BigInteger.ZERO)
                if (day.second == null) assertTrue(point.date < LocalDate.parse("2026-09-10"))
            }
        }
    }

    @Test fun start_and_changes_add_up_to_the_end() {
        val span = requireNotNull(AiBalanceHistory.span(savings, entries, LocalDate.parse("2026-08-01"), LocalDate.parse("2026-10-31"), today, zone))
        assertEquals(677_000L, span.start)
        assertEquals(1_010_000L, span.end)
        assertEquals(span.end - span.start, span.byKind.values.sum())
        assertEquals(LocalDate.parse("2026-08-01") to 677_000L, span.lowest)
        assertEquals(LocalDate.parse("2026-08-05") to 1_177_000L, span.highest)
        assertEquals(1, span.manualCount)
        // To today: today's balance, with the bill dated after it.
        val toToday = requireNotNull(AiBalanceHistory.span(savings, entries, LocalDate.parse("2026-11-01"), today, today, zone))
        assertEquals(1_000_000L, toToday.end)
        assertEquals(-10_000L, toToday.future)
        assertEquals(toToday.end - toToday.start, toToday.byKind.values.sum())
        // An account added inside the range starts from the end of its first day: its opening balance and the bill
        // dated before it are not changes.
        val added = requireNotNull(AiBalanceHistory.span(dollars, entries, LocalDate.parse("2026-08-01"), LocalDate.parse("2026-10-31"), today, zone))
        assertTrue(added.added)
        assertEquals(LocalDate.parse("2026-09-10"), added.startDay)
        assertEquals(40_000L, added.start)
        assertEquals(mapOf(AiChangeKind.INCOME to 10_000L), added.byKind)
        assertNull(AiBalanceHistory.span(dollars, entries, LocalDate.parse("2026-08-01"), LocalDate.parse("2026-09-09"), today, zone))
    }

    @Test fun each_account_and_the_totals_tell_their_changes() {
        val each = changes(listOf(1, 3))
        assertTrue(each, each.contains("1 Synthetic Bank · Savings CNY: start 6770.00, end 10100.00, change +3330.00; lowest " +
            "6770.00 on 2026-08-01, highest 11770.00 on 2026-08-05; changes: income +5000.00, expenses -700.00, credit card " +
            "repayments -1000.00; balance edits by hand: 1, +30.00 in all, the latest on 2026-09-15"))
        assertTrue(each, each.contains("3 Synthetic Bank · Dollars USD: start 400.00, end 500.00, change +100.00; lowest 400.00 " +
            "on 2026-09-10, highest 500.00 on 2026-10-05; changes: income +100.00; records start on 2026-09-10, so it starts " +
            "from the end of that day"))
        // No balance of a single day: two lines of a header and one line for each account.
        assertEquals(4, each.lines().size)

        val totals = changes()
        assertTrue(totals, totals.contains("- CNY credit cards (1): start -1540.00, end -2000.00, change -460.00; lowest -3040.00 " +
            "on 2026-08-20, highest -1540.00 on 2026-08-01; changes: expenses -1500.00, refunds and reimbursements +50.00, " +
            "credit card repayments +1000.00; balance edits by hand: 1, -10.00 in all, the latest on 2026-10-02"))
        assertTrue(totals, totals.contains("- USD cash accounts (1): start 0.00, end 500.00, change +500.00; lowest 400.00 on " +
            "2026-09-10, highest 500.00 on 2026-10-05; changes: income +100.00; of the change, 400.00 is what accounts whose " +
            "records start in the range held at the end of their first day, not money coming in or going out, and +100.00 is " +
            "the changes listed"))
        assertTrue(totals, totals.contains("In CNY at each day's rates (today's where a day has none), so changes include " +
            "exchange-rate effects: cash accounts 6770.00 at the end of 2026-07-31, 13600.00 at the end of 2026-10-31; credit " +
            "cards -1540.00 at the end of 2026-07-31, -2000.00 at the end of 2026-10-31."))
        assertFalse(totals.contains("Synthetic Bank"))
        val noRate = changes(settings = AppSettings(cny, emptyList()))
        assertTrue(noRate, noRate.contains("Left out, no exchange rate to CNY: USD."))
        assertTrue(changes(settings = AppSettings()).contains("No base currency is set in the app, so there is no total in one currency."))
    }

    @Test fun transfers_between_cash_accounts_are_netted_in_the_totals() {
        val other = AiHistoryAccount(CashAccount(1, cny, 30_000, 1, id = 4, name = "Wallet"), at("2026-01-01", 0))
        val moves = listOf(AiHistoryEntry(1, at("2026-10-10"), -30_000, AiChangeKind.TRANSFER_OUT),
            AiHistoryEntry(4, at("2026-10-10"), 30_000, AiChangeKind.TRANSFER_IN))
        val result = AiHistoryText.changes(AiQueryCall(true, null, LocalDate.parse("2026-10-01"), LocalDate.parse("2026-10-20"),
            balanceChanges = true), AiHistoryData(data().snapshot, listOf(savings, other), moves),
            sent + AiAccountChoice(4, "Synthetic Bank · Wallet", "CNY", false), LocalDate.parse("2026-10-01"),
            LocalDate.parse("2026-10-20"), today, zone, now) { _, _ -> BigDecimal.ONE }.text
        assertTrue(result, result.contains("- CNY cash accounts (2): start 10300.00, end 10300.00, change 0.00;"))
        assertFalse(result, result.contains("transfers, net") || result.contains("transfers in") || result.contains("transfers out"))
    }

    @Test fun months_give_month_ends_and_their_changes() {
        val each = changes(listOf(1), AiQueryGroup.MONTH)
        assertTrue(each, each.contains("1 Synthetic Bank · Savings CNY, month-end balance (change in the month):\n" +
            "- 2026-08: 11570.00 (+4800.00)\n- 2026-09: 10600.00 (-970.00)\n- 2026-10: 10100.00 (-500.00)"))
        val totals = changes(group = AiQueryGroup.MONTH)
        assertTrue(totals, totals.contains("USD cash accounts (1):\n- 2026-08: no record\n" +
            "- 2026-09: 400.00 (0.00; plus 400.00 on accounts whose records start this month)\n- 2026-10: 500.00 (+100.00)"))
        assertTrue(totals, totals.contains("- 2026-08: cash accounts 11570.00, available cash 11570.00, credit cards -3040.00"))
        assertTrue(totals, totals.contains("- 2026-10: cash accounts 13600.00, available cash 13600.00, credit cards -2000.00"))
        // A leap year's February ends on the 29th.
        val leap = AiHistoryAccount(CashAccount(1, cny, 100_000, 1, id = 1, name = "Savings"), at("2024-01-01", 0))
        val leapEntries = listOf(AiHistoryEntry(1, at("2024-02-29", 23), 20_000, AiChangeKind.INCOME),
            AiHistoryEntry(1, at("2024-03-01", 0), -5_000, AiChangeKind.EXPENSE))
        val leapText = AiHistoryText.changes(AiQueryCall(true, null, LocalDate.parse("2024-02-01"), LocalDate.parse("2024-03-31"),
            AiQueryGroup.MONTH, accountIds = listOf(1), balanceChanges = true), AiHistoryData(data().snapshot, listOf(leap), leapEntries),
            sent, LocalDate.parse("2024-02-01"), LocalDate.parse("2024-03-31"), today, zone, now) { _, _ -> BigDecimal.ONE }.text
        assertTrue(leapText, leapText.contains("- 2024-02: 1050.00 (+200.00)\n- 2024-03: 1000.00 (-50.00)"))
    }

    @Test fun a_past_day_gives_balances_without_limits() {
        fun past(day: String): AiBalanceText.Past {
            val date = LocalDate.parse(day)
            val cut = AiBalanceHistory.startOf(date.plusDays(1), zone)
            return AiBalanceText.Past(date, accounts.associate { account ->
                account.account.id to AiBalanceHistory.balanceOn(account,
                    entries.filter { it.accountId == account.account.id && it.atMs >= cut }.sumOf { it.deltaMinor }, date, zone)
            }, accounts.associate { it.account.id to AiBalanceHistory.dayOf(it.knownFromMs, zone) }) { code ->
                if (code == "USD") BigDecimal("7.0") else BigDecimal.ONE
            }
        }
        val call = AiQueryCall(true, null, LocalDate.parse("2026-09-30"), LocalDate.parse("2026-09-30"), balances = true, pastBalances = true)
        val text = AiBalanceText.balances(call, data().snapshot, sent, now, past("2026-09-30")).text
        assertTrue(text, text.contains("Balances at the end of 2026-09-30, in each account's own currency. Worked back from " +
            "today's balances less later entries, for accounts that still exist, with today's settings for available cash; " +
            "credit limits are not available for past days."))
        assertTrue(text, text.contains("- CNY: cash accounts 10600.00, of which available cash 10600.00; credit cards owe 1990.00"))
        assertTrue(text, text.contains("In CNY at the rates of 2026-09-30 (today's where that day has none): cash accounts " +
            "13400.00, available cash 13400.00; credit cards owe 1990.00."))
        assertTrue(text, text.contains("Credit cards (id name currency | then):\n2 Synthetic Card · A CNY | owes 1990.00"))
        assertFalse(text, text.contains("| total"))
        val before = AiBalanceText.balances(call, data().snapshot, sent, now, past("2026-09-05")).text
        assertTrue(before, before.contains("No record on 2026-09-05, as their records start later: 3 Synthetic Bank · Dollars (from 2026-09-10)."))
        assertFalse(before.contains("USD"))
    }

    @Test fun statements_follow_on_from_each_other() {
        val profile = requireNotNull(card.account.creditProfile)
        val current = CreditBillingCalendar.currentCycle(today, profile)
        val cycles = (3 downTo 1).map { CreditBillingCalendar.cycle(current.month.minusMonths(it.toLong()), profile) }
        val statements = AiBalanceHistory.statements(card, entries, cycles, current, zone)
        assertEquals(listOf(199_000L, 200_000L, 200_000L), statements.map { it.owed })
        assertEquals(listOf(145_000L, 0L, 0L), statements.map { it.netSpent })
        statements.zipWithNext().forEach { (one, next) ->
            assertEquals(next.owed, one.owed!! + next.netSpent - one.repaidAfter + one.otherAfter)
        }
        val text = AiHistoryText.statements(sent[1], card, statements, today, now).text
        assertTrue(text, text.contains("- statement 2026-09-07, due 2026-09-27: owed 1990.00; net spent 1450.00; next cycle " +
            "repaid 0.00, other changes +10.00"))
        assertTrue(text, text.contains("- statement 2026-11-07, due 2026-11-27: owed 2000.00; net spent 0.00; repaid since " +
            "500.00, other changes 0.00 (current cycle, to date); left to pay 1500.00, due 2026-11-27 (in 7 days)"))
        // The card's page has the latest the same way.
        val page = CreditCycleSummary.of(current, CreditCycleTotals(0, 0, 50_000), cycles.last(), -200_000)
        assertEquals(150_000L, page.previousRemainingMinor)
        // A card added after a statement has no record of it.
        val young = AiHistoryAccount(card.account, card.knownFromMs, createdAtMs = at("2026-10-01"))
        assertEquals(listOf(null, 200_000L, 200_000L), AiBalanceHistory.statements(young, entries, cycles, current, zone).map { it.owed })
    }

    @Test fun the_history_tools_are_read_only_while_sending_balances_is_on() {
        val off = AiQueryReader(emptyList(), sent, today)
        listOf(AiBalanceTools.CHANGES to """{"from":"2026-08-01","to":"2026-10-31"}""",
            AiQueryTools.CYCLES to """{"account_id":2,"last":3}""").forEach { (name, arguments) ->
            assertThrows(name, AiQueryError::class.java) { off.read(name, arguments) }
        }
        val on = AiQueryReader(emptyList(), sent, today, balances = true)
        assertEquals(AiQueryCall(true, null, LocalDate.parse("2026-10-31"), LocalDate.parse("2026-10-31"), balances = true, pastBalances = true),
            on.read(AiBalanceTools.BALANCES, """{"on":"2026-10-31"}"""))
        // Today is the same as not asking for a day; a day to come is refused.
        assertEquals(AiQueryCall(true, null, today, today, balances = true), on.read(AiBalanceTools.BALANCES, """{"on":"2026-11-20"}"""))
        assertThrows(AiQueryError::class.java) { on.read(AiBalanceTools.BALANCES, """{"on":"2026-11-21"}""") }
        // A range runs to today at most, and is cut to its last 13 months.
        assertEquals(AiQueryCall(true, null, LocalDate.parse("2025-10-21"), today, AiQueryGroup.MONTH, accountIds = listOf(1),
            shortened = true, balanceChanges = true),
            on.read(AiBalanceTools.CHANGES, """{"from":"2024-01","to":"2027-01-01","account_ids":[1],"group_by":"month"}"""))
        listOf("""{"from":"2026-12-01","to":"2026-12-31"}""", """{"from":"2026-08-01","to":"2026-10-31","group_by":"DAY"}""",
            """{"from":"2026-08-01"}""", """{"from":"2026-08-01","to":"2026-10-31","account_ids":[9]}""").forEach {
            assertThrows(it, AiQueryError::class.java) { on.read(AiBalanceTools.CHANGES, it) }
        }
        assertEquals(AiQueryCall(true, null, today, today, accountIds = listOf(2), cycles = true, cycleLast = 13),
            on.read(AiQueryTools.CYCLES, """{"account_id":2,"last":13}"""))
        listOf("""{"last":3}""", """{"account_id":2,"last":1}""", """{"account_id":2,"last":14}""",
            """{"account_id":2,"last":3,"statement_month":"2026-10"}""").forEach {
            assertThrows(it, AiQueryError::class.java) { on.read(AiQueryTools.CYCLES, it) }
        }
        listOf(AiQueryCall(true, null, today, today, accountIds = listOf(2), cycles = true, cycleLast = 4),
            AiQueryCall(true, null, LocalDate.parse("2026-10-31"), LocalDate.parse("2026-10-31"), balances = true, pastBalances = true),
            AiQueryCall(true, null, LocalDate.parse("2026-08-01"), today, AiQueryGroup.MONTH, balanceChanges = true)).forEach {
            assertEquals(it, AiConversations.decodeQuery(AiConversations.encodeQuery(it)))
            assertTrue(it.touchesBalances(balancesOn = false))
        }
    }

    @Test fun entries_are_grouped_by_what_made_them() {
        assertEquals(AiChangeKind.CARD_REPAYMENT, AiChangeKind.of("BILL", "TRANSFER", toCard = true, deltaMinor = -100))
        assertEquals(AiChangeKind.CARD_REPAYMENT, AiChangeKind.of("BILL_TRANSFER_IN", "TRANSFER", toCard = true, deltaMinor = 100))
        assertEquals(AiChangeKind.TRANSFER_OUT, AiChangeKind.of("BILL", "TRANSFER", toCard = false, deltaMinor = -100))
        assertEquals(AiChangeKind.TRANSFER_IN, AiChangeKind.of("BILL_TRANSFER_IN", "TRANSFER", toCard = false, deltaMinor = 100))
        assertEquals(AiChangeKind.REFUNDS, AiChangeKind.of("BILL", "REIMBURSEMENT", toCard = false, deltaMinor = 100))
        assertEquals(AiChangeKind.MANUAL, AiChangeKind.of("CASH_SET", null, toCard = false, deltaMinor = 100))
        listOf("TRADE", "DIVIDEND", "TERM_OPEN", "TERM_CLOSE", "BILL_REMOVED").forEach {
            assertEquals(it, AiChangeKind.OTHER, AiChangeKind.of(it, null, toCard = false, deltaMinor = 100))
        }
    }
}
