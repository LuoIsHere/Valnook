package dev.valnook.app.navigation

import androidx.navigation3.runtime.NavKey
import kotlinx.serialization.Serializable
import dev.valnook.domain.model.Direction
import dev.valnook.feature.investments.TradeFormMode
import dev.valnook.feature.deposits.DepositFormMode

@Serializable data object BillsKey : NavKey
@Serializable data object HiddenBillsKey : NavKey
/** The bill list opened at [date] (ISO), from the statistics page; the same page as [BillsKey], with a way back. */
@Serializable data class BillsDayKey(val date: String) : NavKey
/** One category's bills in [month] (yyyy-MM) among expenses or income; [categoryId] null for bills without one. */
@Serializable data class BillStatsCategoryKey(val categoryId: Long?, val expense: Boolean, val month: String) : NavKey
/** One tag's bills, from [month] (yyyy-MM), or over everything when null. */
@Serializable data class BillTagStatsKey(val tagId: Long, val month: String? = null) : NavKey
/** The bill list on [month] (yyyy-MM), filtered to [expense] (or income) bills without tags; from the statistics page. */
@Serializable data class BillsUntaggedKey(val month: String, val expense: Boolean) : NavKey
/** A month's expense or income statistics (yyyy-MM) on a page of its own, opened from an AI answer. */
@Serializable data class BillStatsMonthKey(val expense: Boolean, val month: String) : NavKey
/**
 * A new bill on [tab], an edit of [billId], or a new bill copied from [copyFromId]. [prefill] is a form filled in
 * elsewhere (see BillPrefill), saved under [operation] when given.
 */
@Serializable data class BillEditorKey(val billId: Long? = null, val copyFromId: Long? = null, val tab: String = "EXPENSE",
    val prefill: String? = null, val operation: String? = null) : NavKey
@Serializable data class BillDetailKey(val id: Long) : NavKey
/** A refund or reimbursement ([type]) of the expense [parentId]. */
@Serializable data class BillSettleKey(val parentId: Long, val type: String) : NavKey
@Serializable data object BillCategoriesKey : NavKey
@Serializable data object BillTagsKey : NavKey
@Serializable data object RecurringBillsKey : NavKey
@Serializable data class RecurringBillEditorKey(
    val recurringId: Long? = null,
    val fromBillId: Long? = null,
    val prefill: String? = null,
    val operation: String? = null,
) : NavKey
@Serializable data class RecurringBillDetailKey(val id: Long) : NavKey
@Serializable data object ReimbursementsKey : NavKey
@Serializable data object BillImagesKey : NavKey
@Serializable data object AiSettingsKey : NavKey
@Serializable data object QuickEntryKey : NavKey
@Serializable data object AiPromptKey : NavKey
@Serializable data object AiGuideKey : NavKey
@Serializable data object PriceSettingsKey : NavKey
@Serializable data object PriceGuideKey : NavKey
@Serializable data object AiChatKey : NavKey
@Serializable data object AccountsKey : NavKey
@Serializable data object AccountGroupsKey : NavKey
@Serializable data object WalletKey : NavKey
@Serializable data object HiddenWalletKey : NavKey
@Serializable data object WalletFaceLibraryKey : NavKey
@Serializable data object InvestmentsKey : NavKey
@Serializable data object StatisticsKey : NavKey
@Serializable data class CalendarKey(val initialEpochDay: Long? = null) : NavKey
@Serializable data object SettingsKey : NavKey
@Serializable data object AboutKey : NavKey
@Serializable data object PrivacyPolicyKey : NavKey
@Serializable data object LicenseKey : NavKey
@Serializable data object ThirdPartyKey : NavKey
@Serializable data object NavigationSettingsKey : NavKey
@Serializable data object AppearanceKey : NavKey
@Serializable data object GlassTuningKey : NavKey
@Serializable data object HiddenAccountsKey : NavKey
@Serializable data object HiddenInvestmentsKey : NavKey
@Serializable data object HiddenStatisticsKey : NavKey
@Serializable data class HiddenCalendarKey(val initialEpochDay: Long? = null) : NavKey
@Serializable data object ReminderSettingsKey : NavKey
@Serializable data object FxSettingsKey : NavKey
@Serializable data object LanguageSettingsKey : NavKey
@Serializable data object LedgerTimeZoneSettingsKey : NavKey
@Serializable data object GainLossColorsKey : NavKey
@Serializable data object ClearDataKey : NavKey
@Serializable data object BackupKey : NavKey
@Serializable data object EncryptionKey : NavKey
@Serializable data object WebAdminKey : NavKey
@Serializable data class AccountKey(val id: Long, val section: String = "CASH") : NavKey
@Serializable data class AccountEditKey(val id: Long? = null) : NavKey
@Serializable data class AccountInvestmentsKey(val accountId: Long, val all: Boolean = false) : NavKey
/** An instrument over every account; [accountId] is the account it was opened from, chosen first for a trade. */
@Serializable data class InstrumentKey(val id: Long, val accountId: Long? = null) : NavKey
@Serializable data class PositionCreateKey(val accountId: Long, val instrumentId: Long? = null) : NavKey
@Serializable data object InstrumentLibraryKey : NavKey
@Serializable data object RealizedProfitKey : NavKey
@Serializable data class InstrumentEditKey(val id: Long? = null) : NavKey
@Serializable data object TypesKey : NavKey
@Serializable data class TypeEditKey(val id: Long? = null, val name: String = "") : NavKey
@Serializable data class CashKey(val accountId: Long, val cashAccountId: Long) : NavKey
@Serializable data class CashBalanceEditKey(val accountId: Long, val cashAccountId: Long) : NavKey
@Serializable data class CashEntryKey(val accountId: Long, val cashAccountId: Long, val entryId: Long) : NavKey
@Serializable data class CashEntryEditKey(val accountId: Long, val cashAccountId: Long, val entryId: Long) : NavKey
/** A trade, or with [dividend] a dividend; the title bar names which before the record loads. */
@Serializable data class TradeDetailKey(val account_id: Long, val trade_id: Long, val dividend: Boolean = false) : NavKey
/**
 * A new dividend on [positionId], or the existing one [tradeId]. [instrumentId], given when a new one opens from the
 * instrument's page, lets it move to another account that has held it.
 */
@Serializable data class DividendFormKey(val accountId: Long, val positionId: Long? = null, val tradeId: Long? = null,
    val instrumentId: Long? = null) : NavKey
/**
 * The page choosing the account for a new buy, sell or dividend of [instrumentId]; [request] names the form waiting
 * for the answer.
 */
@Serializable data class InvestmentAccountPickKey(val instrumentId: Long, val direction: Direction,
    val selectedAccountId: Long, val request: String) : NavKey
@Serializable data class DepositDetailKey(val account_id: Long, val deposit_id: Long) : NavKey
@Serializable data class SettledDepositsKey(val accountId: Long) : NavKey
@Serializable data class TradeFormKey(val accountId: Long, val mode: TradeFormMode,
    val instrumentId: Long? = null, val positionId: Long? = null, val tradeId: Long? = null,
    val direction: Direction = Direction.BUY) : NavKey
@Serializable data class DepositFormKey(val accountId: Long, val mode: DepositFormMode, val id: Long? = null) : NavKey

internal fun NavKey.isRoot(): Boolean = this == BillsKey || this == AccountsKey || this == InvestmentsKey ||
    this == StatisticsKey || this is CalendarKey || this == WalletKey || this == SettingsKey

internal fun dev.valnook.domain.model.NavigationItemId.rootKey(): NavKey = when (this) {
    dev.valnook.domain.model.NavigationItemId.BILLS -> BillsKey
    dev.valnook.domain.model.NavigationItemId.WALLET -> WalletKey
    dev.valnook.domain.model.NavigationItemId.ACCOUNTS -> AccountsKey
    dev.valnook.domain.model.NavigationItemId.INVESTMENTS -> InvestmentsKey
    dev.valnook.domain.model.NavigationItemId.STATISTICS -> StatisticsKey
    dev.valnook.domain.model.NavigationItemId.CALENDAR -> CalendarKey()
    dev.valnook.domain.model.NavigationItemId.SETTINGS -> SettingsKey
}

internal fun dev.valnook.domain.model.NavigationItemId.hiddenKey(): NavKey = when (this) {
    dev.valnook.domain.model.NavigationItemId.BILLS -> HiddenBillsKey
    dev.valnook.domain.model.NavigationItemId.WALLET -> HiddenWalletKey
    dev.valnook.domain.model.NavigationItemId.ACCOUNTS -> HiddenAccountsKey
    dev.valnook.domain.model.NavigationItemId.INVESTMENTS -> HiddenInvestmentsKey
    dev.valnook.domain.model.NavigationItemId.STATISTICS -> HiddenStatisticsKey
    dev.valnook.domain.model.NavigationItemId.CALENDAR -> HiddenCalendarKey()
    dev.valnook.domain.model.NavigationItemId.SETTINGS -> SettingsKey
}
