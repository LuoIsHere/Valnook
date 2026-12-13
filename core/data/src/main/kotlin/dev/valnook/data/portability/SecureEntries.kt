package dev.valnook.data.portability

import dev.valnook.crypto.AiKeyBlock
import dev.valnook.crypto.CorruptedDataException
import dev.valnook.crypto.IncompatibleFormatException
import dev.valnook.crypto.KeyFile
import dev.valnook.crypto.KeyId
import dev.valnook.crypto.QuoteKeysBlock
import dev.valnook.crypto.WalletCopy
import dev.valnook.data.encryption.ArchiveKey
import dev.valnook.domain.portability.PortabilityErrorCode
import dev.valnook.domain.portability.PortabilityException
import java.io.File

/**
 * What an encrypted backup carries besides the data when the user chose to: the passphrase copies of card backs, with
 * the key file they are sealed to, the AI service key and the price data services' keys. The secrets are encrypted
 * before they enter the archive, the copies to the wallet public key, the wallet private key in the key file by the
 * passphrase and the recovery key, and the service keys with the root key; the archive is encrypted as a whole on
 * top. A plain archive never holds them.
 *
 * Every part belongs to the root key the archive is encrypted with ([belongsTo]): a copy sealed to another key file's
 * wallet key, or a block sealed with another root key, would not open with what that backup's secrets unlock. The key
 * file's signature needs that root key opened, so a restore checks it once the archive is decrypted.
 */
class SecureEntries(
    val walletCopies: List<WalletCopy>,
    val aiKey: AiKeyBlock?,
    /** The key file the copies are sealed to; with it a device that never had that key can open them. */
    val walletKeyFile: KeyFile? = null,
    val quoteKeys: QuoteKeysBlock? = null,
) {
    val isEmpty: Boolean get() = walletCopies.isEmpty() && aiKey == null && walletKeyFile == null && quoteKeys == null

    /** Whether every part belongs to the root key [keyId]. */
    fun belongsTo(keyId: KeyId): Boolean = walletCopies.all { it.keyId == keyId } &&
        (aiKey?.keyId ?: keyId) == keyId && (walletKeyFile?.keyId ?: keyId) == keyId &&
        (quoteKeys?.keyId ?: keyId) == keyId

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
        walletKeyFile?.let {
            write(root, BackupContract.WALLET_KEY_FILE_PATH, it.encode())
            add(BackupContract.WALLET_KEY_FILE_PATH)
        }
        quoteKeys?.let {
            write(root, BackupContract.QUOTE_KEYS_PATH, it.encode())
            add(BackupContract.QUOTE_KEYS_PATH)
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
         * null when it holds none. Nothing is opened, and the key file's signature is not checked here.
         *
         * @throws PortabilityException [PortabilityErrorCode.INCOMPATIBLE_VERSION] for a part in a format this version
         *   does not know, [PortabilityErrorCode.INVALID_ARCHIVE] for a malformed part or one of another root key.
         */
        fun read(root: File, keyId: KeyId): SecureEntries? {
            fun bytes(path: String) = BackupSnapshotWriter.safeFile(root, path).takeIf { it.isFile }?.readBytes()
            val entries = try {
                SecureEntries(
                    bytes(BackupContract.WALLET_COPIES_PATH)?.let(WalletCopy::parseList).orEmpty(),
                    bytes(BackupContract.AI_KEY_PATH)?.let(AiKeyBlock::parse),
                    bytes(BackupContract.WALLET_KEY_FILE_PATH)?.let(KeyFile::parse),
                    bytes(BackupContract.QUOTE_KEYS_PATH)?.let(QuoteKeysBlock::parse))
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
            BackupContract.WALLET_KEY_FILE_PATH -> KeyFile.MAX_SIZE.toLong()
            BackupContract.QUOTE_KEYS_PATH -> QuoteKeysBlock.MAX_SIZE.toLong()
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
