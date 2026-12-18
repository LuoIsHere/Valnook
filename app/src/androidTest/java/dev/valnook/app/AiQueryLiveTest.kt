package dev.valnook.app

import android.os.Bundle
import androidx.test.platform.app.InstrumentationRegistry
import dev.valnook.data.ai.*
import dev.valnook.data.database.ValnookDatabase
import dev.valnook.data.repository.RoomBills
import dev.valnook.data.repository.RoomCash
import dev.valnook.data.repository.RoomOverview
import dev.valnook.data.repository.RoomSettings
import dev.valnook.data.transaction.RoomFinancialCommands
import dev.valnook.domain.ai.*
import dev.valnook.domain.calculation.CreditBillingCalendar
import dev.valnook.domain.model.*
import dev.valnook.domain.repository.*
import dev.valnook.feature.bills.ReimbursementsViewModel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.math.BigDecimal
import java.time.Clock
import java.time.LocalDate
import java.time.YearMonth
import java.util.UUID

/**
 * Real questions about bills, only with `-e liveAiQueries true`, against three months of synthetic bills in a database
 * in memory. Read from the app's cache and deleted once read: `ai_test_key`, `ai_live_connection` (base URL, model and
 * thinking-off parameters, one per line) and `ai_live_prompts.txt` (one question per line; "> " continues the previous
 * conversation, "[off] " asks with questions switched off). Without prompts, it asks [ACCOUNT_PROMPTS], about two ways
 * of setting up accounts: a card with a sub-account per currency, and a bank with a sub-account per card. Reports each
 * answer, its lookups (with the accounts by name) and usage, and what the app itself counts, never the key.
 *
 * With `-e liveAiBalances true` balances are sent too, over records from three months back (an account added last
 * month, a card statement and its repayment); "[nobal] " asks with balances off, and "[spend] " records a bill on the
 * debit card before asking.
 *
 * With `-e liveAiTags true` some bills carry synthetic tags, one of them two, and without prompts it asks [TAG_PROMPTS].
 */
@OptInTest
class AiQueryLiveTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext

    private fun take(name: String): String {
        val file = File(context.cacheDir, name)
        return try { file.takeIf { it.isFile }?.readText().orEmpty() } finally { file.delete() }
    }

    private fun report(key: String, text: String) = instrumentation.sendStatus(0, Bundle().apply { putString(key, text) })

    @Test fun questions_are_answered_from_the_bills() = runBlocking {
        assumeTrue(InstrumentationRegistry.getArguments().getString("liveAiQueries") == "true")
        val key = take("ai_test_key").trim()
        val (baseUrl, model, thinkingOff) = take("ai_live_connection").lines().map { it.trim() }.let { Triple(it[0], it[1], it.getOrElse(2) { "" }) }
        val tagged = InstrumentationRegistry.getArguments().getString("liveAiTags") == "true"
        val prompts = take("ai_live_prompts.txt").lines().map { it.trim() }.filter { it.isNotEmpty() && !it.startsWith("#") }
            .ifEmpty { if (tagged) TAG_PROMPTS else ACCOUNT_PROMPTS }
        if (key.isEmpty()) throw AssertionError("NO_KEY")
        val withBalances = InstrumentationRegistry.getArguments().getString("liveAiBalances") == "true"

        val clock = Clock.systemDefaultZone()
        val zone = clock.zone
        val db = ValnookDatabase.inMemory(context)
        val chat = AiChatDatabase.inMemory(context)
        try {
            val commands = RoomFinancialCommands(db, clock)
            val settings = RoomSettings(db, clock)
            settings.applyChange(SaveFinancialSettings(0, Currency.of("CNY"), listOf(FxRate(Currency.of("USD"), Currency.of("CNY"), BigDecimal("7.2")))))
            suspend fun account(name: String, sub: String, currency: String) = commands.execute(SaveAccount(UUID.randomUUID().toString(),
                null, null, name, "", listOf(CashBalanceChange(currency, 10_000_000, null, name = sub)))).id
            val due = CreditDueRule.AfterStatementDays(20)
            fun credit(sub: String, currency: String) = CashBalanceChange(currency, 0, null, name = sub,
                type = BalanceAccountType.CREDIT, credit = CreditAccountInput(5_000_000, 5, due, null))
            // A bank with its cards as sub-accounts, and a card with a sub-account per currency, named by its code.
            commands.execute(SaveAccount(UUID.randomUUID().toString(), null, null, "合成银行", "", listOf(
                CashBalanceChange("CNY", 10_000_000, null, name = "储蓄卡"), credit("信用卡 1234", "CNY"), credit("信用卡 5678", "CNY"))))
            account("合成美元户", "美元", "USD")
            commands.execute(SaveAccount(UUID.randomUUID().toString(), null, null, "合成双币卡", "",
                listOf(credit("CNY", "CNY"), credit("USD", "USD"))))
            val today = LocalDate.now(clock)
            // Past balances count from when an account was added and the statistics start: three months back here.
            val opened = YearMonth.from(today).minusMonths(3).atDay(1).atStartOfDay(zone).toInstant().toEpochMilli()
            db.openHelper.writableDatabase.execSQL("UPDATE cash_accounts SET created_at_ms=?", arrayOf<Any>(opened))
            db.openHelper.writableDatabase.execSQL("UPDATE cash_entries SET occurred_at_ms=?", arrayOf<Any>(opened))
            db.openHelper.writableDatabase.execSQL("UPDATE statistics_state SET baseline_at_ms=? WHERE id=1", arrayOf<Any>(opened))
            val cash = RoomOverview(db).snapshot().cash
            val card = cash.single { it.name == "储蓄卡" }.id
            val dollars = cash.single { it.name == "美元" }.id
            val card1234 = cash.single { it.name == "信用卡 1234" }.id
            val card5678 = cash.single { it.name == "信用卡 5678" }.id
            val dualMain = cash.single { it.name == "USD" && it.creditProfile != null }.account_id
            val dualCny = cash.single { it.account_id == dualMain && it.name == "CNY" }.id
            val dualUsd = cash.single { it.account_id == dualMain && it.name == "USD" }.id
            fun category(key: String) = db.openHelper.readableDatabase.query("SELECT id FROM bill_categories WHERE builtin_key=?",
                arrayOf(key)).use { it.moveToFirst(); it.getLong(0) }
            val months = (0L..2L).map { YearMonth.from(today).minusMonths(it) }
            suspend fun bill(type: BillType, month: YearMonth, day: Int, amount: Long, sub: String, note: String,
                currency: String = "CNY", account: Long = card, tags: List<Long?> = emptyList()): Long {
                val at = month.atDay(day).atTime(12, 30).atZone(zone).toInstant().toEpochMilli()
                return commands.execute(SaveBill(UUID.randomUUID().toString(), null, null, BillDraft(type, at, amount, currency, 0,
                    account, amount, categoryId = category(sub.substringBeforeLast('.')), subCategoryId = category(sub), note = note,
                    tagIds = tags.filterNotNull()))).id
            }
            suspend fun tag(name: String, color: String) =
                commands.execute(SaveBillTag(UUID.randomUUID().toString(), null, null, name, color)).id
            val trip = if (tagged) tag("出差", "blue") else null
            val customer = if (tagged) tag("客户A", "green") else null
            // This month (days 1 to 10, all before the 20th).
            val now = months[0]
            bill(BillType.EXPENSE, now, 1, 3_500, "food.lunch", "合成午饭")
            bill(BillType.EXPENSE, now, 3, 4_200, "food.lunch", "合成午饭")
            bill(BillType.EXPENSE, now, 5, 12_800, "food.dinner", "合成聚餐", tags = listOf(customer))
            bill(BillType.EXPENSE, now, 5, 3_200, "transport.taxi", "合成打车", tags = listOf(trip))
            bill(BillType.EXPENSE, now, 8, 89_900, "shopping.electronics", "合成耳机")
            bill(BillType.EXPENSE, now, 9, 500, "food.drinks", "合成咖啡", "USD", dollars)
            bill(BillType.INCOME, now, 10, 1_500_000, "income.pay.salary", "合成工资")
            bill(BillType.EXPENSE, now, 2, 9_900, "education.books", "合成书店", account = card1234)
            bill(BillType.EXPENSE, now, 4, 4_500, "shopping.daily", "合成超市", account = card5678)
            bill(BillType.EXPENSE, now, 6, 6_800, "food.dinner", "合成烤肉", account = dualCny)
            bill(BillType.EXPENSE, now, 7, 2_000, "transport.taxi", "合成出租车", "USD", dualUsd)
            // Last month: a train ticket, a jacket partly refunded, meals.
            val last = months[1]
            bill(BillType.EXPENSE, last, 2, 6_000, "food.lunch", "合成午饭")
            bill(BillType.EXPENSE, last, 12, 55_300, "transport.rail", "合成高铁", tags = listOf(trip, customer))
            val jacket = bill(BillType.EXPENSE, last, 12, 45_900, "shopping.clothing", "合成外套")
            bill(BillType.EXPENSE, last, 20, 30_000, "food.dinner", "合成生日宴")
            bill(BillType.INCOME, last, 10, 1_500_000, "income.pay.salary", "合成工资")
            val parent = RoomBills(db).observeBill(jacket).first()!!
            commands.execute(SettleBill(UUID.randomUUID().toString(), jacket, parent.revision, BillType.REFUND,
                SettlementDraft(last.atDay(15).atTime(10, 0).atZone(zone).toInstant().toEpochMilli(), 15_900, card, 15_900)))
            // Two months ago: rent and meals.
            val earlier = months[2]
            bill(BillType.EXPENSE, earlier, 1, 300_000, "housing.rent", "合成房租")
            bill(BillType.EXPENSE, earlier, 15, 8_800, "food.dinner", "合成晚饭")
            bill(BillType.INCOME, earlier, 10, 1_500_000, "income.pay.salary", "合成工资")
            // A flight on the card ending 1234 for its last statement, part of an earlier one repaid from the debit card,
            // and a savings account added on the 12th of last month.
            bill(BillType.EXPENSE, last, 20, 318_000, "transport.flights", "合成机票", account = card1234, tags = listOf(trip))
            bill(BillType.EXPENSE, earlier, 20, 120_000, "shopping.electronics", "合成显示器", account = card1234)
            commands.execute(SaveBill(UUID.randomUUID().toString(), null, null, BillDraft(BillType.TRANSFER,
                last.atDay(8).atTime(9, 0).atZone(zone).toInstant().toEpochMilli(), 120_000, "CNY", 0, card, 120_000,
                transferKind = TransferKind.INTERNAL, toCashAccountId = card1234, toAmountMinor = 120_000)))
            val added = commands.execute(SaveAccount(UUID.randomUUID().toString(), null, null, "合成新银行", "",
                listOf(CashBalanceChange("CNY", 500_000, null, name = "活期")))).id
            val addedAt = last.atDay(12).atTime(10, 0).atZone(zone).toInstant().toEpochMilli()
            db.openHelper.writableDatabase.execSQL("UPDATE cash_accounts SET created_at_ms=? WHERE savings_account_id=?", arrayOf<Any>(addedAt, added))
            db.openHelper.writableDatabase.execSQL("UPDATE cash_entries SET occurred_at_ms=? WHERE savings_account_id=?",
                arrayOf<Any>(addedAt, added))
            // A credit card whose current cycle has a partly refunded expense: the cycle's amounts (spent, refunded)
            // and the bills listed for it (net of the refund) do not add up the same way.
            commands.execute(SaveAccount(UUID.randomUUID().toString(), null, null, "合成信用银行", "",
                listOf(CashBalanceChange("CNY", 0, null, name = "合成信用卡", type = BalanceAccountType.CREDIT,
                    credit = CreditAccountInput(5_000_000, 5, due, null)))))
            val credit = RoomOverview(db).snapshot().cash.single { it.name == "合成信用卡" }.id
            val cycle = CreditBillingCalendar.currentCycle(today, CreditAccountProfile(5_000_000, 5, due, null))
            val cycleMonth = YearMonth.from(cycle.start)
            bill(BillType.EXPENSE, cycleMonth, cycle.start.dayOfMonth, 26_800, "food.dinner", "合成火锅", account = credit)
            val shoes = bill(BillType.EXPENSE, cycleMonth, cycle.start.dayOfMonth, 59_900, "shopping.clothing", "合成跑鞋",
                account = credit)
            commands.execute(SettleBill(UUID.randomUUID().toString(), shoes, RoomBills(db).observeBill(shoes).first()!!.revision,
                BillType.REFUND, SettlementDraft(cycle.start.atTime(18, 0).atZone(zone).toInstant().toEpochMilli(), 20_000,
                credit, 20_000)))

            val checks = MemoryAiCheckStore()
            val keys = MemoryAiKeyStore(key)
            val client = AiClient()
            val service = RoomAiService(db, keys, checks, clock, { false }, client, consents = MemoryAiBalanceConsentStore())
            service.saveConnection(AiConnection(null, baseUrl, model, "", thinkingOff, ""), null)
            val connection = service.observeSettings().first().connection
            checks.save(AiCheckReport(connection.fingerprint, clock.millis(), mapOf(
                AiCheckItem.CONNECT to AiCheck(AiCheckState.PASSED), AiCheckItem.TOOLS to AiCheck(AiCheckState.PASSED))))
            service.setEnabled(true)
            val pictures = object : AiPictureSource, AiPicturePins {
                override suspend fun forModel(key: String) = ByteArray(0)
                override suspend fun thumbnail(key: String) = ByteArray(0)
                override fun pin(keys: Collection<String>) = Unit
                override suspend fun release(keys: Collection<String>) = Unit
            }
            val bills = RoomBills(db)
            val counter = BillCounter(bills, settings.observeSettings(), RoomOverview(db).observeFxContext(), zone)
            val assets = suspend { RoomOverview(db).snapshot() }
            // Wired as the app wires them, the Reimbursements page's sum included.
            val queries = AiBillQueries(bills, counter, zone, assets, AiCycleSource({ RoomOverview(db).snapshot().cash }, RoomCash(db.cash())),
                clock = clock, reimbursements = {
                    val summary = ReimbursementsViewModel.summary(bills.observeReimbursable().first(), settings.observeSettings().first(),
                        RoomOverview(db).observeFxContext().first())
                    AiReimbursements(summary.count, summary.pending.takeIf { !summary.partial }, summary.byCurrency)
                }, history = RoomAiHistory(db, clock))
            val assistant = RoomAiAssistant(db, chat, service, keys, clock, { false }, pictures, pictures, client, queries)

            // What the app itself counts, to hold the answers against.
            val choices = service.observeChoices().first()
            val runner = AiQueryRunner(choices.categories, AiPrompt.sentAccounts(choices.accounts), english = false,
                tags = choices.tags)
            if (tagged) report("truth_tags", queries.run(AiQueryCall(true, BillType.EXPENSE, months[2].atDay(1), today,
                AiQueryGroup.TAG), runner).text)
            months.forEach { month ->
                listOf(BillType.EXPENSE, BillType.INCOME).forEach { type ->
                    val call = AiQueryCall(true, type, month.atDay(1), month.atEndOfMonth(), AiQueryGroup.CATEGORY)
                    report("truth_${month}_$type", queries.run(call, runner).text)
                }
            }
            val thisMonth = months[0]
            report("truth_accounts", queries.run(AiQueryCall(true, BillType.EXPENSE, thisMonth.atDay(1), thisMonth.atEndOfMonth(),
                AiQueryGroup.MAIN_ACCOUNT), runner).text + "\n" + queries.run(AiQueryCall(true, BillType.EXPENSE,
                thisMonth.atDay(1), thisMonth.atEndOfMonth(), AiQueryGroup.ACCOUNT), runner).text)
            report("truth_cycles", queries.run(AiQueryCall(true, null, today, today, accountIds = listOf(credit), cycles = true), runner).text)
            val names = choices.accounts.associate { it.id to it.name }
            report("truth_distribution", AiDistributionText.format(assets(), AiDistributionBy.ALL, english = false).text)
            if (withBalances) {
                val withRunner = AiQueryRunner(choices.categories, AiPrompt.sentAccounts(choices.accounts), english = false, balances = true)
                val start = months[2].atDay(1)
                listOf("truth_balances" to AiQueryCall(true, null, today, today, balances = true),
                    "truth_cash_plan" to AiQueryCall(true, null, today, today, cashPlanDays = 30, plannedMinor = 600_000, plannedCurrency = "CNY"),
                    "truth_changes" to AiQueryCall(true, null, start, today, balanceChanges = true),
                    "truth_changes_by_month" to AiQueryCall(true, null, start, today, AiQueryGroup.MONTH, balanceChanges = true),
                    "truth_card_statements" to AiQueryCall(true, null, today, today, accountIds = listOf(card1234), cycles = true, cycleLast = 3),
                    "truth_card_cycles" to AiQueryCall(true, null, today, today, cycles = true)).forEach { (name, call) ->
                    report(name, queries.run(call, withRunner).text)
                }
            }

            var conversation: Long? = null
            prompts.forEachIndexed { index, line ->
                val follow = line.startsWith("> ")
                var text = line.removePrefix("> ")
                fun flag(tag: String) = text.startsWith(tag).also { if (it) text = text.removePrefix(tag) }
                val off = flag("[off] ")
                val noBalances = flag("[nobal] ")
                val spend = flag("[spend] ")
                service.saveQuery(!off)
                service.saveBalances(withBalances && !off && !noBalances)
                if (spend) bill(BillType.EXPENSE, months[0], today.dayOfMonth, 100_000, "shopping.electronics", "合成家电")
                val started = System.currentTimeMillis()
                val id = assistant.send(if (follow) conversation else null, text, emptyList())
                conversation = id
                val reply = assistant.observeMessages(id).first().last()
                val lookups = reply.queries.joinToString("\n") { record ->
                    "  [${record.step}] " + (record.call?.let { c ->
                        if (c.distribution != null) "distribution ${c.distribution}" else
                        if (c.balances) "balances" + (if (c.pastBalances) " on=${c.from}" else "") +
                            c.accountIds.joinToString(",", " acct=") { names[it] ?: "#$it" }.takeIf { c.accountIds.isNotEmpty() }.orEmpty() +
                            (c.actualBalanceMinor?.let { " actual=$it" } ?: "") else
                        if (c.balanceChanges) "changes ${c.from}..${c.to} ${c.group}" +
                            c.accountIds.joinToString(",", " acct=") { names[it] ?: "#$it" }.takeIf { c.accountIds.isNotEmpty() }.orEmpty() else
                        if (c.cashPlanDays != null) "cash plan ${c.cashPlanDays} days" + (c.plannedMinor?.let { " planned=$it ${c.plannedCurrency}" } ?: "") else
                        if (c.cycles) "cycles" + (c.cycleMonth?.let { " month=$it" } ?: "") + (c.cycleLast?.let { " last=$it" } ?: "") +
                            c.accountIds.joinToString(",", " acct=") { names[it] ?: "#$it" }.takeIf { c.accountIds.isNotEmpty() }.orEmpty() else
                        listOfNotNull(if (c.summary) "summary" else "bills", c.type?.name, "${c.from}..${c.to}",
                            c.group.takeIf { c.summary }?.name, c.categoryId?.let { "cat=$it" },
                            c.accountIds.takeIf { it.isNotEmpty() }?.joinToString(",", "acct=") { names[it] ?: "#$it" },
                            c.keyword.takeIf { it.isNotEmpty() }?.let { "kw=$it" },
                            c.tags.takeIf { it.isNotEmpty() }?.joinToString(",", "tags=") { it.name }, c.sort.takeIf { !c.summary }?.name,
                            "limit=${c.limit}".takeIf { !c.summary }).joinToString(" ")
                    } ?: "unreadable") + " -> " + (if (record.error) "ERROR" else "${record.rows} rows")
                }
                val drafts = reply.drafts.joinToString(" ") { "[${it.label}] ${it.draft.type} ${it.draft.amountMinor} ${it.draft.note}" }
                report("case_${index + 1}", "${if (off) "[关] " else ""}${if (noBalances) "[余额关] " else ""}${if (spend) "[先记一笔] " else ""}" +
                    "${if (follow) "（续）" else ""}$text\n→ ${reply.kind} " +
                    "${reply.problem ?: ""} ${(System.currentTimeMillis() - started) / 100 / 10.0}s 调用=${reply.usage?.calls} " +
                    "用量=${reply.usage?.total} 输入=${reply.usage?.input} 缓存=${reply.usage?.cached}\n  说：${reply.text}\n$lookups" +
                    (if (drafts.isNotEmpty()) "\n  草稿：$drafts" else ""))
            }
        } finally {
            db.close()
            chat.close()
        }
    }

    private companion object {
        /** Questions that name an account by its main name, by a card's last digits, or as a whole. */
        /** One tag's total, and which tag cost most, where a bill with two tags must not be counted twice. */
        val TAG_PROMPTS = listOf("最近三个月出差一共花了多少", "最近三个月哪个标签花得最多")

        val ACCOUNT_PROMPTS = listOf("双币卡这个月一共花了多少", "合成银行尾号 1234 的卡这个月花了多少", "这个月每个账户各花了多少")
    }
}
