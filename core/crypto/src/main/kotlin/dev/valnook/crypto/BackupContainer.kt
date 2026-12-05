package dev.valnook.crypto

import com.google.crypto.tink.subtle.AesGcmHkdfStreaming
import java.io.DataInputStream
import java.io.EOFException
import java.io.FilterInputStream
import java.io.FilterOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.time.Instant
import java.time.format.DateTimeParseException
import kotlinx.serialization.Serializable

/** What a backup file is, from its first [BackupContainer.SNIFF_SIZE] bytes. */
enum class ContainerKind { PLAIN_ZIP, ENCRYPTED, UNKNOWN }

/**
 * The clear header of an encrypted backup. It carries everything needed to open the archive without the key file: the
 * key id, the Argon2 parameters and the root key locked by the passphrase and by the recovery key, as they were when
 * the backup was made. [backupId] and [createdAt] let a restore check the archive against its cloud metadata, so an
 * old archive cannot be passed off as a newer one.
 */
class ContainerHeader private constructor(
    val keyId: KeyId,
    val kdf: KdfParams,
    passphraseRoot: ByteArray,
    recoveryRoot: ByteArray,
    val backupId: String,
    val createdAt: Instant,
    /** The exact header bytes, magic to end of JSON: the associated data of the encrypted body. */
    internal val prefix: ByteArray,
) {
    private val passphraseLock = passphraseRoot.copyOf()
    private val recoveryLock = recoveryRoot.copyOf()

    /** The root key locked by the passphrase key, [KeyWrap.ROOT_LOCK_SIZE] bytes. */
    val passphraseRoot: ByteArray get() = passphraseLock.copyOf()

    /** The root key locked by the recovery key, [KeyWrap.ROOT_LOCK_SIZE] bytes. */
    val recoveryRoot: ByteArray get() = recoveryLock.copyOf()

    companion object {
        private val BACKUP_ID = Regex("[A-Za-z0-9._-]{1,128}")

        /** A header for a new backup. The locks are the current ones from the key file. */
        fun create(
            keyId: KeyId,
            kdf: KdfParams,
            passphraseRoot: ByteArray,
            recoveryRoot: ByteArray,
            backupId: String,
            createdAt: Instant,
        ): ContainerHeader {
            val json = HeaderJson(
                keyId.hex, KdfJson.of(kdf), encodeBase64(passphraseRoot), encodeBase64(recoveryRoot), backupId,
                createdAt.toString())
            // Read back through the same checks a reader applies, so a header this code writes is always readable.
            return parse(BackupContainer.prefixOf(formatJson.encodeToString(HeaderJson.serializer(), json)))
        }

        internal fun parse(prefix: ByteArray): ContainerHeader {
            val text = prefix.copyOfRange(BackupContainer.FIXED_SIZE, prefix.size).toString(Charsets.UTF_8)
            return readFormat("Backup header") {
                val json = formatJson.decodeFromString(HeaderJson.serializer(), text)
                if (!BACKUP_ID.matches(json.backupId)) throw IncompatibleFormatException("Backup id is not valid")
                val createdAt = try {
                    Instant.parse(json.createdAt)
                } catch (_: DateTimeParseException) {
                    throw IncompatibleFormatException("Backup time is not valid")
                }
                ContainerHeader(
                    KeyId.parse(json.keyId),
                    json.kdf.toParams(),
                    decodeBase64(json.passphraseRoot, "Passphrase lock", KeyWrap.ROOT_LOCK_SIZE),
                    decodeBase64(json.recoveryRoot, "Recovery key lock", KeyWrap.ROOT_LOCK_SIZE),
                    json.backupId,
                    createdAt,
                    prefix,
                )
            }
        }
    }
}

@Serializable
private class HeaderJson(
    val keyId: String,
    val kdf: KdfJson,
    val passphraseRoot: String,
    val recoveryRoot: String,
    val backupId: String,
    val createdAt: String,
)

/**
 * The encrypted backup container. Layout, fixed by the backup format (all lengths big-endian):
 *
 * - 8 bytes magic `VALNOOK` 0x01;
 * - 1 byte container version, 1;
 * - 2 bytes header length, 1..[MAX_HEADER_SIZE];
 * - the header as compact UTF-8 JSON (see [ContainerHeader]);
 * - the archive encrypted with Tink AesGcmHkdfStreaming: AES-256, HKDF-SHA256, [SEGMENT_SIZE]-byte ciphertext
 *   segments, first segment offset 0, keyed by the root key's [Labels.ARCHIVE] key, with every header byte above as
 *   associated data.
 *
 * Decryption writes each segment's plaintext once that segment is verified, but whether the file is whole is known
 * only at the end. Callers decrypt into a temporary file and discard it when anything is thrown.
 */
object BackupContainer {
    const val SNIFF_SIZE = 8
    const val VERSION = 1
    const val MAX_HEADER_SIZE = 16 * 1024
    const val SEGMENT_SIZE = 1024 * 1024
    internal const val FIXED_SIZE = SNIFF_SIZE + 1 + 2

    private val MAGIC = byteArrayOf('V'.b, 'A'.b, 'L'.b, 'N'.b, 'O'.b, 'O'.b, 'K'.b, 0x01)
    private val ZIP_MAGIC = byteArrayOf('P'.b, 'K'.b, 0x03, 0x04)
    private const val BUFFER_SIZE = 64 * 1024

    /** Tells a plain ZIP from an encrypted container by the first bytes; fewer than needed gives [UNKNOWN]. */
    fun sniff(head: ByteArray): ContainerKind = when {
        startsWith(head, MAGIC) -> ContainerKind.ENCRYPTED
        startsWith(head, ZIP_MAGIC) -> ContainerKind.PLAIN_ZIP
        else -> ContainerKind.UNKNOWN
    }

    /**
     * Reads the header and leaves [input] at the first byte of the encrypted body. Reads exactly the header bytes,
     * so [input] needs no buffering.
     *
     * @throws IncompatibleFormatException for another magic, another container version, a header length out of range
     *   or a header this version cannot read.
     * @throws CorruptedDataException when the file ends inside the header.
     */
    fun readHeader(input: InputStream): ContainerHeader {
        val data = DataInputStream(input)
        val fixed = ByteArray(FIXED_SIZE)
        readFully(data, fixed)
        if (!startsWith(fixed, MAGIC)) throw IncompatibleFormatException("Not an encrypted Valnook backup")
        val version = fixed[SNIFF_SIZE].toInt() and 0xff
        if (version != VERSION) throw IncompatibleFormatException("Unknown container version $version")
        val length = ((fixed[SNIFF_SIZE + 1].toInt() and 0xff) shl 8) or (fixed[SNIFF_SIZE + 2].toInt() and 0xff)
        if (length !in 1..MAX_HEADER_SIZE) throw IncompatibleFormatException("Header length out of range")
        val prefix = fixed.copyOf(FIXED_SIZE + length)
        readFully(data, prefix, FIXED_SIZE, length)
        return ContainerHeader.parse(prefix)
    }

    /**
     * Writes the header and [plain] encrypted under [root] to [out]. Leaves both streams open.
     * [root] must be the key that [header]'s locks hold.
     *
     * The last segment, which marks the end of the data, is written only after all of [plain] was read. When reading
     * or writing fails, the stream is left unfinished, so what reached [out] fails decryption as cut short instead of
     * passing as a complete archive of the data read so far.
     */
    fun encrypt(plain: InputStream, out: OutputStream, header: ContainerHeader, root: RootKey) {
        out.write(header.prefix)
        val encrypting = streamingAead(root).newEncryptingStream(KeepOpenOutputStream(out), header.prefix)
        plain.copyTo(encrypting, BUFFER_SIZE)
        encrypting.close()
        out.flush()
    }

    /**
     * Decrypts the body that follows [header] in [body] into [out]. Leaves both streams open.
     *
     * @throws CorruptedDataException when the body or header was changed, is cut short or has extra bytes, or [root]
     *   is not the key the backup was made with.
     * @throws IOException as thrown by [body] or [out] themselves.
     */
    fun decrypt(header: ContainerHeader, body: InputStream, out: OutputStream, root: RootKey) {
        val source = TrackingInputStream(body)
        val decrypting = streamingAead(root).newDecryptingStream(source, header.prefix)
        val buffer = ByteArray(BUFFER_SIZE)
        while (true) {
            val read = try {
                decrypting.read(buffer)
            } catch (e: IOException) {
                if (source.failed) throw e
                throw CorruptedDataException(e)
            }
            if (read < 0) break
            out.write(buffer, 0, read)
        }
        out.flush()
    }

    /** [readHeader] then [decrypt]; returns the header so the caller can check it against the cloud metadata. */
    fun decrypt(input: InputStream, out: OutputStream, root: RootKey): ContainerHeader =
        readHeader(input).also { decrypt(it, input, out, root) }

    /** @throws WrongSecretException when the passphrase is not the one this backup's lock was made with. */
    fun unlockWithPassphrase(header: ContainerHeader, passphrase: CharArray): RootKey =
        Passphrase.derive(passphrase, header.kdf).use { KeyWrap.openRoot(it, header.keyId, header.passphraseRoot) }

    /** @throws WrongSecretException when the recovery key is not the one this backup's lock was made with. */
    fun unlockWithRecoveryKey(header: ContainerHeader, recoveryKey: RecoveryKey): RootKey =
        KeyWrap.openRoot(recoveryKey, header.keyId, header.recoveryRoot)

    internal fun prefixOf(json: String): ByteArray {
        val bytes = json.toByteArray(Charsets.UTF_8)
        if (bytes.size > MAX_HEADER_SIZE) throw IncompatibleFormatException("Header too large")
        return MAGIC + byteArrayOf(VERSION.toByte(), (bytes.size shr 8).toByte(), bytes.size.toByte()) + bytes
    }

    private fun streamingAead(root: RootKey): AesGcmHkdfStreaming {
        val ikm = root.derive(Labels.ARCHIVE)
        try {
            return AesGcmHkdfStreaming(ikm, "HmacSha256", 32, SEGMENT_SIZE, 0)
        } finally {
            ikm.fill(0)
        }
    }

    private fun readFully(input: DataInputStream, into: ByteArray, offset: Int = 0, length: Int = into.size) {
        try {
            input.readFully(into, offset, length)
        } catch (e: EOFException) {
            throw CorruptedDataException(e)
        }
    }

    private fun startsWith(data: ByteArray, prefix: ByteArray) =
        data.size >= prefix.size && prefix.indices.all { data[it] == prefix[it] }

    private val Char.b get() = code.toByte()
}

/** Lets Tink's encrypting stream write its final segment on close without closing the caller's stream. */
private class KeepOpenOutputStream(out: OutputStream) : FilterOutputStream(out) {
    override fun write(b: ByteArray, off: Int, len: Int) = out.write(b, off, len)
    override fun close() = flush()
}

/** Records whether the underlying stream itself failed, to tell its errors from failed integrity checks. */
private class TrackingInputStream(input: InputStream) : FilterInputStream(input) {
    var failed = false
        private set

    override fun read(): Int = track { super.read() }
    override fun read(b: ByteArray, off: Int, len: Int): Int = track { super.read(b, off, len) }
    override fun skip(n: Long): Long = track { super.skip(n) }
    override fun close() = Unit

    private inline fun <T> track(block: () -> T): T =
        try {
            block()
        } catch (e: IOException) {
            failed = true
            throw e
        }
}
