package dev.valnook.domain.repository

import dev.valnook.domain.calculation.CreditBillingCalendar
import dev.valnook.domain.calculation.CreditCycleSummary
import dev.valnook.domain.model.CreditAccountProfile
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import java.time.LocalDate
import java.time.ZoneId

/**
 * The cycle [today] is in with its bills, and the statement before it with what it left owing (the balance just
 * before this cycle began). Emits again whenever a bill or the balance changes. Throws the calendar's error when the
 * profile's statement day or due rule is not usable.
 */
fun PagedCashRepository.observeCreditCycleSummary(cashAccountId: Long, profile: CreditAccountProfile,
    today: LocalDate, zone: ZoneId): Flow<CreditCycleSummary> {
    val current = CreditBillingCalendar.currentCycle(today, profile)
    val previous = CreditBillingCalendar.cycle(current.month.minusMonths(1), profile)
    val period = current.period(zone)
    return combine(observeCycleTotals(cashAccountId, period), observeBalanceBefore(cashAccountId, period.startMs)) { totals, balance ->
        CreditCycleSummary.of(current, totals, previous, balance)
    }
}
