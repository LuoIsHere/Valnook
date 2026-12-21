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
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.wrapContentHeight
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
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
import dev.valnook.domain.quote.QuoteSyncStatus
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

/**
 * Settings -> Automatic price updates. Both keys are optional: EODHD for history and other markets, where each paid request is
 * confirmed first, and Finnhub for the daily US closes. [onGuide] opens the guide, which the page opens by itself the
 * first time, unless price data is set up already (a restored key, or a notice that led here).
 */
@Composable
fun PriceSettingsScreen(vm: PriceSettingsViewModel, gaps: QuoteGapViewModel, onGuide: () -> Unit) {
    val ui by vm.state.collectAsStateWithLifecycle()
    val context = LocalContext.current
    if (!ui.loaded) return
    val setUp = ui.status.savedKeys.isNotEmpty() || ui.status.autoEnabled
    LaunchedEffect(Unit) {
        if (!setUp && !PriceGuidePrefs.seen(context)) {
            PriceGuidePrefs.markSeen(context)
            onGuide()
        }
    }
    val missing by gaps.gaps.collectAsStateWithLifecycle()
    LazyColumn(Modifier.fillMaxSize().testTag("price-settings"), contentPadding = pageContentPadding(),
        verticalArrangement = Arrangement.spacedBy(Space.md)) {
        if (missing.isNotEmpty()) item(key = "gaps") { QuoteGapCard(gaps) }
        item(key = "intro") {
            Column {
                Note(stringResource(R.string.prices_intro), Modifier.padding(horizontal = Space.sm).testTag("price-intro"))
                if (ui.status.savedKeys.isEmpty()) Text(stringResource(R.string.prices_guide_hint),
                    Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp))
                        .clickable(role = Role.Button, onClick = onGuide).testTag("price-guide-hint")
                        .heightIn(min = 48.dp).wrapContentHeight().padding(horizontal = Space.sm),
                    style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.primary)
            }
        }
        item(key = "eodhd") {
            KeyCard(QuoteProviderId.EODHD, ui, vm, listOf(stringResource(R.string.prices_eodhd_use),
                stringResource(R.string.prices_eodhd_free))) { EodhdAccount(ui, vm) }
        }
        item(key = "finnhub") {
            KeyCard(QuoteProviderId.FINNHUB, ui, vm, listOf(stringResource(R.string.prices_finnhub_use,
                utcHourText(CLOSE_FINAL_UTC_HOUR)))) { DailyUpdate(ui, vm) }
        }
        item(key = "connection") { ConnectionCard(ui, vm) }
        item(key = "notes") {
            Column(Modifier.padding(horizontal = Space.sm).testTag("price-notes"),
                verticalArrangement = Arrangement.spacedBy(Space.xs)) {
                listOf(R.string.prices_note_accuracy, R.string.prices_note_terms, R.string.prices_note_backup).forEach {
                    Note(stringResource(it))
                }
            }
        }
    }
    QuoteGapDialogs(gaps)
}

@Composable
private fun Note(text: String, modifier: Modifier = Modifier, color: Color = MaterialTheme.colorScheme.onSurfaceVariant) =
    Text(text, modifier, style = MaterialTheme.typography.bodySmall, color = color)

@Composable
private fun KeyCard(provider: QuoteProviderId, ui: PriceSettingsUi, vm: PriceSettingsViewModel, notes: List<String>,
    extra: @Composable ColumnScope.() -> Unit) {
    val tag = provider.name.lowercase()
    val context = LocalContext.current
    val draft = ui.drafts[provider].orEmpty()
    val enabled = ui.keysEditable
    var clearing by remember { mutableStateOf(false) }
    // Set by a tap on Paste that found nothing to paste, until the field changes.
    var nothingToPaste by remember(draft) { mutableStateOf(false) }
    GlassCard(Modifier.testTag("price-$tag")) {
        Column(Modifier.fillMaxWidth().padding(Space.cardInset), verticalArrangement = Arrangement.spacedBy(Space.sm)) {
            Text(providerName(provider), Modifier.semantics { heading() }, style = MaterialTheme.typography.titleMedium)
            notes.forEach { Note(it) }
            ValnookTextField(draft, { vm.edit(provider, it) }, label = stringResource(R.string.prices_key_label),
                enabled = enabled, password = true, autoCorrect = false, tag = "price-$tag-key",
                placeholder = stringResource(R.string.prices_key_hint),
                supporting = when {
                    nothingToPaste -> stringResource(R.string.prices_key_clipboard_empty)
                    else -> keyStateText(provider, ui, draft)
                },
                error = if (nothingToPaste) null else keyErrorText(provider, ui, draft.isNotEmpty()))
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(Space.sm)) {
                if (draft.isEmpty()) {
                    SecondaryButton(stringResource(R.string.prices_key_paste), {
                        val text = clipboardText(context)
                        if (text == null) nothingToPaste = true else vm.edit(provider, text)
                    }, Modifier.weight(1f).testTag("price-$tag-paste"), enabled = enabled)
                    if (ui.saved(provider)) DangerButton(stringResource(R.string.prices_key_clear), { clearing = true },
                        Modifier.weight(1f).testTag("price-$tag-clear"), enabled = enabled)
                } else {
                    SecondaryButton(stringResource(R.string.prices_key_discard), { vm.discard(provider) },
                        Modifier.weight(1f).testTag("price-$tag-discard"), enabled = enabled)
                    PrimaryButton(stringResource(R.string.prices_key_save), { vm.save(provider) },
                        Modifier.weight(1f).testTag("price-$tag-save"), enabled = enabled)
                }
            }
            extra()
        }
    }
    if (clearing) ClearKeyDialog(provider, ui.status, { clearing = false }) {
        clearing = false
        vm.clear(provider)
    }
}

/** What the field holds: the key entered, by its length and last characters, or whether one is saved. */
@Composable
private fun keyStateText(provider: QuoteProviderId, ui: PriceSettingsUi, draft: String): String? = when {
    draft.isNotEmpty() && ui.busy == provider -> stringResource(R.string.prices_key_checking)
    draft.length >= TAIL_FROM -> pluralStringResource(R.plurals.prices_key_entered_tail, draft.length, draft.length,
        draft.takeLast(TAIL))
    draft.isNotEmpty() -> pluralStringResource(R.plurals.prices_key_entered, draft.length, draft.length)
    !ui.saved(provider) -> null
    else -> stringResource(if (ui.verified(provider)) R.string.prices_key_verified else R.string.prices_key_unchecked)
}

/** Why a key could not be saved or checked, and which key is in use now; also when the saved one is known refused. */
@Composable
private fun keyErrorText(provider: QuoteProviderId, ui: PriceSettingsUi, entered: Boolean): String? {
    val saved = ui.saved(provider)
    val error = ui.errors[provider]
    val refused = (ui.connections[provider] as? ConnectionCheck.Reached)?.connection?.keyAccepted == false ||
        provider == QuoteProviderId.FINNHUB && ui.status.lastError == QuoteSyncError.KEY_INVALID
    return when {
        error != null -> stringResource(when {
            entered && saved -> R.string.prices_key_kept
            entered -> R.string.prices_key_not_saved
            else -> R.string.prices_key_saved_unchecked
        }, quoteErrorText(error))
        saved && !entered && refused && !ui.verified(provider) -> stringResource(R.string.prices_key_refused)
        else -> null
    }
}

/** A key this long is named by its last [TAIL] characters; for a shorter text they would give most of it away. */
private const val TAIL_FROM = 12
private const val TAIL = 4

/** Without Finnhub's key the daily update is turned off as well, so it says how many prices stop following it. */
@Composable
private fun ClearKeyDialog(provider: QuoteProviderId, status: QuoteSyncStatus, onCancel: () -> Unit, onConfirm: () -> Unit) {
    val stopping = if (provider == QuoteProviderId.FINNHUB && status.autoEnabled) status.daily.size else 0
    Confirm("price-clear", stringResource(R.string.prices_key_clear_title, providerName(provider)), listOfNotNull(
        stringResource(when (provider) {
            QuoteProviderId.EODHD -> R.string.prices_key_clear_eodhd
            QuoteProviderId.FINNHUB -> R.string.prices_key_clear_finnhub
        }), if (stopping == 0) null else pluralStringResource(R.plurals.prices_key_clear_daily, stopping, stopping))
        .joinToString("\n"), stringResource(R.string.prices_key_clear_confirm), onCancel, onConfirm, danger = true)
}

/** A question with Cancel beside its answer; its parts are tagged "[tag]-dialog", "-text", "-cancel" and "-ok". */
@Composable
private fun Confirm(tag: String, title: String, text: String, confirm: String, onCancel: () -> Unit, onConfirm: () -> Unit,
    danger: Boolean = false) = ValnookDialog(onCancel, modifier = Modifier.testTag("$tag-dialog"),
    title = { Text(title) }, text = { Text(text, Modifier.testTag("$tag-text")) },
    confirmButton = { ValnookTextButton(confirm, onConfirm, Modifier.testTag("$tag-ok"), danger = danger) },
    dismissButton = { ValnookTextButton(stringResource(R.string.prices_cancel), onCancel, Modifier.testTag("$tag-cancel")) })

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
    val error = ui.accountError
    Row(Modifier.fillMaxWidth().testTag("price-eodhd-account"), horizontalArrangement = Arrangement.spacedBy(Space.sm),
        verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            if (account != null) {
                Text(stringResource(if (account.paid) R.string.prices_account_paid else R.string.prices_account_free),
                    style = MaterialTheme.typography.bodyMedium)
                Note(stringResource(R.string.prices_account_usage, account.usedToday, account.dailyLimit,
                    utcHourText(EODHD_RESET_UTC_HOUR)), Modifier.testTag("price-eodhd-usage"))
                if (account.extraLeft > 0) Note(stringResource(R.string.prices_account_extra, account.extraLeft),
                    Modifier.testTag("price-eodhd-extra"))
            } else Note(if (ui.accountLoading || error == null) stringResource(R.string.prices_account_loading)
                else stringResource(R.string.prices_account_failed, quoteErrorText(error)), Modifier.testTag("price-eodhd-usage"))
        }
        SecondaryButton(stringResource(R.string.prices_account_refresh), vm::refreshAccount,
            Modifier.testTag("price-eodhd-refresh"), enabled = !ui.accountLoading)
    }
}

/**
 * The daily update's switch and how the last update went. The switch is for every instrument at once, so with some set
 * to update daily it asks before it moves: off, their prices stop and can be typed; on, they follow the closes again.
 */
@Composable
private fun DailyUpdate(ui: PriceSettingsUi, vm: PriceSettingsViewModel) {
    val status = ui.status
    // The position asked about.
    var asked by rememberSaveable { mutableStateOf<Boolean?>(null) }
    val hasKey = ui.saved(QuoteProviderId.FINNHUB)
    SwitchRow(stringResource(R.string.prices_auto_title), status.autoEnabled, { on ->
        if (status.daily.isNotEmpty() || (on && !status.noticeDismissed)) asked = on else vm.setAutoEnabled(on)
    }, Modifier.testTag("price-auto"), summary = stringResource(if (hasKey) R.string.prices_auto_summary
        else R.string.prices_auto_needs_key), enabled = hasKey || status.autoEnabled,
        contentPadding = PaddingValues(vertical = Space.xs))
    if (status.autoEnabled && hasKey) LastRun(ui, vm)
    asked?.let { on ->
        val count = status.daily.size
        val resume = if (on && count > 0) pluralStringResource(R.plurals.prices_auto_resume, count, count) else null
        val close = { asked = null }
        when {
            on && !status.noticeDismissed -> DailyNotice(resume, close) { skip ->
                close()
                if (skip) vm.dismissNotice()
                vm.setAutoEnabled(true)
            }
            on -> Confirm("price-auto-on", stringResource(R.string.prices_auto_on_title), resume.orEmpty(),
                stringResource(R.string.prices_notice_enable), close, { close(); vm.setAutoEnabled(true) })
            else -> Confirm("price-auto-off", stringResource(R.string.prices_auto_off_title),
                pluralStringResource(R.plurals.prices_auto_off_text, count, count),
                stringResource(R.string.prices_auto_off_confirm), close, { close(); vm.setAutoEnabled(false) })
        }
    }
}

/**
 * What daily updates send and store, shown before they are turned on until "Don't show again". [resume], which prices
 * they take over again, comes first, so turning them on asks once.
 */
@Composable
private fun DailyNotice(resume: String?, onCancel: () -> Unit, onConfirm: (dontShowAgain: Boolean) -> Unit) =
    PolicyNoticeDialog(stringResource(R.string.prices_notice_title),
        listOfNotNull(resume, stringResource(R.string.prices_notice_source), stringResource(R.string.prices_notice_when,
            utcHourText(CLOSE_FINAL_UTC_HOUR))) + listOf(R.string.prices_notice_sent, R.string.prices_notice_not_sent,
            R.string.prices_notice_storage, R.string.prices_notice_replace, R.string.prices_notice_eodhd, R.string.prices_notice_cost,
            R.string.prices_notice_key)
            .map { stringResource(it) },
        stringResource(R.string.prices_notice_disclaimer), stringResource(R.string.prices_cancel),
        stringResource(R.string.prices_notice_skip), stringResource(R.string.prices_notice_enable), onCancel, onConfirm,
        PolicyNoticeTags("price-notice", "price-notice-text", "price-notice-cancel", "price-notice-skip", "price-notice-ok"))

@Composable
private fun LastRun(ui: PriceSettingsUi, vm: PriceSettingsViewModel) {
    val status = ui.status
    if (status.daily.isEmpty()) {
        Note(stringResource(R.string.prices_auto_none), Modifier.testTag("price-last-run"))
        return
    }
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(Space.sm),
        verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f).semantics { liveRegion = LiveRegionMode.Polite }) {
            Note(lastRunText(status), Modifier.testTag("price-last-run"),
                if (status.lastError != null && !status.running) MaterialTheme.colorScheme.error
                    else MaterialTheme.colorScheme.onSurfaceVariant)
            val failed = ui.failedInstruments
            // A run that stopped says why itself; this is for one that went through with some instruments refused.
            if (failed > 0 && status.lastError == null && !status.running) Note(
                pluralStringResource(R.plurals.prices_last_run_refused, failed, failed),
                Modifier.testTag("price-last-run-refused"), MaterialTheme.colorScheme.error)
        }
        SecondaryButton(stringResource(R.string.prices_update_now), vm::refreshNow,
            Modifier.testTag("price-update-now"), enabled = !status.running && !ui.justUpdated)
    }
}

/** "Last check: 06:05" today, "Dec 11 06:05" before, or why the last update stopped. */
@Composable
private fun lastRunText(status: QuoteSyncStatus): String {
    if (status.running) return stringResource(R.string.prices_running)
    val at = status.lastRunAtMs ?: return stringResource(R.string.prices_last_run_never)
    val locale = LocalConfiguration.current.locales[0]
    val zone = dev.valnook.designsystem.deviceZone()
    val clock = rememberClockFormatter()
    val moment = Instant.ofEpochMilli(at).atZone(zone)
    val text = if (moment.toLocalDate() == LocalDate.now(zone)) moment.format(clock)
        else shortDateText(at, locale, zone) + " " + moment.format(clock)
    val error = status.lastError
    return if (error == null) stringResource(R.string.prices_last_run_ok, text)
        else stringResource(R.string.prices_last_run_failed, text, quoteErrorText(error))
}

/** Whether this device reaches each service, and whether the saved keys are taken. */
@Composable
private fun ConnectionCard(ui: PriceSettingsUi, vm: PriceSettingsViewModel) {
    GlassCard(Modifier.testTag("price-connection")) {
        Column(Modifier.fillMaxWidth().padding(Space.cardInset), verticalArrangement = Arrangement.spacedBy(Space.sm)) {
            Text(stringResource(R.string.prices_connection_title), Modifier.semantics { heading() },
                style = MaterialTheme.typography.titleMedium)
            Note(stringResource(R.string.prices_connection_body))
            if (ui.connections.isNotEmpty()) Column(Modifier.fillMaxWidth().semantics { liveRegion = LiveRegionMode.Polite },
                verticalArrangement = Arrangement.spacedBy(Space.xs)) {
                QuoteProviderId.entries.forEach { provider ->
                    ui.connections[provider]?.let { ConnectionRow(provider, it) }
                }
            }
            SecondaryButton(stringResource(if (ui.connecting) R.string.prices_connection_running
                else R.string.prices_connection_start), vm::checkConnections,
                Modifier.fillMaxWidth().testTag("price-connection-start"), enabled = ui.keysEditable)
        }
    }
}

@Composable
private fun ConnectionRow(provider: QuoteProviderId, check: ConnectionCheck) {
    val refused = check is ConnectionCheck.Reached && check.connection.keyAccepted == false
    Column(Modifier.fillMaxWidth().semantics(mergeDescendants = true) {}) {
        Text(providerName(provider), style = MaterialTheme.typography.titleSmall)
        Text(when (check) {
            ConnectionCheck.Running -> stringResource(R.string.prices_connection_waiting)
            is ConnectionCheck.Failed -> stringResource(R.string.prices_connection_failed, quoteErrorText(check.error))
            is ConnectionCheck.Reached -> stringResource(R.string.prices_connection_ok, check.connection.millis,
                stringResource(when (check.connection.keyAccepted) {
                    null -> R.string.prices_connection_no_key
                    true -> R.string.prices_connection_key_ok
                    false -> R.string.prices_connection_key_refused
                }))
        }, Modifier.testTag("price-connection-${provider.name.lowercase()}"), style = MaterialTheme.typography.bodyMedium,
            color = if (refused || check is ConnectionCheck.Failed) MaterialTheme.colorScheme.error
                else MaterialTheme.colorScheme.onSurfaceVariant)
    }
}
