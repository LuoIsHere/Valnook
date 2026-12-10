package dev.valnook.app.lock

import android.app.KeyguardManager
import android.content.Context
import android.os.SystemClock
import androidx.compose.runtime.State
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.snapshots.Snapshot
import androidx.core.content.edit
import dev.valnook.domain.encryption.AppLockRules
import dev.valnook.domain.encryption.AppLockSettings
import dev.valnook.domain.encryption.AppLockState
import dev.valnook.domain.repository.WalletAuthentication
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * The start-up lock of this process: its setting, kept in plain preferences on this device (never in a backup, and
 * not reset by clearing the data, like the theme), and [AppLockRules] fed by the main screen's lifecycle. One per
 * process, shared by the main screen, the share page and the Encryption page. Main thread only.
 */
class AppLock private constructor(context: Context) : AppLockSettings {
    private val app = context.applicationContext
    private val preferences = app.getSharedPreferences("app_lock", Context.MODE_PRIVATE)
    private val on = MutableStateFlow(preferences.getBoolean(ENABLED, false))
    private val rules = AppLockRules({ on.value }, ::screenLockSet, SystemClock::elapsedRealtime)
    private val gate = mutableStateOf(rules.state)

    override val enabled: StateFlow<Boolean> = on.asStateFlow()

    /**
     * What the main screen shows of the lock. A snapshot state, applied as soon as it changes: the next frame is
     * composed from it before it is drawn, which a flow collected by the screen would not ensure.
     */
    val state: State<AppLockState> get() = gate

    override fun screenLockSet(): Boolean = app.getSystemService(KeyguardManager::class.java).isDeviceSecure

    override fun setEnabled(on: Boolean) {
        preferences.edit { putBoolean(ENABLED, on) }
        this.on.value = on
        // Either way the user was just confirmed: turning it on does not lock the screen they are on.
        rules.unlocked()
        publish()
    }

    /** See [AppLockRules.departing]. */
    fun departing() = rules.departing()

    /** See [AppLockRules.departureFailed]. */
    fun departureFailed() = rules.departureFailed()

    /** See [AppLockRules.stopped]; not for a configuration change. */
    fun stopped() {
        rules.stopped()
        publish()
    }

    /** See [AppLockRules.passedOver]. */
    fun passedOver() {
        rules.passedOver()
        publish()
    }

    /** See [AppLockRules.started]. */
    fun started() {
        rules.started()
        publish()
    }

    /** See [AppLockRules.resumed]. */
    fun resumed() = rules.resumed()

    /** See [AppLockRules.ask]. */
    fun ask() {
        rules.ask()
        publish()
    }

    /** See [AppLockRules.answered]. */
    fun answered(result: WalletAuthentication) {
        rules.answered(result)
        publish()
    }

    /** Whether a share opening now must keep existing data out of view. */
    fun restrictsShare(): Boolean = rules.wouldLock()

    /** See [AppLockRules.shareCloses]; [leftAt] is on [now]. */
    fun shareCloses(leftAt: Long?, departed: Boolean, newProcess: Boolean): Boolean =
        rules.shareCloses(leftAt, departed, newProcess)

    /** The lock's clock: elapsed time since boot, in milliseconds. */
    fun now(): Long = SystemClock.elapsedRealtime()

    private fun publish() {
        gate.value = rules.state
        Snapshot.sendApplyNotifications()
    }

    companion object {
        private const val ENABLED = "enabled"
        // Holds the application context only, which lives as long as the process.
        @Suppress("StaticFieldLeak")
        @Volatile private var instance: AppLock? = null

        fun of(context: Context): AppLock =
            instance ?: synchronized(this) { instance ?: AppLock(context).also { instance = it } }
    }
}
