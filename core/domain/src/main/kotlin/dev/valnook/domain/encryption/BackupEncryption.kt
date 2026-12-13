package dev.valnook.domain.encryption

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf

/** Why encrypted backups wait for the user. */
enum class EncryptionProblem {
    /** The OneDrive folder is encrypted with a key this device does not hold: enter that folder's passphrase. */
    KEY_REQUIRED,

    /** Another device turned backup encryption off: turn it off here too, or keep encrypting. */
    DISABLED_ELSEWHERE,

    /**
     * Encryption is off here and the OneDrive folder holds a turned-off key file this device cannot check: confirm it
     * with that folder's passphrase or recovery key, or back up without encryption anyway.
     */
    DISABLED_UNCONFIRMED,

    /** The key file in OneDrive was changed or cannot be read. Never repaired on its own. */
    KEY_TAMPERED,

    /** The key file this device uploaded is gone from OneDrive. */
    KEY_MISSING,

    /** Encryption is on, but this device's copy of the key cannot be read any more. */
    KEY_UNAVAILABLE,
}

sealed interface BackupEncryptionState {
    data object Off : BackupEncryptionState

    data class On(val enabledAtUtcMs: Long) : BackupEncryptionState

    /** A change is saved on this device and still on its way to OneDrive; no new change starts meanwhile. */
    data object Syncing : BackupEncryptionState

    data class NeedsAction(val problem: EncryptionProblem) : BackupEncryptionState
}

/**
 * What this device's encrypted backups carry besides the data. Each is off by default, and all are off while backup
 * encryption is off. [cvv] counts only with [cards]: the CVVs never travel without the card details. [quoteKeys]
 * carries the price data services' keys, both under one switch.
 */
data class SensitiveSync(val cards: Boolean = false, val cvv: Boolean = false, val aiKey: Boolean = false,
    val quoteKeys: Boolean = false)

/** How turning encryption on starts, from what the OneDrive folder holds. */
enum class EncryptionSetupMode {
    /** A new key: set a passphrase, save a new recovery key. */
    NEW,

    /** The folder has a turned-off key file: its old passphrase or recovery key turns it on again (or start anew). */
    REENABLE,

    /** Another device already encrypts the folder: its passphrase or recovery key joins it. */
    JOIN,
}

/** The secret a user types to open an encrypted backup or key file. The receiver clears the array after use. */
sealed interface BackupUnlock {
    class Passphrase(val chars: CharArray) : BackupUnlock

    /** As typed: case, spaces and dashes do not matter. */
    class RecoveryKey(val chars: CharArray) : BackupUnlock
}

/** What a new passphrase breaks, first rule first. */
enum class PassphraseIssue { UNSUPPORTED_CHARACTER, TOO_SHORT, TOO_LONG, REPEATED, SEQUENTIAL, COMMON }

/**
 * A new recovery key to show once. [groups] are the 11 groups of 5 characters; [checkGroups] are the two group
 * indexes (0-based, ascending) the user types back to show it was saved.
 */
class NewRecoveryKey(val groups: List<String>, val checkGroups: List<Int>) {
    val text: String get() = groups.joinToString("-")
    override fun toString() = "NewRecoveryKey([redacted])"
}

enum class EncryptionError {
    /** The passphrase or recovery key does not open the key. */
    WRONG_SECRET,

    /** Not a recovery key: wrong length, characters or check digits. */
    INVALID_RECOVERY_KEY,

    /** The new passphrase breaks a rule; see [EncryptionException.passphraseIssue]. */
    WEAK_PASSPHRASE,

    /** Another device changed the key file first: nothing was changed here; try again. */
    CHANGED_ELSEWHERE,

    /** An earlier change is still on its way to OneDrive. */
    SYNCING,

    /** The action does not fit the current state (for example turning off what is already off). */
    STATE_CHANGED,

    /** OneDrive could not be reached or refused the request. */
    NETWORK,

    /**
     * Offline while a OneDrive folder is connected: its key file decides how encryption can be turned on (new, again,
     * or joining another device), so nothing starts until it can be read.
     */
    OFFLINE,

    /** The key file in OneDrive is not valid; see [EncryptionProblem.KEY_TAMPERED]. */
    KEY_FILE_INVALID,

    /** Made by a newer app version. */
    INCOMPATIBLE,

    /** This device's copy of the key could not be read just now (not lost); nothing was changed. Try again. */
    KEY_STORE_UNAVAILABLE,

    /** The key derivation needs more memory than this device can give right now. */
    NOT_ENOUGH_MEMORY,
    DEMO_RESTRICTED,
    WEB_ADMIN_ACTIVE,
    INTERNAL,
}

class EncryptionException(
    val error: EncryptionError,
    val passphraseIssue: PassphraseIssue? = null,
    cause: Throwable? = null,
) : IllegalStateException(error.name, cause)

/**
 * Backup encryption: one random root key encrypts every backup; a passphrase and a recovery key lock it, and this
 * device keeps its own copy so scheduled backups never ask. Every method that takes a [CharArray] clears it.
 *
 * Changes are made on this device first and reach OneDrive right away when possible, otherwise from the next backup
 * run; [observeState] shows [BackupEncryptionState.Syncing] until then.
 */
interface BackupEncryptionService {
    val available: Boolean
    fun observeState(): Flow<BackupEncryptionState>

    /**
     * Whether the recovery key in use was made on this device and never typed back as saved: the app ended or the
     * page was left while it was shown. Ends by itself once another recovery key is in use.
     */
    fun observeRecoveryKeyUnconfirmed(): Flow<Boolean>

    /** The user typed the new recovery key back. */
    suspend fun confirmRecoveryKeySaved()

    /**
     * Whether a change made on this device (a new passphrase or recovery key, a new key, turning off) was dropped after
     * it was reported done: it had not reached OneDrive yet, and another device changed the key file first. Stays
     * until [dismissChangeDropped].
     */
    fun observeChangeDropped(): Flow<Boolean>

    suspend fun dismissChangeDropped()

    /** The first rule a new passphrase breaks, or null. Cheap; for checking as the user types. */
    fun checkPassphrase(passphrase: CharArray): PassphraseIssue?

    /** Reads the OneDrive folder, when connected, to tell how turning encryption on starts. */
    suspend fun setupMode(): EncryptionSetupMode

    /**
     * Turns encryption on with a new root key. With [replaceDisabled] a turned-off key file in OneDrive is replaced;
     * its old backups still open with their old passphrase or recovery key.
     */
    suspend fun enable(passphrase: CharArray, replaceDisabled: Boolean = false): NewRecoveryKey

    /** Turns encryption on again with the root key of the turned-off key file in OneDrive. */
    suspend fun reenable(secret: BackupUnlock)

    suspend fun changePassphrase(old: CharArray, new: CharArray)

    /** For a forgotten passphrase: the recovery key sets a new one. */
    suspend fun resetPassphrase(recoveryKey: CharArray, new: CharArray)

    /** The old recovery key stops opening the key file and new backups; old backups still open with it. */
    suspend fun regenerateRecoveryKey(passphrase: CharArray): NewRecoveryKey

    /** Later backups are plain; encrypted ones keep their passphrase and recovery key. */
    suspend fun disable(passphrase: CharArray)

    /** After [EncryptionProblem.DISABLED_ELSEWHERE]: turns the key file back on for every device. */
    suspend fun keepEncrypting(passphrase: CharArray)

    /** After [EncryptionProblem.DISABLED_ELSEWHERE]: turns encryption off on this device as well. */
    suspend fun disableHere(passphrase: CharArray)

    /**
     * After [EncryptionProblem.DISABLED_UNCONFIRMED]: checks the turned-off key file in OneDrive with its passphrase
     * or recovery key; backups go on without encryption once it checks out.
     */
    suspend fun confirmDisabled(secret: BackupUnlock)

    /**
     * After [EncryptionProblem.DISABLED_UNCONFIRMED], when the user chooses so without a secret: backups go on without
     * encryption while the folder holds this same turned-off key file.
     */
    suspend fun acceptDisabledUnchecked()

    /**
     * A new root key, passphrase and recovery key. Once the first backup with the new key is checked, backups with the
     * old key are deleted from OneDrive; other devices ask for the new passphrase.
     */
    suspend fun rotateRootKey(passphrase: CharArray, newPassphrase: CharArray): NewRecoveryKey

    /** After [EncryptionProblem.KEY_REQUIRED] or [EncryptionProblem.KEY_UNAVAILABLE]: opens the key with [secret]. */
    suspend fun unlock(secret: BackupUnlock)

    /** After [EncryptionProblem.KEY_MISSING], once the user agrees: uploads this device's key file again. */
    suspend fun reuploadKeyFile()

    /** Moves an unfinished change one step on; failures leave it for the next call. */
    suspend fun resumePending()

    /** What backups made on this device carry besides the data; all off while encryption is off. */
    fun observeSensitiveSync(): Flow<SensitiveSync>

    /**
     * Sets what later backups made on this device carry besides the data, scheduled ones included; backups made
     * before keep what they hold. Turning encryption off turns all of it off.
     *
     * @throws EncryptionException [EncryptionError.STATE_CHANGED] while encryption is not on.
     */
    suspend fun setSensitiveSync(sync: SensitiveSync)
}

/** For demo data and tests: encryption cannot be turned on. */
object UnavailableBackupEncryptionService : BackupEncryptionService {
    override val available = false
    private fun unavailable(): Nothing = throw EncryptionException(EncryptionError.DEMO_RESTRICTED)
    override fun observeState(): Flow<BackupEncryptionState> = flowOf(BackupEncryptionState.Off)
    override fun observeRecoveryKeyUnconfirmed(): Flow<Boolean> = flowOf(false)
    override suspend fun confirmRecoveryKeySaved() = Unit
    override fun observeChangeDropped(): Flow<Boolean> = flowOf(false)
    override suspend fun dismissChangeDropped() = Unit
    override fun checkPassphrase(passphrase: CharArray): PassphraseIssue? = null
    override suspend fun setupMode() = unavailable()
    override suspend fun enable(passphrase: CharArray, replaceDisabled: Boolean) = unavailable()
    override suspend fun reenable(secret: BackupUnlock) = unavailable()
    override suspend fun changePassphrase(old: CharArray, new: CharArray) = unavailable()
    override suspend fun resetPassphrase(recoveryKey: CharArray, new: CharArray) = unavailable()
    override suspend fun regenerateRecoveryKey(passphrase: CharArray) = unavailable()
    override suspend fun disable(passphrase: CharArray) = unavailable()
    override suspend fun keepEncrypting(passphrase: CharArray) = unavailable()
    override suspend fun disableHere(passphrase: CharArray) = unavailable()
    override suspend fun confirmDisabled(secret: BackupUnlock) = unavailable()
    override suspend fun acceptDisabledUnchecked() = unavailable()
    override suspend fun rotateRootKey(passphrase: CharArray, newPassphrase: CharArray) = unavailable()
    override suspend fun unlock(secret: BackupUnlock) = unavailable()
    override suspend fun reuploadKeyFile() = unavailable()
    override suspend fun resumePending() = Unit
    override fun observeSensitiveSync(): Flow<SensitiveSync> = flowOf(SensitiveSync())
    override suspend fun setSensitiveSync(sync: SensitiveSync) = unavailable()
}
