package dev.valnook.app

import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.material3.Surface
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import dagger.hilt.android.testing.HiltAndroidRule
import dagger.hilt.android.testing.HiltAndroidTest
import dev.valnook.designsystem.ValnookTheme
import dev.valnook.domain.model.CashEntry
import dev.valnook.domain.model.CashEntryTrade
import dev.valnook.domain.model.CashSource
import dev.valnook.domain.model.Currency
import dev.valnook.domain.model.Direction
import dev.valnook.feature.cash.CashDayGroup
import dev.valnook.feature.cash.CashEntryDetailContent
import org.junit.Before
import org.junit.Rule
import org.junit.Test

/**
 * Cash a trade moved reads as the trade, "Buy <instrument>", with its details; once the instrument is deleted, as its
 * buy or sale, with no trade left to open.
 */
@HiltAndroidTest
class DeletedInstrumentCashUiTest {
    @get:Rule(order = 0) val hilt = HiltAndroidRule(this)
    @get:Rule(order = 1) val rule = createAndroidComposeRule<ComponentActivity>()

    @Before fun prepare() { hilt.inject(); rule.useAppWindow(); rule.waitForIdle() }

    private fun entry(delta: Long, source: CashSource) =
        CashEntry(1, 1, Currency.of("CNY"), delta, 0, source, null, null, "", 1)

    private fun show(entry: CashEntry) {
        rule.runOnUiThread { rule.activity.setContent { ValnookTheme { Surface { CashEntryDetailContent(entry, "合成账户") {} } } } }
        rule.waitForIdle()
    }

    @Test fun a_deleted_instruments_cash_names_its_side_and_offers_nothing_to_open() {
        show(entry(-2000, CashSource.TRADE_REMOVED))
        rule.onNodeWithText("已删除标的的买入").assertExists()
        rule.onNodeWithText("编辑来源交易").assertDoesNotExist()
        rule.onNodeWithText("编辑余额变化").assertDoesNotExist()
        show(entry(1200, CashSource.TRADE_REMOVED))
        rule.onNodeWithText("已删除标的的卖出").assertExists()
        // A live trade still opens its record.
        show(entry(-2000, CashSource.TRADE))
        rule.onNodeWithText("编辑来源交易").assertExists()
    }

    @Test fun a_trades_cash_reads_as_the_trade_in_the_list_and_on_its_page() {
        val cny = Currency.of("CNY")
        val bought = entry(-2135, CashSource.TRADE).copy(trade = CashEntryTrade(Direction.BUY, "合成基金", "SYN",
            200_000_000, 1_050_000_000, 2100, 35, cny))
        val paid = entry(1234, CashSource.DIVIDEND).copy(id = 2, trade = CashEntryTrade(Direction.DIVIDEND, "合成基金", "SYN",
            0, 0, 1234, 0, cny))
        fun text(id: Int, vararg args: Any) = rule.activity.getString(id, *args)
        val buyTitle = text(dev.valnook.feature.cash.R.string.cash_trade_buy, "合成基金")
        val dividendTitle = text(dev.valnook.feature.cash.R.string.cash_trade_dividend, "合成基金")
        rule.runOnUiThread { rule.activity.setContent { ValnookTheme { Surface {
            CashDayGroup(java.time.LocalDate.of(2026, 9, 30), listOf(bought, paid)) {}
        } } } }
        rule.onNodeWithText(buyTitle).assertExists()
        rule.onNodeWithText(dividendTitle).assertExists()

        show(bought)
        rule.onNodeWithText(buyTitle).assertExists()
        rule.onNodeWithText("合成基金 · SYN").assertExists()
        rule.onNodeWithText(text(dev.valnook.core.designsystem.R.string.quantity)).assertExists()
        rule.onNodeWithText("0.35 CNY").assertExists()
        // A dividend names its instrument but has no units, price or fee.
        show(paid)
        rule.onNodeWithText(dividendTitle).assertExists()
        rule.onNodeWithText("合成基金 · SYN").assertExists()
        rule.onNodeWithText(text(dev.valnook.core.designsystem.R.string.quantity)).assertDoesNotExist()
    }
}
