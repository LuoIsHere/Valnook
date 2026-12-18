package dev.valnook.designsystem

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color

/** How a [GlassSurface] that shows the page behind it is drawn. Surfaces without a backdrop look the same in both. */
enum class GlassStyle {
    /** A near-opaque tint with a faint blurred sample of the page. */
    Classic,

    /** The blurred page itself under a light tint, bent at the rim of a surface that floats over the page. */
    Liquid
}

/** The style in effect, after the user's choice and the system's limits (power saving, contrast) are applied. */
val LocalGlassStyle = staticCompositionLocalOf { GlassStyle.Classic }

/**
 * True for the content of a [GlassSurface] that is drawn as liquid glass. What lies on such a surface is read against
 * the page showing through it, so it takes its colours from [GlassContent] instead of choosing by the style itself.
 */
internal val LocalOnLiquidGlass = staticCompositionLocalOf { false }

/**
 * The colours of what lies on a glass surface, for both styles. The glass controls use them for their own content; a
 * page uses them for what it lays on a bar a control gives it, such as the bar of a [FloatingBarPage].
 */
object GlassContent {
    /**
     * The items that are not the chosen one. On liquid glass they are as strong as the chosen one: the glass keeps
     * the full text colour readable over any page, and no weaker one.
     */
    val quiet: Color
        @Composable get() = MaterialTheme.colorScheme.run { if (LocalOnLiquidGlass.current) onSurface else onSurfaceVariant }

    /**
     * The pane under the chosen item. On liquid glass it lets some of the glass through. Not a plain white film: over
     * a bright page under dark glass that would take the chosen item's name below the contrast the glass itself keeps.
     */
    val pane: Color
        @Composable get() = MaterialTheme.colorScheme.secondaryContainer.let {
            if (LocalOnLiquidGlass.current) it.copy(alpha = 0.6f) else it
        }

    /**
     * A destructive action or a failure, such as delete or a save that failed. On liquid glass the red would sink into
     * a dark page under light glass; the words say it there.
     */
    val danger: Color
        @Composable get() = MaterialTheme.colorScheme.run { if (LocalOnLiquidGlass.current) onSurface else error }
}
