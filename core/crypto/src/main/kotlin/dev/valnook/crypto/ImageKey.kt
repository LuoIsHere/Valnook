package dev.valnook.crypto

import com.google.crypto.tink.subtle.AesGcmJce
import com.google.crypto.tink.subtle.AesSiv
import java.security.GeneralSecurityException
import java.security.SecureRandom
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * One generation of the key that encrypts bill pictures in the cloud: 32 random bytes and their public [id]. Pictures
 * are not encrypted with the root key itself, so replacing the root key only locks the existing image keys again
 * (see [KeyFile.create]) instead of encrypting every uploaded picture anew.
 *
 * Formats, fixed by the backup format (`image` below is the picture's key: the lowercase hex SHA-256 of its plain
 * bytes, 64 characters):
 *
 * - name: hex(HMAC-SHA256(key [Labels.IMAGE_NAME], ASCII image)), 64 lowercase hex characters. The same picture has
 *   the same name under one image key, and nobody without the key can tell which picture a name stands for;
 * - content: AES-SIV (RFC 5297, Tink's AesSiv) with key [Labels.IMAGE] (64 bytes), associated data = ASCII
 *   [Labels.IMAGE] || 0x00 || ASCII id || 0x00 || ASCII image. Deterministic, so the same picture uploads to the same
 *   bytes and its size is known in advance ([SEAL_OVERHEAD]); the associated data makes two pictures' contents fail
 *   when swapped;
 * - list (the pictures one backup uses): AES-256-GCM with key [Labels.IMAGE_LIST], 12-byte random IV || ciphertext ||
 *   16-byte tag, associated data = ASCII [Labels.IMAGE_LIST] || 0x00 || ASCII id || 0x00 || ASCII backup id, so a list
 *   moved to another backup's name does not open;
 * - lock in the key file: AES-256-GCM with the root key's [Labels.IMAGE_KEY_WRAP] key, same layout, associated data =
 *   ASCII [Labels.IMAGE_KEY_WRAP] || 0x00 || ASCII root key id || 0x00 || ASCII id.
 *
 * Holds its own copy of the bytes; [close] overwrites them, and any use after that throws [IllegalStateException].
 */
class ImageKey private constructor(val id: KeyId, private val bytes: SecretBytes) : AutoCloseable {

    /** The cloud file name of [image] under this key. */
    fun name(image: String): String {
        val text = imageText(image)
        val key = derive(Labels.IMAGE_NAME, 32)
        try {
            return Mac.getInstance("HmacSHA256").run {
                init(SecretKeySpec(key, "HmacSHA256"))
                doFinal(text).toHex()
            }
        } finally {
            key.fill(0)
        }
    }

    /** [plain] encrypted for upload; [SEAL_OVERHEAD] bytes longer, and the same bytes for the same picture. */
    fun seal(image: String, plain: ByteArray): ByteArray =
        withSiv { it.encryptDeterministically(plain, contentData(image)) }

    /**
     * The picture [sealed] holds. The caller still checks the result's hash against [image].
     *
     * @throws CorruptedDataException when [sealed] was changed, belongs to another picture or another image key.
     */
    fun open(image: String, sealed: ByteArray): ByteArray = withSiv {
        try {
            it.decryptDeterministically(sealed, contentData(image))
        } catch (e: GeneralSecurityException) {
            throw CorruptedDataException(e)
        }
    }

    /** [list], the uploaded form of backup [backupId]'s picture list. */
    fun sealList(backupId: String, list: ByteArray): ByteArray =
        withGcm(Labels.IMAGE_LIST) { it.encrypt(list, listData(backupId)) }

    /**
     * The picture list [sealed] holds.
     *
     * @throws CorruptedDataException when [sealed] was changed, is another backup's or another image key's.
     */
    fun openList(backupId: String, sealed: ByteArray): ByteArray = withGcm(Labels.IMAGE_LIST) {
        try {
            it.decrypt(sealed, listData(backupId))
        } catch (e: GeneralSecurityException) {
            throw CorruptedDataException(e)
        }
    }

    /** This key locked by [root] (whose id is [rootId]) for the key file. */
    internal fun lock(root: RootKey, rootId: KeyId): ByteArray = bytes.read { raw ->
        withWrapKey(root) { it.encrypt(raw, lockData(rootId, id)) }
    }

    /**
     * A copy of the key, for this device's keystore-protected storage only (a turned-off key file's image keys, kept
     * until its pictures are back in the plain pool). The caller clears it.
     */
    fun copyBytes(): ByteArray = bytes.copy()

    override fun close() = bytes.close()

    private fun derive(label: String, size: Int): ByteArray = bytes.read { hkdfSha256(it, label, size) }

    private inline fun <T> withSiv(block: (AesSiv) -> T): T {
        val key = derive(Labels.IMAGE, SIV_KEY_SIZE)
        try {
            return block(AesSiv(key))
        } finally {
            key.fill(0)
        }
    }

    private inline fun <T> withGcm(label: String, block: (AesGcmJce) -> T): T {
        val key = derive(label, 32)
        try {
            return block(AesGcmJce(key))
        } finally {
            key.fill(0)
        }
    }

    private fun contentData(image: String) = joined(Labels.IMAGE, id.hex, image.also { imageText(it) })

    private fun listData(backupId: String): ByteArray {
        require(backupId.isNotEmpty() && backupId.all { it in '!'..'~' }) { "backup id must be printable ASCII" }
        return joined(Labels.IMAGE_LIST, id.hex, backupId)
    }

    companion object {
        const val SIZE = 32

        /** How much longer an encrypted picture is than the picture: the AES-SIV tag. */
        const val SEAL_OVERHEAD = 16

        /** The size of a lock in the key file. */
        internal const val LOCK_SIZE = 12 + SIZE + 16

        private const val SIV_KEY_SIZE = 64
        private val IMAGE = Regex("[0-9a-f]{64}")

        /** A new image key; [taken] lists ids already in use in the same key file, which the new id avoids. */
        fun generate(taken: Collection<KeyId> = emptyList(), random: SecureRandom = SecureRandom()): ImageKey {
            var id = KeyId.generate(random)
            while (id in taken) id = KeyId.generate(random)
            return ImageKey(id, SecretBytes.taking(ByteArray(SIZE).also(random::nextBytes)))
        }

        /** Takes a copy of [bytes]; the caller still owns and clears its array. For stored keys, fixtures and tools. */
        fun fromBytes(id: KeyId, bytes: ByteArray): ImageKey {
            if (bytes.size != SIZE) throw IncompatibleFormatException("Image key must be $SIZE bytes")
            return ImageKey(id, SecretBytes(bytes))
        }

        /**
         * Opens the image key [id] locked by [root] (id [rootId]).
         *
         * @throws CorruptedDataException when [lock] was not made by this root key for this image key, or was changed.
         */
        internal fun unlock(root: RootKey, rootId: KeyId, id: KeyId, lock: ByteArray): ImageKey {
            val raw = withWrapKey(root) {
                try {
                    it.decrypt(lock, lockData(rootId, id))
                } catch (e: GeneralSecurityException) {
                    throw CorruptedDataException(e)
                }
            }
            try {
                if (raw.size != SIZE) throw CorruptedDataException()
                return ImageKey(id, SecretBytes(raw))
            } finally {
                raw.fill(0)
            }
        }

        private inline fun <T> withWrapKey(root: RootKey, block: (AesGcmJce) -> T): T {
            val key = root.derive(Labels.IMAGE_KEY_WRAP)
            try {
                return block(AesGcmJce(key))
            } finally {
                key.fill(0)
            }
        }

        private fun lockData(rootId: KeyId, id: KeyId) = joined(Labels.IMAGE_KEY_WRAP, rootId.hex, id.hex)

        private fun imageText(image: String): ByteArray {
            require(IMAGE.matches(image)) { "picture key must be 64 lowercase hex characters" }
            return image.toByteArray(Charsets.US_ASCII)
        }

        private fun joined(vararg parts: String): ByteArray =
            parts.joinToString("\u0000").toByteArray(Charsets.US_ASCII)

        private fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it) }
    }
}
