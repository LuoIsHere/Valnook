package dev.valnook.data.encryption

import dev.valnook.crypto.CorruptedDataException
import dev.valnook.crypto.KdfMemoryException
import dev.valnook.crypto.KeyFile
import dev.valnook.crypto.KeyId
import dev.valnook.crypto.Passphrase
import dev.valnook.crypto.RecoveryKey
import dev.valnook.crypto.WalletCopy
import dev.valnook.crypto.WalletKeyPair
import dev.valnook.crypto.WrappingSecret
import dev.valnook.crypto.WrongSecretException
import dev.valnook.data.cloud.CloudBackupCoordinator
import dev.valnook.data.cloud.DriveRequestException
import dev.valnook.data.repository.LocalWalletPrivateRepository
import dev.valnook.data.repository.LostWalletBack
import dev.valnook.data.repository.RestoredBack
import dev.valnook.data.repository.WalletCopySections
import dev.valnook.domain.cloud.CloudBackupException
import dev.valnook.domain.encryption.BackupUnlock
import dev.valnook.domain.encryption.CardBackRecovery
import dev.valnook.domain.encryption.CardBackStatus
import dev.valnook.domain.encryption.OpenedCardBacks
import dev.valnook.domain.encryption.EncryptionError
import dev.valnook.domain.encryption.EncryptionException
import java.io.IOException
import java.nio.CharBuffer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Brings back card backs whose primary record this device can never read again (see
 * [LocalWalletPrivateRepository.lostBacks]) from their passphrase copies.
 *
 * In two steps, so the user can be asked to confirm it is them in between: [open] derives the secret and opens the
 * copies in memory, writing nothing; [OpenedWalletBacks.restore] writes them back. A copy opens with the key file this
 * device has for its key id (the one in use, one kept for older copies, or one a restored backup carried). When the
 * secret does not open that, the key file in OneDrive is tried: another device may have changed the passphrase or the
 * recovery key since this device last saw it. Backup encryption need not be on: copies a restore brought stay until
 * they are brought back (see [LocalWalletPrivateRepository.adoptCopies]).
 */
class WalletRecovery internal constructor(
    private val keys: BackupKeyStore,
    private val cloud: CloudBackupCoordinator,
    private val wallet: LocalWalletPrivateRepository,
) : CardBackRecovery {
    override suspend fun status(): CardBackStatus = wallet.cardBackStatus()

    override suspend fun clearLost(): Int = wallet.clearLostBacks()

    /**
     * Opens the copies of the lost card backs with [secret], which is cleared. Lost backs with no copy, a damaged one,
     * or one sealed to a key the secret does not open are left out and counted in [OpenedWalletBacks.remaining].
     *
     * @throws EncryptionException WRONG_SECRET when the secret opens none of the key files the copies need, here or
     *   in OneDrive; NETWORK when it does not open this device's file
     *   and OneDrive, which may hold a newer one, could not be reached; KEY_FILE_INVALID when the file in OneDrive is
     *   not signed by its key; INVALID_RECOVERY_KEY and NOT_ENOUGH_MEMORY as elsewhere; KEY_STORE_UNAVAILABLE when
     *   the card backs could not be checked just now.
     */
    override suspend fun open(secret: BackupUnlock): OpenedWalletBacks = try {
        val lost = try {
            wallet.lostBacks()
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            throw EncryptionException(EncryptionError.KEY_STORE_UNAVAILABLE, cause = error)
        }
        val needed = lost.mapNotNull { it.copy?.keyId }.toSet()
        val pairs = if (needed.isEmpty()) emptyMap() else pairs(needed, secret)
        try {
            val opened = lost.mapNotNull { back ->
                back.copy?.let { copy -> pairs[copy.keyId]?.let { openCopy(back, copy, it) } }
            }
            OpenedWalletBacks(wallet, opened, lost.size - opened.size)
        } finally {
            pairs.values.forEach { it.close() }
        }
    } finally {
        secret.clear()
    }

    /** The card key pairs of [needed] that [secret] opens; throws when it opens none. */
    private suspend fun pairs(needed: Set<KeyId>, secret: BackupUnlock): Map<KeyId, WalletKeyPair> {
        val recovery = (secret as? BackupUnlock.RecoveryKey)?.let {
            RecoveryKey.parse(CharBuffer.wrap(it.chars)) ?: fail(EncryptionError.INVALID_RECOVERY_KEY)
        }
        val pairs = mutableMapOf<KeyId, WalletKeyPair>()
        try {
            for (keyId in needed) {
                val file = keys.walletKeyFile(keyId) ?: continue
                openPair(file, secret, recovery)?.let { pairs[keyId] = it }
            }
            if (pairs.size < needed.size) {
                val fromOneDrive = try {
                    fromOneDrive(needed - pairs.keys, secret, recovery)
                } catch (error: EncryptionException) {
                    // Some open already: what OneDrive could have added is counted as remaining instead.
                    if (pairs.isEmpty()) throw error else null
                }
                fromOneDrive?.let { (keyId, pair) -> pairs[keyId] = pair }
            }
            if (pairs.isEmpty()) fail(EncryptionError.WRONG_SECRET)
            return pairs
        } catch (error: Throwable) {
            pairs.values.forEach { it.close() }
            throw error
        } finally {
            recovery?.close()
        }
    }

    /**
     * The pair in OneDrive's key file when its key id is one of [missing] and [secret] opens it. The file has to be
     * signed by its root key and, when this device has a file with that key id, carry the same card public key.
     */
    private suspend fun fromOneDrive(missing: Set<KeyId>, secret: BackupUnlock,
        recovery: RecoveryKey?): Pair<KeyId, WalletKeyPair>? {
        if (!cloud.folderConnected()) return null
        val remote = cloud.exclusive {
            network { (cloud.keyFolder() ?: fail(EncryptionError.NETWORK)).read() }
        } ?: return null
        val file = runCatching { KeyFile.parse(remote.bytes) }.getOrNull() ?: return null
        if (file.keyId !in missing) return null
        val local = keys.walletKeyFile(file.keyId)
        if (local != null && !local.walletPublicKey.contentEquals(file.walletPublicKey)) return null
        // [secret] already failed [local] (the key id is among the missing). Its locks change only with the passphrase,
        // which always gets a new Argon2 salt, or with the recovery key; where OneDrive's file still has the same, the
        // secret fails it the same way, and another derivation (about a second and 64 MiB) is skipped.
        if (local != null && sameLock(local, file, secret)) return null
        return openPair(file, secret, recovery, signed = true)?.let { file.keyId to it }
    }

    /** Whether [secret] meets the same lock, opened the same way, in [a] and [b]. */
    private fun sameLock(a: KeyFile, b: KeyFile, secret: BackupUnlock): Boolean = when (secret) {
        is BackupUnlock.Passphrase -> a.kdf == b.kdf && a.passphraseRoot.contentEquals(b.passphraseRoot)
        is BackupUnlock.RecoveryKey -> a.recoveryRoot.contentEquals(b.recoveryRoot)
    }

    /** The pair [file] locks, or null when [secret] does not open it. With [signed], its signature is checked too. */
    private suspend fun openPair(file: KeyFile, secret: BackupUnlock, recovery: RecoveryKey?,
        signed: Boolean = false): WalletKeyPair? = withContext(Dispatchers.Default) {
        try {
            when (secret) {
                is BackupUnlock.Passphrase ->
                    Passphrase.derive(secret.chars, file.kdf).use { unlockPair(file, it, signed) }
                is BackupUnlock.RecoveryKey -> unlockPair(file, checkNotNull(recovery), signed)
            }
        } catch (error: WrongSecretException) {
            null
        } catch (error: KdfMemoryException) {
            throw EncryptionException(EncryptionError.NOT_ENOUGH_MEMORY, cause = error)
        }
    }

    private fun unlockPair(file: KeyFile, secret: WrappingSecret, signed: Boolean): WalletKeyPair {
        if (signed) file.openRoot(secret).use { if (!file.verify(it)) fail(EncryptionError.KEY_FILE_INVALID) }
        return try {
            WalletKeyPair.open(file, secret)
        } catch (error: CorruptedDataException) {
            throw EncryptionException(EncryptionError.KEY_FILE_INVALID, cause = error)
        }
    }

    /** [copy] opened with [pair]; null when it is not this card's or does not open (damaged). */
    private fun openCopy(back: LostWalletBack, copy: WalletCopy, pair: WalletKeyPair): RestoredBack? {
        if (copy.cardId != back.cardId) return null
        var details: ByteArray? = null
        var cvv: ByteArray? = null
        return try {
            details = copy.open(pair, WalletCopy.Section.DETAILS) ?: return null
            cvv = copy.open(pair, WalletCopy.Section.CVV)
            RestoredBack(back.token, back.cardId, WalletCopySections.content(details, cvv, copy.revision))
        } catch (error: Exception) {
            null
        } finally {
            details?.fill(0)
            cvv?.fill(0)
        }
    }

    /** OneDrive could not be reached or refused: [EncryptionError.NETWORK]. */
    private inline fun <T> network(block: () -> T): T = try {
        block()
    } catch (error: DriveRequestException) {
        throw EncryptionException(EncryptionError.NETWORK, cause = error)
    } catch (error: IOException) {
        throw EncryptionException(EncryptionError.NETWORK, cause = error)
    } catch (error: CloudBackupException) {
        throw EncryptionException(EncryptionError.NETWORK, cause = error)
    }

    private fun BackupUnlock.clear() = when (this) {
        is BackupUnlock.Passphrase -> chars.fill('\u0000')
        is BackupUnlock.RecoveryKey -> chars.fill('\u0000')
    }

    private fun fail(error: EncryptionError): Nothing = throw EncryptionException(error)
}

/** Card backs opened from their passphrase copies, held in memory until [restore] writes them back. */
class OpenedWalletBacks internal constructor(
    private val wallet: LocalWalletPrivateRepository,
    private val backs: List<RestoredBack>,
    /** Lost card backs not among them: no copy, a damaged one, or one sealed to a key the secret did not open. */
    override val remaining: Int,
) : OpenedCardBacks {
    override val count: Int get() = backs.size

    /** Each one is read back and compared. A back that reads again meanwhile is left alone. */
    override suspend fun restore(): Int = wallet.restoreBacks(backs)
}

/** Recovery of [wallet]'s card backs, with the backup keys of [keys] and the OneDrive folder of [cloud]. */
fun createCardBackRecovery(keys: BackupKeyStore, cloud: CloudBackupCoordinator,
    wallet: LocalWalletPrivateRepository): CardBackRecovery = WalletRecovery(keys, cloud, wallet)
