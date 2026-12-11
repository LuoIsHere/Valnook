package dev.valnook.tools.decrypt

import dev.valnook.crypto.CorruptedDataException
import dev.valnook.crypto.KdfParams
import dev.valnook.crypto.KeyFile
import dev.valnook.crypto.KeyId
import dev.valnook.crypto.KeyWrap
import dev.valnook.crypto.Passphrase
import dev.valnook.crypto.RootKey
import dev.valnook.crypto.WalletKeyPair
import dev.valnook.crypto.WrappingSecret
import dev.valnook.crypto.WrongSecretException

/**
 * The root key the user's passphrase or recovery key opened, with that secret kept until [close] for the other locks
 * of the same key: the card key pair in a key file. The passphrase is hashed once; again only for a lock made with
 * other Argon2 parameters.
 */
internal class Unlocked private constructor(
    val root: RootKey,
    private val secret: WrappingSecret,
    /** The parameters [secret] was derived with; null for a recovery key. */
    private val kdf: KdfParams?,
    private val passphrase: CharArray?,
) : AutoCloseable {
    /**
     * The card key pair [file] locks. [file] must belong to [root] and be checked with it: a pair the same secret
     * does not open means the file was not made with it, which is damage, not a wrong secret.
     */
    fun walletPair(file: KeyFile): WalletKeyPair = try {
        if (passphrase == null || file.kdf == kdf) {
            WalletKeyPair.open(file, secret)
        } else {
            Passphrase.derive(passphrase, file.kdf).use { WalletKeyPair.open(file, it) }
        }
    } catch (e: WrongSecretException) {
        throw CorruptedDataException(e)
    }

    override fun close() {
        root.close()
        secret.close()
        passphrase?.fill('\u0000')
    }

    companion object {
        /**
         * Asks [prompt] for the secret and opens the root key [keyId] from the lock it needs: [passphraseLock], made
         * with [kdf], or [recoveryLock].
         *
         * @throws WrongSecretException when the secret does not open the lock.
         */
        fun open(prompt: SecretPrompt, keyId: KeyId, kdf: KdfParams, passphraseLock: ByteArray,
            recoveryLock: ByteArray): Unlocked {
            if (prompt.recovery) {
                val key = prompt.recoveryKey()
                return closingOnError(key) { Unlocked(KeyWrap.openRoot(key, keyId, recoveryLock), key, null, null) }
            }
            val chars = prompt.passphrase()
            try {
                val key = Passphrase.derive(chars, kdf)
                return closingOnError(key) { Unlocked(KeyWrap.openRoot(key, keyId, passphraseLock), key, kdf, chars) }
            } catch (e: Throwable) {
                chars.fill('\u0000')
                throw e
            }
        }

        private inline fun <T> closingOnError(resource: AutoCloseable, block: () -> T): T = try {
            block()
        } catch (e: Throwable) {
            resource.close()
            throw e
        }
    }
}
