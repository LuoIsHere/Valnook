package dev.valnook.app

import androidx.activity.ComponentActivity
import androidx.activity.enableEdgeToEdge
import androidx.compose.ui.test.junit4.AndroidComposeTestRule

/**
 * Lays the bare test activity out the way MainActivity lays out the app: drawn behind the system bars, with no scrim
 * forced behind the navigation bar. Tests that render their own content use it instead of starting the whole app, so
 * insets, bar colours and screenshots stay the same. Call it once the activity has started, before setting content.
 */
fun AndroidComposeTestRule<*, out ComponentActivity>.useAppWindow() = runOnUiThread {
    activity.enableEdgeToEdge()
    activity.window.isNavigationBarContrastEnforced = false
}
