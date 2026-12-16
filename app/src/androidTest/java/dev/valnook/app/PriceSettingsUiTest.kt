package dev.valnook.app

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.res.Configuration
import android.graphics.Bitmap
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.UriHandler
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.lifecycle.viewModelScope
import androidx.test.platform.app.InstrumentationRegistry
import dev.valnook.designsystem.ValnookTheme
import dev.valnook.designsystem.quoteErrorText
import dev.valnook.domain.quote.InstrumentQuoteStatus
import dev.valnook.domain.quote.QuoteAccount
import dev.valnook.domain.quote.QuoteConnection
import dev.valnook.domain.quote.QuoteKeySave
import dev.valnook.domain.quote.QuoteProviderId
import dev.valnook.domain.quote.QuoteSync
import dev.valnook.domain.quote.QuoteSyncError
import dev.valnook.domain.quote.QuoteSyncException
import dev.valnook.domain.quote.QuoteSyncStatus
import dev.valnook.domain.quote.UnavailableQuoteSync
import dev.valnook.feature.prices.PriceGuidePrefs
import dev.valnook.feature.prices.PriceGuideScreen
import dev.valnook.feature.prices.PriceSettingsScreen
import dev.valnook.feature.prices.PriceSettingsViewModel
import dev.valnook.feature.prices.QuoteGapViewModel
import dev.valnook.feature.prices.priceSummaryText
import dev.valnook.core.designsystem.R as DesignR
import dev.valnook.feature.prices.R as PricesR
import java.util.Locale
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test

/** Settings -> Automatic price updates against a recording sync: nothing here goes online. */
class PriceSettingsUiTest {
    @get:Rule val rule = createComposeRule()
    private val context: Context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val models = mutableListOf<PriceSettingsViewModel>()
    private val gaps = mutableListOf<QuoteGapViewModel>()
    private var guides = 0

    private fun add(sync: Sync) {
        models += PriceSettingsViewModel(sync)
        gaps += QuoteGapViewModel(sync)
    }

    private fun text(id: Int, vararg args: Any) = context.getString(id, *args)

    /** Keeps keys like the real service; a key equal to [refused] is not saved. */
    private class Sync(initial: QuoteSyncStatus) : QuoteSync by UnavailableQuoteSync {
        val status = MutableStateFlow(initial)
        val calls = mutableListOf<String>()
        val keys = mutableMapOf<QuoteProviderId, String>()
        var refused: String? = null

        override fun observeStatus() = status
        override suspend fun saveKey(provider: QuoteProviderId, key: String): QuoteKeySave {
            calls += "save:$provider"
            if (key == refused) throw QuoteSyncException(QuoteSyncError.KEY_INVALID)
            keys[provider] = key
            status.update { it.copy(savedKeys = it.savedKeys + provider, verifiedKeys = it.verifiedKeys + provider) }
            return QuoteKeySave(account = ACCOUNT.takeIf { provider == QuoteProviderId.EODHD })
        }
        override suspend fun clearKey(provider: QuoteProviderId) {
            calls += "clear:$provider"
            keys.remove(provider)
            status.update { it.copy(savedKeys = it.savedKeys - provider, verifiedKeys = it.verifiedKeys - provider,
                autoEnabled = it.autoEnabled && provider != QuoteProviderId.FINNHUB) }
        }
        override suspend fun checkConnection(provider: QuoteProviderId): QuoteConnection {
            calls += "check:$provider"
            if (provider == QuoteProviderId.FINNHUB) throw QuoteSyncException(QuoteSyncError.TIMEOUT)
            return QuoteConnection(320, keys[provider]?.let { it != refused })
        }
        override suspend fun account(): QuoteAccount {
            calls += "account"
            return ACCOUNT
        }
        override suspend fun setAutoEnabled(on: Boolean) {
            calls += "auto:$on"
            status.update { it.copy(autoEnabled = on) }
        }
        override suspend fun dismissNotice() {
            calls += "dismiss"
            status.update { it.copy(noticeDismissed = true) }
        }
        override suspend fun refreshNow() { calls += "refresh" }
    }

    @Before fun seenGuide() = PriceGuidePrefs.markSeen(context)

    @After fun close() {
        rule.runOnIdle {
            models.forEach { it.viewModelScope.cancel() }
            gaps.forEach { it.viewModelScope.cancel() }
        }
        PriceGuidePrefs.markSeen(context)
    }

    private fun show(sync: Sync) {
        rule.runOnIdle { add(sync) }
        rule.setContent {
            ValnookTheme(dark_theme = false) { PriceSettingsScreen(models.last(), gaps.last(), onGuide = { guides++ }) }
        }
        rule.waitForIdle()
    }

    private fun copy(value: String) = rule.runOnUiThread {
        context.getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("key", value))
    }

    private fun tap(tag: String) {
        rule.onNodeWithTag(tag).performScrollTo().performClick()
        rule.waitForIdle()
    }

    /** A button in the note's dialog, which sits outside the page's list. */
    private fun press(tag: String) {
        rule.onNodeWithTag(tag).performClick()
        rule.waitForIdle()
    }

    @Test fun the_guide_opens_by_itself_only_the_first_time() {
        context.getSharedPreferences("price_guide", Context.MODE_PRIVATE).edit().clear().commit()
        val sync = Sync(QuoteSyncStatus(available = true))
        show(sync)
        assertEquals(1, guides)
        assertTrue(PriceGuidePrefs.seen(context))
        // Without keys the page points to the guide as well.
        rule.onNodeWithTag("price-guide-hint").assertTextEquals(text(PricesR.string.prices_guide_hint)).performClick()
        assertEquals(2, guides)
    }

    @Test fun the_guide_stays_closed_when_price_sources_are_set_up_already() {
        context.getSharedPreferences("price_guide", Context.MODE_PRIVATE).edit().clear().commit()
        // Restored from a backup, or opened from the notice that the key is missing.
        show(Sync(QuoteSyncStatus(available = true, autoEnabled = true)))
        assertEquals(0, guides)
        assertTrue(!PriceGuidePrefs.seen(context))
    }

    @Test fun a_pasted_eodhd_key_is_saved_checked_and_shows_the_calls_left() {
        val sync = Sync(QuoteSyncStatus(available = true))
        show(sync)
        assertEquals(0, guides)
        rule.onNodeWithTag("price-eodhd-save").assertDoesNotExist()
        copy("  synthetic-eodhd-key\nsecond line")
        tap("price-eodhd-paste")
        rule.onNodeWithTag("price-eodhd-save").assertExists()
        tap("price-eodhd-save")
        assertEquals("synthetic-eodhd-key", sync.keys[QuoteProviderId.EODHD])
        assertEquals("save:EODHD", sync.calls.first())
        rule.onNodeWithTag("price-eodhd-key").performScrollTo()
        rule.onNodeWithText(text(PricesR.string.prices_key_verified), useUnmergedTree = true).assertExists()
        rule.onNodeWithTag("price-eodhd-usage").performScrollTo()
            .assertTextContains(text(PricesR.string.prices_account_usage, 3, 20, "\u0000").substringBefore("\u0000"),
                substring = true)
        // The bonus calls do not come back at the reset, so they are a line of their own.
        rule.onNodeWithTag("price-eodhd-extra").assertTextEquals(text(PricesR.string.prices_account_extra, 500))
        rule.onNodeWithTag("price-guide-hint").assertDoesNotExist()
        // Removing is confirmed first, saying what stops working.
        tap("price-eodhd-clear")
        rule.onNodeWithTag("price-clear-text", useUnmergedTree = true)
            .assertTextEquals(text(PricesR.string.prices_key_clear_eodhd))
        press("price-clear-cancel")
        assertTrue(QuoteProviderId.EODHD in sync.keys)
        tap("price-eodhd-clear")
        press("price-clear-ok")
        assertTrue(QuoteProviderId.EODHD !in sync.keys)
        rule.onNodeWithTag("price-eodhd-account").assertDoesNotExist()
        rule.onNodeWithTag("price-guide-hint").assertExists()
    }

    @Test fun a_key_can_be_typed_named_by_its_end_and_discarded() {
        val sync = Sync(QuoteSyncStatus(available = true))
        show(sync)
        rule.onNodeWithTag("price-eodhd-key").performScrollTo().performTextInput("synthetic-key-9876")
        rule.waitForIdle()
        val entered = context.resources.getQuantityString(PricesR.plurals.prices_key_entered_tail, 18, 18, "9876")
        rule.onNodeWithText(entered, useUnmergedTree = true).assertExists()
        tap("price-eodhd-discard")
        rule.onNodeWithText(entered, useUnmergedTree = true).assertDoesNotExist()
        rule.onNodeWithTag("price-eodhd-save").assertDoesNotExist()
        rule.onNodeWithTag("price-eodhd-paste").assertExists()
        assertTrue(sync.calls.isEmpty())
    }

    @Test fun the_connection_check_shows_each_services_answer() {
        val sync = Sync(QuoteSyncStatus(available = true))
        show(sync)
        rule.onNodeWithTag("price-settings").performScrollToNode(hasTestTag("price-connection"))
        tap("price-connection-start")
        assertEquals(setOf("check:EODHD", "check:FINNHUB"), sync.calls.toSet())
        rule.onNodeWithTag("price-connection-eodhd", useUnmergedTree = true).assertTextEquals(
            text(PricesR.string.prices_connection_ok, 320, text(PricesR.string.prices_connection_no_key)))
        rule.onNodeWithTag("price-connection-finnhub", useUnmergedTree = true).assertTextEquals(
            text(PricesR.string.prices_connection_failed, text(DesignR.string.quote_error_timeout)))
    }

    private fun plural(id: Int, count: Int) = context.resources.getQuantityString(id, count, count)

    @Test fun the_switch_asks_before_it_stops_or_takes_over_prices() {
        val sync = Sync(QuoteSyncStatus(available = true, savedKeys = setOf(QuoteProviderId.FINNHUB), autoEnabled = true,
            noticeDismissed = true, daily = setOf(1, 2)))
        show(sync)
        rule.onNodeWithTag("price-settings").performScrollToNode(hasTestTag("price-finnhub"))
        tap("price-auto")
        rule.onNodeWithTag("price-auto-off-text", useUnmergedTree = true)
            .assertTextEquals(plural(PricesR.plurals.prices_auto_off_text, 2))
        press("price-auto-off-cancel")
        rule.onNodeWithTag("price-auto").assertIsOn()
        tap("price-auto")
        press("price-auto-off-ok")
        rule.onNodeWithTag("price-auto").assertIsOff()
        tap("price-auto")
        rule.onNodeWithTag("price-auto-on-text", useUnmergedTree = true)
            .assertTextEquals(plural(PricesR.plurals.prices_auto_resume, 2))
        press("price-auto-on-ok")
        assertEquals(listOf("auto:false", "auto:true"), sync.calls.filter { it.startsWith("auto") })
        // Removing the key turns them off too, and says the same.
        tap("price-finnhub-clear")
        rule.onNodeWithTag("price-clear-text", useUnmergedTree = true).assertTextEquals(
            text(PricesR.string.prices_key_clear_finnhub) + "\n" + plural(PricesR.plurals.prices_key_clear_daily, 2))
        press("price-clear-cancel")
        // With none set to update daily there is nothing to ask.
        rule.runOnIdle { sync.status.update { it.copy(daily = emptySet()) } }
        tap("price-auto")
        rule.onNodeWithTag("price-auto").assertIsOff()
        tap("price-auto")
        rule.onNodeWithTag("price-auto").assertIsOn()
    }

    @Test fun the_last_update_says_how_many_were_refused() {
        // One of them refused by the service: the last check went through, and the count says one did not.
        val sync = Sync(QuoteSyncStatus(available = true, savedKeys = setOf(QuoteProviderId.FINNHUB), autoEnabled = true,
            noticeDismissed = true, daily = setOf(1, 2), lastRunAtMs = System.currentTimeMillis(),
            instruments = mapOf(1L to InstrumentQuoteStatus(lastError = QuoteSyncError.NOT_FOUND))))
        show(sync)
        rule.onNodeWithTag("price-settings").performScrollToNode(hasTestTag("price-finnhub"))
        rule.onNodeWithTag("price-last-run-refused", useUnmergedTree = true)
            .assertTextEquals(context.resources.getQuantityString(PricesR.plurals.prices_last_run_refused, 1, 1))
        // With none set to update daily there is nothing to update.
        rule.runOnIdle { sync.status.update { it.copy(daily = emptySet()) } }
        rule.onNodeWithTag("price-last-run", useUnmergedTree = true).assertTextEquals(text(PricesR.string.prices_auto_none))
        rule.onNodeWithTag("price-update-now").assertDoesNotExist()
    }

    @Test fun a_refused_key_says_so_and_is_not_saved() {
        val sync = Sync(QuoteSyncStatus(available = true)).apply { refused = "synthetic-bad" }
        show(sync)
        copy("synthetic-bad")
        tap("price-finnhub-paste")
        tap("price-finnhub-save")
        rule.onNodeWithTag("price-finnhub-key").performScrollTo()
        val refused = text(PricesR.string.prices_key_not_saved, text(DesignR.string.quote_error_key_invalid))
        rule.onNodeWithText(refused, useUnmergedTree = true).assertExists()
        assertTrue(sync.keys.isEmpty())
        sync.refused = null
        tap("price-finnhub-save")
        rule.onNodeWithText(text(PricesR.string.prices_key_verified), useUnmergedTree = true).assertExists()
        rule.onNodeWithText(refused, useUnmergedTree = true).assertDoesNotExist()
    }

    @Test fun daily_updates_need_the_finnhub_key_and_show_the_note_until_skipped() {
        val sync = Sync(QuoteSyncStatus(available = true, savedKeys = setOf(QuoteProviderId.EODHD), daily = setOf(1)))
        show(sync)
        rule.onNodeWithTag("price-settings").performScrollToNode(hasTestTag("price-finnhub"))
        rule.onNodeWithTag("price-auto").performScrollTo().assertIsNotEnabled()
        rule.runOnIdle { sync.status.update { it.copy(savedKeys = it.savedKeys + QuoteProviderId.FINNHUB) } }
        rule.waitForIdle()
        // One note for both: what is sent, and the price that follows the closes again. Cancel leaves it off.
        tap("price-auto")
        rule.onNodeWithTag("price-notice").assertExists()
        rule.onNodeWithText(plural(PricesR.plurals.prices_auto_resume, 1)).assertExists()
        press("price-notice-cancel")
        assertTrue("auto:true" !in sync.calls)
        // Turn on and don't show again.
        tap("price-auto")
        press("price-notice-skip")
        press("price-notice-ok")
        assertTrue(sync.calls.containsAll(listOf("dismiss", "auto:true")))
        rule.onNodeWithTag("price-last-run", useUnmergedTree = true)
            .assertTextEquals(text(PricesR.string.prices_last_run_never))
        tap("price-update-now")
        assertTrue("refresh" in sync.calls)
        // Asked again this soon nothing would happen, so the button rests.
        rule.onNodeWithTag("price-update-now").assertIsNotEnabled()
        // Off and on again asks about the price, without the note.
        tap("price-auto")
        press("price-auto-off-ok")
        tap("price-auto")
        rule.onNodeWithTag("price-notice").assertDoesNotExist()
        press("price-auto-on-ok")
        assertEquals(listOf("auto:true", "auto:false", "auto:true"), sync.calls.filter { it.startsWith("auto") })
    }

    @Test fun a_failed_update_shows_why() {
        val sync = Sync(QuoteSyncStatus(available = true, savedKeys = setOf(QuoteProviderId.FINNHUB),
            verifiedKeys = setOf(QuoteProviderId.FINNHUB), autoEnabled = true, noticeDismissed = true, daily = setOf(1),
            lastRunAtMs = System.currentTimeMillis(), lastError = QuoteSyncError.RATE_LIMITED))
        show(sync)
        rule.onNodeWithTag("price-settings").performScrollToNode(hasTestTag("price-finnhub"))
        rule.onNodeWithTag("price-last-run", useUnmergedTree = true).performScrollTo()
            .assertTextContains(text(DesignR.string.quote_error_rate_limited), substring = true)
        rule.runOnIdle { sync.status.update { it.copy(lastError = null) } }
        rule.onNodeWithTag("price-last-run", useUnmergedTree = true)
            .assertTextContains(text(PricesR.string.prices_last_run_ok, "").trimEnd(), substring = true)
    }

    @Test fun used_up_calls_name_the_reset_on_this_devices_clock() {
        rule.setContent {
            ValnookTheme(dark_theme = false) { Text(quoteErrorText(QuoteSyncError.QUOTA_EXCEEDED), Modifier.testTag("quota")) }
        }
        rule.onNodeWithTag("quota").assertTextEquals(text(DesignR.string.quote_error_quota, eodhdResetOnThisDevice(context)))
    }

    @Test fun the_settings_line_lists_the_saved_services_in_each_language() {
        val status = MutableStateFlow(QuoteSyncStatus(available = true, savedKeys = QuoteProviderId.entries.toSet(),
            autoEnabled = true))
        var chinese by mutableStateOf(true)
        rule.setContent {
            val configuration = Configuration(LocalConfiguration.current).apply {
                setLocale(if (chinese) Locale.SIMPLIFIED_CHINESE else Locale.US)
            }
            val localized = LocalContext.current.createConfigurationContext(configuration)
            CompositionLocalProvider(LocalContext provides localized, LocalConfiguration provides configuration,
                LocalResources provides localized.resources) {
                val current by status.collectAsState()
                Text(priceSummaryText(current), Modifier.testTag("summary"))
            }
        }
        rule.onNodeWithTag("summary").assertTextEquals("EODHD、Finnhub · 每日更新已开启")
        rule.runOnIdle { status.update { it.copy(lastError = QuoteSyncError.KEY_INVALID) } }
        rule.onNodeWithTag("summary").assertTextEquals("Finnhub 的 API Key 无效")
        rule.runOnIdle { status.update { it.copy(autoEnabled = false) } }
        rule.onNodeWithTag("summary").assertTextEquals("EODHD、Finnhub")
        rule.runOnIdle { chinese = false }
        rule.onNodeWithTag("summary").assertTextEquals("EODHD, Finnhub")
    }

    /** Pictures of the page and the guide in Chinese (light) and English (dark), for looking at by hand. */
    @Test fun screenshots() {
        assumeTrue(TestShots.enabled)
        val full = Sync(QuoteSyncStatus(available = true, savedKeys = QuoteProviderId.entries.toSet(),
            verifiedKeys = QuoteProviderId.entries.toSet(), autoEnabled = true, noticeDismissed = true, daily = setOf(1),
            lastRunAtMs = System.currentTimeMillis()))
        val empty = Sync(QuoteSyncStatus(available = true))
        val notice = Sync(QuoteSyncStatus(available = true, savedKeys = setOf(QuoteProviderId.FINNHUB),
            verifiedKeys = setOf(QuoteProviderId.FINNHUB)))
        rule.runOnIdle { listOf(full, empty, notice).forEach(::add) }
        var chinese by mutableStateOf(true)
        var page by mutableStateOf(0)
        rule.setContent {
            val configuration = Configuration(LocalConfiguration.current).apply {
                setLocale(if (chinese) Locale.SIMPLIFIED_CHINESE else Locale.US)
                uiMode = (uiMode and Configuration.UI_MODE_NIGHT_MASK.inv()) or
                    if (chinese) Configuration.UI_MODE_NIGHT_NO else Configuration.UI_MODE_NIGHT_YES
            }
            val localized = LocalContext.current.createConfigurationContext(configuration)
            CompositionLocalProvider(LocalContext provides localized, LocalConfiguration provides configuration,
                LocalResources provides localized.resources, LocalUriHandler provides object : UriHandler {
                    override fun openUri(uri: String) = Unit
                }) {
                ValnookTheme(dark_theme = !chinese) {
                    Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) {
                        key(chinese, page) {
                            if (page < models.size) PriceSettingsScreen(models[page], gaps[page], onGuide = {})
                            else PriceGuideScreen(onDone = {})
                        }
                    }
                }
            }
        }
        listOf(true, false).forEach { zh ->
            val language = if (zh) "zh" else "en"
            rule.runOnIdle { chinese = zh; page = 0 }
            rule.waitForIdle()
            capture("$language-settings")
            rule.onNodeWithTag("price-settings").performScrollToNode(hasTestTag("price-notes"))
            capture("$language-settings-end")
            rule.runOnIdle { page = 1 }
            rule.waitForIdle()
            capture("$language-settings-empty")
            rule.runOnIdle { page = 2 }
            rule.waitForIdle()
            rule.onNodeWithTag("price-settings").performScrollToNode(hasTestTag("price-finnhub"))
            rule.onNodeWithTag("price-auto").performScrollTo().performClick()
            rule.waitForIdle()
            capture("$language-notice")
            press("price-notice-cancel")
            rule.runOnIdle { page = 3 }
            rule.waitForIdle()
            repeat(4) { index ->
                capture("$language-guide-${index + 1}")
                if (index < 3) {
                    rule.onNodeWithTag("price-guide-next").performClick()
                    rule.waitForIdle()
                }
            }
        }
    }

    private fun capture(name: String) {
        rule.waitForIdle()
        // Idle compose is not yet a drawn frame on screen; the screen grab needs the frame to have reached the display.
        Thread.sleep(SHOT_SETTLE_MS)
        // The whole screen, so the note's dialog shows over the page.
        val bitmap = InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot() ?: return
        // The app's own external folder, which adb can read back without test services.
        val folder = java.io.File(context.getExternalFilesDir(null), "shots").apply { mkdirs() }
        java.io.File(folder, "prices-$name.png").outputStream().use {
            bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)
        }
        bitmap.recycle()
    }

    private companion object {
        const val SHOT_SETTLE_MS = 600L
        val ACCOUNT = QuoteAccount(paid = false, usedToday = 3, dailyLimit = 20, extraLeft = 500)
    }
}
