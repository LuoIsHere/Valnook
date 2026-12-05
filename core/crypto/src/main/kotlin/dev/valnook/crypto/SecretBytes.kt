package dev.valnook.crypto

/**
 * Key bytes that one owner holds and clears. Every key type in this module keeps its bytes here, so a key used after
 * [close] fails loudly instead of quietly working with 32 zero bytes, which would make it an unkeyed key that still
 * encrypts and signs without error.
 *
 * Not thread-safe: an owner that is shared between threads must not be closed while another thread reads it.
 */
internal class SecretBytes(bytes: ByteArray) : AutoCloseable {
    private val value = bytes.copyOf()
    private var closed = false

    val size: Int get() = value.size

    /**
     * Runs [block] on the bytes themselves, not a copy: [block] must not keep or change them.
     *
     * @throws IllegalStateException after [close].
     */
    fun <T> read(block: (ByteArray) -> T): T {
        check(!closed) { "Key used after it was closed" }
        return block(value)
    }

    /** A copy the caller clears. @throws IllegalStateException after [close]. */
    fun copy(): ByteArray = read { it.copyOf() }

    /** Clears the bytes; later reads throw. Closing again does nothing. */
    override fun close() {
        value.fill(0)
        closed = true
    }

    companion object {
        /** Takes over [bytes]: keeps a copy and clears the array passed in. */
        fun taking(bytes: ByteArray): SecretBytes = try {
            SecretBytes(bytes)
        } finally {
            bytes.fill(0)
        }
    }
}
