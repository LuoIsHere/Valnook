package dev.valnook.feature.wallet

import androidx.compose.runtime.MonotonicFrameClock
import dev.valnook.domain.model.DomainException
import dev.valnook.domain.model.ErrorCode
import dev.valnook.domain.repository.WalletAuthentication
import dev.valnook.domain.repository.WalletAuthenticator
import dev.valnook.domain.repository.WalletPrivateContent
import dev.valnook.domain.repository.WalletPrivateException
import dev.valnook.domain.repository.WalletPrivateProblem
import dev.valnook.domain.repository.WalletPrivateRepository
import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class WalletPrivateStateTest {
    @Test fun late_input_callbacks_cannot_replace_saving_drafts_or_reopen_saved_editor() = runTest {
        val state=state(Vault().apply { saveDelay=100 })
        state.flip();advanceUntilIdle();state.edit();advanceUntilIdle()
        state.confirmWarning(false);advanceUntilIdle()
        val original=state.draft!!
        state.save();state.updateDraft(original.copy(cvv1="1234"))
        assertEquals(original,state.draft)
        advanceUntilIdle();assertNull(state.draft)
        state.updateDraft(original);assertNull(state.draft)
    }
    @Test fun copy_feedback_expires_restarts_and_is_cleared_when_backgrounded() = runTest {
        val state=state(Vault())
        state.reportCopy(true);advanceTimeBy(1500);assertEquals(true,state.copyNotice)
        state.reportCopy(false);advanceTimeBy(1000);assertEquals(false,state.copyNotice)
        advanceUntilIdle();assertNull(state.copyNotice);assertFalse(state.lastCopySucceeded)
        state.reportCopy(true);state.conceal();assertNull(state.copyNotice)
    }
    private class Vault : WalletPrivateRepository {
        var value = WalletPrivateContent(number = "TEST-ONLY", revision = 1)
        var readDelay = 0L
        var dismissDelay = 0L
        var saveDelay = 0L
        var failSave = false
        /** Thrown one per call, before the calls after them succeed. */
        val readFailures = ArrayDeque<Exception>()
        val saveFailures = ArrayDeque<Exception>()
        override suspend fun read(cardId: Long): WalletPrivateContent {
            withContext(NonCancellable) { delay(readDelay) }
            readFailures.removeFirstOrNull()?.let { throw it }
            return value
        }
        override suspend fun warningDismissed() = false
        override suspend fun dismissWarning() { withContext(NonCancellable) { delay(dismissDelay) } }
        override suspend fun save(cardId: Long, content: WalletPrivateContent): WalletPrivateContent {
            withContext(NonCancellable) { delay(saveDelay) }
            check(!failSave) { "Injected storage failure" }
            saveFailures.removeFirstOrNull()?.let { throw it }
            return content.copy(revision = content.revision + 1).also { value = it }
        }
    }

    /** Answers with [answer] after [delayMillis]; counts the prompts and notes one closed by cancellation. */
    private class Prompt(var answer: WalletAuthentication = WalletAuthentication.CONFIRMED,
        private val delayMillis: Long = 0) : WalletAuthenticator {
        var asked = 0
        var cancelled = false
        override suspend fun authenticate(): WalletAuthentication {
            asked++
            try { delay(delayMillis) } catch (cancel: CancellationException) { cancelled = true; throw cancel }
            return answer
        }
    }

    private fun authenticationRequired() = WalletPrivateException(WalletPrivateProblem.AUTHENTICATION_REQUIRED)

    private fun TestScope.state(vault: Vault, prompt: WalletAuthenticator? = null,
        reduced: Boolean = false): WalletPrivateState {
        val frames = object : MonotonicFrameClock {
            override suspend fun <R> withFrameNanos(onFrame: (Long) -> R): R {
                delay(16)
                return onFrame(testScheduler.currentTime * 1_000_000)
            }
        }
        return WalletPrivateState(1, vault, CoroutineScope(coroutineContext + frames), prompt, reduced)
    }

    @Test fun reduced_motion_turns_the_card_at_once() = runTest {
        val state = state(Vault(), reduced = true)
        state.flip(); runCurrent()
        assertEquals(180f, state.angle.value, 0f); assertNotNull(state.content)
        state.front()
        assertEquals(0f, state.angle.value, 0f); assertNull(state.content)
        // No frame was waited for in either direction.
        assertEquals(0L, currentTime)
    }

    @Test fun rapid_flip_reverses_from_current_angle_and_finishes_on_last_requested_face() = runTest {
        val state = state(Vault())
        state.flip(); advanceTimeBy(240); runCurrent()
        val turningBack = state.angle.value
        assertTrue(turningBack > 0f && turningBack < 180f)
        state.flip(); runCurrent()
        assertEquals(turningBack, state.angle.value, .01f)
        advanceTimeBy(96); runCurrent()
        assertTrue(state.angle.value < turningBack)
        val turningFront = state.angle.value
        state.flip(); runCurrent()
        assertEquals(turningFront, state.angle.value, .01f)
        advanceUntilIdle()
        assertEquals(180f, state.angle.value, .01f); assertNotNull(state.content)
        state.flip(); advanceUntilIdle()
        assertEquals(0f, state.angle.value, .01f); assertNull(state.content)
    }

    @Test fun a_flip_runs_past_the_face_and_settles_on_it() = runTest {
        val state = state(Vault())
        state.flip()
        val over = List(60) { advanceTimeBy(16); runCurrent(); state.angle.value }
        advanceUntilIdle()
        assertTrue("peak ${over.max()}", over.max() in 183f..195f)
        assertEquals(180f, state.angle.value, 0f); assertNotNull(state.content)
        state.flip()
        val back = List(60) { advanceTimeBy(16); runCurrent(); state.angle.value }
        advanceUntilIdle()
        assertTrue("lowest ${back.min()}", back.min() < 0f)
        assertEquals(0f, state.angle.value, 0f); assertNull(state.content)
    }

    @Test fun turning_to_the_front_before_a_return_never_passes_it() = runTest {
        val state = state(Vault())
        state.flip(); advanceUntilIdle()
        val seen = mutableListOf<Float>()
        launch(frames()) { state.front() }
        repeat(40) { advanceTimeBy(16); runCurrent(); seen += state.angle.value }
        advanceUntilIdle()
        assertTrue("lowest ${seen.min()}", seen.min() >= 0f)
        assertEquals(0f, state.angle.value, 0f); assertNull(state.content)
    }

    @Test fun a_return_while_the_card_swings_past_its_front_still_ends_square_on_it() = runTest {
        val state = state(Vault())
        state.flip(); advanceUntilIdle()
        state.flip()
        repeat(60) { if (state.angle.value >= 0f) { advanceTimeBy(16); runCurrent() } }
        assertTrue("angle ${state.angle.value}", state.angle.value < 0f)
        launch(frames()) { state.front() }
        advanceUntilIdle()
        assertEquals(0f, state.angle.value, 0f); assertNull(state.content)
    }

    /** A frame every 16ms of test time, for animations run in the test's own coroutines. */
    private fun TestScope.frames() = object : MonotonicFrameClock {
        override suspend fun <R> withFrameNanos(onFrame: (Long) -> R): R {
            delay(16); return onFrame(testScheduler.currentTime * 1_000_000)
        }
    }

    @Test fun delayed_read_cannot_reveal_private_content_after_backgrounding() = runTest {
        val state = state(Vault().apply { readDelay = 300 })
        state.flip(); runCurrent(); assertTrue(state.loading)
        state.conceal(); advanceUntilIdle()
        assertNull(state.content); assertNull(state.draft); assertFalse(state.sensitive)
        assertFalse(state.loading); assertEquals(0f, state.angle.value, .01f)
    }

    @Test fun cancelling_warning_prevents_late_confirmation_from_opening_editor() = runTest {
        val state = state(Vault().apply { dismissDelay = 300 })
        state.flip(); advanceUntilIdle(); state.edit(); advanceUntilIdle()
        assertTrue(state.warning)
        state.confirmWarning(true); runCurrent()
        state.cancelWarning(); advanceUntilIdle()
        assertFalse(state.warning); assertNull(state.draft); assertNotNull(state.content)
    }

    @Test fun failed_save_preserves_draft_and_previous_content_and_can_be_retried() = runTest {
        val vault = Vault().apply { failSave = true }
        val state = state(vault)
        state.flip(); advanceUntilIdle(); state.edit(); advanceUntilIdle()
        state.confirmWarning(false); advanceUntilIdle()
        val draft = state.draft!!.copy(number = "NEW-TEST-ONLY")
        state.draft = draft; state.save(); advanceUntilIdle()
        assertEquals(WalletPrivateNotice.UNAVAILABLE, state.notice); assertFalse(state.saving)
        assertEquals(draft, state.draft)
        assertEquals("TEST-ONLY", state.content!!.number); assertEquals(state.content, vault.value)
        vault.failSave = false; state.save(); advanceUntilIdle()
        assertNull(state.notice); assertNull(state.draft); assertEquals(draft.number, state.content!!.number)
    }

    @Test fun completed_save_after_backgrounding_does_not_reopen_private_ui() = runTest {
        val vault = Vault().apply { saveDelay = 300 }
        val state = state(vault)
        state.flip(); advanceUntilIdle(); state.edit(); advanceUntilIdle()
        state.confirmWarning(false); advanceUntilIdle()
        state.draft = state.draft!!.copy(number = "NEW-TEST-ONLY")
        state.save(); runCurrent(); state.conceal(); advanceUntilIdle()
        assertNull(state.content); assertNull(state.draft); assertFalse(state.sensitive); assertFalse(state.saving)
        assertEquals("NEW-TEST-ONLY", vault.value.number)
    }

    @Test fun return_waits_until_front_animation_finishes_and_clears_plaintext() = runTest {
        val state = state(Vault())
        state.flip(); advanceUntilIdle()
        var returned = false
        // Use the state's frame clock through the same test helper scope for the return animation.
        val frames = object : MonotonicFrameClock {
            override suspend fun <R> withFrameNanos(onFrame: (Long) -> R): R {
                delay(16); return onFrame(testScheduler.currentTime * 1_000_000)
            }
        }
        launch(frames) { state.front(); returned = true }
        advanceTimeBy(200); runCurrent()
        assertFalse(returned); assertTrue(state.angle.value > 0f)
        advanceUntilIdle()
        assertTrue(returned); assertEquals(0f, state.angle.value, .01f); assertNull(state.content)
    }

    @Test fun backgrounding_while_turning_to_the_front_ends_the_turn_and_lets_the_return_finish() = runTest {
        val state = state(Vault())
        state.flip(); advanceUntilIdle()
        var finished = false
        // As the screen's return does: what follows the turn runs in a finally, since backgrounding cuts it short.
        val turn = launch(frames()) { try { state.front() } finally { finished = true } }
        advanceTimeBy(48); runCurrent()
        assertTrue(state.angle.value > 0f); assertFalse(finished)
        state.conceal(); advanceUntilIdle()
        assertTrue(turn.isCompleted); assertTrue(finished)
        assertEquals(0f, state.angle.value, 0f); assertNull(state.content); assertFalse(state.sensitive)
    }

    @Test fun a_read_that_needs_the_user_asks_once_and_then_shows_the_details() = runTest {
        val vault = Vault().apply { readFailures += authenticationRequired() }
        val prompt = Prompt()
        val state = state(vault, prompt)
        state.flip(); advanceUntilIdle()
        assertEquals(1, prompt.asked); assertEquals(vault.value, state.content)
        assertEquals(180f, state.angle.value, .01f); assertNull(state.notice)
        // Editing what is already shown asks nothing more.
        state.edit(); advanceUntilIdle(); state.confirmWarning(false); advanceUntilIdle()
        assertEquals(vault.value, state.draft); assertEquals(1, prompt.asked)
    }

    @Test fun saved_details_ask_on_every_turn_over_even_while_the_key_would_open_without() = runTest {
        val vault = Vault()
        val prompt = Prompt()
        val state = state(vault, prompt)
        state.flip(); advanceUntilIdle()
        assertEquals(1, prompt.asked); assertEquals(vault.value, state.content)
        state.flip(); advanceUntilIdle(); state.flip(); advanceUntilIdle()
        assertEquals(2, prompt.asked); assertEquals(vault.value, state.content)
        // Closed: nothing is shown or reported, and the card stays on its front.
        state.flip(); advanceUntilIdle(); prompt.answer = WalletAuthentication.CANCELLED
        state.flip(); advanceUntilIdle()
        assertEquals(3, prompt.asked); assertNull(state.content); assertFalse(state.desiredBack)
        assertEquals(0f, state.angle.value, .01f); assertNull(state.notice)
        // Not completed: explained, as for a refusal.
        prompt.answer = WalletAuthentication.FAILED
        state.flip(); advanceUntilIdle()
        assertEquals(WalletPrivateNotice.NOT_CONFIRMED, state.notice); assertNull(state.content)
        // An empty back has nothing to protect.
        state.notice = null; vault.value = WalletPrivateContent()
        state.flip(); advanceUntilIdle()
        assertEquals(4, prompt.asked); assertEquals(WalletPrivateContent(), state.content)
    }

    @Test fun closing_the_prompt_keeps_the_front_or_the_draft_and_reports_nothing() = runTest {
        val vault = Vault().apply { readFailures += authenticationRequired() }
        val prompt = Prompt(WalletAuthentication.CANCELLED)
        val state = state(vault, prompt)
        state.flip(); advanceUntilIdle()
        assertNull(state.content); assertFalse(state.desiredBack); assertFalse(state.loading)
        assertEquals(0f, state.angle.value, .01f); assertNull(state.notice)
        prompt.answer = WalletAuthentication.CONFIRMED
        state.flip(); advanceUntilIdle()
        state.edit(); advanceUntilIdle(); state.confirmWarning(false); advanceUntilIdle()
        val draft = state.draft!!.copy(number = "NEW-TEST-ONLY")
        state.draft = draft
        vault.saveFailures += authenticationRequired(); prompt.answer = WalletAuthentication.CANCELLED
        state.save(); advanceUntilIdle()
        assertEquals(draft, state.draft); assertFalse(state.saving); assertNull(state.notice)
        assertEquals("TEST-ONLY", vault.value.number)
        // Saved once the user confirms on the next try.
        vault.saveFailures += authenticationRequired(); prompt.answer = WalletAuthentication.CONFIRMED
        state.save(); advanceUntilIdle()
        assertNull(state.draft); assertEquals("NEW-TEST-ONLY", state.content!!.number); assertEquals(4, prompt.asked)
    }

    @Test fun each_failure_is_explained_by_its_reason_and_the_card_stays_on_its_front() = runTest {
        fun notice(prompt: Prompt?, vararg failures: Exception): WalletPrivateNotice? {
            val state = state(Vault().apply { readFailures += failures }, prompt)
            state.flip(); advanceUntilIdle()
            assertNull(state.content); assertFalse(state.desiredBack); assertEquals(0f, state.angle.value, .01f)
            return state.notice
        }
        fun problem(reason: WalletPrivateProblem) = WalletPrivateException(reason)
        val unused = Prompt()
        assertEquals(WalletPrivateNotice.KEY_INVALIDATED, notice(unused, problem(WalletPrivateProblem.KEY_INVALIDATED)))
        assertEquals(WalletPrivateNotice.UNAVAILABLE, notice(unused, IllegalStateException("Injected")))
        assertEquals(0, unused.asked)
        assertEquals(WalletPrivateNotice.NOT_CONFIRMED,
            notice(Prompt(WalletAuthentication.FAILED), authenticationRequired()))
        assertEquals(WalletPrivateNotice.NOT_CONFIRMED, notice(null, authenticationRequired()))
        // Still refused after the user confirmed: reported, never asked a second time.
        val confirmed = Prompt()
        assertEquals(WalletPrivateNotice.NOT_CONFIRMED,
            notice(confirmed, authenticationRequired(), authenticationRequired()))
        assertEquals(1, confirmed.asked)
    }

    @Test fun without_a_screen_lock_the_card_turns_over_to_ask_for_one_and_reads_once_one_is_set() = runTest {
        val vault = Vault().apply { readFailures += WalletPrivateException(WalletPrivateProblem.NO_SCREEN_LOCK) }
        val prompt = Prompt()
        val state = state(vault, prompt)
        state.flip(); advanceUntilIdle()
        assertTrue(state.needsScreenLock); assertTrue(state.desiredBack); assertNull(state.content)
        assertEquals(180f, state.angle.value, .01f); assertNull(state.notice); assertEquals(0, prompt.asked)
        // Nothing to edit on that back.
        state.edit(); advanceUntilIdle(); assertFalse(state.editing)
        state.flip(); advanceUntilIdle()
        assertFalse(state.needsScreenLock); assertFalse(state.sensitive)
        // With a lock set since, the next turn over shows the details.
        state.flip(); advanceUntilIdle()
        assertFalse(state.needsScreenLock); assertEquals(vault.value, state.content)
        // A lock removed while editing: explained, and the draft stays open.
        state.edit(); advanceUntilIdle(); state.confirmWarning(false); advanceUntilIdle()
        val draft = state.draft!!.copy(number = "NEW-TEST-ONLY")
        state.draft = draft
        vault.saveFailures += WalletPrivateException(WalletPrivateProblem.NO_SCREEN_LOCK)
        state.save(); advanceUntilIdle()
        assertEquals(WalletPrivateNotice.NO_SCREEN_LOCK, state.notice); assertEquals(draft, state.draft)
        assertFalse(state.needsScreenLock)
    }

    @Test fun a_prompt_that_finds_no_screen_lock_turns_the_card_over_the_same_way_until_backgrounded() = runTest {
        val vault = Vault().apply { readFailures += authenticationRequired() }
        val state = state(vault, Prompt(WalletAuthentication.NO_SCREEN_LOCK))
        state.flip(); advanceUntilIdle()
        assertTrue(state.needsScreenLock); assertEquals(180f, state.angle.value, .01f); assertNull(state.notice)
        state.conceal(); advanceUntilIdle()
        assertFalse(state.needsScreenLock); assertFalse(state.sensitive); assertFalse(state.desiredBack)
    }

    @Test fun a_save_overtaken_elsewhere_closes_the_editor_and_turns_to_the_front() = runTest {
        val vault = Vault()
        val state = state(vault)
        state.flip(); advanceUntilIdle()
        state.edit(); advanceUntilIdle(); state.confirmWarning(false); advanceUntilIdle()
        state.draft = state.draft!!.copy(number = "NEW-TEST-ONLY")
        vault.saveFailures += DomainException(ErrorCode.STALE_RECORD)
        state.save(); advanceUntilIdle()
        assertEquals(WalletPrivateNotice.CHANGED_ELSEWHERE, state.notice)
        assertNull(state.draft); assertNull(state.content); assertFalse(state.saving); assertFalse(state.desiredBack)
        assertEquals(0f, state.angle.value, .01f); assertEquals("TEST-ONLY", vault.value.number)
        // Turning over again reads the details anew.
        state.notice = null; state.flip(); advanceUntilIdle()
        assertEquals(vault.value, state.content)
    }

    @Test fun backgrounding_while_the_prompt_is_open_closes_it_and_reveals_nothing() = runTest {
        val vault = Vault().apply { readFailures += authenticationRequired() }
        val prompt = Prompt(delayMillis = 5_000)
        val state = state(vault, prompt)
        state.flip(); advanceTimeBy(1_000); runCurrent()
        assertEquals(1, prompt.asked); assertTrue(state.loading)
        state.conceal(); advanceUntilIdle()
        assertTrue(prompt.cancelled); assertNull(state.content); assertFalse(state.sensitive); assertNull(state.notice)
    }
}
