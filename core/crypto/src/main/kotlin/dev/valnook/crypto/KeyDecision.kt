package dev.valnook.crypto

/**
 * What this device holds for backup encryption, read from its own storage.
 *
 * @property enabled whether encryption is on here. Read from plain preferences, so it stays true when the keystore copy
 *   of the root key is lost.
 * @property keyId the id of this device's root key; set when [enabled].
 * @property root this device's root key; null when [enabled] but the keystore copy cannot be read.
 * @property cached the key file this device last wrote or adopted; null before the first one exists.
 * @property uploaded whether [cached] has reached the cloud once. A missing cloud file is only re-uploaded on its own
 *   before that; afterwards a missing file means someone deleted it, and the user decides.
 * @property disabling this device is turning encryption off and may already have written the disabled file.
 * @property rotatingTo this device is replacing its root key with the one of this id and may already have written its
 *   key file.
 */
class LocalKeyState(
    val enabled: Boolean,
    val keyId: KeyId? = null,
    val root: RootKey? = null,
    val cached: KeyFile? = null,
    val uploaded: Boolean = false,
    val disabling: Boolean = false,
    val rotatingTo: KeyId? = null,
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

    /** The cloud shows this device's own unfinished turn-off or rotation: finish it instead of backing up. */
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
 * content that does not pass the signature check can only make the device pause. It never turns encryption off, never
 * replaces the root key and never deletes the device's key.
 */
object KeyDecisions {

    /** Before each backup run, after unfinished operations had their chance to move on. */
    fun decide(local: LocalKeyState, remote: RemoteKeyFile): KeyDecision {
        if (!local.enabled) {
            return when (remote) {
                RemoteKeyFile.Absent -> KeyDecision.BackupPlain
                // Not verifiable without the root key, but plain is already this device's state: no downgrade.
                is RemoteKeyFile.Present ->
                    if (remote.file.status == KeyFileStatus.DISABLED) KeyDecision.BackupPlain
                    else KeyDecision.Pause(KeyPauseReason.KEY_REQUIRED)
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

    private fun decidePresent(local: LocalKeyState, root: RootKey, file: KeyFile): KeyDecision {
        if (file.keyId != local.keyId) {
            // The rotation step checks this file against the new root key it holds.
            if (local.rotatingTo != null && file.keyId == local.rotatingTo) return KeyDecision.FinishOwnOperation
            return KeyDecision.Pause(KeyPauseReason.KEY_REQUIRED)
        }
        if (!file.verify(root)) return KeyDecision.Pause(KeyPauseReason.TAMPERED)
        if (local.disabling) return KeyDecision.FinishOwnOperation
        if (file.status == KeyFileStatus.DISABLED) return KeyDecision.Pause(KeyPauseReason.DISABLED_ELSEWHERE)
        val cached = local.cached
        return if (cached != null && cached.sameAs(file)) KeyDecision.BackupEncrypted else KeyDecision.Adopt(file)
    }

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
