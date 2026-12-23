package dev.valnook.feature.wallet

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dev.valnook.domain.calculation.CreditBillingCalendar
import dev.valnook.domain.calculation.CreditCycle
import dev.valnook.domain.model.*
import dev.valnook.domain.repository.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import java.time.*

/**
 * The bound sub-account's changes for [month], or for [cycle] while a credit card's are read by billing cycle.
 * [currentCycle] is the cycle today is in whenever the sub-account has a statement day, so it can be read by cycle.
 */
data class WalletLedger(val month: YearMonth, val rows: List<CashEntry> = emptyList(),
    val loading: Boolean = true, val more: Boolean = false, val appending: Boolean = false,
    val failed: Boolean = false, val appendFailed: Boolean = false, val generation: Long = 0,
    val cycle: CreditCycle? = null, val currentCycle: CreditCycle? = null)
data class WalletDraft(
    val id: Long?,
    val revision: Long?,
    val name: String,
    val boundAccountId: Long? = null,
    val boundCashId: Long? = null,
    val imageKey: String? = null,
    val image: WalletImage? = null,
    val faceStyle: WalletFaceStyle? = null,
)

class WalletViewModel(
    val sessionId: String,
    val repository: WalletRepository,
    private val overview: OverviewRepository,
    private val pages: PagedCashRepository,
    private val clock: Clock,
    private val saved: SavedStateHandle,
    preparedCards: StateFlow<List<WalletCard>?>? = null,
    val privateRepository: WalletPrivateRepository? = null,
    private val cash: CashRepository? = null,
    private val ledgerZone: StateFlow<ZoneId> = MutableStateFlow(clock.zone),
    private val statistics: StatisticsRepository? = null,
) : ViewModel() {
    val visit = saved.getStateFlow("wallet-visit",0L)
    var zone: ZoneId = ledgerZone.value; private set
    val today = MutableStateFlow(LocalDate.now(clock.withZone(zone)))
    val selected = saved.getStateFlow<Long?>("wallet-selected",null)
    private val mutableCards=MutableStateFlow<List<WalletCard>?>(preparedCards?.value)
    val cards=mutableCards.asStateFlow()
    val failed=MutableStateFlow(false)
    val snapshot=MutableStateFlow<AssetSnapshot?>(null)
    val draft=MutableStateFlow<WalletDraft?>(null)
    val busy=MutableStateFlow(false)
    val operationFailed=MutableStateFlow(false)
    /** Why the last change failed, when the repository said so. */
    val failure=MutableStateFlow<ErrorCode?>(null)
    val bounds=MutableStateFlow(LedgerBounds(null,null))
    val ledger=MutableStateFlow(WalletLedger(YearMonth.parse(saved["wallet-month"] ?: YearMonth.now(clock.withZone(zone)).toString())))
    private var boundId: Long?=null
    private var boundParentId: Long?=null
    private var boundCard: Long?=null
    private var boundProfile: CreditAccountProfile?=null
    private var generation=0L
    private var loadJob: Job?=null
    private var boundsJob: Job?=null
    private var revisionJob: Job?=null
    private var observedRevision: Long?=null
    /** The bound sub-account's sparkline, refreshed each minute so its days follow the clock and ledger time zone. */
    @OptIn(ExperimentalCoroutinesApi::class)
    val trend:StateFlow<List<CashTrendPoint>> = combine(cards,selected,snapshot) { cards,selected,snapshot ->
        val cashId=cards?.firstOrNull { it.id==selected }?.boundCashAccountId
        snapshot?.cash?.firstOrNull { it.id==cashId }?.let { it.account_id to it.id }
    }.distinctUntilChanged().flatMapLatest { key ->
        if(key==null || cash==null) flowOf(emptyList())
        else combine(flow { while(true){ emit(clock.instant()); delay(60_000) } }, ledgerZone) { now, z -> now to z }
            .flatMapLatest { (now,zone) -> cash.observeTrends(key.first,now,zone) }
            .map { it[key.second].orEmpty() }.catch { emit(emptyList()) }
    }.stateIn(viewModelScope,SharingStarted.WhileSubscribed(0),emptyList())
    /** Three-month net worth trend when the selected card is linked to a parent account. */
    @OptIn(ExperimentalCoroutinesApi::class)
    val parentTrend: StateFlow<List<StatisticsPoint>> = combine(cards, selected, snapshot) { cards, selected, _ ->
        cards?.firstOrNull { it.id == selected }?.boundAccountId
    }.distinctUntilChanged().flatMapLatest { parentId ->
        if (parentId == null || statistics == null) flowOf(emptyList())
        else flow { emit(runCatching { statistics.loadAccountTrend(parentId) }.getOrDefault(emptyList())) }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(0), emptyList())
    /** The shown cycle's spending, refunds and repayments, again whenever a bill on it changes; null for months. */
    @OptIn(ExperimentalCoroutinesApi::class)
    val cycleTotals:StateFlow<CreditCycleTotals?> = ledger.map { shown -> boundId?.let { id -> shown.cycle?.let { id to it.period(zone) } } }
        .distinctUntilChanged().flatMapLatest { key ->
            if(key==null)flowOf(null) else pages.observeCycleTotals(key.first,key.second).map<CreditCycleTotals,CreditCycleTotals?>{it}.catch{emit(null)}
        }.stateIn(viewModelScope,SharingStarted.WhileSubscribed(0),null)
    val currentCard get()=cards.value?.firstOrNull { it.id==selected.value }
    val currentAccount get()=snapshot.value?.cash?.firstOrNull { it.id==currentCard?.boundCashAccountId }
    val currentParentAccount get()=snapshot.value?.accounts?.firstOrNull { it.id==currentCard?.boundAccountId }

    init {
        viewModelScope.launch {
            (preparedCards?.filterNotNull()?:repository.observeCards()).retryWhen { _, _ -> failed.value=true; delay(1500); true }.collect {
                mutableCards.value=it; failed.value=false
                if(selected.value!=null && it.none { card->card.id==selected.value }) select(null)
                updateBinding()
            }
        }
        viewModelScope.launch {
            overview.observeSnapshot().retryWhen { _, _ -> failed.value=true; delay(1500); true }.collect { snapshot.value=it; updateBinding() }
        }
        viewModelScope.launch { selected.collect { updateBinding() } }
        viewModelScope.launch { ledgerZone.collect { refreshTime() } }
    }

    fun select(id: Long?) { if(id!=selected.value && id!=null)saved["wallet-visit"]=visit.value+1; saved["wallet-selected"]=id; operationFailed.value=false }
    private fun updateBinding() {
        if(cards.value==null)return
        val card=currentCard
        val id=card?.boundCashAccountId
        val parentId=card?.boundAccountId
        // The statement day can arrive or change after the card is bound: the snapshot comes on its own.
        val profile=snapshot.value?.cash?.firstOrNull { it.id==id }?.creditProfile
        if(boundCard==selected.value && boundId==id && boundParentId==parentId){
            if(profile!=boundProfile){boundProfile=profile;showPeriod()};return
        }
        val restoring=boundCard==null && selected.value!=null &&
            saved.get<Long>("wallet-bound")==id && saved.get<Long>("wallet-bound-parent")==parentId
        boundCard=selected.value;boundId=id;boundParentId=parentId;boundProfile=profile
        saved["wallet-bound"]=id;saved["wallet-bound-parent"]=parentId
        // Another card starts from its own default, by cycle for a credit card, not the cycle picked on the last one.
        if(!restoring){saved["wallet-view"]=null;saved["wallet-cycle"]=null}
        loadJob?.cancel();boundsJob?.cancel();revisionJob?.cancel();generation++
        bounds.value=LedgerBounds(null,null);observedRevision=null
        val month=if(restoring) ledger.value.month else YearMonth.now(clock.withZone(zone))
        val (cycle,current)=cycles()
        saved["wallet-month"]=month.toString();ledger.value=WalletLedger(month,generation=generation,cycle=cycle,currentCycle=current)
        if(id!=null) {
            boundsJob=viewModelScope.launch { pages.observeMonthBounds(id).collect { bounds.value=it } }
            revisionJob=viewModelScope.launch {
                pages.observeCashAccountRevision(id).collect { revision ->
                    if(revision!=observedRevision){observedRevision=revision;load(false,keepRows=ledger.value.rows.isNotEmpty())}
                }
            }
        } else if(parentId!=null) {
            boundsJob=viewModelScope.launch { pages.observeAccountMonthBounds(parentId).collect { bounds.value=it } }
            revisionJob=viewModelScope.launch {
                pages.observeAccountRevision(parentId).collect { revision ->
                    if(revision!=observedRevision){observedRevision=revision;load(false,keepRows=ledger.value.rows.isNotEmpty())}
                }
            }
        } else {
            ledger.value=ledger.value.copy(loading=false)
        }
    }
    fun month(value: YearMonth) {
        if(value==ledger.value.month)return
        saved["wallet-month"]=value.toString()
        ledger.value=WalletLedger(value,generation=++generation,cycle=ledger.value.cycle,currentCycle=ledger.value.currentCycle)
        load(false)
    }
    /** Reads a credit card's changes by billing cycle or by month; a card without a statement day has only months. */
    fun byCycle(value: Boolean) { saved["wallet-view"]=if(value) VIEW_CYCLE else VIEW_MONTH; showPeriod() }
    /** Shows the cycle whose statement falls in [statementMonth], switching to cycles if months were shown. */
    fun cycle(statementMonth: YearMonth) {
        saved["wallet-view"]=VIEW_CYCLE;saved["wallet-cycle"]=statementMonth.toString();showPeriod()
    }
    /** The cycle to show (null for months) and the one today is in, from the bound card's statement day. */
    private fun cycles(): Pair<CreditCycle?,CreditCycle?> {
        val profile=boundProfile?:return null to null
        val current=runCatching{CreditBillingCalendar.currentCycle(today.value,profile)}.getOrNull()?:return null to null
        if(saved.get<String>("wallet-view")==VIEW_MONTH)return null to current
        val chosen=saved.get<String>("wallet-cycle")?.let{runCatching{CreditBillingCalendar.cycle(YearMonth.parse(it),profile)}.getOrNull()}
        return (chosen?:current) to current
    }
    /** Moves to the cycle or month now chosen; true when that changed what is shown and it is loading again. */
    private fun showPeriod(): Boolean {
        val (cycle,current)=cycles()
        val shown=ledger.value
        if(shown.cycle==cycle){if(shown.currentCycle!=current)ledger.value=shown.copy(currentCycle=current);return false}
        ledger.value=WalletLedger(shown.month,generation=++generation,cycle=cycle,currentCycle=current)
        if(boundId==null && boundParentId==null){ledger.value=ledger.value.copy(loading=false);return false}
        load(false)
        return true
    }
    fun refreshTime() {
        val current=ledgerZone.value
        val moved=current!=zone
        zone=current
        today.value=LocalDate.now(clock.withZone(zone))
        // A new day can begin the next cycle, shown at once when no other cycle was picked.
        if(!showPeriod() && moved)load(false)
    }
    fun retry()=load(false)
    fun more() { if(ledger.value.more && !ledger.value.loading && !ledger.value.appending)load(true) }
    private fun load(append: Boolean, keepRows: Boolean=false) {
        val cashId=boundId
        val parentId=boundParentId
        if(cashId==null && parentId==null)return
        val previous=ledger.value
        loadJob?.cancel()
        val ticket=++generation
        val range=LedgerMonth(previous.month,zone)
        val cycle=if(cashId!=null) previous.cycle else null
        ledger.value=previous.copy(rows=if(append || keepRows) previous.rows else emptyList(),
            loading=!append,appending=append,failed=false,appendFailed=false,generation=ticket)
        loadJob=viewModelScope.launch {
            try {
                val last=if(append)previous.rows.lastOrNull() else null
                val cursor=last?.let{LedgerCursor(it.occurred_at_ms,it.id)}
                val loaded=when {
                    cashId!=null && cycle==null -> pages.cashAccountMonthPage(cashId,range,cursor,51)
                    cashId!=null -> pages.cashAccountPeriodPage(cashId,cycle!!.period(range.zone),cursor,51)
                    else -> pages.accountMonthPage(requireNotNull(parentId),range,cursor,51)
                }
                if(ticket!=generation || boundId!=cashId || boundParentId!=parentId || range.zone!=zone)return@launch
                val rows=if(append)previous.rows+loaded.take(50) else loaded.take(50)
                ledger.value=WalletLedger(range.month,rows.distinctBy{it.id},false,loaded.size>50,generation=ticket,
                    cycle=cycle,currentCycle=previous.currentCycle)
            } catch(cancelled:CancellationException){throw cancelled}
            catch(_:Exception){if(ticket==generation)ledger.value=ledger.value.copy(loading=false,appending=false,failed=!append,appendFailed=append)}
        }
    }
    fun edit(card: WalletCard?=null) {
        operationFailed.value=false
        draft.value=WalletDraft(
            id=card?.id,
            revision=card?.revision,
            name=card?.name.orEmpty(),
            boundAccountId=card?.boundAccountId,
            boundCashId=card?.boundCashAccountId,
            imageKey=card?.imageKey,
            faceStyle=card?.faceStyle,
        )
    }
    fun save() = saveInternal()

    internal fun save(
        backDraft: WalletPrivateContent? = null,
        authenticator: WalletAuthenticator? = null,
        onPrivateNotice: (WalletPrivateNotice) -> Unit = {},
        onSavedWithBack: () -> Unit = {},
    ) = saveInternal(backDraft, authenticator, onPrivateNotice, onSavedWithBack)

    private fun saveInternal(
        backDraft: WalletPrivateContent? = null,
        authenticator: WalletAuthenticator? = null,
        onPrivateNotice: (WalletPrivateNotice) -> Unit = {},
        onSavedWithBack: () -> Unit = {},
    ) {
        val value=draft.value?:return
        val hasBack = value.id == null && privateRepository != null &&
            backDraft != null && backDraft != WalletPrivateContent()
        mutate {
            val savedId = repository.save(
                id = value.id,
                expectedRevision = value.revision,
                name = value.name,
                cashAccountId = value.boundCashId,
                imageKey = value.imageKey,
                image = value.image,
                faceStyle = value.faceStyle,
                accountId = value.boundAccountId,
            )
            if (hasBack) {
                val ok = saveBackWithRollback(savedId, value, requireNotNull(backDraft), authenticator, onPrivateNotice)
                if (!ok) return@mutate
                onSavedWithBack()
            }
            mutableCards.value=repository.observeCards().first()
            draft.value=null;select(savedId)
        }
    }
    private suspend fun saveBackWithRollback(
        newId: Long,
        value: WalletDraft,
        backDraft: WalletPrivateContent,
        authenticator: WalletAuthenticator?,
        onPrivateNotice: (WalletPrivateNotice) -> Unit,
    ): Boolean {
        val priv = requireNotNull(privateRepository)
        var succeeded = false
        try {
            val result = dev.valnook.domain.coroutines.runCatchingCancellable {
                saveBackConfirmed(priv, newId, backDraft, authenticator)
            }
            val saved = result.getOrElse { failure ->
                onPrivateNotice(noticeForWalletPrivate(failure))
                return false
            }
            succeeded = saved
            return saved
        } finally {
            if (!succeeded) {
                withContext(NonCancellable) { rollbackNewCard(newId, value) }
            }
        }
    }
    private suspend fun saveBackConfirmed(
        priv: WalletPrivateRepository,
        cardId: Long,
        content: WalletPrivateContent,
        authenticator: WalletAuthenticator?,
    ): Boolean {
        try {
            priv.save(cardId, content)
            return true
        } catch (failure: WalletPrivateException) {
            if (failure.problem != WalletPrivateProblem.AUTHENTICATION_REQUIRED) throw failure
        }
        return when (authenticator?.authenticate()) {
            WalletAuthentication.CONFIRMED -> { priv.save(cardId, content); true }
            WalletAuthentication.CANCELLED -> false
            WalletAuthentication.NO_SCREEN_LOCK -> throw WalletPrivateException(WalletPrivateProblem.NO_SCREEN_LOCK)
            WalletAuthentication.FAILED, null -> throw WalletPrivateException(WalletPrivateProblem.AUTHENTICATION_REQUIRED)
        }
    }
    private suspend fun rollbackNewCard(newId: Long, value: WalletDraft) {
        val deleted = runCatching { repository.delete(newId, 1L) }.isSuccess
        if (!deleted) {
            // Keep retry bound to the created row so saving again updates instead of duplicating it.
            draft.value = value.copy(id = newId, revision = 1L)
        }
    }
    fun delete(card: WalletCard)=mutate { repository.delete(card.id,card.revision);select(null) }
    fun reorder(expected: List<Long>, ids: List<Long>)=mutate { repository.reorder(expected,ids); mutableCards.value=repository.observeCards().first() }
    private companion object { const val VIEW_CYCLE="cycle"; const val VIEW_MONTH="month" }
    private fun mutate(action:suspend ()->Unit) {
        if(busy.value)return
        busy.value=true;operationFailed.value=false;failure.value=null
        viewModelScope.launch { try{action()}catch(c:CancellationException){throw c}
            catch(e:Exception){failure.value=(e as? DomainException)?.code;operationFailed.value=true}finally{busy.value=false} }
    }
}
