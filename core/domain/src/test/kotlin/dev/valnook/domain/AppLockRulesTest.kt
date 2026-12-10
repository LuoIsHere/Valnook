package dev.valnook.domain

import dev.valnook.domain.encryption.AppLockRules
import dev.valnook.domain.encryption.AppLockRules.Companion.DEPARTURE_MS
import dev.valnook.domain.encryption.AppLockRules.Companion.GRACE_MS
import dev.valnook.domain.encryption.AppLockState
import dev.valnook.domain.repository.WalletAuthentication
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AppLockRulesTest {
    private var on = true
    private var screenLock = true
    private var time = 1_000_000L
    private fun rules() = AppLockRules({ on }, { screenLock }, { time })

    /** Out of view for [ms], then back in view. */
    private fun AppLockRules.away(ms: Long) {
        stopped()
        time += ms
        started()
        resumed()
    }

    @Test fun while_off_nothing_is_ever_locked() {
        on = false
        val lock = rules()
        assertFalse(lock.locked)
        lock.started()
        assertFalse(lock.locked)
        lock.away(GRACE_MS * 100)
        assertFalse(lock.locked)
        assertFalse(lock.wouldLock())
    }

    @Test fun the_first_start_locks_and_coming_back_within_the_grace_does_not() {
        val lock = rules()
        assertTrue("locked before the first frame", lock.locked)
        lock.started()
        assertTrue(lock.locked)
        // Out of view while still locked: still locked, however short.
        lock.away(1)
        assertTrue(lock.locked)
        lock.unlocked()
        assertFalse(lock.locked)

        lock.away(GRACE_MS)
        assertFalse(lock.locked)
        lock.away(GRACE_MS + 1)
        assertTrue(lock.locked)
    }

    @Test fun a_configuration_change_is_not_leaving() {
        val lock = rules()
        lock.started()
        lock.unlocked()
        // A recreated activity starts again without a stop being reported.
        time += GRACE_MS * 10
        lock.started()
        assertFalse(lock.locked)
    }

    @Test fun a_page_the_app_opened_keeps_it_open_for_a_while_but_not_for_good() {
        val lock = rules()
        lock.started()
        lock.unlocked()
        lock.departing()
        lock.away(DEPARTURE_MS)
        assertFalse("a slow sign-in comes back without asking", lock.locked)

        lock.departing()
        lock.away(DEPARTURE_MS + 1)
        assertTrue("left from that page and came back much later", lock.locked)
    }

    @Test fun once_back_in_front_or_when_the_page_did_not_open_leaving_counts_again() {
        val lock = rules()
        lock.started()
        lock.unlocked()
        // A picker shown over the screen pauses it without a stop; back in front, the next leave is an ordinary one.
        lock.departing()
        lock.resumed()
        lock.away(GRACE_MS + 1)
        assertTrue(lock.locked)

        lock.unlocked()
        lock.departing()
        lock.departureFailed()
        lock.away(GRACE_MS + 1)
        assertTrue(lock.locked)
    }

    @Test fun a_page_that_opens_after_the_user_left_does_not_stretch_the_grace() {
        val lock = rules()
        lock.started()
        lock.unlocked()
        // The page gets ready on another thread; the user leaves meanwhile, and only then is it opened.
        lock.stopped()
        time += 1_000
        lock.departing()
        time += GRACE_MS
        assertTrue(lock.wouldLock())
        lock.started()
        assertTrue(lock.locked)
    }

    @Test fun without_a_screen_lock_the_app_opens_and_locks_again_once_there_is_one() {
        screenLock = false
        val lock = rules()
        assertFalse(lock.locked)
        lock.started()
        assertFalse(lock.locked)
        // Not confirmed meanwhile, so the next start with a screen lock is a fresh one.
        screenLock = true
        lock.away(1)
        assertTrue(lock.locked)

        // Removed while locked and out of view: the app opens.
        screenLock = false
        lock.away(1)
        assertFalse(lock.locked)
    }

    @Test fun a_share_keeps_data_out_of_view_whenever_the_main_screen_would_be_locked() {
        val lock = rules()
        assertTrue("before anyone was confirmed", lock.wouldLock())
        lock.started()
        lock.unlocked()
        lock.stopped()
        time += GRACE_MS
        assertFalse("the main screen was just used", lock.wouldLock())
        time += 1
        assertTrue(lock.wouldLock())
        assertFalse("asking changes nothing", lock.locked)

        on = false
        assertFalse(lock.wouldLock())
    }

    @Test fun a_share_showing_data_closes_once_out_of_view_for_longer_than_the_grace() {
        val lock = rules()
        lock.started()
        lock.unlocked()
        val left = time
        time += GRACE_MS
        assertFalse(lock.shareCloses(left, departed = false, newProcess = false))
        time += 1
        assertTrue(lock.shareCloses(left, departed = false, newProcess = false))
        assertTrue("the clock started again", lock.shareCloses(time + 1, departed = false, newProcess = false))

        on = false
        assertFalse("nothing closes while off", lock.shareCloses(left, departed = false, newProcess = false))
        on = true
        screenLock = false
        assertFalse(lock.shareCloses(left, departed = false, newProcess = false))
    }

    @Test fun a_share_may_stay_away_longer_for_a_page_it_opened_itself() {
        val lock = rules()
        lock.started()
        lock.unlocked()
        val left = time
        time += DEPARTURE_MS
        assertFalse("back from the camera", lock.shareCloses(left, departed = true, newProcess = false))
        time += 1
        assertTrue(lock.shareCloses(left, departed = true, newProcess = false))
    }

    @Test fun a_share_in_use_is_judged_by_its_own_time_away_and_a_rotation_is_not_away() {
        val lock = rules()
        lock.started()
        lock.unlocked()
        lock.stopped()
        // The share opened just after the main screen was left, and was in use since.
        time += GRACE_MS * 4
        assertTrue(lock.wouldLock())
        assertFalse("a short switch to another app", lock.shareCloses(time - 1_000, departed = false, newProcess = false))
        assertFalse("rotated", lock.shareCloses(null, departed = false, newProcess = false))
    }

    @Test fun a_share_made_again_in_a_new_process_closes_until_the_user_is_confirmed_there() {
        // A new process: nobody confirmed in it yet.
        val lock = rules()
        assertTrue(lock.shareCloses(time - 1_000, departed = false, newProcess = true))
        assertTrue("back from the camera too", lock.shareCloses(time - 1_000, departed = true, newProcess = true))
        assertTrue("even without a recorded leave", lock.shareCloses(null, departed = false, newProcess = true))

        lock.started()
        lock.unlocked()
        assertFalse(lock.shareCloses(time - 1_000, departed = false, newProcess = true))
        assertTrue(lock.shareCloses(time - GRACE_MS - 1, departed = false, newProcess = true))

        on = false
        val off = rules()
        assertFalse(off.shareCloses(null, departed = false, newProcess = true))
    }

    @Test fun the_locked_screen_asks_once_each_time_it_comes_into_view_and_again_on_request() {
        val lock = rules()
        assertEquals(AppLockState(locked = true), lock.state)
        lock.started()
        assertEquals(AppLockState(locked = true, prompt = 1, prompting = true), lock.state)

        lock.answered(WalletAuthentication.CANCELLED)
        assertEquals("closed: stays locked and waits", AppLockState(locked = true, prompt = 1), lock.state)
        lock.answered(WalletAuthentication.CONFIRMED)
        assertTrue("no prompt was open, so a late answer is ignored", lock.locked)

        lock.ask()
        lock.ask()
        assertEquals("one prompt at a time", AppLockState(locked = true, prompt = 2, prompting = true), lock.state)
        lock.answered(WalletAuthentication.FAILED)
        assertEquals(AppLockState(locked = true, prompt = 2, failed = true), lock.state)
        lock.ask()
        assertEquals(AppLockState(locked = true, prompt = 3, prompting = true), lock.state)

        // Out of view while the prompt is open: it asks again on coming back.
        lock.away(1)
        assertEquals(AppLockState(locked = true, prompt = 4, prompting = true), lock.state)
        lock.answered(WalletAuthentication.CONFIRMED)
        assertEquals(AppLockState(prompt = 4), lock.state)
        lock.ask()
        assertEquals("nothing to ask while open", AppLockState(prompt = 4), lock.state)
    }

    @Test fun a_prompt_that_finds_no_screen_lock_opens_the_app_only_if_there_is_none() {
        val lock = rules()
        lock.started()
        lock.answered(WalletAuthentication.NO_SCREEN_LOCK)
        assertEquals("still set as far as the app can tell", AppLockState(locked = true, prompt = 1, failed = true), lock.state)

        lock.ask()
        screenLock = false
        lock.answered(WalletAuthentication.NO_SCREEN_LOCK)
        assertEquals(AppLockState(prompt = 2), lock.state)
        // Not confirmed by it, so a screen lock set again later locks the next start.
        screenLock = true
        lock.away(1)
        assertTrue(lock.locked)
    }

    @Test fun out_of_view_the_screen_is_covered_until_it_is_judged_again() {
        val lock = rules()
        lock.started()
        lock.unlocked()
        lock.departing()
        lock.stopped()
        assertTrue("covered even for a page the app opened", lock.state.covered)
        assertFalse(lock.locked)
        lock.started()
        lock.resumed()
        assertEquals(AppLockState(prompt = 1), lock.state)

        lock.stopped()
        time += GRACE_MS + 1
        lock.started()
        assertEquals(AppLockState(locked = true, prompt = 2, prompting = true), lock.state)

        on = false
        lock.unlocked()
        lock.stopped()
        assertFalse("nothing to cover while off", lock.state.covered)
    }

    @Test fun a_screen_passed_over_stays_covered_and_its_time_away_runs_on() {
        val lock = rules()
        lock.started()
        lock.unlocked()
        lock.stopped()
        time += GRACE_MS + 1
        // Brought to the front by a shortcut whose page opens elsewhere, and sent back: nothing asked, nothing drawn.
        assertTrue(lock.wouldLock())
        lock.passedOver()
        assertEquals(AppLockState(prompt = 1, covered = true), lock.state)
        // Its start and stop went unreported, so the next real start still counts the whole time away.
        time += 1
        lock.started()
        assertEquals(AppLockState(locked = true, prompt = 2, prompting = true), lock.state)

        // Started before it is passed over, as the system may do: the prompt asked for is withdrawn, it stays locked.
        lock.unlocked()
        lock.stopped()
        time += GRACE_MS + 1
        lock.started()
        lock.passedOver()
        assertEquals(AppLockState(locked = true, prompt = 3, covered = true), lock.state)
        assertTrue(lock.wouldLock())
        lock.started()
        assertEquals(AppLockState(locked = true, prompt = 4, prompting = true), lock.state)

        // Covered even when nothing covered it before: the screen lock was set while the app was away.
        screenLock = false
        lock.unlocked()
        lock.stopped()
        assertFalse(lock.state.covered)
        screenLock = true
        time += GRACE_MS + 1
        lock.passedOver()
        assertTrue(lock.state.covered)

        on = false
        lock.unlocked()
        lock.passedOver()
        assertFalse("nothing to cover while off", lock.state.covered)
    }

    @Test fun turning_the_lock_on_counts_as_confirmed() {
        on = false
        val lock = rules()
        lock.started()
        // The page asks for the user, then turns the lock on.
        lock.unlocked()
        on = true
        lock.away(GRACE_MS)
        assertFalse(lock.locked)
        lock.away(GRACE_MS + 1)
        assertTrue(lock.locked)
    }
}
