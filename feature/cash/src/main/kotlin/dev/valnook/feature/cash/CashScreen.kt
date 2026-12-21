package dev.valnook.feature.cash

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.ui.Alignment
import dev.valnook.domain.money.DecimalRules
import androidx.compose.foundation.lazy.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.tooling.preview.Preview
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.valnook.designsystem.*
import dev.valnook.core.designsystem.R
import dev.valnook.feature.cash.R as CashR
import dev.valnook.domain.model.*
import java.time.*

@Composable fun CashScreen(vm:CashViewModel,creditExpansion:()->Float={1f},accountNote:String="",on_open:(Long)->Unit) {
    val state by vm.balances.collectAsStateWithLifecycle()
    val trends by vm.trends.collectAsStateWithLifecycle()
    when (val current = state) {
        CashBalancesState.Loading -> CircularProgressIndicator()
        CashBalancesState.Failed -> Text(stringResource(CashR.string.cash_balance_load_failed))
        is CashBalancesState.Ready -> CashContent(current.rows, current.allAccounts,
            current.creditSourceLabels, trends, creditExpansion, accountNote) { on_open(it.id) }
    }
}
@Composable fun CashContent(rows:List<CashAccount>,allAccounts:List<CashAccount> = rows,
    creditSourceLabels:Map<Long,String> = emptyMap(),
    trends:Map<Long,List<CashTrendPoint>> = emptyMap(),
    creditExpansion:()->Float={1f},
    accountNote:String="",
    on_open:(CashAccount)->Unit) {
    val (credit,savings)=rows.partition { it.type==BalanceAccountType.CREDIT }
    LazyColumn(Modifier.fillMaxSize(),contentPadding=pageContentPadding(),verticalArrangement=Arrangement.spacedBy(14.dp)) {
        if(rows.isEmpty())item{EmptyState(stringResource(R.string.empty_cash))}
        if(credit.isNotEmpty())item(key="credit") {
            FormSection(stringResource(CashR.string.cash_section_credit),Modifier.testTag("cash-section-credit")) {
                credit.forEachIndexed { index,cash ->
                    if(index>0)FormDivider(inset = 0.dp)
                    CreditAccountRow(cash,allAccounts,creditSourceLabels,trends[cash.id].orEmpty(),creditExpansion){on_open(cash)}
                }
            }
        }
        if(savings.isNotEmpty())item(key="savings") {
            FormSection(stringResource(CashR.string.cash_section_savings),Modifier.testTag("cash-section-savings")) {
                savings.forEachIndexed { index,cash ->
                    if(index>0)FormDivider(inset = 0.dp)
                    SavingsAccountRow(cash,trends[cash.id].orEmpty()){on_open(cash)}
                }
            }
        }
        if(accountNote.isNotBlank())item(key="info") {
            FormSection(stringResource(CashR.string.cash_section_info),Modifier.testTag("cash-section-info")) {
                Row(Modifier.fillMaxWidth().padding(12.dp),horizontalArrangement=Arrangement.spacedBy(12.dp)) {
                    Text(stringResource(CashR.string.cash_note_label),style=MaterialTheme.typography.bodySmall,
                        color=MaterialTheme.colorScheme.onSurfaceVariant)
                    Text(accountNote,Modifier.weight(1f),style=MaterialTheme.typography.bodySmall,
                        textAlign=androidx.compose.ui.text.style.TextAlign.End)
                }
            }
        }
    }
}
/**
 * One sub-account: its balance and trend collapse into the title bar as the opaque list below scrolls, like the
 * account page. [onTitleReserve] tells the bar how much room the arriving balance needs.
 */
@Composable fun CashDetail(vm:CashViewModel,cashAccountId:Long,on_form:()->Unit,on_entry:(Long)->Unit,
    onTitleReserve:(Int)->Unit={}, onOpenRecurring:(Long)->Unit={}) {
    val ledgerState by vm.entries.collectAsStateWithLifecycle()
    val trends by vm.trends.collectAsStateWithLifecycle()
    val cycleSummary by vm.cycleSummary.collectAsStateWithLifecycle()
    val cycleTotals by vm.shownCycleTotals.collectAsStateWithLifecycle()
    val recurringItems by vm.recurringBills.collectAsStateWithLifecycle()
    LaunchedEffect(cashAccountId){vm.watchCashAccount(cashAccountId)}
    if (ledgerState == CashLedgerState.Failed) {
        Text(stringResource(CashR.string.cash_history_load_failed))
        return
    }
    val ledger = ledgerState as? CashLedgerState.Ready
    if (ledger == null) {
        CircularProgressIndicator()
        return
    }
    val entries = ledger.rows
    val balance=ledger.account
    val listState = rememberLazyListState()
    // A cycle and a month are told apart, so switching between them is a new page of changes too.
    val shownPeriod = ledger.cycle?.let { "cycle-${it.month}" } ?: "month-${ledger.month}"
    var displayedMonth by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf(shownPeriod) }
    // The cycle opened from the card: once its changes are shown the list goes to their heading, not its top.
    var revealPeriod by remember { mutableStateOf<String?>(null) }
    val profile = balance.creditProfile
    val summary = cycleSummary?.takeIf { profile != null && it.current == ledger.currentCycle }
    val headerIndex = 1 + (if (summary != null) 1 else 0) + (if (recurringItems.isNotEmpty()) 1 else 0)
    LaunchedEffect(shownPeriod, revealPeriod) {
        val reveal = revealPeriod == shownPeriod
        if (displayedMonth != shownPeriod) {
            if (reveal) listState.animateScrollToItem(headerIndex) else listState.scrollToItem(0)
            displayedMonth = shownPeriod
        } else if (reveal) listState.animateScrollToItem(headerIndex)
        if (reveal) revealPeriod = null
    }
    val collapse=rememberHeaderCollapse("cash-$cashAccountId")
    val ledgerZone = dev.valnook.designsystem.LocalLedgerZone.current
    Column(Modifier.fillMaxSize().nestedScroll(collapse)) {
        CashDetailHeader(collapse,balance,trends[cashAccountId].orEmpty(),on_form,onTitleReserve)
        // Opaque, to pass over the chart as the header closes; drawn as the page itself, so it meets it without a seam.
        LazyColumn(Modifier.fillMaxWidth().weight(1f).pageBackground(rememberPageBackground()).testTag("cash-detail-list"),state=listState,
            contentPadding=pageContentPadding(),verticalArrangement=Arrangement.spacedBy(0.dp)) {
            item(key="info") { CashDetailInfo(balance,ledger.allAccounts,ledger.creditSourceLabels,Modifier.padding(bottom=Space.md)) }
            if (recurringItems.isNotEmpty()) item(key = "recurring") {
                GlassCard(Modifier.fillMaxWidth().padding(bottom = Space.md).testTag("cash-recurring-card")) {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(Space.xs)) {
                        Text(stringResource(CashR.string.cash_recurring_bills), style = MaterialTheme.typography.titleSmall)
                        recurringItems.forEachIndexed { idx, rec ->
                            if (idx > 0) FormDivider()
                            Row(Modifier.fillMaxWidth().clickable { onOpenRecurring(rec.id) }.padding(vertical = 6.dp),
                                verticalAlignment = Alignment.CenterVertically) {
                                Column(Modifier.weight(1f)) {
                                    Text(rec.name, maxLines = 1)
                                    val sub = when (rec.state) {
                                        dev.valnook.domain.model.RecurringState.PAUSED ->
                                            stringResource(CashR.string.cash_recurring_paused)
                                        dev.valnook.domain.model.RecurringState.ENDED ->
                                            stringResource(CashR.string.cash_recurring_ended)
                                        else -> rec.nextDueEpochDay?.let {
                                            stringResource(CashR.string.cash_recurring_next,
                                                java.time.LocalDate.ofEpochDay(it).toString())
                                        }.orEmpty()
                                    }
                                    if (sub.isNotEmpty()) Text(sub, style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                                Text("${DecimalRules.format_display(rec.amountMinor, rec.currency.fraction_digits)} ${rec.currency.code}",
                                    style = MaterialTheme.typography.bodyMedium.copy(fontFeatureSettings = "tnum"))
                            }
                        }
                    }
                }
            }
            if(summary!=null)item(key="cycle"){
                CreditCycleCard(summary,balance,{ month -> revealPeriod="cycle-$month"; vm.selectCycle(month) },Modifier.padding(bottom=Space.md),ledger.today)
            }
            item(key="changes-header"){
                if(profile!=null && ledger.currentCycle!=null) CreditChangesHeader(ledger,profile,vm::selectView,vm::selectCycle,
                    vm::selectMonth,Modifier.padding(top=Space.sm),ledger.today)
                else CashChangesHeader(ledger.month,vm::selectMonth,Modifier.padding(top=Space.sm))
            }
            val totals=cycleTotals
            if(ledger.cycle!=null && totals!=null)item(key="cycle-totals"){CycleTotalsRow(totals,balance,Modifier.padding(top=8.dp))}
            if(entries.isEmpty())item(key="empty"){Box(Modifier.padding(top=8.dp)){
                if(ledger.cycle!=null) CashMonthEmpty(text=stringResource(CashR.string.cash_cycle_empty)) else CashMonthEmpty()
            }}
            // One card per day, newest first, as the rows arrive page by page.
            entries.groupBy{it.localDate(ledgerZone)}.forEach{(date,group)->
                item(key="day-$date"){CashDayGroup(date,group,on_entry)}
            }
            if(ledger.hasMore)item(key="more"){
                LaunchedEffect(entries.size,shownPeriod){vm.load_more_entries()}
                Box(Modifier.fillMaxWidth().padding(top=12.dp),contentAlignment=androidx.compose.ui.Alignment.Center){CircularProgressIndicator()}
            }
        }
    }
}
@Preview(showBackground=true,widthDp=360,fontScale=2f)
@Preview(showBackground=true,widthDp=420,uiMode=android.content.res.Configuration.UI_MODE_NIGHT_YES)
@Composable fun CashPreview(){ValnookTheme{CashContent(listOf(CashAccount(1,Currency.of("CNY"),9223372036854775807,1,1,"日常现金"),
    CashAccount(1,Currency.of("USD"),1234567,1,2,"美元交易资金"),CashAccount(1,Currency.of("JPY"),0,1,3,"日元备用")),on_open={})}}
