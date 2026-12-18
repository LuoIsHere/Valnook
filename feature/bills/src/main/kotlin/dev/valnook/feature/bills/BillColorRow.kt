package dev.valnook.feature.bills

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import dev.valnook.designsystem.billColor
import dev.valnook.domain.model.BillColors

/** The bill colours in one row, for a category or a tag; the chosen one is ringed. */
@Composable internal fun BillColorRow(selected: String, onSelect: (String) -> Unit) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        BillColors.keys.forEach { key ->
            val chosen = key == selected
            Box(Modifier.size(26.dp).clip(CircleShape).background(billColor(key))
                .then(if (chosen) Modifier.border(2.dp, MaterialTheme.colorScheme.onSurface, CircleShape) else Modifier)
                .clickable(role = Role.RadioButton) { onSelect(key) }
                .semantics { this.selected = chosen; contentDescription = key }.testTag("bill-color-$key"))
        }
    }
}
