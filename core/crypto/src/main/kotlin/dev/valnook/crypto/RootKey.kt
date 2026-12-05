package dev.valnook.crypto

import com.google.crypto.tink.subtle.Hkdf
import java.security.SecureRandom

/**
 * The root key: 32 random bytes that every backup key is derived from. It never leaves the device in the clear; the
 * key file and archive headers carry it only inside locks (see [KeyWrap]).
 *
 * Holds its own copy of the bytes; [close] overwrites them, and any use after that throws [IllegalStateException].
 */
class RootKey private constructor(private val bytes: SecretBytes) : AutoCloseable {

    /** A 32-byte key for [label], one of [Labels] that names a root-key purpose. */
    fun derive(label: String): ByteArray = bytes.read { hkdfSha256(it, label) }

    /** A copy of the raw bytes, for the device's keystore copy and for locking. The caller clears it after use. */
    fun copyBytes(): ByteArray = bytes.copy()

    override fun close() = bytes.close()

    companion object {
        const val SIZE = 32

        fun generate(random: SecureRandom = SecureRandom()): RootKey =
            RootKey(SecretBytes.taking(ByteArray(SIZE).also(random::nextBytes)))

        /** Takes a copy of [bytes]; the caller still owns and clears its array. */
        fun fromBytes(bytes: ByteArray): RootKey {
            if (bytes.size != SIZE) throw IncompatibleFormatException("Root key must be $SIZE bytes")
            return RootKey(SecretBytes(bytes))
        }
    }
}

/**
 * Names one root key: 16 random bytes as 32 lowercase hex characters. Not secret. A new root key always gets a new id,
 * so two devices that both turned encryption on, or a rotated key, are told apart before anything is decrypted.
 */
@JvmInline
value class KeyId private constructor(val hex: String) {
    override fun toString() = hex

    companion object {
        private val FORMAT = Regex("[0-9a-f]{32}")

        fun generate(random: SecureRandom = SecureRandom()): KeyId =
            KeyId(ByteArray(16).also(random::nextBytes).joinToString("") { "%02x".format(it) })

        fun parse(hex: String): KeyId {
            if (!FORMAT.matches(hex)) throw IncompatibleFormatException("Key id must be 32 lowercase hex characters")
            return KeyId(hex)
        }
    }
}

/** HKDF-SHA256 (RFC 5869) with an empty salt, which the RFC defines as 32 zero bytes, and [label] as info. */
internal fun hkdfSha256(ikm: ByteArray, label: String, size: Int = 32): ByteArray =
    hkdfSha256(ikm, ByteArray(0), label.toByteArray(Charsets.US_ASCII), size)

internal fun hkdfSha256(ikm: ByteArray, salt: ByteArray, info: ByteArray, size: Int): ByteArray =
    Hkdf.computeHkdf("HMACSHA256", ikm, salt, info, size)
