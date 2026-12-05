package dev.valnook.crypto

/**
 * What this device holds for backup encryption, read from its own storage.
 *
 * @property enabled whether encryption is on here. Read from plain preferences, so it stays true when the keystore copy
 *   of the root key is lost.
 * @property keyId the id of this device's root key; set when [enabled].
 * @property root this device's root key; null when [enabled] but the keystore copy cannot be read.
 * @property cached the key file this device last wrote or adopted; null before the first one exists.
 * @property floor the revision of the key file this device last took from or wrote to the folder now connected (for a
 *   change made here that has not gone up, of the file it was made from): a folder file of a lower revision is an old
 *   one put back. Revisions only go up within one folder, so another folder's file is no floor here; null then.
 * @property uploaded whether [cached] has reached the folder now connected. A missing cloud file is only re-uploaded on
 *   its own before that; afterwards a missing file means someone deleted it, and the user decides.
 * @property changing this device changed its key file (locks, status, a new key) and the change may not have reached
 *   the folder yet.
 * @property disabling this device is turning encryption off and may already have written the disabled file.
 * @property rotatingTo this device is replacing its root key with the one of this id and may already have written its
 *   key file.
 * @property acknowledgedDisabled when encryption is off: the turned-off key file this device wrote, or checked with
 *   the root key or a secret, or the user accepted. Only that exact file lets an off device back up in the clear.
 */
class LocalKeyState(
    val enabled: Boolean,
    val keyId: KeyId? = null,
    val root: RootKey? = null,
    val cached: KeyFile? = null,
    val floor: Long? = cached?.revision,
    val uploaded: Boolean = false,
    val changing: Boolean = false,
    val disabling: Boolean = false,
    val rotatingTo: KeyId? = null,
    val acknowledgedDisabled: KeyFile? = null,
) {
    companion object {
        val OFF = LocalKeyState(enabled = false)
    }
}

/** The key file found in the cloud backup directory, before any trust. */
sealed interface RemoteKeyFile {
    data object Absent : RemoteKeyFile

    /** There is a file but [KeyFile.parse] rejected it. */
    data object Unreadable : RemoteKeyFile

    class Present(val file: KeyFile) : RemoteKeyFile
}

/** Why cloud backups wait for the user. */
enum class KeyPauseReason {
    /** The directory is encrypted with a root key this device does not hold: the user enters its passphrase. */
    KEY_REQUIRED,

    /** Another device turned encryption off: the user chooses to follow or to keep encrypting. */
    DISABLED_ELSEWHERE,

    /**
     * Encryption is off here and the directory holds a turned-off key file this device cannot check: the user confirms
     * it with the passphrase or recovery key, or chooses to back up in the clear anyway.
     */
    DISABLED_UNCONFIRMED,

    /** The cloud key file is not signed by this device's root key or cannot be read. Never repaired on its own. */
    TAMPERED,

    /** The key file this device uploaded is gone: the user confirms uploading it again. */
    MISSING,

    /** Encryption is on but the keystore copy of the root key cannot be read. */
    KEY_UNAVAILABLE,
}

/** What a backup run does with the key file it found. */
sealed interface KeyDecision {
    /** Encryption is off here and nothing in the cloud asks otherwise: back up as a plain archive. */
    data object BackupPlain : KeyDecision

    /** The cloud file matches this device: back up encrypted. */
    data object BackupEncrypted : KeyDecision

    /** This device's key file never reached the cloud: upload it, then back up encrypted. */
    data object UploadFirst : KeyDecision

    /** Same root key, signed, new locks (another device changed a secret): cache [file], then back up encrypted. */
    class Adopt(val file: KeyFile) : KeyDecision

    /**
     * This device's own unfinished change (new locks, turning off, rotation) decides what the cloud file means: the
     * change step settles it first, then the run is tried again. Nothing is backed up meanwhile.
     */
    data object FinishOwnOperation : KeyDecision

    class Pause(val reason: KeyPauseReason) : KeyDecision
}

/** Which key opens an encrypted backup that is about to be restored. */
sealed interface RestoreKeyDecision {
    /** The backup uses this device's root key; no secret is asked. */
    data object UseLocalKey : RestoreKeyDecision

    /** Ask for the passphrase or recovery key, then do [afterUnlock] with the root key it opens. */
    class NeedSecret(val afterUnlock: AfterUnlock) : RestoreKeyDecision
}

enum class AfterUnlock {
    /** Decrypt only; this device keeps its own key and settings. */
    KEEP_LOCAL,

    /** Keep the opened root key as this device's key once the restore succeeds. */
    SAVE,

    /** This device holds another root key: ask before replacing it, and restore nothing when the user cancels. */
    ASK_OVERWRITE,
}

enum class RestoreSource { CLOUD, LOCAL_FILE }

/**
 * The rules for how a device uses the cloud key file. Pure functions so every row is tested. The overriding rule:
 * content that this device has not checked can only make it pause. It never turns encryption off, never makes an off
 * device upload in the clear into an encrypted directory, never replaces the root key, never takes back older locks
 * and never deletes the device's key.
 */
object KeyDecisions {

    /** Before each backup run, after unfinished operations had their chance to move on. */
    fun decide(local: LocalKeyState, remote: RemoteKeyFile): KeyDecision {
        if (!local.enabled) {
            return when (remote) {
                RemoteKeyFile.Absent -> KeyDecision.BackupPlain
                // An off device cannot check a signature, so only the very file it accepted before counts: anyone
                // able to write to the folder could otherwise turn a paused device into a plain uploader.
                is RemoteKeyFile.Present -> when {
                    isOlder(remote.file, local.acknowledgedDisabled) -> KeyDecision.Pause(KeyPauseReason.TAMPERED)
                    remote.file.status != KeyFileStatus.DISABLED -> KeyDecision.Pause(KeyPauseReason.KEY_REQUIRED)
                    local.acknowledgedDisabled?.sameAs(remote.file) == true -> KeyDecision.BackupPlain
                    else -> KeyDecision.Pause(KeyPauseReason.DISABLED_UNCONFIRMED)
                }
                // Maybe another device's newer file: uploading plain archives into it could be a downgrade.
                RemoteKeyFile.Unreadable -> KeyDecision.Pause(KeyPauseReason.TAMPERED)
            }
        }
        val root = local.root ?: return KeyDecision.Pause(KeyPauseReason.KEY_UNAVAILABLE)
        return when (remote) {
            RemoteKeyFile.Absent ->
                if (local.uploaded) KeyDecision.Pause(KeyPauseReason.MISSING) else KeyDecision.UploadFirst
            RemoteKeyFile.Unreadable -> KeyDecision.Pause(KeyPauseReason.TAMPERED)
            is RemoteKeyFile.Present -> decidePresent(local, root, remote.file)
        }
    }

    /**
     * Whether [remote] ends an off device's acceptance of its turned-off file: the folder now holds a newer or another
     * file of the same age, so the accepted one no longer describes it. The acceptance is then forgotten, and putting
     * the old file back later asks for confirmation again instead of passing as the accepted one. An off device cannot
     * check the newer file, so it does not raise the floor of [isOlder] with it.
     */
    fun supersedesAcknowledged(local: LocalKeyState, remote: RemoteKeyFile): Boolean {
        val acknowledged = local.acknowledgedDisabled ?: return false
        if (local.enabled || remote !is RemoteKeyFile.Present) return false
        return !isOlder(remote.file, acknowledged) && !acknowledged.sameAs(remote.file)
    }

    private fun decidePresent(local: LocalKeyState, root: RootKey, file: KeyFile): KeyDecision {
        // A directory's revisions only go up, across root keys too: a lower one is an old file put back.
        if (isOlder(file, local.floor)) return KeyDecision.Pause(KeyPauseReason.TAMPERED)
        if (file.keyId != local.keyId) {
            // The rotation step checks this file against the new root key it holds.
            if (local.rotatingTo != null && file.keyId == local.rotatingTo) return KeyDecision.FinishOwnOperation
            // Another key's turned-off file (this key was made with no folder connected, say): its passphrase opens
            // nothing worth joining. The user turns encryption off here, or keeps encrypting with this device's key.
            if (file.status == KeyFileStatus.DISABLED) return KeyDecision.Pause(KeyPauseReason.DISABLED_ELSEWHERE)
            return KeyDecision.Pause(KeyPauseReason.KEY_REQUIRED)
        }
        if (!file.verify(root)) return KeyDecision.Pause(KeyPauseReason.TAMPERED)
        if (local.disabling) return KeyDecision.FinishOwnOperation
        if (file.status == KeyFileStatus.DISABLED) return KeyDecision.Pause(KeyPauseReason.DISABLED_ELSEWHERE)
        val cached = local.cached
        if (cached != null && cached.sameAs(file)) return KeyDecision.BackupEncrypted
        // Taking the other file now would make this device's waiting change look like it was made against it, and
        // write it over that file. The change step drops or writes it first. Without a cached file there is nothing
        // of its own to write, and taking the file is the way out.
        if (local.changing && cached != null) return KeyDecision.FinishOwnOperation
        return KeyDecision.Adopt(file)
    }

    /**
     * True when [file] comes before [cached], the key file this device last took. Same revision with other content is
     * not older: only devices holding the root key sign, so that is two of them that changed the file at once, and
     * the signed one in the folder wins like any other change.
     */
    fun isOlder(file: KeyFile, cached: KeyFile?): Boolean = isOlder(file, cached?.revision)

    /** [isOlder] against the revision [floor] of the file last taken; never older without one. */
    fun isOlder(file: KeyFile, floor: Long?): Boolean = floor != null && file.revision < floor

    /** Before restoring an encrypted backup whose header names [archiveKeyId]. */
    fun forRestore(local: LocalKeyState, archiveKeyId: KeyId, source: RestoreSource): RestoreKeyDecision {
        val sameKey = local.enabled && local.keyId == archiveKeyId
        if (sameKey && local.root != null) return RestoreKeyDecision.UseLocalKey
        val after = when {
            source == RestoreSource.LOCAL_FILE -> AfterUnlock.KEEP_LOCAL
            !local.enabled || sameKey -> AfterUnlock.SAVE
            else -> AfterUnlock.ASK_OVERWRITE
        }
        return RestoreKeyDecision.NeedSecret(after)
    }
}
