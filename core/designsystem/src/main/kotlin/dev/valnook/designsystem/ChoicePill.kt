package dev.valnook.designsystem

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp

/**
 * A small filled pill with one line of words, such as a bill's account or time, or a card's view. A selected one is
 * filled a step lighter and its words are at full strength. It stays opaque on a glowing page, as every control's fill
 * does, so it reads the same on any card.
 *
 * As wide as its words. As a [Role.Button] it is 30 dp high whatever script its words are in (Latin and CJK lines
 * differ), so a row of them lines up; as a [Role.Tab], one of a view's tabs, it is at least 32 dp and grows with them.
 */
@Composable
fun ChoicePill(text: String, selected: Boolean, onClick: () -> Unit, modifier: Modifier = Modifier,
    role: Role = Role.Button) {
    val colors = MaterialTheme.colorScheme
    Box(modifier.then(if (role == Role.Tab) Modifier.heightIn(min = 32.dp) else Modifier.height(30.dp))
        .clip(RoundedCornerShape(50))
        .background(if (selected) colors.surfaceContainerHighest else colors.surfaceContainerHigh)
        .clickable(role = role, onClick = onClick).semantics { this.selected = selected }
        .padding(horizontal = 12.dp), contentAlignment = Alignment.Center) {
        Text(text, style = MaterialTheme.typography.labelMedium, maxLines = 1,
            color = if (selected) colors.onSurface else colors.onSurfaceVariant)
    }
}
