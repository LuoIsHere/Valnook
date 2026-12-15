package dev.valnook.app

import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.platform.app.InstrumentationRegistry
import dagger.hilt.android.testing.HiltAndroidRule
import dagger.hilt.android.testing.HiltAndroidTest
import dev.valnook.app.di.AppSessionManager
import dev.valnook.app.navigation.ValnookRoot
import dev.valnook.app.webadmin.AppWebAdminCoordinator
import dev.valnook.domain.quote.QuoteGap
import dev.valnook.domain.quote.QuoteProviderId
import dev.valnook.domain.quote.QuoteSync
import dev.valnook.domain.quote.QuoteSyncError
import dev.valnook.domain.quote.QuoteSyncNotice
import dev.valnook.domain.quote.QuoteSyncStatus
import dev.valnook.domain.quote.UnavailableQuoteSync
import dev.valnook.feature.prices.PriceGuidePrefs
import dev.valnook.quote.DisabledQuoteSyncEngine
import dev.valnook.quote.QuoteSyncEngine
import dev.valnook.quote.QuoteSyncOutcome
import dev.valnook.quote.QuoteSyncTrigger
import dev.valnook.quote.QuoteWriteGate
import java.time.LocalDate
import java.util.Collections
import javax.inject.Inject
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test

/**
 * The daily price update's notices over the whole app: shown above the pages of the real data, and leading to the
 * price sources settings, where missing days are listed. The engine is a fake, so nothing goes online.
 */
@HiltAndroidTest
class QuoteRootUiTest {
    @get:Rule(order = 0) val hilt = HiltAndroidRule(this)
    @get:Rule(order = 1) val rule = createAndroidComposeRule<ComponentActivity>()
    @Inject lateinit var sessions: AppSessionManager
    @Inject lateinit var webAdmin: AppWebAdminCoordinator
    private val engine = FakeEngine()

    private class FakeEngine : QuoteSyncEngine {
        val status = MutableStateFlow(QuoteSyncStatus(available = true, savedKeys = setOf(QuoteProviderId.EODHD)))
        val notice = MutableStateFlow<QuoteSyncNotice?>(null)
        val gaps = MutableStateFlow<List<QuoteGap>>(emptyList())
        val consumed: MutableList<String> = Collections.synchronizedList(mutableListOf())
        override fun observeStatus() = status
        override fun observeNotice() = notice
        override fun consumeNotice(id: String) {
            consumed += id
            notice.update { if (it?.id == id) null else it }
        }
        override fun observeGaps() = gaps
        override fun attach(gate: QuoteWriteGate) = Unit
        override fun request(trigger: QuoteSyncTrigger) = Unit
        override suspend fun sync(trigger: QuoteSyncTrigger) = QuoteSyncOutcome.SKIPPED
        override fun actions(gate: QuoteWriteGate): QuoteSync = object : QuoteSync by UnavailableQuoteSync {
            override fun observeStatus() = status
            override fun observeNotice() = notice
            override suspend fun consumeNotice(id: String) = this@FakeEngine.consumeNotice(id)
            override fun observeGaps() = gaps
        }
    }

    @Before fun prepare() {
        TestQuoteEngine.engine = engine
        PriceGuidePrefs.markSeen(InstrumentationRegistry.getInstrumentation().targetContext)
        hilt.inject(); rule.useAppWindow(); rule.waitForIdle()
    }
    @After fun restore() { TestQuoteEngine.engine = DisabledQuoteSyncEngine }

    private fun root() {
        rule.runOnUiThread { rule.activity.setContent { ValnookRoot(sessions, webAdmin) } }
        rule.waitUntil(15_000) { rule.onAllNodesWithTag("nav-settings").fetchSemanticsNodes().isNotEmpty() }
    }

    private fun waitFor(tag: String) =
        rule.waitUntil(10_000) { rule.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty() }

    @Test fun a_missing_key_notice_opens_the_price_sources_settings() {
        root()
        engine.notice.value = QuoteSyncNotice("k1", QuoteSyncError.NO_KEY, emptyMap())
        waitFor("quote-notice-banner")
        rule.onNodeWithTag("quote-notice-banner").performClick()
        waitFor("price-intro")
        rule.onAllNodesWithTag("quote-notice-banner").assertCountEquals(0)
        assertEquals(listOf("k1"), engine.consumed.toList())
    }

    @Test fun missing_days_wait_in_the_settings_without_covering_the_pages() {
        val day = LocalDate.of(2026, 10, 1).toEpochDay()
        engine.gaps.value = listOf(QuoteGap(listOf(1), 1, "Example index fund", listOf(day), "SPY.US"))
        root()
        rule.onAllNodesWithTag("quote-gaps").assertCountEquals(0)
        engine.notice.value = QuoteSyncNotice("k2", QuoteSyncError.KEY_INVALID, emptyMap())
        waitFor("quote-notice-banner")
        rule.onNodeWithTag("quote-notice-banner").performClick()
        waitFor("quote-gaps")
        rule.onNodeWithTag("quote-gap-fill").assertExists()
    }
}
