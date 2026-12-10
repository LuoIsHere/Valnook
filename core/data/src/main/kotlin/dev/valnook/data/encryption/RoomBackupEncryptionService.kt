package dev.valnook.data.encryption

import dev.valnook.crypto.KdfParams
import dev.valnook.crypto.KeyDecisions
import dev.valnook.crypto.KeyFile
import dev.valnook.crypto.ImageKey
import dev.valnook.crypto.KeyFileStatus
import dev.valnook.crypto.KeyId
import dev.valnook.crypto.Passphrase
import dev.valnook.crypto.PassphraseKey
import dev.valnook.crypto.PassphrasePolicy
import dev.valnook.crypto.RecoveryKey
import dev.valnook.crypto.RootKey
import dev.valnook.crypto.WalletKeyPair
import dev.valnook.crypto.WrappingSecret
import dev.valnook.crypto.KdfMemoryException
import dev.valnook.crypto.WrongSecretException
import dev.valnook.data.cloud.CloudBackupCoordinator
import dev.valnook.data.cloud.DriveRequestException
import dev.valnook.data.cloud.KeyFileChanged
import dev.valnook.data.cloud.KeyFileExists
import dev.valnook.data.cloud.RemoteKeyFileBlob
import dev.valnook.domain.cloud.BackupPauseReason
import dev.valnook.domain.cloud.CloudBackupException
import dev.valnook.domain.cloud.CloudBackupRuntimeState
import dev.valnook.domain.encryption.BackupEncryptionService
import dev.valnook.domain.encryption.BackupEncryptionState
import dev.valnook.domain.encryption.BackupUnlock
import dev.valnook.domain.encryption.EncryptionError
import dev.valnook.domain.encryption.EncryptionException
import dev.valnook.domain.encryption.EncryptionProblem
import dev.valnook.domain.encryption.EncryptionSetupMode
import dev.valnook.domain.encryption.NewRecoveryKey
import dev.valnook.domain.encryption.PassphraseIssue
import dev.valnook.domain.encryption.SensitiveSync
import java.io.Closeable
import java.io.IOException
import java.nio.CharBuffer
import java.time.Clock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext

/**
 * Backup encryption on top of [BackupKeyStore] and the OneDrive key file.
 *
 * Every change is made on this device first, with the step recorded in [BackupKeyStore.progress], and then tried once
 * in OneDrive. What does not reach OneDrive (no network, the process killed) is finished by [resumePending]: at app
 * start, and by each backup run before it reads the key file. Key file writes name the version they replace, so a
 * device never overwrites a change another device made after it read the file.
 *
 * Passphrase derivation runs before the run lock is taken, so it never holds up a backup; the key file steps run
 * under it, so they never overlap a backup run.
 */
class RoomBackupEncryptionService internal constructor(
    private val keys: BackupKeyStore,
    private val cloud: CloudBackupCoordinator,
    private val clock: Clock = Clock.systemUTC(),
    /** Argon2 cost of new locks; tests pass a cheap one. */
    private val newKdf: () -> KdfParams = { KdfParams.generate() },
) : BackupEncryptionService {

    /** Called with a step's name after each step that is saved; tests throw there to act as a kill. */
    internal var afterStep: (String) -> Unit = {}

    init {
        cloud.keySteps = { folder, inRun -> resumeIn(folder, interactive = false, inRun = inRun) }
        cloud.keyResume = { resume(schedule = false) }
        cloud.imageKeySteps = { folder -> addImageKey(folder) }
    }

    override val available: Boolean = true

    // The state reads the root key from the keystore: never on the collector's (main) thread.
    override fun observeState(): Flow<BackupEncryptionState> =
        combine(keys.summary, cloud.observeState()) { summary, cloudState -> state(summary, cloudState) }
            .flowOn(Dispatchers.IO).distinctUntilChanged()

    override fun observeChangeDropped(): Flow<Boolean> = keys.summary.map { it.changeDropped }.distinctUntilChanged()

    override suspend fun dismissChangeDropped() = withContext(Dispatchers.IO) { keys.dismissChangeDropped() }

    override fun observeRecoveryKeyUnconfirmed(): Flow<Boolean> =
        keys.summary.map { it.enabled && it.recoveryUnconfirmed }.distinctUntilChanged()

    override suspend fun confirmRecoveryKeySaved() = withContext(Dispatchers.IO) { keys.confirmRecovery() }

    private fun state(summary: KeyStoreSummary, cloudState: CloudBackupRuntimeState): BackupEncryptionState {
        problemOf(cloudState.pauseReason)?.let { return BackupEncryptionState.NeedsAction(it) }
        if (!summary.enabled) return BackupEncryptionState.Off
        if (keys.root()?.also { it.close() } == null) {
            return BackupEncryptionState.NeedsAction(EncryptionProblem.KEY_UNAVAILABLE)
        }
        val pending = summary.operation != null && summary.operation != KeyOperation.ADOPT
        if (cloudState.connected && (pending || !summary.uploaded)) return BackupEncryptionState.Syncing
        return BackupEncryptionState.On(summary.enabledAtMs)
    }

    private fun problemOf(pause: BackupPauseReason): EncryptionProblem? = when (pause) {
        BackupPauseReason.KEY_REQUIRED -> EncryptionProblem.KEY_REQUIRED
        BackupPauseReason.KEY_DISABLED_ELSEWHERE -> EncryptionProblem.DISABLED_ELSEWHERE
        BackupPauseReason.KEY_DISABLED_UNCONFIRMED -> EncryptionProblem.DISABLED_UNCONFIRMED
        BackupPauseReason.KEY_TAMPERED -> EncryptionProblem.KEY_TAMPERED
        BackupPauseReason.KEY_MISSING -> EncryptionProblem.KEY_MISSING
        BackupPauseReason.KEY_UNAVAILABLE -> EncryptionProblem.KEY_UNAVAILABLE
        BackupPauseReason.NONE, BackupPauseReason.AFTER_RESTORE -> null
    }

    override fun checkPassphrase(passphrase: CharArray): PassphraseIssue? =
        PassphrasePolicy.check(passphrase)?.let { PassphraseIssue.valueOf(it.name) }

    /**
     * A first look that only picks the setup's first page, so it does not wait for a backup run (pictures included)
     * to end: turning on, again or by joining, reads the key file once more under the run lock and refuses what
     * changed meanwhile.
     */
    override suspend fun setupMode(): EncryptionSetupMode {
        // Offline, a connected folder may hold a turned-off or another device's key file: say so before the setup
        // starts, not after the passphrase was typed. With no folder connected there is nothing to read.
        val folder = folder() ?: if (cloud.folderConnected()) fail(EncryptionError.OFFLINE)
            else return EncryptionSetupMode.NEW
        val remote = network { read(folder) } ?: return EncryptionSetupMode.NEW
        return when (remote.file?.status) {
            null -> fail(EncryptionError.KEY_FILE_INVALID)
            KeyFileStatus.DISABLED -> EncryptionSetupMode.REENABLE
            KeyFileStatus.ACTIVE -> EncryptionSetupMode.JOIN
        }
    }

    override suspend fun enable(passphrase: CharArray, replaceDisabled: Boolean): NewRecoveryKey {
        requireStrong(passphrase)
        try { settleWaitingKey() } catch (error: Throwable) { passphrase.fill('\u0000'); throw error }
        if (keys.enabled) { passphrase.fill('\u0000'); fail(EncryptionError.STATE_CHANGED) }
        // Cleared by the derivation; this covers a failure before it.
        try { NewKey.generate() } catch (error: Throwable) { passphrase.fill('\u0000'); throw error }.use { key ->
            val kdf = try { newKdf() } catch (error: Throwable) { passphrase.fill('\u0000'); throw error }
            // The slow derivation stays outside the run lock; the file is made under it, after the folder's file.
            derive(passphrase, kdf).use { passphraseKey -> cloud.exclusive {
                if (keys.enabled) fail(EncryptionError.STATE_CHANGED)
                requireNoWaitingKey()
                val folder = folder()
                // Offline, a connected folder's key file is unknown: it may be turned off, or another device's. Only
                // with no folder connected is there nothing to read; the file then goes up when one is connected.
                if (folder == null && cloud.folderConnected()) fail(EncryptionError.OFFLINE)
                val remote = folder?.let { network { read(it) } }
                if (remote != null) {
                    val status = remote.file?.status ?: fail(EncryptionError.KEY_FILE_INVALID)
                    // Another device encrypts this folder, or the user has not chosen to replace its old key file.
                    if (status != KeyFileStatus.DISABLED || !replaceDisabled) fail(EncryptionError.STATE_CHANGED)
                }
                // Image keys kept here from turning encryption off in this folder go into the new file: pictures still
                // sealed with them then stay readable on every device that joins it, not only on this one.
                val kept = folder?.let { keys.retiredImageKeys(it.folderId) }.orEmpty()
                val file = try {
                    KeyFile.create(key.root, key.keyId, kdf, passphraseKey, key.recovery, key.wallet,
                        after = remote?.file, imageKeys = kept)
                } finally {
                    kept.forEach { it.close() }
                }
                keys.markRecoveryUnconfirmed(file)
                keys.turnOn(key.root, key.keyId, CachedKeyFile(file.encode(), null, uploaded = false), clock.millis())
                if (remote != null) keys.saveProgress(KeyProgress(KeyOperation.CHANGE, file.encode(), remote.blob.eTag))
                afterStep("enable-local")
                if (folder != null) undoOnConflict { tryNow { if (remote != null) pushChange(folder, true) else createOwn(folder) } }
            } }
            cloud.keyPauseResolved()
            return key.shown()
        }
    }

    override suspend fun reenable(secret: BackupUnlock) {
        try { settleWaitingKey() } catch (error: Throwable) { secret.clear(); throw error }
        if (keys.enabled) { secret.clear(); fail(EncryptionError.STATE_CHANGED) }
        val remote = clearingOnFailure(secret) { cloud.exclusive { network { read(requireFolder()) } } }
        if (remote == null) { secret.clear(); fail(EncryptionError.STATE_CHANGED) }
        val file = remote.file ?: run { secret.clear(); fail(EncryptionError.KEY_FILE_INVALID) }
        if (file.status != KeyFileStatus.DISABLED) { secret.clear(); fail(EncryptionError.STATE_CHANGED) }
        if (KeyDecisions.isOlder(file, keys.lastTaken())) { secret.clear(); fail(EncryptionError.KEY_FILE_INVALID) }
        open(file, secret).use { opened ->
            val active = file.withStatus(KeyFileStatus.ACTIVE, opened.root)
            cloud.exclusive {
                if (keys.enabled) fail(EncryptionError.STATE_CHANGED)
                requireNoWaitingKey()
                keys.turnOn(opened.root, file.keyId, CachedKeyFile(active.encode(), null, uploaded = false), clock.millis())
                keys.saveProgress(KeyProgress(KeyOperation.CHANGE, active.encode(), remote.blob.eTag))
                afterStep("reenable-local")
                undoOnConflict { tryNow { folder()?.let { pushChange(it, interactive = true) } } }
            }
        }
        cloud.keyPauseResolved()
    }

    override suspend fun changePassphrase(old: CharArray, new: CharArray) {
        requireStrong(new, old)
        val (base, checked) = startChange(old, new)
        val updated = try {
            open(base, BackupUnlock.Passphrase(old), checked).use { opened -> relock(base, opened, new) }
        } finally {
            new.fill('\u0000')
        }
        applyChange(base, updated)
    }

    override suspend fun resetPassphrase(recoveryKey: CharArray, new: CharArray) {
        requireStrong(new, recoveryKey)
        val (base, checked) = startChange(recoveryKey, new)
        val updated = try {
            open(base, BackupUnlock.RecoveryKey(recoveryKey), checked).use { opened -> relock(base, opened, new) }
        } finally {
            new.fill('\u0000')
        }
        applyChange(base, updated)
    }

    override suspend fun regenerateRecoveryKey(passphrase: CharArray): NewRecoveryKey {
        val (base, checked) = startChange(passphrase)
        RecoveryKey.generate().use { recovery ->
            val updated = open(base, BackupUnlock.Passphrase(passphrase), checked).use { opened ->
                base.withRecoveryKey(recovery, opened.root, opened.wallet)
            }
            applyChange(base, updated, newRecoveryKey = true)
            return NewRecoveryKey(recovery.groups(), RecoveryKey.randomGroups())
        }
    }

    override suspend fun disable(passphrase: CharArray) {
        val (base, checked) = startChange(passphrase, overCleanup = true)
        val disabled = open(base, BackupUnlock.Passphrase(passphrase), checked).use { opened ->
            base.withStatus(KeyFileStatus.DISABLED, opened.root)
        }
        cloud.exclusive {
            requireBase(base)
            val cache = keys.cache()
            // No folder connected to turn it off in. A connected one is checked by the step: it may hold this key's
            // file even when this device has not written there.
            if (cache == null || !cloud.folderConnected()) {
                retiring().use { forgetKey(retire = it.keys) }
                return@exclusive
            }
            keys.saveProgress(KeyProgress(KeyOperation.DISABLE, disabled.encode(), cache.eTag))
            afterStep("disable-local")
            tryNow { folder()?.let { pushDisable(it, interactive = true) } }
        }
        cloud.keyPauseResolved()
    }

    override suspend fun keepEncrypting(passphrase: CharArray) {
        val (base, checked) = startChange(passphrase)
        open(base, BackupUnlock.Passphrase(passphrase), checked).use { opened ->
            cloud.exclusive {
                requireBase(base)
                val folder = requireFolder()
                val remote = network { read(folder) } ?: fail(EncryptionError.STATE_CHANGED)
                val file = turnedOff(remote, base, opened.root)
                // This key's file turned on again, or this device's own written over another key's turned-off one.
                val target = if (file.keyId == base.keyId) file.withStatus(KeyFileStatus.ACTIVE, opened.root)
                    else base.replacing(file, opened.root)
                keys.saveProgress(KeyProgress(KeyOperation.CHANGE, target.encode(), remote.blob.eTag))
                afterStep("keep-local")
                tryNow { pushChange(folder, interactive = true) }
            }
        }
        cloud.keyPauseResolved()
    }

    override suspend fun disableHere(passphrase: CharArray) {
        val (base, checked) = startChange(passphrase, overCleanup = true)
        open(base, BackupUnlock.Passphrase(passphrase), checked).use { opened ->
            cloud.exclusive {
                requireBase(base)
                val remote = network { read(requireFolder()) } ?: fail(EncryptionError.STATE_CHANGED)
                // Kept as accepted: this key vouches for its own turned-off file; another key's the user accepts here.
                turnedOff(remote, base, opened.root)
                forgetKey(remote.blob.bytes)
            }
        }
        cloud.keyPauseResolved()
    }

    /**
     * The folder's turned-off key file a device with encryption on is paused on: this key's, checked with [root], or
     * another key's, which this device cannot check (made with no folder connected, it never wrote here). Never one
     * older than this device took. The caller holds the run lock.
     */
    private fun turnedOff(remote: Remote, base: KeyFile, root: RootKey): KeyFile {
        val file = remote.file ?: fail(EncryptionError.KEY_FILE_INVALID)
        if (file.status != KeyFileStatus.DISABLED) fail(EncryptionError.STATE_CHANGED)
        if (KeyDecisions.isOlder(file, base)) fail(EncryptionError.KEY_FILE_INVALID)
        if (file.keyId == base.keyId && !file.verify(root)) fail(EncryptionError.KEY_FILE_INVALID)
        return file
    }

    override suspend fun confirmDisabled(secret: BackupUnlock) {
        val (blob, file) = cloud.exclusive { disabledToConfirm(secret) }
        open(file, secret).close()
        cloud.exclusive {
            // The file checked above, still the one in the folder.
            val (now, _) = disabledToConfirm(null)
            if (!now.bytes.contentEquals(blob.bytes)) fail(EncryptionError.CHANGED_ELSEWHERE)
            keys.acknowledgeDisabled(blob.bytes)
        }
        cloud.keyPauseResolved()
    }

    override suspend fun acceptDisabledUnchecked() {
        cloud.exclusive {
            val (blob, _) = disabledToConfirm(null)
            keys.acknowledgeDisabled(blob.bytes)
        }
        cloud.keyPauseResolved()
    }

    /**
     * The folder's turned-off key file, as uploaded and parsed, for a device with encryption off. Clears [secret] when
     * there is none, or it is older than the one this device took. The caller holds the run lock.
     */
    private suspend fun disabledToConfirm(secret: BackupUnlock?): Pair<RemoteKeyFileBlob, KeyFile> {
        fun failing(error: EncryptionError): Nothing {
            secret?.clear()
            fail(error)
        }
        if (keys.enabled) failing(EncryptionError.STATE_CHANGED)
        val remote = try {
            network { read(requireFolder()) }
        } catch (error: Exception) {
            secret?.clear()
            throw error
        } ?: failing(EncryptionError.STATE_CHANGED)
        val file = remote.file ?: failing(EncryptionError.KEY_FILE_INVALID)
        if (file.status != KeyFileStatus.DISABLED) failing(EncryptionError.STATE_CHANGED)
        if (KeyDecisions.isOlder(file, keys.lastTaken())) failing(EncryptionError.KEY_FILE_INVALID)
        return remote.blob to file
    }

    override suspend fun rotateRootKey(passphrase: CharArray, newPassphrase: CharArray): NewRecoveryKey {
        requireStrong(newPassphrase, passphrase)
        val (base, checked) = startChange(passphrase, newPassphrase)
        // Every image key generation goes over to the new root key: pictures already in OneDrive stay where they are
        // and stay readable, and new ones go to the generation the new file adds.
        val imageKeys = try {
            open(base, BackupUnlock.Passphrase(passphrase), checked).use { opened -> openImageKeys(base, opened.root) }
        } catch (error: Exception) {
            newPassphrase.fill('\u0000')
            throw error
        }
        val key = try {
            NewKey.generate()
        } catch (error: Throwable) {
            newPassphrase.fill('\u0000')
            imageKeys.forEach { it.close() }
            throw error
        }
        key.use { _ ->
            val file = try {
                val kdf = newKdf()
                derive(newPassphrase, kdf).use {
                    KeyFile.create(key.root, key.keyId, kdf, it, key.recovery, key.wallet, after = base,
                        imageKeys = imageKeys)
                }
            } catch (error: Throwable) {
                newPassphrase.fill('\u0000')
                throw error
            } finally {
                imageKeys.forEach { it.close() }
            }
            cloud.exclusive {
                requireBase(base)
                keys.markRecoveryUnconfirmed(file)
                if (!cloud.folderConnected()) {
                    // No OneDrive: nothing there to replace or delete.
                    keys.turnOn(key.root, key.keyId, CachedKeyFile(file.encode(), null, uploaded = false), clock.millis())
                    return@exclusive
                }
                keys.saveRoot(key.root, BackupKeyStore.NEXT_ROOT)
                keys.saveProgress(KeyProgress(KeyOperation.ROTATE_WRITE, file.encode(), keys.cache()?.eTag,
                    keyId = key.keyId.hex))
                afterStep("rotate-local")
                tryNow { folder()?.let { rotate(it, interactive = true, inRun = false) } }
            }
            backUpForRotation()
            return key.shown()
        }
    }

    override suspend fun unlock(secret: BackupUnlock) {
        if (keys.enabled && keys.root()?.also { it.close() } == null) {
            // Only a copy that is gone for good is replaced; one that could not be read just now is left alone.
            if (!keys.rootLost()) { secret.clear(); fail(EncryptionError.KEY_STORE_UNAVAILABLE) }
            // This device's copy is lost: the cached key file still holds the locks.
            val file = keys.cache()?.parsed() ?: run { secret.clear(); fail(EncryptionError.KEY_FILE_INVALID) }
            open(file, secret).use { opened -> cloud.exclusive { keys.resetRoot(opened.root) } }
            cloud.keyPauseResolved()
            return
        }
        // The folder is encrypted with a key this device lacks: join it.
        val remote = clearingOnFailure(secret) { cloud.exclusive { network { read(requireFolder()) } } }
            ?: run { secret.clear(); fail(EncryptionError.STATE_CHANGED) }
        val file = remote.file ?: run { secret.clear(); fail(EncryptionError.KEY_FILE_INVALID) }
        if (file.status != KeyFileStatus.ACTIVE || (keys.enabled && keys.keyId == file.keyId)) {
            secret.clear(); fail(EncryptionError.STATE_CHANGED)
        }
        if (KeyDecisions.isOlder(file, keys.lastTaken())) { secret.clear(); fail(EncryptionError.KEY_FILE_INVALID) }
        open(file, secret).use { opened ->
            cloud.exclusive {
                keys.turnOn(opened.root, file.keyId, CachedKeyFile(remote.blob.bytes, remote.blob.eTag, uploaded = true),
                    clock.millis())
            }
        }
        cloud.keyPauseResolved()
    }

    override suspend fun reuploadKeyFile() {
        cloud.exclusive {
            val cache = keys.cache()?.takeIf { keys.enabled } ?: fail(EncryptionError.STATE_CHANGED)
            val folder = requireFolder()
            network {
                val remote = read(folder)
                if (remote != null) {
                    if (!remote.blob.bytes.contentEquals(cache.bytes)) fail(EncryptionError.CHANGED_ELSEWHERE)
                    keys.saveCache(CachedKeyFile(cache.bytes, remote.blob.eTag, uploaded = true))
                } else {
                    val eTag = try { folder.create(cache.bytes) } catch (_: KeyFileExists) {
                        fail(EncryptionError.CHANGED_ELSEWHERE)
                    }
                    keys.saveCache(CachedKeyFile(cache.bytes, eTag, uploaded = true))
                }
            }
        }
        cloud.keyPauseResolved()
    }

    override suspend fun resumePending() {
        resume(schedule = true)
    }

    override fun observeSensitiveSync(): Flow<SensitiveSync> = keys.summary.map { it.sensitiveSync }.distinctUntilChanged()

    // Not under keys.changes: a backup run holds that for its whole upload, and it reads the switches only at its
    // start.
    override suspend fun setSensitiveSync(sync: SensitiveSync) = withContext(Dispatchers.IO) {
        if (!keys.setSensitiveSync(sync)) throw EncryptionException(EncryptionError.STATE_CHANGED)
    }

    /**
     * Takes the unfinished steps on. True when one is still waiting because OneDrive could not be reached; with
     * [schedule], background work is then asked for (background work itself passes false and is tried again instead).
     */
    private suspend fun resume(schedule: Boolean): Boolean {
        val waiting = cloud.exclusive {
            val folder = runCatching { folder() }.getOrNull()
            if (folder == null) waitingForOneDrive().also { if (it && schedule) cloud.syncKeysLater() }
            else tryNow(schedule) { resumeIn(folder, interactive = false, inRun = false) }
        }
        backUpForRotation()
        return waiting
    }

    /** A change saved here, or the key file of turning on, still has to reach the connected folder. */
    private suspend fun waitingForOneDrive(): Boolean =
        (keys.progress()?.operation in ONEDRIVE_STEPS || keys.cache()?.let { keys.enabled && !it.uploaded } == true) &&
            cloud.folderConnected()

    /** A new root key waits for its first checked backup before the old backups go; ask for that backup now. */
    private suspend fun backUpForRotation() {
        if (keys.progress()?.operation != KeyOperation.ROTATE_BACKUP) return
        try {
            cloud.manualBackup()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // The next run, manual or scheduled, does the same.
        }
    }

    // --- Steps in OneDrive. Each is safe to repeat; the caller holds the run lock. ---

    /** One step of the unfinished change, if any. [interactive] callers learn of a conflict; others drop it quietly. */
    private suspend fun resumeIn(folder: CloudBackupCoordinator.KeyFolder, interactive: Boolean, inRun: Boolean) {
        when (keys.progress()?.operation) {
            null -> pushLocalChange(folder)
            KeyOperation.CHANGE -> pushChange(folder, interactive)
            KeyOperation.DISABLE -> pushDisable(folder, interactive)
            KeyOperation.ROTATE_WRITE, KeyOperation.ROTATE_BACKUP, KeyOperation.ROTATE_DELETE ->
                rotate(folder, interactive, inRun)
            // Settled around restores, before key changes and at app start.
            KeyOperation.ADOPT, KeyOperation.SWITCH -> Unit
        }
    }

    /** The first upload of this device's key file. One already there is left to the decision table. */
    private suspend fun createOwn(folder: CloudBackupCoordinator.KeyFolder) {
        val cache = keys.cache() ?: return
        val eTag = try { folder.create(cache.bytes) } catch (_: KeyFileExists) { return }
        keys.saveCache(CachedKeyFile(cache.bytes, eTag, uploaded = true))
    }

    /**
     * This device's key file has not reached the folder connected now: uploads it to an empty folder, or writes it
     * over the file it was made from while the folder still holds that one ([CachedKeyFile.base]; without a known base,
     * an earlier revision of the same key, signed by it). That covers changes made while no folder was connected, a
     * new key made then included: the old key's backups go once a backup with the new key is checked.
     *
     * Any other file of the same key, signed by it, is another device's change made meanwhile (turning encryption off
     * included), and it wins: it is taken over at once, and a change made here is lost, so the user is told. Anything
     * else is left to the decision table, and the change here can no longer go up there. Network failures are thrown.
     */
    private suspend fun pushLocalChange(folder: CloudBackupCoordinator.KeyFolder) {
        val cache = keys.cache()?.takeIf { keys.enabled && !it.uploaded } ?: return
        val local = cache.parsed() ?: return
        val remote = read(folder) ?: return createOwn(folder)
        val file = remote.file ?: return
        if (file.sameAs(local)) {
            keys.saveCache(CachedKeyFile(cache.bytes, remote.blob.eTag, uploaded = true))
            return
        }
        val base = cache.base
        // Only over an active file: one turned off since was changed by another device, even at the same revision.
        val madeFrom = file.status == KeyFileStatus.ACTIVE && if (base != null) base.matches(file)
            else file.keyId == local.keyId && file.revision < local.revision && signedHere(file)
        if (!madeFrom) {
            // An old file put back, another key's file or an unsigned one: the decision table pauses on it.
            if (KeyDecisions.isOlder(file, keys.lastTaken()) || file.keyId != local.keyId || !signedHere(file)) return
            if (cache.changedHere) keys.markChangeDropped()
            keys.saveCache(CachedKeyFile(remote.blob.bytes, remote.blob.eTag, uploaded = true))
            return
        }
        val eTag = try { folder.replace(cache.bytes, remote.blob.eTag) } catch (_: KeyFileChanged) { return }
        keys.saveCache(CachedKeyFile(cache.bytes, eTag, uploaded = true))
        if (file.keyId != local.keyId) {
            keys.saveProgress(KeyProgress(KeyOperation.ROTATE_BACKUP, keyId = local.keyId.hex))
        }
    }

    /** [file]'s image keys, every generation, opened with its root key [root]; the caller closes them. */
    private fun openImageKeys(file: KeyFile, root: RootKey): List<ImageKey> {
        val opened = mutableListOf<ImageKey>()
        try {
            file.imageKeyIds.forEach { id -> opened += checkNotNull(file.openImageKey(root, id)) }
        } catch (error: Throwable) {
            opened.forEach { it.close() }
            throw error
        }
        return opened
    }

    private fun signedHere(file: KeyFile): Boolean = keys.root()?.use { file.verify(it) } == true

    /**
     * Gives a key file made before pictures were encrypted its first image key and writes it to the folder, as a
     * quiet CHANGE: only with no other change waiting and this device's active file the one in the folder. When another
     * device changed the file first, the change is dropped without a notice; the next backup run takes that file and
     * adds an image key again if it still has none. A failure to reach OneDrive leaves the change for the next run.
     */
    private suspend fun addImageKey(folder: CloudBackupCoordinator.KeyFolder) {
        if (!keys.enabled || keys.progress() != null) return
        val cache = keys.cache()?.takeIf { it.uploaded } ?: return
        val file = cache.parsed()?.takeIf {
            it.keyId == keys.keyId && it.status == KeyFileStatus.ACTIVE && it.currentImageKeyId == null
        } ?: return
        val updated = keys.root()?.use { root -> if (file.verify(root)) file.withNewImageKey(root) else null } ?: return
        keys.saveProgress(KeyProgress(KeyOperation.CHANGE, updated.encode(), cache.eTag, quiet = true))
        afterStep("image-key-local")
        pushChange(folder, interactive = false)
    }

    /**
     * Writes the waiting file of a CHANGE, then makes it this device's. Written only over the version the change was
     * made against, or the file this device last had; otherwise another device changed it first and the change is
     * dropped.
     */
    private suspend fun pushChange(folder: CloudBackupCoordinator.KeyFolder, interactive: Boolean) {
        val progress = keys.progress()?.takeIf { it.operation == KeyOperation.CHANGE } ?: return
        val target = progress.file ?: return drop(interactive)
        val remote = read(folder)
        if (remote != null && remote.blob.bytes.contentEquals(target)) return finishChange(target, remote.blob.eTag)
        if (remote != null && !unchanged(remote.blob, progress)) return drop(interactive)
        val eTag = try {
            if (remote == null) folder.create(target) else folder.replace(target, remote.blob.eTag)
        } catch (_: KeyFileExists) {
            return drop(interactive)
        } catch (_: KeyFileChanged) {
            return drop(interactive)
        }
        afterStep("change-written")
        finishChange(target, eTag)
    }

    private fun finishChange(target: ByteArray, eTag: String) {
        keys.saveCache(CachedKeyFile(target, eTag, uploaded = true))
        keys.saveProgress(null)
    }

    /** Writes the turned-off file, then forgets the key here. A file already gone needs no turning off. */
    private suspend fun pushDisable(folder: CloudBackupCoordinator.KeyFolder, interactive: Boolean) {
        val progress = keys.progress()?.takeIf { it.operation == KeyOperation.DISABLE } ?: return
        val target = progress.file ?: return drop(interactive)
        retiring().use { retired ->
            val remote = read(folder)
            // Another key's file, or none: nothing of this device's to turn off there.
            if (remote?.file != null && remote.file.keyId != keys.keyId) return forgetKey(retire = retired.keys)
            if (remote != null && !remote.blob.bytes.contentEquals(target)) {
                if (!unchanged(remote.blob, progress)) return drop(interactive)
                try { folder.replace(target, remote.blob.eTag) } catch (_: KeyFileChanged) { return drop(interactive) }
                afterStep("disable-written")
            }
            // This device wrote the turned-off file, so it keeps backing up in the clear into this folder.
            forgetKey(acknowledgedDisabled = target.takeIf { remote != null }, retire = retired.keys)
        }
    }

    /**
     * Turns encryption off here ([BackupKeyStore.clear]). Fails with [EncryptionError.KEY_STORE_UNAVAILABLE] when that
     * cannot be done just now, as while the image keys it keeps cannot be read; the step is tried again later.
     */
    private fun forgetKey(acknowledgedDisabled: ByteArray? = null, retire: List<ImageKey> = emptyList()) = try {
        keys.clear(acknowledgedDisabled, retire)
    } catch (error: CancellationException) {
        throw error
    } catch (_: Exception) {
        fail(EncryptionError.KEY_STORE_UNAVAILABLE)
    }

    /** Image keys opened for [BackupKeyStore.clear] to keep; closed after it. */
    private class Retiring(val keys: List<ImageKey>) : Closeable {
        override fun close() = keys.forEach { it.close() }
    }

    /**
     * The image keys of this device's key file, opened to be kept while encryption goes off: pictures encrypted with
     * them go back to the plain pool after that, and this device is the one that moves them. Fails with
     * [EncryptionError.KEY_STORE_UNAVAILABLE] while the root key cannot be read just now, so the step waits instead of
     * losing them; none when the root key is lost for good or the file has none.
     */
    private fun retiring(): Retiring {
        val file = keys.cache()?.parsed()?.takeIf { it.imageKeyIds.isNotEmpty() } ?: return Retiring(emptyList())
        val root = keys.root() ?: run {
            if (keys.rootLost()) return Retiring(emptyList())
            fail(EncryptionError.KEY_STORE_UNAVAILABLE)
        }
        return root.use { Retiring(if (file.verify(it)) openImageKeys(file, it) else emptyList()) }
    }

    /**
     * Replacing the root key: write the new key file, switch this device to the new key, wait for a checked backup
     * with it, then delete the backups of the old key. Until that backup is checked, no old backup is deleted.
     */
    private suspend fun rotate(folder: CloudBackupCoordinator.KeyFolder, interactive: Boolean, inRun: Boolean) {
        val progress = keys.progress() ?: return
        val newId = progress.keyId ?: return drop(interactive)
        when (progress.operation) {
            KeyOperation.ROTATE_WRITE -> {
                val target = progress.file ?: return drop(interactive)
                val remote = read(folder)
                val eTag = if (remote != null && remote.blob.bytes.contentEquals(target)) remote.blob.eTag else {
                    if (remote != null && !unchanged(remote.blob, progress)) return drop(interactive)
                    try {
                        if (remote == null) folder.create(target) else folder.replace(target, remote.blob.eTag)
                    } catch (_: KeyFileExists) {
                        return drop(interactive)
                    } catch (_: KeyFileChanged) {
                        return drop(interactive)
                    }
                }
                afterStep("rotate-written")
                // Repeatable: the new key stays in its slot until the end. The folder holds the new file now, so a key
                // that could not be read just now is tried again later rather than given up.
                val root = keys.root(BackupKeyStore.NEXT_ROOT) ?: run {
                    if (keys.hasRoot(BackupKeyStore.NEXT_ROOT) && !keys.rootLost(BackupKeyStore.NEXT_ROOT)) {
                        fail(EncryptionError.KEY_STORE_UNAVAILABLE)
                    }
                    return drop(interactive)
                }
                root.use { keys.saveRoot(it) }
                keys.saveCache(CachedKeyFile(target, eTag, uploaded = true))
                keys.switchKey(KeyId.parse(newId), clock.millis())
                keys.saveProgress(KeyProgress(KeyOperation.ROTATE_BACKUP, keyId = newId))
                afterStep("rotate-switched")
                rotate(folder, interactive, inRun)
            }
            KeyOperation.ROTATE_BACKUP -> {
                if (!stillFolderKey(folder, newId)) return endRotation()
                // Before a run decides, its own backup is still to come.
                if (!folder.checkedHere(newId)) return
                keys.saveProgress(KeyProgress(KeyOperation.ROTATE_DELETE, keyId = newId))
                afterStep("rotate-backed-up")
                rotate(folder, interactive, inRun)
            }
            KeyOperation.ROTATE_DELETE -> {
                if (!stillFolderKey(folder, newId)) return endRotation()
                folder.trash(folder.backups().filter {
                    it.properties["encryption"] == "v1" && it.properties["keyId"] != newId
                })
                afterStep("rotate-deleted")
                endRotation()
            }
            else -> Unit
        }
    }

    /**
     * Whether the folder's key file is still the active one of root key [keyId]. Once another device replaced or turned
     * it off, the backups there are not this rotation's to delete: they may be the only ones of the newer key.
     */
    private suspend fun stillFolderKey(folder: CloudBackupCoordinator.KeyFolder, keyId: String): Boolean =
        read(folder)?.file?.let { it.keyId.hex == keyId && it.status == KeyFileStatus.ACTIVE } == true

    /**
     * The folder's file is the one the change was made against: its version then, or the very file this device
     * cached, which a change is always made from (the cache stays as it was until the change is written).
     */
    private fun unchanged(remote: RemoteKeyFileBlob, progress: KeyProgress): Boolean {
        if (progress.baseETag != null && remote.eTag == progress.baseETag) return true
        return keys.cache()?.bytes?.contentEquals(remote.bytes) == true
    }

    /**
     * Another device changed the key file first: this change is dropped, and the decision table takes over. The user
     * is told now when here, and otherwise by a notice that stays until read: the change was reported done.
     */
    private fun drop(interactive: Boolean) {
        val progress = keys.progress()
        if (progress?.operation == KeyOperation.ROTATE_WRITE) keys.deleteRoot(BackupKeyStore.NEXT_ROOT)
        keys.saveProgress(null)
        // The app's own change was never reported to the user, so neither is its loss.
        if (progress?.quiet == true) return
        if (interactive) fail(EncryptionError.CHANGED_ELSEWHERE)
        keys.markChangeDropped()
    }

    // --- Helpers ---

    /** Runs [block]; when it fails, [secret] is cleared before the failure goes on. */
    private inline fun <T> clearingOnFailure(secret: BackupUnlock, block: () -> T): T = try {
        block()
    } catch (error: Throwable) {
        secret.clear()
        throw error
    }

    private class Remote(val blob: RemoteKeyFileBlob, val file: KeyFile?)

    private suspend fun read(folder: CloudBackupCoordinator.KeyFolder): Remote? =
        folder.read()?.let { Remote(it, runCatching { KeyFile.parse(it.bytes) }.getOrNull()) }

    private suspend fun folder(): CloudBackupCoordinator.KeyFolder? = network { cloud.keyFolder() }

    private suspend fun requireFolder() = folder() ?: fail(EncryptionError.NETWORK)

    /** OneDrive could not be reached or refused: [EncryptionError.NETWORK]. */
    private inline fun <T> network(block: () -> T): T = try {
        block()
    } catch (error: DriveRequestException) {
        throw EncryptionException(EncryptionError.NETWORK, cause = error)
    } catch (error: IOException) {
        throw EncryptionException(EncryptionError.NETWORK, cause = error)
    } catch (error: CloudBackupException) {
        throw EncryptionException(EncryptionError.NETWORK, cause = error)
    }

    /**
     * The OneDrive step now; when OneDrive cannot be reached (offline, or a request fails) it stays recorded for
     * [resumePending], which background work runs once the network is there ([schedule] asks for it). True when a
     * step is left waiting for that. A step OneDrive was reached for and that is still left (a file the decision
     * table settles in the next backup run) is not waiting: trying again in the background would change nothing.
     */
    private suspend inline fun tryNow(schedule: Boolean = true, block: () -> Unit): Boolean {
        val reached = try {
            block()
            cloud.online()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: EncryptionException) {
            if (error.error != EncryptionError.NETWORK) throw error
            false
        } catch (error: Exception) {
            if (error !is DriveRequestException && error !is IOException && error !is CloudBackupException) throw error
            false
        }
        val waiting = !reached && waitingForOneDrive()
        if (waiting && schedule) cloud.syncKeysLater()
        return waiting
    }

    /** Turning on that lost to another device's change in OneDrive leaves this device as it was. */
    private inline fun undoOnConflict(block: () -> Unit) {
        try {
            block()
        } catch (error: EncryptionException) {
            if (error.error == EncryptionError.CHANGED_ELSEWHERE) keys.clear()
            throw error
        }
    }

    /**
     * The checks every change of a turned-on key starts with: on, and no earlier change still on its way (one more
     * try first), then the folder's newer passphrase or recovery key taken up. Returns what the change builds on.
     * Clears [secrets] when it fails.
     *
     * A rotation's cleanup ([KeyOperation.cleanup]) is given up when no folder is connected, as there is nothing to
     * clean then; with [overCleanup] (turning encryption off) it never holds the change up, since turning off ends it.
     */
    private suspend fun startChange(vararg secrets: CharArray, overCleanup: Boolean = false): Base {
        try {
            settleWaitingKey()
            if (!keys.enabled) fail(EncryptionError.STATE_CHANGED)
            if (pendingChange(overCleanup)) resumePending()
            // The app's own image key change gives way to the user's instead of holding it up while OneDrive cannot
            // be reached: the change builds on the folder's file, and a later backup run adds the image key again.
            if (keys.progress()?.quiet == true) {
                cloud.exclusive { if (keys.progress()?.quiet == true) keys.saveProgress(null) }
            }
            if (keys.progress()?.operation?.cleanup == true && !cloud.folderConnected()) {
                cloud.exclusive { if (keys.progress()?.operation?.cleanup == true) endRotation() }
            }
            if (pendingChange(overCleanup)) fail(EncryptionError.SYNCING)
            pushUnpushed()
            val checked = followFolder()
            return Base(keys.cache()?.parsed() ?: fail(EncryptionError.KEY_FILE_INVALID), checked)
        } catch (error: Throwable) {
            secrets.forEach { it.fill('\u0000') }
            throw error
        }
    }

    /**
     * The key file a change builds on. [checked] is false when a folder is connected but its key file could not be
     * read just now: the copy here may then be older than the folder's.
     */
    private data class Base(val file: KeyFile, val checked: Boolean)

    /**
     * Takes up another device's newer passphrase or recovery key before a change builds on the copy here. Returns
     * whether the copy here is known to be current: true with no folder connected, as it is the only one then.
     */
    private suspend fun followFolder(): Boolean {
        if (!cloud.folderConnected()) return true
        return try {
            cloud.exclusive { cloud.followKeyFile() }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            false
        }
    }

    /**
     * A key switch cut short, or a key a committed restore brought, is applied first: a change saved now would take
     * its progress's place and lose it. One that cannot be applied yet is left waiting, and [requireNoWaitingKey]
     * holds the change up.
     */
    private suspend fun settleWaitingKey() {
        if (keys.progress()?.operation.let { it != KeyOperation.ADOPT && it != KeyOperation.SWITCH }) return
        try {
            cloud.exclusive { cloud.settleKeys(dropUncommitted = false) }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
        }
    }

    /**
     * A change made here while no folder was connected goes up before the next one, which then builds on what the
     * folder holds: made on the old file, the next change would read the folder's file as another device's. Only a
     * push that could not be tried holds the change up; one the folder can no longer take is the decision table's.
     */
    private suspend fun pushUnpushed() {
        if (keys.cache()?.let { it.changedHere && !it.uploaded } != true || !cloud.folderConnected()) return
        try {
            cloud.exclusive { folder()?.let { pushLocalChange(it) } }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            fail(EncryptionError.SYNCING)
        }
    }

    private fun pendingChange(overCleanup: Boolean = false): Boolean {
        val operation = keys.progress()?.operation ?: return false
        return !(overCleanup && operation.cleanup)
    }

    /** The rotation is done, or its cleanup given up: the old key's slot and the progress go. */
    private fun endRotation() {
        keys.deleteRoot(BackupKeyStore.NEXT_ROOT)
        keys.saveProgress(null)
    }

    /** A backup run may have taken over new locks since [base] was read. */
    private fun requireBase(base: KeyFile) {
        requireNoWaitingKey()
        if (!keys.enabled || keys.cache()?.parsed()?.sameAs(base) != true) fail(EncryptionError.CHANGED_ELSEWHERE)
    }

    /**
     * Under the run lock, before a change is saved: a key a restore staged after the change was checked, or a key
     * switch left waiting, would lose its progress and key to it.
     */
    private fun requireNoWaitingKey() {
        if (keys.progress()?.operation.let { it == KeyOperation.ADOPT || it == KeyOperation.SWITCH }) {
            fail(EncryptionError.SYNCING)
        }
    }

    /** A CHANGE to [updated]: saved here, then written to OneDrive; with no folder connected, only here. */
    /** [newRecoveryKey]: [updated] holds a recovery key the user has yet to confirm having saved. */
    private suspend fun applyChange(base: KeyFile, updated: KeyFile, newRecoveryKey: Boolean = false) {
        cloud.exclusive {
            requireBase(base)
            if (newRecoveryKey) keys.markRecoveryUnconfirmed(updated)
            if (!cloud.folderConnected()) {
                keys.saveCache(CachedKeyFile(updated.encode(), null, uploaded = false))
                return@exclusive
            }
            keys.saveProgress(KeyProgress(KeyOperation.CHANGE, updated.encode(), keys.cache()?.eTag))
            afterStep("change-local")
            tryNow { folder()?.let { pushChange(it, interactive = true) } }
        }
    }

    private suspend fun relock(base: KeyFile, opened: Opened, newPassphrase: CharArray): KeyFile {
        val kdf = newKdf()
        return derive(newPassphrase, kdf).use { base.withPassphrase(it, kdf, opened.root, opened.wallet) }
    }

    private fun requireStrong(passphrase: CharArray, vararg others: CharArray) {
        val issue = checkPassphrase(passphrase) ?: return
        passphrase.fill('\u0000')
        others.forEach { it.fill('\u0000') }
        throw EncryptionException(EncryptionError.WEAK_PASSPHRASE, issue)
    }

    private suspend fun derive(passphrase: CharArray, kdf: KdfParams): PassphraseKey = withContext(Dispatchers.Default) {
        try {
            Passphrase.derive(passphrase, kdf)
        } catch (error: KdfMemoryException) {
            throw EncryptionException(EncryptionError.NOT_ENOUGH_MEMORY, cause = error)
        } finally {
            passphrase.fill('\u0000')
        }
    }

    /**
     * The root key and card key pair [file] locks, opened with [secret]; the secret is derived once and cleared.
     *
     * A secret that does not open a file not [checked] against the folder is refused as [EncryptionError.NETWORK],
     * not as wrong: it may be another device's new passphrase or recovery key, which the folder's file takes.
     */
    private suspend fun open(file: KeyFile, secret: BackupUnlock,
        checked: Boolean = true): Opened = withContext(Dispatchers.Default) {
        try {
            when (secret) {
                is BackupUnlock.Passphrase -> Passphrase.derive(secret.chars, file.kdf).use { openWith(file, it) }
                is BackupUnlock.RecoveryKey -> (RecoveryKey.parse(CharBuffer.wrap(secret.chars))
                    ?: fail(EncryptionError.INVALID_RECOVERY_KEY)).use { openWith(file, it) }
            }
        } catch (error: WrongSecretException) {
            throw EncryptionException(if (checked) EncryptionError.WRONG_SECRET else EncryptionError.NETWORK,
                cause = error)
        } catch (error: KdfMemoryException) {
            throw EncryptionException(EncryptionError.NOT_ENOUGH_MEMORY, cause = error)
        } finally {
            secret.clear()
        }
    }

    private fun openWith(file: KeyFile, secret: WrappingSecret): Opened {
        val root = file.openRoot(secret)
        if (!file.verify(root)) {
            root.close()
            fail(EncryptionError.KEY_FILE_INVALID)
        }
        val wallet = try {
            WalletKeyPair.open(file, secret)
        } catch (error: Exception) {
            root.close()
            throw EncryptionException(EncryptionError.KEY_FILE_INVALID, cause = error)
        }
        return Opened(root, wallet)
    }

    private class Opened(val root: RootKey, val wallet: WalletKeyPair) : Closeable {
        override fun close() {
            root.close()
            wallet.close()
        }
    }

    /** A new root key with everything that goes with it, for turning on and for replacing the key. */
    private class NewKey(val root: RootKey, val keyId: KeyId, val recovery: RecoveryKey, val wallet: WalletKeyPair) :
        Closeable {
        fun shown() = NewRecoveryKey(recovery.groups(), RecoveryKey.randomGroups())
        override fun close() {
            root.close()
            recovery.close()
            wallet.close()
        }

        companion object {
            fun generate() = NewKey(RootKey.generate(), KeyId.generate(), RecoveryKey.generate(), WalletKeyPair.generate())
        }
    }

    private fun BackupUnlock.clear() = when (this) {
        is BackupUnlock.Passphrase -> chars.fill('\u0000')
        is BackupUnlock.RecoveryKey -> chars.fill('\u0000')
    }

    private fun fail(error: EncryptionError): Nothing = throw EncryptionException(error)

    private companion object {
        /** Operations with a step left in OneDrive; ADOPT and SWITCH are settled on this device. */
        val ONEDRIVE_STEPS = setOf(KeyOperation.CHANGE, KeyOperation.DISABLE, KeyOperation.ROTATE_WRITE,
            KeyOperation.ROTATE_BACKUP, KeyOperation.ROTATE_DELETE)
    }
}

/** The service for the real data's key store. */
fun createBackupEncryptionService(keys: BackupKeyStore, cloud: CloudBackupCoordinator): BackupEncryptionService =
    RoomBackupEncryptionService(keys, cloud)
