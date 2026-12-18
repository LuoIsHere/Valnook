package dev.valnook.designsystem

import android.app.UiModeManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.PowerManager
import android.view.accessibility.AccessibilityManager
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext

/** A state of the device in which the liquid glass may be drawn as the classic one instead. */
enum class GlassLimit {
    /** Battery saver is on. The user decides whether it switches the glass. */
    PowerSave,

    /** The system's contrast is raised, or high-contrast text is on. Always switches the glass: text must read first. */
    Contrast,
}

object GlassLimits {
    /**
     * Forces the answer of [rememberGlassLimits] when not null. Device tests set it to an empty set, or to the limit a
     * test is about, so the device's own battery and accessibility settings do not decide what they see.
     */
    @Volatile var override: Set<GlassLimit>? = null
}

/**
 * The [GlassLimit]s in effect now, followed while the screen is shown: each change of battery saver or contrast
 * recomposes the readers. Only public interfaces: contrast from API 34, high-contrast text from API 36; older systems
 * report what they can.
 */
@Composable
fun rememberGlassLimits(): Set<GlassLimit> {
    GlassLimits.override?.let { return it }
    val context = LocalContext.current.applicationContext
    var limits by remember(context) { mutableStateOf(readGlassLimits(context)) }
    DisposableEffect(context) {
        val update = { limits = readGlassLimits(context) }
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) = update()
        }
        // A system broadcast reaches a receiver that is not exported.
        context.registerReceiver(receiver, IntentFilter(PowerManager.ACTION_POWER_SAVE_MODE_CHANGED),
            Context.RECEIVER_NOT_EXPORTED)
        val executor = context.mainExecutor
        val uiMode = context.getSystemService(UiModeManager::class.java)
        val contrast = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE && uiMode != null)
            UiModeManager.ContrastChangeListener { update() }.also { uiMode.addContrastChangeListener(executor, it) }
            else null
        val accessibility = context.getSystemService(AccessibilityManager::class.java)
        val text = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.BAKLAVA && accessibility != null)
            AccessibilityManager.HighContrastTextStateChangeListener { update() }
                .also { accessibility.addHighContrastTextStateChangeListener(executor, it) }
            else null
        update()
        onDispose {
            context.unregisterReceiver(receiver)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE && contrast != null)
                uiMode?.removeContrastChangeListener(contrast)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.BAKLAVA && text != null)
                accessibility?.removeHighContrastTextStateChangeListener(text)
        }
    }
    return limits
}

private fun readGlassLimits(context: Context): Set<GlassLimit> = buildSet {
    if (context.getSystemService(PowerManager::class.java)?.isPowerSaveMode == true) add(GlassLimit.PowerSave)
    val contrast = Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE &&
        (context.getSystemService(UiModeManager::class.java)?.contrast ?: 0f) > 0f
    val text = Build.VERSION.SDK_INT >= Build.VERSION_CODES.BAKLAVA &&
        context.getSystemService(AccessibilityManager::class.java)?.isHighContrastTextEnabled == true
    if (contrast || text) add(GlassLimit.Contrast)
}
