package dev.valnook.data.encryption

import dev.valnook.crypto.KeyDecisions
import dev.valnook.crypto.KeyFile
import dev.valnook.crypto.KeyFileStatus
import dev.valnook.crypto.RootKey
import java.io.Closeable

/**
 * The root key a cloud restore opened with the passphrase or recovery key, with the folder's key file it was checked
 * against. It becomes this device's key only when the restore commits. [replaces] is true when this device holds
 * another key, which the user confirms before committing.
 */
class RestoredKey internal constructor(val root: RootKey, val file: KeyFile, val replaces: Boolean) : Closeable {
    override fun close() = root.close()

    companion object {
        /**
         * The key to take over, or null when [keyFileBytes] does not vouch for [root]: unreadable, another key, turned
         * off, or not signed by it. Then the restore only decrypts and this device keeps what it has.
         */
        fun checked(root: RootKey, keyFileBytes: ByteArray?, replaces: Boolean): RestoredKey? {
            val file = keyFileBytes?.let { runCatching { KeyFile.parse(it) }.getOrNull() } ?: return null
            val copy = root.copyBytes()
            val fromBytes = try { RootKey.fromBytes(copy) } finally { copy.fill(0) }
            if (file.status != KeyFileStatus.ACTIVE || !file.verify(fromBytes)) {
                fromBytes.close()
                return null
            }
            return RestoredKey(fromBytes, file, replaces)
        }
    }
}

/**
 * Taking over a restored key in two steps around the restore commit, so a kill in between neither loses the key nor
 * applies it to a restore that did not happen. The step is marked with the restore id the database held before the
 * commit: a different id afterwards means the restore committed.
 */
internal object RestoredKeys {

    /**
     * Whether another change of this device's key is still on its way (a new passphrase, turning off, replacing the
     * key). Taking over a restored key then would throw that change away, so the restore waits until it is done.
     */
    fun changePending(keys: BackupKeyStore): Boolean =
        keys.progress()?.let { it.operation != KeyOperation.ADOPT } == true

    /**
     * Before the commit: the key waits in [BackupKeyStore.NEXT_ROOT]. The caller checked [changePending].
     *
     * Nothing waits when [key]'s file is older than the one this device last took from the folder
     * ([KeyDecisions.isOlder]): that is an old file put back, which turning on, joining and confirming a turned-off
     * file refuse too. The restore then only decrypts with the key, and this device keeps its own key and revision.
     */
    fun stage(keys: BackupKeyStore, key: RestoredKey, lastRestoreId: String?) {
        check(!changePending(keys))
        if (KeyDecisions.isOlder(key.file, keys.lastTaken())) return
        keys.saveRoot(key.root, BackupKeyStore.NEXT_ROOT)
        try {
            keys.saveProgress(KeyProgress(KeyOperation.ADOPT, file = key.file.encode(), keyId = key.file.keyId.hex,
                restoreMarker = lastRestoreId))
        } catch (error: Exception) {
            // Without its progress nothing would ever settle or drop the waiting key.
            runCatching { keys.deleteRoot(BackupKeyStore.NEXT_ROOT) }.exceptionOrNull()?.let(error::addSuppressed)
            throw error
        }
    }

    /**
     * Applies a waiting key when a restore committed since [stage], judged by [lastRestoreId] now. A key whose restore
     * did not commit is dropped only when [dropUncommitted]: at app start, when no restore can be under way.
     */
    fun settle(keys: BackupKeyStore, lastRestoreId: String?, atMs: Long, dropUncommitted: Boolean) {
        val progress = keys.progress()?.takeIf { it.operation == KeyOperation.ADOPT } ?: return
        if (lastRestoreId == progress.restoreMarker) {
            if (!dropUncommitted) return
        } else {
            val file = progress.file?.let { runCatching { KeyFile.parse(it) }.getOrNull() }
            // Checked again as in [stage]: this device may have taken a newer file from the folder since. Such a key
            // is dropped, never taken over.
            val older = file != null && KeyDecisions.isOlder(file, keys.lastTaken())
            val root = if (older) null else keys.root(BackupKeyStore.NEXT_ROOT)
            if (file != null && root != null) {
                // Replaces everything this device had, the waiting slot and this progress included.
                root.use { keys.turnOn(it, file.keyId, CachedKeyFile(file.encode(), null, uploaded = true), atMs) }
                return
            }
            root?.close()
            // A key that could not be read just now is applied by a later call; only one that is gone is dropped.
            if (file != null && !older && keys.hasRoot(BackupKeyStore.NEXT_ROOT) &&
                !keys.rootLost(BackupKeyStore.NEXT_ROOT)) return
        }
        keys.deleteRoot(BackupKeyStore.NEXT_ROOT)
        keys.saveProgress(null)
    }
}
