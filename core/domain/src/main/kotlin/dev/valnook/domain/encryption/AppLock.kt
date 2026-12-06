package dev.valnook.domain.encryption

import dev.valnook.domain.repository.WalletAuthentication
import kotlinx.coroutines.flow.StateFlow

/** The start-up lock as the Encryption page sees it: a setting of this device, off by default, never in a backup. */
interface AppLockSettings {
    /** Whether the user turned the lock on; it only applies while [screenLockSet]. */
    val enabled: StateFlow<Boolean>

    /** Whether a secure screen lock is set now. Without one the lock lets the app open, since it could not ask. */
    fun screenLockSet(): Boolean

    /** Turns the lock on or off. The caller has had the user confirmed just before, for either. */
    fun setEnabled(on: Boolean)
}

/** What the main screen shows of the start-up lock. */
data class AppLockState(
    /** The main screen is behind the lock. */
    val locked: Boolean = false,
    /** Counts the times the system prompt was asked for; the screen shows it once for each. */
    val prompt: Int = 0,
    /** The prompt asked for by [prompt] has not ended yet. */
    val prompting: Boolean = false,
    /** The last prompt ended without confirming the user, other than by the user closing it. */
    val failed: Boolean = false,
    /**
     * The main screen is out of view while the lock is on. Nothing of it is drawn until it is back and judged, so the
     * first frame on coming back cannot show what was there, whichever the system draws first.
     */
    val covered: Boolean = false,
)

/**
 * When the start-up lock asks for the user. It is a gate over the main screen, not a key: what it keeps out of view
 * stays readable to the app. Call it on one thread (the main thread). [now] is a clock that only moves forward, such
 * as the elapsed time since boot, in milliseconds, so changing the date does not open or close the lock.
 *
 * - Locked at the first start in this process while the lock is on, and after the main screen was out of view for
 *   longer than [GRACE_MS]. Coming back sooner does not ask again.
 * - Out of view for a page the main screen opened itself (a file picker, the sign-in page, the system settings) does
 *   not count, for up to [DEPARTURE_MS]: leaving the app from such a page must not keep it open for good.
 * - Without a screen lock nothing is locked: the prompt could not be shown, and removing the lock asked for it.
 * - A configuration change (rotation, theme, language) is not leaving; the caller does not report those stops.
 * - Each time the locked screen comes into view the prompt is asked for once. Closed, it waits for [ask].
 * - Out of view while the lock is on, for any reason, the screen is covered until it comes back and is judged again.
 */
class AppLockRules(
    private val enabled: () -> Boolean,
    private val screenLockSet: () -> Boolean,
    private val now: () -> Long,
) {
    // Whether the user was confirmed since this process started; until then every start counts as a fresh one.
    private var confirmed = false
    // When the main screen went out of view on its own; null while in view or once the start after it was judged.
    private var leftAt: Long? = null
    // When the main screen opened a page it expects to come back from; null once it is in front again.
    private var departedAt: Long? = null

    /** Changes only through the calls below. Locked from the start, so the first frame is already covered. */
    var state = AppLockState(locked = enabled() && screenLockSet())
        private set

    /** Whether the main screen is behind the lock now. */
    val locked: Boolean get() = state.locked

    /** The main screen is about to open a page of another app or of the system, and expects to come back. */
    fun departing() {
        departedAt = now()
    }

    /** That page could not be opened after all. */
    fun departureFailed() {
        departedAt = null
    }

    /** The main screen went out of view, other than for a configuration change. */
    fun stopped() {
        if (departedAt == null) leftAt = now()
        if (enabled() && screenLockSet()) state = state.copy(covered = true)
    }

    /** The main screen comes into view: it locks when it has to, and then asks for the prompt. */
    fun started() {
        val lock = wouldLock()
        leftAt = null
        state = if (lock) {
            state.copy(locked = true, prompt = state.prompt + 1, prompting = true, failed = false, covered = false)
        } else AppLockState(prompt = state.prompt)
    }

    /** The user asks for the prompt again, from the locked screen. */
    fun ask() {
        if (state.locked && !state.prompting) {
            state = state.copy(prompt = state.prompt + 1, prompting = true, failed = false)
        }
    }

    /** What the prompt came to. An answer when none is awaited (the screen went away meanwhile) is ignored. */
    fun answered(result: WalletAuthentication) {
        if (!state.prompting) return
        state = when (result) {
            WalletAuthentication.CONFIRMED -> return unlocked()
            WalletAuthentication.CANCELLED -> state.copy(prompting = false)
            // The lock was removed meanwhile: the app opens, as it would on coming back.
            WalletAuthentication.NO_SCREEN_LOCK ->
                if (enabled() && screenLockSet()) state.copy(prompting = false, failed = true) else AppLockState(prompt = state.prompt)
            WalletAuthentication.FAILED -> state.copy(prompting = false, failed = true)
        }
    }

    /** The main screen is in front again: the page it opened, if any, has ended. */
    fun resumed() {
        departedAt = null
    }

    /** The user was confirmed: by the lock's prompt, or just before turning the lock on or off. */
    fun unlocked() {
        confirmed = true
        leftAt = null
        departedAt = null
        state = AppLockState(prompt = state.prompt)
    }

    /**
     * Whether the main screen would be locked if it came into view now. The share page asks this when it opens, to
     * know whether it may show existing data.
     */
    fun wouldLock(): Boolean {
        if (!enabled() || !screenLockSet()) return false
        if (state.locked || !confirmed) return true
        val time = now()
        departedAt?.let { return time - it > DEPARTURE_MS }
        return leftAt?.let { time - it > GRACE_MS } ?: false
    }

    companion object {
        /** How long the main screen may be out of view without asking again. Fixed, not a setting. */
        const val GRACE_MS = 30_000L

        /** How long a page the main screen opened may keep it out of view without asking again. */
        const val DEPARTURE_MS = 10 * 60_000L
    }
}
