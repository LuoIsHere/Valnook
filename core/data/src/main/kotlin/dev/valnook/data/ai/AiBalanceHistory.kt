package dev.valnook.data.ai

import androidx.room.withTransaction
import dev.valnook.data.database.ValnookDatabase
import dev.valnook.data.repository.RoomOverview
import dev.valnook.domain.ai.AiAccountChoice
import dev.valnook.domain.ai.AiQueryCall
import dev.valnook.domain.ai.AiQueryGroup
import dev.valnook.domain.ai.AiRules
import dev.valnook.domain.calculation.CreditCycle
import dev.valnook.domain.model.AssetSnapshot
import dev.valnook.domain.model.BalanceAccountType
import dev.valnook.domain.model.CashAccount
import dev.valnook.domain.model.Currency
import java.math.BigDecimal
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.YearMonth
import java.time.ZoneId

/** What moved a balance, as a balance change query groups it. */
enum class AiChangeKind(val label: String) {
    INCOME("income"),
    EXPENSE("expenses"),
    REFUNDS("refunds and reimbursements"),
    CARD_REPAYMENT("credit card repayments"),
    TRANSFER_OUT("other transfers out"),
    TRANSFER_IN("transfers in"),
    MANUAL("balance edits by hand"),
    OTHER("other changes");

    companion object {
        /**
         * An entry's kind from its [source] and, for a bill, its [billType]: a transfer into a credit card is a
         * repayment on both sides; deposits, investments and bills since removed are other changes.
         */
        fun of(source: String, billType: String?, toCard: Boolean, deltaMinor: Long): AiChangeKind = when (source) {
            "CASH_SET" -> MANUAL
            "BILL", "BILL_TRANSFER_IN" -> when (billType) {
                "EXPENSE" -> EXPENSE
                "INCOME" -> INCOME
                "REFUND", "REIMBURSEMENT" -> REFUNDS
                "TRANSFER" -> when {
                    toCard -> CARD_REPAYMENT
                    deltaMinor < 0 -> TRANSFER_OUT
                    else -> TRANSFER_IN
                }
                else -> OTHER
            }
            else -> OTHER
        }
    }
}

/**
 * One ledger entry as past balances are worked back from it. [spentSide]: made by a bill as the side money left from
 * ("BILL"), which is what a credit card's cycle counts as spent; [bill]: made by a bill at all.
 */
class AiHistoryEntry(val accountId: Long, val atMs: Long, val deltaMinor: Long, val kind: AiChangeKind,
    val bill: Boolean = kind != AiChangeKind.MANUAL && kind != AiChangeKind.OTHER, val spentSide: Boolean = bill && deltaMinor < 0)

/**
 * A sub-account's balance now, and from when its past balances are known: the later of when it was added and the
 * statistics baseline, as the balance chart has it. Before that, working back from today gives no real balance.
 */
class AiHistoryAccount(val account: CashAccount, val knownFromMs: Long, val createdAtMs: Long = knownFromMs)

/**
 * What past balances are worked back from, read in one transaction so a bill saved meanwhile cannot leave the
 * balances and the entries out of step: today's [snapshot], the [accounts] asked for, and either every entry of them
 * from a moment on ([entries]) or what those add up to by account ([sums]).
 */
class AiHistoryData(val snapshot: AssetSnapshot, val accounts: List<AiHistoryAccount>,
    val entries: List<AiHistoryEntry> = emptyList(), val sums: Map<Long, Long> = emptyMap())

interface AiHistorySource {
    /** Every entry of [ids] from [startMs] on, oldest first. */
    suspend fun entries(ids: List<Long>, startMs: Long): AiHistoryData

    /** What the entries of each of [ids] from [timeMs] on add up to. */
    suspend fun sumsFrom(ids: List<Long>, timeMs: Long): AiHistoryData
}

/** [AiHistorySource] on the app's database; [clock] stands in for a statistics baseline not set yet, as the chart does. */
class RoomAiHistory(private val db: ValnookDatabase, private val clock: Clock) : AiHistorySource {
    override suspend fun entries(ids: List<Long>, startMs: Long) = read(ids) { data ->
        val rows = if (ids.isEmpty()) emptyList() else db.cash().historyEntries(ids, startMs)
        AiHistoryData(data.snapshot, data.accounts, rows.map {
            val kind = AiChangeKind.of(it.source, it.billType, it.toCard, it.delta)
            val bill = it.billType != null && (it.source == "BILL" || it.source == "BILL_TRANSFER_IN")
            AiHistoryEntry(it.cashId, it.occurredAt, it.delta, kind, bill, bill && it.source == "BILL" && it.delta < 0)
        })
    }

    override suspend fun sumsFrom(ids: List<Long>, timeMs: Long) = read(ids) { data ->
        AiHistoryData(data.snapshot, data.accounts,
            sums = if (ids.isEmpty()) emptyMap() else db.cash().historySumsFrom(ids, timeMs).associate { it.cashId to it.total })
    }

    private suspend fun read(ids: List<Long>, rest: suspend (AiHistoryData) -> AiHistoryData) = db.withTransaction {
        val snapshot = RoomOverview(db).snapshot()
        val starts = if (ids.isEmpty()) emptyList() else db.cash().historyStarts(ids)
        val byId = snapshot.cash.associateBy { it.id }
        val now = clock.millis()
        rest(AiHistoryData(snapshot, starts.mapNotNull { row ->
            byId[row.cashId]?.let { AiHistoryAccount(it, maxOf(row.createdAt, row.baseline ?: now), row.createdAt) }
        }))
    }
}

/**
 * Past balances worked back the way the app works them out everywhere: the balance at the end of a day is today's
 * balance less every entry from the next day on, including entries dated after today, so a past day never counts
 * them. Today's balance is the app's own, with them. Day boundaries are in [zone]. Nothing here reads the database.
 */
object AiBalanceHistory {
    fun startOf(day: LocalDate, zone: ZoneId): Long = day.atStartOfDay(zone).toInstant().toEpochMilli()

    fun dayOf(ms: Long, zone: ZoneId): LocalDate = Instant.ofEpochMilli(ms).atZone(zone).toLocalDate()

    /** Whether [account]'s balance at the end of [day] is known. */
    fun known(account: AiHistoryAccount, day: LocalDate, zone: ZoneId): Boolean = account.knownFromMs < startOf(day.plusDays(1), zone)

    /** The balance at the end of [day], before today: today's less [later], what the entries from the next day on add up to. */
    fun balanceOn(account: AiHistoryAccount, later: Long, day: LocalDate, zone: ZoneId): Long? =
        if (known(account, day, zone)) Math.subtractExact(account.account.balance_minor, later) else null

    /**
     * The day before [from] and each day from [from] to [to] ([to] no later than [today]), with where each ends, worked
     * out once for every account of a query.
     */
    class Days(from: LocalDate, to: LocalDate, today: LocalDate, zone: ZoneId) {
        val dates: List<LocalDate> = generateSequence(from.minusDays(1)) { it.plusDays(1) }.takeWhile { it <= to }.toList()
        val startMs = startOf(from, zone)
        val tomorrowMs = startOf(today.plusDays(1), zone)
        /** The start of the day after each date: a balance is known on a date when its records start before it. */
        val ends = LongArray(dates.size) { startOf(dates[it].plusDays(1), zone) }
        /** The entries before this count in each date's balance; from [today] on, all of them. */
        val cuts = LongArray(dates.size) { if (dates[it] >= today) Long.MAX_VALUE else ends[it] }
    }

    /**
     * [account]'s balance at the end of the day before [from] and of each day from [from] to [to] (null where not
     * known); [entries] must hold all of its entries from the start of [from] on, oldest first. A day from [today]
     * on has today's balance.
     */
    fun daily(account: AiHistoryAccount, entries: List<AiHistoryEntry>, from: LocalDate, to: LocalDate, today: LocalDate,
        zone: ZoneId): List<Pair<LocalDate, Long?>> =
        daily(account, entries.filter { it.accountId == account.account.id }, Days(from, to, today, zone))

    /** As above over [days], with [own] holding [account]'s entries alone, oldest first. */
    fun daily(account: AiHistoryAccount, own: List<AiHistoryEntry>, days: Days): List<Pair<LocalDate, Long?>> {
        val inRange = own.filter { it.atMs >= days.startMs }
        var balance = inRange.fold(account.account.balance_minor) { total, entry -> Math.subtractExact(total, entry.deltaMinor) }
        var index = 0
        return days.dates.mapIndexed { i, day ->
            while (index < inRange.size && inRange[index].atMs < days.cuts[i]) balance = Math.addExact(balance, inRange[index++].deltaMinor)
            day to balance.takeIf { account.knownFromMs < days.ends[i] }
        }
    }

    /**
     * How one account's balance went from the end of [startDay] to the end of [endDay]: from the day before the range,
     * or from the end of the day its records start when that falls inside ([added]). [byKind] adds up to [end] less
     * [start]; [future] is the part of [end] from entries dated after today. [daily] is the balance of each day as
     * [daily] gives it.
     */
    class Span(val account: AiHistoryAccount, val startDay: LocalDate, val endDay: LocalDate, val start: Long, val end: Long,
        val added: Boolean, val lowest: Pair<LocalDate, Long>, val highest: Pair<LocalDate, Long>,
        val byKind: Map<AiChangeKind, Long>, val manualCount: Int, val manualLatest: LocalDate?, val future: Long,
        val daily: List<Pair<LocalDate, Long?>>)

    /** [account] over [from] to [to]; null when nothing is known by the end of [to]. */
    fun span(account: AiHistoryAccount, entries: List<AiHistoryEntry>, from: LocalDate, to: LocalDate, today: LocalDate,
        zone: ZoneId): Span? = span(account, entries.filter { it.accountId == account.account.id }, Days(from, to, today, zone), zone)

    /** As above over [days], with [own] holding [account]'s entries alone, oldest first. */
    fun span(account: AiHistoryAccount, own: List<AiHistoryEntry>, days: Days, zone: ZoneId): Span? {
        if (account.knownFromMs >= days.ends.last()) return null
        val daily = daily(account, own, days)
        val added = daily.first().second == null
        val firstIndex = daily.indexOfFirst { it.second != null }
        val first = daily[firstIndex]
        val start = requireNotNull(first.second)
        val startCut = days.ends[firstIndex]
        val endCut = days.cuts.last()
        val inside = own.filter { it.atMs >= startCut && it.atMs < endCut }
        val byKind = inside.groupBy { it.kind }.mapValues { (_, list) -> list.fold(0L) { total, it -> Math.addExact(total, it.deltaMinor) } }
        val manual = inside.filter { it.kind == AiChangeKind.MANUAL }
        // The lowest and highest are of the range's own days; an account added inside it starts on its first day.
        val range = daily.drop(1).mapNotNull { (day, balance) -> balance?.let { day to it } }.ifEmpty { listOf(first.first to start) }
        return Span(account, first.first, days.dates.last(), start, requireNotNull(daily.last().second), added,
            range.minBy { it.second }, range.maxBy { it.second }, byKind, manual.size,
            manual.maxOfOrNull { it.atMs }?.let { dayOf(it, zone) },
            inside.filter { it.atMs >= days.tomorrowMs }.fold(0L) { total, it -> Math.addExact(total, it.deltaMinor) }, daily)
    }

    /** One credit card statement and the cycle that follows it, worked out as the card's page works out the last one. */
    class Statement(val cycle: CreditCycle, val owed: Long?, val netSpent: Long, val repaidAfter: Long, val otherAfter: Long)

    /**
     * The statements of [cycles] (oldest first, contiguous) for [card], each followed by the next cycle, the last by
     * [current]. Owed is what the balance just before the next cycle began leaves owing, below zero for a credit
     * balance, and unknown for a card added after it; like the card's page this goes by when the card was added
     * alone. The other changes after a statement are what entries not made by bills add to what is owed.
     */
    fun statements(card: AiHistoryAccount, entries: List<AiHistoryEntry>, cycles: List<CreditCycle>, current: CreditCycle,
        zone: ZoneId): List<Statement> {
        val own = entries.filter { it.accountId == card.account.id }
        fun before(ms: Long): Long? = if (card.createdAtMs < ms)
            own.filter { it.atMs >= ms }.fold(card.account.balance_minor) { total, it -> Math.subtractExact(total, it.deltaMinor) } else null
        fun inCycle(cycle: CreditCycle): List<AiHistoryEntry> {
            val period = cycle.period(zone)
            return own.filter { it.atMs >= period.startMs && it.atMs < period.endMs }
        }
        fun sum(list: List<AiHistoryEntry>, pick: (AiHistoryEntry) -> Long) = list.fold(0L) { total, it -> Math.addExact(total, pick(it)) }
        val all = cycles + current
        return cycles.mapIndexed { index, cycle ->
            val next = inCycle(all[index + 1])
            val spent = sum(inCycle(cycle)) { entry ->
                when {
                    entry.spentSide -> -entry.deltaMinor
                    entry.bill && entry.deltaMinor > 0 && entry.kind == AiChangeKind.REFUNDS -> -entry.deltaMinor
                    else -> 0L
                }
            }
            val repaid = sum(next) { if (it.bill && it.deltaMinor > 0 && it.kind != AiChangeKind.REFUNDS) it.deltaMinor else 0L }
            // Bill entries the cycle totals do not count (none in practice) go with the other changes, so the
            // statements still add up.
            val other = sum(next) { entry ->
                val counted = entry.spentSide || (entry.bill && entry.deltaMinor > 0)
                if (counted) 0L else -entry.deltaMinor
            }
            Statement(cycle, before(all[index + 1].period(zone).startMs)?.let { -it }, spent, repaid, other)
        }
    }
}

/** The results of past balance queries: totals first, every number worked out here, no balance of a single day sent. */
object AiHistoryText {
    private data class Group(val currency: Currency, val credit: Boolean)

    /**
     * How the [sent] accounts in [data] (all, or [AiQueryCall.accountIds]) changed over [from] to [to]: each account
     * when some were asked for, else totals by currency with cash accounts and cards apart; by month with
     * [AiQueryGroup.MONTH]. [rateOn] gives a currency's rate into the base currency on a day.
     */
    fun changes(call: AiQueryCall, data: AiHistoryData, sent: List<AiAccountChoice>, from: LocalDate, to: LocalDate,
        today: LocalDate, zone: ZoneId, now: LocalDateTime, rateOn: (String, LocalDate) -> BigDecimal?): AiQueryResult {
        val byId = data.accounts.associateBy { it.account.id }
        val asked = sent.filter { call.accountIds.isEmpty() || it.id in call.accountIds }
            .mapNotNull { choice -> byId[choice.id]?.let { choice to it } }
        val monthly = call.group == AiQueryGroup.MONTH
        val lines = mutableListOf(AiBalanceText.asOf(now), "Balance changes from $from to $to" +
            (if (call.shortened) ", cut to the last ${AiRules.QUERY_MONTHS} months" else "") + (if (monthly) ", by month" else "") +
            ", in each account's own currency. Worked back from today's balances less later entries, for accounts that " +
            "still exist; a card's balance is below zero when it owes. No balance of a single day is given: the account's " +
            "ledger in the app shows the balance after each entry.")
        if (asked.isEmpty()) return AiQueryResult((lines + "No listed accounts match.").joinToString("\n"), 0)
        val perAccount = call.accountIds.isNotEmpty() && (!monthly || asked.size <= AiRules.CHANGES_MONTH_ACCOUNTS)
        val days = AiBalanceHistory.Days(from, to, today, zone)
        val byAccount = data.entries.groupBy { it.accountId }
        val own = { account: AiHistoryAccount -> byAccount[account.account.id].orEmpty() }
        val rows = when {
            monthly && perAccount -> monthsByAccount(asked, from, to, days, own, lines)
            monthly -> monthsByGroup(asked, data, from, to, days, own, rateOn, lines)
            perAccount -> spansByAccount(asked, to, days, own, zone, lines)
            else -> spansByGroup(asked, data, from, to, days, own, zone, rateOn, lines)
        }
        if (call.accountIds.isEmpty()) AiBalanceText.leftOut(data.snapshot, sent)?.let(lines::add)
        return AiQueryResult(lines.joinToString("\n"), rows)
    }

    private fun spansByAccount(asked: List<Pair<AiAccountChoice, AiHistoryAccount>>, to: LocalDate, days: AiBalanceHistory.Days,
        own: (AiHistoryAccount) -> List<AiHistoryEntry>, zone: ZoneId, lines: MutableList<String>): Int {
        asked.forEach { (choice, account) ->
            val currency = account.account.currency
            val head = "${choice.id} ${choice.name} ${currency.code}"
            val span = AiBalanceHistory.span(account, own(account), days, zone)
            if (span == null) { lines += "$head: no record by $to, as its records start later."; return@forEach }
            lines += "$head: " + spanText(span.start, span.end, span.lowest, span.highest, span.byKind, currency, netTransfers = false) +
                manualText(span.manualCount, span.byKind[AiChangeKind.MANUAL], span.manualLatest, currency) +
                (if (span.added) "; records start on ${span.startDay}, so it starts from the end of that day" else "") +
                (if (span.future != 0L) "; the end includes ${amount(span.future, currency)} from bills dated after today" else "")
        }
        return asked.size
    }

    private fun spansByGroup(asked: List<Pair<AiAccountChoice, AiHistoryAccount>>, data: AiHistoryData, from: LocalDate,
        to: LocalDate, days: AiBalanceHistory.Days, own: (AiHistoryAccount) -> List<AiHistoryEntry>, zone: ZoneId,
        rateOn: (String, LocalDate) -> BigDecimal?, lines: MutableList<String>): Int {
        lines += "Totals by currency, cash accounts and credit cards apart; transfers between them are netted:"
        val groups = asked.groupBy { (_, it) -> Group(it.account.currency, it.account.type == BalanceAccountType.CREDIT) }
            .entries.sortedWith(compareBy({ it.key.currency.code }, { it.key.credit }))
        val startTotals = mutableMapOf<String, Long>()
        val endTotals = mutableMapOf<String, Long>()
        var rows = 0
        groups.forEach { (group, members) ->
            val spans = members.mapNotNull { (_, account) -> AiBalanceHistory.span(account, own(account), days, zone) }
            val label = "- ${group.currency.code} ${if (group.credit) "credit cards" else "cash accounts"} (${members.size})"
            if (spans.isEmpty()) { lines += "$label: no record by $to."; rows++; return@forEach }
            val start = spans.filter { !it.added }.fold(0L) { total, it -> Math.addExact(total, it.start) }
            val brought = spans.filter { it.added }.fold(0L) { total, it -> Math.addExact(total, it.start) }
            val end = spans.fold(0L) { total, it -> Math.addExact(total, it.end) }
            val byKind = spans.flatMap { it.byKind.entries }.groupBy({ it.key }, { it.value })
                .mapValues { (_, values) -> values.fold(0L, Math::addExact) }
            // The total's own lowest and highest, day by day, counting each account from the day its records start.
            val daily = spans.map { it.daily.drop(1) }
            val totals = daily.first().indices.mapNotNull { index ->
                val known = daily.mapNotNull { it[index].second }
                if (known.isEmpty()) null else daily.first()[index].first to known.fold(0L, Math::addExact)
            }
            val manualCount = spans.sumOf { it.manualCount }
            val latest = spans.mapNotNull { it.manualLatest }.maxOrNull()
            val future = spans.fold(0L) { total, it -> Math.addExact(total, it.future) }
            lines += "$label: " + spanText(start, end, totals.minBy { it.second }, totals.maxBy { it.second }, byKind,
                group.currency, netTransfers = true) + manualText(manualCount, byKind[AiChangeKind.MANUAL], latest, group.currency) +
                (if (brought != 0L) "; of the change, ${amount(brought, group.currency)} is what accounts whose records start in the " +
                    "range held at the end of their first day, not money coming in or going out, and " +
                    "${signed(Math.subtractExact(Math.subtractExact(end, start), brought), group.currency)} is the changes listed" else "") +
                (if (future != 0L) "; the end includes ${amount(future, group.currency)} from bills dated after today" else "")
            val key = group.currency.code + if (group.credit) "/credit" else "/cash"
            startTotals[key] = start
            endTotals[key] = end
            rows++
        }
        lines += baseTotals(data.snapshot.settings.baseCurrency, startTotals, from.minusDays(1), endTotals, to, rateOn)
        return rows
    }

    /** The totals at the start and end in the base currency, at each day's rates; a change in it includes the rates'. */
    private fun baseTotals(base: Currency?, start: Map<String, Long>, startDay: LocalDate, end: Map<String, Long>,
        endDay: LocalDate, rateOn: (String, LocalDate) -> BigDecimal?): String {
        base ?: return "No base currency is set in the app, so there is no total in one currency."
        fun part(sums: Map<String, Long>, day: LocalDate, credit: Boolean): String? {
            val picked = sums.filterKeys { it.endsWith(if (credit) "/credit" else "/cash") }.mapKeys { it.key.substringBefore('/') }
            if (picked.isEmpty()) return null
            return AiBalanceText.toBase(picked, base) { rateOn(it, day) }.toPlainString()
        }
        val codes = (start.keys + end.keys).map { it.substringBefore('/') }.distinct()
        val missing = codes.filter { rateOn(it, endDay) == null || rateOn(it, startDay) == null }
        return "In ${base.code} at each day's rates (today's where a day has none), so changes include exchange-rate " +
            "effects: " + listOfNotNull(
                part(start, startDay, false)?.let {
                    "cash accounts $it at the end of $startDay, ${part(end, endDay, false)} at the end of $endDay"
                },
                part(start, startDay, true)?.let { "credit cards $it at the end of $startDay, ${part(end, endDay, true)} at the end of $endDay" },
            ).joinToString("; ") + "." + if (missing.isEmpty()) "" else " Left out, no exchange rate to ${base.code}: ${missing.joinToString()}."
    }

    private fun monthsByAccount(asked: List<Pair<AiAccountChoice, AiHistoryAccount>>, from: LocalDate, to: LocalDate,
        days: AiBalanceHistory.Days, own: (AiHistoryAccount) -> List<AiHistoryEntry>, lines: MutableList<String>): Int {
        val months = months(from, to)
        val kept = keep(months, asked.size)
        if (kept.size < months.size) lines += "Only the last ${kept.size} months are given, from ${kept.first()}."
        asked.forEach { (choice, account) ->
            val currency = account.account.currency
            val ends = monthEnds(AiBalanceHistory.daily(account, own(account), days), kept)
            lines += "${choice.id} ${choice.name} ${currency.code}, month-end balance (change in the month):"
            ends.forEach { (month, end, change) ->
                lines += "- $month: " + if (end == null) "no record"
                    else "${amount(end, currency)} (${change?.let { signed(it, currency) } ?: "records start"})"
            }
        }
        return kept.size * asked.size
    }

    private fun monthsByGroup(asked: List<Pair<AiAccountChoice, AiHistoryAccount>>, data: AiHistoryData, from: LocalDate,
        to: LocalDate, days: AiBalanceHistory.Days, own: (AiHistoryAccount) -> List<AiHistoryEntry>,
        rateOn: (String, LocalDate) -> BigDecimal?, lines: MutableList<String>): Int {
        val groups = asked.groupBy { (_, it) -> Group(it.account.currency, it.account.type == BalanceAccountType.CREDIT) }
            .entries.sortedWith(compareBy({ it.key.currency.code }, { it.key.credit }))
        val base = data.snapshot.settings.baseCurrency
        val months = months(from, to)
        val kept = keep(months, groups.size + (if (base != null) 1 else 0))
        if (kept.size < months.size) lines += "Only the last ${kept.size} months are given, from ${kept.first()}."
        lines += "Totals by currency, cash accounts and credit cards apart, month-end balance (change in the month); " +
            "accounts count from the month their records start:"
        // Month-end totals by group, and of available cash, for the base currency line.
        val ends = mutableMapOf<YearMonth, MutableMap<String, Long>>()
        groups.forEach { (group, members) ->
            val monthly = members.map { (_, account) -> account to monthEnds(AiBalanceHistory.daily(account, own(account), days), kept) }
            lines += "${group.currency.code} ${if (group.credit) "credit cards" else "cash accounts"} (${members.size}):"
            kept.forEachIndexed { index, month ->
                val perAccount = monthly.map { (account, ends) -> account to ends[index] }
                val known = perAccount.filter { it.second.second != null }
                if (known.isEmpty()) { lines += "- $month: no record"; return@forEachIndexed }
                val end = known.fold(0L) { total, it -> Math.addExact(total, requireNotNull(it.second.second)) }
                val change = known.fold(0L) { total, it -> Math.addExact(total, it.second.third ?: 0L) }
                // An account whose records start this month has no change of its own; its balance is named apart.
                val started = known.filter { it.second.third == null }
                    .fold(0L) { total, it -> Math.addExact(total, requireNotNull(it.second.second)) }
                lines += "- $month: ${amount(end, group.currency)} (${signed(change, group.currency)}" +
                    (if (started != 0L) "; plus ${amount(started, group.currency)} on accounts whose records start this month" else "") + ")"
                val sums = ends.getOrPut(month) { mutableMapOf() }
                val key = group.currency.code + if (group.credit) "/credit" else "/cash"
                sums[key] = end
                if (!group.credit) sums[group.currency.code + "/available"] = known.filter { it.first.account.includeInAvailableCash }
                    .fold(0L) { total, it -> Math.addExact(total, requireNotNull(it.second.second)) }
            }
        }
        if (base == null) lines += "No base currency is set in the app, so there is no total in one currency."
        else {
            lines += "In ${base.code} at each month-end's rates (today's where a day has none):"
            kept.forEach { month ->
                val day = minOf(month.atEndOfMonth(), to)
                val sums = ends[month].orEmpty()
                fun part(suffix: String) = sums.filterKeys { it.endsWith(suffix) }.mapKeys { it.key.substringBefore('/') }
                    .takeIf { it.isNotEmpty() }?.let { AiBalanceText.toBase(it, base) { code -> rateOn(code, day) }.toPlainString() }
                val missing = sums.keys.map { it.substringBefore('/') }.distinct().filter { rateOn(it, day) == null }
                lines += "- $month: " + (listOfNotNull(part("/cash")?.let { "cash accounts $it" }, part("/available")?.let { "available cash $it" },
                    part("/credit")?.let { "credit cards $it" }).joinToString(", ").ifEmpty { "no record" }) +
                    if (missing.isEmpty()) "" else "; left out, no rate: ${missing.joinToString()}"
            }
        }
        return kept.size * (groups.size + if (base != null) 1 else 0)
    }

    /** The months of [from]..[to]. */
    private fun months(from: LocalDate, to: LocalDate): List<YearMonth> =
        generateSequence(YearMonth.from(from)) { it.plusMonths(1) }.takeWhile { it <= YearMonth.from(to) }.toList()

    /** The latest of [months] that fit in the row limit at [perMonth] rows each. */
    private fun keep(months: List<YearMonth>, perMonth: Int): List<YearMonth> =
        months.takeLast(maxOf(1, AiRules.QUERY_SUMMARY_ROWS / maxOf(1, perMonth)))

    /**
     * Each of [months]' last day in [days] with its balance, and the change since the month before's (or since the
     * day before the range); the change is null where the month before is not known.
     */
    private fun monthEnds(days: List<Pair<LocalDate, Long?>>, months: List<YearMonth>): List<Triple<YearMonth, Long?, Long?>> {
        val byDay = days.toMap()
        val first = days.first().first
        val lastOf = HashMap<YearMonth, Pair<LocalDate, Long?>>()
        days.forEach { lastOf[YearMonth.from(it.first)] = it }
        return months.map { month ->
            val end = requireNotNull(lastOf[month])
            val before = maxOf(month.atDay(1).minusDays(1), first)
            val previous = byDay[before]
            Triple(month, end.second, if (end.second != null && previous != null) Math.subtractExact(end.second!!, previous) else null)
        }
    }

    private fun spanText(start: Long, end: Long, lowest: Pair<LocalDate, Long>, highest: Pair<LocalDate, Long>,
        byKind: Map<AiChangeKind, Long>, currency: Currency, netTransfers: Boolean): String {
        val kinds = if (!netTransfers) byKind else byKind.toMutableMap().apply {
            val net = Math.addExact(remove(AiChangeKind.TRANSFER_IN) ?: 0L, remove(AiChangeKind.TRANSFER_OUT) ?: 0L)
            if (net != 0L) put(AiChangeKind.TRANSFER_IN, net)
        }
        val parts = AiChangeKind.entries.filter { it != AiChangeKind.MANUAL }.mapNotNull { kind ->
            kinds[kind]?.takeIf { it != 0L }?.let { value ->
                val label = if (netTransfers && kind == AiChangeKind.TRANSFER_IN) "transfers, net" else kind.label
                "$label ${signed(value, currency)}"
            }
        }
        return "start ${amount(start, currency)}, end ${amount(end, currency)}, change ${signed(Math.subtractExact(end, start), currency)}; " +
            "lowest ${amount(lowest.second, currency)} on ${lowest.first}, highest ${amount(highest.second, currency)} on ${highest.first}" +
            (if (parts.isEmpty()) "" else "; changes: ${parts.joinToString(", ")}")
    }

    private fun manualText(count: Int, total: Long?, latest: LocalDate?, currency: Currency) =
        if (count == 0) "" else "; balance edits by hand: $count, ${signed(total ?: 0L, currency)} in all, the latest on $latest"

    /**
     * The last statements of one card, oldest first, as its page would have shown each: owed, net spent, and what
     * the next cycle brought; what is left to pay only for the latest, as repayments cannot be matched to earlier ones.
     */
    fun statements(choice: AiAccountChoice, card: AiHistoryAccount, statements: List<AiBalanceHistory.Statement>,
        today: LocalDate, now: LocalDateTime): AiQueryResult {
        val currency = card.account.currency
        val lines = mutableListOf(AiBalanceText.asOf(now), "The last ${statements.size} statements of ${choice.id} ${choice.name} " +
            "(${currency.code}), oldest first. Owed: what the card owed at the statement, below zero for a credit balance. " +
            "Net spent: spending less refunds in that cycle. Then, in the cycle after it: repaid, and other changes such " +
            "as balance edits by hand, as what they add to what is owed. Owed at one statement + the next cycle's net " +
            "spent - its repaid + its other changes = owed at the next.")
        statements.forEachIndexed { index, statement ->
            val cycle = statement.cycle
            val head = "- statement ${cycle.statement}, due ${cycle.due}"
            val owed = statement.owed
            if (owed == null) { lines += "$head: no record, as the card was added after it"; return@forEachIndexed }
            val latest = index == statements.lastIndex
            lines += "$head: owed ${amount(owed, currency)}; net spent ${amount(statement.netSpent, currency)}; " +
                (if (latest) "repaid since" else "next cycle repaid") + " ${amount(statement.repaidAfter, currency)}, other " +
                "changes ${signed(statement.otherAfter, currency)}" + if (!latest) "" else {
                    val left = maxOf(0L, Math.subtractExact(owed, statement.repaidAfter))
                    " (current cycle, to date); left to pay ${amount(left, currency)}" +
                        if (left > 0) ", due ${cycle.due} (${AiBalanceText.days(cycle.due, today, true)})" else ""
                }
        }
        return AiQueryResult(lines.joinToString("\n"), statements.size)
    }

    private fun amount(minor: Long, currency: Currency) = AiBalanceText.amount(minor, currency)

    private fun signed(minor: Long, currency: Currency) = (if (minor > 0) "+" else "") + amount(minor, currency)
}
