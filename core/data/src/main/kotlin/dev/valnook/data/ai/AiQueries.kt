package dev.valnook.data.ai

import dev.valnook.domain.ai.AiAccountChoice
import dev.valnook.domain.ai.AiDistributionBy
import dev.valnook.domain.ai.AiQueryCall
import dev.valnook.domain.ai.AiQueryGroup
import dev.valnook.domain.ai.AiQuerySort
import dev.valnook.domain.ai.AiQueryTag
import dev.valnook.domain.ai.AiRules
import dev.valnook.domain.calculation.AssetDistribution
import dev.valnook.domain.calculation.CreditBillingCalendar
import dev.valnook.domain.calculation.CreditCycle
import dev.valnook.domain.fx.FxRateResolver
import dev.valnook.domain.model.AssetSnapshot
import dev.valnook.domain.model.AssetTypeRules
import dev.valnook.domain.model.Bill
import dev.valnook.domain.model.BillCategory
import dev.valnook.domain.model.BillCategoryKind
import dev.valnook.domain.model.BillCounting
import dev.valnook.domain.model.BillDayRates
import dev.valnook.domain.model.BillTag
import dev.valnook.domain.model.BillTagRules
import dev.valnook.domain.model.BillType
import dev.valnook.domain.model.CashAccount
import dev.valnook.domain.model.CreditCycleTotals
import dev.valnook.domain.model.Currency
import dev.valnook.domain.repository.BillCounter
import dev.valnook.domain.repository.BillRepository
import dev.valnook.domain.repository.PagedCashRepository
import dev.valnook.domain.repository.observeCreditCycleSummary
import dev.valnook.data.transaction.labelKey
import kotlinx.coroutines.flow.first
import kotlinx.serialization.json.*
import java.math.BigDecimal
import java.math.RoundingMode
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.YearMonth
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/**
 * The query tools as the model sees them: two on bills, one on credit card billing cycles, which gives what each cycle
 * spent and took in, and one on how today's assets are spread, which gives shares only, never amounts. The cycle tool
 * gives what a card owes only while sending balances is on, when [AiBalanceTools] adds its own tool. Names and
 * descriptions are short English to save tokens.
 */
object AiQueryTools {
    const val SUMMARY = "query_summary"
    const val BILLS = "query_bills"
    const val CYCLES = "query_credit_cycles"
    const val DISTRIBUTION = "query_distribution"
    val names = setOf(SUMMARY, BILLS, CYCLES, DISTRIBUTION, AiRecurringTools.RECURRING,
        AiBalanceTools.BALANCES, AiBalanceTools.CASH_PLAN, AiBalanceTools.CHANGES)

    internal fun prop(type: String, description: String? = null, values: List<String>? = null) = JsonObject(buildMap {
        put("type", JsonPrimitive(type))
        description?.let { put("description", JsonPrimitive(it)) }
        values?.let { put("enum", JsonArray(it.map(::JsonPrimitive))) }
    })

    internal fun tool(name: String, description: String, properties: Map<String, JsonObject>, required: List<String>) =
        JsonObject(mapOf("type" to JsonPrimitive("function"), "function" to JsonObject(mapOf(
            "name" to JsonPrimitive(name), "description" to JsonPrimitive(description),
            "parameters" to JsonObject(mapOf("type" to JsonPrimitive("object"), "properties" to JsonObject(properties),
                "required" to JsonArray(required.map(::JsonPrimitive))))))))

    private val range = linkedMapOf(
        "from" to prop("string", "First day, YYYY-MM-DD"),
        "to" to prop("string", "Last day, YYYY-MM-DD; at most ${AiRules.QUERY_MONTHS} months after from"),
    )
    private val filters = linkedMapOf(
        "category_id" to prop("integer", "A category or sub-category id"),
        "account_ids" to JsonObject(mapOf("type" to JsonPrimitive("array"), "items" to prop("integer"),
            "maxItems" to JsonPrimitive(AiRules.QUERY_ACCOUNTS),
            "description" to JsonPrimitive("Bills of any of these accounts. To cover a whole account, such as a card " +
                "with a sub-account per currency, list all its sub-accounts"))),
        "keyword" to prop("string", "Text in the bill's note"),
    )

    /** The filter by tag names, offered only to a user who has tags. */
    private val tagFilter = mapOf("tags" to JsonObject(mapOf("type" to JsonPrimitive("array"), "items" to prop("string"),
        "maxItems" to JsonPrimitive(BillTagRules.MAX_PER_BILL),
        "description" to JsonPrimitive("Tag names; bills with any of them"))))

    private fun summaryToolOf(tags: Boolean) = tool(SUMMARY,
        "Sum the user's expense or income in the base currency as the app's statistics count it, optionally grouped. " +
            "Up to ${AiRules.QUERY_SUMMARY_ROWS} rows.",
        linkedMapOf("bill_type" to prop("string", values = listOf("EXPENSE", "INCOME"))) + range +
            ("group_by" to prop("string", "ACCOUNT: by sub-account; MAIN_ACCOUNT: by the account before the \" · \"",
                AiQueryGroup.entries.filter { tags || it != AiQueryGroup.TAG }.map { it.name })) + filters +
            (if (tags) tagFilter else emptyMap()),
        listOf("bill_type", "from", "to"))

    private fun billsToolOf(tags: Boolean) = tool(BILLS,
        "List the user's expense and income bills with date, category, account id, amount" + (if (tags) ", tags" else "") +
            " and note. Up to ${AiRules.QUERY_BILL_ROWS}.",
        range + linkedMapOf("bill_type" to prop("string", values = listOf("EXPENSE", "INCOME"))) + filters +
            (if (tags) tagFilter else emptyMap()) +
            linkedMapOf("sort" to prop("string", values = AiQuerySort.entries.map { it.name }),
                "limit" to prop("integer", "1 to ${AiRules.QUERY_BILL_ROWS}")),
        listOf("from", "to"))

    val summaryTool: JsonObject = summaryToolOf(tags = false)
    val billsTool: JsonObject = billsToolOf(tags = false)
    private val taggedSummaryTool = summaryToolOf(tags = true)
    private val taggedBillsTool = billsToolOf(tags = true)

    /** The summary tool, with the tag filter and the TAG group for a user who has tags ([tags]). */
    fun summaryTool(tags: Boolean): JsonObject = if (tags) taggedSummaryTool else summaryTool

    /** The bill list tool, with the tag filter and each bill's tags for a user who has tags ([tags]). */
    fun billsTool(tags: Boolean): JsonObject = if (tags) taggedBillsTool else billsTool

    private val cycleProperties = linkedMapOf("account_id" to prop("integer", "A credit card; all credit cards when left out"),
        "statement_month" to prop("string", "YYYY-MM: the cycle whose statement is in this month; " +
            "the current and previous cycles when left out"))

    val cyclesTool: JsonObject = tool(CYCLES,
        "Billing cycles of the user's credit cards: each cycle's dates, statement and due dates, and what was spent, " +
            "refunded and repaid on the card in it, in the card's currency. Gives no balances, amounts owed or limits.",
        cycleProperties, emptyList())

    /** [cyclesTool] while sending balances is on: it also gives what the last statement left to pay, and past statements. */
    val cyclesToolWithBalances: JsonObject = tool(CYCLES,
        "Billing cycles of the user's credit cards: each cycle's dates, statement and due dates, and what was spent, " +
            "refunded and repaid on the card in it, in the card's currency. Without statement_month it also gives, for " +
            "each card's last statement, what it left owing, what was paid since and what is left to pay, with totals.",
        cycleProperties + ("last" to prop("integer", "${AiRules.CYCLE_LAST_MIN}-${AiRules.CYCLE_LAST_MAX}, with account_id " +
            "and without statement_month: that many of the card's last statements, each with what it left owing, its " +
            "net spending and what the next cycle repaid")), emptyList())

    val distributionTool: JsonObject = tool(DISTRIBUTION,
        "Shares in percent of the user's assets today by account, asset type or currency, as the app's statistics " +
            "show them. Gives no amounts.",
        linkedMapOf("by" to prop("string", "Default ALL", AiDistributionBy.entries.map { it.name })), emptyList())
}

/** An argument the model gave that cannot be used; its message goes back to the model to correct. */
class AiQueryError(message: String) : IllegalArgumentException(message)

/** How a tag name a question gives is compared with the user's: as names are, with a leading "#" left out. */
private fun tagKey(name: String) = labelKey(name.trim().trimStart('#', '\uFF03').trim())

/**
 * Reads a query call's arguments against what the request sent. Unknown values are errors for the model to correct;
 * a range past [AiRules.QUERY_MONTHS] is cut to its last months, and dates the wrong way round are swapped. The
 * balance tools are read only with [balances], as [dev.valnook.domain.ai.AiFeatures.balances] was for the request;
 * a planned purchase without a currency is in [base], the base currency code.
 */
class AiQueryReader(private val categories: List<BillCategory>, accounts: List<AiAccountChoice>,
    private val today: LocalDate, private val balances: Boolean = false, private val base: String? = null,
    /** Every tag, hidden ones too: a question may name any of them. */
    private val tags: List<BillTag> = emptyList()) {
    private val tagByKey = tags.associateBy { tagKey(it.name) }
    private val categoryById = categories.associateBy { it.id }
    private val accountById = accounts.associateBy { it.id }
    private val sentAccounts = accounts.map { it.id }.toSet()
    private val sentCards = accounts.filter { it.credit }.map { it.id }.toSet()

    /** A range of past balances: to today at most, cut to its last [AiRules.QUERY_MONTHS] months. */
    private fun changes(fromText: String?, toText: String?, groupText: String?, ids: List<Long>): AiQueryCall {
        var from = date(fromText, "from", first = true)
        var to = date(toText, "to", first = false)
        if (from > to) from = to.also { to = from }
        if (from > today) throw AiQueryError("from must not be after today.")
        if (to > today) to = today
        val earliest = to.plusDays(1).minusMonths(AiRules.QUERY_MONTHS)
        val shortened = from < earliest
        if (shortened) from = earliest
        val group = groupText?.let { value ->
            listOf(AiQueryGroup.NONE, AiQueryGroup.MONTH).firstOrNull { it.name.equals(value, ignoreCase = true) }
                ?: throw AiQueryError("group_by must be one of NONE, MONTH.")
        } ?: AiQueryGroup.NONE
        return AiQueryCall(true, null, from, to, group, accountIds = ids, shortened = shortened, balanceChanges = true)
    }

    private fun readRecurring(text: (String) -> String?): AiQueryCall {
        val days = text("days")?.let { value ->
            (value.toIntOrNull() ?: value.toDoubleOrNull()?.takeIf { it % 1.0 == 0.0 }?.toInt())
                ?.takeIf { it in 1..AiRecurringTools.MAX_DAYS }
                ?: throw AiQueryError("days must be a whole number from 1 to ${AiRecurringTools.MAX_DAYS}.")
        }
        val includeStopped = text("include_stopped")?.equals("true", ignoreCase = true) ?: false
        return AiQueryCall(true, null, today, days?.let { today.plusDays(it.toLong()) } ?: today,
            recurring = true, recurringDays = days, recurringIncludeStopped = includeStopped)
    }

    fun read(name: String, arguments: String): AiQueryCall {
        val root = runCatching { AiJson.format.parseToJsonElement(arguments.ifBlank { "{}" }) }.getOrNull() as? JsonObject
            ?: throw AiQueryError("Arguments are not a JSON object.")
        fun text(key: String) = (root[key] as? JsonPrimitive)?.takeIf { it !is JsonNull }?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
        fun id(key: String): Long? {
            val value = text(key) ?: return null
            return value.toLongOrNull() ?: value.toDoubleOrNull()?.takeIf { it % 1.0 == 0.0 }?.toLong()
                ?: throw AiQueryError("$key must be a number.")
        }
        fun <T : Enum<T>> choice(key: String, values: Array<T>): T? = text(key)?.let { value ->
            values.firstOrNull { it.name.equals(value, ignoreCase = true) }
                ?: throw AiQueryError("$key must be one of ${values.joinToString { it.name }}.")
        }
        if (name == AiQueryTools.DISTRIBUTION) return AiQueryCall(true, null, today, today,
            distribution = choice("by", AiDistributionBy.entries.toTypedArray()) ?: AiDistributionBy.ALL)
        if (name == AiRecurringTools.RECURRING) return readRecurring(::text)
        if (name == AiQueryTools.CYCLES) {
            val card = id("account_id")?.also { id ->
                if (id !in sentCards) throw AiQueryError("account_id $id is not a listed credit account.")
            }
            val month = text("statement_month")?.let { value ->
                runCatching { YearMonth.parse(value.take(7)) }.getOrNull()
                    ?: throw AiQueryError("statement_month must be a month, YYYY-MM.")
            }
            val last = text("last")?.let { value ->
                if (!balances) throw AiQueryError("last is not available: sending balances is turned off.")
                (value.toIntOrNull() ?: value.toDoubleOrNull()?.takeIf { it % 1.0 == 0.0 }?.toInt())
                    ?.takeIf { it in AiRules.CYCLE_LAST_MIN..AiRules.CYCLE_LAST_MAX }
                    ?: throw AiQueryError("last must be a whole number from ${AiRules.CYCLE_LAST_MIN} to ${AiRules.CYCLE_LAST_MAX}.")
            }
            if (last != null && card == null) throw AiQueryError("last needs account_id, one credit card.")
            if (last != null && month != null) throw AiQueryError("last does not go with statement_month.")
            return AiQueryCall(true, null, today, today, accountIds = listOfNotNull(card), cycles = true, cycleMonth = month,
                cycleLast = last)
        }
        if (name == AiBalanceTools.BALANCES) {
            if (!balances) throw AiQueryError("$name is not available: sending balances is turned off.")
            val ids = listed((accountIds(root) + listOfNotNull(id("account_id"))).distinct())
            val actual = text("actual_balance")?.let { value ->
                val account = ids.singleOrNull()?.let(accountById::get)
                    ?: throw AiQueryError("actual_balance needs exactly one account in account_ids.")
                AiBalanceTools.minor(value, Currency.of(account.currencyCode))
                    ?: throw AiQueryError("actual_balance must be an amount in the account's currency, e.g. \"3200.00\".")
            }
            val on = text("on")?.let { value ->
                val day = runCatching { LocalDate.parse(value.take(10)) }.getOrNull() ?: throw AiQueryError("on must be a day, YYYY-MM-DD.")
                if (day > today) throw AiQueryError("on must not be after today.")
                day.takeIf { it < today }
            }
            return AiQueryCall(true, null, on ?: today, on ?: today, accountIds = ids, balances = true, actualBalanceMinor = actual,
                pastBalances = on != null)
        }
        if (name == AiBalanceTools.CHANGES) {
            if (!balances) throw AiQueryError("$name is not available: sending balances is turned off.")
            return changes(text("from"), text("to"), text("group_by"), listed((accountIds(root) + listOfNotNull(id("account_id"))).distinct()))
        }
        if (name == AiBalanceTools.CASH_PLAN) {
            if (!balances) throw AiQueryError("$name is not available: sending balances is turned off.")
            val days = text("days")?.let { value ->
                (value.toIntOrNull() ?: value.toDoubleOrNull()?.takeIf { it % 1.0 == 0.0 }?.toInt())
                    ?.takeIf { it in 1..AiRules.CASH_PLAN_DAYS }
                    ?: throw AiQueryError("days must be a whole number from 1 to ${AiRules.CASH_PLAN_DAYS}.")
            } ?: AiRules.CASH_PLAN_DEFAULT_DAYS
            val amount = text("planned_amount")
            val code = text("currency")
            if (amount == null) {
                if (code != null) throw AiQueryError("currency goes with planned_amount.")
                return AiQueryCall(true, null, today, today, cashPlanDays = days)
            }
            val currency = (code ?: base ?: throw AiQueryError("currency is needed: no base currency is set."))
                .let { runCatching { Currency.of(it) }.getOrNull() ?: throw AiQueryError("currency $it is not supported.") }
            val planned = AiBalanceTools.minor(amount, currency)?.takeIf { it > 0 }
                ?: throw AiQueryError("planned_amount must be an amount above zero in ${currency.code}, e.g. \"5000.00\".")
            return AiQueryCall(true, null, today, today, cashPlanDays = days, plannedMinor = planned, plannedCurrency = currency.code)
        }
        val summary = when (name) {
            AiQueryTools.SUMMARY -> true
            AiQueryTools.BILLS -> false
            else -> throw AiQueryError("Unknown tool $name.")
        }
        val type = choice("bill_type", BillType.entries.filter { it == BillType.EXPENSE || it == BillType.INCOME }.toTypedArray())
        if (summary && type == null) throw AiQueryError("bill_type is required: EXPENSE or INCOME.")
        var from = date(text("from"), "from", first = true)
        var to = date(text("to"), "to", first = false)
        if (from > to) from = to.also { to = from }
        val earliest = to.plusDays(1).minusMonths(AiRules.QUERY_MONTHS)
        val shortened = from < earliest
        if (shortened) from = earliest
        val categoryId = id("category_id")?.also { id ->
            val category = categoryById[id] ?: throw AiQueryError("category_id $id is not a listed category.")
            val kind = if (type == BillType.INCOME) BillCategoryKind.INCOME else BillCategoryKind.EXPENSE
            if (type != null && category.kind != kind) throw AiQueryError("category_id $id is not a${if (type == BillType.INCOME) "n income" else "n expense"} category.")
        }
        // A single account_id, as earlier answers in the conversation may have used, counts as one more id.
        val accountIds = listed((accountIds(root) + listOfNotNull(id("account_id"))).distinct())
        val keyword = text("keyword").orEmpty().take(AiRules.QUERY_KEYWORD_MAX)
        val named = tagsNamed(root)
        return if (summary) {
            val group = choice("group_by", AiQueryGroup.entries.toTypedArray()) ?: AiQueryGroup.NONE
            if (group == AiQueryGroup.TAG && tags.isEmpty()) throw AiQueryError("group_by TAG: the user has no tags.")
            AiQueryCall(true, type, from, to, group, categoryId, accountIds, keyword, shortened = shortened, tags = named)
        } else {
            val limit = text("limit")?.let { it.toIntOrNull() ?: throw AiQueryError("limit must be a number.") }
                ?.coerceIn(1, AiRules.QUERY_BILL_ROWS) ?: AiRules.QUERY_BILL_ROWS
            AiQueryCall(false, type, from, to, AiQueryGroup.NONE, categoryId, accountIds, keyword,
                choice("sort", AiQuerySort.entries.toTypedArray()) ?: AiQuerySort.TIME_DESC, limit, shortened, tags = named)
        }
    }

    /**
     * The tags named in tags, matched as tag names are (case, full and half width, a leading "#" aside). A name
     * that matches none is an error that lists the tags that are not hidden, so the model can correct it or ask.
     */
    private fun tagsNamed(root: JsonObject): List<AiQueryTag> {
        val names = when (val value = root["tags"]) {
            null, JsonNull -> emptyList()
            is JsonArray -> value.map { (it as? JsonPrimitive)?.takeIf { p -> p !is JsonNull }?.contentOrNull
                ?: throw AiQueryError("tags must be a list of tag names.") }
            is JsonPrimitive -> listOf(value.content)
            else -> throw AiQueryError("tags must be a list of tag names.")
        }.map { it.trim() }.filter { it.isNotEmpty() }
        if (names.isEmpty()) return emptyList()
        if (tags.isEmpty()) throw AiQueryError("The user has no tags; leave tags out.")
        if (names.size > BillTagRules.MAX_PER_BILL) throw AiQueryError("tags takes at most ${BillTagRules.MAX_PER_BILL} names.")
        val unknown = names.filter { tagKey(it) !in tagByKey }
        if (unknown.isNotEmpty()) {
            val shown = AiPrompt.sentTags(tags, emptyMap()).sortedWith(compareBy<BillTag> { it.sortOrder }.thenBy { it.id })
            throw AiQueryError("No tag is named ${unknown.joinToString { "\"$it\"" }}. The user's tags: " +
                shown.joinToString { it.name }.ifEmpty { "none shown" } + ". Use one of them, or ask the user which they mean.")
        }
        return names.map { tagByKey.getValue(tagKey(it)) }.distinctBy { it.id }.map { AiQueryTag(it.id, it.name) }
    }

    /** [ids] when there are not too many and the request listed each. */
    private fun listed(ids: List<Long>): List<Long> {
        if (ids.size > AiRules.QUERY_ACCOUNTS) throw AiQueryError("account_ids takes at most ${AiRules.QUERY_ACCOUNTS} ids.")
        val unknown = ids.filter { it !in sentAccounts }
        if (unknown.isNotEmpty()) throw AiQueryError("In account_ids, ${unknown.joinToString()} " +
            if (unknown.size == 1) "is not a listed account." else "are not listed accounts.")
        return ids
    }

    /** account_ids as models send them: an array, an array written as a string, or a single id. */
    private fun accountIds(root: JsonObject): List<Long> {
        fun number(element: JsonElement): Long {
            val value = (element as? JsonPrimitive)?.takeIf { it !is JsonNull }?.contentOrNull?.trim()
            return value?.toLongOrNull() ?: value?.toDoubleOrNull()?.takeIf { it % 1.0 == 0.0 }?.toLong()
                ?: throw AiQueryError("account_ids must be a list of account ids.")
        }
        return when (val value = root["account_ids"]) {
            null, JsonNull -> emptyList()
            is JsonArray -> value.map(::number)
            is JsonPrimitive -> if (value.content.isBlank()) emptyList()
                else (runCatching { AiJson.format.parseToJsonElement(value.content) }.getOrNull() as? JsonArray)
                    ?.map(::number) ?: listOf(number(value))
            else -> throw AiQueryError("account_ids must be a list of account ids.")
        }
    }

    /** A day, or a month standing for its first or last day. */
    private fun date(value: String?, key: String, first: Boolean): LocalDate {
        value ?: throw AiQueryError("$key is required, as YYYY-MM-DD.")
        runCatching { return LocalDate.parse(value.take(10)) }
        runCatching { YearMonth.parse(value.take(7)).let { return if (first) it.atDay(1) else it.atEndOfMonth() } }
        throw AiQueryError("$key must be a date, YYYY-MM-DD.")
    }
}

/** What a query gave the model: [text] goes back as the tool result; [rows] is how many rows or bills it listed. */
data class AiQueryResult(val text: String, val rows: Int)

/**
 * Runs checked queries on bills counted as statistics count them ([BillCounting]), so every number agrees with the
 * statistics page. [accounts] are the accounts the request sent: bills of any other are grouped as other accounts and
 * their names are never given. [balances]: sending balances was on for the request.
 */
class AiQueryRunner(categories: List<BillCategory>, val accounts: List<AiAccountChoice>, val english: Boolean,
    val balances: Boolean = false,
    /** Every tag, hidden ones too; with none, results read as they did before tags. */
    tags: List<BillTag> = emptyList()) {
    private val categoryById = categories.associateBy { it.id }
    private val tagById = tags.associateBy { it.id }
    private val accountById = accounts.associateBy { it.id }
    /** Each account as a group: its name and the ids of its sent sub-accounts, so the model can query them. */
    private val mainLabels = accounts.groupBy { it.mainId }.mapValues { (_, subs) ->
        "${subs.first().mainName} (accounts ${subs.map { it.id }.sorted().joinToString(", ")})"
    }

    fun run(call: AiQueryCall, counting: BillCounting): AiQueryResult {
        val base = counting.base ?: return AiQueryResult("No base currency is set in the app, so amounts cannot be counted.", 0)
        val matching = counting.bills.filter { bill ->
            counting.counts(bill) && (call.type == null || bill.type == call.type) &&
                counting.dateOf(bill).let { it >= call.from && it <= call.to } &&
                (call.categoryId == null || bill.categoryId == call.categoryId || bill.subCategoryId == call.categoryId) &&
                (call.accountIds.isEmpty() || bill.cashAccountId?.let { it in call.accountIds } == true) &&
                (call.keyword.isEmpty() || bill.note.contains(call.keyword, ignoreCase = true)) &&
                (call.tags.isEmpty() || call.tags.any { it.id in bill.tagIds })
        }
        val notes = buildList {
            if (call.shortened) add("The range was cut to ${AiRules.QUERY_MONTHS} months: ${call.from} to ${call.to}.")
            val missing = matching.count { counting.valueOf(it) == null }
            if (missing > 0) add("$missing bill(s) left out: no exchange rate to ${base.code} for their day.")
        }
        val digits = base.fraction_digits
        fun amount(value: BigDecimal) = value.setScale(digits, RoundingMode.HALF_UP).toPlainString()
        return if (call.summary) summary(call, counting, matching, base.code, notes, ::amount)
        else bills(call, counting, matching, base.code, notes, ::amount)
    }

    private fun summary(call: AiQueryCall, counting: BillCounting, matching: List<Bill>, base: String,
        notes: List<String>, amount: (BigDecimal) -> String): AiQueryResult {
        // Like the statistics page, a bill that came to nothing after refunds is not spending and is not counted.
        val valued = matching.mapNotNull { bill -> counting.valueOf(bill)?.takeIf { it.signum() > 0 }?.let { bill to it } }
        val head = "${call.type} ${call.from} to ${call.to}" + filterText(call) +
            ", in $base at each bill's own day's rate, net of refunds."
        if (valued.isEmpty()) return AiQueryResult((listOf(head, "No bills match.") + notes).joinToString("\n"), 0)
        val total = valued.fold(BigDecimal.ZERO) { sum, (_, value) -> sum + value }
        val lines = mutableListOf(head, "Total: ${amount(total)} (${valued.size} bills)")
        if (call.group == AiQueryGroup.NONE) return AiQueryResult((lines + notes).joinToString("\n"), 1)
        if (call.group == AiQueryGroup.TAG) lines += "A bill can have several tags, so the groups may add up to more than the total."
        // By tag a bill is in the group of each of its tags; any other way, in exactly one group.
        val groups = valued.flatMap { row -> groupKeys(call.group, row.first, counting).map { it to row } }
            .groupBy({ it.first }, { it.second })
            .map { (key, rows) -> Triple(key, rows.fold(BigDecimal.ZERO) { sum, (_, value) -> sum + value }, rows.size) }
            .sortedWith(when (call.group) {
                AiQueryGroup.MONTH, AiQueryGroup.DAY -> compareBy { it.first.order }
                // Bills without tags last, as on the statistics page.
                AiQueryGroup.MONTH_CATEGORY, AiQueryGroup.TAG ->
                    compareBy<Triple<GroupKey, BigDecimal, Int>> { it.first.order }.thenByDescending { it.second }
                else -> compareByDescending<Triple<GroupKey, BigDecimal, Int>> { it.second }.thenBy { it.first.label }
            })
        val shown = groups.take(AiRules.QUERY_SUMMARY_ROWS)
        lines += "By ${call.group.name.lowercase()} (group | amount | bills):"
        shown.forEach { (key, value, count) -> lines += "${key.label} | ${amount(value)} | $count" }
        if (groups.size > shown.size) lines += "${groups.size - shown.size} more rows not shown."
        return AiQueryResult((lines + notes).joinToString("\n"), shown.size)
    }

    private fun bills(call: AiQueryCall, counting: BillCounting, matching: List<Bill>, base: String,
        notes: List<String>, amount: (BigDecimal) -> String): AiQueryResult {
        val sorted = when (call.sort) {
            AiQuerySort.TIME_DESC -> matching.sortedWith(compareByDescending<Bill> { it.occurredAtMs }.thenByDescending { it.id })
            AiQuerySort.AMOUNT_DESC -> matching.sortedWith(compareByDescending<Bill, BigDecimal?>(nullsFirst()) { counting.valueOf(it) }
                .thenByDescending { it.occurredAtMs })
        }
        val shown = sorted.take(call.limit)
        val head = "Bills ${call.type ?: "EXPENSE and INCOME"} ${call.from} to ${call.to}" + filterText(call) +
            ", ${matching.size} match" + (if (shown.size < matching.size) ", showing ${shown.size}" else "") +
            " (${if (call.sort == AiQuerySort.AMOUNT_DESC) "largest" else "newest"} first)."
        if (shown.isEmpty()) return AiQueryResult((listOf(head, "No bills match.") + notes).joinToString("\n"), 0)
        val tagged = tagById.isNotEmpty()
        val hasSource = shown.any { it.recurringName != null }
        val lines = mutableListOf(head, "time | type | category | account id | amount paid | in $base, net of refunds | " +
            (if (tagged) "tags | " else "") + (if (hasSource) "source | " else "") + "note")
        shown.forEach { bill ->
            val time = Instant.ofEpochMilli(bill.occurredAtMs).atZone(counting.zone).toLocalDateTime().format(TIME)
            val paid = BigDecimal.valueOf(bill.paidMinor, bill.currency.fraction_digits).toPlainString() + " " + bill.currency.code
            val value = counting.valueOf(bill)?.let(amount) ?: "no rate"
            val note = bill.note.replace(Regex("\\s+"), " ").trim().take(NOTE_MAX)
            // Only the id, which the account list names; an account the request did not send is not told apart.
            val account = when (val id = bill.cashAccountId) {
                null -> "none"
                in accountById -> id.toString()
                else -> "other"
            }
            val tags = if (tagged) bill.tagIds.mapNotNull(tagById::get).sortedWith(compareBy<BillTag> { it.sortOrder }
                .thenBy { it.id }).joinToString(", ") { it.name }.ifEmpty { "none" } + " | " else ""
            val source = if (hasSource) (bill.recurringName ?: "-") + " | " else ""
            lines += "$time | ${bill.type} | ${categoryText(bill)} | $account | $paid | $value | $tags$source$note"
        }
        return AiQueryResult((lines + notes).joinToString("\n"), shown.size)
    }

    /**
     * Credit card billing cycles for the model: each sent card in [cards] with its cycles and their totals, in the
     * card's own currency. A card whose statement settings cannot give cycles has none. Never a balance or limit,
     * unless [owed] is given (sending balances is on): then what each card's last statement left to pay comes too,
     * totals first.
     */
    fun cycles(call: AiQueryCall, cards: List<Pair<CashAccount, List<Pair<CreditCycle, CreditCycleTotals>>?>>,
        owed: AiBalanceText.CycleOwed? = null): AiQueryResult {
        val head = (if (call.cycleMonth != null) "The credit card billing cycle with its statement in ${call.cycleMonth}"
            else "Credit card billing cycles, current and previous") +
            ", in each card's own currency. Spent: payments and transfers out with fees; refunded: refunds and " +
            "reimbursements; repaid: transfers in and income; net spent = spent - refunded. Money that came in " +
            "during a cycle usually repays the statement before it. " + if (owed == null)
                "Balances, amounts owed and limits are not available."
            else "Left to pay: what the last statement left owing less what came in since, never below zero; balance " +
                "edits made by hand are not repayments."
        val shown = cards.filter { (card, _) -> card.id in accountById }
        val start = listOfNotNull(owed?.let { AiBalanceText.asOf(it.now) }, head)
        if (shown.isEmpty()) return AiQueryResult((start + "No credit cards with a statement day match.").joinToString("\n"), 0)
        var rows = 0
        val lines = start.toMutableList()
        owed?.let { lines += AiBalanceText.owedTotals(shown.map { it.first }, it) }
        shown.forEach { (card, cycles) ->
            val digits = card.currency.fraction_digits
            fun amount(minor: Long) = BigDecimal.valueOf(minor, digits).toPlainString()
            lines += "${accountLabel(card.id)} ${card.currency.code}, statement day ${card.creditProfile?.statementDay}:"
            if (cycles == null) {
                lines += "- its statement settings give no cycles"
                owed?.owed?.get(card.id)?.let { lines += AiBalanceText.owedLine(card, it, owed.now.toLocalDate()) }
                return@forEach
            }
            cycles.forEachIndexed { index, (cycle, totals) ->
                val which = when {
                    call.cycleMonth != null -> "cycle"
                    index == 0 -> "current"
                    else -> "previous"
                }
                lines += "- $which ${cycle.start} to ${cycle.end}, statement ${cycle.statement}, due ${cycle.due}: " +
                    "spent ${amount(totals.spentMinor)}, refunded ${amount(totals.refundedMinor)}, " +
                    "repaid ${amount(totals.repaidMinor)}, net spent ${amount(totals.netSpentMinor)}"
                rows++
            }
            owed?.owed?.get(card.id)?.let { lines += AiBalanceText.owedLine(card, it, owed.now.toLocalDate()) }
        }
        lines += "To list a cycle's bills, call query_bills with the card in account_ids and the cycle's first and last days. " +
            "It gives only expenses and income counted in statistics, in the base currency and net of refunds, so they " +
            "need not add up to these amounts."
        return AiQueryResult(lines.joinToString("\n"), rows)
    }

    private fun filterText(call: AiQueryCall) = buildString {
        call.categoryId?.let { append(", category ").append(categoryLabel(it)) }
        if (call.accountIds.isNotEmpty()) append(if (call.accountIds.size == 1) ", account " else ", accounts ")
            .append(call.accountIds.joinToString(transform = ::accountLabel))
        if (call.keyword.isNotEmpty()) append(", note contains \"").append(call.keyword).append('"')
        if (call.tags.isNotEmpty()) append(if (call.tags.size == 1) ", tag " else ", any of tags ")
            .append(call.tags.joinToString { "\"${it.name}\"" })
    }

    /** The groups [bill] is in: one, or by tag one for each of its tags, or "no tag". */
    private fun groupKeys(group: AiQueryGroup, bill: Bill, counting: BillCounting): List<GroupKey> {
        if (group != AiQueryGroup.TAG) return listOf(groupKey(group, bill, counting))
        val tags = bill.tagIds.mapNotNull(tagById::get)
        return if (tags.isEmpty()) listOf(GroupKey("no tag", "1")) else tags.map { GroupKey("\"${it.name}\"", "0") }
    }

    /** A group's name for the model and where it sorts: by time for months and days. */
    private data class GroupKey(val label: String, val order: String)

    private fun groupKey(group: AiQueryGroup, bill: Bill, counting: BillCounting): GroupKey {
        val day = counting.dateOf(bill)
        val month = YearMonth.from(day).toString()
        return when (group) {
            AiQueryGroup.NONE -> GroupKey("all", "")
            AiQueryGroup.CATEGORY -> GroupKey(bill.categoryId?.let(::categoryLabel) ?: "uncategorized", "")
            AiQueryGroup.SUB_CATEGORY -> GroupKey(bill.subCategoryId?.let(::categoryLabel)
                ?: ((bill.categoryId?.let(::categoryLabel) ?: "uncategorized") + " (no sub-category)"), "")
            AiQueryGroup.MONTH -> GroupKey(month, month)
            AiQueryGroup.MONTH_CATEGORY -> GroupKey("$month " + (bill.categoryId?.let(::categoryLabel) ?: "uncategorized"), month)
            AiQueryGroup.DAY -> GroupKey(day.toString(), day.toString())
            AiQueryGroup.ACCOUNT -> GroupKey(when (val id = bill.cashAccountId) {
                null -> "no account"
                else -> accountById[id]?.let { "${it.id} ${it.name}" } ?: "other accounts"
            }, "")
            AiQueryGroup.MAIN_ACCOUNT -> GroupKey(when (val id = bill.cashAccountId) {
                null -> "no account"
                else -> accountById[id]?.let { mainLabels[it.mainId] } ?: "other accounts"
            }, "")
            AiQueryGroup.TAG -> error("by tag a bill can be in several groups: see groupKeys")
        }
    }

    private fun categoryText(bill: Bill): String =
        listOfNotNull(bill.categoryId?.let(::categoryLabel), bill.subCategoryId?.let(::categoryLabel))
            .joinToString(" / ").ifEmpty { "uncategorized" }

    private fun categoryLabel(id: Long) = categoryById[id]?.let { "$id ${it.name(english)}" } ?: "$id"

    private fun accountLabel(id: Long) = accountById[id]?.let { "$id ${it.name}" } ?: "$id"

    private companion object {
        val TIME: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")
        const val NOTE_MAX = 60
    }
}

/** Where the cycle tool reads: the sub-accounts, of which credit ones with a statement day are used, and their cycles. */
class AiCycleSource(val accounts: suspend () -> List<CashAccount>, val cash: PagedCashRepository)

/**
 * Runs a query on the bills it covers, read when it runs, at the rates statistics use; a distribution or balance query
 * on today's [assets], and a cycle query on [cycles], all read when it runs. What holds balances is worked out as of
 * [clock]'s now, the moment it runs, not when the question was sent: a retry may come much later. A cash plan also
 * takes what is to be paid back from [reimbursements], summed as the Reimbursements page sums it.
 */
class AiBillQueries(private val bills: BillRepository, private val counter: BillCounter,
    private val zoneProvider: () -> ZoneId,
    private val assets: (suspend () -> AssetSnapshot)? = null, private val cycles: AiCycleSource? = null,
    private val clock: Clock = Clock.system(zoneProvider()),
    private val reimbursements: (suspend () -> AiReimbursements)? = null,
    private val history: AiHistorySource? = null,
    private val recurring: (suspend () -> List<dev.valnook.domain.model.RecurringBill>)? = null) {
    constructor(bills: BillRepository, counter: BillCounter, zone: ZoneId,
        assets: (suspend () -> AssetSnapshot)? = null, cycles: AiCycleSource? = null,
        clock: Clock = Clock.system(zone), reimbursements: (suspend () -> AiReimbursements)? = null,
        history: AiHistorySource? = null,
        recurring: (suspend () -> List<dev.valnook.domain.model.RecurringBill>)? = null) :
        this(bills, counter, { zone }, assets, cycles, clock, reimbursements, history, recurring)

    suspend fun run(call: AiQueryCall, runner: AiQueryRunner): AiQueryResult {
        val zone = zoneProvider()
        if (call.recurring) {
            val snapshot = assets?.invoke() ?: return AiQueryResult("Not available here.", 0)
            val items = recurring?.invoke().orEmpty()
            return AiRecurringText.format(call, items, snapshot, runner.accounts, LocalDate.now(clock))
        }
        call.distribution?.let { by ->
            val source = assets ?: return AiQueryResult("Not available here.", 0)
            return AiDistributionText.format(source(), by, runner.english)
        }
        if (call.balances && call.pastBalances) {
            val source = history ?: return AiQueryResult("Not available here.", 0)
            val day = call.from
            val data = source.sumsFrom(runner.accounts.map { it.id }, AiBalanceHistory.startOf(day.plusDays(1), zone))
            val past = data.accounts.associate { it.account.id to AiBalanceHistory.balanceOn(it, data.sums[it.account.id] ?: 0L, day, zone) }
            val rateOn = dayRates(data.snapshot, data.accounts.map { it.account.currency.code }.toSet(), day, day)
            return AiBalanceText.balances(call, data.snapshot, runner.accounts, LocalDateTime.now(clock),
                AiBalanceText.Past(day, past, data.accounts.associate { it.account.id to AiBalanceHistory.dayOf(it.knownFromMs, zone) }) {
                    rateOn(it, day)
                })
        }
        if (call.balances) {
            val source = assets ?: return AiQueryResult("Not available here.", 0)
            return AiBalanceText.balances(call, source(), runner.accounts, LocalDateTime.now(clock))
        }
        if (call.balanceChanges) {
            val source = history ?: return AiQueryResult("Not available here.", 0)
            // Worked out to today at most, which may have moved on since the call was read.
            val today = LocalDate.now(clock)
            val to = minOf(call.to, today)
            val from = minOf(call.from, to)
            val ids = runner.accounts.map { it.id }.filter { call.accountIds.isEmpty() || it in call.accountIds }
            val data = source.entries(ids, AiBalanceHistory.startOf(from, zone))
            val rateOn = dayRates(data.snapshot, data.accounts.map { it.account.currency.code }.toSet(), from.minusDays(1), to)
            return AiHistoryText.changes(call, data, runner.accounts, from, to, today, zone, LocalDateTime.now(clock), rateOn)
        }
        if (call.cycles && call.cycleLast != null) return statements(call, runner)
        val cashPlanDays = call.cashPlanDays
        if (cashPlanDays != null) {
            val snapshot = assets?.invoke() ?: return AiQueryResult("Not available here.", 0)
            val today = LocalDate.now(clock)
            val sent = runner.accounts.map { it.id }.toSet()
            val owed = cycles?.let { source -> owed(source, snapshot.cash.filter { it.creditProfile != null && it.id in sent }, today) }
            val recurringSection = recurring?.invoke()?.takeIf { it.isNotEmpty() }?.let { items ->
                val rates = FxRateResolver(snapshot.settings, snapshot.fx)
                val cardIds = runner.accounts.filter { it.credit }.map { it.id }.toSet()
                AiRecurringText.cashPlanSection(items, cashPlanDays, snapshot.settings.baseCurrency,
                    rates::today, cardIds, today)
            }
            return AiCashPlanText.format(call, snapshot, runner.accounts, owed.orEmpty(),
                monthly(today, snapshot.settings.baseCurrency), reimbursements?.invoke(), LocalDateTime.now(clock),
                recurringSection)
        }
        if (call.cycles) {
            val source = cycles ?: return AiQueryResult("Not available here.", 0)
            // What the last statement left to pay, as a credit card's page shows it; only for the current cycles.
            val owing = runner.balances && call.cycleMonth == null
            val today = if (owing) LocalDate.now(clock) else call.from
            val cards = source.accounts().filter { it.creditProfile != null && (call.accountIds.isEmpty() || it.id in call.accountIds) }
                .sortedBy { it.id }
            val list = cards.map { card ->
                val profile = requireNotNull(card.creditProfile)
                // A statement day or due rule the calendar rejects gives no cycles rather than failing the answer.
                val list = runCatching {
                    call.cycleMonth?.let { listOf(CreditBillingCalendar.cycle(it, profile)) }
                        ?: CreditBillingCalendar.currentCycle(today, profile).let { current ->
                            listOf(current, CreditBillingCalendar.cycle(current.month.minusMonths(1), profile)) }
                }.getOrNull()
                card to list?.map { it to source.cash.observeCycleTotals(card.id, it.period(zone)).first() }
            }
            if (!owing) return runner.cycles(call, list)
            val snapshot = assets?.invoke()
            val rates = snapshot?.let { FxRateResolver(it.settings, it.fx) }
            val sent = runner.accounts.map { it.id }.toSet()
            return runner.cycles(call, list, AiBalanceText.CycleOwed(LocalDateTime.now(clock),
                owed(source, cards.filter { it.id in sent }, today), snapshot?.settings?.baseCurrency) { code -> rates?.today(code) })
        }
        val list = bills.observeRange(call.from, call.to.plusDays(1), zone).first()
        return runner.run(call, counter.observe(list).first())
    }

    /** The one card's last statements, worked back from its balance today as its page works out the latest. */
    private suspend fun statements(call: AiQueryCall, runner: AiQueryRunner): AiQueryResult {
        val zone = zoneProvider()
        val source = history ?: return AiQueryResult("Not available here.", 0)
        val choice = runner.accounts.firstOrNull { it.id == call.accountIds.singleOrNull() }
            ?: return AiQueryResult("That credit card is not a listed account.", 0)
        val profile = cycles?.accounts?.invoke()?.firstOrNull { it.id == choice.id }?.creditProfile
            ?: return AiQueryResult("${choice.id} is not a credit card with a statement day.", 0)
        val today = LocalDate.now(clock)
        val current = runCatching { CreditBillingCalendar.currentCycle(today, profile) }.getOrNull()
            ?: return AiQueryResult("${choice.id} ${choice.name}: its statement settings give no cycles.", 0)
        val list = (requireNotNull(call.cycleLast) downTo 1).map { CreditBillingCalendar.cycle(current.month.minusMonths(it.toLong()), profile) }
        val data = source.entries(listOf(choice.id), list.first().period(zone).startMs)
        val card = data.accounts.singleOrNull() ?: return AiQueryResult("That credit card is not available.", 0)
        return AiHistoryText.statements(choice, card, AiBalanceHistory.statements(card, data.entries, list, current, zone),
            today, LocalDateTime.now(clock))
    }

    /** A currency's rate into the base currency on a day of [first]..[last], as statistics count it; today's where none is stored. */
    private suspend fun dayRates(snapshot: AssetSnapshot, codes: Set<String>, first: LocalDate, last: LocalDate): (String, LocalDate) -> BigDecimal? {
        val stored = if (codes.isEmpty()) emptyMap() else bills.observeStoredRates(codes, first, last).first()
        val rates = BillDayRates(FxRateResolver(snapshot.settings, snapshot.fx), stored)
        return { code, day -> rates.on(code, day)?.rate }
    }

    /** What each of [cards] owes on its last statement, as its page works it out on [today]. */
    private suspend fun owed(source: AiCycleSource, cards: List<CashAccount>, today: LocalDate) = cards.associate { card ->
        val zone = zoneProvider()
        val profile = requireNotNull(card.creditProfile)
        // Statement settings the calendar rejects give no summary; the card is then listed by what it owes now.
        val summary = runCatching { source.cash.observeCreditCycleSummary(card.id, profile, today, zone).first() }.getOrNull()
        val earlier = summary?.let { runCatching { CreditBillingCalendar.cycle(it.previous.month.minusMonths(1), profile) }.getOrNull() }
        card.id to AiBalanceText.CardOwed(summary, card.balance_minor, earlier?.due)
    }

    /**
     * Spending and income of the full months before [today]'s, at most [AiRules.CASH_PLAN_MONTHS] of them and none
     * before the first bill, as the statistics page counts them; null without a [base] currency.
     */
    private suspend fun monthly(today: LocalDate, base: Currency?): AiMonthlyTotals? {
        if (base == null) return null
        val zone = zoneProvider()
        val last = YearMonth.from(today).minusMonths(1)
        val none = AiMonthlyTotals(0, null, null, BigDecimal.ZERO, BigDecimal.ZERO, false)
        val first = bills.observeFirstBillAt().first()?.let { Instant.ofEpochMilli(it).atZone(zone).toLocalDate() } ?: return none
        val from = maxOf(last.minusMonths(AiRules.CASH_PLAN_MONTHS - 1L), YearMonth.from(first))
        if (from > last) return none
        val totals = counter.observe(bills.observeRange(from.atDay(1), last.plusMonths(1).atDay(1), zone).first()).first().totals()
        val months = (last.year - from.year) * 12 + last.monthValue - from.monthValue + 1
        return AiMonthlyTotals(months, from, last, totals.expense, totals.income, totals.partial,
            first.takeIf { YearMonth.from(it) == from && it.dayOfMonth > 1 })
    }
}

/**
 * A distribution as the model reads it: each part above zero with its share of their sum, largest first, as the
 * statistics page shows them. Never an amount.
 */
object AiDistributionText {
    /**
     * Shares of today's [snapshot] without the subaccounts hidden from the Accounts page. The model is never told
     * their names or balances, and a share next to one known balance would give theirs away; a main account with
     * nothing else left drops out with them. The statistics page still counts them, so the text says so.
     */
    fun format(snapshot: AssetSnapshot, by: AiDistributionBy, english: Boolean): AiQueryResult {
        val shown = snapshot.cash.filter { it.showOnAccountsPage }
        val leftOut = shown.size < snapshot.cash.size
        return format(AssetDistribution.calculate(if (leftOut) snapshot.copy(cash = shown) else snapshot), by, english,
            leftOut = leftOut && by != AiDistributionBy.ASSET_TYPE)
    }

    /** [leftOut]: subaccounts were taken out of [distribution] that the statistics page counts. */
    fun format(distribution: AssetDistribution, by: AiDistributionBy, english: Boolean,
        leftOut: Boolean = false): AiQueryResult {
        val groups = buildList {
            if (by == AiDistributionBy.ALL || by == AiDistributionBy.ACCOUNT)
                add("By account (accounts below zero left out)" to distribution.accounts)
            if (by == AiDistributionBy.ALL || by == AiDistributionBy.ASSET_TYPE)
                add("By asset type (held investments only)" to distribution.assetTypes.map {
                    if (AssetTypeRules.isDefaultName(it.label)) it.copy(label = if (english) "Uncategorized" else AssetTypeRules.DEFAULT_NAME) else it
                })
            if (by == AiDistributionBy.ALL || by == AiDistributionBy.CURRENCY)
                add("By currency (cash, deposits and investments; currencies without a rate left out)" to distribution.currencies)
        }
        var rows = 0
        val header = "Shares of the user's assets today, in percent; amounts are not available.\n" +
            (if (leftOut) "Subaccounts not shown on the Accounts page are left out, so shares may differ from the statistics page.\n" else "")
        val text = groups.joinToString("\n\n", prefix = header + "\n") { (title, all) ->
            val parts = all.filter { it.value.signum() > 0 }.sortedByDescending { it.value }
            val total = parts.fold(BigDecimal.ZERO) { sum, part -> sum + part.value }
            val shown = parts.take(AiRules.QUERY_SUMMARY_ROWS)
            rows += shown.size
            val rest = parts.drop(shown.size)
            title + ":\n" + if (parts.isEmpty()) "none" else (shown.map { "${it.label}: ${share(it.value, total)}" } +
                listOfNotNull(rest.takeIf { it.isNotEmpty() }?.let { "${it.size} more: ${share(it.fold(BigDecimal.ZERO) { s, p -> s + p.value }, total)}" }))
                .joinToString("\n")
        }
        return AiQueryResult(text, rows)
    }

    /** "34.5%", and "<0.1%" for a sliver that would round to nothing, as the statistics page shows it. */
    private fun share(part: BigDecimal, whole: BigDecimal): String {
        val percent = part.multiply(BigDecimal(100)).divide(whole, 1, RoundingMode.HALF_UP)
        return if (percent.signum() == 0) "<0.1%" else percent.toPlainString() + "%"
    }
}
