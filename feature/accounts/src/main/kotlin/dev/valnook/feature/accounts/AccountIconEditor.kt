package dev.valnook.feature.accounts

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import dev.valnook.designsystem.*
import dev.valnook.domain.model.*

@Composable
internal fun AccountIconEditor(state: AccountEditUiState, enabled: Boolean,
    onSymbol: (String) -> Unit, onPickImage: () -> Unit) {
    var expanded by rememberSaveable { mutableStateOf(false) }
    val change = stringResource(R.string.account_icon_change)
    // The avatar itself opens the picker; the pen only says that it can.
    Box(Modifier.fillMaxWidth().padding(vertical = 4.dp), contentAlignment = Alignment.Center) {
        Box {
            Box(Modifier.testTag("account-icon-edit").clip(CircleShape)
                .clickable(enabled = enabled, role = Role.Button, onClickLabel = change) { expanded = true }
                .semantics { contentDescription = change }) {
                AccountAvatar(state.icon.symbol, state.icon.imageKey, size = 76.dp, preview = state.iconImage,
                    modifier = Modifier.testTag("account-icon-preview"))
            }
            // A ring of the page itself sets the pen apart from the avatar, glowing page included.
            if (enabled) Box(Modifier.align(Alignment.BottomEnd).size(26.dp).clip(CircleShape)
                .pageBackground(rememberPageBackground()).padding(2.dp)) {
                Surface(Modifier.fillMaxSize(), shape = CircleShape, color = MaterialTheme.colorScheme.surfaceContainerLow) {
                    Box(contentAlignment = Alignment.Center) {
                        FaIcon(FaIcons.pen, null, Modifier.size(11.dp), MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
        }
    }
    val maximumGridHeight = with(LocalDensity.current) { LocalWindowInfo.current.containerSize.height.toDp() } * .42f
    AnimatedGlassDialog(expanded, { expanded = false }) {
        DialogCard(stringResource(R.string.account_icon_title), Modifier.testTag("account-icon-dialog")) {
            PrimaryButton({ expanded = false; onPickImage() }, enabled = expanded && enabled,
                modifier = Modifier.fillMaxWidth().testTag("account-icon-photo")) {
                Text(stringResource(R.string.account_icon_photo))
            }
            val symbols = AccountSymbols.keys.toList()
            val labels = stringResource(R.string.account_icon_labels).split("|")
            LazyVerticalGrid(GridCells.Adaptive(56.dp), Modifier.fillMaxWidth()
                .heightIn(max = maximumGridHeight)) {
                itemsIndexed(symbols, key = { _, symbol -> symbol }) { index, symbol ->
                    val selected = state.icon.type == AccountIconType.SYMBOL && state.icon.value == symbol
                    Box(Modifier.padding(3.dp).sizeIn(minHeight = 56.dp).clip(CircleShape)
                        .testTag("account-symbol-$symbol")
                        .selectable(selected, enabled = expanded && enabled, role = Role.RadioButton) {
                            onSymbol(symbol); expanded = false
                        }.semantics { contentDescription = labels.getOrElse(index) { symbol } },
                        contentAlignment = Alignment.Center) {
                        Surface(shape = CircleShape, color = if (selected) MaterialTheme.colorScheme.secondaryContainer
                            else MaterialTheme.colorScheme.surfaceContainerLow) {
                            Box(Modifier.padding(7.dp)) { AccountAvatar(symbol, imageKey = null, size = 34.dp) }
                        }
                        if (selected) SelectedIcon(Modifier.align(Alignment.BottomEnd).size(12.dp))
                    }
                }
            }
            // Reset sits at the start, apart from Cancel.
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                TextButton({ onSymbol("account_balance"); expanded = false }, enabled = expanded && enabled) {
                    Text(stringResource(R.string.account_icon_reset))
                }
                TextButton({ expanded = false }) { Text(stringResource(R.string.account_order_cancel)) }
            }
        }
    }
}
