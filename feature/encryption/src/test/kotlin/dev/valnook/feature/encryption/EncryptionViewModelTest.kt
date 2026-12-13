package dev.valnook.feature.encryption

import dev.valnook.domain.cloud.BackupAttemptState
import dev.valnook.domain.cloud.CloudBackupError
import dev.valnook.domain.cloud.CloudBackupException
import dev.valnook.domain.cloud.CloudBackupRuntimeState
import dev.valnook.domain.cloud.CloudBackupService
import dev.valnook.domain.cloud.UnavailableCloudBackupService
import dev.valnook.domain.encryption.AppLockSettings
import dev.valnook.domain.encryption.BackupEncryptionService
import dev.valnook.domain.encryption.EncryptionProblem
import dev.valnook.domain.encryption.BackupEncryptionState
import dev.valnook.domain.encryption.BackupUnlock
import dev.valnook.domain.encryption.CardBackRecovery
import dev.valnook.domain.encryption.CardBackState
import dev.valnook.domain.encryption.CardBackStatus
import dev.valnook.domain.encryption.EncryptionError
import dev.valnook.domain.encryption.EncryptionException
import dev.valnook.domain.encryption.EncryptionSetupMode
import dev.valnook.domain.encryption.NewRecoveryKey
import dev.valnook.domain.encryption.OpenedCardBacks
import dev.valnook.domain.encryption.PassphraseIssue
import dev.valnook.domain.encryption.SensitiveSync
import dev.valnook.domain.encryption.UnavailableBackupEncryptionService
import dev.valnook.domain.repository.WalletAuthentication
import dev.valnook.domain.repository.WalletPrivateException
import dev.valnook.domain.repository.WalletPrivateProblem
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class EncryptionViewModelTest {
    private val dispatcher = UnconfinedTestDispatcher()

    @Before fun prepare() { Dispatchers.setMain(dispatcher) }
    @After fun close() { Dispatchers.resetMain() }

    private class FakeService(var mode: EncryptionSetupMode = EncryptionSetupMode.NEW) :
        BackupEncryptionService by UnavailableBackupEncryptionService {
        val status = MutableStateFlow<BackupEncryptionState>(BackupEncryptionState.Off)
        val key = NewRecoveryKey(List(11) { "G${it}ABC".take(5) }, listOf(2, 7))
        var enabled = mutableListOf<Pair<String, Boolean>>()
        var unlocked = mutableListOf<String>()
        var reenabled = mutableListOf<String>()
        var enableGate: CompletableDeferred<Unit>? = null
        var enableError: EncryptionException? = null
        var secretError: EncryptionError? = null
        val unconfirmed = MutableStateFlow(false)
        var confirmations = 0

        override val available = true
        override fun observeState() = status
        override fun observeRecoveryKeyUnconfirmed() = unconfirmed
        override suspend fun confirmRecoveryKeySaved() {
            confirmations++
            unconfirmed.value = false
        }
        val dropped = MutableStateFlow(false)
        override fun observeChangeDropped() = dropped
        override suspend fun dismissChangeDropped() { dropped.value = false }
        override fun checkPassphrase(passphrase: CharArray): PassphraseIssue? = when {
            passphrase.any { it !in ' '..'~' } -> PassphraseIssue.UNSUPPORTED_CHARACTER
            passphrase.size < 10 -> PassphraseIssue.TOO_SHORT
            else -> null
        }.also { passphrase.fill('\u0000') }

        var setupGate: CompletableDeferred<Unit>? = null
        var setupError: EncryptionError? = null
        override suspend fun setupMode(): EncryptionSetupMode {
            setupGate?.await()
            setupError?.let { throw EncryptionException(it) }
            return mode
        }
        override suspend fun enable(passphrase: CharArray, replaceDisabled: Boolean): NewRecoveryKey {
            val typed = String(passphrase)
            passphrase.fill('\u0000')
            enableGate?.await()
            enableError?.let { throw it }
            enabled += typed to replaceDisabled
            status.value = BackupEncryptionState.On(1L)
            return key
        }

        private fun take(secret: BackupUnlock): String {
            val chars = when (secret) {
                is BackupUnlock.Passphrase -> secret.chars
                is BackupUnlock.RecoveryKey -> secret.chars
            }
            return String(chars).also { chars.fill('\u0000') }
        }

        override suspend fun reenable(secret: BackupUnlock) {
            val typed = take(secret)
            secretError?.let { throw EncryptionException(it) }
            reenabled += typed
        }

        override suspend fun unlock(secret: BackupUnlock) {
            val typed = take(secret)
            secretError?.let { throw EncryptionException(it) }
            unlocked += typed
        }

        /** Every other action: its name and what was typed, joined; the arrays are cleared as the service would. */
        val calls = mutableListOf<String>()
        var actionError: EncryptionError? = null
        /** The state while rotating, as the real service passes through syncing. */
        var duringRotate: BackupEncryptionState? = null

        private fun record(name: String, vararg typed: CharArray) {
            val text = typed.joinToString(">") { String(it) }
            typed.forEach { it.fill('\u0000') }
            actionError?.let { throw EncryptionException(it) }
            calls += "$name:$text"
        }

        override suspend fun changePassphrase(old: CharArray, new: CharArray) = record("change", old, new)
        override suspend fun resetPassphrase(recoveryKey: CharArray, new: CharArray) = record("reset", recoveryKey, new)
        override suspend fun regenerateRecoveryKey(passphrase: CharArray): NewRecoveryKey {
            record("regenerate", passphrase)
            return key
        }
        override suspend fun rotateRootKey(passphrase: CharArray, newPassphrase: CharArray): NewRecoveryKey {
            duringRotate?.let { status.value = it }
            record("rotate", passphrase, newPassphrase)
            status.value = BackupEncryptionState.On(2L)
            return key
        }
        override suspend fun disable(passphrase: CharArray) {
            record("disable", passphrase)
            status.value = BackupEncryptionState.Off
        }
        override suspend fun keepEncrypting(passphrase: CharArray) = record("keep", passphrase)
        override suspend fun disableHere(passphrase: CharArray) = record("disableHere", passphrase)
        override suspend fun reuploadKeyFile() = record("reupload")

        val sync = MutableStateFlow(SensitiveSync())
        val syncs = mutableListOf<SensitiveSync>()
        override fun observeSensitiveSync() = sync
        override suspend fun setSensitiveSync(sync: SensitiveSync) {
            actionError?.let { throw EncryptionException(it) }
            syncs += sync
            this.sync.value = sync
        }
    }

    /** Service calls run on the test dispatcher, as the rest of the view model does, so each has ended on return. */
    private fun viewModel(
        service: BackupEncryptionService,
        cloud: CloudBackupService = UnavailableCloudBackupService,
        cardBacks: CardBackRecovery? = null,
        appLock: AppLockSettings? = null,
    ) = EncryptionViewModel(service, cloud, cardBacks, appLock, work = dispatcher)

    private fun onVm(service: FakeService): EncryptionViewModel {
        service.status.value = BackupEncryptionState.On(1L)
        return viewModel(service)
    }

    private fun chars(text: String) = text.toCharArray()

    @Test fun back_stays_on_the_page_except_on_a_shown_recovery_key() {
        assertFalse(EncryptionUiState().backStaysOnPage)
        assertTrue(EncryptionUiState(busy = true).backStaysOnPage)
        val setup = SetupState(EncryptionSetupMode.NEW)
        assertTrue(EncryptionUiState(setup = setup).backStaysOnPage)
        assertTrue(EncryptionUiState(setup = setup.copy(step = SetupStep.CHECK_KEY)).backStaysOnPage)
        // The key is in use already: back leaves, and the page warns until it is confirmed.
        assertFalse(EncryptionUiState(setup = setup.copy(step = SetupStep.SHOW_KEY)).backStaysOnPage)
        assertFalse(EncryptionUiState(action = ActionState(ActionKind.ROTATE_KEY, ActionStep.SHOW_KEY)).backStaysOnPage)
        assertTrue(EncryptionUiState(action = ActionState(ActionKind.ROTATE_KEY, ActionStep.SHOW_KEY),
            busy = true).backStaysOnPage)
    }

    @Test fun turning_on_says_it_checks_onedrive_until_the_setup_opens_or_fails() {
        val service = FakeService(EncryptionSetupMode.REENABLE)
        val gate = CompletableDeferred<Unit>()
        service.setupGate = gate
        val vm = viewModel(service)
        vm.startSetup()
        assertTrue(vm.state.value.checkingFolder)
        assertNull(vm.state.value.setup)
        gate.complete(Unit)
        assertFalse(vm.state.value.checkingFolder)
        assertEquals(EncryptionSetupMode.REENABLE, vm.state.value.setup?.mode)

        vm.back()
        service.setupGate = null
        service.setupError = EncryptionError.OFFLINE
        vm.startSetup()
        assertFalse(vm.state.value.checkingFolder)
        assertNull(vm.state.value.setup)
        assertEquals(EncryptionError.OFFLINE, vm.state.value.error)
    }

    @Test fun changing_the_passphrase_needs_the_current_one_and_two_matching_new_ones() {
        val service = FakeService()
        val vm = onVm(service)
        vm.startAction(ActionKind.CHANGE_PASSPHRASE)
        assertEquals(ActionState(ActionKind.CHANGE_PASSPHRASE), vm.state.value.action)

        vm.submitNewPassphrase(chars("old passphrase"), chars("new passphrase one"), chars("new passphrase two"))
        assertTrue(vm.state.value.action!!.mismatch)
        assertTrue(service.calls.isEmpty())

        service.actionError = EncryptionError.WRONG_SECRET
        vm.submitNewPassphrase(chars("wrong passphrase"), chars("new passphrase one"), chars("new passphrase one"))
        assertEquals(EncryptionError.WRONG_SECRET, vm.state.value.error)
        assertEquals(ActionStep.FORM, vm.state.value.action?.step)

        service.actionError = null
        vm.submitNewPassphrase(chars("old passphrase"), chars("new passphrase one"), chars("new passphrase one"))
        assertEquals(listOf("change:old passphrase>new passphrase one"), service.calls)
        assertNull(vm.state.value.action)
        assertEquals(EncryptionNotice.PASSPHRASE_CHANGED, vm.state.value.notice)
    }

    @Test fun a_forgotten_passphrase_is_reset_with_the_recovery_key() {
        val service = FakeService()
        val vm = onVm(service)
        vm.startAction(ActionKind.CHANGE_PASSPHRASE)
        vm.forgotPassphrase()
        assertEquals(ActionKind.RESET_PASSPHRASE, vm.state.value.action?.kind)
        vm.back()
        assertEquals(ActionKind.CHANGE_PASSPHRASE, vm.state.value.action?.kind)
        vm.forgotPassphrase()

        service.actionError = EncryptionError.INVALID_RECOVERY_KEY
        vm.submitNewPassphrase(chars("not a key"), chars("new passphrase one"), chars("new passphrase one"))
        assertEquals(EncryptionError.INVALID_RECOVERY_KEY, vm.state.value.error)
        service.actionError = null
        vm.submitNewPassphrase(chars("abcde-fghij"), chars("new passphrase one"), chars("new passphrase one"))
        assertEquals(listOf("reset:abcde-fghij>new passphrase one"), service.calls)
        assertEquals(EncryptionNotice.PASSPHRASE_CHANGED, vm.state.value.notice)
        vm.startAction(ActionKind.CHANGE_PASSPHRASE)
        vm.back()
        assertNull(vm.state.value.action)
    }

    @Test fun a_new_recovery_key_is_shown_and_checked_before_it_is_done() {
        val service = FakeService()
        val vm = onVm(service)
        vm.startAction(ActionKind.REGENERATE_RECOVERY_KEY)
        service.actionError = EncryptionError.WRONG_SECRET
        vm.submitPassphraseOnly(chars("wrong passphrase"))
        assertEquals(EncryptionError.WRONG_SECRET, vm.state.value.error)
        service.actionError = null
        vm.submitPassphraseOnly(chars("the passphrase"))
        assertEquals(ActionStep.SHOW_KEY, vm.state.value.action?.step)
        vm.back()
        assertEquals(ActionStep.SHOW_KEY, vm.state.value.action?.step)
        vm.keySaved()
        service.unconfirmed.value = true
        assertTrue(vm.state.value.recoveryUnconfirmed)
        val typed = listOf("wrong", "wrong").map { it.toCharArray() }
        vm.checkKey(typed)
        assertTrue(vm.state.value.action!!.checkFailed)
        assertTrue(typed.all { answer -> answer.all { it == 0.toChar() } })
        assertEquals(0, service.confirmations)
        // Made again (a rotation): the empty fields no longer show the failed check.
        vm.inputsCleared()
        assertFalse(vm.state.value.action!!.checkFailed)
        vm.checkKey(listOf(service.key.groups[2], service.key.groups[7]).map { it.toCharArray() })
        assertNull(vm.state.value.action)
        assertEquals(EncryptionNotice.RECOVERY_KEY_REPLACED, vm.state.value.notice)
        assertEquals(1, service.confirmations)
        assertFalse(vm.state.value.recoveryUnconfirmed)
    }

    @Test fun a_dropped_change_shows_until_dismissed() {
        val service = FakeService()
        val vm = onVm(service)
        assertFalse(vm.state.value.changeDropped)
        service.dropped.value = true
        assertTrue(vm.state.value.changeDropped)
        vm.dismissChangeDropped()
        assertFalse(service.dropped.value)
        assertFalse(vm.state.value.changeDropped)
    }

    @Test fun rotating_keeps_its_new_key_through_the_syncing_state() {
        val service = FakeService().apply { duringRotate = BackupEncryptionState.Syncing }
        val vm = onVm(service)
        vm.startAction(ActionKind.ROTATE_KEY)
        vm.submitNewPassphrase(chars("old passphrase"), chars("new passphrase one"), chars("new passphrase one"))
        assertEquals(listOf("rotate:old passphrase>new passphrase one"), service.calls)
        assertEquals(ActionStep.SHOW_KEY, vm.state.value.action?.step)
        assertEquals(service.key, vm.state.value.action?.key)
        vm.keySaved()
        vm.checkKey(listOf(service.key.groups[2], service.key.groups[7]).map { it.toCharArray() })
        assertEquals(EncryptionNotice.KEY_ROTATED, vm.state.value.notice)
    }

    @Test fun turning_off_needs_the_passphrase() {
        val service = FakeService()
        val vm = onVm(service)
        vm.startAction(ActionKind.DISABLE)
        service.actionError = EncryptionError.NETWORK
        vm.submitPassphraseOnly(chars("the passphrase"))
        assertEquals(EncryptionError.NETWORK, vm.state.value.error)
        assertEquals(ActionKind.DISABLE, vm.state.value.action?.kind)
        service.actionError = null
        vm.submitPassphraseOnly(chars("the passphrase"))
        assertEquals(listOf("disable:the passphrase"), service.calls)
        assertEquals(BackupEncryptionState.Off, vm.state.value.status)
        assertNull(vm.state.value.action)
        assertEquals(EncryptionNotice.DISABLED, vm.state.value.notice)
        vm.startAction(ActionKind.DISABLE)
        assertNull("actions need encryption on", vm.state.value.action)
    }

    @Test fun key_problems_are_solved_on_the_status_page() {
        val service = FakeService()
        service.status.value = BackupEncryptionState.NeedsAction(EncryptionProblem.KEY_REQUIRED)
        val vm = viewModel(service)
        service.secretError = EncryptionError.WRONG_SECRET
        vm.unlock(BackupUnlock.Passphrase(chars("wrong passphrase")))
        assertEquals(EncryptionError.WRONG_SECRET, vm.state.value.error)
        service.secretError = null
        vm.unlock(BackupUnlock.RecoveryKey(chars("abcde-fghij")))
        assertEquals(listOf("abcde-fghij"), service.unlocked)
        assertEquals(EncryptionNotice.UNLOCKED, vm.state.value.notice)

        vm.keepEncrypting(chars("the passphrase"))
        vm.disableHere(chars("the passphrase"))
        assertEquals(listOf("keep:the passphrase", "disableHere:the passphrase"), service.calls)
        assertEquals(EncryptionNotice.DISABLED, vm.state.value.notice)

        service.actionError = EncryptionError.CHANGED_ELSEWHERE
        vm.reuploadKeyFile()
        assertEquals(EncryptionError.CHANGED_ELSEWHERE, vm.state.value.error)
        assertNull(vm.state.value.notice)
        service.actionError = null
        vm.reuploadKeyFile()
        assertEquals(EncryptionNotice.KEY_FILE_UPLOADED, vm.state.value.notice)
    }

    @Test fun the_sync_switches_follow_the_service_and_keep_cvvs_with_the_cards() {
        val service = FakeService()
        val vm = onVm(service)
        service.sync.value = SensitiveSync(cards = true, aiKey = true)
        assertEquals(SensitiveSync(cards = true, aiKey = true), vm.state.value.sensitiveSync)

        vm.setSensitiveSync(SensitiveSync(cards = true, cvv = true, aiKey = true))
        assertNull(vm.state.value.notice)
        // Without the cards there are no CVVs to carry. Turned off: backups made before still hold them.
        vm.setSensitiveSync(SensitiveSync(cards = false, cvv = true, aiKey = true))
        assertEquals(EncryptionNotice.SYNC_STOPPED, vm.state.value.notice)
        // Nothing to change: not passed on.
        vm.setSensitiveSync(SensitiveSync(cards = false, cvv = false, aiKey = true))
        assertEquals(listOf(SensitiveSync(true, true, true), SensitiveSync(false, false, true)), service.syncs)
        assertEquals(SensitiveSync(aiKey = true), vm.state.value.sensitiveSync)
        assertFalse(vm.state.value.busy)

        // Encryption went off meanwhile: the service refuses, the switches stay as the service has them.
        service.actionError = EncryptionError.STATE_CHANGED
        vm.setSensitiveSync(SensitiveSync())
        assertEquals(EncryptionError.STATE_CHANGED, vm.state.value.error)
        assertEquals(SensitiveSync(aiKey = true), vm.state.value.sensitiveSync)
    }

    @Test fun the_price_data_keys_switch_is_its_own_and_turning_it_off_says_old_backups_hold_them() {
        val service = FakeService()
        val vm = onVm(service)
        vm.setSensitiveSync(SensitiveSync(quoteKeys = true))
        assertNull(vm.state.value.notice)
        assertEquals(SensitiveSync(quoteKeys = true), service.syncs.last())
        service.sync.value = SensitiveSync(quoteKeys = true)
        vm.setSensitiveSync(SensitiveSync(quoteKeys = false))
        assertEquals(EncryptionNotice.SYNC_STOPPED, vm.state.value.notice)
        assertEquals(SensitiveSync(), service.syncs.last())
    }

    @Test fun a_device_still_uploading_plain_backups_is_shown() {
        val cloudState = MutableStateFlow(CloudBackupRuntimeState())
        val cloud = object : CloudBackupService by UnavailableCloudBackupService {
            override fun observeState() = cloudState
        }
        val vm = viewModel(FakeService(), cloud)
        assertFalse(vm.state.value.plainUploads)
        cloudState.value = CloudBackupRuntimeState(plainBackupsSinceEncryption = true)
        assertTrue(vm.state.value.plainUploads)
    }

    @Test fun a_failed_backup_while_a_change_is_on_its_way_is_shown_and_a_retry_backs_up_now() {
        val cloudState = MutableStateFlow(CloudBackupRuntimeState(connected = true))
        var backups = 0
        var backupError: CloudBackupException? = null
        val cloud = object : CloudBackupService by UnavailableCloudBackupService {
            override fun observeState() = cloudState
            override suspend fun manualBackup() {
                backups++
                backupError?.let { throw it }
            }
        }
        val service = FakeService().apply { status.value = BackupEncryptionState.On(1L) }
        val vm = viewModel(service, cloud)
        assertNull(vm.state.value.syncFailure)
        cloudState.value = CloudBackupRuntimeState(connected = true, attemptState = BackupAttemptState.FAILED,
            latestError = CloudBackupError.AUTH_REQUIRED)
        assertEquals(CloudBackupError.AUTH_REQUIRED, vm.state.value.syncFailure)
        // Nothing is on its way while encryption is simply on: no retry then.
        vm.retrySync()
        assertEquals(0, backups)
        service.status.value = BackupEncryptionState.Syncing
        vm.retrySync()
        assertEquals(1, backups)
        assertNull(vm.state.value.error)
        // A run under way, or one that went through, is no failure.
        cloudState.value = CloudBackupRuntimeState(connected = true, attemptState = BackupAttemptState.UPLOADING,
            latestError = CloudBackupError.AUTH_REQUIRED)
        assertNull(vm.state.value.syncFailure)
        cloudState.value = CloudBackupRuntimeState(connected = true, attemptState = BackupAttemptState.UNKNOWN_RESULT)
        assertEquals(CloudBackupError.INTERNAL, vm.state.value.syncFailure)
        cloudState.value = CloudBackupRuntimeState(connected = false, attemptState = BackupAttemptState.FAILED)
        assertNull(vm.state.value.syncFailure)
        // A backup that cannot start says why, in the page's own terms.
        backupError = CloudBackupException(CloudBackupError.WEB_ADMIN_ACTIVE)
        vm.retrySync()
        assertEquals(2, backups)
        assertEquals(EncryptionError.WEB_ADMIN_ACTIVE, vm.state.value.error)
        backupError = CloudBackupException(CloudBackupError.NO_NETWORK)
        vm.retrySync()
        assertEquals(EncryptionError.NETWORK, vm.state.value.error)
    }

    @Test fun a_new_key_goes_through_every_step_and_ends_with_the_local_exports_note() {
        val service = FakeService()
        val vm = viewModel(service)
        assertEquals(BackupEncryptionState.Off, vm.state.value.status)

        vm.startSetup()
        assertEquals(SetupState(EncryptionSetupMode.NEW), vm.state.value.setup)
        vm.continueFromIntro()
        assertEquals(SetupStep.PASSPHRASE, vm.state.value.setup?.step)

        vm.passphraseChanged("short".toCharArray())
        assertEquals(PassphraseIssue.TOO_SHORT, vm.state.value.setup?.issue)
        vm.passphraseChanged("密码密码密码密码密码密码".toCharArray())
        assertEquals(PassphraseIssue.UNSUPPORTED_CHARACTER, vm.state.value.setup?.issue)
        val typed = "correct horse battery".toCharArray()
        vm.passphraseChanged(typed)
        assertNull(vm.state.value.setup?.issue)
        assertTrue("the checked copy is cleared", typed.all { it == '\u0000' })

        val first = "correct horse battery".toCharArray()
        val second = "correct horse batterz".toCharArray()
        vm.submitPassphrase(first, second)
        assertTrue(vm.state.value.setup!!.mismatch)
        assertTrue(service.enabled.isEmpty())
        assertTrue(first.all { it == '\u0000' } && second.all { it == '\u0000' })

        vm.submitPassphrase("correct horse battery".toCharArray(), "correct horse battery".toCharArray())
        assertEquals(listOf("correct horse battery" to false), service.enabled)
        assertEquals(SetupStep.SHOW_KEY, vm.state.value.setup?.step)
        assertEquals(service.key, vm.state.value.setup?.key)

        // Encryption is on now: going back cannot leave before the key was saved.
        vm.back()
        assertEquals(SetupStep.SHOW_KEY, vm.state.value.setup?.step)
        vm.keySaved()
        assertEquals(SetupStep.CHECK_KEY, vm.state.value.setup?.step)

        vm.checkKey(listOf(service.key.groups[2], service.key.groups[6]).map { it.toCharArray() })
        assertTrue(vm.state.value.setup!!.checkFailed)
        vm.back()
        assertEquals(SetupStep.SHOW_KEY, vm.state.value.setup?.step)
        assertFalse(vm.state.value.setup!!.checkFailed)
        vm.keySaved()

        vm.checkKey(listOf(" ${service.key.groups[2].lowercase()} ", "-${service.key.groups[7]}").map { it.toCharArray() })
        assertNull(vm.state.value.setup)
        assertEquals(EncryptionNotice.LOCAL_EXPORTS_PLAIN, vm.state.value.notice)
        vm.dismissNotice()
        assertNull(vm.state.value.notice)
    }

    @Test fun a_weak_passphrase_shows_its_rule_under_the_field_and_not_as_an_error() {
        val service = FakeService().apply {
            enableError = EncryptionException(EncryptionError.WEAK_PASSPHRASE, PassphraseIssue.COMMON)
        }
        val vm = viewModel(service)
        vm.startSetup()
        vm.continueFromIntro()
        vm.submitPassphrase("password123".toCharArray(), "password123".toCharArray())
        assertEquals(PassphraseIssue.COMMON, vm.state.value.setup?.issue)
        assertNull(vm.state.value.error)
        assertEquals(SetupStep.PASSPHRASE, vm.state.value.setup?.step)
        assertFalse(vm.state.value.busy)
    }

    @Test fun a_second_tap_while_the_key_is_derived_is_ignored() {
        val gate = CompletableDeferred<Unit>()
        val service = FakeService().apply { enableGate = gate }
        val vm = viewModel(service)
        vm.startSetup()
        vm.continueFromIntro()
        vm.submitPassphrase("correct horse battery".toCharArray(), "correct horse battery".toCharArray())
        assertTrue(vm.state.value.busy)
        val again = "correct horse battery".toCharArray()
        vm.submitPassphrase(again, "correct horse battery".toCharArray())
        assertArrayEquals(CharArray(again.size), again)
        vm.back()
        assertEquals(SetupStep.PASSPHRASE, vm.state.value.setup?.step)
        gate.complete(Unit)
        assertEquals(1, service.enabled.size)
        assertFalse(vm.state.value.busy)
        assertEquals(SetupStep.SHOW_KEY, vm.state.value.setup?.step)
    }

    @Test fun turning_on_again_takes_the_old_secret_or_a_new_key() {
        val service = FakeService(EncryptionSetupMode.REENABLE).apply { secretError = EncryptionError.WRONG_SECRET }
        val vm = viewModel(service)
        vm.startSetup()
        vm.continueFromIntro()
        assertEquals(SetupStep.SECRET, vm.state.value.setup?.step)

        vm.submitSecret(BackupUnlock.Passphrase("old wrong one".toCharArray()))
        assertEquals(EncryptionError.WRONG_SECRET, vm.state.value.error)
        assertEquals(SetupStep.SECRET, vm.state.value.setup?.step)

        service.secretError = null
        vm.submitSecret(BackupUnlock.RecoveryKey("abcde-fghij".toCharArray()))
        assertEquals(listOf("abcde-fghij"), service.reenabled)
        assertNull(vm.state.value.setup)
        assertEquals(EncryptionNotice.LOCAL_EXPORTS_PLAIN, vm.state.value.notice)

        vm.dismissNotice()
        vm.startSetup()
        vm.continueFromIntro()
        vm.useNewKey()
        assertEquals(SetupStep.PASSPHRASE, vm.state.value.setup?.step)
        assertTrue(vm.state.value.setup!!.newKey)
        vm.back()
        assertEquals(SetupStep.SECRET, vm.state.value.setup?.step)
        vm.useNewKey()
        vm.submitPassphrase("correct horse battery".toCharArray(), "correct horse battery".toCharArray())
        assertEquals(listOf("correct horse battery" to true), service.enabled)
    }

    @Test fun joining_another_device_unlocks_with_its_secret() {
        val service = FakeService(EncryptionSetupMode.JOIN)
        val vm = viewModel(service)
        vm.startSetup()
        vm.continueFromIntro()
        vm.useNewKey()
        assertEquals("only turning on again offers a new key", SetupStep.SECRET, vm.state.value.setup?.step)
        vm.submitSecret(BackupUnlock.Passphrase("their passphrase".toCharArray()))
        assertEquals(listOf("their passphrase"), service.unlocked)
        assertNull(vm.state.value.setup)
    }

    @Test fun cancelling_from_the_first_step_leaves_the_flow() {
        val vm = viewModel(FakeService())
        vm.startSetup()
        vm.continueFromIntro()
        vm.back()
        assertEquals(SetupStep.INTRO, vm.state.value.setup?.step)
        vm.back()
        assertNull(vm.state.value.setup)
    }

    /** Three lost card backs, two of them with a copy the right secret opens. */
    private class FakeCardBacks : CardBackRecovery {
        var status = CardBackStatus(CardBackState.LOST, lost = 3, recoverable = 2)
        var secretError: EncryptionError? = null
        val restoreErrors = mutableListOf<WalletPrivateProblem>()
        val typed = mutableListOf<String>()
        var given: CharArray? = null
        var restored = 0
        var cleared = 0
        var checks = 0
        /** When set, opening waits for it, as deriving the secret takes a while. */
        var opening: CompletableDeferred<Unit>? = null
        /** When set, writing back waits for it. */
        var restoring: CompletableDeferred<Unit>? = null

        override suspend fun status() = status.also { checks++ }
        override suspend fun open(secret: BackupUnlock): OpenedCardBacks {
            val chars = when (secret) {
                is BackupUnlock.Passphrase -> secret.chars
                is BackupUnlock.RecoveryKey -> secret.chars
            }
            given = chars
            typed += String(chars)
            opening?.await()
            secretError?.let { throw EncryptionException(it) }
            return object : OpenedCardBacks {
                override val count = 2
                override val remaining = 1
                override suspend fun restore(): Int {
                    restoring?.await()
                    restoreErrors.removeFirstOrNull()?.let { throw WalletPrivateException(it) }
                    restored += count
                    status = CardBackStatus(CardBackState.LOST, lost = 1)
                    return count
                }
            }
        }
        override suspend fun clearLost(): Int = status.lost.also {
            cleared += it
            status = CardBackStatus(CardBackState.PROTECTED)
        }
    }

    @Test fun lost_card_backs_come_back_once_the_secret_opens_them_and_the_user_confirms() {
        val backs = FakeCardBacks()
        val vm = viewModel(FakeService().apply { status.value = BackupEncryptionState.On(1L) },
            cardBacks = backs)
        assertNull("checked only when the page asks", vm.state.value.cardBacks)
        vm.refreshCardBacks()
        assertEquals(backs.status, vm.state.value.cardBacks)

        vm.startCardBackRecovery()
        assertEquals(CardBackStep.SECRET, vm.state.value.cardBackRecovery?.step)
        assertTrue(vm.state.value.backStaysOnPage)
        vm.startAction(ActionKind.CHANGE_PASSPHRASE)
        assertNull("encryption is not changed meanwhile", vm.state.value.action)

        backs.secretError = EncryptionError.WRONG_SECRET
        vm.submitCardBackSecret(BackupUnlock.Passphrase(chars("wrong passphrase")))
        assertEquals(EncryptionError.WRONG_SECRET, vm.state.value.cardBackError)
        assertNull(vm.state.value.error)
        assertEquals(CardBackStep.SECRET, vm.state.value.cardBackRecovery?.step)
        assertTrue("the secret is cleared", backs.given!!.all { it == '\u0000' })
        vm.secretEdited()
        assertNull(vm.state.value.cardBackError)

        backs.secretError = null
        vm.submitCardBackSecret(BackupUnlock.RecoveryKey(chars("abcde-fghij")))
        assertEquals(listOf("wrong passphrase", "abcde-fghij"), backs.typed)
        assertEquals(CardBackRecoveryState(CardBackStep.CONFIRM, opened = 2, remaining = 1, prompt = 1,
            prompting = true), vm.state.value.cardBackRecovery)

        // Closing the prompt says nothing; it is asked for again.
        vm.cardBacksConfirmed(WalletAuthentication.CANCELLED)
        assertEquals(false, vm.state.value.cardBackRecovery?.prompting)
        assertNull(vm.state.value.cardBackNotice)
        vm.promptCardBacks()
        assertEquals(2, vm.state.value.cardBackRecovery?.prompt)

        // The key wanted the user again: the opened backs wait for another try.
        backs.restoreErrors += WalletPrivateProblem.AUTHENTICATION_REQUIRED
        vm.cardBacksConfirmed(WalletAuthentication.CONFIRMED)
        assertEquals(CardBackNotice(CardBackOutcome.NOT_CONFIRMED), vm.state.value.cardBackNotice)
        assertEquals(CardBackStep.CONFIRM, vm.state.value.cardBackRecovery?.step)
        assertEquals(0, backs.restored)

        vm.promptCardBacks()
        vm.cardBacksConfirmed(WalletAuthentication.CONFIRMED)
        assertEquals(2, backs.restored)
        assertNull(vm.state.value.cardBackRecovery)
        assertEquals(CardBackNotice(CardBackOutcome.RESTORED, 2, 1), vm.state.value.cardBackNotice)
        assertEquals("checked again after", CardBackStatus(CardBackState.LOST, lost = 1), vm.state.value.cardBacks)
        assertFalse(vm.state.value.backStaysOnPage)
    }

    @Test fun opened_card_backs_are_dropped_when_the_page_goes_out_of_view() {
        val backs = FakeCardBacks()
        val vm = viewModel(FakeService(), cardBacks = backs)
        vm.refreshCardBacks()
        vm.startCardBackRecovery()
        vm.pageHidden()
        assertEquals("the form stays, for a password manager", CardBackStep.SECRET,
            vm.state.value.cardBackRecovery?.step)

        vm.pageShown()
        vm.submitCardBackSecret(BackupUnlock.Passphrase(chars("the passphrase")))
        vm.cardBacksConfirmed(WalletAuthentication.FAILED)
        assertEquals(CardBackNotice(CardBackOutcome.NOT_CONFIRMED), vm.state.value.cardBackNotice)
        vm.promptCardBacks()
        vm.cardBacksConfirmed(WalletAuthentication.NO_SCREEN_LOCK)
        assertEquals(CardBackNotice(CardBackOutcome.NO_SCREEN_LOCK), vm.state.value.cardBackNotice)

        vm.promptCardBacks()
        vm.pageHidden()
        assertNull(vm.state.value.cardBackRecovery)
        vm.cardBacksConfirmed(WalletAuthentication.CONFIRMED)
        assertEquals("a late answer writes nothing", 0, backs.restored)
    }

    @Test fun copies_that_finish_opening_after_the_page_went_out_of_view_are_dropped() {
        val backs = FakeCardBacks()
        val vm = viewModel(FakeService(), cardBacks = backs)
        vm.pageShown()
        vm.startCardBackRecovery()
        backs.opening = CompletableDeferred()
        vm.submitCardBackSecret(BackupUnlock.Passphrase(chars("the passphrase")))
        vm.pageHidden()
        backs.opening!!.complete(Unit)
        assertNull(vm.state.value.cardBackRecovery)
        assertFalse(vm.state.value.busy)
        vm.cardBacksConfirmed(WalletAuthentication.CONFIRMED)
        assertEquals("nothing is left to write back", 0, backs.restored)

        // Back in view before they open: the prompt follows as usual.
        vm.pageShown()
        vm.startCardBackRecovery()
        backs.opening = CompletableDeferred()
        vm.submitCardBackSecret(BackupUnlock.Passphrase(chars("the passphrase")))
        vm.pageHidden()
        vm.pageShown()
        backs.opening!!.complete(Unit)
        assertEquals(CardBackStep.CONFIRM, vm.state.value.cardBackRecovery?.step)
        vm.cardBacksConfirmed(WalletAuthentication.CONFIRMED)
        assertEquals(2, backs.restored)
    }

    @Test fun backs_that_fail_to_write_back_after_the_page_went_out_of_view_are_dropped() {
        val backs = FakeCardBacks()
        val vm = viewModel(FakeService(), cardBacks = backs)
        vm.pageShown()
        vm.startCardBackRecovery()
        vm.submitCardBackSecret(BackupUnlock.Passphrase(chars("the passphrase")))
        backs.restoring = CompletableDeferred()
        backs.restoreErrors += WalletPrivateProblem.KEY_INVALIDATED
        vm.cardBacksConfirmed(WalletAuthentication.CONFIRMED)
        // Writing back cannot be left half done, so going out of view drops nothing yet.
        vm.pageHidden()
        assertEquals(CardBackStep.CONFIRM, vm.state.value.cardBackRecovery?.step)
        backs.restoring!!.complete(Unit)
        assertNull(vm.state.value.cardBackRecovery)
        assertFalse(vm.state.value.busy)
        assertEquals(CardBackNotice(CardBackOutcome.FAILED), vm.state.value.cardBackNotice)

        // Back in view, nothing is left to write back.
        vm.pageShown()
        backs.restoring = null
        vm.cardBacksConfirmed(WalletAuthentication.CONFIRMED)
        assertEquals(0, backs.restored)
    }

    @Test fun card_backs_are_checked_again_when_backup_encryption_changes() {
        val service = FakeService().apply { status.value = BackupEncryptionState.On(1L) }
        val backs = FakeCardBacks()
        val vm = viewModel(service, cardBacks = backs)
        service.status.value = BackupEncryptionState.Syncing
        assertEquals("not before the page asks", 0, backs.checks)

        vm.pageShown()
        assertEquals(2, vm.state.value.cardBacks?.recoverable)
        // Turned off: the copies can no longer be opened, so there is nothing to bring back.
        backs.status = CardBackStatus(CardBackState.LOST, lost = 3)
        service.status.value = BackupEncryptionState.Off
        assertEquals(CardBackStatus(CardBackState.LOST, lost = 3), vm.state.value.cardBacks)
        vm.startCardBackRecovery()
        assertNull(vm.state.value.cardBackRecovery)
    }

    @Test fun lost_card_backs_are_cleared_but_not_while_they_are_being_brought_back() {
        val backs = FakeCardBacks()
        val vm = viewModel(FakeService(), cardBacks = backs)
        vm.refreshCardBacks()
        vm.startCardBackRecovery()
        vm.clearCardBacks()
        assertEquals(0, backs.cleared)
        vm.back()
        assertNull(vm.state.value.cardBackRecovery)

        vm.clearCardBacks()
        assertEquals(3, backs.cleared)
        assertEquals(CardBackNotice(CardBackOutcome.CLEARED, 3), vm.state.value.cardBackNotice)
        assertEquals(CardBackStatus(CardBackState.PROTECTED), vm.state.value.cardBacks)
        vm.startCardBackRecovery()
        assertNull("nothing is left to bring back", vm.state.value.cardBackRecovery)
    }

    @Test fun without_card_backs_to_check_there_is_nothing_to_show() {
        val vm = viewModel(FakeService())
        vm.refreshCardBacks()
        vm.startCardBackRecovery()
        assertNull(vm.state.value.cardBacks)
        assertNull(vm.state.value.cardBackRecovery)
        // Nor a start-up lock to switch.
        vm.switchAppLock(true)
        assertNull(vm.state.value.appLock)
    }

    private class FakeAppLock(on: Boolean = false, var screenLock: Boolean = true) : AppLockSettings {
        override val enabled = MutableStateFlow(on)
        val turned = mutableListOf<Boolean>()
        override fun screenLockSet() = screenLock
        override fun setEnabled(on: Boolean) {
            turned += on
            enabled.value = on
        }
    }

    @Test fun the_start_up_lock_turns_either_way_only_once_the_user_is_confirmed() {
        val lock = FakeAppLock()
        val vm = viewModel(FakeService(), appLock = lock)
        fun switch() = vm.state.value.appLock!!
        assertEquals(AppLockSwitch(on = false, screenLock = true), switch())

        vm.switchAppLock(true)
        assertEquals(true, switch().turningTo)
        assertEquals(1, switch().prompt)
        // Asked again while the prompt shows, nothing changes.
        vm.switchAppLock(false)
        assertEquals(true, switch().turningTo)
        assertEquals(1, switch().prompt)
        vm.appLockConfirmed(WalletAuthentication.CANCELLED)
        assertEquals(AppLockSwitch(on = false, prompt = 1), switch())

        vm.switchAppLock(true)
        vm.appLockConfirmed(WalletAuthentication.FAILED)
        assertTrue(switch().failed)
        assertFalse(switch().on)
        assertEquals(emptyList<Boolean>(), lock.turned)

        vm.switchAppLock(true)
        assertFalse("a new prompt clears the last failure", switch().failed)
        vm.appLockConfirmed(WalletAuthentication.CONFIRMED)
        assertTrue(switch().on)
        assertNull(switch().turningTo)
        assertEquals(listOf(true), lock.turned)
        // An answer with no prompt asked for is ignored.
        vm.appLockConfirmed(WalletAuthentication.CONFIRMED)
        assertEquals(listOf(true), lock.turned)

        vm.switchAppLock(false)
        assertEquals(4, switch().prompt)
        vm.appLockConfirmed(WalletAuthentication.CONFIRMED)
        assertFalse(switch().on)
        assertEquals(listOf(true, false), lock.turned)
        // Turned elsewhere, the switch follows.
        lock.enabled.value = true
        assertTrue(switch().on)
    }

    @Test fun without_a_screen_lock_it_cannot_be_turned_on_but_one_that_is_on_can_be_turned_off() {
        val lock = FakeAppLock(screenLock = false)
        val vm = viewModel(FakeService(), appLock = lock)
        fun switch() = vm.state.value.appLock!!
        assertFalse(switch().screenLock)
        vm.switchAppLock(true)
        assertEquals(AppLockSwitch(on = false, screenLock = false), switch())

        // Set in the system settings, it is seen when the page is back.
        lock.screenLock = true
        vm.pageShown()
        assertTrue(switch().screenLock)
        vm.switchAppLock(true)
        // Removed again before the prompt could ask: nothing is turned, and the switch learns why.
        lock.screenLock = false
        vm.appLockConfirmed(WalletAuthentication.NO_SCREEN_LOCK)
        assertEquals(AppLockSwitch(on = false, screenLock = false, prompt = 1), switch())
        assertEquals(emptyList<Boolean>(), lock.turned)

        // On, with the screen lock since removed: it does not apply, and turning it off asks nothing more.
        val on = FakeAppLock(on = true, screenLock = false)
        val page = viewModel(FakeService(), appLock = on)
        page.switchAppLock(false)
        assertEquals(false, page.state.value.appLock!!.turningTo)
        page.appLockConfirmed(WalletAuthentication.NO_SCREEN_LOCK)
        assertEquals(listOf(false), on.turned)
        assertFalse(page.state.value.appLock!!.on)
        assertFalse(page.state.value.appLock!!.failed)
    }
}
