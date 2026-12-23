package dev.valnook.feature.ai

import dev.valnook.domain.ai.AiBillDraft
import dev.valnook.domain.ai.AiRepeatDraft
import dev.valnook.domain.fx.FxContext
import dev.valnook.domain.model.AppSettings
import dev.valnook.domain.model.Bill
import dev.valnook.domain.model.BillCategory
import dev.valnook.domain.model.BillCategoryKind
import dev.valnook.domain.model.BillDraft
import dev.valnook.domain.model.BillRateSource
import dev.valnook.domain.model.BillTag
import dev.valnook.domain.model.BillType
import dev.valnook.domain.model.Currency
import dev.valnook.domain.model.OperationResult
import dev.valnook.domain.model.RecurringBill
import dev.valnook.domain.model.RecurringState
import dev.valnook.domain.model.RepeatRule
import dev.valnook.domain.model.RepeatUnit
import dev.valnook.domain.repository.BillAccountChoice
import dev.valnook.domain.repository.BillPrefillFields
import dev.valnook.domain.repository.BillPrefillFigures
import dev.valnook.domain.repository.BillPrefiller
import dev.valnook.domain.repository.BillRepository
import dev.valnook.domain.repository.DeleteBill
import dev.valnook.domain.repository.DeleteRecurringBill
import dev.valnook.domain.repository.FinancialCommand
import dev.valnook.domain.repository.FinancialCommands
import dev.valnook.domain.repository.RecurringBillRepository
import dev.valnook.domain.repository.SaveBill
import dev.valnook.domain.repository.SaveRecurringBill
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.reflect.Proxy
import java.math.BigDecimal
import java.time.Clock
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.ZoneOffset

class AiDraftSaverTest {
    private val cny = Currency.of("CNY")
    private val liveTag = BillTag(1L, "Sub", "blue", 1, false, 1)
    private val sampleCategory = BillCategory(10L, BillCategoryKind.EXPENSE, null, null, "Media", "icon", "blue", 1, false, null, 1)

    private fun fakeBills(): BillRepository = Proxy.newProxyInstance(
        BillRepository::class.java.classLoader,
        arrayOf(BillRepository::class.java),
    ) { _, method, _ ->
        when (method.name) {
            "observeAccountChoices" -> flowOf(emptyList<BillAccountChoice>())
            "observeTags" -> flowOf(listOf(liveTag))
            "observeCategories" -> flowOf(listOf(sampleCategory))
            "storedRatesOn" -> emptyMap<String, BigDecimal>()
            "observeBill" -> flowOf(null as Bill?)
            else -> throw UnsupportedOperationException("Unexpected call: ${method.name}")
        }
    } as BillRepository

    private fun fakeRecurring(item: RecurringBill? = null): RecurringBillRepository = Proxy.newProxyInstance(
        RecurringBillRepository::class.java.classLoader,
        arrayOf(RecurringBillRepository::class.java),
    ) { _, method, _ ->
        when (method.name) {
            "observe" -> flowOf(item)
            else -> throw UnsupportedOperationException("Unexpected call: ${method.name}")
        }
    } as RecurringBillRepository

    private class RecordingCommands : FinancialCommands {
        val commands = mutableListOf<FinancialCommand>()
        val results = mutableMapOf<String, OperationResult>()
        val executed: Boolean get() = commands.isNotEmpty()
        override suspend fun execute(command: FinancialCommand): OperationResult {
            commands += command
            val result = when (command) {
                is SaveBill -> OperationResult("BILL", 42L)
                is SaveRecurringBill -> OperationResult("RECURRING_BILL", 99L)
                is DeleteRecurringBill -> OperationResult("RECURRING_BILL", command.recurringId)
                is DeleteBill -> OperationResult("BILL", command.billId)
                else -> OperationResult("OTHER", 1L)
            }
            results[command.operation_id] = result
            return result
        }

        override suspend fun operationResult(operationId: String): OperationResult? = results[operationId]
    }

    private val prefiller = object : BillPrefiller {
        override fun encode(fields: BillPrefillFields, accounts: List<BillAccountChoice>, baseCurrency: String?): String =
            "prefill:${fields.cashAccountId}"

        override fun figures(fields: BillPrefillFields, accounts: List<BillAccountChoice>, settings: AppSettings,
            fx: FxContext, dayRates: Map<String, BigDecimal>): BillPrefillFigures =
            throw UnsupportedOperationException()

        override fun draft(fields: BillPrefillFields, accounts: List<BillAccountChoice>, settings: AppSettings,
            fx: FxContext, dayRates: Map<String, BigDecimal>, zone: ZoneId): BillDraft? =
            if (fields.cashAccountId == null && fields.categoryId == null) null
            else BillDraft(fields.type, 0L, fields.amountMinor ?: 0L, fields.currencyCode.orEmpty(),
                cashAccountId = fields.cashAccountId, accountAmountMinor = fields.amountMinor ?: 0L,
                rate = BigDecimal.ONE, rateSource = BillRateSource.SAME,
                categoryId = fields.categoryId, tagIds = fields.tagIds)
    }

    private val clock = Clock.fixed(Instant.parse("2026-12-21T08:00:00Z"), ZoneOffset.UTC)

    @Test fun save_opens_editor_instead_of_saving_when_account_candidates_are_unpicked() = runTest {
        val commands = RecordingCommands()
        val saver = AiDraftSaver(
            bills = fakeBills(),
            commands = commands,
            settings = flowOf(AppSettings()),
            fx = flowOf(FxContext()),
            clock = clock,
            images = null,
            prefiller = prefiller,
        )
        val draft = AiBillDraft(
            type = BillType.EXPENSE,
            amountMinor = 500,
            currencyCode = "CNY",
            occurredAt = LocalDateTime.of(2026, 12, 21, 12, 0),
            cashAccountId = null,
            accountCandidates = listOf(10L, 11L),
        )
        val outcome = saver.save(draft, emptyList(), "op-1")
        assertTrue(outcome is AiSaveOutcome.Open)
        assertEquals("prefill:null", (outcome as AiSaveOutcome.Open).prefill)
        assertFalse(commands.executed)
    }

    @Test fun repeat_draft_now_saves_bill_then_recurring_with_live_tags_and_startFromBillId() = runTest {
        val commands = RecordingCommands()
        val saver = AiDraftSaver(fakeBills(), commands, flowOf(AppSettings()), flowOf(FxContext()),
            clock, null, prefiller, fakeRecurring())
        val draft = AiBillDraft(
            type = BillType.EXPENSE,
            amountMinor = 2500,
            currencyCode = "CNY",
            categoryId = 10L,
            cashAccountId = 5L,
            occurredAt = LocalDateTime.of(2026, 12, 21, 7, 0),
            occurredAtMs = Instant.parse("2026-12-21T07:00:00Z").toEpochMilli(),
            tagIds = listOf(1L, 999L),
            repeat = AiRepeatDraft(RepeatUnit.MONTH, every = 1, name = "Streaming"),
        )
        val outcome = saver.save(draft, emptyList(), "op-repeat-now")
        assertEquals(AiSaveOutcome.Saved(42L, 99L), outcome)
        val savedBill = commands.commands[0] as SaveBill
        assertEquals(listOf(1L), savedBill.draft.tagIds)
        val savedRecurring = commands.commands[1] as SaveRecurringBill
        assertEquals(42L, savedRecurring.draft.startFromBillId)
        assertEquals(listOf(1L), savedRecurring.draft.tagIds)
        assertFalse(savedRecurring.draft.backfill)
    }

    @Test fun repeat_draft_in_future_creates_only_recurring_bill_and_undo_deletes_both() = runTest {
        val commands = RecordingCommands()
        val recItem = RecurringBill(99L, "u99", "Future", BillType.EXPENSE, 2500, cny, 5L, null, null, "",
            10L, null, "", true, false, RepeatRule(RepeatUnit.MONTH, 1, 20809L), 0, 20809L,
            RecurringState.ACTIVE, null, null, 3L, 0L, 0L)
        val saver = AiDraftSaver(fakeBills(), commands, flowOf(AppSettings()), flowOf(FxContext()),
            clock, null, prefiller, fakeRecurring(recItem))
        val future = AiBillDraft(
            type = BillType.EXPENSE,
            amountMinor = 2500,
            currencyCode = "CNY",
            categoryId = 10L,
            cashAccountId = 5L,
            occurredAt = LocalDateTime.of(2026, 12, 25, 9, 0),
            occurredAtMs = Instant.parse("2026-12-25T09:00:00Z").toEpochMilli(),
            repeat = AiRepeatDraft(RepeatUnit.MONTH, every = 1, name = "Future"),
        )
        val outcome = saver.save(future, emptyList(), "op-future")
        assertEquals(AiSaveOutcome.Saved(null, 99L), outcome)
        assertEquals(1, commands.commands.size)
        val recCmd = commands.commands[0] as SaveRecurringBill
        assertNull(recCmd.draft.startFromBillId)
        assertEquals(AiSavedIds(null, 99L), saver.savedAs("op-future"))

        assertTrue(saver.delete(null, 99L))
        assertTrue(commands.commands.last() is DeleteRecurringBill)
    }

    @Test fun cross_currency_stated_amount_saves_with_derived_rate_and_exact_minor() = runTest {
        val hkdAccount = BillAccountChoice(
            5L, 1L, "Bank", "HKD", Currency.of("HKD"), 100_000, false, null, false, 0, true, 1, 1, "bank", null,
        )
        val baseBills = fakeBills()
        val billsWithHkd = object : BillRepository by baseBills {
            override fun observeAccountChoices() = flowOf(listOf(hkdAccount))
        }
        val fxPrefiller = object : BillPrefiller {
            override fun encode(fields: BillPrefillFields, accounts: List<BillAccountChoice>, baseCurrency: String?) =
                "prefill:${fields.accountAmountMinor}"

            override fun figures(
                fields: BillPrefillFields,
                accounts: List<BillAccountChoice>,
                settings: AppSettings,
                fx: FxContext,
                dayRates: Map<String, BigDecimal>,
            ): BillPrefillFigures = BillPrefillFigures(
                currency = Currency.of("USD"),
                accountCurrency = Currency.of("HKD"),
                toCurrency = null,
                amountMinor = fields.amountMinor,
                discountMinor = fields.discountMinor,
                convertedMinor = fields.accountAmountMinor,
                rate = BigDecimal("7.9562"),
                rateSource = BillRateSource.DERIVED,
                crossCurrency = true,
                missingRate = false,
            )

            override fun draft(
                fields: BillPrefillFields,
                accounts: List<BillAccountChoice>,
                settings: AppSettings,
                fx: FxContext,
                dayRates: Map<String, BigDecimal>,
                zone: ZoneId,
            ): BillDraft = BillDraft(
                fields.type, 0L, fields.amountMinor ?: 0L, fields.currencyCode.orEmpty(),
                cashAccountId = fields.cashAccountId, accountAmountMinor = fields.accountAmountMinor ?: 0L,
                rate = BigDecimal("7.9562"), rateSource = BillRateSource.DERIVED,
                categoryId = fields.categoryId, tagIds = fields.tagIds,
            )
        }
        val commands = RecordingCommands()
        val saver = AiDraftSaver(billsWithHkd, commands, flowOf(AppSettings()), flowOf(FxContext()),
            clock, null, fxPrefiller, null)
        val draft = AiBillDraft(
            type = BillType.EXPENSE,
            amountMinor = 2099L,
            currencyCode = "USD",
            categoryId = 10L,
            cashAccountId = 5L,
            occurredAt = LocalDateTime.of(2026, 12, 20, 9, 0),
            occurredAtMs = Instant.parse("2026-12-20T09:00:00Z").toEpochMilli(),
            accountAmountMinor = 16700L,
            statedAccountAmount = "167",
            statedAccountCurrency = "HKD",
        )
        val money = saver.money(draft)!!
        assertEquals(16700L, money.toMinor)
        assertEquals(BillRateSource.DERIVED, money.source)
        val outcome = saver.save(draft, emptyList(), "op-fx")
        assertTrue(outcome is AiSaveOutcome.Saved)
        val saved = commands.commands.single() as SaveBill
        assertEquals(16700L, saved.draft.accountAmountMinor)
        assertEquals(BillRateSource.DERIVED, saved.draft.rateSource)
    }
}
