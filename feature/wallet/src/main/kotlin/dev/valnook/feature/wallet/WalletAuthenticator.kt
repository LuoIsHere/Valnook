package dev.valnook.feature.wallet

import androidx.compose.runtime.staticCompositionLocalOf

/** What came of asking the user to confirm it is them. */
enum class WalletAuthentication {
    CONFIRMED,
    /** The user closed the prompt: nothing is reported, the details stay closed and an open draft stays open. */
    CANCELLED,
    /** No screen lock is set, so there is nothing to confirm with. */
    NO_SCREEN_LOCK,
    /** The prompt could not be shown or finished, for example after too many attempts. */
    FAILED,
}

/**
 * Asks the user to confirm it is them, with a fingerprint or the screen lock, when the private details need it. The
 * app shows the system prompt; tests provide their own. Cancelling the calling coroutine closes the prompt.
 */
fun interface WalletAuthenticator {
    suspend fun authenticate(): WalletAuthentication
}

/** The wallet's authenticator. Null where none is provided: details that need one then fail to open, explained. */
val LocalWalletAuthenticator = staticCompositionLocalOf<WalletAuthenticator?> { null }
