package dev.valnook.feature.deposits

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dev.valnook.domain.model.DomainException
import dev.valnook.domain.model.ErrorCode
import dev.valnook.domain.model.TermDeposit
import dev.valnook.domain.repository.DeleteTermDeposit
import dev.valnook.domain.repository.DepositRepository
import dev.valnook.domain.repository.FinancialCommands
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.launch
import java.time.Clock
import java.time.LocalDate
import java.util.UUID

sealed interface DepositDetailState {
    data object Loading:DepositDetailState
    data object Missing:DepositDetailState
    data object Failed:DepositDetailState
    data class Ready(val deposit:TermDeposit):DepositDetailState
}

/** A delete on the way, done (the page leaves), or refused with [error]. */
data class DepositDeletion(val deleting:Boolean=false,val deleted:Boolean=false,val error:ErrorCode?=null)

class DepositDetailViewModel(account_id:Long,deposit_id:Long,repository:DepositRepository,private val clock:Clock,
    private val commands:FinancialCommands?=null):ViewModel() {
    private val attempts=MutableStateFlow(0)
    @OptIn(ExperimentalCoroutinesApi::class)
    val state=attempts.flatMapLatest {
        repository.observe_deposit(account_id,deposit_id)
            .map<TermDeposit?,DepositDetailState>{if(it==null)DepositDetailState.Missing else DepositDetailState.Ready(it)}
            .onStart{emit(DepositDetailState.Loading)}.catch{emit(DepositDetailState.Failed)}
    }.stateIn(viewModelScope,SharingStarted.WhileSubscribed(0),DepositDetailState.Loading)
    private val _today=MutableStateFlow(LocalDate.now(clock).toEpochDay())
    val today=_today.asStateFlow()
    private val mutableDeletion=MutableStateFlow(DepositDeletion())
    val deletion=mutableDeletion.asStateFlow()
    fun refresh_today(){_today.value=LocalDate.now(clock).toEpochDay()}
    fun retry(){attempts.value++}

    /** Deletes the deposit as shown; the cash it moved goes back, and a changed deposit is refused as stale. */
    fun delete(deposit:TermDeposit) {
        val commands=commands?:return
        if(mutableDeletion.value.deleting||mutableDeletion.value.deleted) return
        mutableDeletion.value=DepositDeletion(deleting=true)
        viewModelScope.launch {
            mutableDeletion.value=try {
                commands.execute(DeleteTermDeposit(UUID.randomUUID().toString(),deposit.id,deposit.revision))
                DepositDeletion(deleted=true)
            } catch(cancelled:CancellationException){throw cancelled}
            catch(error:DomainException){DepositDeletion(error=error.code)}
            catch(_:Exception){DepositDeletion(error=ErrorCode.FORMAT)}
        }
    }
}
