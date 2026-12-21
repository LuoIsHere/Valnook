package dev.valnook.data.ai

import dev.valnook.domain.ai.AiAccountChoice
import dev.valnook.domain.ai.AiQueryCall
import dev.valnook.domain.fx.FxRateResolver
import dev.valnook.domain.model.AssetSnapshot
import dev.valnook.domain.model.BillType
import dev.valnook.domain.model.Currency
import dev.valnook.domain.model.RecurringBill
import dev.valnook.domain.model.RecurringSchedule
import dev.valnook.domain.model.RecurringState
import dev.valnook.domain.model.RepeatRule
import dev.valnook.domain.model.RepeatUnit
import kotlinx.serialization.json.JsonObject
import java.math.BigDecimal
import java.math.RoundingMode
import java.time.LocalDate

/** Tool definition for querying recurring bills and upcoming due items without notes or tags. */
object AiRecurringTools {
    const val RECURRING = "query_recurring"
    const val MAX_DAYS = 90
    const val MAX_ROWS = 60

    val recurringTool: JsonObject = AiQueryTools.tool(
        RECURRING,
        "List the user's recurring bills (subscriptions, rent, salary, installments), or with days, each bill due " +
            "within the next days with expense and income totals (credit card spending totaled separately). " +
            "Gives no notes or tags. Up to $MAX_ROWS rows.",
        linkedMapOf(
            "days" to AiQueryTools.prop("integer", "1-$MAX_DAYS: list upcoming occurrences due in the next days"),
            "include_stopped" to AiQueryTools.prop("boolean", "Include paused and ended recurring bills (default false)"),
        ),
        emptyList(),
    )
}

/** Formatting helpers for recurring bill AI query results and cash-plan summaries. */
object AiRecurringText {
    fun format(
        call: AiQueryCall,
        items: List<RecurringBill>,
        snapshot: AssetSnapshot,
        sent: List<AiAccountChoice>,
        today: LocalDate,
    ): AiQueryResult {
        val base = snapshot.settings.baseCurrency
        val rates = FxRateResolver(snapshot.settings, snapshot.fx)
        val sentIds = sent.map { it.id }.toSet()
        val cardIds = sent.filter { it.credit }.map { it.id }.toSet()
        val days = call.recurringDays
        if (days != null) return formatUpcoming(items, days, base, rates::today, sentIds, cardIds, today)
        return formatTemplates(items, call.recurringIncludeStopped, base, rates::today, sentIds)
    }

    private fun formatTemplates(
        items: List<RecurringBill>,
        includeStopped: Boolean,
        base: Currency?,
        rate: (String) -> BigDecimal?,
        sentIds: Set<Long>,
    ): AiQueryResult {
        val selected = if (includeStopped) items else items.filter { it.state == RecurringState.ACTIVE }
        if (selected.isEmpty()) {
            val scope = if (includeStopped) "No recurring bills." else "No active recurring bills."
            return AiQueryResult(scope, 0)
        }
        val active = items.filter { it.state == RecurringState.ACTIVE }
        val lines = mutableListOf(
            "Recurring bills" + (if (includeStopped) " (including paused and ended)" else " (active only)") +
                ". Monthly totals cover active expenses and income only, excluding transfers.",
        )
        lines += monthlyTotalsLine(active, base, rate)
        val shown = selected.sortedWith(
            compareBy<RecurringBill> { it.state.ordinal }.thenBy { it.nextDueEpochDay ?: Long.MAX_VALUE }.thenBy { it.name },
        ).take(AiRecurringTools.MAX_ROWS)
        lines += "id | name | state | type | amount | account id | category id | repeat | next | end:"
        shown.forEach { item ->
            val acc = when (val id = item.cashAccountId) {
                null -> "none"
                in sentIds -> id.toString()
                else -> "other"
            }
            val cat = listOfNotNull(item.categoryId, item.subCategoryId).joinToString("/").ifEmpty { "-" }
            val next = item.nextDueEpochDay?.let { LocalDate.ofEpochDay(it).toString() } ?: "-"
            val end = endText(item.rule)
            val amt = "${AiBalanceText.amount(item.amountMinor, item.currency)} ${item.currency.code}"
            val stateText = item.pauseReason?.let { "${item.state.name}($it)" } ?: item.state.name
            lines += "${item.id} | ${item.name} | $stateText | ${item.type.name} | $amt | $acc | $cat | " +
                "${ruleText(item.rule)} | $next | $end"
        }
        if (selected.size > shown.size) {
            lines += "${selected.size - shown.size} more recurring bills not shown."
        }
        return AiQueryResult(lines.joinToString("\n"), shown.size)
    }

    private fun formatUpcoming(
        items: List<RecurringBill>,
        days: Int,
        base: Currency?,
        rate: (String) -> BigDecimal?,
        sentIds: Set<Long>,
        cardIds: Set<Long>,
        today: LocalDate,
    ): AiQueryResult {
        val from = today.toEpochDay()
        val end = today.plusDays(days.toLong())
        val to = end.toEpochDay()
        val rows = collectUpcoming(items, from, to, cardIds)
        val lines = mutableListOf(
            "Recurring bills due in the next $days days ($today to $end), active items only.",
        )
        if (rows.all.isEmpty()) {
            lines += "None due."
            return AiQueryResult(lines.joinToString("\n"), 0)
        }
        lines += upcomingTotalsLine(rows, base, rate)
        val shown = rows.all.take(AiRecurringTools.MAX_ROWS)
        lines += "date | name | type | amount | account id:"
        shown.forEach { (day, item) ->
            val acc = when (val id = item.cashAccountId) {
                null -> "none"
                in sentIds -> id.toString()
                else -> "other"
            }
            val tag = if (item.cashAccountId in cardIds && item.type == BillType.EXPENSE) " (credit card)" else ""
            val amt = "${AiBalanceText.amount(item.amountMinor, item.currency)} ${item.currency.code}"
            lines += "${LocalDate.ofEpochDay(day)} | ${item.name} | ${item.type.name} | $amt | $acc$tag"
        }
        if (rows.all.size > shown.size) {
            lines += "${rows.all.size - shown.size} more upcoming occurrences not shown; totals include all of them."
        }
        return AiQueryResult(lines.joinToString("\n"), shown.size)
    }

    /** Section appended to `query_cash_plan` when recurring bills exist. */
    fun cashPlanSection(
        items: List<RecurringBill>,
        days: Int,
        base: Currency?,
        rate: (String) -> BigDecimal?,
        cardIds: Set<Long>,
        today: LocalDate,
    ): String? {
        val from = today.toEpochDay()
        val to = today.plusDays(days.toLong()).toEpochDay()
        val rows = collectUpcoming(items, from, to, cardIds)
        if (rows.all.isEmpty()) return null
        return "Recurring bills due within $days days (active only; credit card spending adds to future debt " +
            "instead of reducing cash now): " + upcomingTotalsBody(rows, base, rate)
    }

    private class UpcomingRows(
        val all: List<Pair<Long, RecurringBill>>,
        val expense: Map<String, Long>,
        val cardExpense: Map<String, Long>,
        val income: Map<String, Long>,
    )

    private fun collectUpcoming(
        items: List<RecurringBill>,
        fromDay: Long,
        toDay: Long,
        cardIds: Set<Long>,
    ): UpcomingRows {
        val all = mutableListOf<Pair<Long, RecurringBill>>()
        val expense = sortedMapOf<String, Long>()
        val cardExpense = sortedMapOf<String, Long>()
        val income = sortedMapOf<String, Long>()
        items.filter { it.state == RecurringState.ACTIVE && it.nextDueEpochDay != null }.forEach { item ->
            val occurrences = RecurringSchedule.occurrencesInRange(
                rule = item.rule,
                startIndex = item.nextIndex,
                fromEpochDay = fromDay,
                toEpochDay = toDay,
            )
            occurrences.forEach { occ ->
                all += occ.epochDay to item
                val code = item.currency.code
                when (item.type) {
                    BillType.EXPENSE -> {
                        if (item.cashAccountId in cardIds) {
                            cardExpense[code] = Math.addExact(cardExpense[code] ?: 0L, item.amountMinor)
                        } else {
                            expense[code] = Math.addExact(expense[code] ?: 0L, item.amountMinor)
                        }
                    }
                    BillType.INCOME -> income[code] = Math.addExact(income[code] ?: 0L, item.amountMinor)
                    else -> Unit
                }
            }
        }
        all.sortWith(compareBy<Pair<Long, RecurringBill>> { it.first }.thenBy { it.second.name })
        return UpcomingRows(all, expense, cardExpense, income)
    }

    private fun monthlyTotalsLine(
        active: List<RecurringBill>,
        base: Currency?,
        rate: (String) -> BigDecimal?,
    ): String {
        var exp = BigDecimal.ZERO
        var inc = BigDecimal.ZERO
        val missing = sortedSetOf<String>()
        if (base == null) return "Per-month totals: no base currency is set."
        active.forEach { item ->
            if (item.type != BillType.EXPENSE && item.type != BillType.INCOME) return@forEach
            val r = rate(item.currency.code)
            if (r == null) {
                missing += item.currency.code
                return@forEach
            }
            val (num, den) = RecurringSchedule.monthlyRatio(item.rule)
            val monthly = BigDecimal.valueOf(item.amountMinor, item.currency.fraction_digits)
                .multiply(r)
                .multiply(BigDecimal.valueOf(num))
                .divide(BigDecimal.valueOf(den), base.fraction_digits + 6, RoundingMode.HALF_UP)
            if (item.type == BillType.EXPENSE) exp += monthly else inc += monthly
        }
        val expText = exp.setScale(base.fraction_digits, RoundingMode.HALF_UP).toPlainString()
        val incText = inc.setScale(base.fraction_digits, RoundingMode.HALF_UP).toPlainString()
        val suffix = if (missing.isEmpty()) "" else " (left out, no rate to ${base.code}: ${missing.joinToString()})"
        return "Per-month totals in ${base.code} at today's rates: expenses $expText, income $incText$suffix."
    }

    private fun upcomingTotalsLine(rows: UpcomingRows, base: Currency?, rate: (String) -> BigDecimal?): String =
        "Totals: " + upcomingTotalsBody(rows, base, rate)

    private fun upcomingTotalsBody(rows: UpcomingRows, base: Currency?, rate: (String) -> BigDecimal?): String {
        val codes = (rows.expense.keys + rows.cardExpense.keys + rows.income.keys).toSortedSet()
        if (codes.isEmpty()) return "transfers only."
        if (base == null) {
            return "by currency — expenses ${formatByCurrency(rows.expense)}, " +
                "credit card expenses ${formatByCurrency(rows.cardExpense)}, income ${formatByCurrency(rows.income)}."
        }
        val missing = codes.filter { rate(it) == null }
        val expBase = AiBalanceText.toBase(rows.expense, base, rate).toPlainString()
        val cardBase = AiBalanceText.toBase(rows.cardExpense, base, rate).toPlainString()
        val incBase = AiBalanceText.toBase(rows.income, base, rate).toPlainString()
        val suffix = if (missing.isEmpty()) "" else " Left out, no rate to ${base.code}: ${missing.joinToString()}."
        return "in ${base.code} at today's rates: non-card expenses $expBase, credit card expenses $cardBase, " +
            "income $incBase.$suffix"
    }

    private fun formatByCurrency(sums: Map<String, Long>): String =
        if (sums.isEmpty()) "0"
        else sums.entries.joinToString(" + ") { (code, minor) ->
            "${AiBalanceText.amount(minor, Currency.of(code))} $code"
        }

    internal fun ruleText(rule: RepeatRule): String {
        val anchor = LocalDate.ofEpochDay(rule.anchorEpochDay)
        val unit = when (rule.unit) {
            RepeatUnit.DAY -> if (rule.every == 1) "daily" else "every ${rule.every} days"
            RepeatUnit.WEEK -> if (rule.every == 1) "weekly" else "every ${rule.every} weeks"
            RepeatUnit.MONTH -> {
                val base = if (rule.every == 1) "monthly" else "every ${rule.every} months"
                if (rule.monthEnd) "$base (last day)" else "$base (day ${anchor.dayOfMonth})"
            }
            RepeatUnit.YEAR -> {
                val base = if (rule.every == 1) "yearly" else "every ${rule.every} years"
                if (rule.monthEnd) "$base (${anchor.monthValue} last day)" else "$base (${anchor.monthValue}-${anchor.dayOfMonth})"
            }
        }
        return unit
    }

    private fun endText(rule: RepeatRule): String = when {
        rule.endEpochDay != null -> "until ${LocalDate.ofEpochDay(rule.endEpochDay!!)}"
        rule.endCount != null -> "${rule.endCount} times"
        else -> "never"
    }
}
