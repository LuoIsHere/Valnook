package dev.valnook.app

import androidx.activity.ComponentActivity
import androidx.compose.ui.test.ComposeTimeoutException
import androidx.compose.ui.test.junit4.AndroidComposeTestRule
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat

/**
 * Lets a soft keyboard that is coming up for a text field finish doing so, before the test taps away from the field.
 * Leaving a field within milliseconds of focusing it, while the keyboard is still on its way, can leave the keyboard
 * standing with nothing to type into; no one tapping at human speed does that. A device that types with a hardware
 * keyboard shows no soft keyboard, so after [timeoutMillis] the test simply goes on.
 */
fun AndroidComposeTestRule<*, out ComponentActivity>.letKeyboardOpen(timeoutMillis: Long = 3_000) {
    val shown = {
        runOnUiThread {
            ViewCompat.getRootWindowInsets(activity.window.decorView)?.isVisible(WindowInsetsCompat.Type.ime()) == true
        }
    }
    try {
        waitUntil(timeoutMillis) { shown() }
    } catch (_: ComposeTimeoutException) {
        // No soft keyboard on this device.
    }
    waitForIdle()
}
