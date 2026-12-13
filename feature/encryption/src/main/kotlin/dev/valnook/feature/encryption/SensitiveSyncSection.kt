package dev.valnook.feature.encryption

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import dev.valnook.designsystem.GlassCard
import dev.valnook.designsystem.HintMessage
import dev.valnook.designsystem.SectionHeader
import dev.valnook.designsystem.Space
import dev.valnook.designsystem.SwitchRow
import dev.valnook.domain.encryption.BackupEncryptionState

/**
 * What this device's encrypted backups carry besides the data: the card backs, their CVVs only with them, the AI
 * key and the price data keys. The switches work only while encryption is on; while it is off they show off and say why, and in the other
 * states they wait for it to settle. Turning one off says, here beside it, that backups already made still hold it.
 */
@Composable
internal fun SensitiveSyncSection(state: EncryptionUiState, locked: Boolean, vm: EncryptionViewModel) {
    val status = state.status ?: return
    val sync = state.sensitiveSync
    val enabled = status is BackupEncryptionState.On && !locked
    val padding = PaddingValues(0.dp)
    Column(verticalArrangement = Arrangement.spacedBy(Space.xs)) {
        SectionHeader(stringResource(R.string.sensitive_sync_label), null, {})
        GlassCard(Modifier.testTag("sensitive-sync")) {
            Column(Modifier.padding(Space.cardInset), verticalArrangement = Arrangement.spacedBy(Space.md)) {
                SwitchRow(stringResource(R.string.sync_cards_label), sync.cards,
                    { vm.setSensitiveSync(sync.copy(cards = it)) }, Modifier.testTag("sync-cards"),
                    summary = stringResource(R.string.sync_cards_description), enabled = enabled,
                    contentPadding = padding)
                SwitchRow(stringResource(R.string.sync_cvv_label), sync.cvv,
                    { vm.setSensitiveSync(sync.copy(cvv = it)) }, Modifier.padding(start = Space.lg).testTag("sync-cvv"),
                    enabled = enabled && sync.cards, contentPadding = padding)
                HorizontalDivider()
                SwitchRow(stringResource(R.string.sync_ai_key_label), sync.aiKey,
                    { vm.setSensitiveSync(sync.copy(aiKey = it)) }, Modifier.testTag("sync-ai-key"),
                    summary = stringResource(R.string.sync_ai_key_description), enabled = enabled,
                    contentPadding = padding)
                SwitchRow(stringResource(R.string.sync_quote_keys_label), sync.quoteKeys,
                    { vm.setSensitiveSync(sync.copy(quoteKeys = it)) }, Modifier.testTag("sync-quote-keys"),
                    summary = stringResource(R.string.sync_quote_keys_description), enabled = enabled,
                    contentPadding = padding)
                if (status == BackupEncryptionState.Off) {
                    Text(stringResource(R.string.sync_needs_encryption), Modifier.testTag("sync-needs-encryption"),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                if (state.notice == EncryptionNotice.SYNC_STOPPED) {
                    HintMessage(noticeText(EncryptionNotice.SYNC_STOPPED), Modifier.testTag("sync-stopped"))
                }
            }
        }
    }
}
