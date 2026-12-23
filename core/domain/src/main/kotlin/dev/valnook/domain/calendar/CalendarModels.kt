package dev.valnook.domain.calendar

import dev.valnook.domain.model.AccountIcon
import dev.valnook.domain.model.BillType
import dev.valnook.domain.model.Currency
import dev.valnook.domain.model.GainLossColorScheme

/** Which overlays are drawn on calendar grid cells and shown in day detail sections. */
enum class CalendarLayerFilter { ALL, RETURNS, EVENTS }

/** Categories of dots drawn beneath a calendar day cell (at most three dots rendered). */
enum class CalendarDotKind { CREDIT, RECURRING, DEPOSIT }

enum class CreditCalendarEventKind { STATEMENT, DUE, TEMP_LIMIT_END }

enum class RecurringCalendarStatus { RECORDED, PLANNED, MISSING_RATE, PAUSED }

data class CalendarInstrumentReturn(
    val instrumentId: Long,
    val name: String,
    val symbol: String,
    val currency: Currency,
    /** Daily P&L in [currency] whenever closing prices exist, even when FX conversion is unavailable. */
    val nativePnlMinor: Long?,
    /** Daily P&L converted to the day's base currency; equals [nativePnlMinor] when same currency. */
    val convertedPnlMinor: Long?,
    /** Return-rate denominator MV(prev) + buyCost in base (or native when no base) currency. */
    val denominatorMinor: Long?,
    val changeBasisPoints: Int?,
    val missingClose: Boolean,
    val missingRate: Boolean,
)

data class CalendarDayReturn(
    val epochDay: Long,
    val baseCurrency: Currency?,
    val totalPnlMinor: Long?,
    val changeBasisPoints: Int?,
    val incomplete: Boolean,
    val items: List<CalendarInstrumentReturn>,
    /** Currency of [totalPnlMinor]: [baseCurrency] if set, else the single shared native currency, else null. */
    val summaryCurrency: Currency? = baseCurrency,
)

data class CalendarCreditEvent(
    val accountId: Long,
    val cashAccountId: Long,
    val cardName: String,
    val currency: Currency,
    val kind: CreditCalendarEventKind,
    val epochDay: Long,
    val cycleNetSpentMinor: Long? = null,
    val previousRemainingMinor: Long? = null,
    val billed: Boolean = false,
    val fixedLimitMinor: Long? = null,
    val tempLimitDeltaMinor: Long? = null,
    val accountIcon: AccountIcon = AccountIcon(),
)

data class CalendarRecurringEvent(
    val recurringId: Long,
    val index: Int,
    val name: String,
    val currency: Currency,
    val amountMinor: Long,
    val accountLabel: String,
    val status: RecurringCalendarStatus,
    val epochDay: Long,
    val recordedBillId: Long? = null,
    val billType: BillType = BillType.EXPENSE,
    val categoryIconKey: String = "circle-question",
    val categoryColorKey: String = "grey",
)

data class CalendarDepositEvent(
    val accountId: Long,
    val depositId: Long,
    val accountName: String,
    val currency: Currency,
    val principalMinor: Long,
    val expectedInterestMinor: Long,
    val epochDay: Long,
    val accountIcon: AccountIcon = AccountIcon(),
)

data class CalendarBillsSummary(
    val epochDay: Long,
    val count: Int,
    val baseCurrency: Currency?,
    val expenseMinor: Long?,
    val incomeMinor: Long?,
    val incomplete: Boolean,
)

data class CalendarDaySummary(
    val epochDay: Long,
    val returnMinor: Long?,
    val returnIncomplete: Boolean,
    val dots: Set<CalendarDotKind>,
    val returnCurrency: Currency? = null,
)

data class CalendarDayDetail(
    val epochDay: Long,
    val investmentReturn: CalendarDayReturn?,
    val creditEvents: List<CalendarCreditEvent>,
    val recurringEvents: List<CalendarRecurringEvent>,
    val depositEvents: List<CalendarDepositEvent>,
    val billsSummary: CalendarBillsSummary?,
) {
    val isEmpty: Boolean
        get() = investmentReturn == null &&
            creditEvents.isEmpty() &&
            recurringEvents.isEmpty() &&
            depositEvents.isEmpty() &&
            billsSummary == null
}

data class CalendarMonthData(
    val year: Long,
    val month: Int,
    val baseCurrency: Currency?,
    val hasSyncedHoldings: Boolean,
    val gainLossScheme: GainLossColorScheme,
    val monthReturnMinor: Long?,
    val monthReturnIncomplete: Boolean,
    val remainingDueCount: Int,
    val daySummaries: Map<Long, CalendarDaySummary>,
    val dayDetails: Map<Long, CalendarDayDetail>,
)

/** Unified upcoming event model shared by reminder planning and future home-screen widgets. */
sealed interface CalendarScheduledEvent {
    val epochDay: Long

    data class CreditDue(
        val cashAccountId: Long,
        val cardName: String,
        val currency: Currency,
        override val epochDay: Long,
        val billed: Boolean,
        val remainingMinor: Long?,
    ) : CalendarScheduledEvent

    data class CreditStatement(
        val cashAccountId: Long,
        val cardName: String,
        val currency: Currency,
        override val epochDay: Long,
        val netSpentMinor: Long,
    ) : CalendarScheduledEvent

    data class CreditTempLimitEnd(
        val cashAccountId: Long,
        val cardName: String,
        val currency: Currency,
        override val epochDay: Long,
        val fixedLimitMinor: Long,
    ) : CalendarScheduledEvent

    data class RecurringDue(
        val recurringId: Long,
        val index: Int,
        val name: String,
        val currency: Currency,
        val amountMinor: Long,
        override val epochDay: Long,
    ) : CalendarScheduledEvent

    data class DepositMaturing(
        val depositId: Long,
        val accountName: String,
        val currency: Currency,
        val principalMinor: Long,
        val expectedInterestMinor: Long,
        override val epochDay: Long,
    ) : CalendarScheduledEvent
}
