package dev.valnook.feature.encryption

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dev.valnook.domain.cloud.BackupAttemptState
import dev.valnook.domain.cloud.CloudBackupError
import dev.valnook.domain.cloud.CloudBackupException
import dev.valnook.domain.cloud.CloudBackupRuntimeState
import dev.valnook.domain.cloud.CloudBackupService
import dev.valnook.domain.cloud.CloudImageStatus
import dev.valnook.domain.cloud.UnavailableCloudBackupService
import dev.valnook.domain.encryption.AppLockSettings
import dev.valnook.domain.encryption.BackupEncryptionService
import dev.valnook.domain.encryption.BackupEncryptionState
import dev.valnook.domain.encryption.BackupUnlock
import dev.valnook.domain.encryption.CardBackRecovery
import dev.valnook.domain.encryption.CardBackStatus
import dev.valnook.domain.encryption.EncryptionError
import dev.valnook.domain.encryption.EncryptionException
import dev.valnook.domain.encryption.EncryptionSetupMode
import dev.valnook.domain.encryption.NewRecoveryKey
import dev.valnook.domain.encryption.OpenedCardBacks
import dev.valnook.domain.encryption.PassphraseIssue
import dev.valnook.domain.encryption.SensitiveSync
import dev.valnook.domain.repository.WalletAuthentication
import dev.valnook.domain.repository.WalletPrivateException
import dev.valnook.domain.repository.WalletPrivateProblem
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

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

    /** Something later backups carried was turned off; backups already made still hold it. */
    SYNC_STOPPED,
}

/** Bringing lost card backs back: the passphrase or recovery key first, then the user confirms it is them. */
enum class CardBackStep { SECRET, CONFIRM }

data class CardBackRecoveryState(
    val step: CardBackStep = CardBackStep.SECRET,
    /** Card backs opened from their copies, waiting to be written back. */
    val opened: Int = 0,
    /** Lost card backs the secret did not open. */
    val remaining: Int = 0,
    /** Counts the times the system prompt was asked for; the page shows it once for each. */
    val prompt: Int = 0,
    /** The prompt asked for by [prompt] has not ended yet. */
    val prompting: Boolean = false,
)

/** What a card back action came to. */
enum class CardBackOutcome {
    /** [CardBackNotice.count] written back; [CardBackNotice.remaining] could not be. */
    RESTORED,
    /** [CardBackNotice.count] deleted. */
    CLEARED,
    /** The user could not be confirmed; the opened backs wait to be written back. */
    NOT_CONFIRMED,
    NO_SCREEN_LOCK,
    FAILED,
}

data class CardBackNotice(val outcome: CardBackOutcome, val count: Int = 0, val remaining: Int = 0)

/** The start-up lock's switch: turned either way only once the user is confirmed. */
data class AppLockSwitch(
    val on: Boolean = false,
    /** A secure screen lock is set. Without one the lock cannot be turned on, and one that is on does not apply. */
    val screenLock: Boolean = true,
    /** Counts the times the system prompt was asked for; the page shows it once for each. */
    val prompt: Int = 0,
    /** Where the prompt asked for by [prompt] turns the lock, until the prompt ends. */
    val turningTo: Boolean? = null,
    /** The last prompt ended without confirming the user, other than by the user closing it. */
    val failed: Boolean = false,
)

data class EncryptionUiState(
    /** Null until the first state is read. */
    val status: BackupEncryptionState? = null,
    val setup: SetupState? = null,
    val action: ActionState? = null,
    val busy: Boolean = false,
    /** Turning on was tapped: the OneDrive folder's key file is read before the setup opens. */
    val checkingFolder: Boolean = false,
    val error: EncryptionError? = null,
    val notice: EncryptionNotice? = null,
    /** A device connected to the same OneDrive still uploads backups that are not encrypted. */
    val plainUploads: Boolean = false,
    /** Bill pictures in OneDrive, for those still to move after encryption was turned on or off. */
    val images: CloudImageStatus = CloudImageStatus(),
    /** The recovery key in use was made here and never typed back as saved (the app ended, or the page was left). */
    val recoveryUnconfirmed: Boolean = false,
    /** A change made here was dropped after it was reported done; shown until dismissed. */
    val changeDropped: Boolean = false,
    /**
     * Why the last OneDrive backup failed, or null when it did not. While a change is still on its way, it is why the
     * change has not got there: every backup takes such a change on first.
     */
    val syncFailure: CloudBackupError? = null,
    /** How this device's card backs stand; null without real card backs to check, or until checked. */
    val cardBacks: CardBackStatus? = null,
    val cardBackRecovery: CardBackRecoveryState? = null,
    val cardBackNotice: CardBackNotice? = null,
    /** Why the secret typed for the card backs' copies did not open them. */
    val cardBackError: EncryptionError? = null,
    /** Null where this device has no start-up lock to set. */
    val appLock: AppLockSwitch? = null,
    /** What this device's backups carry besides the data. */
    val sensitiveSync: SensitiveSync = SensitiveSync(),
) {
    /**
     * Whether back stays on the page: a step back inside a flow, or nothing while work runs. A shown recovery key is
     * already in use, so back leaves the page there, and [recoveryUnconfirmed] keeps asking for it to be saved.
     */
    val backStaysOnPage: Boolean
        get() = busy || cardBackRecovery != null || action?.let { it.step != ActionStep.SHOW_KEY }
            ?: setup?.let { it.step != SetupStep.SHOW_KEY } ?: false
}

class EncryptionViewModel(
    private val service: BackupEncryptionService,
    private val cloud: CloudBackupService = UnavailableCloudBackupService,
    private val cardBacks: CardBackRecovery? = null,
    private val appLock: AppLockSettings? = null,
    /**
     * Where service calls run: they write the keystore and files and wait for them to reach the disk, which the main
     * thread must not wait for. Tests pass their own.
     */
    private val work: CoroutineDispatcher = Dispatchers.IO,
) : ViewModel() {
    private val mutable = MutableStateFlow(EncryptionUiState(
        appLock = appLock?.let { AppLockSwitch(it.enabled.value, it.screenLockSet()) }))
    val state = mutable.asStateFlow()

    // Card backs opened from their copies, in memory only until written back or dropped.
    private var opened: OpenedCardBacks? = null
    // False while the page is out of view: copies that finish opening meanwhile are dropped, not kept for the prompt.
    private var shown = true
    // Counts card back checks, so one that ends after a newer one does not put back what it found.
    private var cardBackCheck = 0
    // The shown recovery key's copy on the clipboard. Held here, not in the composition, so a rotation neither loses
    // track of it nor clears a copy the user has yet to paste; it goes when the step is left. Main thread only.
    private var shownKeyClip: SensitiveClip? = null

    init {
        // The first check of a new passphrase reads the list of common ones; read it now, off the main thread, so the
        // first key typed does not wait for it. WARM_UP is no one's passphrase, only long and varied enough to get as
        // far as that lookup.
        viewModelScope.launch(work) { runCatching { service.checkPassphrase(WARM_UP.toCharArray()) } }
        viewModelScope.launch {
            service.observeState().collect { status ->
                // Whether lost card backs can be brought back depends on backup encryption being on.
                val before = state.value
                if (before.status != null && before.status != status && before.cardBacks != null) refreshCardBacks()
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
        viewModelScope.launch {
            cloud.observeState().map { it.failure() }.distinctUntilChanged()
                .collect { failure -> mutable.update { it.copy(syncFailure = failure) } }
        }
        viewModelScope.launch {
            cloud.observeImages().distinctUntilChanged()
                .collect { images -> mutable.update { it.copy(images = images) } }
        }
        viewModelScope.launch {
            service.observeRecoveryKeyUnconfirmed().distinctUntilChanged()
                .collect { unconfirmed -> mutable.update { it.copy(recoveryUnconfirmed = unconfirmed) } }
        }
        viewModelScope.launch {
            service.observeChangeDropped().distinctUntilChanged()
                .collect { dropped -> mutable.update { it.copy(changeDropped = dropped) } }
        }
        viewModelScope.launch {
            service.observeSensitiveSync().distinctUntilChanged()
                .collect { sync -> mutable.update { it.copy(sensitiveSync = sync) } }
        }
        appLock?.let { lock ->
            viewModelScope.launch {
                lock.enabled.collect { on -> mutable.update { it.copy(appLock = it.appLock?.copy(on = on)) } }
            }
        }
    }

    /**
     * Sets what later backups carry besides the data; the CVVs only ever with the cards. One change at a time: a tap
     * while one is saved is dropped. Turning anything off says that backups already made still hold it.
     */
    fun setSensitiveSync(sync: SensitiveSync) {
        val before = state.value.sensitiveSync
        val wanted = sync.copy(cvv = sync.cards && sync.cvv)
        if (wanted == before) return
        val stopped = before.cards && !wanted.cards || before.cvv && !wanted.cvv || before.aiKey && !wanted.aiKey ||
            before.quoteKeys && !wanted.quoteKeys
        act {
            service.setSensitiveSync(wanted)
            if (stopped) mutable.update { it.copy(notice = EncryptionNotice.SYNC_STOPPED) }
        }
    }

    fun dismissChangeDropped() {
        viewModelScope.launch(NonCancellable) { runCatching { service.dismissChangeDropped() } }
    }

    /**
     * After the last backup failed while a change is on its way to OneDrive: backs up now, which takes the change on
     * first (and is what a new root key waits for). How it goes shows in the backup state, as for any backup.
     */
    fun retrySync() {
        if (state.value.status != BackupEncryptionState.Syncing) return
        act {
            try {
                cloud.manualBackup()
            } catch (error: CloudBackupException) {
                throw EncryptionException(when (error.error) {
                    CloudBackupError.WEB_ADMIN_ACTIVE -> EncryptionError.WEB_ADMIN_ACTIVE
                    CloudBackupError.DEMO_RESTRICTED -> EncryptionError.DEMO_RESTRICTED
                    else -> EncryptionError.NETWORK
                }, cause = error)
            }
        }
    }

    /**
     * Checks the card backs again: whenever the page comes into view, since the screen lock is changed elsewhere, and
     * once checked, whenever backup encryption changes.
     */
    fun refreshCardBacks() {
        val recovery = cardBacks ?: return
        val check = ++cardBackCheck
        viewModelScope.launch {
            val status = try {
                recovery.status()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                return@launch
            }
            if (check == cardBackCheck) mutable.update { it.copy(cardBacks = status) }
        }
    }

    /** The page came into view. */
    fun pageShown() {
        shown = true
        refreshCardBacks()
        appLock?.let { lock -> mutable.update { it.copy(appLock = it.appLock?.copy(screenLock = lock.screenLockSet())) } }
    }

    /**
     * Asks for the system prompt before the start-up lock is turned [on] or off. Turning it on needs a screen lock;
     * without one the switch only learns there is none.
     */
    fun switchAppLock(on: Boolean) {
        val lock = appLock ?: return
        val current = state.value.appLock ?: return
        if (current.turningTo != null || current.on == on) return
        val screenLock = lock.screenLockSet()
        mutable.update {
            it.copy(appLock = if (on && !screenLock) current.copy(screenLock = false)
                else current.copy(screenLock = screenLock, prompt = current.prompt + 1, turningTo = on, failed = false))
        }
    }

    /** What the prompt asked for by [switchAppLock] came to; the lock is turned once the user is confirmed. */
    fun appLockConfirmed(result: WalletAuthentication) {
        val lock = appLock ?: return
        val current = state.value.appLock ?: return
        val target = current.turningTo ?: return
        val screenLock = lock.screenLockSet()
        // A lock that is on does not apply without a screen lock, so turning it off then asks nothing more.
        val turn = result == WalletAuthentication.CONFIRMED ||
            result == WalletAuthentication.NO_SCREEN_LOCK && !target && !screenLock
        if (turn) lock.setEnabled(target)
        mutable.update {
            it.copy(appLock = current.copy(on = if (turn) target else current.on, screenLock = screenLock,
                turningTo = null, failed = result == WalletAuthentication.FAILED))
        }
    }

    /** Starts bringing the lost card backs back, when some have a copy to come from. */
    fun startCardBackRecovery() {
        val current = state.value
        if (current.busy || current.setup != null || current.action != null || current.cardBackRecovery != null) return
        if ((current.cardBacks?.recoverable ?: 0) == 0) return
        mutable.update {
            it.copy(cardBackRecovery = CardBackRecoveryState(), cardBackNotice = null, cardBackError = null)
        }
    }

    /** Leaves the recovery; backs opened and not yet written back are dropped. Not while work runs. */
    fun cancelCardBackRecovery() {
        if (state.value.busy) return
        opened = null
        mutable.update { it.copy(cardBackRecovery = null, cardBackError = null) }
    }

    /**
     * The page went out of view: backs opened and waiting for the prompt are not kept in memory meanwhile, nor are
     * those still opening when that ends.
     */
    fun pageHidden() {
        shown = false
        if (state.value.cardBackRecovery?.step == CardBackStep.CONFIRM) cancelCardBackRecovery()
    }

    /** Opens the copies with [secret], which is cleared, then asks for the system prompt. */
    fun submitCardBackSecret(secret: BackupUnlock) {
        val recovery = cardBacks
        val current = state.value
        if (recovery == null || current.busy || current.cardBackRecovery?.step != CardBackStep.SECRET) {
            secret.clear()
            return
        }
        cardBackAct {
            val result = try {
                // Reads the key files the copies need, under the key store's lock a backup run may hold.
                withContext(work) { recovery.open(secret) }
            } finally {
                secret.clear()
            }
            if (result.count == 0) {
                // The copies there were could not be opened: nothing to write back.
                finishCardBacks(CardBackNotice(CardBackOutcome.RESTORED, 0, result.remaining))
            } else if (!shown) {
                mutable.update { it.copy(cardBackRecovery = null) }
            } else {
                opened = result
                mutable.update { state ->
                    state.copy(cardBackRecovery = state.cardBackRecovery?.let {
                        it.copy(step = CardBackStep.CONFIRM, opened = result.count, remaining = result.remaining,
                            prompt = it.prompt + 1, prompting = true)
                    })
                }
            }
        }
    }

    /** Asks for the system prompt again, after it was closed or did not confirm the user. */
    fun promptCardBacks() = mutable.update { current ->
        val recovery = current.cardBackRecovery?.takeIf { it.step == CardBackStep.CONFIRM && !it.prompting }
        if (recovery == null || current.busy) return@update current
        current.copy(cardBackRecovery = recovery.copy(prompt = recovery.prompt + 1, prompting = true),
            cardBackNotice = null)
    }

    /** What the system prompt asked for by the recovery came to; once confirmed, the backs are written back. */
    fun cardBacksConfirmed(result: WalletAuthentication) {
        val recovery = state.value.cardBackRecovery?.takeIf { it.step == CardBackStep.CONFIRM && it.prompting }
            ?: return
        mutable.update { it.copy(cardBackRecovery = recovery.copy(prompting = false)) }
        when (result) {
            WalletAuthentication.CONFIRMED -> restoreCardBacks(recovery.remaining)
            WalletAuthentication.CANCELLED -> Unit
            WalletAuthentication.NO_SCREEN_LOCK ->
                mutable.update { it.copy(cardBackNotice = CardBackNotice(CardBackOutcome.NO_SCREEN_LOCK)) }
            WalletAuthentication.FAILED ->
                mutable.update { it.copy(cardBackNotice = CardBackNotice(CardBackOutcome.NOT_CONFIRMED)) }
        }
    }

    private fun restoreCardBacks(remaining: Int) {
        val pending = opened ?: return
        cardBackAct {
            try {
                finishCardBacks(CardBackNotice(CardBackOutcome.RESTORED, pending.restore(), remaining))
            } catch (error: WalletPrivateException) {
                // The opened backs stay, so confirming again can still write them back.
                mutable.update {
                    it.copy(cardBackNotice = CardBackNotice(when (error.problem) {
                        WalletPrivateProblem.AUTHENTICATION_REQUIRED -> CardBackOutcome.NOT_CONFIRMED
                        WalletPrivateProblem.NO_SCREEN_LOCK -> CardBackOutcome.NO_SCREEN_LOCK
                        WalletPrivateProblem.KEY_INVALIDATED -> CardBackOutcome.FAILED
                    }))
                }
            } finally {
                // The page went out of view while writing back, when it could not drop them (see pageHidden): backs
                // that did not get written are not kept in memory for a prompt no one sees. Their content is text,
                // which cannot be wiped; dropping the last reference is what is left.
                if (!shown && opened === pending) {
                    opened = null
                    mutable.update { it.copy(cardBackRecovery = null) }
                }
            }
        }
    }

    /** Deletes the lost card backs and their copies; the cards and their faces stay. */
    fun clearCardBacks() {
        val recovery = cardBacks ?: return
        val current = state.value
        if (current.busy || current.setup != null || current.action != null || current.cardBackRecovery != null) return
        cardBackAct { finishCardBacks(CardBackNotice(CardBackOutcome.CLEARED, recovery.clearLost())) }
    }

    private suspend fun finishCardBacks(notice: CardBackNotice) {
        opened = null
        mutable.update { it.copy(cardBackRecovery = null, cardBackNotice = notice) }
        val check = ++cardBackCheck
        val status = runCatching { cardBacks?.status() }.getOrNull() ?: return
        if (check == cardBackCheck) mutable.update { it.copy(cardBacks = status) }
    }

    /**
     * Runs one card back call, like [act]: not cancelled with the page, so a write back is never left half done. An
     * [EncryptionException] is about the secret and shows by its form; any other failure as [CardBackOutcome.FAILED].
     *
     * Unlike [act], [block] stays on the main thread: it reads and writes [opened], [shown] and [cardBackCheck], which
     * only the main thread touches. Its calls that do I/O move off it themselves (writing back, clearing and checking
     * already do so in the repository).
     */
    private fun cardBackAct(block: suspend () -> Unit) {
        if (state.value.busy) return
        mutable.update { it.copy(busy = true, cardBackError = null, cardBackNotice = null) }
        viewModelScope.launch {
            try {
                withContext(NonCancellable) { block() }
            } catch (e: CancellationException) {
                throw e
            } catch (e: EncryptionException) {
                mutable.update { it.copy(cardBackError = e.error) }
            } catch (_: Exception) {
                mutable.update { it.copy(cardBackNotice = CardBackNotice(CardBackOutcome.FAILED)) }
            } finally {
                mutable.update { it.copy(busy = false) }
            }
        }
    }

    fun startSetup() {
        if (state.value.cardBackRecovery != null || state.value.busy) return
        mutable.update { it.copy(checkingFolder = true) }
        act {
            try {
                val mode = service.setupMode()
                mutable.update { it.copy(setup = SetupState(mode), notice = null) }
            } finally {
                mutable.update { it.copy(checkingFolder = false) }
            }
        }
    }

    fun startAction(kind: ActionKind) {
        val current = state.value
        if (current.busy || current.setup != null || current.cardBackRecovery != null ||
            current.status !is BackupEncryptionState.On) return
        mutable.update { it.copy(action = ActionState(kind), error = null, notice = null) }
    }

    /** From changing the passphrase: the recovery key sets a new one instead. */
    fun forgotPassphrase() = updateAction(ActionStep.FORM) {
        if (it.kind == ActionKind.CHANGE_PASSPHRASE) ActionState(ActionKind.RESET_PASSPHRASE) else it
    }

    /** One step back; leaves a flow from its first steps, but never goes back past a new recovery key. */
    fun back() {
        if (state.value.busy) return
        shownKeyClip?.clear()
        if (state.value.cardBackRecovery != null) {
            cancelCardBackRecovery()
            return
        }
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
        act(passphrase) {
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
        act(secret.chars()) {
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
        act(current, passphrase) {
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
        act(passphrase) {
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
    fun unlock(secret: BackupUnlock) = problemAct(secret.chars()) {
        service.unlock(secret)
        EncryptionNotice.UNLOCKED
    }

    /** Another device turned encryption off: turn it back on for every device. */
    fun keepEncrypting(passphrase: CharArray) = problemAct(passphrase) {
        service.keepEncrypting(passphrase)
        EncryptionNotice.KEPT_ENCRYPTING
    }

    /** Another device turned encryption off: turn it off here as well. */
    fun disableHere(passphrase: CharArray) = problemAct(passphrase) {
        service.disableHere(passphrase)
        EncryptionNotice.DISABLED
    }

    /** The folder's turned-off key file, checked with its passphrase or recovery key. */
    fun confirmDisabled(secret: BackupUnlock) = problemAct(secret.chars()) {
        service.confirmDisabled(secret)
        EncryptionNotice.DISABLED_CONFIRMED
    }

    /** The user backs up without encryption into the folder's turned-off key file without checking it. */
    fun acceptDisabledUnchecked() = problemAct {
        service.acceptDisabledUnchecked()
        EncryptionNotice.DISABLED_CONFIRMED
    }

    fun reuploadKeyFile() = problemAct {
        service.reuploadKeyFile()
        EncryptionNotice.KEY_FILE_UPLOADED
    }

    /**
     * The clipboard copy of the shown recovery key, made with [context]'s application context the first time. It
     * outlives the composition (see [shownKeyClip]); the step showing the key times it out.
     */
    internal fun keyClip(context: Context): SensitiveClip =
        shownKeyClip ?: SensitiveClip(context.applicationContext).also { shownKeyClip = it }

    fun keySaved() {
        shownKeyClip?.clear()
        updateSetup(SetupStep.SHOW_KEY) { it.copy(step = SetupStep.CHECK_KEY, checkFailed = false) }
        updateAction(ActionStep.SHOW_KEY) { it.copy(step = ActionStep.CHECK_KEY, checkFailed = false) }
    }

    /**
     * The groups typed back, in the order of [NewRecoveryKey.checkGroups]; case, spaces and dashes do not matter.
     * Clears every array.
     */
    fun checkKey(answers: List<CharArray>) = try {
        check(answers)
    } finally {
        answers.forEach { it.fill('\u0000') }
    }

    private fun check(answers: List<CharArray>) {
        val action = state.value.action?.takeIf { it.step == ActionStep.CHECK_KEY }
        if (action != null) {
            val key = action.key ?: return
            if (!matches(key, answers)) updateAction(ActionStep.CHECK_KEY) { it.copy(checkFailed = true) }
            else {
                recoveryKeySaved()
                finishAction(if (action.kind == ActionKind.ROTATE_KEY) EncryptionNotice.KEY_ROTATED
                    else EncryptionNotice.RECOVERY_KEY_REPLACED)
            }
            return
        }
        val setup = state.value.setup?.takeIf { it.step == SetupStep.CHECK_KEY } ?: return
        val key = setup.key ?: return
        if (matches(key, answers)) {
            recoveryKeySaved()
            finishSetup()
        } else updateSetup(SetupStep.CHECK_KEY) { it.copy(checkFailed = true) }
    }

    /**
     * Recorded even when the page is left right after: the warning must not come back for a key that was saved. The
     * flow ends here, and with it any copy of the key still on the clipboard.
     */
    private fun recoveryKeySaved() {
        shownKeyClip?.clear()
        viewModelScope.launch(NonCancellable) { runCatching { service.confirmRecoveryKeySaved() } }
    }

    override fun onCleared() {
        shownKeyClip?.clear()
    }

    /** The form's inputs were made again, empty: marks about what was typed before no longer apply. */
    fun inputsCleared() = mutable.update { current ->
        current.copy(error = null, cardBackError = null,
            setup = current.setup?.copy(issue = null, mismatch = false, checkFailed = false),
            action = current.action?.copy(issue = null, mismatch = false, checkFailed = false))
    }

    /** A secret is being typed again: an error about the one sent before no longer applies. */
    fun secretEdited() = mutable.update {
        if (it.error == null && it.cardBackError == null) it else it.copy(error = null, cardBackError = null)
    }

    fun dismissNotice() = mutable.update { it.copy(notice = null) }
    fun dismissError() = mutable.update { it.copy(error = null) }

    private fun confirmed(passphrase: CharArray, confirmation: CharArray): Boolean =
        passphrase.contentEquals(confirmation).also { confirmation.fill('\u0000') }

    private fun finishSetup() = mutable.update { it.copy(setup = null, notice = EncryptionNotice.LOCAL_EXPORTS_PLAIN) }
    private fun finishAction(notice: EncryptionNotice) = mutable.update { it.copy(action = null, notice = notice) }

    /** An action on the status page itself, outside the setup and action flows; [secrets] are its input. */
    private fun problemAct(vararg secrets: CharArray, block: suspend () -> EncryptionNotice) {
        val current = state.value
        if (current.busy || current.setup != null || current.action != null || current.cardBackRecovery != null) {
            secrets.forEach { it.fill('\u0000') }
            return
        }
        act(*secrets) {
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

    /**
     * Runs one service call. [secrets] are cleared once it ends, however it ends, and when it is refused for a call
     * already running. The call is not cancelled with the page: a key change stopped half way would leave a key that
     * was never shown or a change that is half saved.
     *
     * [block] runs on [work]: the service writes the keystore and files there. It may change [state], which is safe
     * from any thread, but no other field of this view model.
     */
    private fun act(vararg secrets: CharArray, block: suspend () -> Unit) {
        if (state.value.busy) {
            secrets.forEach { it.fill('\u0000') }
            return
        }
        mutable.update { it.copy(busy = true, error = null, notice = null) }
        viewModelScope.launch {
            try {
                withContext(NonCancellable + work) { block() }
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
                secrets.forEach { it.fill('\u0000') }
                mutable.update { it.copy(busy = false) }
            }
        }
    }

    private companion object {
        val FAILED_RUNS = setOf(BackupAttemptState.FAILED, BackupAttemptState.UNKNOWN_RESULT,
            BackupAttemptState.PREPARATION_FAILED, BackupAttemptState.AUTH_REQUIRED)

        fun CloudBackupRuntimeState.failure(): CloudBackupError? =
            if (connected && attemptState in FAILED_RUNS) latestError ?: CloudBackupError.INTERNAL else null

        val NEW_PASSPHRASE = setOf(ActionKind.CHANGE_PASSPHRASE, ActionKind.RESET_PASSPHRASE, ActionKind.ROTATE_KEY)

        /** Checked once when the page opens, see init. */
        const val WARM_UP = "warm up the passphrase check"

        /** Whether [answer] is [group], ignoring case, dashes and spaces. Compares in place: no copy of it is made. */
        fun sameGroup(answer: CharArray, group: String): Boolean {
            fun skipped(c: Char) = c == '-' || c.isWhitespace()
            var i = 0
            var j = 0
            while (true) {
                while (i < answer.size && skipped(answer[i])) i++
                while (j < group.length && skipped(group[j])) j++
                if (i == answer.size || j == group.length) return i == answer.size && j == group.length
                if (answer[i].uppercaseChar() != group[j].uppercaseChar()) return false
                i++
                j++
            }
        }

        fun matches(key: NewRecoveryKey, answers: List<CharArray>) = answers.size == key.checkGroups.size &&
            key.checkGroups.zip(answers).all { (index, answer) -> sameGroup(answer, key.groups[index]) }

        fun BackupUnlock.clear() = chars().fill('\u0000')

        fun BackupUnlock.chars(): CharArray = when (this) {
            is BackupUnlock.Passphrase -> chars
            is BackupUnlock.RecoveryKey -> chars
        }
    }
}
