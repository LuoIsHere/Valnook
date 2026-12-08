package dev.valnook.domain.encryption

/** How the card backs on this device stand. */
enum class CardBackState {
    /** They open once the user confirms with a fingerprint or the screen lock. Also when there are none. */
    PROTECTED,

    /** No screen lock is set, so none can be opened until one is. */
    NO_SCREEN_LOCK,

    /** Some can never be read again on this device: the key behind them is gone, or their records are damaged. */
    LOST,
}

data class CardBackStatus(
    val state: CardBackState,
    /** Card backs this device can never read again; counted in [CardBackState.NO_SCREEN_LOCK] as well. */
    val lost: Int = 0,
    /**
     * Of those, the ones with a passphrase copy this device can open: any while backup encryption is on, and while it
     * is off those a restore brought with their key file.
     */
    val recoverable: Int = 0,
)

/**
 * Card backs this device can no longer read: brought back from their passphrase copies, or cleared. Real data only.
 */
interface CardBackRecovery {
    /** Checks the card backs now. Needs neither the user nor the screen lock. */
    suspend fun status(): CardBackStatus

    /**
     * Opens the passphrase copies of the lost card backs with [secret], which is cleared. Writes nothing: the user is
     * asked to confirm it is them before [OpenedCardBacks.restore].
     *
     * Works whether backup encryption is on or off: copies a restore brought wait here either way.
     *
     * @throws EncryptionException WRONG_SECRET, NETWORK, KEY_FILE_INVALID, INVALID_RECOVERY_KEY, NOT_ENOUGH_MEMORY and
     *   KEY_STORE_UNAVAILABLE as for other secrets.
     */
    suspend fun open(secret: BackupUnlock): OpenedCardBacks

    /**
     * Deletes the lost card backs and their passphrase copies, which cannot be undone. The cards and their faces
     * stay, with empty backs. Returns how many were deleted.
     */
    suspend fun clearLost(): Int
}

/** Card backs opened from their passphrase copies, held in memory until [restore] writes them back. */
interface OpenedCardBacks {
    /** How many were opened. */
    val count: Int

    /** Lost card backs not among them: no copy, a damaged one, or one the secret does not open. */
    val remaining: Int

    /**
     * Writes them back and returns how many were written; may be called again after a failure.
     *
     * @throws dev.valnook.domain.repository.WalletPrivateException AUTHENTICATION_REQUIRED when the user has not
     *   confirmed it is them within the last minute, NO_SCREEN_LOCK without a screen lock.
     */
    suspend fun restore(): Int
}
