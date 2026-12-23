package dev.valnook.designsystem

import androidx.compose.foundation.BorderStroke
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SelectableChipColors
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.unit.dp

/**
 * Shared filter chip with clear selected-state contrast in both light and dark themes.
 *
 * LightColors.secondaryContainer stays white for CapsuleChoiceRow, so raw Material FilterChip
 * selections blend into light sheets and cards. Use this wrapper across the app instead.
 */
@Composable
fun ValnookFilterChip(
    selected: Boolean,
    onClick: () -> Unit,
    label: @Composable () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    leadingIcon: @Composable (() -> Unit)? = null,
    trailingIcon: @Composable (() -> Unit)? = null,
    colors: SelectableChipColors = valnookFilterChipColors(),
    border: BorderStroke? = valnookFilterChipBorder(enabled = enabled, selected = selected),
) {
    FilterChip(
        selected = selected,
        onClick = onClick,
        label = label,
        modifier = modifier,
        enabled = enabled,
        leadingIcon = leadingIcon,
        trailingIcon = trailingIcon,
        colors = colors,
        border = border,
    )
}

/**
 * Default chip colors that stay distinct on page backgrounds, glass cards, and light bottom sheets.
 * When [floating] is true (for example inside a translucent overlay row over scrolling content),
 * container fills keep a higher opacity so text stays legible.
 */
@Composable
fun valnookFilterChipColors(floating: Boolean = false): SelectableChipColors {
    val colors = MaterialTheme.colorScheme
    val dark = colors.background.luminance() < 0.5f
    val unselectedContainer = if (floating) {
        colors.surfaceContainerLow.copy(alpha = if (dark) 0.78f else 0.88f)
    } else {
        Color.Transparent
    }
    val selectedContainer = if (floating) {
        colors.primary.copy(alpha = if (dark) 0.92f else 0.96f)
    } else {
        colors.primary
    }
    val selectedContent = colors.onPrimary
    return FilterChipDefaults.filterChipColors(
        containerColor = unselectedContainer,
        labelColor = colors.onSurfaceVariant,
        iconColor = colors.onSurfaceVariant,
        disabledContainerColor = Color.Transparent,
        disabledLabelColor = colors.onSurface.copy(alpha = 0.38f),
        disabledLeadingIconColor = colors.onSurface.copy(alpha = 0.38f),
        disabledTrailingIconColor = colors.onSurface.copy(alpha = 0.38f),
        selectedContainerColor = selectedContainer,
        selectedLabelColor = selectedContent,
        selectedLeadingIconColor = selectedContent,
        selectedTrailingIconColor = selectedContent,
        disabledSelectedContainerColor = colors.onSurface.copy(alpha = 0.12f),
    )
}

/**
 * Default border for [ValnookFilterChip]. Selected chips drop their outline because their filled
 * primary container already defines the edge.
 */
@Composable
fun valnookFilterChipBorder(
    enabled: Boolean,
    selected: Boolean,
    borderColor: Color = MaterialTheme.colorScheme.outlineVariant,
    selectedBorderColor: Color = Color.Transparent,
): BorderStroke? = FilterChipDefaults.filterChipBorder(
    enabled = enabled,
    selected = selected,
    borderColor = borderColor,
    selectedBorderColor = selectedBorderColor,
    disabledBorderColor = borderColor.copy(alpha = 0.38f),
    borderWidth = 1.dp,
    selectedBorderWidth = if (selectedBorderColor == Color.Transparent) 0.dp else 1.dp,
)

/**
 * Colors for a tag-tinted [ValnookFilterChip] using the shared tag pill fill so light and dark
 * themes preserve WCAG AA label contrast while showing the tag's own hue.
 */
@Composable
fun valnookTagChipColors(tagColor: Color): SelectableChipColors {
    val colors = MaterialTheme.colorScheme
    val dark = colors.background.luminance() < 0.5f
    val fill = tagPillFill(tagColor, dark)
    val text = tagPillText(dark)
    return FilterChipDefaults.filterChipColors(
        containerColor = Color.Transparent,
        labelColor = colors.onSurfaceVariant,
        iconColor = colors.onSurfaceVariant,
        selectedContainerColor = fill,
        selectedLabelColor = text,
        selectedLeadingIconColor = text,
        selectedTrailingIconColor = text,
        disabledContainerColor = Color.Transparent,
        disabledLabelColor = colors.onSurface.copy(alpha = 0.38f),
        disabledSelectedContainerColor = fill.copy(alpha = 0.6f),
    )
}
