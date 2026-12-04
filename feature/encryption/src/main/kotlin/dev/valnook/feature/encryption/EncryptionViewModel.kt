package dev.valnook.feature.encryption

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dev.valnook.domain.encryption.BackupEncryptionService
import dev.valnook.domain.encryption.BackupEncryptionState
import dev.valnook.domain.encryption.BackupUnlock
import dev.valnook.domain.encryption.EncryptionError
import dev.valnook.domain.encryption.EncryptionException
import dev.valnook.domain.encryption.EncryptionSetupMode
import dev.valnook.domain.encryption.NewRecoveryKey
import dev.valnook.domain.encryption.PassphraseIssue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/** The steps of turning encryption on, in the order they are shown. */
enum class SetupStep {
    /** What encryption does and what it takes. */
    INTRO,

    /** A new passphrase, typed twice. */
    PASSPHRASE,

    /** The folder's existing passphrase or recovery key (turning on again, or joining another device). */
    SECRET,

    /** The new recovery key, shown once. Encryption is already on from here. */
    SHOW_KEY,

    /** Two groups of the recovery key typed back. */
    CHECK_KEY,
}

data class SetupState(
    val mode: EncryptionSetupMode,
    val step: SetupStep = SetupStep.INTRO,
    /** Turning on again with a new key instead of the folder's old one. */
    val newKey: Boolean = false,
    /** The first rule the passphrase typed so far breaks. */
    val issue: PassphraseIssue? = null,
    val mismatch: Boolean = false,
    val key: NewRecoveryKey? = null,
    val checkFailed: Boolean = false,
)

/** A note shown once after an action. */
enum class EncryptionNotice {
    /** Backups saved to this device before are still plain. */
    LOCAL_EXPORTS_PLAIN,
}

data class EncryptionUiState(
    /** Null until the first state is read. */
    val status: BackupEncryptionState? = null,
    val setup: SetupState? = null,
    val busy: Boolean = false,
    val error: EncryptionError? = null,
    val notice: EncryptionNotice? = null,
)

class EncryptionViewModel(private val service: BackupEncryptionService) : ViewModel() {
    private val mutable = MutableStateFlow(EncryptionUiState())
    val state = mutable.asStateFlow()

    init {
        viewModelScope.launch { service.observeState().collect { status -> mutable.update { it.copy(status = status) } } }
    }

    fun startSetup() = act {
        val mode = service.setupMode()
        mutable.update { it.copy(setup = SetupState(mode)) }
    }

    /** One step back; leaves the flow from its first steps, but never goes back past the recovery key. */
    fun back() {
        val setup = state.value.setup ?: return
        if (state.value.busy) return
        val previous = when (setup.step) {
            SetupStep.INTRO -> null
            SetupStep.PASSPHRASE -> setup.copy(step = if (setup.newKey) SetupStep.SECRET else SetupStep.INTRO,
                newKey = false, issue = null, mismatch = false)
            SetupStep.SECRET -> setup.copy(step = SetupStep.INTRO)
            SetupStep.SHOW_KEY -> setup
            SetupStep.CHECK_KEY -> setup.copy(step = SetupStep.SHOW_KEY, checkFailed = false)
        }
        mutable.update { it.copy(setup = previous, error = null) }
    }

    fun continueFromIntro() = updateSetup(SetupStep.INTRO) {
        it.copy(step = if (it.mode == EncryptionSetupMode.NEW) SetupStep.PASSPHRASE else SetupStep.SECRET)
    }

    /** Turning on again: a new key replaces the folder's old one, whose backups keep their old passphrase. */
    fun useNewKey() = updateSetup(SetupStep.SECRET) {
        if (it.mode == EncryptionSetupMode.REENABLE) it.copy(step = SetupStep.PASSPHRASE, newKey = true) else it
    }

    /** Checks the passphrase as it is typed; clears [passphrase]. */
    fun passphraseChanged(passphrase: CharArray) {
        val issue = if (passphrase.isEmpty()) null else service.checkPassphrase(passphrase)
        passphrase.fill('\u0000')
        updateSetup(SetupStep.PASSPHRASE) { it.copy(issue = issue, mismatch = false) }
    }

    /** Turns encryption on with a new key; clears both arrays. */
    fun submitPassphrase(passphrase: CharArray, confirmation: CharArray) {
        val setup = state.value.setup?.takeIf { it.step == SetupStep.PASSPHRASE }
        val same = passphrase.contentEquals(confirmation)
        confirmation.fill('\u0000')
        if (setup == null || state.value.busy || !same) {
            passphrase.fill('\u0000')
            if (setup != null && !same) updateSetup(SetupStep.PASSPHRASE) { it.copy(mismatch = true) }
            return
        }
        act {
            val key = service.enable(passphrase, replaceDisabled = setup.newKey)
            updateSetup(SetupStep.PASSPHRASE) { it.copy(step = SetupStep.SHOW_KEY, key = key, issue = null) }
        }
    }

    /** Opens the folder's key with its passphrase or recovery key; the receiver clears it. */
    fun submitSecret(secret: BackupUnlock) {
        val setup = state.value.setup?.takeIf { it.step == SetupStep.SECRET }
        if (setup == null || state.value.busy) {
            secret.clear()
            return
        }
        act {
            if (setup.mode == EncryptionSetupMode.REENABLE) service.reenable(secret) else service.unlock(secret)
            finish()
        }
    }

    fun keySaved() = updateSetup(SetupStep.SHOW_KEY) { it.copy(step = SetupStep.CHECK_KEY, checkFailed = false) }

    /** The groups typed back, in the order of [NewRecoveryKey.checkGroups]; case, spaces and dashes do not matter. */
    fun checkKey(answers: List<String>) {
        val setup = state.value.setup?.takeIf { it.step == SetupStep.CHECK_KEY } ?: return
        val key = setup.key ?: return
        val right = answers.size == key.checkGroups.size &&
            key.checkGroups.zip(answers).all { (index, answer) -> normalize(answer) == normalize(key.groups[index]) }
        if (right) finish() else updateSetup(SetupStep.CHECK_KEY) { it.copy(checkFailed = true) }
    }

    fun dismissNotice() = mutable.update { it.copy(notice = null) }
    fun dismissError() = mutable.update { it.copy(error = null) }

    private fun finish() = mutable.update { it.copy(setup = null, notice = EncryptionNotice.LOCAL_EXPORTS_PLAIN) }

    private fun updateSetup(step: SetupStep, change: (SetupState) -> SetupState) = mutable.update { current ->
        val setup = current.setup?.takeIf { it.step == step } ?: return@update current
        current.copy(setup = change(setup), error = null)
    }

    private fun act(block: suspend () -> Unit) {
        if (state.value.busy) return
        mutable.update { it.copy(busy = true, error = null) }
        viewModelScope.launch {
            try {
                block()
            } catch (e: CancellationException) {
                throw e
            } catch (e: EncryptionException) {
                mutable.update { current ->
                    current.copy(error = e.error.takeIf { e.passphraseIssue == null }, setup = current.setup?.let { setup ->
                        if (e.passphraseIssue != null) setup.copy(issue = e.passphraseIssue) else setup
                    })
                }
            } catch (_: Exception) {
                mutable.update { it.copy(error = EncryptionError.INTERNAL) }
            } finally {
                mutable.update { it.copy(busy = false) }
            }
        }
    }

    private companion object {
        fun normalize(text: String) = text.filterNot { it == '-' || it.isWhitespace() }.uppercase()

        fun BackupUnlock.clear() = when (this) {
            is BackupUnlock.Passphrase -> chars.fill('\u0000')
            is BackupUnlock.RecoveryKey -> chars.fill('\u0000')
        }
    }
}
