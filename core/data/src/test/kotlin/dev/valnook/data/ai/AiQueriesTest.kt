package dev.valnook.data.ai

import dev.valnook.domain.ai.AiAccountChoice
import dev.valnook.domain.ai.AiDistributionBy
import dev.valnook.domain.ai.AiQueryCall
import dev.valnook.domain.ai.AiQueryGroup
import dev.valnook.domain.ai.AiQuerySort
import dev.valnook.domain.ai.AiQueryTag
import dev.valnook.domain.calculation.AssetDistribution
import dev.valnook.domain.calculation.DistributionPart
import dev.valnook.domain.fx.FxContext
import dev.valnook.domain.fx.FxRateResolver
import dev.valnook.domain.model.*
import org.junit.Assert.*
import org.junit.Test
import java.math.BigDecimal
import java.math.RoundingMode
import java.time.LocalDate
import java.time.ZoneId

/** The query tools count as the statistics page does, and check what the model asks for. Synthetic data only. */
class AiQueriesTest {
    private val zone = ZoneId.of("Asia/Shanghai")
    private val cny = Currency.of("CNY")
    private val usd = Currency.of("USD")
    private val jpy = Currency.of("JPY")
    private val rates = BillDayRates(
        FxRateResolver(AppSettings(cny, listOf(FxRate(usd, cny, BigDecimal("7.0")))), FxContext()),
        mapOf("USD" to mapOf(LocalDate.parse("2026-11-02") to BigDecimal("7.2"))))

    private fun category(id: Long, kind: BillCategoryKind, parent: Long?, name: String, hidden: Boolean = false) =
        BillCategory(id, kind, parent, null, name, "icon", "grey", id, hidden, null, 1)
    private val categories = listOf(
        category(1, BillCategoryKind.EXPENSE, null, "Food"), category(11, BillCategoryKind.EXPENSE, 1, "Lunch"),
        category(2, BillCategoryKind.EXPENSE, null, "Travel"), category(3, BillCategoryKind.INCOME, null, "Pay"))
    private val accounts = listOf(AiAccountChoice(7, "Synthetic card", "CNY", favorite = true))

    private var nextId = 1L
    private fun bill(type: BillType, amount: Long, on: String, category: Long, sub: Long? = null, currency: Currency = cny,
        account: Long? = 7, note: String = "", refunded: Long = 0, counted: Boolean = true) = Bill(
        id = nextId++, type = type, occurredAtMs = LocalDate.parse(on).atTime(12, 30).atZone(zone).toInstant().toEpochMilli(),
        amountMinor = amount, currency = currency, discountMinor = 0, cashAccountId = account, accountCurrency = currency,
        accountAmountMinor = amount, rate = BigDecimal.ONE, rateSource = BillRateSource.SAME, transferKind = null,
        toCashAccountId = null, toCurrency = null, toAmountMinor = null, feeMinor = 0, counterparty = "",
        categoryId = category, subCategoryId = sub, countInStats = counted, reimbursable = false,
        reimburseState = ReimburseState.NONE, parentId = null, note = note, revision = 1, createdAtMs = 0, updatedAtMs = 0,
        refundedMinor = refunded)

    /** A synthetic November: lunches, a refunded trip, a dollar bill, one without a rate, one not counted, pay. */
    private val november = listOf(
        bill(BillType.EXPENSE, 3_500, "2026-11-01", 1, 11, note = "Team lunch"),
        bill(BillType.EXPENSE, 4_200, "2026-11-02", 1, 11, note = "lunch"),
        bill(BillType.EXPENSE, 1_000, "2026-11-02", 1, currency = usd, note = "Coffee beans"),
        bill(BillType.EXPENSE, 50_000, "2026-11-08", 2, refunded = 20_000, note = "Train"),
        bill(BillType.EXPENSE, 9_999, "2026-11-08", 2, refunded = 9_999, note = "Cancelled hotel"),
        bill(BillType.EXPENSE, 800, "2026-11-09", 2, currency = jpy, account = 8),
        bill(BillType.EXPENSE, 7_000, "2026-11-10", 1, counted = false),
        bill(BillType.EXPENSE, 2_000, "2026-11-12", 1, account = null),
        bill(BillType.INCOME, 1_000_000, "2026-11-15", 3),
    )
    private val counting = BillCounting(november, rates, zone)
    private val runner = AiQueryRunner(categories, accounts, english = true)
    private val reader = AiQueryReader(categories, accounts, LocalDate.of(2026, 11, 20))
    private val from = LocalDate.parse("2026-11-01")
    private val to = LocalDate.parse("2026-11-30")

    private fun summary(group: AiQueryGroup, type: BillType = BillType.EXPENSE, category: Long? = null) =
        runner.run(AiQueryCall(true, type, from, to, group, categoryId = category), counting)

    private fun money(value: BigDecimal) = value.setScale(2, RoundingMode.HALF_UP).toPlainString()

    @Test fun totals_categories_and_days_match_the_statistics_page() {
        // What the statistics page shows for the month comes from these same calls.
        val total = counting.totals().expense
        assertTrue(summary(AiQueryGroup.NONE).text.contains("Total: ${money(total)} ("))
        val byCategory = summary(AiQueryGroup.CATEGORY).text
        counting.shares(BillType.EXPENSE) { it.categoryId }.forEach { share ->
            assertTrue(byCategory, byCategory.contains("${share.categoryId} ${categories.first { it.id == share.categoryId }.name(true)} | ${money(share.value)} | ${share.count}"))
        }
        val byDay = summary(AiQueryGroup.DAY).text
        counting.byDay(BillType.EXPENSE).forEach { (day, value) -> assertTrue(byDay, byDay.contains("$day | ${money(value)} |")) }
        // Days come in order; the refunded trip counts what is left of it, the fully refunded hotel not at all.
        assertTrue(byDay.indexOf("2026-11-01") < byDay.indexOf("2026-11-12"))
        assertTrue(byDay.contains("2026-11-08 | 300.00 | 1"))
        // The bill without a rate is left out and said so; the uncounted one is not there at all.
        assertTrue(byDay.contains("1 bill(s) left out: no exchange rate"))
        assertFalse(byDay.contains("2026-11-10"))
    }

    @Test fun groups_by_sub_category_account_and_month() {
        val sub = summary(AiQueryGroup.SUB_CATEGORY).text
        assertTrue(sub, sub.contains("11 Lunch | 77.00 | 2"))
        assertTrue(sub, sub.contains("1 Food (no sub-category) | 92.00 | 2"))
        val account = summary(AiQueryGroup.ACCOUNT).text
        assertTrue(account, account.contains("7 Synthetic card |"))
        assertTrue(account, account.contains("no account | 20.00 | 1"))
        // An account the request did not send is never named.
        val other = runner.run(AiQueryCall(true, BillType.EXPENSE, from, to, AiQueryGroup.ACCOUNT),
            BillCounting(listOf(bill(BillType.EXPENSE, 1_500, "2026-11-03", 2, account = 8)), rates, zone)).text
        assertTrue(other, other.contains("other accounts | 15.00 | 1"))
        val month = runner.run(AiQueryCall(true, BillType.INCOME, from, to, AiQueryGroup.MONTH), counting).text
        assertTrue(month, month.contains("2026-11 | 10000.00 | 1"))
        // A parent category filter takes its sub-categories along.
        assertTrue(summary(AiQueryGroup.NONE, category = 1).text.contains("Total: 169.00 (4 bills)"))
    }

    @Test fun bill_lists_sort_limit_and_show_both_amounts() {
        val newest = runner.run(AiQueryCall(false, null, from, to, limit = 3), counting)
        assertEquals(3, newest.rows)
        assertTrue(newest.text, newest.text.contains("8 match, showing 3 (newest first)"))
        assertTrue(newest.text.lineSequence().drop(2).first().startsWith("2026-11-15 12:30 | INCOME | 3 Pay"))
        val largest = runner.run(AiQueryCall(false, BillType.EXPENSE, from, to, sort = AiQuerySort.AMOUNT_DESC), counting).text
        assertTrue(largest, largest.lineSequence().drop(2).first().contains("| 2 Travel | 7 | 500.00 CNY | 300.00 | Train"))
        assertTrue(largest, largest.contains("| 1 Food | 7 | 10.00 USD | 72.00 | Coffee beans"))
        assertTrue(largest, largest.contains("| other | 800 JPY | no rate |"))
        assertTrue(largest, largest.contains("| 1 Food | none | 20.00 CNY | 20.00 |"))
        val keyword = runner.run(AiQueryCall(false, null, from, to, keyword = "LUNCH"), counting)
        assertEquals(2, keyword.rows)
        assertTrue(runner.run(AiQueryCall(false, null, from, from, keyword = "nothing like this"), counting).text.contains("No bills match."))
    }

    @Test fun the_reader_checks_ids_values_and_ranges() {
        val call = reader.read(AiQueryTools.SUMMARY, """{"bill_type":"expense","from":"2026-11-30","to":"2026-11-01","group_by":"day","category_id":11}""")
        assertEquals(AiQueryCall(true, BillType.EXPENSE, from, to, AiQueryGroup.DAY, categoryId = 11), call)
        // A month stands for its days; a range past 13 months keeps its last 13.
        val long = reader.read(AiQueryTools.BILLS, """{"from":"2024-01","to":"2026-11","limit":99,"sort":"AMOUNT_DESC"}""")
        assertEquals(LocalDate.parse("2025-11-01"), long.from)
        assertEquals(to, long.to)
        assertTrue(long.shortened)
        assertEquals(20, long.limit)
        assertTrue(runner.run(long, counting).text.contains("The range was cut to 13 months"))
        fun error(name: String, arguments: String) = try { reader.read(name, arguments); null } catch (e: AiQueryError) { e.message }
        assertEquals("bill_type is required: EXPENSE or INCOME.", error(AiQueryTools.SUMMARY, """{"from":"2026-11-01","to":"2026-11-30"}"""))
        assertEquals("category_id 99 is not a listed category.", error(AiQueryTools.BILLS, """{"from":"2026-11-01","to":"2026-11-30","category_id":99}"""))
        assertEquals("category_id 3 is not an expense category.", error(AiQueryTools.SUMMARY, """{"bill_type":"EXPENSE","from":"2026-11-01","to":"2026-11-30","category_id":3}"""))
        assertEquals("In account_ids, 8 is not a listed account.", error(AiQueryTools.BILLS, """{"from":"2026-11-01","to":"2026-11-30","account_id":8}"""))
        assertNotNull(error(AiQueryTools.SUMMARY, """{"bill_type":"EXPENSE","from":"last week","to":"2026-11-30"}"""))
        assertNotNull(error(AiQueryTools.SUMMARY, """{"bill_type":"EXPENSE","from":"2026-11-01","to":"2026-11-30","group_by":"YEAR"}"""))
        assertNotNull(error(AiQueryTools.SUMMARY, "not json"))
    }

    @Test fun account_ids_cover_a_whole_account_and_sums_group_by_main_account() {
        // A card with a sub-account per currency, and a bank with a card under it.
        val layout = listOf(
            AiAccountChoice(7, "Synthetic dual card · CNY", "CNY", true, mainId = 100, mainName = "Synthetic dual card"),
            AiAccountChoice(9, "Synthetic dual card · USD", "USD", false, credit = true, mainId = 100, mainName = "Synthetic dual card"),
            AiAccountChoice(12, "Synthetic bank · Card 1234", "CNY", false, mainId = 200, mainName = "Synthetic bank"))
        val read = AiQueryReader(categories, layout, LocalDate.of(2026, 11, 20))
        val range = """"bill_type":"EXPENSE","from":"2026-11-01","to":"2026-11-30""""
        assertEquals(AiQueryCall(true, BillType.EXPENSE, from, to, AiQueryGroup.MAIN_ACCOUNT, accountIds = listOf(7, 9)),
            read.read(AiQueryTools.SUMMARY, """{$range,"account_ids":[7,9],"group_by":"main_account"}"""))
        // An array written as a string, a single id, and the single account_id of earlier answers.
        fun ids(arguments: String) = read.read(AiQueryTools.BILLS, """{"from":"2026-11-01","to":"2026-11-30",$arguments}""").accountIds
        assertEquals(listOf(9L, 7L), ids(""""account_ids":"[9, 7]""""))
        assertEquals(listOf(12L), ids(""""account_ids":12"""))
        assertEquals(listOf(12L), ids(""""account_id":12"""))
        assertEquals(listOf(12L, 7L), ids(""""account_ids":[12],"account_id":7"""))
        assertEquals(emptyList<Long>(), ids(""""account_ids":[]"""))
        fun error(arguments: String) = try { ids(arguments); null } catch (e: AiQueryError) { e.message }
        assertEquals("In account_ids, 99 is not a listed account.", error(""""account_ids":[7,99]"""))
        assertEquals("In account_ids, 98, 99 are not listed accounts.", error(""""account_ids":[98,99]"""))
        assertEquals("account_ids takes at most 20 ids.", error(""""account_ids":${(1..21).toList()}"""))
        assertEquals("account_ids must be a list of account ids.", error(""""account_ids":["card"]"""))

        val bills = november + listOf(
            bill(BillType.EXPENSE, 2_000, "2026-11-02", 2, currency = usd, account = 9, note = "Synthetic taxi"),
            bill(BillType.EXPENSE, 6_600, "2026-11-06", 1, account = 12, note = "Synthetic dinner"),
            bill(BillType.EXPENSE, 1_500, "2026-11-03", 2, account = 8))
        val counted = BillCounting(bills, rates, zone)
        val run = AiQueryRunner(categories, layout, english = true)
        // Both sub-accounts of the card, in the base currency at each bill's own day's rate.
        val card = run.run(AiQueryCall(true, BillType.EXPENSE, from, to, accountIds = listOf(7, 9)), counted).text
        assertTrue(card, card.contains(", accounts 7 Synthetic dual card · CNY, 9 Synthetic dual card · USD, in CNY"))
        assertTrue(card, card.contains("Total: 593.00 (5 bills)"))
        val byMain = run.run(AiQueryCall(true, BillType.EXPENSE, from, to, AiQueryGroup.MAIN_ACCOUNT), counted).text
        assertTrue(byMain, byMain.contains("By main_account (group | amount | bills):\n" +
            "Synthetic dual card (accounts 7, 9) | 593.00 | 5\nSynthetic bank (accounts 12) | 66.00 | 1\n" +
            "no account | 20.00 | 1\nother accounts | 15.00 | 1"))
        // Grouping by account stays by sub-account.
        val bySub = run.run(AiQueryCall(true, BillType.EXPENSE, from, to, AiQueryGroup.ACCOUNT), counted).text
        assertTrue(bySub, bySub.contains("7 Synthetic dual card · CNY | 449.00 | 4\n9 Synthetic dual card · USD | 144.00 | 1"))
        // Each listed bill says its account by id.
        val listed = run.run(AiQueryCall(false, null, from, to, accountIds = listOf(9)), counted)
        assertEquals(1, listed.rows)
        assertTrue(listed.text, listed.text.contains("time | type | category | account id | amount paid |"))
        assertTrue(listed.text, listed.text.contains("2026-11-02 12:30 | EXPENSE | 2 Travel | 9 | 20.00 USD | 144.00 | Synthetic taxi"))
        assertEquals(AiQueryCall(false, null, from, to, accountIds = listOf(9)),
            AiConversations.decodeQuery(AiConversations.encodeQuery(AiQueryCall(false, null, from, to, accountIds = listOf(9)))))
    }

    @Test fun summary_rows_stop_at_the_limit() {
        val many = (1..70).map { bill(BillType.EXPENSE, 100L * it, "2026-01-01", 1, note = "n$it") }
        val counted = BillCounting(many.mapIndexed { i, b -> b.copy(occurredAtMs = LocalDate.parse("2026-01-01").plusDays(i.toLong())
            .atTime(9, 0).atZone(zone).toInstant().toEpochMilli()) }, rates, zone)
        val result = runner.run(AiQueryCall(true, BillType.EXPENSE, LocalDate.parse("2026-01-01"), LocalDate.parse("2026-12-31"),
            AiQueryGroup.DAY), counted)
        assertEquals(60, result.rows)
        assertTrue(result.text.contains("10 more rows not shown."))
        assertTrue(BillCounting(emptyList(), BillDayRates(FxRateResolver(AppSettings(), FxContext())), zone)
            .let { runner.run(AiQueryCall(true, BillType.EXPENSE, from, to), it) }.text.contains("No base currency"))
    }

    @Test fun distribution_gives_shares_and_never_amounts() {
        val today = LocalDate.parse("2026-11-20")
        val dated = AiQueryReader(categories, accounts, today)
        val byCurrency = dated.read(AiQueryTools.DISTRIBUTION, "{\"by\":\"currency\"}")
        assertEquals(AiDistributionBy.CURRENCY, byCurrency.distribution)
        assertEquals(today, byCurrency.from); assertEquals(today, byCurrency.to)
        assertEquals(AiDistributionBy.ALL, dated.read(AiQueryTools.DISTRIBUTION, "").distribution)
        assertThrows(AiQueryError::class.java) { dated.read(AiQueryTools.DISTRIBUTION, "{\"by\":\"SIDEWAYS\"}") }
        // Stored with the answer and read back as run.
        assertEquals(byCurrency, AiConversations.decodeQuery(AiConversations.encodeQuery(byCurrency)))

        fun part(label: String, value: String) = DistributionPart(label, BigDecimal(value))
        val distribution = AssetDistribution(cny,
            listOf(part("Synthetic bank", "1234.56"), part("Synthetic broker", "411.52"), part("Synthetic card", "-88.00")),
            listOf(part(AssetTypeRules.DEFAULT_NAME, "300"), part("Synthetic funds", "100")),
            listOf(part("CNY", "1600"), part("USD", "0.01")))
        val all = AiDistributionText.format(distribution, AiDistributionBy.ALL, english = true)
        assertTrue(all.text, all.text.contains("Synthetic bank: 75.0%\nSynthetic broker: 25.0%"))
        assertTrue(all.text.contains("Uncategorized: 75.0%"))
        assertTrue(all.text.contains("USD: <0.1%"))
        assertFalse("below zero is left out", all.text.contains("Synthetic card"))
        listOf("1234", "411", "1600", "300").forEach { assertFalse("no amount $it", all.text.contains(it)) }
        assertEquals(6, all.rows)
        val accountsOnly = AiDistributionText.format(distribution, AiDistributionBy.ACCOUNT, english = false)
        assertFalse(accountsOnly.text.contains("By currency"))
        assertEquals(2, accountsOnly.rows)
        assertTrue(AiDistributionText.format(distribution, AiDistributionBy.ASSET_TYPE, english = false).text.contains("未分类: 75.0%"))
    }

    @Test fun distribution_leaves_out_subaccounts_hidden_from_the_accounts_page() {
        val snapshot = AssetSnapshot(
            listOf(SavingsAccount(1, "Synthetic bank", ""), SavingsAccount(2, "Synthetic vault", ""),
                SavingsAccount(3, "Synthetic broker", "")),
            listOf(CashAccount(1, cny, 100_000, 1, id = 11), CashAccount(1, cny, 300_000, 1, id = 12, showOnAccountsPage = false),
                CashAccount(2, cny, 500_000, 1, id = 21, showOnAccountsPage = false), CashAccount(3, usd, 10_000, 1, id = 31)),
            emptyList(), emptyList(), emptyList(), AppSettings(cny, listOf(FxRate(usd, cny, BigDecimal("7.0")))))
        // The statistics page still counts every subaccount.
        assertEquals(listOf("Synthetic bank", "Synthetic vault", "Synthetic broker"),
            AssetDistribution.calculate(snapshot).accounts.filter { it.value.signum() > 0 }.map { it.label })

        val all = AiDistributionText.format(snapshot, AiDistributionBy.ALL, english = true)
        // CNY 1,000 shown in the bank and USD 100 (CNY 700) in the broker; the vault has nothing shown, so no name.
        assertTrue(all.text, all.text.contains("Synthetic bank: 58.8%\nSynthetic broker: 41.2%"))
        assertTrue(all.text.contains("CNY: 58.8%\nUSD: 41.2%"))
        assertFalse(all.text.contains("Synthetic vault"))
        assertTrue(all.text.contains("Subaccounts not shown on the Accounts page are left out"))
        assertEquals(4, all.rows)
        // Asset types come from investments only, so nothing there is left out; nor when nothing is hidden.
        assertFalse(AiDistributionText.format(snapshot, AiDistributionBy.ASSET_TYPE, english = true).text.contains("Accounts page"))
        val shownOnly = snapshot.copy(cash = snapshot.cash.filter { it.showOnAccountsPage })
        assertFalse(AiDistributionText.format(shownOnly, AiDistributionBy.ALL, english = true).text.contains("Accounts page"))
    }

    @Test fun cycle_queries_take_a_listed_card_and_a_month_and_give_no_balances() {
        val today = LocalDate.parse("2026-11-20")
        val withCard = accounts + AiAccountChoice(9, "Synthetic credit", "USD", favorite = false, credit = true)
        val dated = AiQueryReader(categories, withCard, today)
        val all = dated.read(AiQueryTools.CYCLES, "")
        assertTrue(all.cycles); assertTrue(all.accountIds.isEmpty()); assertNull(all.cycleMonth)
        assertEquals(today, all.from); assertEquals(today, all.to)
        val october = dated.read(AiQueryTools.CYCLES, "{\"account_id\":9,\"statement_month\":\"2026-10\"}")
        assertEquals(listOf(9L), october.accountIds)
        assertEquals(java.time.YearMonth.of(2026, 10), october.cycleMonth)
        // A savings account or one never sent is not a card to look up; a month must be a month.
        listOf("{\"account_id\":7}", "{\"account_id\":99}", "{\"statement_month\":\"soon\"}").forEach { arguments ->
            assertThrows(arguments, AiQueryError::class.java) { dated.read(AiQueryTools.CYCLES, arguments) }
        }
        // Stored with the answer and read back as run.
        assertEquals(october, AiConversations.decodeQuery(AiConversations.encodeQuery(october)))

        val profile = CreditAccountProfile(5_000_000, 25, CreditDueRule.FixedDayOfMonth(15), null)
        val card = CashAccount(3, usd, -987_654, 1, id = 9, name = "Synthetic credit", creditProfile = profile)
        val hiddenCard = card.copy(id = 10, name = "Not sent")
        val current = dev.valnook.domain.calculation.CreditBillingCalendar.currentCycle(today, profile)
        val previous = dev.valnook.domain.calculation.CreditBillingCalendar.cycle(current.month.minusMonths(1), profile)
        val result = AiQueryRunner(categories, withCard, english = true).cycles(all, listOf(
            card to listOf(current to CreditCycleTotals(12_345, 1_000, 0), previous to CreditCycleTotals(500, 0, 20_000)),
            hiddenCard to listOf(current to CreditCycleTotals(1, 0, 0))))
        assertTrue(result.text, result.text.contains("9 Synthetic credit USD, statement day 25:\n" +
            "- current 2026-10-26 to 2026-11-25, statement 2026-11-25, due 2026-12-15: spent 123.45, refunded 10.00, " +
            "repaid 0.00, net spent 113.45\n" +
            "- previous 2026-09-26 to 2026-10-25, statement 2026-10-25, due 2026-11-15: spent 5.00, refunded 0.00, " +
            "repaid 200.00, net spent 5.00"))
        assertFalse("only cards that were sent", result.text.contains("Not sent"))
        listOf("9876", "50000").forEach { assertFalse("no balance or limit $it", result.text.contains(it)) }
        assertEquals(2, result.rows)
        val none = AiQueryRunner(categories, accounts, english = true).cycles(all, emptyList())
        assertTrue(none.text.endsWith("No credit cards with a statement day match."))
        assertEquals(0, none.rows)
    }

    @Test fun tags_filter_and_group_by_name_and_a_bill_counts_in_each_of_its_tags() {
        val tags = listOf(BillTag(5, "Trip", "blue", 5, false, 1), BillTag(3, "Client", "green", 3, false, 1),
            BillTag(7, "Old", "grey", 7, true, 1))
        val tagged = BillCounting(listOf(
            bill(BillType.EXPENSE, 10_000, "2026-11-03", 2, note = "Synthetic flight").copy(tagIds = listOf(5, 3)),
            bill(BillType.EXPENSE, 5_000, "2026-11-04", 2, refunded = 2_000, note = "Synthetic hotel").copy(tagIds = listOf(5)),
            bill(BillType.EXPENSE, 2_000, "2026-11-05", 1, note = "Synthetic bread"),
            bill(BillType.INCOME, 50_000, "2026-11-06", 3).copy(tagIds = listOf(5)),
        ), rates, zone)
        val withTags = AiQueryRunner(categories, accounts, english = true, tags = tags)
        val byTag = withTags.run(AiQueryCall(true, BillType.EXPENSE, from, to, AiQueryGroup.TAG), tagged).text
        // The total counts each bill once; the groups say they may add up to more, and bills without tags come last.
        assertTrue(byTag, byTag.contains("Total: 150.00 (3 bills)\nA bill can have several tags, so the groups may add up to more than the total."))
        assertTrue(byTag, byTag.contains("\"Trip\" | 130.00 | 2\n\"Client\" | 100.00 | 1\nno tag | 20.00 | 1"))
        val trip = AiQueryTag(5, "Trip")
        assertTrue(withTags.run(AiQueryCall(true, BillType.EXPENSE, from, to, tags = listOf(trip)), tagged).text
            .contains(", tag \"Trip\", in CNY at each bill's own day's rate, net of refunds.\nTotal: 130.00 (2 bills)"))
        val list = withTags.run(AiQueryCall(false, BillType.EXPENSE, from, to), tagged).text
        assertTrue(list, list.contains("| in CNY, net of refunds | tags | note"))
        assertTrue(list, list.contains("| 100.00 | Client, Trip | Synthetic flight"))
        assertTrue(list, list.contains("| 20.00 | none | Synthetic bread"))

        val names = AiQueryReader(categories, accounts, LocalDate.of(2026, 11, 20), tags = tags)
        fun read(arguments: String) = names.read(AiQueryTools.SUMMARY, """{"bill_type":"EXPENSE","from":"2026-11-01","to":"2026-11-30",$arguments}""")
        // Case, full width and a leading "#" aside; a hidden tag can still be asked about.
        assertEquals(listOf(trip), read(""""tags":["#trip","ＴＲＩＰ"]""").tags)
        assertEquals(listOf(AiQueryTag(7, "Old")), read(""""tags":"old"""").tags)
        assertEquals(AiQueryGroup.TAG, read(""""group_by":"tag"""").group)
        fun error(reader: AiQueryReader, arguments: String) = try {
            reader.read(AiQueryTools.SUMMARY, """{"bill_type":"EXPENSE","from":"2026-11-01","to":"2026-11-30",$arguments}"""); null
        } catch (e: AiQueryError) { e.message }
        assertEquals("No tag is named \"Holiday\". The user's tags: Client, Trip. Use one of them, or ask the user which they mean.",
            error(names, """"tags":["Trip","Holiday"]"""))
        assertEquals("The user has no tags; leave tags out.", error(reader, """"tags":["Trip"]"""))
        assertEquals("group_by TAG: the user has no tags.", error(reader, """"group_by":"TAG""""))
    }

    @Test fun recurring_queries_separate_card_spending_and_bills_show_source_column() {
        val today = LocalDate.of(2026, 11, 1)
        val snapshot = AssetSnapshot(
            settings = AppSettings(cny, listOf(FxRate(usd, cny, BigDecimal("7.0")))),
            fx = FxContext(),
            accounts = emptyList(),
            cash = emptyList(),
            deposits = emptyList(),
            positions = emptyList(),
            instruments = emptyList(),
        )
        val items = listOf(
            RecurringBill(
                id = 1, uid = "u1", name = "Streaming", type = BillType.EXPENSE, amountMinor = 2500, currency = cny,
                cashAccountId = 8, toCashAccountId = null, transferKind = null, counterparty = "",
                categoryId = 1, subCategoryId = null, note = "Private note", countInStats = true, reimbursable = false,
                rule = RepeatRule(RepeatUnit.MONTH, 1, today.plusDays(2).toEpochDay()),
                nextIndex = 0, nextDueEpochDay = today.plusDays(2).toEpochDay(), state = RecurringState.ACTIVE,
                pauseReason = null, lastError = null, revision = 1, createdAtMs = 0, updatedAtMs = 0,
            ),
            RecurringBill(
                id = 2, uid = "u2", name = "Rent", type = BillType.EXPENSE, amountMinor = 300_000, currency = cny,
                cashAccountId = 7, toCashAccountId = null, transferKind = null, counterparty = "",
                categoryId = 2, subCategoryId = null, note = "Landlord", countInStats = true, reimbursable = false,
                rule = RepeatRule(RepeatUnit.MONTH, 1, today.plusDays(5).toEpochDay()),
                nextIndex = 0, nextDueEpochDay = today.plusDays(5).toEpochDay(), state = RecurringState.ACTIVE,
                pauseReason = null, lastError = null, revision = 1, createdAtMs = 0, updatedAtMs = 0,
            ),
            RecurringBill(
                id = 3, uid = "u3", name = "Old Gym", type = BillType.EXPENSE, amountMinor = 10_000, currency = cny,
                cashAccountId = 7, toCashAccountId = null, transferKind = null, counterparty = "",
                categoryId = 2, subCategoryId = null, note = "", countInStats = true, reimbursable = false,
                rule = RepeatRule(RepeatUnit.MONTH, 1, today.toEpochDay()),
                nextIndex = 0, nextDueEpochDay = today.toEpochDay(), state = RecurringState.PAUSED,
                pauseReason = RecurringPauseReason.USER, lastError = null, revision = 1, createdAtMs = 0, updatedAtMs = 0,
            ),
        )
        val sentPool = listOf(
            AiAccountChoice(7, "Bank", "CNY", true, credit = false),
            AiAccountChoice(8, "Card", "CNY", false, credit = true),
        )
        val r = AiQueryReader(categories, sentPool, today)
        val tplCall = r.read(AiRecurringTools.RECURRING, "{}")
        val tplResult = AiRecurringText.format(tplCall, items, snapshot, sentPool, today)
        assertTrue(tplResult.text, tplResult.text.contains("Streaming"))
        assertTrue(tplResult.text, tplResult.text.contains("expenses 3025.00"))
        assertFalse(tplResult.text.contains("Old Gym"))
        assertFalse(tplResult.text.contains("Private note"))

        val upcomingCall = r.read(AiRecurringTools.RECURRING, """{"days":10}""")
        val upcoming = AiRecurringText.format(upcomingCall, items, snapshot, sentPool, today)
        assertTrue(upcoming.text, upcoming.text.contains("non-card expenses 3000.00, credit card expenses 25.00"))
        assertTrue(upcoming.text, upcoming.text.contains("(credit card)"))

        val cashSection = AiRecurringText.cashPlanSection(items, 10, cny, { BigDecimal.ONE }, setOf(8L), today)
        assertNotNull(cashSection)
        assertTrue(cashSection!!, cashSection.contains("non-card expenses 3000.00, credit card expenses 25.00"))

        val withSource = BillCounting(listOf(
            bill(BillType.EXPENSE, 2500, "2026-11-03", 1, note = "Auto").copy(recurringId = 1, recurringIndex = 0, recurringName = "Streaming"),
        ), rates, zone)
        val list = runner.run(AiQueryCall(false, BillType.EXPENSE, from, to), withSource).text
        assertTrue(list, list.contains("| source | note"))
        assertTrue(list, list.contains("| Streaming | Auto"))
    }
}
