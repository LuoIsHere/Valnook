package dev.valnook.data.calendar

import androidx.room.withTransaction
import dev.valnook.data.database.RecordedRecurringRow
import dev.valnook.data.database.ValnookDatabase
import dev.valnook.data.repository.RoomOverview
import dev.valnook.data.repository.RoomRecurringBills
import dev.valnook.domain.calendar.CalendarBillsSummary
import dev.valnook.domain.calendar.CalendarCreditEvent
import dev.valnook.domain.calendar.CalendarDayDetail
import dev.valnook.domain.calendar.CalendarDaySummary
import dev.valnook.domain.calendar.CalendarDepositEvent
import dev.valnook.domain.calendar.CalendarDotKind
import dev.valnook.domain.calendar.CalendarMonthData
import dev.valnook.domain.calendar.CalendarRecurringEvent
import dev.valnook.domain.calendar.CalendarRepository
import dev.valnook.domain.calendar.CalendarScheduledEvent
import dev.valnook.domain.calendar.CreditCalendarEventKind
import dev.valnook.domain.calendar.RecurringCalendarStatus
import dev.valnook.domain.calculation.CreditBillingCalendar
import dev.valnook.domain.fx.FxRateResolver
import dev.valnook.domain.model.AccountIcon
import dev.valnook.domain.model.AssetSnapshot
import dev.valnook.domain.model.BalanceAccountType
import dev.valnook.domain.model.BillType
import dev.valnook.domain.model.CashAccount
import dev.valnook.domain.model.CreditAccountProfile
import dev.valnook.domain.model.Currency
import dev.valnook.domain.model.RecurringBill
import dev.valnook.domain.model.RecurringSchedule
import dev.valnook.domain.model.RecurringState
import dev.valnook.domain.repository.LedgerPeriod
import dev.valnook.domain.repository.PagedCashRepository
import dev.valnook.domain.repository.observeCreditCycleSummary
import dev.valnook.domain.time.CivilDate
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import java.math.BigDecimal
import java.math.MathContext
import java.math.RoundingMode
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.YearMonth
import java.time.ZoneId

/**
 * Room-backed read-only calendar aggregation shared by the calendar screen, reminder worker, and widgets.
 * Queries only the requested month (plus one prior close per synced instrument) and never scans full price history.
 */
class RoomCalendarRepository(
    private val db: ValnookDatabase,
    private val cashRepository: PagedCashRepository,
    private val clock: Clock,
) : CalendarRepository {
    private val overview = RoomOverview(db)
    private val recurringBills = RoomRecurringBills(db)

    override fun observeMonth(year: Long, month: Int): Flow<CalendarMonthData> =
        db.invalidationTracker.createFlow(
            "savings_accounts",
            "cash_accounts",
            "credit_account_profiles",
            "term_deposits",
            "instruments",
            "investments",
            "investment_trades",
            "instrument_price_history",
            "instrument_quote_links",
            "quote_local_state",
            "quote_gaps",
            "bill_entries",
            "recurring_bills",
            "app_settings",
            "fx_rates",
            "fx_rate_history",
        ).map { loadMonth(year, month) }.flowOn(Dispatchers.IO)

    override suspend fun upcomingEvents(fromEpochDay: Long, days: Int): List<CalendarScheduledEvent> {
        if (days <= 0) return emptyList()
        val endDay = fromEpochDay + days - 1
        val zone = clock.zone
        val today = LocalDate.now(clock)
        val snapshot = db.withTransaction { overview.snapshot() }
        val recurring = recurringBills.all()
        val recorded = db.recurring().recordedOccurrences()
        val accountNames = snapshot.accounts.associate { it.id to it.name }
        val result = mutableListOf<CalendarScheduledEvent>()

        result += creditScheduledEvents(snapshot, fromEpochDay, endDay, today, zone)
        result += recurringScheduledEvents(recurring, recorded, fromEpochDay, endDay)
        result += snapshot.deposits
            .filter { !it.closed && it.end_epoch_day in fromEpochDay..endDay }
            .map { deposit ->
                CalendarScheduledEvent.DepositMaturing(
                    depositId = deposit.id,
                    accountName = accountNames[deposit.account_id].orEmpty(),
                    currency = deposit.currency,
                    principalMinor = deposit.principal_minor,
                    expectedInterestMinor = deposit.expected_interest_minor,
                    epochDay = deposit.end_epoch_day,
                )
            }
        return result.sortedBy { it.epochDay }
    }

    private suspend fun loadMonth(year: Long, month: Int): CalendarMonthData {
        val zone = clock.zone
        val today = LocalDate.now(clock)
        val todayDay = today.toEpochDay()
        val firstDay = CivilDate(year, month, 1).epochDay()
        val lastDay = firstDay + CivilDate.daysInMonth(year, month) - 1
        val endMsExclusive = LocalDate.ofEpochDay(lastDay + 1).atStartOfDay(zone).toInstant().toEpochMilli()
        val startMs = LocalDate.ofEpochDay(firstDay).atStartOfDay(zone).toInstant().toEpochMilli()

        val snapshot = db.withTransaction { overview.snapshot() }
        val base = snapshot.settings.baseCurrency
        val ratesByDay = loadHistoryRates(base, firstDay, lastDay)
        val resolver = FxRateResolver(snapshot.settings, snapshot.fx)
        val rateLookup: (String, Long) -> BigDecimal? = { code, day ->
            when {
                base == null -> null
                code == base.code -> BigDecimal.ONE
                else -> ratesByDay[code]?.get(day) ?: resolver.today(code)
            }
        }

        val syncedInstruments = snapshot.instruments.filter { it.priceSynced }
        val returns = if (syncedInstruments.isEmpty()) {
            DailyReturnsResult(emptyMap(), null, false)
        } else {
            loadDailyReturns(syncedInstruments, firstDay, lastDay, endMsExclusive, zone, base, rateLookup)
        }

        val accountNames = snapshot.accounts.associate { it.id to it.name }
        val accountIcons = snapshot.accounts.associate { it.id to it.icon }
        val cashLabels = snapshot.cash.associate { cash ->
            val parent = accountNames[cash.account_id].orEmpty()
            val label = listOf(parent, cash.name).filter { it.isNotBlank() }.distinct().joinToString(" · ")
            cash.id to label
        }
        val creditEvents = loadCreditMonthEvents(snapshot, firstDay, lastDay, today, zone, accountNames, accountIcons)
        val recurringEvents = loadRecurringMonthEvents(firstDay, lastDay, todayDay, cashLabels)
        val depositEvents = snapshot.deposits
            .filter { !it.closed && it.end_epoch_day in firstDay..lastDay }
            .map { deposit ->
                CalendarDepositEvent(
                    accountId = deposit.account_id,
                    depositId = deposit.id,
                    accountName = accountNames[deposit.account_id].orEmpty(),
                    currency = deposit.currency,
                    principalMinor = deposit.principal_minor,
                    expectedInterestMinor = deposit.expected_interest_minor,
                    epochDay = deposit.end_epoch_day,
                    accountIcon = accountIcons[deposit.account_id] ?: AccountIcon(),
                )
            }
        val billsByDay = loadBillsSummaries(startMs, endMsExclusive, zone, base, rateLookup)

        return assembleMonthData(
            year = year,
            month = month,
            todayDay = todayDay,
            snapshot = snapshot,
            hasSyncedHoldings = syncedInstruments.isNotEmpty(),
            returns = returns,
            creditEvents = creditEvents,
            recurringEvents = recurringEvents,
            depositEvents = depositEvents,
            billsByDay = billsByDay,
        )
    }

    private suspend fun loadDailyReturns(
        synced: List<dev.valnook.domain.model.Instrument>,
        fromDay: Long,
        toDay: Long,
        endMsExclusive: Long,
        zone: ZoneId,
        base: Currency?,
        rateLookup: (String, Long) -> BigDecimal?,
    ): DailyReturnsResult {
        val ids = synced.map { it.id }
        val monthCloses = db.statistics().serviceClosesInRange(ids, fromDay, toDay)
        val prevCloses = db.statistics().latestServiceClosesBefore(ids, fromDay)
        val trades = db.statistics().tradesForInstrumentsUpTo(ids, endMsExclusive)
        val combinedCloses = (prevCloses + monthCloses)
            .mapNotNull { row -> row.close_day?.let { DailyReturnClose(row.instrument_id, it, row.price_e5) } }
        val mappedTrades = trades.map {
            DailyReturnTrade(
                it.instrument_id, it.direction, it.quantity_e8, it.execution_price_e8,
                it.amount_minor, it.fee_minor, it.occurred_at_ms,
            )
        }
        val instruments = synced.map { DailyReturnInstrument(it.id, it.name, it.symbol, it.currency, true) }
        return DailyInvestmentReturnCalculator.calculateMonth(
            fromDay = fromDay,
            toDay = toDay,
            ledgerZone = zone,
            baseCurrency = base,
            instruments = instruments,
            closes = combinedCloses,
            trades = mappedTrades,
            rateToBase = rateLookup,
        )
    }

    private suspend fun loadCreditMonthEvents(
        snapshot: AssetSnapshot,
        fromDay: Long,
        toDay: Long,
        today: LocalDate,
        zone: ZoneId,
        accountNames: Map<Long, String>,
        accountIcons: Map<Long, AccountIcon> = emptyMap(),
    ): List<CalendarCreditEvent> {
        val ym = YearMonth.from(LocalDate.ofEpochDay(fromDay))
        val events = mutableListOf<CalendarCreditEvent>()
        val cards = snapshot.cash.filter { it.type == BalanceAccountType.CREDIT && it.creditProfile != null }
        for (card in cards) {
            val profile = requireNotNull(card.creditProfile)
            val cardName = listOf(accountNames[card.account_id].orEmpty(), card.name)
                .filter { it.isNotBlank() }.joinToString(" · ")
            val icon = accountIcons[card.account_id] ?: AccountIcon()
            events += buildCardEventsForRange(
                card, profile, cardName, icon,
                listOf(ym.minusMonths(1), ym, ym.plusMonths(1)),
                fromDay, toDay, today, zone,
            )
        }
        return events
    }

    private suspend fun buildCardEventsForRange(
        card: CashAccount,
        profile: CreditAccountProfile,
        cardName: String,
        accountIcon: AccountIcon,
        months: List<YearMonth>,
        fromDay: Long,
        toDay: Long,
        today: LocalDate,
        zone: ZoneId,
    ): List<CalendarCreditEvent> {
        val events = mutableListOf<CalendarCreditEvent>()
        val currentSummary = runCatching {
            cashRepository.observeCreditCycleSummary(card.id, profile, today, zone).first()
        }.getOrNull()
        for (month in months) {
            val cycle = runCatching { CreditBillingCalendar.cycle(month, profile) }.getOrNull() ?: continue
            val stmtDay = cycle.statement.toEpochDay()
            if (stmtDay in fromDay..toDay) {
                val period = LedgerPeriod.days(cycle.start, cycle.end, zone)
                val totals = cashRepository.observeCycleTotals(card.id, period).first()
                events += CalendarCreditEvent(
                    accountId = card.account_id,
                    cashAccountId = card.id,
                    cardName = cardName,
                    currency = card.currency,
                    kind = CreditCalendarEventKind.STATEMENT,
                    epochDay = stmtDay,
                    cycleNetSpentMinor = totals.netSpentMinor,
                    accountIcon = accountIcon,
                )
            }
            val dueDay = cycle.due.toEpochDay()
            if (dueDay in fromDay..toDay) {
                val billed = cycle.statement <= today
                val remaining = if (billed && currentSummary?.previous?.due == cycle.due) {
                    currentSummary.previousRemainingMinor
                } else {
                    null
                }
                events += CalendarCreditEvent(
                    accountId = card.account_id,
                    cashAccountId = card.id,
                    cardName = cardName,
                    currency = card.currency,
                    kind = CreditCalendarEventKind.DUE,
                    epochDay = dueDay,
                    previousRemainingMinor = remaining,
                    billed = billed,
                    accountIcon = accountIcon,
                )
            }
        }
        val tempEnd = profile.tempLimitEndEpochDay
        val tempDelta = profile.tempLimitDeltaMinor
        val fixedLimit = profile.creditLimitMinor
        if (profile.limitSourceAccountId == null && tempEnd != null && tempDelta != null && tempDelta > 0L &&
            fixedLimit != null && tempEnd in fromDay..toDay
        ) {
            events += CalendarCreditEvent(
                accountId = card.account_id,
                cashAccountId = card.id,
                cardName = cardName,
                currency = card.currency,
                kind = CreditCalendarEventKind.TEMP_LIMIT_END,
                epochDay = tempEnd,
                fixedLimitMinor = fixedLimit,
                tempLimitDeltaMinor = tempDelta,
                accountIcon = accountIcon,
            )
        }
        return events
    }

    private suspend fun creditScheduledEvents(
        snapshot: AssetSnapshot,
        fromDay: Long,
        toDay: Long,
        today: LocalDate,
        zone: ZoneId,
    ): List<CalendarScheduledEvent> {
        val accountNames = snapshot.accounts.associate { it.id to it.name }
        val startYm = YearMonth.from(LocalDate.ofEpochDay(fromDay)).minusMonths(1)
        val endYm = YearMonth.from(LocalDate.ofEpochDay(toDay)).plusMonths(1)
        val months = buildList {
            var cur = startYm
            while (!cur.isAfter(endYm)) {
                add(cur)
                cur = cur.plusMonths(1)
            }
        }
        val result = mutableListOf<CalendarScheduledEvent>()
        val cards = snapshot.cash.filter { it.type == BalanceAccountType.CREDIT && it.creditProfile != null }
        for (card in cards) {
            val profile = requireNotNull(card.creditProfile)
            val cardName = listOf(accountNames[card.account_id].orEmpty(), card.name)
                .filter { it.isNotBlank() }.joinToString(" · ")
            for (event in buildCardEventsForRange(card, profile, cardName, AccountIcon(), months, fromDay, toDay, today, zone)) {
                result += when (event.kind) {
                    CreditCalendarEventKind.DUE -> CalendarScheduledEvent.CreditDue(
                        event.cashAccountId, event.cardName, event.currency, event.epochDay,
                        event.billed, event.previousRemainingMinor,
                    )
                    CreditCalendarEventKind.STATEMENT -> CalendarScheduledEvent.CreditStatement(
                        event.cashAccountId, event.cardName, event.currency, event.epochDay,
                        event.cycleNetSpentMinor ?: 0L,
                    )
                    CreditCalendarEventKind.TEMP_LIMIT_END -> CalendarScheduledEvent.CreditTempLimitEnd(
                        event.cashAccountId, event.cardName, event.currency, event.epochDay,
                        event.fixedLimitMinor ?: 0L,
                    )
                }
            }
        }
        return result
    }

    private suspend fun loadRecurringMonthEvents(
        fromDay: Long,
        toDay: Long,
        todayDay: Long,
        cashLabels: Map<Long, String>,
    ): List<CalendarRecurringEvent> {
        val items = recurringBills.all()
        if (items.isEmpty()) return emptyList()
        val categories = db.bills().categories().associateBy { it.id }
        val recordedByKey = db.recurring().recordedOccurrences()
            .associate { (it.recurring_id to it.recurring_index) to it.id }
        val result = mutableListOf<CalendarRecurringEvent>()
        for (item in items) {
            if (item.state == RecurringState.ENDED && recordedByKey.keys.none { it.first == item.id }) continue
            val isWaitingRate = item.waitingCount(todayDay) > 0
            val cat = (item.subCategoryId ?: item.categoryId)?.let(categories::get)
            val iconKey = if (item.type == BillType.TRANSFER) "repeat" else cat?.icon_key ?: "circle-question"
            val colorKey = if (item.type == BillType.TRANSFER) "grey" else cat?.color_key ?: "grey"
            val occurrences = RecurringSchedule.occurrencesInRange(item.rule, 0, fromDay, toDay)
            for (occ in occurrences) {
                val recordedBillId = recordedByKey[item.id to occ.index]
                // Manually skipped past occurrences are omitted rather than shown as scheduled.
                if (recordedBillId == null && occ.index < item.nextIndex) continue
                val status = when {
                    recordedBillId != null -> RecurringCalendarStatus.RECORDED
                    isWaitingRate && occ.epochDay <= todayDay -> RecurringCalendarStatus.MISSING_RATE
                    item.state == RecurringState.PAUSED && item.pauseReason != null -> RecurringCalendarStatus.PAUSED
                    else -> RecurringCalendarStatus.PLANNED
                }
                result += CalendarRecurringEvent(
                    recurringId = item.id,
                    index = occ.index,
                    name = item.name,
                    currency = item.currency,
                    amountMinor = item.amountMinor,
                    accountLabel = item.cashAccountId?.let(cashLabels::get).orEmpty(),
                    status = status,
                    epochDay = occ.epochDay,
                    recordedBillId = recordedBillId,
                    billType = item.type,
                    categoryIconKey = iconKey,
                    categoryColorKey = colorKey,
                )
            }
        }
        return result
    }

    private fun recurringScheduledEvents(
        items: List<RecurringBill>,
        recorded: List<RecordedRecurringRow>,
        fromDay: Long,
        toDay: Long,
    ): List<CalendarScheduledEvent> {
        val recordedKeys = recorded.map { it.recurring_id to it.recurring_index }.toSet()
        val result = mutableListOf<CalendarScheduledEvent>()
        for (item in items) {
            if (item.state != RecurringState.ACTIVE) continue
            for (occ in RecurringSchedule.occurrencesInRange(item.rule, 0, fromDay, toDay)) {
                if ((item.id to occ.index) in recordedKeys) continue
                result += CalendarScheduledEvent.RecurringDue(
                    recurringId = item.id,
                    index = occ.index,
                    name = item.name,
                    currency = item.currency,
                    amountMinor = item.amountMinor,
                    epochDay = occ.epochDay,
                )
            }
        }
        return result
    }

    private suspend fun loadBillsSummaries(
        startMs: Long,
        endMsExclusive: Long,
        zone: ZoneId,
        base: Currency?,
        rateLookup: (String, Long) -> BigDecimal?,
    ): Map<Long, CalendarBillsSummary> {
        val rows = db.bills().observeRange(startMs, endMsExclusive).first()
        if (rows.isEmpty()) return emptyMap()
        val grouped = rows.groupBy { row ->
            Instant.ofEpochMilli(row.bill.occurred_at_ms).atZone(zone).toLocalDate().toEpochDay()
        }
        return grouped.mapValues { (day, dayRows) ->
            var expense = BigDecimal.ZERO
            var income = BigDecimal.ZERO
            var incomplete = false
            for (row in dayRows) {
                val bill = row.bill
                if (!bill.count_in_stats || bill.parent_id != null) continue
                if (bill.type != BillType.EXPENSE.name && bill.type != BillType.INCOME.name) continue
                val currency = Currency.of(bill.account_currency_code)
                val baseAmount = BigDecimal.valueOf(bill.account_amount_minor, currency.fraction_digits)
                val amount = if (bill.type == BillType.EXPENSE.name) {
                    val paidMinor = (bill.amount_minor - bill.discount_minor).coerceAtLeast(0L)
                    val remainingMinor = (paidMinor - row.refunded_minor - row.reimbursed_minor).coerceAtLeast(0L)
                    when {
                        paidMinor <= 0L || remainingMinor <= 0L -> BigDecimal.ZERO
                        remainingMinor >= paidMinor -> baseAmount
                        else -> baseAmount.multiply(BigDecimal.valueOf(remainingMinor))
                            .divide(BigDecimal.valueOf(paidMinor), MathContext.DECIMAL128)
                    }
                } else {
                    baseAmount
                }
                val rate = if (base == null) null else rateLookup(currency.code, day)
                if (base != null && rate == null) {
                    incomplete = true
                } else {
                    val converted = if (rate != null) amount.multiply(rate) else amount
                    if (bill.type == BillType.EXPENSE.name) expense = expense.add(converted)
                    else income = income.add(converted)
                }
            }
            val expMinor = base?.let { expense.movePointRight(it.fraction_digits).setScale(0, RoundingMode.HALF_UP).longValueExact() }
            val incMinor = base?.let { income.movePointRight(it.fraction_digits).setScale(0, RoundingMode.HALF_UP).longValueExact() }
            CalendarBillsSummary(day, dayRows.size, base, expMinor, incMinor, incomplete)
        }
    }

    private suspend fun loadHistoryRates(
        base: Currency?,
        fromDay: Long,
        toDay: Long,
    ): Map<String, Map<Long, BigDecimal>> {
        if (base == null) return emptyMap()
        val quotes = Currency.supported.map { it.code }.filter { it != base.code }
        return db.fx().historyFor(base.code, quotes, fromDay, toDay)
            .groupBy { it.quote_currency }
            .mapValues { (_, rows) ->
                rows.associate { row ->
                    row.local_day to BigDecimal.ONE.divide(BigDecimal(row.rate), MathContext.DECIMAL128)
                }
            }
    }

    private fun assembleMonthData(
        year: Long,
        month: Int,
        todayDay: Long,
        snapshot: AssetSnapshot,
        hasSyncedHoldings: Boolean,
        returns: DailyReturnsResult,
        creditEvents: List<CalendarCreditEvent>,
        recurringEvents: List<CalendarRecurringEvent>,
        depositEvents: List<CalendarDepositEvent>,
        billsByDay: Map<Long, CalendarBillsSummary>,
    ): CalendarMonthData {
        val creditByDay = creditEvents.groupBy { it.epochDay }
        val recurringByDay = recurringEvents.groupBy { it.epochDay }
        val depositByDay = depositEvents.groupBy { it.epochDay }
        val activeDays = (returns.byDay.keys + creditByDay.keys + recurringByDay.keys +
            depositByDay.keys + billsByDay.keys).toSortedSet()

        val details = mutableMapOf<Long, CalendarDayDetail>()
        val summaries = mutableMapOf<Long, CalendarDaySummary>()
        var remainingDueCount = 0

        for (day in activeDays) {
            val dayReturn = returns.byDay[day]
            val dayCredits = creditByDay[day].orEmpty()
            val dayRecurring = recurringByDay[day].orEmpty()
            val dayDeposits = depositByDay[day].orEmpty()
            val dayBills = billsByDay[day]

            val dots = buildSet {
                if (dayCredits.isNotEmpty()) add(CalendarDotKind.CREDIT)
                if (dayRecurring.isNotEmpty()) add(CalendarDotKind.RECURRING)
                if (dayDeposits.isNotEmpty()) add(CalendarDotKind.DEPOSIT)
            }
            summaries[day] = CalendarDaySummary(
                epochDay = day,
                returnMinor = dayReturn?.totalPnlMinor,
                returnIncomplete = dayReturn?.incomplete ?: false,
                dots = dots,
                returnCurrency = dayReturn?.summaryCurrency,
            )
            details[day] = CalendarDayDetail(day, dayReturn, dayCredits, dayRecurring, dayDeposits, dayBills)

            if (day >= todayDay) {
                remainingDueCount += dayCredits.count {
                    (it.kind == CreditCalendarEventKind.DUE && (!it.billed || (it.previousRemainingMinor ?: 0L) > 0L)) ||
                        it.kind == CreditCalendarEventKind.TEMP_LIMIT_END
                }
                remainingDueCount += dayRecurring.count {
                    it.status == RecurringCalendarStatus.PLANNED || it.status == RecurringCalendarStatus.MISSING_RATE
                }
                remainingDueCount += dayDeposits.size
            }
        }

        return CalendarMonthData(
            year = year,
            month = month,
            baseCurrency = snapshot.settings.baseCurrency,
            hasSyncedHoldings = hasSyncedHoldings,
            gainLossScheme = snapshot.settings.gainLossColors,
            monthReturnMinor = returns.monthTotalMinor,
            monthReturnIncomplete = returns.monthIncomplete,
            remainingDueCount = remainingDueCount,
            daySummaries = summaries,
            dayDetails = details,
        )
    }
}
