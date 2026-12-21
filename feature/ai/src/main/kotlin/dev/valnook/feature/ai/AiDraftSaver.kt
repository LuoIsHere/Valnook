package dev.valnook.feature.ai

import dev.valnook.domain.ai.AiBillDraft
import dev.valnook.domain.fx.FxContext
import dev.valnook.domain.model.*
import dev.valnook.domain.repository.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.math.BigDecimal
import java.math.MathContext
import java.time.Clock
import java.time.Instant
import java.util.UUID

/**
 * A draft across currencies: [fromMinor] of [from] (what is paid, or what leaves in a transfer) and, at the rate
 * the bill would get, [toMinor] of [to] (what the account moves, or what arrives); [missingRate] when there is none.
 * [given] when that rate came from the user (a rate, or the amount charged or received): [rate] is it, and [farOff]
 * when it is more than [AiDraftSaver.FAR_OFF] away from the app's own rate, perhaps said the other way round.
 */
data class AiDraftMoney(val from: String, val fromDigits: Int, val fromMinor: Long?, val to: String, val toDigits: Int,
    val toMinor: Long?, val missingRate: Boolean, val given: Boolean = false, val rate: BigDecimal? = null,
    val source: BillRateSource? = null, val farOff: Boolean = false)

/** A saved bill as a card shows it, and the pictures it has. */
data class AiSavedBill(val draft: AiBillDraft, val images: List<BillImage>)

/** Ids produced when confirming an AI draft (a bill, a recurring bill, or both). */
data class AiSavedIds(val billId: Long?, val recurringId: Long?)

/** What confirming a draft came to. */
sealed interface AiSaveOutcome {
    data class Saved(val billId: Long?, val recurringId: Long? = null) : AiSaveOutcome
    /** The bill page would not save it as it is (no amount, no rate…): it opens there, filled in. */
    data class Open(val prefill: String) : AiSaveOutcome
    /** A recurring draft needs to be completed in the recurring bill editor. */
    data class OpenRecurring(val prefill: String) : AiSaveOutcome
    data class Failed(val code: ErrorCode?) : AiSaveOutcome
}

/** Saves AI drafts exactly as the bill page saves a form, and takes a saved one back. */
class AiDraftSaver(
    private val bills: BillRepository,
    private val commands: FinancialCommands,
    private val settings: Flow<AppSettings>,
    private val fx: Flow<FxContext>,
    private val clock: Clock,
    private val images: BillImageLibrary?,
    /** The bill page's handling of a filled-in bill, so drafts open and save exactly as there. */
    private val prefiller: BillPrefiller,
    private val recurring: RecurringBillRepository? = null,
) {
    /** [draft] as the bill page's fields, with [pictures] that are still on this device. */
    private suspend fun fields(draft: AiBillDraft, pictures: List<BillImage>): BillPrefillFields {
        val library = images
        val kept = if (library == null) emptyList()
            else pictures.filter { runCatching { library.place(it.key) }.getOrNull() == BillImagePlace.DEVICE }
        val occurredAt = draft.occurredAtMs?.let { java.time.Instant.ofEpochMilli(it).atZone(clock.zone).toLocalDateTime() }
            ?: draft.occurredAt
        return BillPrefillFields(draft.type, draft.amountMinor, draft.currencyCode, occurredAt,
            draft.discountMinor, draft.cashAccountId, draft.toCashAccountId, draft.categoryId, draft.subCategoryId,
            draft.note, draft.counterparty, draft.reimbursable, kept, draft.toAmountMinor, draft.rate,
            draft.accountAmountMinor, draft.tagIds)
    }

    /**
     * What saving [draft] would move, worked out as saving does: across currencies the account's side at the rate
     * the bill would get (that day's stored rate, else the current or manual one), or that no rate is there.
     */
    suspend fun money(draft: AiBillDraft): AiDraftMoney? = runCatching {
        val appSettings = settings.first()
        val occurredDate = (draft.occurredAtMs?.let { java.time.Instant.ofEpochMilli(it).atZone(clock.zone).toLocalDateTime() }
            ?: draft.occurredAt).toLocalDate()
        val dayRates = appSettings.baseCurrency?.let { base ->
            runCatching { bills.storedRatesOn(base.code, occurredDate) }.getOrDefault(emptyMap())
        }.orEmpty()
        val preview = prefiller.figures(fields(draft, emptyList()), bills.observeAccountChoices().first(), appSettings,
            fx.first(), dayRates)
        if (!preview.crossCurrency) return@runCatching null
        val from = (if (draft.type == BillType.TRANSFER) preview.accountCurrency else preview.currency) ?: return@runCatching null
        val to = (if (draft.type == BillType.TRANSFER) preview.toCurrency else preview.accountCurrency) ?: return@runCatching null
        val given = preview.rateSource == BillRateSource.ONE_TIME || preview.rateSource == BillRateSource.DERIVED
        val reference = if (given) BillRates.suggest(from, to, appSettings, fx.first(), dayRates)?.rate else null
        val rate = preview.rate
        val farOff = reference != null && reference.signum() > 0 && rate != null &&
            (rate.divide(reference, MathContext.DECIMAL64) - BigDecimal.ONE).abs() > FAR_OFF
        AiDraftMoney(from.code, from.fraction_digits, preview.amountMinor?.let { it - preview.discountMinor },
            to.code, to.fraction_digits, preview.convertedMinor?.takeIf { !preview.missingRate }, preview.missingRate,
            given, rate, preview.rateSource, farOff)
    }.getOrNull()

    suspend fun prefill(draft: AiBillDraft, pictures: List<BillImage>): String = prefiller.encode(fields(draft, pictures),
        bills.observeAccountChoices().first(), settings.first().baseCurrency?.code)

    /** Encodes a recurring draft for `RecurringBillEditorViewModel`. */
    fun recurringPrefill(draft: AiBillDraft, categories: Map<Long, BillCategory>, english: Boolean): String {
        val repeat = requireNotNull(draft.repeat)
        val localTime = draft.occurredAtMs?.let { Instant.ofEpochMilli(it).atZone(clock.zone).toLocalDateTime() }
            ?: draft.occurredAt
        val anchorDay = localTime.toLocalDate().toEpochDay()
        val timeMinutes = localTime.hour * 60 + localTime.minute
        val todayEpochDay = Instant.ofEpochMilli(clock.millis()).atZone(clock.zone).toLocalDate().toEpochDay()
        val rule = RepeatRule(repeat.unit, repeat.every, anchorDay, repeat.monthEnd, timeMinutes,
            repeat.endEpochDay, repeat.endCount)
        val backfill = RecurringSchedule.countBefore(rule, 0, todayEpochDay) == 1
        val transferKind = if (draft.type == BillType.TRANSFER) transferKindOf(draft) else null
        val netAmount = draft.amountMinor?.let { (it - draft.discountMinor).coerceAtLeast(0L) }
        val catName = (draft.subCategoryId ?: draft.categoryId)?.let(categories::get)?.name(english).orEmpty()
        val name = RecurringBillRules.truncateName(
            repeat.name.ifBlank { draft.note.trim() }.ifBlank { catName },
        )
        return JsonObject(buildMap {
            put("name", JsonPrimitive(name))
            put("type", JsonPrimitive(draft.type.name))
            netAmount?.let { put("amountMinor", JsonPrimitive(it)) }
            put("currencyCode", JsonPrimitive(draft.currencyCode))
            draft.cashAccountId?.let { put("cashAccountId", JsonPrimitive(it)) }
            draft.toCashAccountId?.let { put("toCashAccountId", JsonPrimitive(it)) }
            transferKind?.let { put("transferKind", JsonPrimitive(it.name)) }
            if (draft.counterparty.isNotBlank()) put("counterparty", JsonPrimitive(draft.counterparty))
            draft.categoryId?.let { put("categoryId", JsonPrimitive(it)) }
            draft.subCategoryId?.let { put("subCategoryId", JsonPrimitive(it)) }
            if (draft.note.isNotBlank()) put("note", JsonPrimitive(draft.note))
            put("countInStats", JsonPrimitive(draft.type != BillType.TRANSFER && !draft.reimbursable))
            put("reimbursable", JsonPrimitive(draft.type == BillType.EXPENSE && draft.reimbursable))
            if (draft.tagIds.isNotEmpty()) put("tagIds", JsonArray(draft.tagIds.map(::JsonPrimitive)))
            put("unit", JsonPrimitive(repeat.unit.name))
            put("every", JsonPrimitive(repeat.every))
            put("anchorEpochDay", JsonPrimitive(anchorDay))
            put("monthEnd", JsonPrimitive(repeat.monthEnd))
            put("timeMinutes", JsonPrimitive(timeMinutes))
            repeat.endEpochDay?.let { put("endEpochDay", JsonPrimitive(it)) }
            repeat.endCount?.let { put("endCount", JsonPrimitive(it)) }
            put("backfill", JsonPrimitive(backfill))
        }).toString()
    }

    /**
     * Saves [draft] under [operationId]; a save that already went through under it is found instead of repeated. A
     * tag deleted since the draft was made is left off. Repeat drafts dated in the future create only the recurring
     * bill; those dated now or earlier save the bill as occurrence 0 and start the recurring bill from it.
     */
    suspend fun save(draft: AiBillDraft, pictures: List<BillImage>, operationId: String): AiSaveOutcome = try {
        savedAs(operationId)?.let { AiSaveOutcome.Saved(it.billId, it.recurringId) } ?: run {
            val liveTags = if (draft.tagIds.isEmpty()) emptySet() else bills.observeTags().first().map { it.id }.toSet()
            val cleanDraft = draft.copy(tagIds = draft.tagIds.filter { it in liveTags })
            if (cleanDraft.repeat != null && recurring != null) {
                saveRecurring(cleanDraft, pictures, operationId)
            } else {
                saveSingleBill(cleanDraft, pictures, operationId)
            }
        }
    } catch (cancelled: CancellationException) { throw cancelled }
    catch (error: DomainException) { AiSaveOutcome.Failed(error.code) }
    catch (_: Exception) { AiSaveOutcome.Failed(null) }

    private suspend fun saveSingleBill(draft: AiBillDraft, pictures: List<BillImage>, operationId: String): AiSaveOutcome {
        val fields = fields(draft, pictures)
        val accounts = bills.observeAccountChoices().first()
        val appSettings = settings.first()
        // Never save a draft with unresolved candidate accounts as a no-account bill.
        if (draft.needsAccountPick) {
            return AiSaveOutcome.Open(prefiller.encode(fields, accounts, appSettings.baseCurrency?.code))
        }
        val occurredDate = (draft.occurredAtMs?.let { Instant.ofEpochMilli(it).atZone(clock.zone).toLocalDateTime() }
            ?: draft.occurredAt).toLocalDate()
        val dayRates = appSettings.baseCurrency?.let { base ->
            runCatching { bills.storedRatesOn(base.code, occurredDate) }.getOrDefault(emptyMap())
        }.orEmpty()
        val bill = prefiller.draft(fields, accounts, appSettings, fx.first(), dayRates, clock.zone)
        return if (bill == null) AiSaveOutcome.Open(prefiller.encode(fields, accounts, appSettings.baseCurrency?.code))
        else AiSaveOutcome.Saved(commands.execute(SaveBill(operationId, null, null, bill)).id, null)
    }

    private suspend fun saveRecurring(draft: AiBillDraft, pictures: List<BillImage>, operationId: String): AiSaveOutcome {
        val repeat = requireNotNull(draft.repeat)
        val categories = bills.observeCategories().first().associateBy { it.id }
        val localTime = draft.occurredAtMs?.let { Instant.ofEpochMilli(it).atZone(clock.zone).toLocalDateTime() }
            ?: draft.occurredAt
        val occurredAtMs = draft.occurredAtMs ?: localTime.atZone(clock.zone).toInstant().toEpochMilli()
        val anchorDay = localTime.toLocalDate().toEpochDay()
        val timeMinutes = localTime.hour * 60 + localTime.minute
        val todayEpochDay = Instant.ofEpochMilli(clock.millis()).atZone(clock.zone).toLocalDate().toEpochDay()
        val transfer = draft.type == BillType.TRANSFER
        val netMinor = draft.amountMinor?.let { it - draft.discountMinor }?.takeIf { it > 0L }
        if (draft.needsAccountPick || netMinor == null ||
            (transfer && draft.cashAccountId == null && draft.toCashAccountId == null) ||
            (!transfer && draft.categoryId == null)
        ) {
            return AiSaveOutcome.OpenRecurring(recurringPrefill(draft, categories, english = false))
        }
        val catName = (draft.subCategoryId ?: draft.categoryId)?.let(categories::get)?.let { it.customName ?: it.builtinKey.orEmpty() }
            .orEmpty()
        val name = RecurringBillRules.truncateName(
            repeat.name.ifBlank { draft.note.trim() }.ifBlank { catName }.ifBlank { "Recurring" },
        )
        val rule = RepeatRule(repeat.unit, repeat.every, anchorDay, repeat.monthEnd, timeMinutes,
            repeat.endEpochDay, repeat.endCount)
        val baseTemplate = RecurringBillDraft(
            name = name,
            type = draft.type,
            amountMinor = netMinor,
            currencyCode = draft.currencyCode,
            cashAccountId = draft.cashAccountId,
            toCashAccountId = draft.toCashAccountId,
            transferKind = if (transfer) transferKindOf(draft) else null,
            counterparty = draft.counterparty,
            categoryId = if (transfer) null else draft.categoryId,
            subCategoryId = if (transfer) null else draft.subCategoryId,
            note = draft.note,
            countInStats = !transfer && !draft.reimbursable,
            reimbursable = draft.type == BillType.EXPENSE && draft.reimbursable,
            tagIds = draft.tagIds,
            rule = rule,
            backfill = false,
            startFromBillId = null,
        )
        if (occurredAtMs > clock.millis()) {
            val recurringId = commands.execute(
                SaveRecurringBill(operationId, null, null, baseTemplate, todayEpochDay),
            ).id
            return AiSaveOutcome.Saved(null, recurringId)
        }
        val fields = fields(draft, pictures)
        val accounts = bills.observeAccountChoices().first()
        val appSettings = settings.first()
        val dayRates = appSettings.baseCurrency?.let { base ->
            runCatching { bills.storedRatesOn(base.code, localTime.toLocalDate()) }.getOrDefault(emptyMap())
        }.orEmpty()
        val bill = prefiller.draft(fields, accounts, appSettings, fx.first(), dayRates, clock.zone)
            ?: return AiSaveOutcome.OpenRecurring(recurringPrefill(draft, categories, english = false))
        val billId = commands.execute(SaveBill(operationId, null, null, bill)).id
        return try {
            val recurringId = commands.execute(
                SaveRecurringBill(
                    "$operationId$RECURRING_OP_SUFFIX",
                    null,
                    null,
                    baseTemplate.copy(startFromBillId = billId),
                    todayEpochDay,
                ),
            ).id
            AiSaveOutcome.Saved(billId, recurringId)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: DomainException) {
            delete(billId, null)
            AiSaveOutcome.Failed(error.code)
        } catch (_: Exception) {
            delete(billId, null)
            AiSaveOutcome.Failed(null)
        }
    }

    private fun transferKindOf(draft: AiBillDraft): TransferKind = when {
        draft.cashAccountId != null && draft.toCashAccountId != null -> TransferKind.INTERNAL
        draft.cashAccountId != null -> TransferKind.TO_EXTERNAL
        else -> TransferKind.FROM_EXTERNAL
    }

    companion object {
        /** How far a rate the user gave may be from the app's own before the card asks to check it. */
        val FAR_OFF: BigDecimal = BigDecimal("0.3")
        const val RECURRING_OP_SUFFIX = ":recurring"
    }

    /**
     * Bill [billId] as it is now, as a card shows it: what was charged or received across currencies is given, so the
     * card shows the bill's own figures, and the checks' flags are gone (the user saw it). Null when the bill is gone.
     */
    suspend fun billNow(billId: Long): AiSavedBill? {
        val bill = bills.observeBill(billId).first() ?: return null
        val cross = bill.type != BillType.TRANSFER && bill.currency != bill.accountCurrency
        val transferCross = bill.type == BillType.TRANSFER && bill.toCurrency != null && bill.toCurrency != bill.currency
        val draft = AiBillDraft(bill.type, bill.amountMinor, bill.currency.code, bill.discountMinor, bill.categoryId,
            bill.subCategoryId, bill.cashAccountId, bill.toCashAccountId,
            java.time.Instant.ofEpochMilli(bill.occurredAtMs).atZone(clock.zone).toLocalDateTime(), bill.note,
            bill.counterparty, bill.reimbursable, toAmountMinor = bill.toAmountMinor?.takeIf { transferCross },
            accountAmountMinor = bill.accountAmountMinor.takeIf { cross }, tagIds = bill.tagIds,
            occurredAtMs = bill.occurredAtMs)
        return AiSavedBill(draft, bills.observeImages(billId).first())
    }

    /** The bill and/or recurring bill saved under [operationId], if any. */
    suspend fun savedAs(operationId: String): AiSavedIds? = runCatching {
        val primary = commands.operationResult(operationId) ?: return@runCatching null
        when (primary.kind) {
            "RECURRING_BILL" -> AiSavedIds(null, primary.id)
            else -> {
                val rec = runCatching { commands.operationResult("$operationId$RECURRING_OP_SUFFIX")?.id }.getOrNull()
                AiSavedIds(primary.id, rec)
            }
        }
    }.getOrNull()

    /** Deletes recurring bill [recurringId] and/or bill [billId] again; true when all requested items are gone. */
    suspend fun delete(billId: Long?, recurringId: Long? = null): Boolean = try {
        if (recurringId != null && recurring != null) {
            val item = recurring.observe(recurringId).first()
            if (item != null) {
                commands.execute(DeleteRecurringBill(UUID.randomUUID().toString(), recurringId, item.revision))
            }
        }
        if (billId != null) {
            val bill = bills.observeBill(billId).first()
            if (bill != null) commands.execute(DeleteBill(UUID.randomUUID().toString(), billId, bill.revision))
        }
        true
    } catch (cancelled: CancellationException) { throw cancelled }
    catch (_: Exception) { false }
}
