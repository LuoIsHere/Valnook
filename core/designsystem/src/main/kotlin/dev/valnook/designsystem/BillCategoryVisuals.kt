package dev.valnook.designsystem

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.valnook.core.designsystem.R
import dev.valnook.domain.model.BillCategory

/** Each category colour as (light, dark) so icons keep their contrast in both themes. */
private val palette = mapOf(
    "red" to (Color(0xFFD64545) to Color(0xFFFF8A80)),
    "orange" to (Color(0xFFE07B28) to Color(0xFFFFB067)),
    "amber" to (Color(0xFFC79200) to Color(0xFFFFD54F)),
    "green" to (Color(0xFF2E8B57) to Color(0xFF7FD8A2)),
    "teal" to (Color(0xFF14877F) to Color(0xFF6FD6CC)),
    "cyan" to (Color(0xFF1385A8) to Color(0xFF7CD0EA)),
    "blue" to (Color(0xFF3466C8) to Color(0xFF8FB1FF)),
    "indigo" to (Color(0xFF5A4FC4) to Color(0xFFA9A1FF)),
    "purple" to (Color(0xFF8A47B8) to Color(0xFFD3A6F2)),
    "pink" to (Color(0xFFC8457E) to Color(0xFFF79BC2)),
    "brown" to (Color(0xFF8D6346) to Color(0xFFD6B396)),
    "grey" to (Color(0xFF6E6E76) to Color(0xFFB9B9C2)),
)

@Composable internal fun isDarkTheme(): Boolean = MaterialTheme.colorScheme.background.luminance() < 0.5f

@Composable fun billColor(key: String): Color {
    val pair = palette[key] ?: palette.getValue("grey")
    return if (isDarkTheme()) pair.second else pair.first
}

/** The category's icon on a soft disc of its colour; a filled disc when [selected]. */
@Composable fun CategoryIcon(iconKey: String, colorKey: String, modifier: Modifier = Modifier, size: Dp = 40.dp,
    selected: Boolean = false) {
    val color = billColor(colorKey)
    Box(modifier.size(size).background(if (selected) color else color.copy(alpha = 0.16f), CircleShape),
        contentAlignment = Alignment.Center) {
        Icon(painterResource(BillIcons.resource(iconKey)), contentDescription = null, modifier = Modifier.size(size * 0.48f),
            tint = if (selected) (if (isDarkTheme()) Color(0xFF16161A) else Color.White) else color)
    }
}

/** Whether names follow English, the app's own language as resolved for this screen. */
@Composable fun englishNames(): Boolean = LocalConfiguration.current.locales[0].language != "zh"

@Composable fun categoryName(category: BillCategory?): String =
    category?.name(englishNames())?.takeIf { it.isNotEmpty() } ?: stringResource(R.string.bill_category_missing)
