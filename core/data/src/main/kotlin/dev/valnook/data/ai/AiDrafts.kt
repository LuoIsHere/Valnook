package dev.valnook.data.ai

import dev.valnook.domain.ai.AiAccountChoice
import dev.valnook.domain.ai.AiBillDraft
import dev.valnook.domain.ai.AiDraftFlag
import dev.valnook.domain.ai.AiRepeatDraft
import dev.valnook.domain.ai.AiRules
import dev.valnook.domain.ai.AiSettings
import dev.valnook.domain.model.BillCategory
import dev.valnook.domain.model.BillCategoryKind
import dev.valnook.domain.model.BillCategoryPresets
import dev.valnook.domain.model.BillRules
import dev.valnook.domain.model.BillTagRules
import dev.valnook.domain.model.BillType
import dev.valnook.domain.model.Currency
import dev.valnook.domain.model.RecurringBillRules
import dev.valnook.domain.model.RecurringSchedule
import dev.valnook.domain.model.RepeatRule
import dev.valnook.domain.model.RepeatUnit
import kotlinx.serialization.json.*
import java.math.BigDecimal
import java.math.RoundingMode
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.temporal.ChronoUnit

/** What one create_bill_drafts call asked for: its message, and each draft with the label of a draft it replaces. */
data class AiDraftCall(val message: String, val drafts: List<Pair<String?, AiBillDraft>>)

/**
 * Checks the drafts a model wrote against what it was sent. A field that does not hold up is dropped and filled the
 * way the user would expect, never the whole bill: an unknown category falls back to the default one, an unknown
 * account to the category's last one and then the default account, a missing time to now.
 *
 * [categories] and [accounts] are the lists the request sent (hidden categories and unsent accounts are not on them);
 * [allAccounts] are every account, for the fallbacks. [now] is when the user's message was sent, also on a retry.
 */
class AiDraftReader(
    private val settings: AiSettings,
    categories: List<BillCategory>,
    private val accounts: List<AiAccountChoice>,
    private val allAccounts: List<AiAccountChoice>,
    private val now: LocalDateTime,
    private val baseCurrency: String?,
    /** Reading a screenshot or a share, where the currency is to be read off it: a missing one is flagged. */
    private val currencyExpected: Boolean = false,
    /** The tags the request listed for drafts; any other tag id is dropped, and with none listed every one is. */
    private val tagIds: Set<Long> = emptySet(),
    /** The ledger time zone in which parsed local timestamps are converted to UTC epoch milliseconds. */
    private val zone: ZoneId = ZoneOffset.UTC,
) {
    private val shown = categories.filter { !it.hidden }
    private val byId = categories.associateBy { it.id }
    private val sentAccounts = accounts.map { it.id }.toSet()
    private val knownAccounts = allAccounts.associateBy { it.id }
    /** The time of day of a bill that names a day only: [now]'s with [AiSettings.defaultTimeNow], else the fixed one. */
    private val dayTime: LocalTime = if (settings.defaultTimeNow) now.toLocalTime().withSecond(0).withNano(0)
        else LocalTime.of(settings.defaultTimeMinutes / 60, settings.defaultTimeMinutes % 60)

    /** Reads one call's arguments; throws [IllegalArgumentException] when they are not the tool's shape at all. */
    fun read(arguments: String): AiDraftCall {
        val root = runCatching { AiJson.format.parseToJsonElement(arguments.ifBlank { "{}" }) }.getOrNull() as? JsonObject
            ?: throw IllegalArgumentException("not an object")
        val bills = when (val value = root["bills"]) {
            null, JsonNull -> emptyList()
            is JsonArray -> value
            // Some models send the array as a JSON string.
            is JsonPrimitive -> runCatching { AiJson.format.parseToJsonElement(value.content) }.getOrNull() as? JsonArray
                ?: throw IllegalArgumentException("bills not an array")
            else -> throw IllegalArgumentException("bills not an array")
        }
        val message = (root["message"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
        return AiDraftCall(message, bills.take(AiRules.MAX_DRAFTS).mapNotNull { (it as? JsonObject)?.let(::bill) })
    }

    private fun bill(item: JsonObject): Pair<String?, AiBillDraft> {
        val flags = mutableSetOf<AiDraftFlag>()
        val type = when (text(item, "type")?.uppercase()) {
            "INCOME" -> BillType.INCOME
            "TRANSFER" -> BillType.TRANSFER
            else -> BillType.EXPENSE
        }
        val label = text(item, "draft_id")?.takeIf { it.isNotBlank() }
        val statedCurrency = currency(text(item, "account_currency"))
        val statedAmountDec = decimal(item, "account_amount")
        val statedAmountStr = statedAmountDec?.stripTrailingZeros()?.toPlainString()
        val statedRateDec = rate(item)
        val statedRateStr = statedRateDec?.stripTrailingZeros()?.toPlainString()
        val rawAccountId = id(item, "account_id")?.takeIf { it in sentAccounts }
        val (baseAccountId, baseFromCandidates) = resolveAccount(rawAccountId, accountIds(item, "account_candidates"))
        val (accountId, fromCandidates) = if (type != BillType.TRANSFER) {
            refineAccountForCurrency(baseAccountId, baseFromCandidates, statedCurrency, excludeId = null, explicit = rawAccountId != null)
        } else {
            baseAccountId to baseFromCandidates
        }
        val rawToAccountId = id(item, "to_account_id")?.takeIf { it in sentAccounts && it != accountId }
        val (baseToAccountId, baseToCandidates) = resolveAccount(rawToAccountId,
            accountIds(item, "to_account_candidates").filter { it != accountId })
        val (toAccountId, toCandidates) = if (type == BillType.TRANSFER) {
            refineAccountForCurrency(baseToAccountId, baseToCandidates, statedCurrency, excludeId = accountId, explicit = rawToAccountId != null)
        } else {
            baseToAccountId to baseToCandidates
        }
        val time = time(item, flags)
        val timeMs = time.atZone(zone).toInstant().toEpochMilli()
        val note = text(item, "note")?.trim()?.take(BillRules.MAX_NOTE_LENGTH).orEmpty()
        val counterparty = text(item, "counterparty")?.let(BillRules::counterpartyOrTruncated).orEmpty()
        val tags = tags(item)
        val repeat = parseRepeat(item, time, flags)

        if (type == BillType.TRANSFER) {
            return label to transferBill(
                item = item,
                accountId = accountId,
                fromCandidates = fromCandidates,
                toAccountId = toAccountId,
                toCandidates = toCandidates,
                time = time,
                timeMs = timeMs,
                note = note,
                counterparty = counterparty,
                tags = tags,
                repeat = repeat,
                flags = flags,
                statedCurrency = statedCurrency,
                statedAmountDec = statedAmountDec,
                statedAmountStr = statedAmountStr,
                statedRateDec = statedRateDec,
                statedRateStr = statedRateStr,
            )
        }

        val kind = if (type == BillType.INCOME) BillCategoryKind.INCOME else BillCategoryKind.EXPENSE
        val (category, sub) = category(item, kind) ?: run { flags += AiDraftFlag.CATEGORY; defaultCategory(kind) }
        val account = when {
            accountId != null -> accountId
            // Never auto-fallback when multiple candidate accounts remain ambiguous.
            fromCandidates.size >= 2 -> { flags += AiDraftFlag.ACCOUNT; null }
            else -> {
                if (id(item, "account_id") != null) flags += AiDraftFlag.ACCOUNT
                // As in the bill form: a subcategory's own last account, or a top-level category's.
                (if (sub == null) remembered(category) else remembered(sub))
                    ?: settings.defaultCashAccountId?.takeIf { it in knownAccounts }
                    ?.also { flags += AiDraftFlag.ACCOUNT }
            }
        }
        val said = currency(text(item, "currency"))
        if (said == null && currencyExpected) flags += AiDraftFlag.CURRENCY
        val currency = said ?: account?.let { knownAccounts[it]?.currencyCode } ?: baseCurrency ?: DEFAULT_CURRENCY
        val amount = amount(item, "amount", currency).takeIf { it != null && it > 0 }
        if (amount == null) flags += AiDraftFlag.AMOUNT
        val discount = amount(item, "discount", currency)?.takeIf { it > 0 && amount != null && it < amount } ?: 0
        val reimbursable = type == BillType.EXPENSE && bool(item, "reimbursable")
        // Paid in another currency than the account's: a rate or charged amount the user gave; the amount wins.
        val accountCurrency = account?.let { knownAccounts[it]?.currencyCode }
        val crossing = accountCurrency != null && accountCurrency != currency
        val compatible = statedCurrency == null || statedCurrency == accountCurrency
        val charged = if (crossing && amount != null && compatible && statedAmountDec != null) {
            minorOf(statedAmountDec, accountCurrency!!)
        } else null
        val pendingPick = account == null && fromCandidates.size >= 2
        val keepStated = pendingPick && (statedAmountStr != null || statedRateStr != null)
        return label to AiBillDraft(type, amount, currency, discount, category, sub, account, null, time, note,
            counterparty, reimbursable, flags,
            rate = if (crossing && charged == null && compatible) statedRateDec else null,
            accountAmountMinor = charged, tagIds = tags, accountCandidates = fromCandidates, occurredAtMs = timeMs,
            repeat = repeat,
            statedAccountAmount = if (keepStated) statedAmountStr else null,
            statedAccountCurrency = if (keepStated) statedCurrency else null,
            statedRate = if (keepStated && statedAmountStr == null) statedRateStr else null)
    }

    @Suppress("LongParameterList")
    private fun transferBill(
        item: JsonObject,
        accountId: Long?,
        fromCandidates: List<Long>,
        toAccountId: Long?,
        toCandidates: List<Long>,
        time: LocalDateTime,
        timeMs: Long,
        note: String,
        counterparty: String,
        tags: List<Long>,
        repeat: AiRepeatDraft?,
        flags: MutableSet<AiDraftFlag>,
        statedCurrency: String?,
        statedAmountDec: BigDecimal?,
        statedAmountStr: String?,
        statedRateDec: BigDecimal?,
        statedRateStr: String?,
    ): AiBillDraft {
        if (fromCandidates.size >= 2 || toCandidates.size >= 2 || (accountId == null && toAccountId == null)) {
            flags += AiDraftFlag.ACCOUNT
        }
        // A transfer is counted in the currency of the account it leaves, or of the one it reaches from outside.
        val currency = (accountId ?: toAccountId)?.let { knownAccounts[it]?.currencyCode }
            ?: currency(text(item, "currency")) ?: baseCurrency ?: DEFAULT_CURRENCY
        // Between two currencies, an amount said in the receiving one is what arrived.
        val said = currency(text(item, "currency"))
        val toCurrency = toAccountId?.let { knownAccounts[it]?.currencyCode }
        val crossing = accountId != null && toCurrency != null && toCurrency != currency
        if (accountId != null && said != null && said != currency && said == toCurrency) {
            val received = amount(item, "amount", said).takeIf { it != null && it > 0 }
            if (received == null) flags += AiDraftFlag.AMOUNT
            return AiBillDraft(BillType.TRANSFER, null, currency, 0, null, null, accountId, toAccountId, time, note,
                counterparty, false, flags, toAmountMinor = received, rate = rate(item), tagIds = tags,
                accountCandidates = fromCandidates, toAccountCandidates = toCandidates, occurredAtMs = timeMs,
                repeat = repeat)
        }
        val amount = amount(item, "amount", currency).takeIf { it != null && it > 0 }
        if (amount == null) flags += AiDraftFlag.AMOUNT
        // Between currencies the user may say what arrived as well, or the rate; what arrived wins.
        val compatible = statedCurrency == null || statedCurrency == toCurrency
        val received = if (crossing && amount != null && compatible && statedAmountDec != null) {
            minorOf(statedAmountDec, toCurrency!!)
        } else null
        val pendingCandidates = fromCandidates.size >= 2 || toCandidates.size >= 2
        val keepStated = pendingCandidates && (statedAmountStr != null || statedRateStr != null)
        return AiBillDraft(BillType.TRANSFER, amount, currency, 0, null, null, accountId, toAccountId, time, note,
            counterparty, false, flags, toAmountMinor = received,
            rate = if (crossing && received == null && compatible) statedRateDec else null, tagIds = tags,
            accountCandidates = fromCandidates, toAccountCandidates = toCandidates, occurredAtMs = timeMs,
            repeat = repeat,
            statedAccountAmount = if (keepStated) statedAmountStr else null,
            statedAccountCurrency = if (keepStated) statedCurrency else null,
            statedRate = if (keepStated && statedAmountStr == null) statedRateStr else null)
    }

    /** Parses an optional repeat object; invalid shapes drop the rule and raise [AiDraftFlag.REPEAT]. */
    private fun parseRepeat(item: JsonObject, occurredAt: LocalDateTime, flags: MutableSet<AiDraftFlag>): AiRepeatDraft? {
        val raw = item["repeat"] ?: return null
        if (raw is JsonNull) return null
        val obj = raw as? JsonObject ?: run { flags += AiDraftFlag.REPEAT; return null }
        val unit = text(obj, "unit")?.uppercase()?.let { name -> RepeatUnit.entries.firstOrNull { it.name == name } }
            ?: run { flags += AiDraftFlag.REPEAT; return null }
        val every = if (obj["every"] == null || obj["every"] is JsonNull) 1
        else id(obj, "every")?.takeIf { it in 1..RecurringBillRules.MAX_EVERY.toLong() }?.toInt()
            ?: run { flags += AiDraftFlag.REPEAT; return null }
        val monthEnd = bool(obj, "last_day_of_month")
        if (monthEnd && unit != RepeatUnit.MONTH && unit != RepeatUnit.YEAR) {
            flags += AiDraftFlag.REPEAT
            return null
        }
        val anchorDay = occurredAt.toLocalDate().toEpochDay()
        val hasUntil = obj["until"] != null && obj["until"] !is JsonNull
        val hasCount = obj["count"] != null && obj["count"] !is JsonNull
        if (hasUntil && hasCount) {
            flags += AiDraftFlag.REPEAT
            return null
        }
        val endEpochDay = if (hasUntil) {
            val date = text(obj, "until")?.trim()?.take(10)?.let { runCatching { LocalDate.parse(it) }.getOrNull() }
                ?.toEpochDay()
            if (date == null || date < anchorDay) {
                flags += AiDraftFlag.REPEAT
                return null
            }
            date
        } else null
        val endCount = if (hasCount) {
            id(obj, "count")?.takeIf { it in 1..RecurringBillRules.MAX_END_COUNT.toLong() }?.toInt()
                ?: run { flags += AiDraftFlag.REPEAT; return null }
        } else null
        val repeatName = text(obj, "name")?.let(RecurringBillRules::truncateName).orEmpty()
        val rule = RepeatRule(unit, every, anchorDay, monthEnd, 0, endEpochDay, endCount)
        if (RecurringSchedule.dateAt(rule, 1) < now.toLocalDate().toEpochDay()) {
            flags += AiDraftFlag.REPEAT_EARLY
        }
        return AiRepeatDraft(unit, every, monthEnd, endEpochDay, endCount, repeatName)
    }

    /**
     * Narrows candidate accounts by stated [accountCurrency] or corrects an explicit account pick to a same-mainId
     * sibling matching [accountCurrency] (preferring the same credit/savings kind first).
     */
    private fun refineAccountForCurrency(
        accountId: Long?,
        candidates: List<Long>,
        accountCurrency: String?,
        excludeId: Long?,
        explicit: Boolean,
    ): Pair<Long?, List<Long>> {
        if (accountCurrency == null) return accountId to candidates
        if (!explicit && accountId == null && candidates.size >= 2) {
            val matched = candidates.filter { knownAccounts[it]?.currencyCode == accountCurrency }
            return when {
                matched.size == 1 -> matched.single() to emptyList()
                matched.size >= 2 -> null to matched
                else -> null to candidates
            }
        }
        if (accountId != null) {
            val picked = knownAccounts[accountId] ?: return accountId to candidates
            if (picked.currencyCode == accountCurrency) return accountId to candidates
            val siblings = accounts.filter {
                it.mainId == picked.mainId && it.currencyCode == accountCurrency && it.id != excludeId
            }
            val preferred = siblings.filter { it.credit == picked.credit }.ifEmpty { siblings }
            return when {
                preferred.size == 1 -> preferred.single().id to emptyList()
                preferred.size >= 2 -> null to preferred.map { it.id }.distinct().take(MAX_ACCOUNT_CANDIDATES)
                else -> accountId to candidates
            }
        }
        return accountId to candidates
    }

    /** Adopts a valid explicit id, promotes a lone candidate, or retains 2..6 candidates for user selection. */
    private fun resolveAccount(explicit: Long?, candidates: List<Long>): Pair<Long?, List<Long>> = when {
        explicit != null -> explicit to emptyList()
        candidates.size == 1 -> candidates.single() to emptyList()
        candidates.size >= 2 -> null to candidates
        else -> null to emptyList()
    }

    /** Candidate account ids as models send them, filtered to sent accounts, deduplicated, and capped. */
    private fun accountIds(item: JsonObject, key: String): List<Long> = parseIdList(item[key])
        .filter { it in sentAccounts }.distinct().take(MAX_ACCOUNT_CANDIDATES)

    private fun parseIdList(raw: JsonElement?): List<Long> {
        val values = when (raw) {
            is JsonArray -> raw
            is JsonPrimitive -> runCatching { AiJson.format.parseToJsonElement(raw.content) }.getOrNull() as? JsonArray
                ?: JsonArray(listOf(raw))
            else -> return emptyList()
        }
        return values.mapNotNull { element ->
            (element as? JsonPrimitive)?.contentOrNull?.trim()?.let {
                it.toLongOrNull() ?: it.toDoubleOrNull()?.takeIf { d -> d % 1.0 == 0.0 }?.toLong()
            }
        }
    }

    /** tag_ids as models send them (numbers, numbers as text, or the array as a string), kept to the listed tags. */
    private fun tags(item: JsonObject): List<Long> {
        if (tagIds.isEmpty()) return emptyList()
        val values = when (val value = item["tag_ids"]) {
            is JsonArray -> value
            is JsonPrimitive -> runCatching { AiJson.format.parseToJsonElement(value.content) }.getOrNull() as? JsonArray
                ?: JsonArray(listOf(value))
            else -> return emptyList()
        }
        return values.mapNotNull { element ->
            (element as? JsonPrimitive)?.contentOrNull?.trim()?.let { it.toLongOrNull() ?: it.toDoubleOrNull()
                ?.takeIf { d -> d % 1.0 == 0.0 }?.toLong() }
        }.filter { it in tagIds }.distinct().take(BillTagRules.MAX_PER_BILL)
    }

    /** The category and subcategory named, if they are shown ones of [kind]; a subcategory alone brings its parent. */
    private fun category(item: JsonObject, kind: BillCategoryKind): Pair<Long, Long?>? {
        fun usable(id: Long?) = id?.let(byId::get)?.takeIf { it.kind == kind && !it.hidden && it in shown }
        val named = usable(id(item, "category_id"))
        val sub = usable(id(item, "sub_category_id"))?.takeIf { it.parentId != null }
        return when {
            sub != null && (named == null || named.id == sub.parentId) -> usable(sub.parentId)?.let { it.id to sub.id }
            named == null -> null
            named.parentId != null -> usable(named.parentId)?.let { it.id to named.id }
            else -> named.id to null
        }
    }

    /** The default category of [kind] from the settings, else the catch-all one the app always keeps. */
    private fun defaultCategory(kind: BillCategoryKind): Pair<Long?, Long?> {
        val chosen = (if (kind == BillCategoryKind.EXPENSE) settings.defaultExpenseCategoryId else settings.defaultIncomeCategoryId)
            ?.let(byId::get)?.takeIf { it.kind == kind && !it.hidden }
        if (chosen != null) return if (chosen.parentId == null) chosen.id to null else chosen.parentId to chosen.id
        val (parentKey, subKey) = BillCategoryPresets.fallback(kind)
        val parent = byId.values.firstOrNull { it.kind == kind && it.parentId == null && it.builtinKey == parentKey }
        val sub = subKey?.let { key -> byId.values.firstOrNull { it.parentId == parent?.id && it.builtinKey == key } }
        // Without the preset (renamed keys stay; only a broken list lacks it) the first shown category of the kind.
        return if (parent != null) parent.id to sub?.id
            else shown.filter { it.kind == kind && it.parentId == null }.minByOrNull { it.sortOrder }?.id to null
    }

    private fun remembered(categoryId: Long?): Long? =
        categoryId?.let(byId::get)?.lastCashAccountId?.takeIf { it in knownAccounts }

    private fun time(item: JsonObject, flags: MutableSet<AiDraftFlag>): LocalDateTime {
        val raw = text(item, "occurred_at")?.trim()?.takeIf { it.isNotEmpty() } ?: return now
        val value = parseTime(raw)
        if (value == null || kotlin.math.abs(ChronoUnit.DAYS.between(now, value)) > AiRules.MAX_TIME_DAYS) {
            flags += AiDraftFlag.TIME
            return now
        }
        return value
    }

    private fun parseTime(raw: String): LocalDateTime? {
        val text = raw.replace(' ', 'T').removeSuffix("Z")
        if (text.length == 10) return runCatching { LocalDate.parse(text) }.getOrNull()?.atTime(dayTime)
        return runCatching { LocalDateTime.parse(text.take(19)) }.getOrNull()?.withSecond(0)?.withNano(0)
            ?: runCatching { LocalDateTime.parse(text.take(16)) }.getOrNull()
    }

    private fun currency(code: String?): String? =
        code?.trim()?.uppercase()?.takeIf { c -> Currency.supported.any { it.code == c } }

    /** A decimal amount in [currency]'s minor units, rounded to its places; null when it is not a number. */
    private fun amount(item: JsonObject, key: String, currency: String): Long? =
        decimal(item, key)?.let { minorOf(it, currency) }

    /** A positive decimal field parsed safely; null when missing, non-positive, or out of range. */
    private fun decimal(item: JsonObject, key: String): BigDecimal? =
        decimalOf((item[key] as? JsonPrimitive)?.contentOrNull)

    /** A rate the user gave: a positive number within reason, else nothing. */
    private fun rate(item: JsonObject): BigDecimal? =
        (item["rate"] as? JsonPrimitive)?.contentOrNull?.trim()?.replace(",", "")?.toBigDecimalOrNull()
            ?.takeIf { it.signum() > 0 && it < MAX_RATE }?.stripTrailingZeros()

    private fun text(item: JsonObject, key: String): String? = (item[key] as? JsonPrimitive)?.contentOrNull

    private fun id(item: JsonObject, key: String): Long? = (item[key] as? JsonPrimitive)?.contentOrNull?.trim()
        ?.let { it.toLongOrNull() ?: it.toBigDecimalOrNull()?.takeIf { d -> d.stripTrailingZeros().scale() <= 0 }?.toLong() }

    private fun bool(item: JsonObject, key: String): Boolean = (item[key] as? JsonPrimitive)?.let {
        it.booleanOrNull ?: (it.contentOrNull?.lowercase() == "true")
    } ?: false

    internal companion object {
        private const val DEFAULT_CURRENCY = "CNY"
        private const val MAX_ACCOUNT_CANDIDATES = 6
        /** Far above any real bill, so a stray number never overflows the arithmetic after it. */
        private val MAX_MINOR: Long = BigDecimal("1e15").toLong()
        private val MAX_RATE: BigDecimal = BigDecimal("1e9")
        private val MAX_DECIMAL: BigDecimal = BigDecimal("1e15")

        internal fun decimalOf(raw: String?): BigDecimal? =
            raw?.trim()?.replace(",", "")?.toBigDecimalOrNull()
                ?.takeIf { it.signum() > 0 && it < MAX_DECIMAL }

        internal fun minorOf(value: BigDecimal, currencyCode: String): Long? {
            val digits = Currency.supported.firstOrNull { it.code == currencyCode }?.fraction_digits ?: 2
            return runCatching { value.setScale(digits, RoundingMode.HALF_UP).movePointRight(digits).longValueExact() }
                .getOrNull()
                ?.takeIf { it > 0 && it < MAX_MINOR }
        }
    }
}
