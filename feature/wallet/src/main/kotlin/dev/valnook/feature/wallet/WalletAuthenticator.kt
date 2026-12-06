package dev.valnook.feature.wallet

import androidx.compose.runtime.staticCompositionLocalOf
import dev.valnook.domain.repository.WalletAuthenticator

/** The wallet's authenticator. Null where none is provided: details that need one then fail to open, explained. */
val LocalWalletAuthenticator = staticCompositionLocalOf<WalletAuthenticator?> { null }
