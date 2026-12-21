package dev.valnook.feature.bills

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dev.valnook.domain.model.Bill
import dev.valnook.domain.model.BillCategory
import dev.valnook.domain.model.DomainException
import dev.valnook.domain.model.ErrorCode
import dev.valnook.domain.model.RecurringBill
import dev.valnook.domain.repository.BillAccountChoice
import dev.valnook.domain.repository.BillRepository
import dev.valnook.domain.repository.DeleteRecurringBill
import dev.valnook.domain.repository.FinancialCommand
import dev.valnook.domain.repository.FinancialCommands
import dev.valnook.domain.repository.RecurringBillRepository
import dev.valnook.domain.repository.RecurringStateAction
import dev.valnook.domain.repository.SetRecurringBillState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import java.util.UUID

data class RecurringDetailState(
    val loaded: Boolean = false,
    val item: RecurringBill? = null,
    val bills: List<Bill> = emptyList(),
    val categories: Map<Long, BillCategory> = emptyMap(),
    val accounts: Map<Long, BillAccountChoice> = emptyMap(),
    val busy: Boolean = false,
    val deleted: Boolean = false,
    val error: ErrorCode? = null,
    val todayEpochDay: Long = 0L,
)

class RecurringBillDetailViewModel(
    private val recurringId: Long,
    recurring: RecurringBillRepository,
    billsRepo: BillRepository,
    private val commands: FinancialCommands,
    private val clock: Clock,
    private val ledgerZone: StateFlow<ZoneId> = MutableStateFlow(clock.zone),
) : ViewModel() {
    private val limit = MutableStateFlow(PAGE_SIZE)
    private val action = MutableStateFlow(Triple(false, false, null as ErrorCode?))

    val state: StateFlow<RecurringDetailState> = combine(
        combine(recurring.observe(recurringId), recurring.observeBills(recurringId, limit.value), ::Pair),
        combine(billsRepo.observeCategories(), billsRepo.observeAccountChoices(), ::Pair),
        action,
        ledgerZone,
    ) { (item, recorded), (cats, accs), (busy, deleted, error), zone ->
        val today = Instant.ofEpochMilli(clock.millis()).atZone(zone).toLocalDate().toEpochDay()
        RecurringDetailState(
            loaded = true,
            item = item,
            bills = recorded,
            categories = cats.associateBy { it.id },
            accounts = accs.associateBy { it.cashAccountId },
            busy = busy,
            deleted = deleted,
            error = error,
            todayEpochDay = today,
        )
    }.stateIn(viewModelScope, SharingStarted.Eagerly, RecurringDetailState())

    fun pause() = runState(RecurringStateAction.PAUSE)
    fun resume() = runState(RecurringStateAction.RESUME)
    fun skipNext() = runState(RecurringStateAction.SKIP_NEXT)

    fun delete() {
        val item = state.value.item ?: return
        run(DeleteRecurringBill(UUID.randomUUID().toString(), item.id, item.revision), leaves = true)
    }

    private fun runState(type: RecurringStateAction) {
        val item = state.value.item ?: return
        val today = Instant.ofEpochMilli(clock.millis()).atZone(ledgerZone.value).toLocalDate().toEpochDay()
        run(SetRecurringBillState(UUID.randomUUID().toString(), item.id, item.revision, type, today), leaves = false)
    }

    private fun run(command: FinancialCommand, leaves: Boolean) {
        if (action.value.first) return
        action.value = Triple(true, false, null)
        viewModelScope.launch {
            try {
                commands.execute(command)
                action.value = Triple(false, leaves, null)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: DomainException) {
                action.value = Triple(false, false, error.code)
            } catch (_: Exception) {
                action.value = Triple(false, false, ErrorCode.FORMAT)
            }
        }
    }

    companion object {
        private const val PAGE_SIZE = 50
    }
}
