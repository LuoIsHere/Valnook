package dev.valnook.feature.prices

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import dev.valnook.designsystem.EodhdConfirmDialog
import dev.valnook.designsystem.GlassCard
import dev.valnook.designsystem.QuoteResultDialog
import dev.valnook.designsystem.SecondaryButton
import dev.valnook.designsystem.Space
import dev.valnook.designsystem.ValnookTextButton
import dev.valnook.designsystem.dayRangeTexts
import dev.valnook.designsystem.eodhdFailureText
import dev.valnook.designsystem.eodhdResultText
import dev.valnook.designsystem.quoteErrorText
import dev.valnook.designsystem.shortDayText
import dev.valnook.domain.coroutines.runCatchingCancellable
import dev.valnook.domain.quote.QuoteAccount
import dev.valnook.domain.quote.QuoteGap
import dev.valnook.domain.quote.QuoteGapFill
import dev.valnook.domain.quote.QuoteProviderId
import dev.valnook.domain.quote.QuoteSync
import dev.valnook.domain.quote.QuoteSyncError
import dev.valnook.domain.quote.QuoteSyncException
import dev.valnook.domain.quote.QuoteSyncStatus
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

/** Where filling the gaps from EODHD stands. */
sealed interface QuoteGapStep {
    data object Idle : QuoteGapStep
    /** Reading the calls left before asking; free. */
    data object Checking : QuoteGapStep
    data class Confirm(val account: QuoteAccount?) : QuoteGapStep
    data object Running : QuoteGapStep
    data class Done(val fill: QuoteGapFill) : QuoteGapStep
    data class Failed(val error: QuoteSyncError) : QuoteGapStep
}

/**
 * The trading days the daily update missed. Filling them costs one EODHD call per instrument and is confirmed first;
 * ignoring them stops them being listed. Nothing is asked until the user acts.
 */
class QuoteGapViewModel(private val quotes: QuoteSync) : ViewModel() {
    val gaps: StateFlow<List<QuoteGap>> = quotes.observeGaps().catch { emit(emptyList()) }
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())
    val status: StateFlow<QuoteSyncStatus> = quotes.observeStatus().catch { emit(QuoteSyncStatus()) }
        .stateIn(viewModelScope, SharingStarted.Eagerly, QuoteSyncStatus())
    private val stepState = MutableStateFlow<QuoteGapStep>(QuoteGapStep.Idle)
    val step: StateFlow<QuoteGapStep> = stepState.asStateFlow()

    private fun fillable() = fillableGaps(gaps.value, status.value)

    /** Stops every day listed now being listed again. */
    fun ignore() {
        if (stepState.value != QuoteGapStep.Idle) return
        val ids = gaps.value.flatMap { it.ids }
        viewModelScope.launch { runCatchingCancellable { quotes.ignoreGaps(ids) } }
    }

    fun askFill() {
        if (stepState.value != QuoteGapStep.Idle || fillable().isEmpty()) return
        stepState.value = QuoteGapStep.Checking
        viewModelScope.launch {
            val account = runCatchingCancellable { quotes.account() }.getOrNull()
            stepState.value = QuoteGapStep.Confirm(account)
        }
    }

    fun cancelFill() { stepState.value = QuoteGapStep.Idle }

    fun confirmFill() {
        if (stepState.value !is QuoteGapStep.Confirm) return
        val ids = fillable().flatMap { it.ids }
        stepState.value = QuoteGapStep.Running
        viewModelScope.launch {
            val result = runCatchingCancellable { quotes.fillGaps(ids) }
            stepState.value = result.fold({ QuoteGapStep.Done(it) },
                { QuoteGapStep.Failed((it as? QuoteSyncException)?.error ?: QuoteSyncError.SERVICE) })
        }
    }

    /** The result has been read; days still missing stay listed. */
    fun finish() { stepState.value = QuoteGapStep.Idle }
}

/** The instruments and days missing, with what can be done about them; shows nothing while there are none. */
@Composable
fun QuoteGapCard(vm: QuoteGapViewModel) {
    val gaps by vm.gaps.collectAsStateWithLifecycle()
    val step by vm.step.collectAsStateWithLifecycle()
    // The buttons follow a key saved or cleared on the same page.
    val status by vm.status.collectAsStateWithLifecycle()
    if (gaps.isEmpty()) return
    val fillable = fillableGaps(gaps, status).size
    val idle = step == QuoteGapStep.Idle
    GlassCard(Modifier.testTag("quote-gaps")) {
        Column(Modifier.fillMaxWidth().padding(Space.cardInset), verticalArrangement = Arrangement.spacedBy(Space.sm)) {
            Text(stringResource(R.string.prices_gap_title), Modifier.semantics { heading() },
                style = MaterialTheme.typography.titleMedium)
            GapNote(stringResource(R.string.prices_gap_body))
            gaps.forEach { gap ->
                Column(Modifier.testTag("quote-gap-${gap.instrumentId}")) {
                    Text(gap.instrumentName, style = MaterialTheme.typography.titleSmall)
                    Text(daysText(gap.days), Modifier.testTag("quote-gap-days-${gap.instrumentId}"),
                        style = MaterialTheme.typography.bodyMedium)
                }
            }
            GapNote(stringResource(when {
                QuoteProviderId.EODHD !in status.savedKeys -> R.string.prices_gap_needs_key
                fillable < gaps.size -> R.string.prices_gap_no_code
                else -> R.string.prices_gap_only_missing
            }), Modifier.testTag("quote-gap-note"))
            if (!idle) GapNote(stringResource(if (step == QuoteGapStep.Running) R.string.prices_gap_working
                else R.string.prices_account_loading), Modifier.testTag("quote-gap-progress")
                .semantics { liveRegion = LiveRegionMode.Polite })
            if (fillable > 0) SecondaryButton(stringResource(R.string.prices_gap_fill), vm::askFill,
                Modifier.fillMaxWidth().testTag("quote-gap-fill"), enabled = idle)
            ValnookTextButton(stringResource(R.string.prices_gap_ignore), vm::ignore,
                Modifier.align(Alignment.End).testTag("quote-gap-ignore"), enabled = idle)
        }
    }
}

/** The questions and results of filling; apart from [QuoteGapCard], which may be scrolled away or gone once filled. */
@Composable
fun QuoteGapDialogs(vm: QuoteGapViewModel) {
    val gaps by vm.gaps.collectAsStateWithLifecycle()
    val step by vm.step.collectAsStateWithLifecycle()
    val status by vm.status.collectAsStateWithLifecycle()
    val title = stringResource(R.string.prices_gap_result_title)
    when (val current = step) {
        is QuoteGapStep.Confirm -> EodhdConfirmDialog(fillableGaps(gaps, status).size, current.account,
            stringResource(R.string.prices_gap_detail), vm::cancelFill, vm::confirmFill)
        is QuoteGapStep.Done -> QuoteResultDialog(title, fillResultText(current.fill), vm::finish)
        is QuoteGapStep.Failed -> QuoteResultDialog(title, eodhdFailureText(current.error), vm::finish)
        QuoteGapStep.Idle, QuoteGapStep.Checking, QuoteGapStep.Running -> Unit
    }
}

@Composable
private fun GapNote(text: String, modifier: Modifier = Modifier) = Text(text, modifier,
    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)

/** What filling came to, and why it stopped when it did before the last instrument. */
@Composable
private fun fillResultText(fill: QuoteGapFill): String {
    val result = fill.result
    val got = when {
        result.stored > 0 -> eodhdResultText(result)
        // The answer stopped at the history the account gets: those days are still missing.
        result.truncated -> stringResource(R.string.prices_gap_out_of_range)
        else -> stringResource(R.string.prices_gap_holidays)
    }
    val error = fill.error ?: return got
    return got + "\n\n" + pluralStringResource(R.plurals.prices_gap_left, fill.left, fill.left, quoteErrorText(error))
}

/** The gaps EODHD can fill: an EODHD key saved, and an EODHD code for the instrument. */
internal fun fillableGaps(gaps: List<QuoteGap>, status: QuoteSyncStatus): List<QuoteGap> =
    if (QuoteProviderId.EODHD in status.savedKeys) gaps.filter { it.eodhdSymbol != null } else emptyList()

/** A few days listed; a longer run as its first and last day and how many trading days it holds. */
@Composable
private fun daysText(days: List<Long>): String {
    val locale = LocalConfiguration.current.locales[0]
    if (days.size <= LISTED_DAYS) return days.joinToString(stringResource(R.string.prices_gap_separator)) {
        shortDayText(it, locale)
    }
    val (from, to) = dayRangeTexts(days.first(), days.last(), locale)
    return pluralStringResource(R.plurals.prices_gap_range, days.size, days.size, from, to)
}

private const val LISTED_DAYS = 5
