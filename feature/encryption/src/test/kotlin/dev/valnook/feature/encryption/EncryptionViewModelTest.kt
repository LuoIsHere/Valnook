package dev.valnook.feature.encryption

import dev.valnook.domain.encryption.BackupEncryptionService
import dev.valnook.domain.encryption.BackupEncryptionState
import dev.valnook.domain.encryption.BackupUnlock
import dev.valnook.domain.encryption.EncryptionError
import dev.valnook.domain.encryption.EncryptionException
import dev.valnook.domain.encryption.EncryptionSetupMode
import dev.valnook.domain.encryption.NewRecoveryKey
import dev.valnook.domain.encryption.PassphraseIssue
import dev.valnook.domain.encryption.UnavailableBackupEncryptionService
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

        override val available = true
        override fun observeState() = status
        override fun checkPassphrase(passphrase: CharArray): PassphraseIssue? = when {
            passphrase.any { it !in ' '..'~' } -> PassphraseIssue.UNSUPPORTED_CHARACTER
            passphrase.size < 10 -> PassphraseIssue.TOO_SHORT
            else -> null
        }.also { passphrase.fill('\u0000') }

        override suspend fun setupMode() = mode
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
    }

    @Test fun a_new_key_goes_through_every_step_and_ends_with_the_local_exports_note() {
        val service = FakeService()
        val vm = EncryptionViewModel(service)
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

        vm.checkKey(listOf(service.key.groups[2], service.key.groups[6]))
        assertTrue(vm.state.value.setup!!.checkFailed)
        vm.back()
        assertEquals(SetupStep.SHOW_KEY, vm.state.value.setup?.step)
        assertFalse(vm.state.value.setup!!.checkFailed)
        vm.keySaved()

        vm.checkKey(listOf(" ${service.key.groups[2].lowercase()} ", "-${service.key.groups[7]}"))
        assertNull(vm.state.value.setup)
        assertEquals(EncryptionNotice.LOCAL_EXPORTS_PLAIN, vm.state.value.notice)
        vm.dismissNotice()
        assertNull(vm.state.value.notice)
    }

    @Test fun a_weak_passphrase_shows_its_rule_under_the_field_and_not_as_an_error() {
        val service = FakeService().apply {
            enableError = EncryptionException(EncryptionError.WEAK_PASSPHRASE, PassphraseIssue.COMMON)
        }
        val vm = EncryptionViewModel(service)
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
        val vm = EncryptionViewModel(service)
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
        val vm = EncryptionViewModel(service)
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
        val vm = EncryptionViewModel(service)
        vm.startSetup()
        vm.continueFromIntro()
        vm.useNewKey()
        assertEquals("only turning on again offers a new key", SetupStep.SECRET, vm.state.value.setup?.step)
        vm.submitSecret(BackupUnlock.Passphrase("their passphrase".toCharArray()))
        assertEquals(listOf("their passphrase"), service.unlocked)
        assertNull(vm.state.value.setup)
    }

    @Test fun cancelling_from_the_first_step_leaves_the_flow() {
        val vm = EncryptionViewModel(FakeService())
        vm.startSetup()
        vm.continueFromIntro()
        vm.back()
        assertEquals(SetupStep.INTRO, vm.state.value.setup?.step)
        vm.back()
        assertNull(vm.state.value.setup)
    }
}
