package dev.valnook.crypto

import com.google.crypto.tink.subtle.X25519
import java.security.InvalidKeyException

/**
 * The wallet key pair: an X25519 key pair for HPKE (X25519, HKDF-SHA256, AES-256-GCM) that will protect the
 * passphrase copies of card backs. The public key sits in the key file in the clear, covered by its signature; the
 * private key sits there only locked by the passphrase and by the recovery key. The device's keystore copy of the root
 * key can never open it, so an unlocked phone alone does not reveal card backs.
 *
 * Holds its own copy of the private key; [close] overwrites it, and any use after that throws [IllegalStateException].
 */
class WalletKeyPair private constructor(publicKey: ByteArray, private val privateKey: SecretBytes) : AutoCloseable {
    private val public = publicKey.copyOf()

    val publicKey: ByteArray get() = public.copyOf()

    /** Locks the private key for the key file. */
    fun lock(secret: WrappingSecret, keyId: KeyId): ByteArray =
        privateKey.read { KeyWrap.seal(secret, WrapPurpose.WALLET, keyId, it) }

    override fun close() = privateKey.close()

    companion object {
        const val KEY_SIZE = 32

        fun generate(): WalletKeyPair {
            val private = X25519.generatePrivateKey()
            try {
                return WalletKeyPair(X25519.publicFromPrivate(private), SecretBytes(private))
            } finally {
                private.fill(0)
            }
        }

        /**
         * Opens the private key locked in [file] with [secret] and pairs it with the file's public key.
         *
         * @throws WrongSecretException when [secret] does not open the lock.
         * @throws CorruptedDataException when the opened private key does not belong to the file's public key.
         */
        fun open(file: KeyFile, secret: WrappingSecret): WalletKeyPair {
            val private = KeyWrap.open(secret, WrapPurpose.WALLET, file.keyId, file.walletLock(secret))
            try {
                if (private.size != KEY_SIZE) throw CorruptedDataException()
                val public = try {
                    X25519.publicFromPrivate(private)
                } catch (e: InvalidKeyException) {
                    throw CorruptedDataException(e)
                }
                if (!public.contentEquals(file.walletPublicKey)) throw CorruptedDataException()
                return WalletKeyPair(public, SecretBytes(private))
            } finally {
                private.fill(0)
            }
        }
    }
}
