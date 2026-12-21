package dev.valnook.feature.ai

import dev.valnook.domain.ai.AiBillDraft
import dev.valnook.domain.fx.FxContext
import dev.valnook.domain.model.AppSettings
import dev.valnook.domain.model.BillDraft
import dev.valnook.domain.model.BillType
import dev.valnook.domain.model.OperationResult
import dev.valnook.domain.repository.BillAccountChoice
import dev.valnook.domain.repository.BillPrefillFields
import dev.valnook.domain.repository.BillPrefillFigures
import dev.valnook.domain.repository.BillPrefiller
import dev.valnook.domain.repository.BillRepository
import dev.valnook.domain.repository.FinancialCommand
import dev.valnook.domain.repository.FinancialCommands
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
    private fun fakeBills(): BillRepository = Proxy.newProxyInstance(
        BillRepository::class.java.classLoader,
        arrayOf(BillRepository::class.java),
    ) { _, method, _ ->
        when (method.name) {
            "observeAccountChoices", "observeTags" -> flowOf(emptyList<Any>())
            else -> throw UnsupportedOperationException("Unexpected call: ${method.name}")
        }
    } as BillRepository

    private class RecordingCommands : FinancialCommands {
        var executed = false
        override suspend fun execute(command: FinancialCommand): OperationResult {
            executed = true
            return OperationResult("SAVE_BILL", 42L)
        }
    }

    private val prefiller = object : BillPrefiller {
        override fun encode(fields: BillPrefillFields, accounts: List<BillAccountChoice>, baseCurrency: String?): String =
            "prefill:${fields.cashAccountId}"

        override fun figures(fields: BillPrefillFields, accounts: List<BillAccountChoice>, settings: AppSettings,
            fx: FxContext, dayRates: Map<String, BigDecimal>): BillPrefillFigures =
            throw UnsupportedOperationException()

        override fun draft(fields: BillPrefillFields, accounts: List<BillAccountChoice>, settings: AppSettings,
            fx: FxContext, dayRates: Map<String, BigDecimal>, zone: ZoneId): BillDraft? =
            throw UnsupportedOperationException("draft() must not be called while candidates remain unpicked")
    }

    @Test fun save_opens_editor_instead_of_saving_when_account_candidates_are_unpicked() = runTest {
        val commands = RecordingCommands()
        val saver = AiDraftSaver(
            bills = fakeBills(),
            commands = commands,
            settings = flowOf(AppSettings()),
            fx = flowOf(FxContext()),
            clock = Clock.fixed(Instant.parse("2026-12-21T00:00:00Z"), ZoneOffset.UTC),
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
}
