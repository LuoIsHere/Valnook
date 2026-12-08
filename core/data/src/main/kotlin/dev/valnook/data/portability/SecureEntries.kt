package dev.valnook.data.portability

import dev.valnook.crypto.AiKeyBlock
import dev.valnook.crypto.CorruptedDataException
import dev.valnook.crypto.IncompatibleFormatException
import dev.valnook.crypto.KeyId
import dev.valnook.crypto.WalletCopy
import dev.valnook.data.encryption.ArchiveKey
import dev.valnook.domain.portability.PortabilityErrorCode
import dev.valnook.domain.portability.PortabilityException
import java.io.File

/**
 * What an encrypted backup carries besides the data when the user chose to: the passphrase copies of card backs and
 * the AI service key. Both are encrypted before they enter the archive, the copies to the wallet public key and the
 * key with the root key, and the archive is encrypted as a whole on top. A plain archive never holds them.
 *
 * Every part belongs to the root key the archive is encrypted with ([belongsTo]): a copy sealed to another key file's
 * wallet key, or a block sealed with another root key, would not open with what that backup's secrets unlock.
 */
class SecureEntries(val walletCopies: List<WalletCopy>, val aiKey: AiKeyBlock?) {
    val isEmpty: Boolean get() = walletCopies.isEmpty() && aiKey == null

    /** Whether every part belongs to the root key [keyId]. */
    fun belongsTo(keyId: KeyId): Boolean = walletCopies.all { it.keyId == keyId } && (aiKey?.keyId ?: keyId) == keyId

    /** Writes the parts there are into [root] at their archive paths, and returns those paths. */
    internal fun write(root: File): List<String> = buildList {
        if (walletCopies.isNotEmpty()) {
            write(root, BackupContract.WALLET_COPIES_PATH, WalletCopy.encodeList(walletCopies))
            add(BackupContract.WALLET_COPIES_PATH)
        }
        aiKey?.let {
            write(root, BackupContract.AI_KEY_PATH, it.encode())
            add(BackupContract.AI_KEY_PATH)
        }
    }

    private fun write(root: File, path: String, bytes: ByteArray) {
        val target = BackupSnapshotWriter.safeFile(root, path)
        target.parentFile?.let(BackupSnapshotWriter::secureDirectory)
        target.writeBytes(bytes)
    }

    internal companion object {
        /**
         * The parts an encrypted archive made with root key [keyId] holds, from its entries extracted into [root];
         * null when it holds none. Nothing is opened.
         *
         * @throws PortabilityException [PortabilityErrorCode.INCOMPATIBLE_VERSION] for a part in a format this version
         *   does not know, [PortabilityErrorCode.INVALID_ARCHIVE] for a malformed part or one of another root key.
         */
        fun read(root: File, keyId: KeyId): SecureEntries? {
            fun bytes(path: String) = BackupSnapshotWriter.safeFile(root, path).takeIf { it.isFile }?.readBytes()
            val entries = try {
                SecureEntries(
                    bytes(BackupContract.WALLET_COPIES_PATH)?.let(WalletCopy::parseList).orEmpty(),
                    bytes(BackupContract.AI_KEY_PATH)?.let(AiKeyBlock::parse))
            } catch (error: IncompatibleFormatException) {
                throw PortabilityException(PortabilityErrorCode.INCOMPATIBLE_VERSION, error)
            } catch (error: CorruptedDataException) {
                throw PortabilityException(PortabilityErrorCode.INVALID_ARCHIVE, error)
            }
            if (!entries.belongsTo(keyId)) throw PortabilityException(PortabilityErrorCode.INVALID_ARCHIVE)
            return entries.takeUnless { it.isEmpty }
        }

        /** The most an entry at [path], one of [BackupContract.encryptedOnlyPaths], may hold. */
        fun maxBytes(path: String): Long = when (path) {
            BackupContract.WALLET_COPIES_PATH -> WalletCopy.MAX_LIST_BYTES.toLong()
            BackupContract.AI_KEY_PATH -> AiKeyBlock.MAX_SIZE.toLong()
            else -> error("Not an encrypted-only entry: $path")
        }
    }
}

/** Supplies what an encrypted backup carries besides the data. */
fun interface SecureBackupSource {
    /**
     * The entries for one backup about to be encrypted with [key], all belonging to it; null or empty for none. Asked
     * once per backup and only while encryption is on. Must not keep or close [key].
     */
    suspend fun entries(key: ArchiveKey): SecureEntries?
}
