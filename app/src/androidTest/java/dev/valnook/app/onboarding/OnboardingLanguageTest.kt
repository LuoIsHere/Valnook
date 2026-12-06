package dev.valnook.app.onboarding

import android.app.Activity
import android.app.Application
import android.app.LocaleManager
import android.os.Bundle
import android.os.SystemClock
import androidx.compose.ui.test.ComposeTimeoutException
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.lifecycle.viewModelScope
import androidx.test.platform.app.InstrumentationRegistry
import dagger.hilt.android.testing.HiltAndroidRule
import dagger.hilt.android.testing.HiltAndroidTest
import dev.valnook.app.MainActivity
import dev.valnook.app.di.AppSessionManager
import dev.valnook.domain.model.AppLanguage
import kotlinx.coroutines.cancel
import org.junit.*
import org.junit.Assert.*
import java.util.Locale
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import javax.inject.Inject

/** Real LocaleManager/recreation path, backed by TestModule's in-memory database. */
@HiltAndroidTest
class OnboardingLanguageTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val locales = context.getSystemService(LocaleManager::class.java)
    private val originalLocales = locales.applicationLocales
    private val name = "onboarding-language-test-${UUID.randomUUID()}"
    @get:Rule(order = 0) val hilt = HiltAndroidRule(this)
    @get:Rule(order = 1) val rule = createAndroidComposeRule<MainActivity>()
    @Inject lateinit var sessions: AppSessionManager
    private lateinit var model: OnboardingViewModel
    private val creations = AtomicInteger()
    /** When the last MainActivity was created, or the last language change was asked for. */
    @Volatile private var lastChange = SystemClock.uptimeMillis()
    /** The MainActivity on screen: a language change replaces the one the rule started. */
    @Volatile private var current: Activity? = null
    private val guard = object : Application.ActivityLifecycleCallbacks {
        override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {
            if (activity !is MainActivity) return
            lastChange = SystemClock.uptimeMillis()
            if (creations.incrementAndGet() > 4) activity.finish()
        }
        override fun onActivityStarted(activity: Activity) {}
        override fun onActivityResumed(activity: Activity) { if (activity is MainActivity) current = activity }
        override fun onActivityPaused(activity: Activity) {}
        override fun onActivityStopped(activity: Activity) {}
        override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) {}
        override fun onActivityDestroyed(activity: Activity) {}
    }

    /** The full language tag the shown activity resolved. */
    private fun shownTag() = current?.resources?.configuration?.locales?.get(0)?.toLanguageTag()

    /**
     * Whether the shown activity uses [tag]. Every part [tag] names must match, so zh-CN is not taken for zh-Hans.
     * Parts it leaves out may differ: Android adds the system's region to an app language of the same language (en-US).
     */
    private fun shows(tag: String): Boolean {
        val shown = current?.resources?.configuration?.locales?.get(0) ?: return false
        val wanted = Locale.forLanguageTag(tag)
        return shown.language == wanted.language && (wanted.script.isEmpty() || shown.script == wanted.script) &&
            (wanted.country.isEmpty() || shown.country == wanted.country)
    }

    /**
     * Waits until the shown activity uses [tag] and no activity has been created for [QUIET_MS], up to [timeoutMs]. A
     * second recreation inside the quiet period starts it again, so a restart loop never settles.
     */
    private fun settled(tag: String, timeoutMs: Long = 12_000): Boolean = try {
        rule.waitUntil(timeoutMs) { shows(tag) && SystemClock.uptimeMillis() - lastChange >= QUIET_MS }
        true
    } catch (_: ComposeTimeoutException) { false }

    @Before fun prepare() {
        hilt.inject()
        current = rule.activity
        (context.applicationContext as Application).registerActivityLifecycleCallbacks(guard)
        // The test runner asks for zh-Hans; start once that has reached the screen and nothing is being recreated.
        assertTrue("The app did not settle in zh-Hans before the test: ${shownTag()}", settled("zh-Hans"))
        val store = OnboardingPreferences(context.getSharedPreferences(name, 0))
        store.initialize(false)
        store.save(OnboardingDraft(accepted = true, introSeen = true))
        rule.runOnIdle {
            val graph = sessions.session.value.graph
            model = OnboardingViewModel(store, graph.settings, graph.settingsWriter)
        }
        rule.waitUntil(8_000) { model.state.value.loaded }
    }
    @After fun cleanup() {
        (context.applicationContext as Application).unregisterActivityLifecycleCallbacks(guard)
        if (::model.isInitialized) model.viewModelScope.cancel()
        // Close before restoring the real user's locale, so the synthetic DB cannot overwrite it.
        rule.activityRule.scenario.close()
        locales.applicationLocales = originalLocales
        context.deleteSharedPreferences(name)
    }
    @Test fun language_switch_preserves_draft_and_does_not_restart_repeatedly() {
        // Resources.getSystem() in this process follows the app's own language; LocaleManager reports the device's.
        val system = locales.systemLocales[0].toLanguageTag()
        for ((language, tags) in listOf(AppLanguage.ENGLISH to "en", AppLanguage.ZH_HANS to "zh-Hans",
            AppLanguage.SYSTEM to "")) {
            creations.set(0)
            lastChange = SystemClock.uptimeMillis()
            rule.runOnIdle { model.language(language) }
            rule.waitUntil(10_000) {
                creations.get() > 4 || (!model.state.value.busy && model.state.value.language == language &&
                    locales.applicationLocales.toLanguageTags() == tags)
            }
            // LocaleManager accepts the request before Android dispatches the configuration change.
            val shown = settled(tags.ifEmpty { system })
            assertTrue("Repeated Activity recreation; guard stopped the test Activity", creations.get() <= 1)
            assertTrue("Language must settle after one configuration change: $language shows ${shownTag()}", shown)
            assertTrue(model.state.value.draft.accepted)
            assertTrue(model.state.value.draft.introSeen)
            assertEquals(OnboardingStep.WELCOME, model.state.value.draft.step)
        }
    }

    private companion object {
        /** Longer than a recreation takes to follow the one before it, if the app were looping. */
        const val QUIET_MS = 1_500L
    }
}
