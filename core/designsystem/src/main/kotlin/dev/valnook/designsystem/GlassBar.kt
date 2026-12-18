package dev.valnook.designsystem

import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.TopAppBarColors
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.graphics.Color

/**
 * The title bar's title and buttons, laid over a bar [GlassSurface] given [backdrop]; [content] gets the colours to
 * give the bar, whose own background stays clear. Over liquid glass the page shows through at any brightness, and
 * only the full text colour keeps its contrast there, so the title, every icon and any note take that one colour;
 * over the classic glass the bar keeps its usual colours.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun GlassBarContent(backdrop: GlassBackdrop?, content: @Composable (TopAppBarColors) -> Unit) {
    val liquid = drawsLiquid(backdrop)
    val text = MaterialTheme.colorScheme.onSurface
    val colors = if (liquid) TopAppBarDefaults.topAppBarColors(containerColor = Color.Transparent,
        scrolledContainerColor = Color.Transparent, navigationIconContentColor = text, titleContentColor = text,
        actionIconContentColor = text)
        else TopAppBarDefaults.topAppBarColors(containerColor = Color.Transparent,
            scrolledContainerColor = Color.Transparent)
    CompositionLocalProvider(LocalOnLiquidGlass provides liquid) { content(colors) }
}
