package dev.valnook.data.encryption

import dev.valnook.crypto.BackupContainer
import dev.valnook.crypto.ContainerHeader
import dev.valnook.crypto.CorruptedDataException
import dev.valnook.crypto.IncompatibleFormatException
import dev.valnook.crypto.KdfMemoryException
import dev.valnook.crypto.KeyFile
import dev.valnook.crypto.Passphrase
import dev.valnook.crypto.RecoveryKey
import dev.valnook.crypto.RootKey
import dev.valnook.crypto.WrongSecretException
import dev.valnook.domain.encryption.BackupUnlock
import dev.valnook.domain.portability.PortabilityErrorCode
import dev.valnook.domain.portability.PortabilityException
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.OutputStream
import java.nio.CharBuffer
import java.security.DigestInputStream
import java.security.MessageDigest
import java.time.Instant

/** The root key and the key file whose locks go into each archive header; the root key is the caller's to close. */
class ArchiveKey(val root: RootKey, val file: KeyFile)

/** Archive encryption on files, with the error codes portability callers expect. */
internal object ArchiveCrypto {

    /**
     * The key new archives are encrypted with, or null when encryption is off.
     *
     * @throws PortabilityException [PortabilityErrorCode.ENCRYPTION_KEY_UNAVAILABLE] when encryption is on but the key
     *   or its key file cannot be read, so nothing is ever written in the clear by mistake.
     */
    fun currentKey(keys: BackupKeyStore?): ArchiveKey? {
        if (keys == null || !keys.enabled) return null
        val root = keys.root() ?: unavailable()
        val file = keys.cache()?.parsed()
        // The signature proves the cached locks hold this very root key.
        if (file == null || file.keyId != keys.keyId || !file.verify(root)) {
            root.close()
            unavailable()
        }
        return ArchiveKey(root, file)
    }

    /**
     * Encrypts [plain] into [target], then decrypts [target] once and compares the result with [plainSha256], so an
     * archive is never handed on unless it opens. Returns the SHA-256 of [target].
     */
    fun encryptChecked(plain: File, plainSha256: String, target: File, key: ArchiveKey, backupId: String,
        createdAt: Instant): String {
        val header = ContainerHeader.create(key.file.keyId, key.file.kdf, key.file.passphraseRoot,
            key.file.recoveryRoot, backupId, createdAt)
        FileOutputStream(target).use { out ->
            FileInputStream(plain).use { BackupContainer.encrypt(it, out, header, key.root) }
            out.fd.sync()
        }
        val check = MessageDigest.getInstance("SHA-256")
        // The file's own SHA-256, taken from the same read as the check instead of a third pass over the archive.
        val stored = MessageDigest.getInstance("SHA-256")
        try {
            FileInputStream(target).use { file ->
                val input = DigestInputStream(file, stored)
                BackupContainer.decrypt(input, DigestStream(check), key.root)
                // A complete archive leaves nothing unread; any rest is hashed too, so the result is always that of
                // the whole file.
                val buffer = ByteArray(64 * 1024)
                while (input.read(buffer) >= 0) Unit
            }
        } catch (error: CorruptedDataException) {
            // The archive just written does not open: the same outcome as a wrong checksum.
            throw PortabilityException(PortabilityErrorCode.HASH_MISMATCH, error)
        }
        if (hex(check.digest()) != plainSha256) throw PortabilityException(PortabilityErrorCode.HASH_MISMATCH)
        return hex(stored.digest())
    }

    /**
     * Reads the header of an encrypted backup.
     *
     * @throws PortabilityException [PortabilityErrorCode.INCOMPATIBLE_VERSION] for a newer or foreign container,
     *   [PortabilityErrorCode.INVALID_ARCHIVE] for a cut or damaged one.
     */
    fun readHeader(file: File): ContainerHeader = FileInputStream(file).use { input ->
        mapped { BackupContainer.readHeader(input) }
    }

    /**
     * Opens the root key of [header] with what the user typed, and clears it.
     *
     * @throws PortabilityException [PortabilityErrorCode.WRONG_SECRET] when it does not open, or is not a recovery
     *   key at all.
     */
    fun unlock(header: ContainerHeader, unlock: BackupUnlock): RootKey = mapped {
        when (unlock) {
            is BackupUnlock.Passphrase -> try {
                BackupContainer.unlockWithPassphrase(header, unlock.chars)
            } finally {
                unlock.chars.fill('\u0000')
            }
            is BackupUnlock.RecoveryKey -> try {
                val recovery = RecoveryKey.parse(CharBuffer.wrap(unlock.chars)) ?: wrong()
                recovery.use { BackupContainer.unlockWithRecoveryKey(header, it) }
            } finally {
                unlock.chars.fill('\u0000')
            }
        }
    }

    /**
     * Opens the root key with [file]'s locks instead of an archive header's: the folder's key file follows passphrase
     * changes, so an older backup also opens with the current passphrase. Clears what the user typed.
     *
     * @throws PortabilityException [PortabilityErrorCode.WRONG_SECRET] when it does not open, or [file] does not vouch
     *   for the key it opens.
     */
    fun unlock(file: KeyFile, unlock: BackupUnlock): RootKey {
        val root = mapped {
            when (unlock) {
                is BackupUnlock.Passphrase -> try {
                    Passphrase.derive(unlock.chars, file.kdf).use { file.openRoot(it) }
                } finally {
                    unlock.chars.fill('\u0000')
                }
                is BackupUnlock.RecoveryKey -> try {
                    (RecoveryKey.parse(CharBuffer.wrap(unlock.chars)) ?: wrong()).use { file.openRoot(it) }
                } finally {
                    unlock.chars.fill('\u0000')
                }
            }
        }
        if (!file.verify(root)) {
            root.close()
            throw PortabilityException(PortabilityErrorCode.WRONG_SECRET)
        }
        return root
    }

    /**
     * Decrypts [source] into [target] and returns the plaintext SHA-256 with the header read on the way. [target] is
     * deleted when anything fails, since a cut or changed archive is only known at its end.
     */
    fun decryptToFile(source: File, root: RootKey, target: File): Pair<String, ContainerHeader> {
        val digest = MessageDigest.getInstance("SHA-256")
        val header = try {
            mapped {
                FileInputStream(source).use { input ->
                    FileOutputStream(target).use { out ->
                        BackupContainer.decrypt(input, TeeDigestStream(out, digest), root)
                    }
                }
            }
        } catch (error: Exception) {
            target.delete()
            throw error
        }
        return hex(digest.digest()) to header
    }

    /**
     * Runs [block] with the crypto module's exceptions turned into the codes portability callers show. Errors of the
     * streams themselves pass unchanged.
     */
    private inline fun <T> mapped(block: () -> T): T = try {
        block()
    } catch (error: WrongSecretException) {
        throw PortabilityException(PortabilityErrorCode.WRONG_SECRET, error)
    } catch (error: IncompatibleFormatException) {
        throw PortabilityException(PortabilityErrorCode.INCOMPATIBLE_VERSION, error)
    } catch (error: CorruptedDataException) {
        throw PortabilityException(PortabilityErrorCode.INVALID_ARCHIVE, error)
    } catch (error: KdfMemoryException) {
        // The backup asks for more memory than this device can give.
        throw PortabilityException(PortabilityErrorCode.LIMIT_EXCEEDED, error)
    }

    private fun hex(bytes: ByteArray) = bytes.joinToString("") { "%02x".format(it) }
    private fun unavailable(): Nothing = throw PortabilityException(PortabilityErrorCode.ENCRYPTION_KEY_UNAVAILABLE)
    private fun wrong(): Nothing = throw WrongSecretException()

    private class DigestStream(private val digest: MessageDigest) : OutputStream() {
        override fun write(b: Int) = digest.update(b.toByte())
        override fun write(b: ByteArray, off: Int, len: Int) = digest.update(b, off, len)
    }

    private class TeeDigestStream(private val out: OutputStream, private val digest: MessageDigest) : OutputStream() {
        override fun write(b: Int) {
            out.write(b)
            digest.update(b.toByte())
        }

        override fun write(b: ByteArray, off: Int, len: Int) {
            out.write(b, off, len)
            digest.update(b, off, len)
        }

        override fun flush() = out.flush()
    }
}
