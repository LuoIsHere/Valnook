package dev.valnook.crypto

import com.google.crypto.tink.subtle.AesGcmJce
import java.nio.BufferUnderflowException
import java.nio.ByteBuffer
import java.security.GeneralSecurityException

/**
 * The format shared by the blocks that carry a service key in an encrypted backup ([AiKeyBlock], [QuoteKeysBlock]):
 * each seals its plaintext on its own with a key derived from the root key under its own [label], so a block of one
 * kind never opens as another.
 *
 * Format, version 1. It is fixed: changing it makes existing backups' blocks unreadable, so a change gets a new
 * version.
 * - Header, in the clear: version (1 byte, 1) || id of the root key it was sealed with (16 bytes).
 * - Then AES-256-GCM with the root key's [label] key: 12-byte random IV || ciphertext || 16-byte tag. The associated
 *   data is ASCII [label] || 0x00 || header, so a block opens only under the root key it names and an edit to the
 *   header is caught on opening.
 */
internal class KeyBlockFormat(private val label: String, private val kind: String) {

    /** A block read but not opened: the root key it names and what follows the header. */
    class Parsed(val keyId: KeyId, val sealed: ByteArray)

    fun encode(keyId: KeyId, sealed: ByteArray): ByteArray = header(keyId) + sealed

    fun seal(root: RootKey, keyId: KeyId, plain: ByteArray): ByteArray {
        require(plain.size in 1..MAX_KEY_SIZE) { "$kind must be 1 to $MAX_KEY_SIZE bytes" }
        return withKey(root) { it.encrypt(plain, associatedData(keyId)) }
    }

    fun open(root: RootKey, keyId: KeyId, sealed: ByteArray): ByteArray = withKey(root) {
        try {
            it.decrypt(sealed, associatedData(keyId))
        } catch (e: GeneralSecurityException) {
            throw CorruptedDataException(e)
        }
    }

    fun parse(bytes: ByteArray): Parsed {
        if (bytes.size > MAX_SIZE) throw CorruptedDataException()
        val buffer = ByteBuffer.wrap(bytes)
        try {
            val version = buffer.get().toInt()
            if (version != VERSION) throw IncompatibleFormatException("Unknown $kind block version $version")
            val keyId = KeyId.parse(ByteArray(KEY_ID_SIZE).also { buffer.get(it) }
                .joinToString("") { (it.toInt() and 0xff).toString(16).padStart(2, '0') })
            if (buffer.remaining() !in OVERHEAD + 1..OVERHEAD + MAX_KEY_SIZE) throw CorruptedDataException()
            return Parsed(keyId, ByteArray(buffer.remaining()).also { buffer.get(it) })
        } catch (e: BufferUnderflowException) {
            throw CorruptedDataException(e)
        }
    }

    private inline fun <T> withKey(root: RootKey, block: (AesGcmJce) -> T): T {
        val key = root.derive(label)
        try {
            return block(AesGcmJce(key))
        } finally {
            key.fill(0)
        }
    }

    private fun header(keyId: KeyId): ByteArray = ByteBuffer.allocate(HEADER_SIZE).put(VERSION.toByte())
        .put(ByteArray(KEY_ID_SIZE) { keyId.hex.substring(it * 2, it * 2 + 2).toInt(16).toByte() }).array()

    private fun associatedData(keyId: KeyId): ByteArray =
        label.toByteArray(Charsets.US_ASCII) + 0.toByte() + header(keyId)

    companion object {
        const val VERSION = 1

        /** The largest plaintext a block may hold. Service keys are far smaller. */
        const val MAX_KEY_SIZE = 4096

        private const val KEY_ID_SIZE = 16
        private const val HEADER_SIZE = 1 + KEY_ID_SIZE

        /** The GCM IV and tag around the ciphertext. */
        private const val OVERHEAD = 12 + 16

        /** The longest a block can be, so a reader can refuse a larger one before reading it. */
        const val MAX_SIZE = HEADER_SIZE + OVERHEAD + MAX_KEY_SIZE
    }
}
