package dev.valnook.crypto

import java.security.MessageDigest
import java.security.SecureRandom

/**
 * The recovery key: 32 random bytes made when encryption is turned on, shown to the user once and never stored on the
 * device. It is random enough to need no slow derivation, so it goes straight through HKDF like [PassphraseKey].
 *
 * Text form, fixed by the backup format: the 32 bytes followed by the first 2 bytes of their SHA-256, as Crockford
 * Base32 (alphabet [ALPHABET], most significant bit first, the last 3 bits zero), giving [LENGTH] characters shown as
 * [GROUPS] groups of [GROUP_LENGTH].
 */
class RecoveryKey private constructor(private val bytes: SecretBytes) : WrappingSecret() {

    /** The [GROUPS] groups of [GROUP_LENGTH] characters, in order. */
    fun groups(): List<String> = bytes.read { key ->
        val data = key + checksum(key)
        try {
            encode(data).chunked(GROUP_LENGTH)
        } finally {
            data.fill(0)
        }
    }

    /** The groups joined with "-", the form shown and copied. */
    fun formatted(): String = groups().joinToString("-")

    override fun label(purpose: WrapPurpose) = when (purpose) {
        WrapPurpose.ROOT -> Labels.RECOVERY_ROOT
        WrapPurpose.WALLET -> Labels.RECOVERY_WALLET
    }

    override fun wrappingKey(purpose: WrapPurpose) = bytes.read { hkdfSha256(it, label(purpose)) }

    override fun close() = bytes.close()

    companion object {
        const val SIZE = 32
        const val LENGTH = 55
        const val GROUPS = 11
        const val GROUP_LENGTH = 5
        const val ALPHABET = "0123456789ABCDEFGHJKMNPQRSTVWXYZ"
        private const val CHECKSUM_SIZE = 2

        fun generate(random: SecureRandom = SecureRandom()) =
            RecoveryKey(SecretBytes.taking(ByteArray(SIZE).also(random::nextBytes)))

        /** Fixed keys for tests; real keys come only from [generate] or [parse]. */
        internal fun fromBytes(bytes: ByteArray): RecoveryKey {
            require(bytes.size == SIZE)
            return RecoveryKey(SecretBytes(bytes))
        }

        /**
         * Reads a typed or pasted key. Ignores case, whitespace and "-", and reads O as 0 and I or L as 1.
         * Returns null when the text is not a recovery key: wrong length, a character outside the alphabet, padding
         * bits that are not zero, or a checksum that does not match. The 16-bit checksum lets a mistyped key through
         * about once in 65536, and such a key then fails to open any lock.
         */
        fun parse(text: CharSequence): RecoveryKey? {
            // A fixed array, not a StringBuilder: it never grows into a copy left behind, and it is wiped on every
            // way out, as is what was decoded from it.
            val symbols = CharArray(LENGTH)
            var decoded: ByteArray? = null
            try {
                var count = 0
                for (c in text) {
                    if (c.isWhitespace() || c == '-') continue
                    val symbol = when (val upper = c.uppercaseChar()) {
                        'O' -> '0'
                        'I', 'L' -> '1'
                        else -> upper
                    }
                    if (ALPHABET.indexOf(symbol) < 0 || count == LENGTH) return null
                    symbols[count++] = symbol
                }
                if (count != LENGTH) return null
                decoded = decode(symbols) ?: return null
                val key = decoded.copyOfRange(0, SIZE)
                val ok = MessageDigest.isEqual(checksum(key), decoded.copyOfRange(SIZE, SIZE + CHECKSUM_SIZE))
                return if (ok) RecoveryKey(SecretBytes.taking(key)) else null.also { key.fill(0) }
            } finally {
                symbols.fill('\u0000')
                decoded?.fill(0)
            }
        }

        /** [count] distinct group indexes in ascending order, for asking the user to type those groups back. */
        fun randomGroups(count: Int = 2, random: SecureRandom = SecureRandom()): List<Int> {
            require(count in 1..GROUPS)
            val indexes = (0 until GROUPS).toMutableList()
            for (i in indexes.size - 1 downTo 1) {
                val j = random.nextInt(i + 1)
                indexes[i] = indexes[j].also { indexes[j] = indexes[i] }
            }
            return indexes.take(count).sorted()
        }

        private fun checksum(key: ByteArray) = MessageDigest.getInstance("SHA-256").digest(key).copyOf(CHECKSUM_SIZE)

        private fun encode(data: ByteArray): String {
            val out = StringBuilder(LENGTH)
            var buffer = 0
            var bits = 0
            for (b in data) {
                buffer = (buffer shl 8) or (b.toInt() and 0xff)
                bits += 8
                while (bits >= 5) {
                    bits -= 5
                    out.append(ALPHABET[(buffer shr bits) and 0x1f])
                }
            }
            if (bits > 0) out.append(ALPHABET[(buffer shl (5 - bits)) and 0x1f])
            return out.toString()
        }

        /** Null, with nothing decoded left behind, when the padding bits after the last byte are not zero. */
        private fun decode(symbols: CharArray): ByteArray? {
            val out = ByteArray(SIZE + CHECKSUM_SIZE)
            var buffer = 0
            var bits = 0
            var index = 0
            for (c in symbols) {
                buffer = (buffer shl 5) or ALPHABET.indexOf(c)
                bits += 5
                if (bits >= 8) {
                    bits -= 8
                    out[index++] = (buffer shr bits).toByte()
                }
                buffer = buffer and ((1 shl bits) - 1)
            }
            if (buffer == 0) return out
            out.fill(0)
            return null
        }
    }
}
