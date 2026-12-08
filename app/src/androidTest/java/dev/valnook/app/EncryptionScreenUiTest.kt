package dev.valnook.app

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.activity.ComponentActivity
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.test.platform.app.InstrumentationRegistry
import dev.valnook.designsystem.ValnookTheme
import dev.valnook.domain.cloud.BackupAttemptState
import dev.valnook.domain.cloud.CLOUD_BACKUP_RETENTION_COUNT
import dev.valnook.domain.cloud.CloudBackupError
import dev.valnook.domain.cloud.CloudBackupRuntimeState
import dev.valnook.domain.cloud.CloudBackupService
import dev.valnook.domain.cloud.CloudImageMove
import dev.valnook.domain.cloud.CloudImageStatus
import dev.valnook.domain.cloud.UnavailableCloudBackupService
import dev.valnook.domain.encryption.AppLockSettings
import dev.valnook.domain.encryption.BackupEncryptionService
import dev.valnook.domain.encryption.BackupEncryptionState
import dev.valnook.domain.encryption.BackupUnlock
import dev.valnook.domain.encryption.CardBackRecovery
import dev.valnook.domain.encryption.CardBackState
import dev.valnook.domain.encryption.CardBackStatus
import dev.valnook.domain.encryption.EncryptionError
import dev.valnook.domain.encryption.EncryptionException
import dev.valnook.domain.encryption.EncryptionProblem
import dev.valnook.domain.encryption.EncryptionSetupMode
import dev.valnook.domain.encryption.NewRecoveryKey
import dev.valnook.domain.encryption.OpenedCardBacks
import dev.valnook.domain.encryption.PassphraseIssue
import dev.valnook.domain.encryption.SensitiveSync
import dev.valnook.domain.encryption.UnavailableBackupEncryptionService
import dev.valnook.domain.repository.WalletAuthentication
import dev.valnook.domain.repository.WalletAuthenticator
import dev.valnook.feature.encryption.EncryptionScreen
import dev.valnook.feature.encryption.R as EncryptionR
import dev.valnook.feature.encryption.EncryptionViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import android.view.WindowManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class EncryptionScreenUiTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    private val text = InstrumentationRegistry.getInstrumentation().targetContext.resources
    private fun string(id: Int, vararg args: Any) = text.getString(id, *args)

    /** Made-up groups; the check asks for groups 3 and 9. */
    private val key = NewRecoveryKey(List(11) { "K${('A' + it)}${it}Q".padEnd(5, 'Z') }, listOf(2, 8))

    private inner class FakeService : BackupEncryptionService by UnavailableBackupEncryptionService {
        val status = MutableStateFlow<BackupEncryptionState>(BackupEncryptionState.Off)
        val enabled = mutableListOf<String>()
        override val available = true
        override fun observeState() = status
        override fun checkPassphrase(passphrase: CharArray): PassphraseIssue? = when {
            passphrase.any { it !in ' '..'~' } -> PassphraseIssue.UNSUPPORTED_CHARACTER
            passphrase.size < 10 -> PassphraseIssue.TOO_SHORT
            else -> null
        }.also { passphrase.fill('\u0000') }
        override suspend fun setupMode() = EncryptionSetupMode.NEW
        override suspend fun enable(passphrase: CharArray, replaceDisabled: Boolean): NewRecoveryKey {
            enabled += String(passphrase)
            passphrase.fill('\u0000')
            status.value = BackupEncryptionState.On(1L)
            return key
        }

        /** Every other call: its name and what was typed; the passphrase "wrong passphrase" is refused. */
        val calls = mutableListOf<String>()
        private fun record(name: String, vararg typed: CharArray) {
            val text = typed.joinToString(">") { String(it) }
            typed.forEach { it.fill('\u0000') }
            if (text.startsWith("wrong passphrase")) throw EncryptionException(EncryptionError.WRONG_SECRET)
            calls += "$name:$text"
        }
        override suspend fun changePassphrase(old: CharArray, new: CharArray) = record("change", old, new)
        override suspend fun resetPassphrase(recoveryKey: CharArray, new: CharArray) = record("reset", recoveryKey, new)
        override suspend fun disable(passphrase: CharArray) {
            record("disable", passphrase)
            status.value = BackupEncryptionState.Off
        }
        override suspend fun unlock(secret: BackupUnlock) {
            record("unlock", (secret as BackupUnlock.Passphrase).chars)
            status.value = BackupEncryptionState.On(1L)
        }
        override suspend fun keepEncrypting(passphrase: CharArray) {
            record("keep", passphrase)
            status.value = BackupEncryptionState.On(1L)
        }
        override suspend fun disableHere(passphrase: CharArray) {
            record("disableHere", passphrase)
            status.value = BackupEncryptionState.Off
        }
        val dropped = MutableStateFlow(false)
        override fun observeChangeDropped() = dropped
        override suspend fun dismissChangeDropped() { dropped.value = false }
        val sync = MutableStateFlow(SensitiveSync())
        override fun observeSensitiveSync() = sync
        override suspend fun setSensitiveSync(sync: SensitiveSync) { this.sync.value = sync }
    }

    private fun onService(state: BackupEncryptionState = BackupEncryptionState.On(1L)) =
        FakeService().apply { status.value = state }

    @Test fun changing_the_passphrase_and_resetting_it_with_the_recovery_key() {
        val service = onService()
        show(service)
        rule.onNodeWithTag("action-change_passphrase").performScrollTo().performClick()
        rule.onNodeWithTag("secret-current").performTextInput("wrong passphrase")
        rule.onNodeWithTag("secret-new").performTextInput("new passphrase one")
        rule.onNodeWithTag("secret-new-again").performTextInput("new passphrase one")
        rule.onNodeWithTag("action-submit").performScrollTo().performClick()
        rule.onNodeWithTag("encryption-error").assertExists()
        rule.onNodeWithTag("secret-current").performTextReplacement("old passphrase")
        rule.onNodeWithTag("action-submit").performScrollTo().performClick()
        rule.onNodeWithTag("encryption-done").assertExists()
        assertEquals(listOf("change:old passphrase>new passphrase one"), service.calls)

        rule.onNodeWithTag("action-change_passphrase").performScrollTo().performClick()
        rule.onNodeWithTag("action-forgot").performScrollTo().performClick()
        rule.onNodeWithText(string(dev.valnook.feature.encryption.R.string.action_reset_title)).assertExists()
        rule.onNodeWithTag("secret-current").performTextInput("ABCDE-FGHIJ")
        rule.onNodeWithTag("secret-new").performTextInput("another passphrase")
        rule.onNodeWithTag("secret-new-again").performTextInput("another passphrase")
        rule.onNodeWithTag("action-submit").performScrollTo().performClick()
        rule.onNodeWithTag("encryption-done").assertExists()
        assertEquals("reset:ABCDE-FGHIJ>another passphrase", service.calls.last())
    }

    @Test fun turning_off_and_on_again_shows_the_right_state() {
        val service = onService()
        show(service)
        rule.onNodeWithText(string(dev.valnook.feature.encryption.R.string.encryption_summary_on)).assertIsDisplayed()
        rule.onNodeWithTag("action-disable").performScrollTo().performClick()
        rule.onNodeWithTag("secret-current").performTextInput("the passphrase")
        rule.onNodeWithTag("action-submit").performScrollTo().performClick()
        rule.onNodeWithText(string(dev.valnook.feature.encryption.R.string.encryption_summary_off)).assertIsDisplayed()
        rule.onNodeWithTag("encryption-turn-on").assertIsDisplayed()

        toPassphraseStep()
        rule.onNodeWithTag("secret-passphrase").performTextInput("correct horse battery")
        rule.onNodeWithTag("secret-passphrase-again").performTextInput("correct horse battery")
        rule.onNodeWithTag("setup-turn-on").performScrollTo().performClick()
        rule.onNodeWithTag("setup-key-saved").performScrollTo().performClick()
        rule.onNodeWithTag("check-group-0").performTextInput(key.groups[2])
        rule.onNodeWithTag("check-group-1").performTextInput(key.groups[8])
        rule.onNodeWithTag("setup-check-done").performScrollTo().performClick()
        rule.onNodeWithTag("notice-ok").performClick()
        rule.onNodeWithText(string(dev.valnook.feature.encryption.R.string.encryption_summary_on)).assertIsDisplayed()
        rule.onNodeWithTag("action-disable").assertExists()
    }

    @Test fun a_folder_needing_the_passphrase_returns_to_normal_once_it_is_entered() {
        val service = onService(BackupEncryptionState.NeedsAction(EncryptionProblem.KEY_REQUIRED))
        show(service)
        rule.onNodeWithText(string(dev.valnook.feature.encryption.R.string.problem_key_required)).assertIsDisplayed()
        rule.onNodeWithTag("secret-unlock").performTextInput("wrong passphrase")
        rule.onNodeWithTag("problem-unlock").performScrollTo().performClick()
        rule.onNodeWithTag("encryption-error").assertExists()
        rule.onNodeWithTag("secret-unlock").performTextReplacement("their passphrase")
        rule.onNodeWithTag("problem-unlock").performScrollTo().performClick()
        rule.onNodeWithTag("encryption-problem").assertDoesNotExist()
        rule.onNodeWithText(string(dev.valnook.feature.encryption.R.string.encryption_summary_on)).assertIsDisplayed()
        assertEquals(listOf("unlock:their passphrase"), service.calls)
    }

    @Test fun a_change_dropped_in_the_background_shows_until_read() {
        val service = onService().apply { dropped.value = true }
        show(service)
        rule.onNodeWithText(string(dev.valnook.feature.encryption.R.string.change_dropped_warning)).assertIsDisplayed()
        rule.onNodeWithTag("change-dropped-ok").performScrollTo().performClick()
        rule.onNodeWithTag("change-dropped").assertDoesNotExist()
        assertFalse(service.dropped.value)
    }

    @Test fun turned_off_elsewhere_offers_both_choices() {
        val service = onService(BackupEncryptionState.NeedsAction(EncryptionProblem.DISABLED_ELSEWHERE))
        show(service)
        rule.onNodeWithTag("problem-keep-encrypting").assertIsNotEnabled()
        rule.onNodeWithTag("secret-unlock").performTextInput("the passphrase")
        rule.onNodeWithTag("problem-keep-encrypting").performScrollTo().performClick()
        rule.onNodeWithText(string(dev.valnook.feature.encryption.R.string.encryption_summary_on)).assertIsDisplayed()

        service.status.value = BackupEncryptionState.NeedsAction(EncryptionProblem.DISABLED_ELSEWHERE)
        rule.onNodeWithTag("secret-unlock").performTextInput("the passphrase")
        rule.onNodeWithTag("problem-disable-here").performScrollTo().performClick()
        rule.onNodeWithText(string(dev.valnook.feature.encryption.R.string.encryption_summary_off)).assertIsDisplayed()
        assertEquals(listOf("keep:the passphrase", "disableHere:the passphrase"), service.calls)
    }

    @Test fun pictures_left_to_move_show_while_the_setting_matches_and_confirmations_say_what_happens_to_them() {
        val service = onService()
        val images = MutableStateFlow(CloudImageStatus(toMove = 4, move = CloudImageMove.ENCRYPT))
        val cloud = object : CloudBackupService by UnavailableCloudBackupService {
            override fun observeImages() = images
        }
        rule.setContent { ValnookTheme { EncryptionScreen(EncryptionViewModel(service, cloud)) } }
        rule.onNodeWithText(text.getString(dev.valnook.feature.encryption.R.string.pictures_to_encrypt, 4))
            .assertIsDisplayed()
        // Replacing the key says pictures already up keep their keys; turning off says they come back plain.
        rule.onNodeWithTag("action-rotate_key").performScrollTo().performClick()
        rule.onNodeWithText(string(dev.valnook.feature.encryption.R.string.action_rotate_pictures)).assertExists()
        rule.onNodeWithTag("action-cancel").performScrollTo().performClick()
        rule.onNodeWithTag("action-disable").performScrollTo().performClick()
        rule.onNodeWithText(string(dev.valnook.feature.encryption.R.string.action_disable_body)).assertExists()
        rule.onNodeWithTag("secret-current").performTextInput("the passphrase")
        rule.onNodeWithTag("action-submit").performScrollTo().performClick()
        rule.onNodeWithText(string(dev.valnook.feature.encryption.R.string.encryption_summary_off)).assertIsDisplayed()
        // The count left is for encrypting; with encryption off it waits for the next backup to count the other way.
        rule.onNodeWithTag("pictures-to-move").assertDoesNotExist()
        images.value = CloudImageStatus(toMove = 2, move = CloudImageMove.DECRYPT)
        rule.onNodeWithText(text.getString(dev.valnook.feature.encryption.R.string.pictures_to_decrypt, 2))
            .assertIsDisplayed()
    }

    @Test fun a_change_held_up_by_a_failed_backup_says_why_and_retries_with_a_backup() {
        val service = onService(BackupEncryptionState.Syncing)
        val cloudState = MutableStateFlow(CloudBackupRuntimeState(connected = true,
            attemptState = BackupAttemptState.FAILED, latestError = CloudBackupError.UPLOAD_FAILED))
        var backups = 0
        val cloud = object : CloudBackupService by UnavailableCloudBackupService {
            override fun observeState() = cloudState
            override suspend fun manualBackup() {
                backups++
                cloudState.value = CloudBackupRuntimeState(connected = true, attemptState = BackupAttemptState.UPLOADING)
            }
        }
        rule.setContent { ValnookTheme { EncryptionScreen(EncryptionViewModel(service, cloud)) } }
        rule.onNodeWithText(string(dev.valnook.feature.encryption.R.string.sync_failed)).assertIsDisplayed()
        rule.onNodeWithTag("sync-retry").performScrollTo().performClick()
        rule.waitForIdle()
        assertEquals(1, backups)
        // The backup runs now: nothing failed any more, and the page says the change is on its way as before.
        rule.onNodeWithTag("sync-failed").assertDoesNotExist()
        rule.onNodeWithTag("sync-retry").assertDoesNotExist()
        rule.onNodeWithText(string(dev.valnook.feature.encryption.R.string.encryption_syncing_description))
            .assertIsDisplayed()
        // Signed out: the page says where to sign in again.
        cloudState.value = CloudBackupRuntimeState(connected = true, attemptState = BackupAttemptState.AUTH_REQUIRED,
            latestError = CloudBackupError.AUTH_REQUIRED)
        rule.onNodeWithText(string(dev.valnook.feature.encryption.R.string.sync_failed_auth)).assertIsDisplayed()
        service.status.value = BackupEncryptionState.On(1L)
        rule.onNodeWithTag("sync-failed").assertDoesNotExist()
    }

    @Test fun the_sync_switches_work_only_while_encryption_is_on_and_turning_one_off_says_what_stays() {
        val service = FakeService()
        show(service)
        rule.onNodeWithTag("sync-needs-encryption").performScrollTo().assertIsDisplayed()
        rule.onNodeWithTag("sync-cards").assertIsNotEnabled()
        rule.onNodeWithTag("sync-ai-key").assertIsNotEnabled()

        service.status.value = BackupEncryptionState.On(1L)
        rule.onNodeWithTag("sync-needs-encryption").assertDoesNotExist()
        // The CVVs go only with the cards.
        rule.onNodeWithTag("sync-cvv").performScrollTo().assertIsNotEnabled()
        rule.onNodeWithTag("sync-cards").performScrollTo().performClick()
        rule.onNodeWithTag("sync-cvv").assertIsEnabled().performClick()
        rule.onNodeWithTag("sync-ai-key").performScrollTo().performClick()
        rule.onNodeWithTag("sync-ai-key").assertIsOn()
        assertEquals(SensitiveSync(cards = true, cvv = true, aiKey = true), service.sync.value)
        rule.onNodeWithTag("sync-stopped").assertDoesNotExist()

        rule.onNodeWithTag("sync-cards").performScrollTo().performClick()
        rule.onNodeWithTag("sync-cvv").assertIsOff().assertIsNotEnabled()
        assertEquals(SensitiveSync(aiKey = true), service.sync.value)
        rule.onNodeWithText(string(EncryptionR.string.notice_sync_stopped, CLOUD_BACKUP_RETENTION_COUNT))
            .performScrollTo().assertIsDisplayed()
    }

    private fun show(service: FakeService) {
        val vm = EncryptionViewModel(service)
        rule.setContent { ValnookTheme { EncryptionScreen(vm) } }
    }

    private fun toPassphraseStep() {
        rule.onNodeWithTag("encryption-turn-on").performClick()
        rule.onNodeWithTag("setup-continue").performScrollTo().performClick()
    }

    @Test fun turning_on_goes_through_every_step_and_a_wrong_check_cannot_finish() {
        val service = FakeService()
        show(service)
        rule.onNodeWithText(string(dev.valnook.feature.encryption.R.string.encryption_summary_off)).assertIsDisplayed()
        toPassphraseStep()

        rule.onNodeWithTag("secret-passphrase").performTextInput("correct horse battery")
        rule.onNodeWithTag("secret-passphrase-again").performTextInput("correct horse battery")
        rule.onNodeWithTag("setup-turn-on").performScrollTo().performClick()
        rule.waitForIdle()
        assertEquals(listOf("correct horse battery"), service.enabled)

        rule.onNodeWithTag("recovery-key").assertIsDisplayed()
        rule.onNodeWithText(key.groups[0]).assertIsDisplayed()
        rule.onNodeWithTag("setup-key-copy").performScrollTo().performClick()
        rule.onNodeWithTag("setup-key-copied").assertExists()
        rule.onNodeWithTag("setup-key-saved").performScrollTo().performClick()

        rule.onNodeWithTag("check-group-0").performTextInput(key.groups[2])
        rule.onNodeWithTag("check-group-1").performTextInput(key.groups[7])
        rule.onNodeWithTag("setup-check-done").performScrollTo().performClick()
        rule.onNodeWithTag("setup-check-failed").assertExists()
        rule.onNodeWithTag("recovery-key").assertDoesNotExist()

        rule.onNodeWithTag("check-group-1").performTextReplacement(key.groups[8].lowercase())
        rule.onNodeWithTag("setup-check-done").performScrollTo().performClick()
        rule.onNodeWithTag("encryption-notice").assertIsDisplayed()
        rule.onNodeWithTag("notice-ok").performClick()
        rule.onNodeWithTag("encryption-notice").assertDoesNotExist()
        rule.onNodeWithText(string(dev.valnook.feature.encryption.R.string.encryption_summary_on)).assertIsDisplayed()
    }

    @Test fun different_passphrases_are_refused() {
        val service = FakeService()
        show(service)
        toPassphraseStep()
        rule.onNodeWithTag("secret-passphrase").performTextInput("correct horse battery")
        rule.onNodeWithTag("secret-passphrase-again").performTextInput("correct horse batterz")
        rule.onNodeWithTag("setup-turn-on").performScrollTo().performClick()
        rule.onNodeWithText(string(dev.valnook.feature.encryption.R.string.setup_passphrase_mismatch)).assertExists()
        assertTrue(service.enabled.isEmpty())
        rule.onNodeWithTag("recovery-key").assertDoesNotExist()
    }

    @Test fun chinese_characters_are_refused_as_they_are_typed() {
        val service = FakeService()
        show(service)
        toPassphraseStep()
        rule.onNodeWithTag("secret-passphrase").performTextInput("口令口令口令口令口令口令")
        rule.onNodeWithText(string(dev.valnook.feature.encryption.R.string.issue_unsupported_character)).assertExists()
        rule.onNodeWithTag("secret-passphrase-again").performTextInput("口令口令口令口令口令口令")
        rule.onNodeWithTag("setup-turn-on").assertIsNotEnabled()

        rule.onNodeWithTag("secret-passphrase").performTextReplacement("plain ascii words")
        rule.onNodeWithTag("secret-passphrase-again").performTextReplacement("plain ascii words")
        rule.onNodeWithTag("setup-turn-on").assertIsEnabled()
    }

    /**
     * Recovery keys and passphrases show on this page: screenshots and the recents preview stay blank while it is
     * open.
     */
    @Test fun the_page_blocks_screenshots_only_while_it_is_open() {
        val vm = EncryptionViewModel(onService())
        val open = mutableStateOf(true)
        rule.setContent { ValnookTheme { if (open.value) EncryptionScreen(vm) } }
        fun secure() = rule.activity.window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE != 0
        rule.waitForIdle()
        assertTrue(secure())
        open.value = false
        rule.waitForIdle()
        assertFalse(secure())
    }

    /** Lost card backs as [status] says; the right secret opens two, and "wrong passphrase" opens none. */
    private class FakeCardBacks(var status: CardBackStatus) : CardBackRecovery {
        var restored = 0
        var cleared = 0
        override suspend fun status() = status
        override suspend fun open(secret: BackupUnlock): OpenedCardBacks {
            val typed = String((secret as BackupUnlock.Passphrase).chars)
            secret.chars.fill('\u0000')
            if (typed == "wrong passphrase") throw EncryptionException(EncryptionError.WRONG_SECRET)
            return object : OpenedCardBacks {
                override val count = 2
                override val remaining = status.lost - 2
                override suspend fun restore(): Int {
                    restored += count
                    status = CardBackStatus(CardBackState.LOST, lost = remaining)
                    return count
                }
            }
        }
        override suspend fun clearLost(): Int = status.lost.also {
            cleared += it
            status = CardBackStatus(CardBackState.PROTECTED)
        }
    }

    private fun showCardBacks(backs: FakeCardBacks, authenticator: WalletAuthenticator? = null): EncryptionViewModel {
        val vm = EncryptionViewModel(onService(), cardBacks = backs)
        rule.setContent { ValnookTheme { EncryptionScreen(vm, authenticator) } }
        return vm
    }

    @Test fun device_verification_shows_how_the_card_backs_stand() {
        val backs = FakeCardBacks(CardBackStatus(CardBackState.PROTECTED))
        val vm = showCardBacks(backs)
        rule.onNodeWithTag("device-verification").performScrollTo()
        rule.onNodeWithText(string(EncryptionR.string.card_backs_protected)).assertExists()
        rule.onNodeWithTag("card-backs-clear").assertDoesNotExist()
        rule.onNodeWithTag("card-backs-settings").assertDoesNotExist()

        backs.status = CardBackStatus(CardBackState.NO_SCREEN_LOCK, lost = 2, recoverable = 2)
        rule.runOnIdle { vm.refreshCardBacks() }
        rule.onNodeWithText(string(EncryptionR.string.card_backs_no_screen_lock)).assertExists()
        rule.onNodeWithText(string(EncryptionR.string.card_backs_lost_without_lock, 2)).assertExists()
        rule.onNodeWithTag("card-backs-settings").performScrollTo().assertIsDisplayed()
        rule.onNodeWithTag("card-backs-recover").assertDoesNotExist()

        backs.status = CardBackStatus(CardBackState.LOST, lost = 3)
        rule.runOnIdle { vm.refreshCardBacks() }
        rule.onNodeWithText(string(EncryptionR.string.card_backs_lost)).assertExists()
        rule.onNodeWithText(string(EncryptionR.string.card_backs_unrecoverable)).assertExists()
        rule.onNodeWithTag("card-backs-clear").performScrollTo().assertIsEnabled()
        rule.onNodeWithTag("card-backs-recover").assertDoesNotExist()
        rule.onNodeWithTag("card-backs-settings").assertDoesNotExist()
    }

    @Test fun lost_card_backs_come_back_after_the_secret_and_the_prompt() {
        val backs = FakeCardBacks(CardBackStatus(CardBackState.LOST, lost = 3, recoverable = 2))
        val answers = ArrayDeque(listOf(WalletAuthentication.CANCELLED, WalletAuthentication.CONFIRMED))
        var asked = 0
        showCardBacks(backs) {
            asked++
            answers.removeFirst()
        }
        rule.onNodeWithTag("card-backs-recover").performScrollTo().performClick()
        rule.onNodeWithTag("action-change_passphrase").assertIsNotEnabled()
        rule.onNodeWithTag("card-backs-secret").performScrollTo().performTextInput("wrong passphrase")
        rule.onNodeWithTag("card-backs-open").performScrollTo().performClick()
        rule.onNodeWithText(string(EncryptionR.string.error_wrong_secret)).assertExists()
        assertEquals(0, asked)

        rule.onNodeWithTag("card-backs-secret").performTextReplacement("the passphrase")
        rule.onNodeWithTag("card-backs-open").performScrollTo().performClick()
        // The prompt comes up at once; closing it leaves the opened backs waiting.
        rule.onNodeWithTag("card-backs-opened").performScrollTo().assertIsDisplayed()
        rule.runOnIdle { assertEquals(1, asked) }
        assertEquals(0, backs.restored)

        rule.onNodeWithTag("card-backs-confirm").performScrollTo().performClick()
        rule.onNodeWithTag("card-backs-notice").performScrollTo().assertIsDisplayed()
        rule.onNodeWithText(string(EncryptionR.string.card_backs_restored_some, 2, 1)).assertExists()
        assertEquals(2, asked)
        assertEquals(2, backs.restored)
        rule.onNodeWithTag("card-backs-confirm").assertDoesNotExist()
        rule.onNodeWithTag("action-change_passphrase").assertIsEnabled()
    }

    @Test fun lost_card_backs_are_cleared_after_a_confirmation() {
        val backs = FakeCardBacks(CardBackStatus(CardBackState.LOST, lost = 3, recoverable = 2))
        showCardBacks(backs)
        rule.onNodeWithTag("card-backs-clear").performScrollTo().performClick()
        rule.onNodeWithText(string(EncryptionR.string.card_backs_clear_recover_first)).assertIsDisplayed()
        rule.onNodeWithTag("card-backs-clear-confirm").performClick()
        rule.onNodeWithTag("card-backs-notice").performScrollTo().assertIsDisplayed()
        rule.onNodeWithText(string(EncryptionR.string.card_backs_cleared, 3)).assertExists()
        rule.onNodeWithText(string(EncryptionR.string.card_backs_protected)).assertExists()
        assertEquals(3, backs.cleared)
    }

    /** The start-up lock of a made-up device: [screenLock] says whether a screen lock is set. */
    private class FakeAppLock(on: Boolean = false, var screenLock: Boolean = true) : AppLockSettings {
        override val enabled = MutableStateFlow(on)
        val turned = mutableListOf<Boolean>()
        override fun screenLockSet() = screenLock
        override fun setEnabled(on: Boolean) {
            turned += on
            enabled.value = on
        }
    }

    @Test fun the_start_up_lock_turns_after_the_prompt_and_says_when_it_does_not_apply() {
        val lock = FakeAppLock()
        val answers = ArrayDeque(listOf(WalletAuthentication.CANCELLED, WalletAuthentication.FAILED,
            WalletAuthentication.CONFIRMED))
        var asked = 0
        val vm = EncryptionViewModel(onService(), appLock = lock)
        rule.setContent { ValnookTheme { EncryptionScreen(vm) { asked++; answers.removeFirst() } } }
        // The group shows for the lock alone; there are no card backs to speak of.
        rule.onNodeWithTag("device-verification").performScrollTo().assertIsDisplayed()
        rule.onNodeWithTag("card-backs").assertDoesNotExist()

        rule.onNodeWithTag("app-lock-switch").assertIsOff().performClick()
        rule.runOnIdle { assertEquals(1, asked) }
        rule.onNodeWithTag("app-lock-switch").assertIsOff()
        rule.onNodeWithTag("app-lock-failed").assertDoesNotExist()
        rule.onNodeWithTag("app-lock-switch").performClick()
        rule.onNodeWithTag("app-lock-failed").performScrollTo().assertIsDisplayed()
        rule.onNodeWithTag("app-lock-switch").assertIsOff().performClick()
        rule.onNodeWithTag("app-lock-switch").assertIsOn()
        rule.onNodeWithTag("app-lock-failed").assertDoesNotExist()
        assertEquals(3, asked)
        assertEquals(listOf(true), lock.turned)

        // The screen lock removed meanwhile: on, but not in effect, and it can still be turned off.
        lock.screenLock = false
        rule.runOnIdle { vm.pageShown() }
        rule.onNodeWithTag("app-lock-inactive", useUnmergedTree = true).assertExists()
        rule.onNodeWithText(string(EncryptionR.string.app_lock_inactive_description)).assertExists()
        rule.onNodeWithTag("app-lock-settings").performScrollTo().assertIsDisplayed()
        rule.onNodeWithTag("app-lock-switch").assertIsOn().assertIsEnabled()
        // Turned off elsewhere: it cannot be turned on again until a screen lock is set.
        lock.enabled.value = false
        rule.onNodeWithTag("app-lock-switch").assertIsOff().assertIsNotEnabled()
        rule.onNodeWithText(string(EncryptionR.string.app_lock_no_screen_lock)).assertExists()
        rule.onNodeWithTag("app-lock-inactive", useUnmergedTree = true).assertDoesNotExist()
        assertEquals(3, asked)
    }

    @Test fun with_card_backs_too_the_group_shows_both_with_one_way_to_the_settings() {
        val lock = FakeAppLock(screenLock = false)
        val backs = FakeCardBacks(CardBackStatus(CardBackState.NO_SCREEN_LOCK))
        val vm = EncryptionViewModel(onService(), cardBacks = backs, appLock = lock)
        rule.setContent { ValnookTheme { EncryptionScreen(vm) } }
        rule.onNodeWithTag("card-backs").performScrollTo().assertIsDisplayed()
        rule.onNodeWithText(string(EncryptionR.string.card_backs_title)).assertExists()
        rule.onNodeWithTag("app-lock-switch").assertIsNotEnabled()
        rule.onNodeWithTag("card-backs-settings").assertExists()
        rule.onNodeWithTag("app-lock-settings").assertDoesNotExist()
    }
}
