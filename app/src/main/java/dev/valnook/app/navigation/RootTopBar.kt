package dev.valnook.app.navigation

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.navigation3.runtime.*
import dev.valnook.app.R
import dev.valnook.designsystem.AddIcon
import dev.valnook.designsystem.CompactEditButton
import dev.valnook.designsystem.DeleteIconButton
import dev.valnook.designsystem.EditIcon
import dev.valnook.designsystem.FaIcon
import dev.valnook.designsystem.FaIcons
import dev.valnook.designsystem.GroupsIcon
import dev.valnook.designsystem.MenuIcon
import dev.valnook.designsystem.SortIcon
import dev.valnook.designsystem.ValnookMenu
import dev.valnook.designsystem.ValnookMenuItem
import dev.valnook.feature.accounts.AccountEditSaveAction
import dev.valnook.feature.accounts.AccountGroupsActions
import dev.valnook.feature.cash.CashBalanceSaveAction
import dev.valnook.feature.deposits.DepositSaveAction
import dev.valnook.feature.deposits.depositFormTitle
import dev.valnook.feature.investments.DividendSaveAction
import dev.valnook.feature.investments.InstrumentEditSaveAction
import dev.valnook.feature.investments.InstrumentLibraryActions
import dev.valnook.feature.investments.TypeEditActions
import dev.valnook.feature.investments.TypesActions
import dev.valnook.feature.investments.accountPickTitle
import dev.valnook.feature.investments.dividendFormTitle
import dev.valnook.feature.investments.instrumentEditTitle
import dev.valnook.feature.investments.tradeFormTitle
import dev.valnook.feature.investments.typeEditTitle
import dev.valnook.feature.settings.FxSettingsActions
import dev.valnook.feature.settings.FxToolbarState
import dev.valnook.feature.settings.NavigationSettingsActions
import dev.valnook.feature.settings.NavigationToolbarState
import dev.valnook.feature.wallet.*
import dev.valnook.feature.wallet.WalletFaceLibraryActions
import dev.valnook.feature.wallet.WalletFlipIcon
import dev.valnook.feature.wallet.walletAddLabel
import dev.valnook.feature.wallet.walletFlipLabel

/** The title bar's text for [current]; names of an account, an instrument or a sub-account come from the root's reads. */
@Composable
internal fun rootTitle(current: NavKey, walletTitle: String?, accountName: (Long) -> String,
    instrumentName: (Long) -> String?, cashName: (Long) -> String?, aiChatTitle: String? = null,
    ledgerTimeZoneTitle: String? = null): String = when (current) {
    WalletKey, HiddenWalletKey -> walletTitle ?: stringResource(R.string.nav_wallet)
    BillsKey, HiddenBillsKey, is BillsDayKey, is BillsUntaggedKey -> stringResource(R.string.nav_bills)
    is BillStatsCategoryKey -> stringResource(R.string.title_bill_stats_category)
    is BillTagStatsKey -> stringResource(R.string.title_bill_tag_stats)
    is BillStatsMonthKey -> stringResource(if (current.expense) R.string.title_bill_stats_expense else R.string.title_bill_stats_income)
    is BillEditorKey -> stringResource(if (current.billId != null) R.string.title_edit_bill else R.string.title_new_bill)
    is BillDetailKey -> stringResource(R.string.title_bill_detail)
    is BillSettleKey -> stringResource(if (current.type == "REFUND") R.string.title_bill_refund else R.string.title_bill_reimbursement)
    BillCategoriesKey -> stringResource(R.string.title_bill_categories)
    BillTagsKey -> stringResource(dev.valnook.feature.settings.R.string.settings_bill_tags)
    RecurringBillsKey -> stringResource(R.string.nav_recurring_bills)
    is RecurringBillEditorKey -> stringResource(if (current.recurringId != null) R.string.title_recurring_edit else R.string.title_recurring_new)
    is RecurringBillDetailKey -> stringResource(R.string.title_recurring_detail)
    ReimbursementsKey -> stringResource(R.string.title_reimbursements)
    BillImagesKey -> stringResource(R.string.title_bill_images)
    AiSettingsKey -> stringResource(dev.valnook.feature.ai.R.string.ai_title)
    QuickEntryKey -> stringResource(dev.valnook.feature.settings.R.string.settings_quick_entry)
    AiPromptKey -> stringResource(dev.valnook.feature.ai.R.string.ai_prompt_title)
    AiGuideKey -> stringResource(dev.valnook.feature.ai.R.string.ai_guide_title)
    PriceSettingsKey -> stringResource(dev.valnook.feature.prices.R.string.prices_title)
    PriceGuideKey -> stringResource(dev.valnook.feature.prices.R.string.prices_guide_title)
    AiChatKey -> aiChatTitle ?: stringResource(dev.valnook.feature.ai.R.string.ai_chat_title)
    AccountsKey, HiddenAccountsKey -> stringResource(R.string.nav_accounts)
    InvestmentsKey, HiddenInvestmentsKey -> stringResource(R.string.nav_investments)
    StatisticsKey, HiddenStatisticsKey -> stringResource(R.string.nav_statistics)
    is CalendarKey, is HiddenCalendarKey -> stringResource(R.string.nav_calendar)
    ReminderSettingsKey -> stringResource(R.string.title_reminders)
    SettingsKey -> stringResource(R.string.nav_settings)
    AboutKey -> stringResource(dev.valnook.feature.settings.R.string.settings_about)
    PrivacyPolicyKey -> stringResource(dev.valnook.feature.settings.R.string.settings_privacy_policy)
    LicenseKey -> stringResource(dev.valnook.feature.settings.R.string.settings_license)
    ThirdPartyKey -> stringResource(dev.valnook.feature.settings.R.string.settings_third_party)
    NavigationSettingsKey -> stringResource(R.string.title_navigation_settings)
    AppearanceKey -> stringResource(dev.valnook.feature.settings.R.string.settings_appearance)
    GlassTuningKey -> stringResource(dev.valnook.feature.settings.R.string.settings_glass_advanced)
    FxSettingsKey -> stringResource(R.string.title_exchange_rates)
    LedgerTimeZoneSettingsKey -> ledgerTimeZoneTitle ?: stringResource(R.string.title_ledger_time_zone)
    LanguageSettingsKey -> stringResource(R.string.title_language)
    GainLossColorsKey -> stringResource(R.string.title_gain_loss_colors)
    ClearDataKey -> stringResource(R.string.title_clear_data)
    BackupKey -> stringResource(dev.valnook.feature.backup.R.string.backup_title)
    EncryptionKey -> stringResource(dev.valnook.feature.encryption.R.string.encryption_title)
    WebAdminKey -> stringResource(dev.valnook.feature.webadmin.R.string.webadmin_title)
    WalletFaceLibraryKey -> stringResource(R.string.title_card_faces)
    is AccountKey -> accountName(current.id)
    is AccountEditKey -> stringResource(R.string.title_edit_account)
    AccountGroupsKey -> stringResource(dev.valnook.feature.accounts.R.string.account_groups_title)
    is InstrumentLibraryKey -> stringResource(R.string.title_instrument_library)
    RealizedProfitKey -> stringResource(dev.valnook.feature.investments.R.string.realized_title)
    is TypeEditKey -> typeEditTitle(current.id)
    TypesKey -> stringResource(dev.valnook.feature.investments.R.string.instrument_manage_types)
    is InstrumentEditKey -> instrumentEditTitle(current.id)
    is TradeFormKey -> tradeFormTitle(current.mode, current.direction)
    is DividendFormKey -> dividendFormTitle(current.tradeId == null)
    is InvestmentAccountPickKey -> accountPickTitle(current.direction)
    is AccountInvestmentsKey -> stringResource(if (current.all) dev.valnook.feature.investments.R.string.investment_closed_positions else dev.valnook.feature.investments.R.string.investment_current_holdings)
    is InstrumentKey -> instrumentName(current.id).orEmpty()
    is PositionCreateKey -> stringResource(dev.valnook.feature.investments.R.string.investment_add_to_account)
    is CashKey -> cashName(current.cashAccountId).orEmpty()
    is CashBalanceEditKey -> stringResource(R.string.title_edit_balance)
    is CashEntryKey -> stringResource(dev.valnook.core.designsystem.R.string.cash_entry_detail)
    is CashEntryEditKey -> stringResource(R.string.title_edit_cash_entry)
    is TradeDetailKey -> stringResource(if (current.dividend) dev.valnook.core.designsystem.R.string.dividend_detail_title
        else dev.valnook.core.designsystem.R.string.trade_detail_title)
    is DepositFormKey -> depositFormTitle(current.mode)
    is DepositDetailKey -> stringResource(dev.valnook.core.designsystem.R.string.deposit_detail_title)
    is SettledDepositsKey -> stringResource(dev.valnook.core.designsystem.R.string.settled_deposits)
    else -> "Valnook"
}

/**
 * The title bar's buttons for [current]. Forms and lists report theirs through [toolbars]; deleting an account, a
 * sub-account or an instrument asks the root, which shows the confirmation and leaves the pages about it.
 */
@Composable
internal fun RootTopBarActions(current: NavKey, walletShowingDetail: Boolean, wallet: WalletToolbar?,
    navigation: NavigationToolbarState?, fx: FxToolbarState?, toolbars: RootToolbars,
    open: (NavKey) -> Unit, onDeleteAccount: (accountId: Long, cashId: Long?) -> Unit,
    onDeleteInstrument: (Long) -> Unit, reducedMotion: Boolean = false,
    reminderAttention: Boolean = false) {
    val addAccountDescription = stringResource(R.string.nav_add_account)
    val instrumentLibraryDescription = stringResource(R.string.nav_instrument_library)
    val accountGroupsDescription = stringResource(dev.valnook.feature.accounts.R.string.account_groups_title)
    val subaccountSortDescription = stringResource(dev.valnook.feature.accounts.R.string.account_order_children)
    when (current) {
        BillsKey, HiddenBillsKey, is BillsDayKey, is BillsUntaggedKey -> {
            val searching = toolbars.bills?.searching == true
            val searchLabel = stringResource(if (searching) R.string.nav_bill_search_close else R.string.nav_bill_search)
            IconButton({ toolbars.bills?.toggleSearch?.invoke() }, Modifier.testTag("bills-search-toggle")
                .semantics { contentDescription = searchLabel }) {
                FaIcon(if (searching) FaIcons.xmark
                    else FaIcons.search, null, Modifier.size(20.dp))
            }
            val categoriesLabel = stringResource(R.string.nav_bill_categories)
            IconButton({ open(BillCategoriesKey) }, Modifier.testTag("bills-categories")
                .semantics { contentDescription = categoriesLabel }) {
                FaIcon(FaIcons.tags, null, Modifier.size(20.dp))
            }
            val recurringLabel = stringResource(R.string.nav_recurring_bills)
            IconButton({ open(RecurringBillsKey) }, Modifier.testTag("bills-recurring")
                .semantics { contentDescription = recurringLabel }) {
                FaIcon(FaIcons.repeat, null, Modifier.size(20.dp))
            }
        }
        is CalendarKey, is HiddenCalendarKey -> CalendarTopBarActions(toolbars.calendar, reminderAttention) {
            open(ReminderSettingsKey)
        }
        AiChatKey -> toolbars.aiChat?.let { chat ->
            val newLabel = stringResource(dev.valnook.feature.ai.R.string.ai_chat_new)
            IconButton(chat.onNew, Modifier.testTag("ai-chat-new").semantics { contentDescription = newLabel },
                enabled = chat.canNew) { AddIcon(enabled = chat.canNew) }
            val historyLabel = stringResource(dev.valnook.feature.ai.R.string.ai_chat_history)
            IconButton(chat.onHistory, Modifier.testTag("ai-chat-history-open").semantics { contentDescription = historyLabel }) {
                // A dot, as on the AI button, while drafts wait in another conversation.
                BadgedBox({ if (chat.pendingElsewhere) Badge(Modifier.testTag("ai-chat-history-dot")) }) {
                    FaIcon(dev.valnook.core.designsystem.R.drawable.fa_bars, null, Modifier.size(20.dp))
                }
            }
        }
        AiSettingsKey -> {
            val guideLabel = stringResource(dev.valnook.feature.ai.R.string.ai_guide_title)
            IconButton({ open(AiGuideKey) }, Modifier.testTag("ai-guide-open").semantics { contentDescription = guideLabel }) {
                FaIcon(FaIcons.circleQuestion, null, Modifier.size(20.dp))
            }
        }
        PriceSettingsKey -> {
            val guideLabel = stringResource(dev.valnook.feature.prices.R.string.prices_guide_title)
            IconButton({ open(PriceGuideKey) }, Modifier.testTag("price-guide-open")
                .semantics { contentDescription = guideLabel }) {
                FaIcon(FaIcons.circleQuestion, null, Modifier.size(20.dp))
            }
        }
        BillCategoriesKey -> {
            val addLabel = stringResource(R.string.nav_add_bill_category)
            IconButton({ toolbars.billCategories?.add?.invoke() }, Modifier.testTag("bill-add-category")
                .semantics { contentDescription = addLabel }) { AddIcon() }
        }
        BillTagsKey -> {
            val addLabel = stringResource(R.string.nav_add_bill_tag)
            IconButton({ toolbars.billTags?.add?.invoke() }, Modifier.testTag("bill-add-tag")
                .semantics { contentDescription = addLabel }) { AddIcon() }
        }
        WalletKey, HiddenWalletKey -> AnimatedContent(
            targetState = walletShowingDetail,
            transitionSpec = {
                if (reducedMotion) EnterTransition.None togetherWith ExitTransition.None
                else NavigationMotion.walletActions(entering = targetState)
            },
            contentAlignment = Alignment.CenterEnd,
            label = "wallet-actions",
        ) { detail ->
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (!detail) {
                    val addCardDescription = walletAddLabel()
                    val canAdd = wallet?.canAdd != false
                    IconButton({ if (wallet?.detail != true) wallet?.add?.invoke() }, Modifier.testTag("wallet-add").semantics {
                        contentDescription = addCardDescription
                    }, enabled = canAdd) { AddIcon(enabled = canAdd) }
                } else {
                    wallet?.flip?.let { flip ->
                        val description = if (wallet.flipped) walletFlipLabel(false) else walletFlipLabel(true)
                        IconButton(flip, Modifier.testTag("wallet-flip").semantics { contentDescription = description },
                            enabled = wallet.enabled) {
                            if (wallet.flipLoading) CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                            else WalletFlipIcon()
                        }
                    }
                    val editLabel = stringResource(R.string.nav_edit)
                    IconButton({ wallet?.edit?.invoke() },
                        Modifier.testTag("wallet-edit").semantics { contentDescription = editLabel }, enabled = wallet?.enabled == true) {
                        EditIcon()
                    }
                    DeleteIconButton(stringResource(R.string.wallet_delete_card),
                        { wallet?.delete?.invoke() }, Modifier.testTag("wallet-delete"), enabled = wallet?.enabled == true)
                }
            }
        }
        NavigationSettingsKey -> NavigationSettingsActions(navigation)
        FxSettingsKey -> FxSettingsActions(fx)
        AccountGroupsKey -> AccountGroupsActions(toolbars.accountGroups)
        WalletFaceLibraryKey -> WalletFaceLibraryActions(toolbars.walletFaces)
        AccountsKey, HiddenAccountsKey -> {
            IconButton({ open(AccountGroupsKey) }, Modifier.testTag("account-groups-open").semantics {
                contentDescription = accountGroupsDescription
            }) { GroupsIcon() }
            IconButton({ open(AccountEditKey()) }, Modifier.semantics {
                contentDescription = addAccountDescription
            }) { AddIcon() }
        }
        InvestmentsKey, HiddenInvestmentsKey -> IconButton({ open(InstrumentLibraryKey) }, Modifier.semantics {
            contentDescription = instrumentLibraryDescription
        }) { MenuIcon() }
        InstrumentLibraryKey -> InstrumentLibraryActions(
            { open(TypesKey) }, { open(InstrumentEditKey()) })
        is TypeEditKey -> TypeEditActions(toolbars.type)
        is InstrumentEditKey -> {
            current.id?.let { id -> DeleteIconButton(
                stringResource(dev.valnook.feature.investments.R.string.instrument_delete),
                { onDeleteInstrument(id) }, Modifier.testTag("instrument-delete-open")) }
            InstrumentEditSaveAction(toolbars.instrument)
        }
        TypesKey -> TypesActions { open(TypeEditKey()) }
        is DividendFormKey -> DividendSaveAction(toolbars.dividend)
        is AccountKey -> CompactEditButton(stringResource(R.string.nav_edit),
            { open(AccountEditKey(current.id)) })
        is InstrumentKey -> CompactEditButton(stringResource(R.string.nav_edit),
            { open(InstrumentEditKey(current.id)) })
        is CashBalanceEditKey -> CashBalanceSaveAction(toolbars.balance)
        is DepositFormKey -> DepositSaveAction(toolbars.deposit)
        is CashKey -> DeleteIconButton(
            stringResource(dev.valnook.feature.accounts.R.string.account_delete_balance_account),
            { onDeleteAccount(current.accountId, current.cashAccountId) }, Modifier.testTag("cash-delete-open"))
        is AccountEditKey -> {
            current.id?.let { id -> DeleteIconButton(
                stringResource(dev.valnook.feature.accounts.R.string.account_delete_account),
                { onDeleteAccount(id, null) }, Modifier.testTag("account-delete-open"),
                enabled = toolbars.accountEdit?.enabled == true) }
            IconButton({ toolbars.editSort?.invoke() },
            Modifier.testTag("subaccount-order-open").semantics { contentDescription = subaccountSortDescription },
            enabled = toolbars.editSort != null) { SortIcon() }
            AccountEditSaveAction(toolbars.accountEdit)
        }
        else -> Unit
    }
}

@Composable
private fun CalendarTopBarActions(
    calendar: dev.valnook.feature.calendar.CalendarToolbarState?,
    reminderAttention: Boolean,
    onReminders: () -> Unit,
) {
    var filterMenuOpen by remember { mutableStateOf(false) }
    if (calendar?.showToday == true) {
        TextButton(calendar.onToday, Modifier.testTag("calendar-today")) {
            Text(stringResource(dev.valnook.feature.calendar.R.string.calendar_today))
        }
    }
    val filterLabel = stringResource(dev.valnook.feature.calendar.R.string.calendar_filter_title)
    val filterActive = calendar?.filter != null &&
        calendar.filter != dev.valnook.domain.calendar.CalendarLayerFilter.ALL
    Box {
        IconButton({ filterMenuOpen = true }, Modifier.testTag("calendar-filter")
            .semantics { contentDescription = filterLabel }) {
            BadgedBox({ if (filterActive) Badge(Modifier.testTag("calendar-filter-dot")) }) {
                FaIcon(FaIcons.sliders, null, Modifier.size(20.dp))
            }
        }
        ValnookMenu(filterMenuOpen, { filterMenuOpen = false }) {
            val options = listOf(
                dev.valnook.domain.calendar.CalendarLayerFilter.ALL to
                    dev.valnook.feature.calendar.R.string.calendar_filter_all,
                dev.valnook.domain.calendar.CalendarLayerFilter.RETURNS to
                    dev.valnook.feature.calendar.R.string.calendar_filter_returns,
                dev.valnook.domain.calendar.CalendarLayerFilter.EVENTS to
                    dev.valnook.feature.calendar.R.string.calendar_filter_events,
            )
            options.forEach { (filter, labelRes) ->
                ValnookMenuItem(
                    text = stringResource(labelRes),
                    onClick = {
                        calendar?.onFilter?.invoke(filter)
                        filterMenuOpen = false
                    },
                    selected = calendar?.filter == filter,
                )
            }
        }
    }
    val reminderLabel = stringResource(dev.valnook.feature.calendar.R.string.calendar_reminders)
    IconButton(onReminders, Modifier.testTag("calendar-reminders-open")
        .semantics { contentDescription = reminderLabel }) {
        BadgedBox({ if (reminderAttention) Badge(Modifier.testTag("calendar-reminders-dot")) }) {
            FaIcon(FaIcons.bell, null, Modifier.size(20.dp))
        }
    }
}
