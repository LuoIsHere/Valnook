package dev.valnook.app

import android.content.res.Configuration
import android.graphics.Bitmap
import android.os.LocaleList
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.platform.io.PlatformTestStorageRegistry
import dagger.hilt.android.testing.HiltAndroidRule
import dagger.hilt.android.testing.HiltAndroidTest
import dev.valnook.app.di.AppSessionManager
import dev.valnook.app.navigation.ValnookRoot
import dev.valnook.feature.settings.AppearanceSettings
import dev.valnook.app.webadmin.AppWebAdminCoordinator
import dev.valnook.domain.model.AppLanguage
import dev.valnook.domain.repository.SaveLanguage
import javax.inject.Inject
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import java.util.Locale

/**
 * Walks the bundled demo in both languages and both themes: every root page, an account, a ledger with notes and a
 * wallet card. Checks that each demo text appears in the chosen language and saves a screenshot of every stop.
 * Also checks that the demo's balance trends are drawn from its daily balances.
 *
 * The walks go through the liquid glass on glowing pages, the richest look; the other UI tests show the root in the
 * classic one.
 */
@HiltAndroidTest
class DemoWalkthroughUiTest {
    @get:Rule(order = 0) val hilt = HiltAndroidRule(this)
    @get:Rule(order = 1) val rule = createAndroidComposeRule<ComponentActivity>()
    @Inject lateinit var sessions: AppSessionManager
    @Inject lateinit var webAdmin: AppWebAdminCoordinator
    @Before fun inject() { hilt.inject(); rule.useAppWindow() }

    private data class Words(val group: String, val bank: String, val salaryCard: String, val salary: String,
        val card: String, val instrument: String)

    private val chinese = Words("银行卡", "招商银行", "招行储蓄卡", "工资", "招行储蓄卡", "沪深300ETF")
    private val english = Words("Bank cards", "China Merchants Bank", "CMB debit card", "Salary", "CMB debit card",
        "CSI 300 ETF")

    // Both languages and both themes, in two walks: the checks are the same in every pairing.
    @Test fun demo_reads_in_chinese_light() = walk(english = false, dark = false)
    @Test fun demo_reads_in_english_dark() = walk(english = true, dark = true)

    @Test fun bundled_demo_shows_real_daily_balances() {
        runBlocking { sessions.enterDemo() }
        try {
            rule.runOnUiThread { rule.activity.setContent { ValnookRoot(sessions, webAdmin) } }
            val graph = sessions.session.value.graph
            val snapshot = runBlocking { graph.overview.snapshot() }
            val savings = snapshot.cash.first { it.creditProfile == null }
            val credit = snapshot.cash.first { it.account_id == savings.account_id && it.creditProfile != null }
            val points = runBlocking {
                graph.cash.observeTrends(savings.account_id, graph.clock.instant(), graph.clock.zone).first()
            }
            assertTrue(points.getValue(savings.id).count { it.balanceMinor != null } >= 90)
            assertEquals(java.math.BigInteger.valueOf(savings.balance_minor),
                points.getValue(savings.id).last().balanceMinor)
            fun waitTrend(id: Long) = rule.waitUntil(15_000) {
                rule.onAllNodes(hasContentDescription(points.getValue(id).first().date.toString(), substring = true))
                    .fetchSemanticsNodes().isNotEmpty()
            }
            // The demo opens on Bills, as a new install does.
            waitTag("nav-accounts")
            rule.onNodeWithTag("nav-accounts").performClick()
            waitTag("account-total-${savings.account_id}")
            rule.onNodeWithTag("account-total-${savings.account_id}").performScrollTo().performClick()
            rule.waitUntil(15_000) { rule.onAllNodesWithText(savings.name).fetchSemanticsNodes().isNotEmpty() }
            capture("subaccounts")
            rule.onNodeWithText(savings.name).performClick()
            rule.waitForIdle()
            waitTrend(savings.id)
            capture("savings-trend")
            back(rule.activity)
            rule.onNodeWithText(credit.name).performScrollTo().performClick()
            rule.waitForIdle()
            waitTrend(credit.id)
            rule.onNodeWithText(rule.activity.getString(dev.valnook.core.designsystem.R.string.credit_owed)).assertExists()
            capture("debt-trend")
        } finally {
            runBlocking { sessions.exitDemo() }
        }
    }

    private fun walk(english: Boolean, dark: Boolean) {
        val words = if (english) this.english else chinese
        val name = (if (english) "en" else "zh") + "-" + (if (dark) "dark" else "light")
        val activity = rule.activity
        // The demo follows the real session's language, as when switching demo on in Settings.
        runBlocking {
            val real = sessions.session.value.graph
            val settings = real.settings.observeSettings().first()
            real.settingsWriter.applyChange(SaveLanguage(settings.revision,
                if (english) AppLanguage.ENGLISH else AppLanguage.ZH_HANS))
            sessions.enterDemo()
        }
        try {
            val config = Configuration(activity.resources.configuration).apply {
                setLocales(LocaleList(if (english) Locale.US else Locale.SIMPLIFIED_CHINESE))
                uiMode = (uiMode and Configuration.UI_MODE_NIGHT_MASK.inv()) or
                    if (dark) Configuration.UI_MODE_NIGHT_YES else Configuration.UI_MODE_NIGHT_NO
            }
            val context = activity.createConfigurationContext(config)
            rule.runOnUiThread { activity.setContent {
                CompositionLocalProvider(LocalConfiguration provides config, LocalContext provides context) {
                    ValnookRoot(sessions, webAdmin, AppearanceSettings(pageGlow = true))
                }
            } }
            val graph = sessions.session.value.graph
            val snapshot = runBlocking { graph.overview.snapshot() }
            val bank = snapshot.accounts.single { it.name == words.bank }
            val salary = snapshot.cash.single { it.name == words.salaryCard }

            // The demo opens on Bills, as a new install does.
            waitTag("bills-list")
            capture("$name-bills")
            checkBills(graph, words)
            rule.onNodeWithTag("nav-accounts").performClick()
            waitTag("accounts-list")
            waitText(words.group)
            capture("$name-accounts")

            // Expanding an account lists its balance accounts; a balance account opens its ledger.
            rule.onNodeWithTag("accounts-list").performScrollToNode(hasTestTag("account-toggle-${bank.id}"))
            if (rule.onAllNodesWithTag("account-cash-${salary.id}").fetchSemanticsNodes().isEmpty())
                rule.onNodeWithTag("account-toggle-${bank.id}").performClick()
            waitTag("account-cash-${salary.id}")
            capture("$name-accounts-expanded")
            rule.onNodeWithTag("account-cash-${salary.id}").performScrollTo().performClick()
            // The ledger opens on this month, which may not have reached payday yet.
            waitTag("cash-detail-header")
            capture("$name-ledger")
            back(context)
            waitTag("accounts-list")
            rule.onNodeWithTag("accounts-list").performScrollToNode(hasTestTag("account-total-${bank.id}"))
            rule.onNodeWithTag("account-total-${bank.id}").performClick()
            waitTag("account-detail-tabs")
            capture("$name-account")
            back(context)
            waitTag("accounts-list")

            rule.onNodeWithTag("nav-wallet").performClick()
            waitTag("wallet-stack")
            capture("$name-wallet")
            val cards = runBlocking { requireNotNull(graph.wallet).observeCards().first() }
            val first = cards.first()
            check(first.name == words.card) { "Card name ${first.name}" }
            // The first card is the front of the stack, at the bottom of the list.
            rule.onNodeWithTag("wallet-stack").performScrollToIndex(cards.lastIndex)
            rule.waitUntil(15_000) {
                rule.onAllNodesWithTag("wallet-card-${first.id}", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
            }
            rule.onNodeWithTag("wallet-card-${first.id}", useUnmergedTree = true).performClick()
            waitTag("wallet-detail")
            rule.mainClock.advanceTimeBy(1_000)
            capture("$name-wallet-detail")
            back(context)
            waitTag("wallet-stack")

            rule.onNodeWithTag("nav-investments").performClick()
            waitTag("investment-home")
            capture("$name-investments")

            rule.onNodeWithTag("nav-settings").performClick()
            waitTag("settings-list")
            capture("$name-settings")

            // Statistics is off the bar by default and opens from Settings › More pages.
            rule.onNodeWithTag("settings-page-STATISTICS").performClick()
            rule.waitForIdle()
            rule.mainClock.advanceTimeBy(1_000)
            capture("$name-statistics")
            back(context)
            waitTag("settings-list")

            check(snapshot.instruments.any { it.name == words.instrument }) { "Instrument names not localised" }
        } finally {
            runBlocking { sessions.exitDemo() }
        }
    }

    /**
     * The bundled bills: every kind is there whatever month the test runs in, notes follow the language, and the
     * pictures were copied in with the database.
     */
    private fun checkBills(graph: dev.valnook.app.di.AppGraph, words: Words) = runBlocking {
        val bills = requireNotNull(graph.bills)
        // The demo moves onto today: its bills run from about three months back to a week ahead.
        val today = java.time.LocalDate.now(graph.clock)
        val months = generateSequence(java.time.YearMonth.from(today.minusDays(100))) { it.plusMonths(1) }
            .takeWhile { it <= java.time.YearMonth.from(today.plusDays(10)) }.toList()
        val all = months.flatMap { bills.observeMonth(it, graph.clock.zone).first() }
        check(all.size > 250) { "Only ${all.size} demo bills" }
        val days = all.map { java.time.Instant.ofEpochMilli(it.occurredAtMs).atZone(graph.clock.zone).toLocalDate() }
        check(today in days) { "No demo bill today, $today" }
        check(days.max() <= today.plusDays(7) && days.min() >= today.minusDays(90)) { "Demo bills ${days.min()}..${days.max()}" }
        check(all.map { it.type }.toSet() == dev.valnook.domain.model.BillType.entries.toSet()) { "Missing bill kinds" }
        check(all.any { it.note == words.salary }) { "Bill notes not localised" }
        val pictured = all.filter { it.imageCount > 0 }
        check(pictured.sumOf { it.imageCount } == 4) { "Demo pictures ${pictured.sumOf { it.imageCount }}" }
        val library = requireNotNull(graph.billImages)
        pictured.flatMap { bills.observeImages(it.id).first() }.forEach { image ->
            check(library.place(image.key) == dev.valnook.domain.repository.BillImagePlace.DEVICE) { "Picture ${image.key} missing" }
        }
    }

    private fun back(context: android.content.Context) {
        rule.onNodeWithContentDescription(context.getString(dev.valnook.app.R.string.nav_back)).performClick()
        rule.waitForIdle()
    }

    private fun waitTag(tag: String) {
        rule.waitUntil(15_000) { rule.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty() }
        rule.waitForIdle()
    }

    private fun waitText(text: String) {
        rule.waitUntil(15_000) { rule.onAllNodesWithText(text, substring = true).fetchSemanticsNodes().isNotEmpty() }
        rule.waitForIdle()
    }

    private fun capture(name: String) {
        if (!TestShots.enabled) { rule.waitForIdle(); return }
        rule.waitForIdle()
        val bitmap = rule.onRoot().captureToImage().asAndroidBitmap()
        PlatformTestStorageRegistry.getInstance().openOutputFile("demo-$name.png").use {
            bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)
        }
        bitmap.recycle()
    }
}
