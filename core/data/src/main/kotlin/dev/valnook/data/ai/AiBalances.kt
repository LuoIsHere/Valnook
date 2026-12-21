package dev.valnook.data.ai

import dev.valnook.domain.ai.AiAccountChoice
import dev.valnook.domain.ai.AiQueryCall
import dev.valnook.domain.ai.AiRules
import dev.valnook.domain.calculation.CreditCycleSummary
import dev.valnook.domain.calculation.CreditLimitCalculator
import dev.valnook.domain.calculation.CreditLimitCard
import dev.valnook.domain.calculation.limitCard
import dev.valnook.domain.fx.FxRateResolver
import dev.valnook.domain.model.AssetSnapshot
import dev.valnook.domain.model.BalanceAccountType
import dev.valnook.domain.model.CashAccount
import dev.valnook.domain.model.Currency
import dev.valnook.domain.model.DomainException
import dev.valnook.domain.model.ErrorCode
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.math.BigDecimal
import java.math.RoundingMode
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.YearMonth
import java.time.temporal.ChronoUnit

/**
 * The tools that look up balances and whether cash covers what falls due, offered only while sending balances is on.
 * Everything in their results is worked out here from the records, as the Accounts page and a credit card's page show
 * it, so the model never adds up or converts anything itself. Only the sub-accounts the request listed appear, and the
 * totals say what they leave out.
 */
object AiBalanceTools {
    const val BALANCES = "query_balances"
    const val CASH_PLAN = "query_cash_plan"
    const val CHANGES = "query_balance_changes"

    val balancesTool: JsonObject = AiQueryTools.tool(BALANCES,
        "Balances of the user's listed accounts now, as the app's Accounts page shows them: each balance and whether " +
            "it counts as available cash; for a credit card what it owes or its credit balance, and its limit: total, " +
            "used and available. Totals by currency and in the base currency come first. Up to " +
            "${AiRules.QUERY_SUMMARY_ROWS} accounts.",
        linkedMapOf(
            "account_ids" to JsonObject(mapOf("type" to JsonPrimitive("array"), "items" to AiQueryTools.prop("integer"),
                "maxItems" to JsonPrimitive(AiRules.QUERY_ACCOUNTS),
                "description" to JsonPrimitive("Only these accounts; all listed accounts when left out"))),
            "on" to AiQueryTools.prop("string", "YYYY-MM-DD, a past day: the balances at its end, without credit " +
                "limits; today when left out"),
            "actual_balance" to AiQueryTools.prop("string", "Only with one account in account_ids: what the user's " +
                "bank shows for it, to compare, e.g. \"3200.00\"; for a credit card what is owed, negative for a credit balance"),
        ), emptyList())

    val changesTool: JsonObject = AiQueryTools.tool(CHANGES,
        "How the balances of the user's listed accounts changed from one day to another, up to " +
            "${AiRules.QUERY_MONTHS} months: start, end, net change, lowest and highest with their days, and what made " +
            "the change: income, expenses, refunds and reimbursements, credit card repayments, transfers, balance edits " +
            "by hand and other changes. Without account_ids, totals by currency only. group_by MONTH gives month-end " +
            "balances and each month's change instead. Never the balance of each day.",
        linkedMapOf(
            "from" to AiQueryTools.prop("string", "YYYY-MM-DD"),
            "to" to AiQueryTools.prop("string", "YYYY-MM-DD, not after today"),
            "account_ids" to JsonObject(mapOf("type" to JsonPrimitive("array"), "items" to AiQueryTools.prop("integer"),
                "maxItems" to JsonPrimitive(AiRules.QUERY_ACCOUNTS),
                "description" to JsonPrimitive("Each of these accounts; totals of all listed accounts when left out"))),
            "group_by" to AiQueryTools.prop("string", null, listOf("NONE", "MONTH")),
        ), listOf("from", "to"))

    val cashPlanTool: JsonObject = AiQueryTools.tool(CASH_PLAN,
        "Whether the user's cash covers what falls due: available cash; what the last credit card statements leave to " +
            "pay by the end of the days asked, past due marked; what the current cycles have spent so far; all that " +
            "cards owe; and what is left after each. Also the monthly average spending and income of the last " +
            "${AiRules.CASH_PLAN_MONTHS} full months, and the expenses still to be paid back. Totals by currency and in " +
            "the base currency.",
        linkedMapOf(
            "days" to AiQueryTools.prop("integer", "How many days ahead, 1-${AiRules.CASH_PLAN_DAYS}; " +
                "${AiRules.CASH_PLAN_DEFAULT_DAYS} when left out"),
            "planned_amount" to AiQueryTools.prop("string", "A planned purchase to take off, e.g. \"5000.00\""),
            "currency" to AiQueryTools.prop("string", "Currency code of planned_amount; the base currency when left out"),
        ), emptyList())

    /**
     * [text], an amount in [currency], in its minor units; null when it is not a plain decimal with at most the
     * currency's decimals. Thousands separators and spaces are ignored.
     */
    fun minor(text: String, currency: Currency): Long? = runCatching {
        BigDecimal(text.replace(",", "").replace(" ", "")).movePointRight(currency.fraction_digits).longValueExact()
    }.getOrNull()
}

/** The results of the balance tools, and what a credit cycle query adds while sending balances is on. */
object AiBalanceText {
    /** [now] to the minute as YYYY-MM-DD HH:mm, as results holding balances give it. */
    fun time(now: LocalDateTime): String =
        "${now.toLocalDate()} ${now.hour.toString().padStart(2, '0')}:${now.minute.toString().padStart(2, '0')}"

    /** The first line of every result that holds balances: when it was worked out, which earlier answers may not say. */
    fun asOf(now: LocalDateTime) = "As of ${time(now)}, from the records in the app."

    /**
     * Balances at the end of [day], a day before today: by sub-account id, null where not known that day; [starts], the
     * first day each one's balance is known; [rate] gives a currency's rate into the base currency on that day.
     */
    class Past(val day: LocalDate, val balances: Map<Long, Long?>, val starts: Map<Long, LocalDate> = emptyMap(),
        val rate: (String) -> BigDecimal?)

    /**
     * Today's balances of the [sent] accounts in [snapshot] (all of them, or [AiQueryCall.accountIds]), with totals by
     * currency and in the base currency first, or with [past] those at the end of a past day, without limits. A shared
     * limit is worked out over every card of its group, shown or not, as the Accounts page does; only its total is given.
     */
    fun balances(call: AiQueryCall, snapshot: AssetSnapshot, sent: List<AiAccountChoice>, now: LocalDateTime,
        past: Past? = null): AiQueryResult {
        val byId = snapshot.cash.associateBy { it.id }
        val listed = sent.mapNotNull { choice -> byId[choice.id]?.let { choice to it } }
        val matching = if (call.accountIds.isEmpty()) listed else listed.filter { (choice, _) -> choice.id in call.accountIds }
        // On a past day each account carries its balance then; one whose records start later has none.
        val unknown = if (past == null) emptyList() else matching.filter { past.balances[it.second.id] == null }
        val asked = if (past == null) matching
            else matching.mapNotNull { (choice, account) -> past.balances[account.id]?.let { choice to account.copy(balance_minor = it) } }
        val lines = mutableListOf(asOf(now), (if (past == null) "Balances now" else "Balances at the end of ${past.day}") +
            ", in each account's own currency" + (if (call.accountIds.isEmpty()) "" else ", accounts ${call.accountIds.joinToString()}") +
            "." + if (past == null) "" else " Worked back from today's balances less later entries, for accounts that still " +
                "exist, with today's settings for available cash; credit limits are not available for past days.")
        val noRecord = unknown.takeIf { it.isNotEmpty() }?.let { list ->
            "No record on ${past?.day}, as their records start later: " +
                list.joinToString { (choice, _) -> "${choice.id} ${choice.name}" + (past?.starts?.get(choice.id)?.let { " (from $it)" } ?: "") } + "."
        }
        if (asked.isEmpty()) return AiQueryResult((lines + (noRecord ?: "No listed accounts match.")).joinToString("\n"), 0)
        lines += if (past == null) totals(asked.map { it.second }, snapshot.settings.baseCurrency,
            FxRateResolver(snapshot.settings, snapshot.fx)::today, "today's rates")
            else totals(asked.map { it.second }, snapshot.settings.baseCurrency, past.rate,
                "the rates of ${past.day} (today's where that day has none)")
        val shown = asked.take(AiRules.QUERY_SUMMARY_ROWS)
        val cards = snapshot.cash.mapNotNull { it.limitCard() }
        val cash = shown.filter { it.second.type == BalanceAccountType.SAVINGS }
        if (cash.isNotEmpty()) {
            lines += "Cash accounts (id name currency | balance | available cash):"
            cash.forEach { (choice, account) ->
                lines += "${choice.id} ${choice.name} ${account.currency.code} | ${amount(account.balance_minor, account.currency)} | " +
                    if (account.includeInAvailableCash) "counts as available cash" else "not counted as available cash"
            }
        }
        val credit = shown.filter { it.second.type == BalanceAccountType.CREDIT }
        if (credit.isNotEmpty()) {
            lines += if (past == null) "Credit cards (id name currency | now | limit):" else "Credit cards (id name currency | then):"
            credit.forEach { (choice, account) ->
                lines += "${choice.id} ${choice.name} ${account.currency.code} | ${owedNow(account)}" +
                    if (past == null) " | ${limit(account, cards, now.toLocalDate().toEpochDay())}" else ""
            }
        }
        if (asked.size > shown.size) lines += "${asked.size - shown.size} more accounts not listed; ask with account_ids for them."
        noRecord?.let(lines::add)
        call.actualBalanceMinor?.let { actual -> asked.singleOrNull()?.second?.let { lines += compared(it, actual) } }
        if (call.accountIds.isEmpty()) leftOut(snapshot, sent)?.let(lines::add)
        return AiQueryResult(lines.joinToString("\n"), shown.size)
    }

    /**
     * The totals of [accounts] by currency, and in [base] at [rate] ([rates] says which); a currency without a rate
     * is named instead. Cash accounts and cards are kept apart: one is money, the other is owed.
     */
    private fun totals(accounts: List<CashAccount>, base: Currency?, rate: (String) -> BigDecimal?, rates: String): List<String> {
        class Sums(var cash: Long = 0, var available: Long = 0, var owed: Long = 0, var creditBalance: Long = 0,
            var anyCash: Boolean = false, var anyCard: Boolean = false)
        val sums = sortedMapOf<String, Sums>()
        accounts.forEach { account ->
            val sum = sums.getOrPut(account.currency.code) { Sums() }
            if (account.type == BalanceAccountType.SAVINGS) {
                sum.anyCash = true
                sum.cash = Math.addExact(sum.cash, account.balance_minor)
                if (account.includeInAvailableCash) sum.available = Math.addExact(sum.available, account.balance_minor)
            } else {
                sum.anyCard = true
                if (account.balance_minor < 0) sum.owed = Math.subtractExact(sum.owed, account.balance_minor)
                else sum.creditBalance = Math.addExact(sum.creditBalance, account.balance_minor)
            }
        }
        val lines = mutableListOf("Totals by currency:")
        sums.forEach { (code, sum) ->
            val currency = Currency.of(code)
            lines += "- $code: " + listOfNotNull(
                if (sum.anyCash) "cash accounts ${amount(sum.cash, currency)}, of which available cash ${amount(sum.available, currency)}" else null,
                if (sum.anyCard) "credit cards owe ${amount(sum.owed, currency)}" +
                    (if (sum.creditBalance > 0) " and hold ${amount(sum.creditBalance, currency)} in credit balances" else "") else null,
            ).joinToString("; ")
        }
        if (base == null) {
            lines += "No base currency is set in the app, so there is no total in one currency."
            return lines
        }
        val missing = sums.keys.filter { rate(it) == null }
        fun inBase(pick: (Sums) -> Long) = toBase(sums.mapValues { pick(it.value) }, base, rate).toPlainString()
        lines += "In ${base.code} at $rates: " + listOfNotNull(
            if (sums.values.any { it.anyCash }) "cash accounts ${inBase { it.cash }}, available cash ${inBase { it.available }}" else null,
            if (sums.values.any { it.anyCard }) "credit cards owe ${inBase { it.owed }}" else null,
        ).joinToString("; ") + "." +
            (if (missing.isEmpty()) "" else " Left out, no exchange rate to ${base.code}: ${missing.joinToString()}.")
        return lines
    }

    private fun owedNow(card: CashAccount) =
        if (card.balance_minor > 0) "credit balance ${amount(card.balance_minor, card.currency)}"
        else "owes ${amount(-card.balance_minor, card.currency)}"

    /** The card's limit as the Accounts page shows it; a limit set up so it cannot be worked out is said to be. */
    private fun limit(card: CashAccount, cards: List<CreditLimitCard>, todayEpochDay: Long): String {
        val summary = try { CreditLimitCalculator.calculateCards(card.id, cards, todayEpochDay) }
            catch (error: DomainException) {
                return if (error.code == ErrorCode.INVALID_CREDIT_LIMIT) "no limit set" else "limit not available"
            }
        fun value(minor: BigDecimal) = minor.movePointLeft(card.currency.fraction_digits).toPlainString()
        return "total ${value(summary.totalLimitMinor)}, used ${value(summary.usedLimitMinor)}, available ${value(summary.availableLimitMinor)}" +
            (if (summary.sharedWithCount > 0) ", shared with ${summary.sharedWithCount} other card(s), used counting the whole group" else "") +
            (if (summary.overLimitMinor.signum() > 0) ", over the limit by ${value(summary.overLimitMinor)}" else "")
    }

    /** The app's record against what the user's bank shows ([actual]); for a card both are what is owed. */
    private fun compared(account: CashAccount, actual: Long): String {
        val card = account.type == BalanceAccountType.CREDIT
        val recorded = if (card) -account.balance_minor else account.balance_minor
        val what = if (card) "owed" else "balance"
        val difference = Math.subtractExact(recorded, actual)
        val gap = when {
            difference == 0L -> "the same"
            difference > 0 -> "${amount(difference, account.currency)} more than the bank's"
            else -> "${amount(-difference, account.currency)} less than the bank's"
        }
        return "Compared with the bank: it shows ${amount(actual, account.currency)} $what; the app records " +
            "${amount(recorded, account.currency)} $what, $gap. Recent bills and balance edits by hand may explain a difference."
    }

    /**
     * What every total leaves out: sub-accounts hidden from the Accounts page, whose names and balances are never
     * sent, and any past the most a request lists. Null when nothing was left out.
     */
    internal fun leftOut(snapshot: AssetSnapshot, sent: List<AiAccountChoice>): String? {
        val ids = sent.map { it.id }.toSet()
        val missing = snapshot.cash.filter { it.id !in ids }
        if (missing.isEmpty()) return null
        val hidden = missing.count { !it.showOnAccountsPage }
        return listOfNotNull(
            if (hidden > 0) "$hidden sub-account(s) not shown on the Accounts page" else null,
            (missing.size - hidden).takeIf { it > 0 }?.let { "$it sub-account(s) beyond those listed in the request" },
        ).joinToString(" and ") + " are left out of these totals, so available cash may differ from what the app shows."
    }

    /**
     * What a credit card owes on its last statement, for the cycle query: [summary] as the card's page works it out
     * (null when its statement settings give no cycles), the card's [balanceMinor] now and [earlierDue], when the
     * statement before the last was due.
     */
    class CardOwed(val summary: CreditCycleSummary?, val balanceMinor: Long, val earlierDue: LocalDate?)

    /**
     * Added to a cycle query's result while sending balances is on: [now] and the cards' [owed], by id, with
     * totals by currency and in the base currency ([base], at [rate] to it; null when no base currency is set).
     */
    class CycleOwed(val now: LocalDateTime, val owed: Map<Long, CardOwed>, val base: Currency?,
        val rate: (String) -> BigDecimal?)

    /** What is left to pay on the last statements of [cards], first in a cycle result; their own lines come later. */
    fun owedTotals(cards: List<CashAccount>, extra: CycleOwed): List<String> {
        val left = sortedMapOf<String, Long>()
        val unknown = sortedMapOf<String, Long>()
        cards.forEach { card ->
            val owed = extra.owed[card.id] ?: return@forEach
            val remaining = owed.summary?.previousRemainingMinor
            if (remaining != null) left[card.currency.code] = Math.addExact(left[card.currency.code] ?: 0, remaining)
            else if (owed.summary == null) unknown[card.currency.code] =
                Math.addExact(unknown[card.currency.code] ?: 0, maxOf(0L, -owed.balanceMinor))
        }
        fun list(sums: Map<String, Long>) = sums.entries.joinToString { (code, minor) -> "$code ${amount(minor, Currency.of(code))}" }
        val lines = mutableListOf<String>()
        if (left.isEmpty()) lines += "Left to pay on the last statements: nothing known."
        else {
            val base = extra.base
            val missing = left.keys.filter { extra.rate(it) == null }
            val inBase = base?.let { toBase(left, it, extra.rate).toPlainString() }
            lines += "Left to pay on the last statements: ${list(left)}" + when {
                base == null -> "; no base currency is set in the app, so there is no total in one currency."
                missing.isEmpty() -> "; in ${base.code} at today's rates $inBase."
                else -> "; in ${base.code} at today's rates $inBase, leaving out ${missing.joinToString()} without a rate."
            }
        }
        if (unknown.isNotEmpty()) lines += "Cards whose statement settings give no cycles owe now: ${list(unknown)}."
        return lines
    }

    /** A card's line for its last statement, after its cycles; also says when the result needs care. */
    fun owedLine(card: CashAccount, owed: CardOwed, today: LocalDate): List<String> {
        val currency = card.currency
        val now = maxOf(0L, -owed.balanceMinor)
        val summary = owed.summary ?: return listOf("- owes ${amount(now, currency)} now")
        val previous = summary.previous
        val owing = summary.previousOwedMinor
            ?: return listOf("- last statement ${previous.statement}: no record, as the card was added after it; " +
                "owes ${amount(now, currency)} now")
        val remaining = requireNotNull(summary.previousRemainingMinor)
        val lines = mutableListOf("- last statement ${previous.statement}: owed ${amount(owing, currency)} at the statement, " +
            "paid ${amount(summary.previousRepaidMinor, currency)} since, left to pay ${amount(remaining, currency)}, " +
            "due ${previous.due} (${days(previous.due, today, remaining > 0)}); current cycle due ${summary.current.due} " +
            "(${days(summary.current.due, today, false)}); owes ${amount(now, currency)} now" +
            (if (owed.balanceMinor > 0) ", with a credit balance of ${amount(owed.balanceMinor, currency)}" else ""))
        if (remaining > now) lines += "- it owes only ${amount(now, currency)} now: balance edits by hand are not counted as repayments"
        owed.earlierDue?.takeIf { it > previous.statement }?.let {
            lines += "- part of what the last statement left owing may be due earlier: the statement before it was due $it"
        }
        return lines
    }

    internal fun days(due: LocalDate, today: LocalDate, owing: Boolean): String {
        val days = ChronoUnit.DAYS.between(today, due)
        return when {
            days > 0 -> "in $days days"
            days == 0L -> "today"
            owing -> "past due by ${-days} days"
            else -> "${-days} days ago"
        }
    }

    internal fun amount(minor: Long, currency: Currency): String = BigDecimal.valueOf(minor, currency.fraction_digits).toPlainString()

    /**
     * [sums] (minor units by currency code) in [base] at [rate], rounded to its digits; currencies without a rate are
     * left out, for the caller to name.
     */
    internal fun toBase(sums: Map<String, Long>, base: Currency, rate: (String) -> BigDecimal?): BigDecimal =
        sums.entries.fold(BigDecimal.ZERO) { total, (code, minor) ->
            val value = rate(code) ?: return@fold total
            total + BigDecimal.valueOf(minor, Currency.of(code).fraction_digits).multiply(value)
        }.setScale(base.fraction_digits, RoundingMode.HALF_UP)
}

/**
 * What is still to be paid back, summed as the Reimbursements page sums it: [count] expenses, [pendingInBase] in the
 * base currency (null when no base currency is set or some currency has no rate), and what is left in each expense's
 * own currency.
 */
class AiReimbursements(val count: Int, val pendingInBase: BigDecimal?, val byCurrency: List<Pair<Currency, Long>>)

/**
 * Spending and income over [months] whole months, [from] to [to], as the statistics page counts them, in the base
 * currency; [partial] when bills without a rate were left out. [recordsFrom]: the first bill's day when it falls after
 * the start of [from], so that month may be incomplete.
 */
class AiMonthlyTotals(val months: Int, val from: YearMonth?, val to: YearMonth?, val expense: BigDecimal,
    val income: BigDecimal, val partial: Boolean, val recordsFrom: LocalDate? = null)

/**
 * The result of a cash plan: whether available cash covers what falls due in the days asked. "Due" is what the last
 * statements left to pay with a due day by then, past due included; what the current cycles spent is listed apart, as
 * it is not on a statement yet. Every total, remainder and conversion is worked out here.
 */
object AiCashPlanText {
    private class Sums {
        var available = 0L
        var due = 0L
        var pastDue = 0L
        var billing = 0L
        var noCycles = 0L
        var debt = 0L
        var anyCash = false
        var anyCard = false
    }

    /**
     * [owed]: the sent cards' last statements by id, as for a cycle query; [monthly] null when it could not be worked
     * out; [reimbursements] null when not available here.
     */
    fun format(call: AiQueryCall, snapshot: AssetSnapshot, sent: List<AiAccountChoice>,
        owed: Map<Long, AiBalanceText.CardOwed>, monthly: AiMonthlyTotals?, reimbursements: AiReimbursements?,
        now: LocalDateTime, recurringSection: String? = null): AiQueryResult {
        val days = call.cashPlanDays ?: AiRules.CASH_PLAN_DEFAULT_DAYS
        val today = now.toLocalDate()
        val end = today.plusDays(days.toLong())
        val base = snapshot.settings.baseCurrency
        val rates = FxRateResolver(snapshot.settings, snapshot.fx)
        val byId = snapshot.cash.associateBy { it.id }
        val sums = sortedMapOf<String, Sums>()
        val cards = mutableListOf<String>()
        sent.mapNotNull { choice -> byId[choice.id]?.let { choice to it } }.forEach { (choice, account) ->
            val sum = sums.getOrPut(account.currency.code) { Sums() }
            if (account.type == BalanceAccountType.SAVINGS) {
                if (account.includeInAvailableCash) {
                    sum.anyCash = true
                    sum.available = Math.addExact(sum.available, account.balance_minor)
                }
                return@forEach
            }
            sum.anyCard = true
            cards += card(choice, account, owed[account.id]?.summary, sum, today, end)
        }
        sums.entries.removeAll { !it.value.anyCash && !it.value.anyCard }
        val lines = mutableListOf(AiBalanceText.asOf(now), "Cash plan for the next $days days, to $end, from the listed " +
            "accounts. Due: what the last statements left to pay with a due day by $end, past due included. Current " +
            "cycles: spent so far and due by $end once on a statement, not part of what is due.")
        if (sums.isEmpty()) return AiQueryResult((lines + "No listed cash accounts or credit cards.").joinToString("\n"), 0)
        lines += "By currency:"
        sums.forEach { (code, sum) -> lines += "- $code: " + currencyLine(sum, Currency.of(code), end) }
        val missing = sums.keys.filter { rates.today(it) == null }
        fun inBase(pick: (Sums) -> Long) = base?.let { AiBalanceText.toBase(sums.mapValues { pick(it.value) }, it, rates::today) }
        val available = inBase { it.available }
        val due = inBase { it.due }
        if (base == null) lines += "No base currency is set in the app, so there is no total in one currency and no monthly average."
        else {
            val debt = requireNotNull(inBase { it.debt })
            lines += "In ${base.code} at today's rates: available cash $available; due $due" +
                past(requireNotNull(inBase { it.pastDue })) + "; after it: ${left(available!! - due!!)}; current cycles " +
                "${inBase { it.billing }}; all that cards owe $debt; after it: ${left(available - debt)}." +
                (if (missing.isEmpty()) "" else " Left out, no exchange rate to ${base.code}: ${missing.joinToString()}.")
        }
        val shown = cards.take(AiRules.QUERY_SUMMARY_ROWS)
        if (shown.isNotEmpty()) {
            lines += "Credit cards (id name currency | last statement | current cycle | now):"
            lines += shown
            if (cards.size > shown.size) lines += "${cards.size - shown.size} more cards not listed; they are in the totals."
        }
        call.plannedMinor?.let { planned -> lines += planned(planned, Currency.of(requireNotNull(call.plannedCurrency)),
            sums, base, rates::today, available, due) }
        if (base != null) lines += monthly(monthly, base, available)
        lines += reimbursed(reimbursements, base, available, due)
        recurringSection?.let(lines::add)
        AiBalanceText.leftOut(snapshot, sent)?.let(lines::add)
        return AiQueryResult(lines.joinToString("\n"), sums.size + shown.size)
    }

    /** A card's line, adding what it owes into [sum]. */
    private fun card(choice: AiAccountChoice, account: CashAccount, summary: CreditCycleSummary?, sum: Sums,
        today: LocalDate, end: LocalDate): String {
        val currency = account.currency
        val owing = maxOf(0L, -account.balance_minor)
        sum.debt = Math.addExact(sum.debt, owing)
        fun amount(minor: Long) = AiBalanceText.amount(minor, currency)
        val parts = if (summary == null) {
            sum.noCycles = Math.addExact(sum.noCycles, owing)
            listOf("its statement settings give no cycles", "-")
        } else {
            val previous = summary.previous
            val remaining = summary.previousRemainingMinor
            val last = when {
                remaining == null -> "statement ${previous.statement}: no record, as the card was added after it"
                remaining == 0L -> "statement ${previous.statement}: nothing left to pay"
                else -> {
                    if (previous.due <= end) sum.due = Math.addExact(sum.due, remaining)
                    if (previous.due < today) sum.pastDue = Math.addExact(sum.pastDue, remaining)
                    "statement ${previous.statement}: ${amount(remaining)} left to pay, due ${previous.due} " +
                        "(${AiBalanceText.days(previous.due, today, true)})" + if (previous.due > end) ", after these days" else ""
                }
            }
            val current = summary.current
            val spent = maxOf(0L, summary.currentTotals.netSpentMinor)
            if (spent > 0 && current.due <= end) sum.billing = Math.addExact(sum.billing, spent)
            listOf(last, "${amount(spent)} spent so far, statement ${current.statement}, due ${current.due}" +
                if (current.due > end) ", after these days" else "")
        }
        val credit = if (account.balance_minor > 0) ", with a credit balance of ${amount(account.balance_minor)}" else ""
        return "${choice.id} ${choice.name} ${currency.code} | ${parts[0]} | ${parts[1]} | owes ${amount(owing)}$credit"
    }

    private fun currencyLine(sum: Sums, currency: Currency, end: LocalDate): String {
        fun amount(minor: Long) = AiBalanceText.amount(minor, currency)
        if (!sum.anyCard) return "available cash ${amount(sum.available)}"
        return "available cash ${amount(sum.available)}; due ${amount(sum.due)}" + past(BigDecimal.valueOf(sum.pastDue, currency.fraction_digits)) +
            "; after it: ${left(BigDecimal.valueOf(Math.subtractExact(sum.available, sum.due), currency.fraction_digits))}" +
            "; current cycles ${amount(sum.billing)}; all that cards owe ${amount(sum.debt)}" +
            (if (sum.noCycles > 0) " (${amount(sum.noCycles)} of it on cards whose statement settings give no cycles)" else "") +
            "; after it: ${left(BigDecimal.valueOf(Math.subtractExact(sum.available, sum.debt), currency.fraction_digits))}"
    }

    /** A planned purchase taken off available cash, and then what is due: in the base currency when it converts. */
    private fun planned(planned: Long, currency: Currency, sums: Map<String, Sums>, base: Currency?,
        rate: (String) -> BigDecimal?, available: BigDecimal?, due: BigDecimal?): String {
        val value = BigDecimal.valueOf(planned, currency.fraction_digits)
        val toBase = base?.let { rate(currency.code) }
        if (base != null && toBase != null && available != null && due != null) {
            val inBase = value.multiply(toBase).setScale(base.fraction_digits, RoundingMode.HALF_UP)
            val after = available - inBase
            return "Planned spending ${value.toPlainString()} ${currency.code}" +
                (if (currency != base) " (${inBase.toPlainString()} ${base.code} at today's rate)" else "") +
                ": after it, available cash: ${left(after, base.code)}; after it and what is due: ${left(after - due, base.code)}."
        }
        val why = if (base == null) "no base currency is set" else "${currency.code} has no exchange rate to ${base.code}"
        val sum = sums[currency.code]
        val after = BigDecimal.valueOf(sum?.available ?: 0L, currency.fraction_digits) - value
        return "Planned spending ${value.toPlainString()} ${currency.code}, set against ${currency.code} amounts only, " +
            "as $why: after it, available cash: ${left(after, currency.code)}; after it and what is due: " +
            "${left(after - BigDecimal.valueOf(sum?.due ?: 0L, currency.fraction_digits), currency.code)}."
    }

    private fun monthly(monthly: AiMonthlyTotals?, base: Currency, available: BigDecimal?): List<String> {
        if (monthly == null) return listOf("Monthly averages are not available here.")
        if (monthly.months == 0) return listOf("No full month of bills yet, so there is no monthly average.")
        val months = BigDecimal.valueOf(monthly.months.toLong())
        val expense = monthly.expense.divide(months, base.fraction_digits, RoundingMode.HALF_UP)
        val income = monthly.income.divide(months, base.fraction_digits, RoundingMode.HALF_UP)
        val range = if (monthly.from == monthly.to) "${monthly.from}" else "${monthly.from} to ${monthly.to}"
        val lines = mutableListOf("Monthly average over ${monthly.months} full month(s), $range, as the statistics page " +
            "counts: spending ${expense.toPlainString()}, income ${income.toPlainString()} ${base.code}" +
            (if (monthly.months < AiRules.CASH_PLAN_MONTHS) "; the records cover fewer than ${AiRules.CASH_PLAN_MONTHS} full months" else "") +
            (if (monthly.partial) "; bills without an exchange rate are left out" else "") + ".")
        monthly.recordsFrom?.let { lines += "Records start on $it, so ${monthly.from} may be incomplete." }
        if (available != null && expense.signum() > 0 && available.signum() > 0) {
            lines += "Available cash covers about ${available.divide(expense, 1, RoundingMode.DOWN).toPlainString()} " +
                "months of that spending."
        }
        return lines
    }

    private fun reimbursed(reimbursements: AiReimbursements?, base: Currency?, available: BigDecimal?,
        due: BigDecimal?): String {
        if (reimbursements == null) return "Expenses to be paid back are not available here."
        if (reimbursements.count == 0) return "No expenses are waiting to be paid back."
        val pending = reimbursements.pendingInBase
        if (base != null && pending != null && available != null && due != null) {
            return "To be paid back: ${reimbursements.count} expense(s), ${pending.toPlainString()} ${base.code}, as the " +
                "Reimbursements page counts; after what is due, counting them: ${left(available - due + pending, base.code)}."
        }
        return "To be paid back: ${reimbursements.count} expense(s): " + reimbursements.byCurrency.joinToString(" + ") {
            (currency, minor) -> "${AiBalanceText.amount(minor, currency)} ${currency.code}" } + "."
    }

    private fun past(value: BigDecimal) = if (value.signum() > 0) " (past due ${value.toPlainString()})" else ""

    /** What is left, or how much is short, in [code] when given. */
    private fun left(value: BigDecimal, code: String? = null): String {
        val text = value.abs().toPlainString() + (code?.let { " $it" } ?: "")
        return if (value.signum() < 0) "short by $text" else "$text left"
    }
}
