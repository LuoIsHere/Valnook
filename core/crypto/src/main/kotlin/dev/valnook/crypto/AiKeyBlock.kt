package dev.valnook.crypto

import com.google.crypto.tink.subtle.AesGcmJce
import java.nio.BufferUnderflowException
import java.nio.ByteBuffer
import java.security.GeneralSecurityException

/**
 * The AI service key as an encrypted backup carries it, encrypted on its own with a key derived from the root key.
 * The backup archive is encrypted as a whole as well, but it is written to and read from a plain temporary file on
 * the device first; sealed here, the key never lands in that file in the clear, not even in one left behind by a
 * crash. The caller decides what the plaintext holds; this class only seals it.
 *
 * Format, version 1. It is fixed: changing it makes existing backups' blocks unreadable, so a change gets a new
 * version.
 * - Header, in the clear: version (1 byte, 1) || id of the root key it was sealed with (16 bytes).
 * - Then AES-256-GCM with the root key's [Labels.AI_KEY] key: 12-byte random IV || ciphertext || 16-byte tag. The
 *   associated data is ASCII [Labels.AI_KEY] || 0x00 || header, so a block opens only under the root key it names
 *   and an edit to the header is caught on opening.
 */
class AiKeyBlock private constructor(val keyId: KeyId, private val sealed: ByteArray) {

    fun encode(): ByteArray = header(keyId) + sealed

    /**
     * The key this block holds, opened with [root], which must be the root key named by [keyId]: pick the root key by
     * its id first. The caller clears what it gets.
     *
     * @throws CorruptedDataException when the block was changed or sealed with another root key.
     */
    fun open(root: RootKey): ByteArray = withKey(root) {
        try {
            it.decrypt(sealed, associatedData(keyId))
        } catch (e: GeneralSecurityException) {
            throw CorruptedDataException(e)
        }
    }

    companion object {
        const val VERSION = 1

        /** The largest key a block may hold. Service keys are far smaller. */
        const val MAX_KEY_SIZE = 4096

        private const val KEY_ID_SIZE = 16
        private const val HEADER_SIZE = 1 + KEY_ID_SIZE

        /** The GCM IV and tag around the ciphertext. */
        private const val OVERHEAD = 12 + 16

        /** The longest a block can be, so a reader can refuse a larger one before reading it. */
        const val MAX_SIZE = HEADER_SIZE + OVERHEAD + MAX_KEY_SIZE

        /** Seals [key] (1 to [MAX_KEY_SIZE] bytes) with [root], whose id is [keyId]. The caller still clears [key]. */
        fun seal(root: RootKey, keyId: KeyId, key: ByteArray): AiKeyBlock {
            require(key.size in 1..MAX_KEY_SIZE) { "AI key must be 1 to $MAX_KEY_SIZE bytes" }
            return AiKeyBlock(keyId, withKey(root) { it.encrypt(key, associatedData(keyId)) })
        }

        /**
         * Reads a block without opening it.
         *
         * @throws IncompatibleFormatException when it was made in a version this one does not know.
         * @throws CorruptedDataException when it is cut off or longer than any key it may hold.
         */
        fun parse(bytes: ByteArray): AiKeyBlock {
            if (bytes.size > MAX_SIZE) throw CorruptedDataException()
            val buffer = ByteBuffer.wrap(bytes)
            try {
                val version = buffer.get().toInt()
                if (version != VERSION) throw IncompatibleFormatException("Unknown AI key block version $version")
                val keyId = KeyId.parse(ByteArray(KEY_ID_SIZE).also { buffer.get(it) }
                    .joinToString("") { "%02x".format(it) })
                if (buffer.remaining() !in OVERHEAD + 1..OVERHEAD + MAX_KEY_SIZE) throw CorruptedDataException()
                return AiKeyBlock(keyId, ByteArray(buffer.remaining()).also { buffer.get(it) })
            } catch (e: BufferUnderflowException) {
                throw CorruptedDataException(e)
            }
        }

        private inline fun <T> withKey(root: RootKey, block: (AesGcmJce) -> T): T {
            val key = root.derive(Labels.AI_KEY)
            try {
                return block(AesGcmJce(key))
            } finally {
                key.fill(0)
            }
        }

        private fun header(keyId: KeyId): ByteArray = ByteBuffer.allocate(HEADER_SIZE).put(VERSION.toByte())
            .put(ByteArray(KEY_ID_SIZE) { keyId.hex.substring(it * 2, it * 2 + 2).toInt(16).toByte() }).array()

        private fun associatedData(keyId: KeyId): ByteArray =
            Labels.AI_KEY.toByteArray(Charsets.US_ASCII) + 0.toByte() + header(keyId)
    }
}
