package dev.valnook.feature.investments

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.foundation.clickable
import androidx.compose.ui.draw.clip
import androidx.compose.ui.unit.dp
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.contentDescription
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.valnook.designsystem.*
import dev.valnook.domain.command.SubmissionPhase
import dev.valnook.domain.model.*
import dev.valnook.domain.quote.QuoteSyncError
import java.time.*

@Composable fun PositionCreateForm(vm: PositionCreateViewModel, onSelect: (Long) -> Unit, onLibrary: () -> Unit) {
    val instruments by vm.available.collectAsStateWithLifecycle()
    val query by vm.query.collectAsStateWithLifecycle()
    androidx.compose.foundation.lazy.LazyColumn(Modifier.fillMaxSize(), contentPadding = pageContentPadding(),
        verticalArrangement = Arrangement.spacedBy(Space.sm)) {
        item { Field(stringResource(R.string.investment_search), query, vm::search) }
        item { TextButton(onClick = onLibrary) { Text(stringResource(R.string.investment_catalogue)) } }
        if (instruments.isEmpty()) item { EmptyState(stringResource(R.string.investment_no_available_instruments)) }
        items(instruments.size, key = { instruments[it].id }) { index ->
            val instrument = instruments[index]
            androidx.compose.foundation.layout.Box(Modifier.fillMaxWidth()
                .clip(androidx.compose.foundation.shape.RoundedCornerShape(12.dp))
                .clickable { onSelect(instrument.id) }.padding(Space.sm)) { InstrumentIdentity(instrument) }
        }
    }
}

/**
 * A buy, sell or its edit. [onChooseAccount], given for a new trade opened from an instrument's page, shows the
 * account as a row that opens the choice of another; [accountName] names it.
 */
/** The form's title, also the title bar's, so the form does not repeat it. */
@Composable fun tradeFormTitle(mode: TradeFormMode, direction: Direction): String = stringResource(when (mode) {
    TradeFormMode.CREATE -> if (direction == Direction.BUY) R.string.investment_buy else R.string.investment_sell
    TradeFormMode.EDIT -> R.string.investment_edit_trade
    TradeFormMode.DELETE -> R.string.investment_delete_trade
})

@Composable fun TradeForm(vm: TradeFormViewModel, onBack: () -> Unit, accountName: String = "",
    onChooseAccount: (() -> Unit)? = null) {
    val state by vm.state.collectAsStateWithLifecycle()
    val submission by vm.submission.collectAsStateWithLifecycle()
    val cashAccounts by vm.cashAccounts.collectAsStateWithLifecycle()
    LaunchedEffect(submission.phase) { if (vm.consumeSuccess()) onBack() }
    if (!state.loaded || state.failed) {
        if (state.failed) PageMessage(stringResource(R.string.investment_trade_load_failed), isError = true)
        else PageLoading()
        return
    }
    val title = tradeFormTitle(state.mode, state.direction)
    FormLayout(title, submission.phase == SubmissionPhase.WORKING, submission.phase != SubmissionPhase.SUCCEEDED,
        vm::submit, if (submission.phase == SubmissionPhase.UNKNOWN) stringResource(R.string.investment_review_retry)
        else if (state.mode == TradeFormMode.DELETE) stringResource(R.string.investment_confirm_delete)
        else stringResource(R.string.investment_save)) {
        Text(state.name)
        if (onChooseAccount != null && state.mode == TradeFormMode.CREATE)
            Box(Modifier.testTag("trade-account")) {
                SelectorField(stringResource(R.string.investment_trade_account), accountName, onChooseAccount, submission.editable)
            }
        if (state.mode == TradeFormMode.DELETE) Text(stringResource(R.string.investment_delete_hint))
        else {
            if (state.mode == TradeFormMode.EDIT) ChoiceField(stringResource(R.string.investment_trade_direction), state.direction.name,
                listOf(Direction.BUY.name to stringResource(R.string.investment_buy),
                    Direction.SELL.name to stringResource(R.string.investment_sell)),
                { value -> vm.update { it.copy(direction = Direction.valueOf(value)) } }, submission.editable)
            Field(stringResource(R.string.investment_quantity), state.quantityInput,
                { value -> vm.update { it.copy(quantityInput = value) } }, true, submission.editable)
            Field(stringResource(R.string.investment_execution_price),
                state.executionPriceInput, { value -> vm.update { it.copy(executionPriceInput = value) } }, true,
                submission.editable)
            if (state.mode == TradeFormMode.CREATE || state.mode == TradeFormMode.EDIT)
                Field(stringResource(R.string.investment_trade_fee), state.feeInput,
                    { value -> vm.update { it.copy(feeInput = value) } }, true, submission.editable)
            DateField(stringResource(R.string.investment_record_date), state.occurredAt.toLocalDate().toString(), { value -> vm.update {
                it.copy(occurredAt = LocalDateTime.of(LocalDate.parse(value), it.occurredAt.toLocalTime()))
            } }, submission.editable)
            TimeField(stringResource(R.string.investment_record_time), state.occurredAt.toLocalTime().toString(), { value -> vm.update {
                it.copy(occurredAt = LocalDateTime.of(it.occurredAt.toLocalDate(), LocalTime.parse(value)))
            } }, submission.editable)
            dev.valnook.designsystem.LedgerTimeZoneHint()
            if (state.mode == TradeFormMode.CREATE || state.mode == TradeFormMode.EDIT) {
                vm.amountPreview()?.let { Text(stringResource(R.string.investment_trade_amount, it)) }
                // The newest close a service gave, to compare the trade's price with; it is not set from here.
                if (state.mode == TradeFormMode.CREATE) state.lastCloseE5?.let { close ->
                    Text(stringResource(R.string.trade_last_close, priceText(close),
                        shortDateText(state.lastCloseAtMs ?: 0L, LocalConfiguration.current.locales[0],
                            dev.valnook.designsystem.LocalLedgerZone.current)),
                        Modifier.testTag("trade-last-close"), style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                // A price updated daily from Finnhub is not set by a trade, which stands in for the option.
                if (state.mode == TradeFormMode.CREATE && state.priceSynced) Text(
                    stringResource(R.string.trade_price_synced), Modifier.testTag("trade-price-synced"),
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                if (state.mode == TradeFormMode.CREATE && !state.priceSynced) {
                    // Off by default; an older trade cannot set it, and says why.
                    val allowed = vm.canSetCurrentPrice(state)
                    FormSwitchRow(stringResource(R.string.investment_set_current_price), state.setAsCurrentPrice && allowed,
                        { on -> vm.update { it.copy(setAsCurrentPrice = on) } },
                        Modifier.testTag("trade-set-current-price"), enabled = submission.editable && allowed,
                        contentPadding = androidx.compose.foundation.layout.PaddingValues(vertical = 4.dp))
                    if (!allowed) vm.priceUpdatedAt()?.let { updated ->
                        Text(stringResource(R.string.investment_set_current_price_older,
                            updated.toLocalDate().toString() + " " + updated.toLocalTime().withSecond(0).withNano(0)),
                            Modifier.testTag("trade-set-current-price-older"), style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
                CheckboxRow(stringResource(R.string.investment_link_cash, state.currency?.code.orEmpty()), state.cashLinked,
                    vm::setCashLinked, enabled = submission.editable)
                if (state.cashLinked) {
                    val candidates = cashAccounts.filter { it.currency == state.currency }
                    if (candidates.isEmpty()) Text(stringResource(R.string.investment_cash_missing), color = MaterialTheme.colorScheme.error)
                    else ChoiceField(stringResource(R.string.investment_cash_account), state.cashAccountId?.toString().orEmpty(),
                        candidates.map { it.id.toString() to (it.name + " · " + it.currency.code + " · " +
                            dev.valnook.domain.money.DecimalRules.format_display(it.balance_minor, it.currency.fraction_digits)) },
                        { vm.selectCashAccount(it.toLong()) }, submission.editable)
                }
            }
        }
        if (state.mode == TradeFormMode.CREATE || state.mode == TradeFormMode.EDIT || state.mode == TradeFormMode.DELETE)
            vm.cashImpactPreview()?.let { Text(stringResource(R.string.investment_cash_change, it)) }
        if (submission.error == ErrorCode.HISTORY_CONFLICT)
            Text(stringResource(R.string.investment_history_conflict), color = MaterialTheme.colorScheme.error)
        else ErrorMessage(submission.error?.name)
        if (submission.phase == SubmissionPhase.UNKNOWN) Text(stringResource(R.string.investment_unknown_result))
    }
}
/** What the title bar needs to save the instrument; deleting it is offered beside, by the navigation. */
data class InstrumentEditToolbarState(val busy: Boolean, val enabled: Boolean, val save: () -> Unit)

@Composable fun InstrumentEditSaveAction(state: InstrumentEditToolbarState?) {
    val label = stringResource(dev.valnook.core.designsystem.R.string.save)
    ToolbarSaveAction(label, state?.busy == true, state?.enabled == true, { state?.save?.invoke() },
        Modifier.testTag("instrument-edit-save"))
}

@Composable fun instrumentEditTitle(instrumentId: Long?): String =
    stringResource(if (instrumentId == null) R.string.instrument_add else R.string.instrument_edit)

/** Name, symbol and class in one card, then the currency and price; saving is in the title bar. */
@Composable fun InstrumentEditScreen(vm: InstrumentEditViewModel, onBack: () -> Unit,
    onToolbar: (InstrumentEditToolbarState?) -> Unit = {}) {
    val state by vm.state.collectAsStateWithLifecycle()
    val submission by vm.submission.collectAsStateWithLifecycle()
    val typeState by vm.types.collectAsStateWithLifecycle()
    val quote by vm.quote.state.collectAsStateWithLifecycle()
    val types = (typeState as? AssetTypesState.Ready)?.rows.orEmpty()
    val focus = LocalFocusManager.current
    val keyboard = LocalSoftwareKeyboardController.current
    val busy = submission.phase == SubmissionPhase.WORKING
    // Read during composition, so the title bar follows what is typed and loaded.
    val canSave = state.loaded && !busy && submission.phase != SubmissionPhase.SUCCEEDED && types.isNotEmpty() &&
        !quote.blocking(state.currency) && quote.ask == null
    SideEffect { onToolbar(InstrumentEditToolbarState(busy, canSave) { focus.clearFocus(); keyboard?.hide(); vm.submit() }) }
    DisposableEffect(onToolbar) { onDispose { onToolbar(null) } }
    // Why a first daily update failed is shown before the page closes.
    LaunchedEffect(submission.phase, quote.firstUpdateError) { if (vm.consumeSuccess()) onBack() }
    // A new instrument starts in the default class until another is chosen.
    LaunchedEffect(state.loaded, types) {
        if (state.loaded && state.typeId == null) types.firstOrNull { it.isDefault }?.let { type -> vm.update { it.copy(typeId = type.id) } }
    }
    if (!state.loaded) { if (state.loadFailed) PageMessage(stringResource(R.string.instrument_load_failed), isError = true)
        else PageLoading()
        return }
    val editable = submission.editable
    FormLayout(instrumentEditTitle(vm.instrumentId), busy, canSave, vm::submit, showSaveButton = false) {
        GlassCard {
            Column(Modifier.padding(Space.cardInset), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                FilledField(stringResource(R.string.instrument_name), state.name, { value -> vm.update { it.copy(name = value) } },
                    enabled = editable)
                val noSymbol = submission.error == ErrorCode.SYMBOL_REQUIRED && state.symbol.isBlank()
                FilledField(stringResource(R.string.instrument_symbol), state.symbol, { value -> vm.update { it.copy(symbol = value) } },
                    enabled = editable && !state.symbolLocked, placeholder = stringResource(R.string.instrument_symbol_hint),
                    error = ErrorCode.SYMBOL_REQUIRED.name.takeIf { noSymbol }, requestAttention = noSymbol)
                if (state.symbolOnce) LockedNote(R.string.instrument_symbol_once, "instrument-edit-symbol-once")
                when (typeState) {
                    AssetTypesState.Loading -> Text(stringResource(R.string.instrument_types_loading))
                    AssetTypesState.Failed -> Text(stringResource(R.string.instrument_types_failed), color = MaterialTheme.colorScheme.error)
                    else -> FilledDropdownField(stringResource(R.string.instrument_asset_class), state.typeId?.toString().orEmpty(),
                        types.map { it.id.toString() to typeLabel(it.name) }, { value -> vm.update { it.copy(typeId = value.toLong()) } },
                        enabled = editable)
                }
            }
        }
        // A linked instrument keeps the currency the services price it in.
        val currencyEditable = editable && !state.currencyLocked && !quote.currencyLocked
        FormSection(stringResource(R.string.instrument_price_section)) {
            Column(Modifier.padding(Space.cardInset), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                val currencyLabel = stringResource(dev.valnook.core.designsystem.R.string.currency)
                CurrencyChoice(state.currency.code, { value -> vm.update {
                    it.copy(currency = Currency.of(value), currencyPriceConfirmed = false)
                } }, currencyEditable, Currency.options(interfaceLanguage())) { open ->
                    FilledChoiceField(currencyLabel, state.currency.code, open, enabled = currencyEditable)
                }
                if (quote.currencyLocked && !state.currencyLocked) LockedNote(R.string.instrument_currency_linked,
                    "instrument-edit-currency-linked")
                // Finnhub sets it every day while the daily update stays on.
                FilledField(stringResource(R.string.instrument_unit_price), state.priceInput,
                    { value -> vm.update { it.copy(priceInput = value) } }, Modifier.testTag("instrument-edit-price"),
                    numeric = true, enabled = editable && !quote.priceLocked)
                if (quote.priceLocked) LockedNote(R.string.instrument_price_synced_note, "instrument-edit-price-synced")
            }
            if (!state.currencyLocked && state.expectedRevision != null) {
                FormDivider()
                FormSwitchRow(stringResource(R.string.instrument_confirm_currency_price), state.currencyPriceConfirmed,
                    { value -> vm.update { it.copy(currencyPriceConfirmed = value) } }, enabled = editable)
            }
        }
        Text(stringResource(R.string.instrument_price_hint), Modifier.padding(start = 4.dp),
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        if (quote.shown) InstrumentQuoteSection(vm.quote, quote, InstrumentQuoteForm(state.currency, currencyEditable,
            state.priceInput), editable)
        when (submission.error) {
            // Said at the field.
            ErrorCode.SYMBOL_REQUIRED -> Unit
            ErrorCode.CURRENCY_LOCKED -> Text(stringResource(R.string.instrument_currency_locked_error), color = MaterialTheme.colorScheme.error)
            ErrorCode.SYMBOL_LOCKED -> Text(stringResource(R.string.instrument_symbol_locked_error), color = MaterialTheme.colorScheme.error)
            ErrorCode.PRICE_CONFIRMATION -> Text(stringResource(R.string.instrument_price_confirmation_error), color = MaterialTheme.colorScheme.error)
            ErrorCode.PRICE_SYNCED -> Text(stringResource(R.string.instrument_price_synced_error), color = MaterialTheme.colorScheme.error)
            ErrorCode.QUOTE_CURRENCY -> Text(quoteErrorText(QuoteSyncError.CURRENCY), color = MaterialTheme.colorScheme.error)
            else -> ErrorMessage(submission.error?.name)
        }
        if (submission.phase == SubmissionPhase.UNKNOWN) Text(stringResource(R.string.investment_unknown_result))
    }
    SameSymbolDialog(vm)
    quote.firstUpdateError?.let { error ->
        QuoteResultDialog(stringResource(R.string.instrument_quote_auto_option),
            stringResource(R.string.instrument_quote_first_failed, quoteErrorText(error)), vm.quote::dismissFirstUpdateError)
    }
}

/** Other instruments have this symbol and currency: they may be another market's, so the user decides. */
@Composable private fun SameSymbolDialog(vm: InstrumentEditViewModel) {
    val same = vm.sameSymbol.collectAsStateWithLifecycle().value ?: return
    ValnookDialog(vm::dismissSameSymbol, modifier = Modifier.testTag("instrument-same-symbol"),
        title = { Text(stringResource(R.string.instrument_same_symbol_title)) },
        text = { Text(if (same.count == 1) stringResource(R.string.instrument_same_symbol, same.name)
            else pluralStringResource(R.plurals.instrument_same_symbol_more, same.count, same.name, same.count),
            Modifier.testTag("instrument-same-symbol-text")) },
        confirmButton = { TextButton(vm::confirmSameSymbol, Modifier.testTag("instrument-same-symbol-ok")) {
            Text(stringResource(R.string.instrument_same_symbol_save)) } },
        dismissButton = { TextButton(vm::dismissSameSymbol, Modifier.testTag("instrument-same-symbol-cancel")) {
            Text(stringResource(R.string.instrument_delete_cancel)) } })
}

/** What to know of the field above, such as why it cannot be changed. */
@Composable private fun LockedNote(text: Int, tag: String) = Text(stringResource(text), Modifier.testTag(tag),
    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
/** What the title bar needs: saving the class, and deleting it once it exists. */
data class TypeEditToolbarState(val busy: Boolean, val canSave: Boolean, val save: () -> Unit,
    val canDelete: Boolean, val delete: (() -> Unit)?)

/** Deleting an existing class, then saving, as the account editor's title bar has them. */
@Composable fun TypeEditActions(state: TypeEditToolbarState?) {
    if (state == null) return
    state.delete?.let { delete ->
        DeleteIconButton(stringResource(R.string.instrument_type_delete), delete, Modifier.testTag("type-delete-open"),
            enabled = state.canDelete)
    }
    val saveLabel = stringResource(dev.valnook.core.designsystem.R.string.save)
    ToolbarSaveAction(saveLabel, state.busy, state.canSave, { state.save() }, Modifier.testTag("type-edit-save"))
}

@Composable fun typeEditTitle(typeId: Long?): String =
    stringResource(if (typeId == null) R.string.instrument_type_new_title else R.string.instrument_type_edit_title)

/** The class's name in a grouped card, with how many instruments it holds under it; saving is in the title bar. */
@Composable fun TypeEditScreen(vm: TypeEditViewModel, onBack: () -> Unit, onToolbar: (TypeEditToolbarState?) -> Unit = {}) {
    val name by vm.name.collectAsStateWithLifecycle()
    val submission by vm.submission.collectAsStateWithLifecycle()
    val deletion by vm.deletion.collectAsStateWithLifecycle()
    val count by vm.instrumentCount.collectAsStateWithLifecycle()
    var confirming by rememberSaveable { mutableStateOf(false) }
    val focus = LocalFocusManager.current
    val keyboard = LocalSoftwareKeyboardController.current
    LaunchedEffect(submission.phase, deletion.phase) { if (vm.consumeSuccess()) onBack() }
    val idle = submission.phase != SubmissionPhase.WORKING && deletion.phase != SubmissionPhase.WORKING &&
        submission.phase != SubmissionPhase.SUCCEEDED && deletion.phase != SubmissionPhase.SUCCEEDED
    // Read here, during composition, so typing a name recomposes this scope and the title bar follows.
    val canSave = idle && name.isNotBlank()
    DisposableEffect(onToolbar) { onDispose { onToolbar(null) } }
    SideEffect { onToolbar(TypeEditToolbarState(submission.phase == SubmissionPhase.WORKING, canSave,
        { focus.clearFocus(); keyboard?.hide(); vm.submit() }, idle,
        if (vm.canDelete) ({ focus.clearFocus(); keyboard?.hide(); confirming = true }) else null)) }
    FormLayout(typeEditTitle(vm.typeId), submission.phase == SubmissionPhase.WORKING, idle, vm::submit, showSaveButton = false) {
        FormSection(null) {
            FormTextRow(stringResource(R.string.instrument_name), name, vm::updateName, enabled = submission.editable && idle,
                placeholder = stringResource(R.string.instrument_type_name_hint))
        }
        if (vm.canDelete) Text(if (count == 0) stringResource(R.string.instrument_type_count_empty)
            else pluralStringResource(R.plurals.instrument_type_count, count, count),
            Modifier.padding(start = 4.dp).testTag("type-edit-count"), style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
        ErrorMessage(submission.error?.name)
        ErrorMessage(deletion.error?.name)
    }
    if (confirming) ValnookDialog(onDismissRequest = { confirming = false },
        title = { Text(stringResource(R.string.instrument_type_delete)) },
        text = { Text(if (count == 0) stringResource(R.string.instrument_type_delete_empty, name)
            else pluralStringResource(R.plurals.instrument_type_delete_message, count, name, count)) },
        confirmButton = {
            TextButton({ confirming = false; vm.delete() }, Modifier.testTag("type-delete-confirm")) {
                Text(stringResource(R.string.instrument_type_delete_confirm), color = MaterialTheme.colorScheme.error)
            }
        },
        dismissButton = { TextButton({ confirming = false }) { Text(stringResource(R.string.instrument_delete_cancel)) } })
}
