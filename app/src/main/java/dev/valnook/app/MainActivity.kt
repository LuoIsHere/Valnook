package dev.valnook.app
import android.os.Bundle
import android.content.Context
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.CompositionLocalProvider
import androidx.lifecycle.lifecycleScope
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject
import dev.valnook.app.di.AppSessionManager
import dev.valnook.app.navigation.ValnookRoot
import dev.valnook.app.webadmin.AppWebAdminCoordinator
import dev.valnook.data.appearance.DeviceAppearanceStore
import dev.valnook.app.appearance.applySavedTheme
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import dev.valnook.domain.webadmin.WebAdminPhase
import dev.valnook.feature.wallet.LocalWalletAuthenticator
import dev.valnook.feature.wallet.SystemWalletAuthenticator
import android.view.WindowManager
import android.content.Intent
import android.content.IntentSender
import android.hardware.biometrics.BiometricManager.Authenticators
import android.view.KeyEvent
import androidx.compose.runtime.snapshotFlow
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.repeatOnLifecycle
import dev.valnook.app.lock.ActivityWindows
import dev.valnook.app.lock.AppLock
import dev.valnook.app.lock.AppLockGate
import dev.valnook.domain.encryption.AppLockState
import kotlinx.coroutines.delay
@AndroidEntryPoint
class MainActivity:ComponentActivity() {
    @Inject lateinit var sessions:AppSessionManager
    @Inject lateinit var webAdmin:AppWebAdminCoordinator
    @Inject lateinit var updates:dev.valnook.app.update.AppUpdates
    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(newBase)
        applySavedTheme(newBase)
    }
    /** Bill pages asked for by a fresh start or a shortcut, until the root opens them. */
    private val launchRequests = dev.valnook.app.quick.LaunchRequests()
    private val calendarDayRequests = kotlinx.coroutines.flow.MutableStateFlow<Long?>(null)
    private val lock by lazy(LazyThreadSafetyMode.NONE) { AppLock.of(this) }
    private val windows by lazy(LazyThreadSafetyMode.NONE) { ActivityWindows(this) }
    /** Brought to the front by a shortcut only to go back at once: the lock is not told of its start, resume or stop. */
    private var passing = false
    override fun onCreate(savedInstanceState:Bundle?) {
        super.onCreate(savedInstanceState)
        dev.valnook.app.quick.QuickEntryPreferences.of(this).launchTarget(intent, savedInstanceState != null)?.let { target ->
            val shortcut = dev.valnook.app.quick.QuickShortcuts.target(intent) != null
            // Started for a shortcut while this screen would be locked: its page opens restricted, and this screen
            // ends before it shows anything.
            if (shortcut && lock.restrictsShare()) {
                openRestricted(target)
                finish()
                return
            }
            launchRequests.request(target, shortcut)
            if (shortcut) dev.valnook.app.quick.QuickShortcuts.reportUsed(this, target)
        }
        captureCalendarDeepLink(intent)
        enableEdgeToEdge()
        window.isNavigationBarContrastEnforced=false
        val appearance = DeviceAppearanceStore.of(this)
        // The theme is applied as the screen starts (see applySavedTheme), so a new one, chosen in settings or brought
        // back by restoring a backup, starts the screen again. Every other change shows at once.
        val startTheme = appearance.settings.value.theme
        lifecycleScope.launch { appearance.settings.collect { if (it.theme != startTheme) recreate() } }
        lifecycleScope.launch {
            // The screen stays on while the web admin serves, and while a OneDrive backup or a picture transfer runs:
            // the app has no background service, so turning the screen off would stop them.
            kotlinx.coroutines.flow.combine(webAdmin.state, sessions.observeCloudState(), sessions.observeCloudImages()) { web, cloud, images ->
                web.phase == WebAdminPhase.ACTIVE ||
                    images.checking || images.uploading != null || images.fetching != null || images.moving != null ||
                    cloud.attemptState in setOf(dev.valnook.domain.cloud.BackupAttemptState.CONNECTING,
                        dev.valnook.domain.cloud.BackupAttemptState.PREPARING,
                        dev.valnook.domain.cloud.BackupAttemptState.UPLOADING, dev.valnook.domain.cloud.BackupAttemptState.VERIFYING)
            }.distinctUntilChanged().collectLatest { keepOn ->
                if (keepOn) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            }
        }
        // The system takes the recents picture on leaving, before the lock applies, so none is kept while it is on.
        lifecycleScope.launch { lock.enabled.collect { setRecentsScreenshotEnabled(!it) } }
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                snapshotFlow { lock.state.value }.collectLatest { state ->
                    followLock(state)
                    // A window opened while locked (a notice after a shortcut, say) would show above the lock page.
                    while (state.locked) {
                        delay(WINDOW_CHECK_MS)
                        windows.hide()
                    }
                }
            }
        }
        val walletAuthenticator = SystemWalletAuthenticator(this)
        // The lock guards no key, so weak biometrics such as most face unlock may open it too.
        val lockAuthenticator = SystemWalletAuthenticator(this,
            Authenticators.BIOMETRIC_WEAK or Authenticators.DEVICE_CREDENTIAL, R.string.app_lock_prompt_title)
        setContent {
            AppLockGate(lock.state.value, lockAuthenticator, lock::ask, lock::answered) {
                CompositionLocalProvider(LocalWalletAuthenticator provides walletAuthenticator) {
                    val settings by appearance.settings.collectAsState()
                    ValnookRoot(sessions, webAdmin, settings, onAppearanceChange = appearance::save,
                        launchRequests = launchRequests, updates = updates,
                        onReminderScheduleChanged = sessions::reconcileReminderSchedule,
                        calendarDayRequests = calendarDayRequests) {
                        lifecycleScope.launch {
                            webAdmin.stop()
                            sessions.exitDemo()
                            finish()
                        }
                    }
                }
            }
        }
    }
    /**
     * A shortcut used while the app runs: its page opens above the current one. While this screen would be locked,
     * the page opens restricted instead, and this screen, which the shortcut brought to the front, goes back unseen:
     * judging it would ask for the user on a screen that is about to go.
     */
    override fun onNewIntent(intent: android.content.Intent) {
        super.onNewIntent(intent)
        if (captureCalendarDeepLink(intent)) return
        val target = dev.valnook.app.quick.QuickShortcuts.target(intent) ?: return
        if (lock.restrictsShare()) {
            lock.passedOver()
            followLock(lock.state.value)
            passing = true
            openRestricted(target)
            moveTaskToBack(true)
            return
        }
        launchRequests.request(target, shortcut = true)
        dev.valnook.app.quick.QuickShortcuts.reportUsed(this, target)
    }
    /**
     * Opens a shortcut's page with nothing existing in view. Started from the application rather than from this
     * activity: a page this activity starts counts as one it comes back from, which would let it open unlocked.
     */
    private fun openRestricted(target: dev.valnook.feature.settings.QuickLaunchTarget) {
        applicationContext.startActivity(dev.valnook.app.quick.RestrictedEntryActivity.intent(this, target))
        dev.valnook.app.quick.QuickShortcuts.reportUsed(this, target)
    }
    private fun captureCalendarDeepLink(intent: Intent?): Boolean {
        val extra = dev.valnook.app.reminder.ReminderNotifier.EXTRA_CALENDAR_DAY
        if (intent == null || !intent.hasExtra(extra)) return false
        calendarDayRequests.value = intent.getLongExtra(extra, 0L)
        intent.removeExtra(extra)
        return true
    }

    override fun onStart() {
        super.onStart()
        // Judged before the first frame is drawn; the windows above follow at once rather than on the next check.
        if (!passing) lock.started()
        followLock(lock.state.value)
        lifecycleScope.launch { sessions.reconcileCloudSchedule() }
        sessions.reconcileReminderSchedule()
        sessions.requestFxSync()
        sessions.requestQuoteSync()
        sessions.onForegroundStarted()
    }
    override fun onResume() {
        super.onResume()
        if (!passing) lock.resumed()
    }
    override fun onStop() {
        super.onStop()
        if (!isChangingConfigurations) {
            sessions.onForegroundStopped()
            if (!passing) lock.stopped()
            passing = false
            followLock(lock.state.value)
        }
        if (!isChangingConfigurations && webAdmin.state.value.phase != WebAdminPhase.CLOSED) {
            webAdmin.onPhoneBackgrounded()
        }
    }

    // Back on the locked page leaves the app as it is, rather than reaching the pages behind the lock. The key comes
    // here before onBackPressed and every back handler of the pages; nothing behind the lock can hold the focus.
    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (keyCode == KeyEvent.KEYCODE_BACK && lock.state.value.locked) return true
        return super.onKeyDown(keyCode, event)
    }

    override fun onKeyUp(keyCode: Int, event: KeyEvent): Boolean {
        if (keyCode == KeyEvent.KEYCODE_BACK && lock.state.value.locked) {
            if (!event.isCanceled) moveTaskToBack(true)
            return true
        }
        return super.onKeyUp(keyCode, event)
    }

    // Every page the app opens itself goes through these two: startActivity, the result launchers (pickers,
    // documents) and the OneDrive sign-in, which starts its page from this activity, on a thread of its own. Coming
    // back from such a page is not a new start for the lock, within its limit.
    @Deprecated("Deprecated in ComponentActivity")
    override fun startActivityForResult(intent: Intent, requestCode: Int, options: Bundle?) {
        departing { @Suppress("DEPRECATION") super.startActivityForResult(intent, requestCode, options) }
    }

    @Deprecated("Deprecated in ComponentActivity")
    override fun startIntentSenderForResult(intent: IntentSender, requestCode: Int, fillInIntent: Intent?,
        flagsMask: Int, flagsValues: Int, extraFlags: Int, options: Bundle?) {
        departing {
            @Suppress("DEPRECATION")
            super.startIntentSenderForResult(intent, requestCode, fillInIntent, flagsMask, flagsValues, extraFlags, options)
        }
    }

    private inline fun departing(start: () -> Unit) {
        // The lock is kept on the main thread. Posted from another thread, the note is still handled before this
        // activity stops for the page: the system only reports that after the start below.
        runOnUiThread { lock.departing() }
        try {
            start()
        } catch (error: Throwable) {
            runOnUiThread { lock.departureFailed() }
            throw error
        }
    }

    private fun followLock(state: AppLockState) {
        if (state.locked || state.covered) windows.hide() else windows.restore()
    }

    private companion object {
        const val WINDOW_CHECK_MS = 100L
    }
}
