package dev.valnook.crypto

/**
 * The price data services' keys as an encrypted backup carries them, sealed on its own like [AiKeyBlock] and for the
 * same reason, under [Labels.QUOTE_KEYS]. One block holds every key the user saved; the caller decides how they are
 * written into the plaintext, this class only seals it.
 *
 * The format is [KeyBlockFormat]. It is fixed: changing it makes existing backups' blocks unreadable, so a change
 * gets a new version.
 */
class QuoteKeysBlock private constructor(val keyId: KeyId, private val sealed: ByteArray) {

    fun encode(): ByteArray = FORMAT.encode(keyId, sealed)

    /**
     * The plaintext this block holds, opened with [root], which must be the root key named by [keyId]. The caller
     * clears what it gets.
     *
     * @throws CorruptedDataException when the block was changed or sealed with another root key.
     */
    fun open(root: RootKey): ByteArray = FORMAT.open(root, keyId, sealed)

    companion object {
        private val FORMAT = KeyBlockFormat(Labels.QUOTE_KEYS, "price data keys")

        const val VERSION = KeyBlockFormat.VERSION

        /** The largest plaintext a block may hold. */
        const val MAX_KEY_SIZE = KeyBlockFormat.MAX_KEY_SIZE

        /** The longest a block can be, so a reader can refuse a larger one before reading it. */
        const val MAX_SIZE = KeyBlockFormat.MAX_SIZE

        /** Seals [plain] (1 to [MAX_KEY_SIZE] bytes) with [root], whose id is [keyId]. The caller still clears [plain]. */
        fun seal(root: RootKey, keyId: KeyId, plain: ByteArray): QuoteKeysBlock =
            QuoteKeysBlock(keyId, FORMAT.seal(root, keyId, plain))

        /**
         * Reads a block without opening it.
         *
         * @throws IncompatibleFormatException when it was made in a version this one does not know.
         * @throws CorruptedDataException when it is cut off or longer than any plaintext it may hold.
         */
        fun parse(bytes: ByteArray): QuoteKeysBlock = FORMAT.parse(bytes).let { QuoteKeysBlock(it.keyId, it.sealed) }
    }
}
