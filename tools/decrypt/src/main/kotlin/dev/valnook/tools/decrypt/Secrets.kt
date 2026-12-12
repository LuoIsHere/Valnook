package dev.valnook.tools.decrypt

import dev.valnook.crypto.PassphrasePolicy
import dev.valnook.crypto.RecoveryKey
import java.io.InputStream
import java.io.InputStreamReader
import java.nio.CharBuffer

/**
 * Where a passphrase or recovery key comes from: the keyboard in normal use, a fixed answer in tests. Never the
 * command line or the environment, which shells keep in history and other users can list.
 */
internal fun interface SecretSource {
    /** What the user typed after [prompt], without the line end; null at the end of input. The caller clears it. */
    fun read(prompt: String): CharArray?
}

/** Reads without echo from the console; without one (input piped in), reads one line from standard input. */
internal object ConsoleSecrets : SecretSource {
    override fun read(prompt: String): CharArray? {
        System.console()?.let { return it.readPassword("%s", prompt) }
        System.err.print(prompt)
        System.err.flush()
        // Piped input is not echoed, so end the prompt line here.
        return readLine(System.`in`).also { System.err.println() }
    }

    /**
     * One line into a char array, so the secret never becomes a String that cannot be cleared. Always read as UTF-8,
     * whatever the platform's charset: secrets are ASCII, and Windows PowerShell may put a byte order mark before
     * what it pipes, which is not part of the secret.
     */
    internal fun readLine(input: InputStream): CharArray? {
        val reader = InputStreamReader(input, Charsets.UTF_8)
        var buffer = CharArray(64)
        var size = 0
        var ended = false
        var first = true
        while (true) {
            val c = reader.read()
            if (first && c == BYTE_ORDER_MARK) {
                first = false
                continue
            }
            first = false
            if (c < 0) {
                ended = true
                break
            }
            if (c == '\n'.code) break
            if (size == buffer.size) {
                val bigger = buffer.copyOf(size * 2)
                buffer.fill('\u0000')
                buffer = bigger
            }
            buffer[size++] = c.toChar()
        }
        if (size > 0 && buffer[size - 1] == '\r') size--
        val line = if (ended && size == 0) null else buffer.copyOf(size)
        buffer.fill('\u0000')
        return line
    }

    private const val BYTE_ORDER_MARK = 0xFEFF
}

/** Asks for the secret that opens a lock: the passphrase, or with `--recovery-key` the recovery key. */
internal class SecretPrompt(private val source: SecretSource, val recovery: Boolean) {
    /**
     * The passphrase, checked against the bytes rule of the format before any slow hashing: 1 to 128 printable ASCII
     * characters, taken as typed (edge spaces count). Anything else cannot be a Valnook passphrase.
     */
    fun passphrase(): CharArray {
        val chars = source.read("Passphrase: ") ?: throw Stop(Exit.USAGE, "No passphrase was entered.")
        val problem = when {
            chars.isEmpty() -> "No passphrase was entered."
            chars.size > PassphrasePolicy.MAX_LENGTH ->
                "A Valnook passphrase has at most ${PassphrasePolicy.MAX_LENGTH} characters."
            chars.any { it !in ' '..'~' } -> "A Valnook passphrase uses only English letters, digits, spaces and ASCII " +
                "symbols, and this one has another character. Check the keyboard layout and the input method."
            else -> null
        }
        if (problem != null) {
            chars.fill('\u0000')
            throw Stop(Exit.USAGE, problem)
        }
        return chars
    }

    /** The recovery key; case, spaces and dashes do not matter, as in the app. */
    fun recoveryKey(): RecoveryKey {
        val chars = source.read("Recovery key: ") ?: throw Stop(Exit.USAGE, "No recovery key was entered.")
        try {
            return RecoveryKey.parse(CharBuffer.wrap(chars)) ?: throw Stop(Exit.USAGE,
                "That is not a Valnook recovery key, which has 55 characters in 11 groups of five. Check it for typos.")
        } finally {
            chars.fill('\u0000')
        }
    }
}
