package dev.valnook.feature.bills

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dev.valnook.domain.fx.FxContext
import dev.valnook.domain.fx.FxRateResolver
import dev.valnook.domain.model.AppSettings
import dev.valnook.domain.model.BillCategory
import dev.valnook.domain.model.BillType
import dev.valnook.domain.model.Currency
import dev.valnook.domain.model.RecurringBill
import dev.valnook.domain.model.RecurringPauseReason
import dev.valnook.domain.model.RecurringSchedule
import dev.valnook.domain.model.RecurringState
import dev.valnook.domain.repository.BillAccountChoice
import dev.valnook.domain.repository.BillRepository
import dev.valnook.domain.repository.RecurringBillRepository
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import java.math.BigDecimal
import java.math.RoundingMode
import java.time.Clock
import java.time.Instant
import java.time.ZoneId

data class RecurringMonthlyTotals(
    val base: Currency?,
    val expense: BigDecimal,
    val income: BigDecimal,
    val partial: Boolean,
)

data class RecurringBillsState(
    val loaded: Boolean = false,
    val active: List<RecurringBill> = emptyList(),
    val paused: List<RecurringBill> = emptyList(),
    val ended: List<RecurringBill> = emptyList(),
    val categories: Map<Long, BillCategory> = emptyMap(),
    val accounts: Map<Long, BillAccountChoice> = emptyMap(),
    val monthly: RecurringMonthlyTotals? = null,
    val todayEpochDay: Long = 0L,
)

class RecurringBillsViewModel(
    recurring: RecurringBillRepository,
    bills: BillRepository,
    settings: Flow<AppSettings>,
    fx: Flow<FxContext>,
    clock: Clock,
    ledgerZone: StateFlow<ZoneId> = MutableStateFlow(clock.zone),
) : ViewModel() {
    val state: StateFlow<RecurringBillsState> = combine(
        combine(recurring.observeAll(), bills.observeCategories(), bills.observeAccountChoices(), ::Triple),
        combine(settings, fx, ledgerZone, ::Triple),
    ) { (items, cats, accs), (appSettings, fxContext, zone) ->
        val today = Instant.ofEpochMilli(clock.millis()).atZone(zone).toLocalDate().toEpochDay()
        val active = items.filter { it.state == RecurringState.ACTIVE }
            .sortedWith(compareBy({ it.nextDueEpochDay ?: Long.MAX_VALUE }, { it.name }, { it.id }))
        val paused = items.filter { it.state == RecurringState.PAUSED }
            .sortedWith(compareBy(
                { it.pauseReason == null || it.pauseReason == RecurringPauseReason.USER },
                { it.name },
                { it.id },
            ))
        val ended = items.filter { it.state == RecurringState.ENDED }
            .sortedWith(compareBy({ it.name }, { it.id }))
        RecurringBillsState(
            loaded = true,
            active = active,
            paused = paused,
            ended = ended,
            categories = cats.associateBy { it.id },
            accounts = accs.associateBy { it.cashAccountId },
            monthly = computeMonthly(active, appSettings, fxContext),
            todayEpochDay = today,
        )
    }.stateIn(viewModelScope, SharingStarted.Eagerly, RecurringBillsState())

    private fun computeMonthly(
        active: List<RecurringBill>,
        settings: AppSettings,
        fx: FxContext,
    ): RecurringMonthlyTotals {
        val base = settings.baseCurrency
        val resolver = FxRateResolver(settings, fx)
        var expense = BigDecimal.ZERO
        var income = BigDecimal.ZERO
        var partial = false
        for (item in active) {
            if (item.type == BillType.TRANSFER) continue
            val (num, den) = RecurringSchedule.monthlyRatio(item.rule)
            val raw = BigDecimal.valueOf(item.amountMinor, item.currency.fraction_digits)
                .multiply(BigDecimal.valueOf(num))
                .divide(BigDecimal.valueOf(den), 8, RoundingMode.HALF_UP)
            val converted = when {
                base == null -> null
                item.currency.code == base.code -> raw
                else -> resolver.today(item.currency.code)?.let { raw.multiply(it) }
            }
            if (converted == null) {
                partial = true
            } else if (item.type == BillType.EXPENSE) {
                expense += converted
            } else if (item.type == BillType.INCOME) {
                income += converted
            }
        }
        return RecurringMonthlyTotals(base, expense, income, partial)
    }
}
