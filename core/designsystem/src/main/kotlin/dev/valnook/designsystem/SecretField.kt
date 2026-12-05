package dev.valnook.designsystem

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import androidx.compose.foundation.layout.size
import androidx.compose.material3.IconButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.InterceptPlatformTextInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.PlatformTextInputInterceptor
import androidx.compose.ui.platform.PlatformTextInputMethodRequest
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import dev.valnook.core.designsystem.R

/** What a [SecretField] takes: a passphrase, or a recovery key shown in a fixed-width font. */
enum class SecretMode { PASSPHRASE, RECOVERY_KEY }

/**
 * The text of one [SecretField]. It is never saved with the screen state, so it is gone after the process ends; the
 * field keeps it only until [clear].
 */
@Stable
class SecretInput {
    internal var text by mutableStateOf("")

    val isEmpty: Boolean get() = text.isEmpty()

    /** A copy of what is typed, for the receiver to clear after use. */
    fun chars(): CharArray = text.toCharArray()

    fun clear() {
        text = ""
    }
}

@Composable
fun rememberSecretInput(): SecretInput = remember { SecretInput() }

/**
 * An input for a passphrase or recovery key: hidden until the eye button shows it, with no autocorrect, suggestions or
 * personalised learning in the keyboard. [onChange] runs after each edit; read the text with [SecretInput.chars].
 */
@OptIn(ExperimentalComposeUiApi::class)
@Composable
fun SecretField(input: SecretInput, label: String, modifier: Modifier = Modifier,
    mode: SecretMode = SecretMode.PASSPHRASE, enabled: Boolean = true, error: String? = null,
    isError: Boolean = error != null, supporting: String? = null, tag: String = "secret-$label",
    onChange: () -> Unit = {}) {
    var shown by remember { mutableStateOf(false) }
    InterceptPlatformTextInput(NoPersonalizedLearning) {
        ValnookTextField(input.text, { input.text = it; onChange() }, modifier, label = label, enabled = enabled,
            error = error, isError = isError, supporting = supporting, password = !shown, keyboardType = KeyboardType.Password,
            autoCorrect = false, monospace = mode == SecretMode.RECOVERY_KEY, tag = tag, trailing = {
                IconButton({ shown = !shown }, Modifier.size(40.dp), enabled = enabled) {
                    FaIcon(if (shown) FaIcons.eyeSlash else FaIcons.eye,
                        stringResource(if (shown) R.string.secret_hide else R.string.secret_show), Modifier.size(18.dp))
                }
            })
    }
}

/** Asks the keyboard not to learn from what is typed (the flag an incognito keyboard mode sets). */
@OptIn(ExperimentalComposeUiApi::class)
private val NoPersonalizedLearning = PlatformTextInputInterceptor { request, next ->
    next.startInputMethod(object : PlatformTextInputMethodRequest {
        override fun createInputConnection(outAttributes: EditorInfo): InputConnection {
            val connection = request.createInputConnection(outAttributes)
            outAttributes.imeOptions = outAttributes.imeOptions or EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
            return connection
        }
    })
}

/**
 * Keeps screenshots, screen recording and the recent-apps preview off the window while this is in the composition,
 * and leaves the flag as it was afterwards when something else had set it.
 */
@Composable
fun SecureWindow() {
    val window = LocalContext.current.findActivity()?.window
    DisposableEffect(window) {
        val alreadySecure = window != null &&
            window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE != 0
        window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        onDispose { if (!alreadySecure) window?.clearFlags(WindowManager.LayoutParams.FLAG_SECURE) }
    }
}

private tailrec fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}
