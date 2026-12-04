package dev.valnook.crypto

import com.google.crypto.tink.subtle.AesGcmJce
import java.security.GeneralSecurityException

/** What a lock holds. Each purpose has its own key and label per secret, so a lock opens only for its purpose. */
enum class WrapPurpose { ROOT, WALLET }

/** A secret the user holds that can lock and unlock keys: a [PassphraseKey] or a [RecoveryKey]. */
sealed class WrappingSecret : AutoCloseable {
    /** The label from [Labels] for [purpose]: the HKDF info for the wrapping key and the purpose in associated data. */
    internal abstract fun label(purpose: WrapPurpose): String

    /** A fresh 32-byte AES key for [purpose]; the caller clears it. */
    internal abstract fun wrappingKey(purpose: WrapPurpose): ByteArray
}

/**
 * Locks a key (the root key, the wallet private key) with a [WrappingSecret].
 *
 * Lock format, fixed by the backup format: AES-256-GCM, output = 12-byte random IV || ciphertext || 16-byte tag
 * (Tink's AesGcmJce layout). Associated data = ASCII label || 0x00 || ASCII key id hex, binding each lock to one
 * secret type, one purpose and one root key, so a lock copied to another field or another key file never opens.
 */
object KeyWrap {
    private const val IV_SIZE = 12
    private const val TAG_SIZE = 16

    /** The size of a lock holding a root key. */
    const val ROOT_LOCK_SIZE = IV_SIZE + RootKey.SIZE + TAG_SIZE

    /** The size of a lock holding a wallet private key. */
    const val WALLET_LOCK_SIZE = IV_SIZE + WalletKeyPair.KEY_SIZE + TAG_SIZE

    fun seal(secret: WrappingSecret, purpose: WrapPurpose, keyId: KeyId, plaintext: ByteArray): ByteArray =
        withAead(secret, purpose) { it.encrypt(plaintext, associatedData(secret.label(purpose), keyId)) }

    /**
     * @throws WrongSecretException when [secret] is not the one the lock was made with, or the lock or its binding
     *   (purpose, key id) was changed.
     * @throws IncompatibleFormatException when [sealed] is too short to be a lock.
     */
    fun open(secret: WrappingSecret, purpose: WrapPurpose, keyId: KeyId, sealed: ByteArray): ByteArray {
        if (sealed.size < IV_SIZE + TAG_SIZE + 1) throw IncompatibleFormatException("Lock is too short")
        return withAead(secret, purpose) {
            try {
                it.decrypt(sealed, associatedData(secret.label(purpose), keyId))
            } catch (_: GeneralSecurityException) {
                throw WrongSecretException()
            }
        }
    }

    fun sealRoot(secret: WrappingSecret, keyId: KeyId, root: RootKey): ByteArray {
        val bytes = root.copyBytes()
        try {
            return seal(secret, WrapPurpose.ROOT, keyId, bytes)
        } finally {
            bytes.fill(0)
        }
    }

    fun openRoot(secret: WrappingSecret, keyId: KeyId, sealed: ByteArray): RootKey {
        val bytes = open(secret, WrapPurpose.ROOT, keyId, sealed)
        try {
            return RootKey.fromBytes(bytes)
        } finally {
            bytes.fill(0)
        }
    }

    private inline fun <T> withAead(secret: WrappingSecret, purpose: WrapPurpose, block: (AesGcmJce) -> T): T {
        val key = secret.wrappingKey(purpose)
        try {
            return block(AesGcmJce(key))
        } finally {
            key.fill(0)
        }
    }

    private fun associatedData(label: String, keyId: KeyId): ByteArray =
        label.toByteArray(Charsets.US_ASCII) + byteArrayOf(0) + keyId.hex.toByteArray(Charsets.US_ASCII)
}
