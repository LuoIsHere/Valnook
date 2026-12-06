package dev.valnook.feature.wallet

import android.app.Activity
import android.app.KeyguardManager
import android.hardware.biometrics.BiometricManager.Authenticators
import android.hardware.biometrics.BiometricPrompt
import android.os.CancellationSignal
import androidx.annotation.StringRes
import dev.valnook.domain.repository.WalletAuthentication
import dev.valnook.domain.repository.WalletAuthenticator
import kotlin.coroutines.resume
import kotlinx.coroutines.suspendCancellableCoroutine

/**
 * The system prompt over [activity]: a biometric of the [authenticators] class or the screen lock, whichever the user
 * picks. Call it on the main thread, as the wallet's state does. The prompt only pauses the activity, so the details
 * are not concealed by it; cancelling the caller closes it.
 *
 * Card backs keep the default, strong biometrics only: only those can release the card key. A gate that guards no key
 * may allow weak ones (most face unlock) as well.
 */
class SystemWalletAuthenticator(
    private val activity: Activity,
    private val authenticators: Int = Authenticators.BIOMETRIC_STRONG or Authenticators.DEVICE_CREDENTIAL,
    @param:StringRes private val title: Int = R.string.wallet_private_confirm_title,
) : WalletAuthenticator {
    override suspend fun authenticate(): WalletAuthentication {
        if (!activity.getSystemService(KeyguardManager::class.java).isDeviceSecure) {
            return WalletAuthentication.NO_SCREEN_LOCK
        }
        return suspendCancellableCoroutine { continuation ->
            val signal = CancellationSignal()
            continuation.invokeOnCancellation { signal.cancel() }
            val prompt = BiometricPrompt.Builder(activity)
                .setTitle(activity.getString(title))
                .setAllowedAuthenticators(authenticators)
                .build()
            // Exactly one of these ends the prompt; a finger not recognised leaves it open for another try.
            prompt.authenticate(signal, activity.mainExecutor, object : BiometricPrompt.AuthenticationCallback() {
                override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                    if (continuation.isActive) continuation.resume(WalletAuthentication.CONFIRMED)
                }

                override fun onAuthenticationError(errorCode: Int, errString: CharSequence?) {
                    if (continuation.isActive) continuation.resume(outcome(errorCode))
                }
            })
        }
    }

    private fun outcome(errorCode: Int): WalletAuthentication = when (errorCode) {
        BiometricPrompt.BIOMETRIC_ERROR_USER_CANCELED, BiometricPrompt.BIOMETRIC_ERROR_CANCELED ->
            WalletAuthentication.CANCELLED
        // The lock was removed while the prompt was open.
        BiometricPrompt.BIOMETRIC_ERROR_NO_DEVICE_CREDENTIAL -> WalletAuthentication.NO_SCREEN_LOCK
        // Timeout, lockout, unavailable hardware and the rest: the system ended the prompt, not the user, so it is
        // reported rather than taken for a cancel.
        else -> WalletAuthentication.FAILED
    }
}
