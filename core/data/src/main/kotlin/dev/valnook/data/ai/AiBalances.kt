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
import java.time.temporal.ChronoUnit

/**
 * The tool that looks up balances, offered only while sending balances is on. Everything in its results is worked out
 * here from the records, as the Accounts page and a credit card's page show it, so the model never adds up or
 * converts anything itself. Only the sub-accounts the request listed appear, and the totals say what they leave out.
 */
object AiBalanceTools {
    const val BALANCES = "query_balances"

    val balancesTool: JsonObject = AiQueryTools.tool(BALANCES,
        "Balances of the user's listed accounts now, as the app's Accounts page shows them: each balance and whether " +
            "it counts as available cash; for a credit card what it owes or its credit balance, and its limit: total, " +
            "used and available. Totals by currency and in the base currency come first. Up to " +
            "${AiRules.QUERY_SUMMARY_ROWS} accounts.",
        linkedMapOf(
            "account_ids" to JsonObject(mapOf("type" to JsonPrimitive("array"), "items" to AiQueryTools.prop("integer"),
                "maxItems" to JsonPrimitive(AiRules.QUERY_ACCOUNTS),
                "description" to JsonPrimitive("Only these accounts; all listed accounts when left out"))),
            "actual_balance" to AiQueryTools.prop("string", "Only with one account in account_ids: what the user's " +
                "bank shows for it, to compare, e.g. \"3200.00\"; for a credit card what is owed, negative for a credit balance"),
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
     * Today's balances of the [sent] accounts in [snapshot] (all of them, or [AiQueryCall.accountIds]), with totals by
     * currency and in the base currency first. A shared limit is worked out over every card of its group, shown or not,
     * as the Accounts page does; only its total is given.
     */
    fun balances(call: AiQueryCall, snapshot: AssetSnapshot, sent: List<AiAccountChoice>, now: LocalDateTime): AiQueryResult {
        val byId = snapshot.cash.associateBy { it.id }
        val listed = sent.mapNotNull { choice -> byId[choice.id]?.let { choice to it } }
        val asked = if (call.accountIds.isEmpty()) listed else listed.filter { (choice, _) -> choice.id in call.accountIds }
        val lines = mutableListOf(asOf(now), "Balances now, in each account's own currency" +
            (if (call.accountIds.isEmpty()) "" else ", accounts ${call.accountIds.joinToString()}") + ".")
        if (asked.isEmpty()) return AiQueryResult((lines + "No listed accounts match.").joinToString("\n"), 0)
        lines += totals(asked.map { it.second }, snapshot)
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
            lines += "Credit cards (id name currency | now | limit):"
            credit.forEach { (choice, account) ->
                lines += "${choice.id} ${choice.name} ${account.currency.code} | ${owedNow(account)} | ${limit(account, cards)}"
            }
        }
        if (asked.size > shown.size) lines += "${asked.size - shown.size} more accounts not listed; ask with account_ids for them."
        call.actualBalanceMinor?.let { actual -> asked.singleOrNull()?.second?.let { lines += compared(it, actual) } }
        if (call.accountIds.isEmpty()) leftOut(snapshot, sent)?.let(lines::add)
        return AiQueryResult(lines.joinToString("\n"), shown.size)
    }

    /**
     * The totals of [accounts] by currency, and in the base currency at today's rates; a currency without a rate is
     * named instead. Cash accounts and cards are kept apart: one is money, the other is owed.
     */
    private fun totals(accounts: List<CashAccount>, snapshot: AssetSnapshot): List<String> {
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
        val base = snapshot.settings.baseCurrency
        if (base == null) {
            lines += "No base currency is set in the app, so there is no total in one currency."
            return lines
        }
        val rates = FxRateResolver(snapshot.settings, snapshot.fx)
        val missing = sums.keys.filter { rates.today(it) == null }
        fun inBase(pick: (Sums) -> Long) = sums.entries.filter { it.key !in missing }.fold(BigDecimal.ZERO) { total, (code, sum) ->
            total + BigDecimal.valueOf(pick(sum), Currency.of(code).fraction_digits).multiply(requireNotNull(rates.today(code)))
        }.setScale(base.fraction_digits, RoundingMode.HALF_UP).toPlainString()
        lines += "In ${base.code} at today's rates: " + listOfNotNull(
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
    private fun limit(card: CashAccount, cards: List<CreditLimitCard>): String {
        val summary = try { CreditLimitCalculator.calculateCards(card.id, cards) }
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
    private fun leftOut(snapshot: AssetSnapshot, sent: List<AiAccountChoice>): String? {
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
            val inBase = base?.let { currency ->
                left.entries.filter { it.key !in missing }.fold(BigDecimal.ZERO) { total, (code, minor) ->
                    total + BigDecimal.valueOf(minor, Currency.of(code).fraction_digits).multiply(requireNotNull(extra.rate(code)))
                }.setScale(currency.fraction_digits, RoundingMode.HALF_UP).toPlainString()
            }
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

    private fun days(due: LocalDate, today: LocalDate, owing: Boolean): String {
        val days = ChronoUnit.DAYS.between(today, due)
        return when {
            days > 0 -> "in $days days"
            days == 0L -> "today"
            owing -> "past due by ${-days} days"
            else -> "${-days} days ago"
        }
    }

    private fun amount(minor: Long, currency: Currency) = BigDecimal.valueOf(minor, currency.fraction_digits).toPlainString()
}
