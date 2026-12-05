package dev.valnook.feature.encryption

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dev.valnook.domain.cloud.CloudBackupService
import dev.valnook.domain.cloud.UnavailableCloudBackupService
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
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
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

/** What can be done while encryption is on. */
enum class ActionKind { CHANGE_PASSPHRASE, RESET_PASSPHRASE, REGENERATE_RECOVERY_KEY, ROTATE_KEY, DISABLE }

/** The form first; a new recovery key is then shown and checked as when turning on. */
enum class ActionStep { FORM, SHOW_KEY, CHECK_KEY }

data class ActionState(
    val kind: ActionKind,
    val step: ActionStep = ActionStep.FORM,
    /** The first rule the new passphrase typed so far breaks. */
    val issue: PassphraseIssue? = null,
    val mismatch: Boolean = false,
    val key: NewRecoveryKey? = null,
    val checkFailed: Boolean = false,
)

/** A note shown once after an action. */
enum class EncryptionNotice {
    /** Encryption was turned on; backups saved to this device before are still plain. */
    LOCAL_EXPORTS_PLAIN,
    PASSPHRASE_CHANGED,
    RECOVERY_KEY_REPLACED,
    KEY_ROTATED,
    DISABLED,
    UNLOCKED,
    KEPT_ENCRYPTING,
    KEY_FILE_UPLOADED,

    /** The folder's turned-off key file was confirmed or accepted: backups go on without encryption. */
    DISABLED_CONFIRMED,
}

data class EncryptionUiState(
    /** Null until the first state is read. */
    val status: BackupEncryptionState? = null,
    val setup: SetupState? = null,
    val action: ActionState? = null,
    val busy: Boolean = false,
    val error: EncryptionError? = null,
    val notice: EncryptionNotice? = null,
    /** A device connected to the same OneDrive still uploads backups that are not encrypted. */
    val plainUploads: Boolean = false,
)

class EncryptionViewModel(
    private val service: BackupEncryptionService,
    cloud: CloudBackupService = UnavailableCloudBackupService,
) : ViewModel() {
    private val mutable = MutableStateFlow(EncryptionUiState())
    val state = mutable.asStateFlow()

    init {
        viewModelScope.launch {
            service.observeState().collect { status ->
                mutable.update { current ->
                    // An action for encryption that is on no longer fits once it is not, unless it is under way
                    // (rotating passes through syncing) or already shows its new key.
                    val action = current.action?.takeIf {
                        status is BackupEncryptionState.On || it.step != ActionStep.FORM || current.busy
                    }
                    current.copy(status = status, action = action)
                }
            }
        }
        viewModelScope.launch {
            cloud.observeState().map { it.plainBackupsSinceEncryption }.distinctUntilChanged()
                .collect { plain -> mutable.update { it.copy(plainUploads = plain) } }
        }
    }

    fun startSetup() = act {
        val mode = service.setupMode()
        mutable.update { it.copy(setup = SetupState(mode), notice = null) }
    }

    fun startAction(kind: ActionKind) {
        val current = state.value
        if (current.busy || current.setup != null || current.status !is BackupEncryptionState.On) return
        mutable.update { it.copy(action = ActionState(kind), error = null, notice = null) }
    }

    /** From changing the passphrase: the recovery key sets a new one instead. */
    fun forgotPassphrase() = updateAction(ActionStep.FORM) {
        if (it.kind == ActionKind.CHANGE_PASSPHRASE) ActionState(ActionKind.RESET_PASSPHRASE) else it
    }

    /** One step back; leaves a flow from its first steps, but never goes back past a new recovery key. */
    fun back() {
        if (state.value.busy) return
        val action = state.value.action
        if (action != null) {
            val previous = when (action.step) {
                ActionStep.FORM -> if (action.kind == ActionKind.RESET_PASSPHRASE)
                    ActionState(ActionKind.CHANGE_PASSPHRASE) else null
                ActionStep.SHOW_KEY -> action
                ActionStep.CHECK_KEY -> action.copy(step = ActionStep.SHOW_KEY, checkFailed = false)
            }
            mutable.update { it.copy(action = previous, error = null) }
            return
        }
        val setup = state.value.setup ?: return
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

    /** Checks a new passphrase as it is typed, in the setup or the open action; clears [passphrase]. */
    fun passphraseChanged(passphrase: CharArray) {
        val issue = if (passphrase.isEmpty()) null else service.checkPassphrase(passphrase)
        passphrase.fill('\u0000')
        updateSetup(SetupStep.PASSPHRASE) { it.copy(issue = issue, mismatch = false) }
        updateAction(ActionStep.FORM) { it.copy(issue = issue, mismatch = false) }
    }

    /** Turns encryption on with a new key; clears both arrays. */
    fun submitPassphrase(passphrase: CharArray, confirmation: CharArray) {
        val setup = state.value.setup?.takeIf { it.step == SetupStep.PASSPHRASE }
        val same = confirmed(passphrase, confirmation)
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
            finishSetup()
        }
    }

    /**
     * Changing the passphrase ([current] is the passphrase) or resetting it ([current] is the recovery key), or
     * rotating the key ([current] is the passphrase). Clears every array.
     */
    fun submitNewPassphrase(current: CharArray, passphrase: CharArray, confirmation: CharArray) {
        val action = state.value.action?.takeIf { it.step == ActionStep.FORM && it.kind in NEW_PASSPHRASE }
        val same = confirmed(passphrase, confirmation)
        if (action == null || state.value.busy || !same) {
            current.fill('\u0000')
            passphrase.fill('\u0000')
            if (action != null && !same) updateAction(ActionStep.FORM) { it.copy(mismatch = true) }
            return
        }
        act {
            when (action.kind) {
                ActionKind.CHANGE_PASSPHRASE -> {
                    service.changePassphrase(current, passphrase)
                    finishAction(EncryptionNotice.PASSPHRASE_CHANGED)
                }
                ActionKind.RESET_PASSPHRASE -> {
                    service.resetPassphrase(current, passphrase)
                    finishAction(EncryptionNotice.PASSPHRASE_CHANGED)
                }
                else -> {
                    val key = service.rotateRootKey(current, passphrase)
                    updateAction(ActionStep.FORM) { it.copy(step = ActionStep.SHOW_KEY, key = key, issue = null) }
                }
            }
        }
    }

    /** Regenerating the recovery key or turning encryption off, with the passphrase; clears it. */
    fun submitPassphraseOnly(passphrase: CharArray) {
        val action = state.value.action?.takeIf {
            it.step == ActionStep.FORM && (it.kind == ActionKind.REGENERATE_RECOVERY_KEY || it.kind == ActionKind.DISABLE)
        }
        if (action == null || state.value.busy) {
            passphrase.fill('\u0000')
            return
        }
        act {
            if (action.kind == ActionKind.DISABLE) {
                service.disable(passphrase)
                finishAction(EncryptionNotice.DISABLED)
            } else {
                val key = service.regenerateRecoveryKey(passphrase)
                updateAction(ActionStep.FORM) { it.copy(step = ActionStep.SHOW_KEY, key = key) }
            }
        }
    }

    /** For a key this device lacks or cannot read any more; the receiver clears [secret]. */
    fun unlock(secret: BackupUnlock) = problemAct({ secret.clear() }) {
        service.unlock(secret)
        EncryptionNotice.UNLOCKED
    }

    /** Another device turned encryption off: turn it back on for every device. */
    fun keepEncrypting(passphrase: CharArray) = problemAct({ passphrase.fill('\u0000') }) {
        service.keepEncrypting(passphrase)
        EncryptionNotice.KEPT_ENCRYPTING
    }

    /** Another device turned encryption off: turn it off here as well. */
    fun disableHere(passphrase: CharArray) = problemAct({ passphrase.fill('\u0000') }) {
        service.disableHere(passphrase)
        EncryptionNotice.DISABLED
    }

    /** The folder's turned-off key file, checked with its passphrase or recovery key. */
    fun confirmDisabled(secret: BackupUnlock) = problemAct({ secret.clear() }) {
        service.confirmDisabled(secret)
        EncryptionNotice.DISABLED_CONFIRMED
    }

    /** The user backs up without encryption into the folder's turned-off key file without checking it. */
    fun acceptDisabledUnchecked() = problemAct({}) {
        service.acceptDisabledUnchecked()
        EncryptionNotice.DISABLED_CONFIRMED
    }

    fun reuploadKeyFile() = problemAct({}) {
        service.reuploadKeyFile()
        EncryptionNotice.KEY_FILE_UPLOADED
    }

    fun keySaved() {
        updateSetup(SetupStep.SHOW_KEY) { it.copy(step = SetupStep.CHECK_KEY, checkFailed = false) }
        updateAction(ActionStep.SHOW_KEY) { it.copy(step = ActionStep.CHECK_KEY, checkFailed = false) }
    }

    /** The groups typed back, in the order of [NewRecoveryKey.checkGroups]; case, spaces and dashes do not matter. */
    fun checkKey(answers: List<String>) {
        val action = state.value.action?.takeIf { it.step == ActionStep.CHECK_KEY }
        if (action != null) {
            val key = action.key ?: return
            if (!matches(key, answers)) updateAction(ActionStep.CHECK_KEY) { it.copy(checkFailed = true) }
            else finishAction(if (action.kind == ActionKind.ROTATE_KEY) EncryptionNotice.KEY_ROTATED
                else EncryptionNotice.RECOVERY_KEY_REPLACED)
            return
        }
        val setup = state.value.setup?.takeIf { it.step == SetupStep.CHECK_KEY } ?: return
        val key = setup.key ?: return
        if (matches(key, answers)) finishSetup() else updateSetup(SetupStep.CHECK_KEY) { it.copy(checkFailed = true) }
    }

    fun dismissNotice() = mutable.update { it.copy(notice = null) }
    fun dismissError() = mutable.update { it.copy(error = null) }

    private fun confirmed(passphrase: CharArray, confirmation: CharArray): Boolean =
        passphrase.contentEquals(confirmation).also { confirmation.fill('\u0000') }

    private fun finishSetup() = mutable.update { it.copy(setup = null, notice = EncryptionNotice.LOCAL_EXPORTS_PLAIN) }
    private fun finishAction(notice: EncryptionNotice) = mutable.update { it.copy(action = null, notice = notice) }

    /** An action on the status page itself, outside the setup and action flows; [discard] clears its input. */
    private fun problemAct(discard: () -> Unit, block: suspend () -> EncryptionNotice) {
        val current = state.value
        if (current.busy || current.setup != null || current.action != null) {
            discard()
            return
        }
        act {
            val notice = block()
            mutable.update { it.copy(notice = notice) }
        }
    }

    private fun updateSetup(step: SetupStep, change: (SetupState) -> SetupState) = mutable.update { current ->
        val setup = current.setup?.takeIf { it.step == step } ?: return@update current
        current.copy(setup = change(setup), error = null)
    }

    private fun updateAction(step: ActionStep, change: (ActionState) -> ActionState) = mutable.update { current ->
        val action = current.action?.takeIf { it.step == step } ?: return@update current
        current.copy(action = change(action), error = null)
    }

    private fun act(block: suspend () -> Unit) {
        if (state.value.busy) return
        mutable.update { it.copy(busy = true, error = null, notice = null) }
        viewModelScope.launch {
            try {
                block()
            } catch (e: CancellationException) {
                throw e
            } catch (e: EncryptionException) {
                val issue = e.passphraseIssue
                mutable.update { current ->
                    current.copy(error = e.error.takeIf { issue == null },
                        setup = current.setup?.let { if (issue != null) it.copy(issue = issue) else it },
                        action = current.action?.let { if (issue != null) it.copy(issue = issue) else it })
                }
            } catch (_: Exception) {
                mutable.update { it.copy(error = EncryptionError.INTERNAL) }
            } finally {
                mutable.update { it.copy(busy = false) }
            }
        }
    }

    private companion object {
        val NEW_PASSPHRASE = setOf(ActionKind.CHANGE_PASSPHRASE, ActionKind.RESET_PASSPHRASE, ActionKind.ROTATE_KEY)

        fun normalize(text: String) = text.filterNot { it == '-' || it.isWhitespace() }.uppercase()

        fun matches(key: NewRecoveryKey, answers: List<String>) = answers.size == key.checkGroups.size &&
            key.checkGroups.zip(answers).all { (index, answer) -> normalize(answer) == normalize(key.groups[index]) }

        fun BackupUnlock.clear() = when (this) {
            is BackupUnlock.Passphrase -> chars.fill('\u0000')
            is BackupUnlock.RecoveryKey -> chars.fill('\u0000')
        }
    }
}
