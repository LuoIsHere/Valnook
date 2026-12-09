package dev.valnook.app

import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Surface
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.lifecycle.ViewModelStore
import dagger.hilt.android.testing.HiltAndroidRule
import dagger.hilt.android.testing.HiltAndroidTest
import dev.valnook.app.di.AppSessionManager
import dev.valnook.designsystem.ValnookTheme
import dev.valnook.domain.model.Currency
import dev.valnook.domain.model.TermDeposit
import dev.valnook.domain.money.DecimalRules
import dev.valnook.domain.repository.CashBalanceChange
import dev.valnook.domain.repository.OpenTermDeposit
import dev.valnook.domain.repository.SaveAccount
import dev.valnook.feature.deposits.DepositDetailContent
import dev.valnook.feature.deposits.DepositDetailScreen
import dev.valnook.feature.deposits.DepositDetailViewModel
import java.time.LocalDate
import java.util.UUID
import javax.inject.Inject
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import dev.valnook.core.designsystem.R as CoreR
import dev.valnook.feature.deposits.R as DepositsR

/** A deposit is deleted from its detail page after a confirmation that says how its linked cash moves back. */
@HiltAndroidTest
class DepositDeleteUiTest {
    @get:Rule(order = 0) val hilt = HiltAndroidRule(this)
    @get:Rule(order = 1) val rule = createAndroidComposeRule<ComponentActivity>()
    @Inject lateinit var sessions: AppSessionManager
    private val store = ViewModelStore()
    private val graph get() = sessions.session.value.graph

    @Before fun prepare() { hilt.inject(); rule.useAppWindow(); rule.waitForIdle() }
    @After fun close() { rule.runOnUiThread { store.clear() } }

    private fun string(id: Int, vararg args: Any) = rule.activity.getString(id, *args)

    @Test fun deleting_a_deposit_returns_its_principal_and_leaves() {
        val parent = runBlocking { graph.commands.execute(SaveAccount(UUID.randomUUID().toString(), null, null, "Example bank", "",
            listOf(CashBalanceChange("CNY", 100_000, null, name = "Everyday savings")))).id }
        val today = LocalDate.now(graph.clock).toEpochDay()
        val deposit = runBlocking { graph.commands.execute(OpenTermDeposit(UUID.randomUUID().toString(), parent, "CNY", 40_000,
            DecimalRules.parse_e8("2"), today - 30, today + 60, true)).id }
        assertEquals(60_000L, runBlocking { graph.cash.observe_cash(parent).first().single().balance_minor })
        var left = 0
        rule.runOnUiThread {
            val vm = DepositDetailViewModel(parent, deposit, graph.deposits, graph.clock, graph.commands)
            store.put("deposit", vm)
            rule.activity.setContent {
                ValnookTheme { Surface(Modifier.fillMaxSize()) { DepositDetailScreen(vm, "Example bank", {}, {}, { left++ }) } }
            }
        }
        rule.waitUntil(10_000) { rule.onAllNodesWithTag("deposit-delete").fetchSemanticsNodes().isNotEmpty() }
        rule.onNodeWithTag("deposit-detail-list").performScrollToNode(hasTestTag("deposit-delete"))
        rule.onNodeWithTag("deposit-delete").performClick()
        rule.onNodeWithTag("deposit-delete-message").assertTextEquals(string(DepositsR.string.deposit_delete_open, "400.00 CNY"))
        rule.onNodeWithTag("deposit-delete-confirm").performClick()
        rule.waitUntil(10_000) { left == 1 }
        assertEquals(100_000L, runBlocking { graph.cash.observe_cash(parent).first().single().balance_minor })
        assertNull(runBlocking { graph.deposits.get_deposit(deposit) })
        // The page leaves rather than saying the deposit is gone.
        rule.onNodeWithText(string(CoreR.string.deposit_unavailable)).assertDoesNotExist()
    }

    @Test fun the_confirmation_names_each_cash_move_and_cancelling_keeps_the_deposit() {
        val today = LocalDate.parse("2026-10-03").toEpochDay()
        val start = LocalDate.parse("2026-01-01").toEpochDay()
        val end = LocalDate.parse("2026-04-01").toEpochDay()
        val interest = DecimalRules.interest(1_000_000, DecimalRules.parse_e8("3"), start, end)
        val settled = TermDeposit(7, 1, Currency.of("CNY"), 1_000_000, DecimalRules.parse_e8("3"), start, end, interest,
            closed = true, open_cash_linked = true, close_cash_linked = true)
        var shown by androidx.compose.runtime.mutableStateOf(settled)
        var deletes = 0
        rule.runOnUiThread { rule.activity.setContent { ValnookTheme { Surface(Modifier.fillMaxSize()) {
            DepositDetailContent(shown, today, "Example bank", {}, {}, on_delete = { deletes++ })
        } } } }
        rule.onNodeWithTag("deposit-detail-list").performScrollToNode(hasTestTag("deposit-delete"))
        rule.onNodeWithTag("deposit-delete").performClick()
        rule.onNodeWithTag("deposit-delete-message").assertTextEquals(
            string(DepositsR.string.deposit_delete_open, DecimalRules.format_display(1_000_000, 2) + " CNY") + "\n" +
                string(DepositsR.string.deposit_delete_close, DecimalRules.format_display(1_000_000 + interest, 2) + " CNY"))
        rule.onNodeWithText(string(CoreR.string.cancel)).performClick()
        rule.waitForIdle()
        assertEquals(0, deletes)
        // Linked neither way: nothing moves.
        rule.runOnUiThread { shown = settled.copy(open_cash_linked = false, close_cash_linked = false) }
        rule.waitForIdle()
        rule.onNodeWithTag("deposit-delete").performClick()
        rule.onNodeWithTag("deposit-delete-message").assertTextEquals(string(DepositsR.string.deposit_delete_unchanged))
        rule.onNodeWithTag("deposit-delete-confirm").performClick()
        rule.waitForIdle()
        assertEquals(1, deletes)
    }
}
