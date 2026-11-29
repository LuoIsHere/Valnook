package dev.valnook.crypto

import java.security.SecureRandom
import org.bouncycastle.crypto.generators.Argon2BytesGenerator
import org.bouncycastle.crypto.params.Argon2Parameters

/**
 * Turns a passphrase into a [PassphraseKey] with Argon2id.
 *
 * Bytes rule, fixed by the backup format and never to change: a passphrase is 1 to [PassphrasePolicy.MAX_LENGTH]
 * printable ASCII characters (0x20..0x7E), and each character becomes its one ASCII byte. Nothing is trimmed,
 * normalised or case-folded, so the same keys give the same bytes on any keyboard, system or command-line tool.
 *
 * Deriving is deliberately slow (about a second and [KdfParams.memoryKib] of Java heap with the defaults); run it off
 * the main thread.
 */
object Passphrase {
    /**
     * @throws IllegalArgumentException if [passphrase] is empty, too long or has a character outside 0x20..0x7E.
     *   Input fields reject those before this is called; the policy's other rules apply only when setting one.
     */
    fun derive(passphrase: CharArray, params: KdfParams): PassphraseKey {
        require(passphrase.size in 1..PassphrasePolicy.MAX_LENGTH) { "Passphrase length out of range" }
        require(passphrase.all(::isAllowed)) { "Passphrase has a character outside printable ASCII" }
        val bytes = ByteArray(passphrase.size) { passphrase[it].code.toByte() }
        try {
            return PassphraseKey(argon2id(bytes, params.salt, params.memoryKib, params.iterations, params.parallelism))
        } finally {
            bytes.fill(0)
        }
    }

    internal fun isAllowed(c: Char) = c in ' '..'~'
}

/** What is wrong with a new passphrase, in the order they are checked. */
enum class PassphraseProblem { UNSUPPORTED_CHARACTER, TOO_SHORT, TOO_LONG, REPEATED, SEQUENTIAL, COMMON }

/**
 * Rules for setting a passphrase. Unlocking checks none of these beyond the bytes rule in [Passphrase], so a later
 * change to the rules never locks out a passphrase set under the old ones.
 */
object PassphrasePolicy {
    const val MIN_LENGTH = 10
    const val MAX_LENGTH = 128

    /**
     * Returns the first problem, or null when [passphrase] can be set. [minLength] is raised by callers that need a
     * stronger passphrase than the default.
     */
    fun check(passphrase: CharArray, minLength: Int = MIN_LENGTH): PassphraseProblem? {
        require(minLength in MIN_LENGTH..MAX_LENGTH)
        return when {
            !passphrase.all(Passphrase::isAllowed) -> PassphraseProblem.UNSUPPORTED_CHARACTER
            passphrase.size < minLength -> PassphraseProblem.TOO_SHORT
            passphrase.size > MAX_LENGTH -> PassphraseProblem.TOO_LONG
            passphrase.all { it == passphrase[0] } -> PassphraseProblem.REPEATED
            isSequential(passphrase) -> PassphraseProblem.SEQUENTIAL
            isCommon(passphrase) -> PassphraseProblem.COMMON
            else -> null
        }
    }

    /** Each character one above, or each one below, the one before it, ignoring case: "abcdefghij", "9876543210". */
    private fun isSequential(passphrase: CharArray): Boolean {
        val lower = CharArray(passphrase.size) { passphrase[it].lowercaseChar() }
        val step = lower[1] - lower[0]
        return (step == 1 || step == -1) && (1 until lower.size).all { lower[it] - lower[it - 1] == step }
    }

    private fun isCommon(passphrase: CharArray): Boolean =
        String(CharArray(passphrase.size) { passphrase[it].lowercaseChar() }) in common

    private val common: Set<String> by lazy {
        val stream = checkNotNull(PassphrasePolicy::class.java.getResourceAsStream("common-passphrases.txt"))
        stream.bufferedReader(Charsets.US_ASCII).useLines { lines ->
            lines.filter { it.isNotEmpty() && !it.startsWith("#") }.toHashSet()
        }
    }
}

/**
 * Argon2id parameters stored next to each lock. Values read from a file are bounded so that an edited file cannot make
 * the app run out of memory or spin: memory [MIN_MEMORY_KIB]..[MAX_MEMORY_KIB], iterations 1..[MAX_ITERATIONS],
 * parallelism exactly 1 and a [SALT_SIZE]-byte salt. Anything else throws [IncompatibleFormatException].
 */
class KdfParams(val memoryKib: Int, val iterations: Int, val parallelism: Int, salt: ByteArray) {
    private val saltBytes = salt.copyOf()
    val salt: ByteArray get() = saltBytes.copyOf()

    init {
        if (memoryKib !in MIN_MEMORY_KIB..MAX_MEMORY_KIB) throw IncompatibleFormatException("Argon2 memory out of range")
        if (iterations !in 1..MAX_ITERATIONS) throw IncompatibleFormatException("Argon2 iterations out of range")
        if (parallelism != 1) throw IncompatibleFormatException("Argon2 parallelism must be 1")
        if (saltBytes.size != SALT_SIZE) throw IncompatibleFormatException("Argon2 salt must be $SALT_SIZE bytes")
    }

    override fun equals(other: Any?) = other is KdfParams && memoryKib == other.memoryKib &&
        iterations == other.iterations && parallelism == other.parallelism && saltBytes.contentEquals(other.saltBytes)

    override fun hashCode() = ((memoryKib * 31 + iterations) * 31 + parallelism) * 31 + saltBytes.contentHashCode()

    companion object {
        const val ALGORITHM = "argon2id"
        const val SALT_SIZE = 16
        const val MIN_MEMORY_KIB = 19 * 1024
        const val MAX_MEMORY_KIB = 256 * 1024
        const val MAX_ITERATIONS = 10
        const val DEFAULT_MEMORY_KIB = 64 * 1024
        const val DEFAULT_ITERATIONS = 3

        /** Default cost with a new random salt. Every new lock (turning on, changing or resetting) gets a new salt. */
        fun generate(random: SecureRandom = SecureRandom()) =
            KdfParams(DEFAULT_MEMORY_KIB, DEFAULT_ITERATIONS, 1, ByteArray(SALT_SIZE).also(random::nextBytes))
    }
}

/** The 32-byte Argon2id output for one passphrase and salt. Only ever used through HKDF, never as a key itself. */
class PassphraseKey internal constructor(private val bytes: ByteArray) : WrappingSecret() {
    override fun label(purpose: WrapPurpose) = when (purpose) {
        WrapPurpose.ROOT -> Labels.PASSPHRASE_ROOT
        WrapPurpose.WALLET -> Labels.PASSPHRASE_WALLET
    }

    override fun wrappingKey(purpose: WrapPurpose) = hkdfSha256(bytes, label(purpose))

    override fun close() = bytes.fill(0)
}

/** Argon2id version 0x13 (RFC 9106). [secret] and [additional] are unused by the format and exist for test vectors. */
internal fun argon2id(
    password: ByteArray,
    salt: ByteArray,
    memoryKib: Int,
    iterations: Int,
    parallelism: Int,
    size: Int = 32,
    secret: ByteArray? = null,
    additional: ByteArray? = null,
): ByteArray {
    val builder = Argon2Parameters.Builder(Argon2Parameters.ARGON2_id)
        .withVersion(Argon2Parameters.ARGON2_VERSION_13)
        .withIterations(iterations)
        .withMemoryAsKB(memoryKib)
        .withParallelism(parallelism)
        .withSalt(salt)
    secret?.let(builder::withSecret)
    additional?.let(builder::withAdditional)
    val parameters = builder.build()
    try {
        val out = ByteArray(size)
        Argon2BytesGenerator().apply { init(parameters) }.generateBytes(password, out)
        return out
    } finally {
        parameters.clear()
    }
}
