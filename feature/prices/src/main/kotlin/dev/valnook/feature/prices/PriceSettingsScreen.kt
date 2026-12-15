package dev.valnook.feature.prices

import android.content.ClipboardManager
import android.content.Context
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.valnook.designsystem.CLOSE_FINAL_UTC_HOUR
import dev.valnook.designsystem.DangerButton
import dev.valnook.designsystem.EODHD_RESET_UTC_HOUR
import dev.valnook.designsystem.GlassCard
import dev.valnook.designsystem.PolicyNoticeDialog
import dev.valnook.designsystem.PolicyNoticeTags
import dev.valnook.designsystem.PrimaryButton
import dev.valnook.designsystem.SecondaryButton
import dev.valnook.designsystem.Space
import dev.valnook.designsystem.SwitchRow
import dev.valnook.designsystem.ValnookDialog
import dev.valnook.designsystem.ValnookTextButton
import dev.valnook.designsystem.ValnookTextField
import dev.valnook.designsystem.pageContentPadding
import dev.valnook.designsystem.providerName
import dev.valnook.designsystem.quoteErrorText
import dev.valnook.designsystem.rememberClockFormatter
import dev.valnook.designsystem.shortDateText
import dev.valnook.designsystem.utcHourText
import dev.valnook.domain.quote.QuoteProviderId
import dev.valnook.domain.quote.QuoteSyncError
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

/**
 * Settings -> Price data. Both keys are optional: EODHD for history and other markets, used only when the user acts,
 * and Finnhub for the daily US closes. [onGuide] opens the guide, which the page opens by itself the first time.
 */
@Composable
fun PriceSettingsScreen(vm: PriceSettingsViewModel, onGuide: () -> Unit) {
    val ui by vm.state.collectAsStateWithLifecycle()
    val context = LocalContext.current
    LaunchedEffect(Unit) {
        if (!PriceGuidePrefs.seen(context)) {
            PriceGuidePrefs.markSeen(context)
            onGuide()
        }
    }
    if (!ui.loaded) return
    LazyColumn(Modifier.fillMaxSize().testTag("price-settings"), contentPadding = pageContentPadding(),
        verticalArrangement = Arrangement.spacedBy(Space.md)) {
        if (ui.status.savedKeys.isEmpty()) item {
            Text(stringResource(R.string.prices_guide_hint), Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp))
                .clickable(role = Role.Button, onClick = onGuide).testTag("price-guide-hint")
                .padding(horizontal = Space.sm, vertical = Space.xs),
                style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.primary)
        }
        item {
            KeyCard(QuoteProviderId.EODHD, ui, vm, listOf(stringResource(R.string.prices_eodhd_use),
                stringResource(R.string.prices_eodhd_free))) { EodhdAccount(ui, vm) }
        }
        item {
            KeyCard(QuoteProviderId.FINNHUB, ui, vm, listOf(stringResource(R.string.prices_finnhub_use,
                utcHourText(CLOSE_FINAL_UTC_HOUR)))) { DailyUpdate(ui, vm) }
        }
        item {
            Column(Modifier.padding(horizontal = Space.sm).testTag("price-notes"),
                verticalArrangement = Arrangement.spacedBy(Space.xs)) {
                listOf(R.string.prices_note_accuracy, R.string.prices_note_terms, R.string.prices_note_backup).forEach {
                    Text(stringResource(it), style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
    }
}

@Composable
private fun KeyCard(provider: QuoteProviderId, ui: PriceSettingsUi, vm: PriceSettingsViewModel, notes: List<String>,
    extra: @Composable ColumnScope.() -> Unit) {
    val tag = provider.name.lowercase()
    val context = LocalContext.current
    val draft = ui.drafts[provider].orEmpty()
    val busy = ui.busy == provider
    val enabled = ui.busy == null
    var clearing by remember { mutableStateOf(false) }
    GlassCard(Modifier.testTag("price-$tag")) {
        Column(Modifier.fillMaxWidth().padding(Space.cardInset), verticalArrangement = Arrangement.spacedBy(Space.sm)) {
            Text(providerName(provider), style = MaterialTheme.typography.titleMedium)
            notes.forEach {
                Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            // A key is pasted, never typed: it is long and random, and the field hides it.
            ValnookTextField(draft, {}, label = stringResource(R.string.prices_key_label), readOnly = true,
                password = true, autoCorrect = false, tag = "price-$tag-key",
                placeholder = stringResource(R.string.prices_key_paste_hint),
                supporting = when {
                    busy -> stringResource(R.string.prices_key_checking)
                    draft.isNotEmpty() -> pluralStringResource(R.plurals.prices_key_pasted, draft.length, draft.length)
                    !ui.saved(provider) -> stringResource(R.string.prices_key_none)
                    ui.verified(provider) -> stringResource(R.string.prices_key_verified)
                    else -> stringResource(R.string.prices_key_unchecked)
                },
                error = ui.errors[provider]?.let { keyErrorText(it, ui.saved(provider), draft.isNotEmpty()) })
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(Space.sm)) {
                SecondaryButton(stringResource(R.string.prices_key_paste), {
                    clipboardText(context)?.let { vm.edit(provider, it) }
                }, Modifier.weight(1f).testTag("price-$tag-paste"), enabled = enabled)
                when {
                    draft.isNotEmpty() -> PrimaryButton(stringResource(R.string.prices_key_save), { vm.save(provider) },
                        Modifier.weight(1f).testTag("price-$tag-save"), enabled = enabled)
                    ui.saved(provider) -> SecondaryButton(stringResource(R.string.prices_key_check), { vm.verify(provider) },
                        Modifier.weight(1f).testTag("price-$tag-check"), enabled = enabled)
                }
            }
            if (ui.saved(provider) && draft.isEmpty()) DangerButton(stringResource(R.string.prices_key_clear),
                { clearing = true }, Modifier.fillMaxWidth().testTag("price-$tag-clear"), enabled = enabled)
            extra()
        }
    }
    if (clearing) ClearKeyDialog(provider, { clearing = false }) {
        clearing = false
        vm.clear(provider)
    }
}

/** Why a key could not be saved or checked, and which key is in use now. */
@Composable
private fun keyErrorText(error: QuoteSyncError, saved: Boolean, pasted: Boolean): String = stringResource(when {
    pasted && saved -> R.string.prices_key_kept
    pasted -> R.string.prices_key_not_saved
    else -> R.string.prices_key_saved_unchecked
}, quoteErrorText(error))

@Composable
private fun ClearKeyDialog(provider: QuoteProviderId, onCancel: () -> Unit, onConfirm: () -> Unit) {
    ValnookDialog(onCancel, modifier = Modifier.testTag("price-clear-dialog"),
        title = { Text(stringResource(R.string.prices_key_clear_title, providerName(provider))) },
        text = {
            Text(stringResource(when (provider) {
                QuoteProviderId.EODHD -> R.string.prices_key_clear_eodhd
                QuoteProviderId.FINNHUB -> R.string.prices_key_clear_finnhub
            }), Modifier.testTag("price-clear-text"))
        },
        confirmButton = {
            ValnookTextButton(stringResource(R.string.prices_key_clear_confirm), onConfirm,
                Modifier.testTag("price-clear-ok"), danger = true)
        },
        dismissButton = {
            ValnookTextButton(stringResource(R.string.prices_cancel), onCancel, Modifier.testTag("price-clear-cancel"))
        })
}

/** The first line of text on the clipboard, without spaces; null when there is none. */
private fun clipboardText(context: Context): String? {
    val clip = context.getSystemService(ClipboardManager::class.java)?.primaryClip ?: return null
    if (clip.itemCount == 0) return null
    return clip.getItemAt(0).coerceToText(context)?.toString()?.trim()?.lineSequence()?.firstOrNull()?.trim()
        ?.takeIf { it.isNotEmpty() }
}

@Composable
private fun EodhdAccount(ui: PriceSettingsUi, vm: PriceSettingsViewModel) {
    if (!ui.saved(QuoteProviderId.EODHD)) return
    val account = ui.account
    Row(Modifier.fillMaxWidth().testTag("price-eodhd-account"), horizontalArrangement = Arrangement.spacedBy(Space.sm)) {
        Column(Modifier.weight(1f)) {
            if (account != null) {
                Text(stringResource(if (account.paid) R.string.prices_account_paid else R.string.prices_account_free),
                    style = MaterialTheme.typography.bodyMedium)
                Text(stringResource(R.string.prices_account_usage, account.usedToday, account.dailyLimit,
                    utcHourText(EODHD_RESET_UTC_HOUR)), Modifier.testTag("price-eodhd-usage"),
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                if (account.extraLeft > 0) Text(stringResource(R.string.prices_account_extra, account.extraLeft),
                    Modifier.testTag("price-eodhd-extra"), style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            } else {
                Text(stringResource(if (ui.accountLoading) R.string.prices_account_loading else R.string.prices_account_unknown),
                    Modifier.testTag("price-eodhd-usage"), style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        SecondaryButton(stringResource(R.string.prices_account_refresh), vm::refreshAccount,
            Modifier.testTag("price-eodhd-refresh"), enabled = !ui.accountLoading)
    }
}

/**
 * The daily update's switch, with the note on what it sends the first time it is turned on (until "Don't show
 * again"), and how the last update went.
 */
@Composable
private fun DailyUpdate(ui: PriceSettingsUi, vm: PriceSettingsViewModel) {
    val status = ui.status
    var notice by remember { mutableStateOf(false) }
    val hasKey = ui.saved(QuoteProviderId.FINNHUB)
    SwitchRow(stringResource(R.string.prices_auto_title), status.autoEnabled, { on ->
        if (on && !status.noticeDismissed) notice = true else vm.setAutoEnabled(on)
    }, Modifier.testTag("price-auto"), summary = stringResource(if (hasKey) R.string.prices_auto_summary
        else R.string.prices_auto_needs_key), enabled = hasKey || status.autoEnabled,
        contentPadding = PaddingValues(vertical = Space.xs))
    if (status.autoEnabled && hasKey) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(Space.sm)) {
            Text(lastRunText(ui), Modifier.weight(1f).testTag("price-last-run"), style = MaterialTheme.typography.bodySmall,
                color = if (status.lastError != null) MaterialTheme.colorScheme.error
                    else MaterialTheme.colorScheme.onSurfaceVariant)
            SecondaryButton(stringResource(R.string.prices_update_now), vm::refreshNow,
                Modifier.testTag("price-update-now"), enabled = !status.running)
        }
    }
    if (notice) PolicyNoticeDialog(stringResource(R.string.prices_notice_title),
        listOf(stringResource(R.string.prices_notice_sent), stringResource(R.string.prices_notice_when,
            utcHourText(CLOSE_FINAL_UTC_HOUR)), stringResource(R.string.prices_notice_seen),
            stringResource(R.string.prices_notice_eodhd)),
        stringResource(R.string.prices_notice_disclaimer), stringResource(R.string.prices_cancel),
        stringResource(R.string.prices_notice_skip), stringResource(R.string.prices_notice_enable),
        { notice = false }, { skip ->
            notice = false
            if (skip) vm.dismissNotice()
            vm.setAutoEnabled(true)
        }, PolicyNoticeTags("price-notice", "price-notice-text", "price-notice-cancel", "price-notice-skip",
            "price-notice-ok"))
}

/** "Updated 06:05" today, "Dec 11 06:05" before, or why the last update stopped. */
@Composable
private fun lastRunText(ui: PriceSettingsUi): String {
    val status = ui.status
    val at = status.lastRunAtMs ?: return stringResource(if (status.running) R.string.prices_running
        else R.string.prices_last_run_never)
    if (status.running) return stringResource(R.string.prices_running)
    val locale = LocalConfiguration.current.locales[0]
    val zone = ZoneId.systemDefault()
    val clock = rememberClockFormatter()
    val moment = Instant.ofEpochMilli(at).atZone(zone)
    val text = if (moment.toLocalDate() == LocalDate.now(zone)) moment.format(clock)
        else shortDateText(at, locale, zone) + " " + moment.format(clock)
    val error = status.lastError
    return if (error == null) stringResource(R.string.prices_last_run_ok, text)
        else stringResource(R.string.prices_last_run_failed, text, quoteErrorText(error))
}
