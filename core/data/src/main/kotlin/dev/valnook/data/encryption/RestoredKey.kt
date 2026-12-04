package dev.valnook.data.encryption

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
            val fromBytes = RootKey.fromBytes(root.copyBytes())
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

    /** Before the commit: the key waits in [BackupKeyStore.NEXT_ROOT]. */
    fun stage(keys: BackupKeyStore, key: RestoredKey, lastRestoreId: String?) {
        keys.saveRoot(key.root, BackupKeyStore.NEXT_ROOT)
        keys.saveProgress(KeyProgress(KeyOperation.ADOPT, file = key.file.encode(), keyId = key.file.keyId.hex,
            restoreMarker = lastRestoreId))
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
            val root = keys.root(BackupKeyStore.NEXT_ROOT)
            if (file != null && root != null) {
                // Replaces everything this device had, the waiting slot and this progress included.
                root.use { keys.turnOn(it, file.keyId, CachedKeyFile(file.encode(), null, uploaded = true), atMs) }
                return
            }
            root?.close()
        }
        keys.deleteRoot(BackupKeyStore.NEXT_ROOT)
        keys.saveProgress(null)
    }
}
