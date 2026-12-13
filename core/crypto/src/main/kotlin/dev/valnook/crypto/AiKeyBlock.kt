package dev.valnook.crypto

/**
 * The AI service key as an encrypted backup carries it, encrypted on its own with a key derived from the root key.
 * The backup archive is encrypted as a whole as well, but it is written to and read from a plain temporary file on
 * the device first; sealed here, the key never lands in that file in the clear, not even in one left behind by a
 * crash. The caller decides what the plaintext holds; this class only seals it.
 *
 * The format is [KeyBlockFormat] under [Labels.AI_KEY]. It is fixed: changing it makes existing backups' blocks
 * unreadable, so a change gets a new version.
 */
class AiKeyBlock private constructor(val keyId: KeyId, private val sealed: ByteArray) {

    fun encode(): ByteArray = FORMAT.encode(keyId, sealed)

    /**
     * The key this block holds, opened with [root], which must be the root key named by [keyId]: pick the root key by
     * its id first. The caller clears what it gets.
     *
     * @throws CorruptedDataException when the block was changed or sealed with another root key.
     */
    fun open(root: RootKey): ByteArray = FORMAT.open(root, keyId, sealed)

    companion object {
        private val FORMAT = KeyBlockFormat(Labels.AI_KEY, "AI key")

        const val VERSION = KeyBlockFormat.VERSION

        /** The largest key a block may hold. Service keys are far smaller. */
        const val MAX_KEY_SIZE = KeyBlockFormat.MAX_KEY_SIZE

        /** The longest a block can be, so a reader can refuse a larger one before reading it. */
        const val MAX_SIZE = KeyBlockFormat.MAX_SIZE

        /** Seals [key] (1 to [MAX_KEY_SIZE] bytes) with [root], whose id is [keyId]. The caller still clears [key]. */
        fun seal(root: RootKey, keyId: KeyId, key: ByteArray): AiKeyBlock =
            AiKeyBlock(keyId, FORMAT.seal(root, keyId, key))

        /**
         * Reads a block without opening it.
         *
         * @throws IncompatibleFormatException when it was made in a version this one does not know.
         * @throws CorruptedDataException when it is cut off or longer than any key it may hold.
         */
        fun parse(bytes: ByteArray): AiKeyBlock = FORMAT.parse(bytes).let { AiKeyBlock(it.keyId, it.sealed) }
    }
}
