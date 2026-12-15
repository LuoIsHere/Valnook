package dev.valnook.app

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.platform.app.InstrumentationRegistry
import dev.valnook.app.lock.LocalContentCovered
import dev.valnook.app.navigation.CloudFailureBanner
import dev.valnook.app.navigation.FxNoticeBanner
import dev.valnook.app.navigation.QuoteNoticeBanner
import dev.valnook.core.designsystem.R as DesignR
import dev.valnook.designsystem.ValnookTheme
import dev.valnook.domain.cloud.CloudBackupRuntimeState
import dev.valnook.domain.fx.FxSyncError
import dev.valnook.domain.fx.FxSyncNotice
import dev.valnook.domain.quote.QuoteSyncError
import dev.valnook.domain.quote.QuoteSyncNotice
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

/** The strip for the background daily price update: wording per cause, one showing per notice, keys fixed in settings. */
class QuoteNoticeBannerUiTest {
    @get:Rule val rule = createComposeRule()
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val consumed = mutableListOf<String>()
    private var settingsOpened = 0
    private var notice by mutableStateOf<QuoteSyncNotice?>(null)

    private fun show(value: QuoteSyncNotice?) {
        notice = value
        rule.setContent {
            ValnookTheme {
                Box(Modifier.fillMaxSize()) {
                    Text("Any page")
                    QuoteNoticeBanner(notice, { id -> consumed += id; if (notice?.id == id) notice = null },
                        { settingsOpened++ })
                }
            }
        }
    }

    private fun text(res: Int, vararg args: Any) = context.getString(res, *args)
    private fun banner() = rule.onNodeWithTag("quote-notice-banner")

    @Test fun a_missing_or_refused_key_is_fixed_in_the_settings_a_tap_opens() {
        show(QuoteSyncNotice("k1", QuoteSyncError.NO_KEY, emptyMap()))
        banner().assertTextContains(text(R.string.quote_notice_failed_title))
            .assertTextContains(text(R.string.quote_notice_no_key))
        banner().performClick()
        rule.onAllNodesWithTag("quote-notice-banner").assertCountEquals(0)
        assertEquals(listOf("k1"), consumed)
        assertEquals(1, settingsOpened)
        rule.runOnIdle { notice = QuoteSyncNotice("k2", QuoteSyncError.KEY_INVALID, emptyMap()) }
        banner().assertTextContains(text(R.string.quote_notice_key_invalid)).performClick()
        assertEquals(2, settingsOpened)
    }

    @Test fun refused_instruments_are_named_with_their_reason_and_it_hides_after_a_while() {
        rule.mainClock.autoAdvance = false
        show(QuoteSyncNotice("r1", null, linkedMapOf("Example index fund" to QuoteSyncError.NOT_FOUND,
            "Example A share" to QuoteSyncError.NOT_COVERED)))
        rule.mainClock.advanceTimeByFrame()
        banner().assertIsDisplayed().assertTextContains(text(R.string.quote_notice_refused_title))
            .assertTextContains(text(R.string.quote_notice_instrument, "Example index fund",
                text(DesignR.string.quote_error_not_found)) + text(R.string.quote_notice_join) +
                text(R.string.quote_notice_instrument, "Example A share", text(DesignR.string.quote_error_not_covered)))
        rule.onNodeWithText("Any page").assertExists()
        rule.mainClock.advanceTimeBy(5_000)
        rule.onAllNodesWithTag("quote-notice-banner").assertCountEquals(0)
        assertEquals(listOf("r1"), consumed)
        assertEquals(0, settingsOpened)
    }

    @Test fun other_failures_say_when_it_tries_again_and_a_tap_only_hides_it() {
        show(QuoteSyncNotice("n1", QuoteSyncError.NETWORK, emptyMap()))
        banner().assertTextContains(text(R.string.quote_notice_retry, text(DesignR.string.quote_error_network)))
        banner().performClick()
        rule.onAllNodesWithTag("quote-notice-banner").assertCountEquals(0)
        assertEquals(listOf("n1"), consumed)
        assertEquals(0, settingsOpened)
        // A later failure is a new notice and shows again.
        rule.runOnIdle { notice = QuoteSyncNotice("n2", QuoteSyncError.RATE_LIMITED, emptyMap()) }
        banner().assertIsDisplayed()
    }

    @Test fun notices_behind_the_start_up_lock_wait_until_they_can_be_seen() {
        var covered by mutableStateOf(true)
        rule.mainClock.autoAdvance = false
        rule.setContent {
            ValnookTheme {
                CompositionLocalProvider(LocalContentCovered provides covered) {
                    Column {
                        QuoteNoticeBanner(QuoteSyncNotice("q1", QuoteSyncError.NETWORK, emptyMap()), { consumed += it }, {})
                        FxNoticeBanner(FxSyncNotice("f1", FxSyncError.NETWORK, emptyList(), null), { consumed += it })
                        CloudFailureBanner(CloudBackupRuntimeState(pendingBannerEventId = "c1"), { consumed += it })
                    }
                }
            }
        }
        rule.mainClock.advanceTimeBy(60_000)
        rule.runOnIdle { assertEquals(emptyList<String>(), consumed) }
        rule.runOnUiThread { covered = false }
        rule.mainClock.advanceTimeBy(60_000)
        rule.runOnIdle { assertEquals(setOf("q1", "f1", "c1"), consumed.toSet()) }
    }

    @Test fun nothing_without_a_notice() {
        show(null)
        rule.onAllNodesWithTag("quote-notice-banner").assertCountEquals(0)
    }
}
