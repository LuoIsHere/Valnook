package dev.valnook.feature.wallet

import androidx.compose.ui.res.stringResource
import kotlin.math.roundToInt
import androidx.compose.ui.layout.layout
import androidx.compose.ui.unit.constrainHeight
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.nestedscroll.*
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.valnook.designsystem.*
import dev.valnook.domain.calculation.CreditBillingCalendar
import dev.valnook.domain.model.*
import java.time.*

// cardModifier goes on the card inside the page, not on the page itself, so it is not named modifier.
@Suppress("ModifierParameter")
@Composable internal fun WalletDetail(
    vm: WalletViewModel,
    card: WalletCard,
    cache: WalletImageCache,
    cashSlots: WalletCashSlots,
    onEntry: (Long, Long, Long) -> Unit,
    onBalance: (Long, Long) -> Unit,
    onOpenAccount: (Long) -> Unit = {},
    onOpenCash: (Long, Long) -> Unit = { _, _ -> },
    onOpenDeposits: (Long) -> Unit = {},
    onOpenInvestments: (Long) -> Unit = {},
    edit: () -> Unit,
    onTitle: (String?) -> Unit,
    onScrolled: (Boolean) -> Unit,
    cardModifier: Modifier,
    frame: () -> WalletSceneFrame,
    onReturn: () -> Unit,
    returnEnabled: Boolean,
    privateState: WalletPrivateState,
    glow: () -> Float,
    onGlowFade: (Float) -> Unit,
) {
    key(card.id, card.boundCashAccountId, card.boundAccountId) {
        val snapshot by vm.snapshot.collectAsStateWithLifecycle()
        val ledger by vm.ledger.collectAsStateWithLifecycle()
        val today by vm.today.collectAsStateWithLifecycle()
        val bounds by vm.bounds.collectAsStateWithLifecycle()
        val trend by vm.trend.collectAsStateWithLifecycle()
        val parentTrend by vm.parentTrend.collectAsStateWithLifecycle()
        val cycleTotals by vm.cycleTotals.collectAsStateWithLifecycle()
        val account=snapshot?.cash?.firstOrNull{it.id==card.boundCashAccountId}
        val parentAccount=snapshot?.accounts?.firstOrNull{it.id==card.boundAccountId}
        val parent=snapshot?.accounts?.firstOrNull{it.id==account?.account_id}
        val names=remember(snapshot){snapshot?.cash.orEmpty().associate { cash->cash.id to listOf(snapshot?.accounts?.firstOrNull{it.id==cash.account_id}?.name,cash.name).filterNotNull().joinToString(" · ") }}
        var collapse by rememberSaveable { mutableFloatStateOf(0f) }
        // The card glow fades out over the first tenth of the header collapse.
        fun glowFade()=(1f-collapse/.1f).coerceIn(0f,1f)
        DisposableEffect(privateState) {
            privateState.expand={
                if(collapse>0f&&privateState.reduced)collapse=0f
                else if(collapse>0f)androidx.compose.animation.core.animate(collapse,0f,
                    animationSpec=WalletMotion.headerExpand()){value,_->collapse=value}
            }
            onDispose { privateState.expand={} }
        }
        val list=rememberLazyListState()
        var chooseMonth by rememberSaveable { mutableStateOf(false) }
        // Only what changes the page reaches composition; the collapse itself is read while laying out and drawing.
        val titleCollapsed by remember{derivedStateOf{collapse>.5f}}
        val cardTappable by remember{derivedStateOf{collapse<.8f}}
        val squareOnFront by remember(privateState){derivedStateOf{privateState.angle.value==0f}}
        val localTitle=if(titleCollapsed) parentAccount?.name ?: account?.name ?: card.name else card.name
        val scrolled by remember{derivedStateOf{collapse>0f||list.firstVisibleItemIndex>0||list.firstVisibleItemScrollOffset>0}}
        val days=remember(ledger.rows){ledger.rows.groupBy{Instant.ofEpochMilli(it.occurred_at_ms).atZone(vm.zone).toLocalDate()}}
        SideEffect{onTitle(localTitle)}
        // Told as they change, not on each recomposition, which a scroll no longer causes.
        val reportScrolled by rememberUpdatedState(onScrolled)
        val reportGlowFade by rememberUpdatedState(onGlowFade)
        LaunchedEffect(Unit){snapshotFlow{scrolled}.collect{reportScrolled(it)}}
        LaunchedEffect(Unit){snapshotFlow{glowFade()}.collect{reportGlowFade(it)}}
        DisposableEffect(card.id){onDispose{onTitle(null);onScrolled(false)}}
        BoxWithConstraints(Modifier.fillMaxSize().testTag("wallet-detail").pointerInput(returnEnabled){
            if(!returnEnabled)awaitPointerEventScope {
                while(true)awaitPointerEvent(PointerEventPass.Initial).changes.forEach{it.consume()}
            }
        }) {
            val viewportHeight=with(LocalDensity.current){maxHeight.roundToPx()}
            // Moved where it is laid out, not only where it is drawn: the panel works out the page's light under it from
            // its place, which a drawing offset would leave behind.
            val panelMotion=Modifier.offset{IntOffset(0,(viewportHeight*frame().panelOffset).roundToInt())}
            val width=(maxWidth-48.dp).coerceAtMost(440.dp).coerceAtMost(maxHeight*.7f)
            val headerHeight=width/WalletRules.ASPECT+24.dp
            val headerPx=with(LocalDensity.current){headerHeight.toPx()}
            val panelCorner=24.dp
            val nested=remember(headerPx){object:NestedScrollConnection {
                override fun onPreScroll(available:Offset,source:NestedScrollSource):Offset {
                    if(available.y>=0)return Offset.Zero
                    val old=collapse;collapse=(collapse-available.y/headerPx).coerceIn(0f,1f)
                    return Offset(0f,-(collapse-old)*headerPx)
                }
                override fun onPostScroll(consumed:Offset,available:Offset,source:NestedScrollSource):Offset {
                    if(available.y<=0)return Offset.Zero
                    val old=collapse;collapse=(collapse-available.y/headerPx).coerceIn(0f,1f)
                    return Offset(0f,(old-collapse)*headerPx)
                }
            }}
            // A cycle and a month are told apart, so switching between them is a new page of changes too.
            val shownPeriod=ledger.cycle?.let{"cycle-${it.month}"}?:"month-${ledger.month}"
            var shownMonth by rememberSaveable { mutableStateOf(shownPeriod) }
            LaunchedEffect(shownPeriod){if(shownMonth!=shownPeriod){list.scrollToItem(0);shownMonth=shownPeriod}}
            Column(Modifier.fillMaxSize().nestedScroll(nested).padding(top=LocalPageTopSpace.current,bottom=LocalPageBottomSpace.current)) {
                // At rest the card's glow spreads on every side. As the header collapses the glow fades out and the clip
                // closes in, but always reaches past the opaque panel's rounded corners: the panel covers the card, not the clip.
                Box(Modifier.fillMaxWidth().layout{measurable,constraints->
                    val height=constraints.constrainHeight((headerPx*(1f-collapse)).roundToInt().coerceAtLeast(0))
                    val placeable=measurable.measure(constraints.copy(minHeight=height,maxHeight=height))
                    layout(placeable.width,height){placeable.place(0,0)}
                }.drawWithContent {
                    clipRect(-size.width,-size.height,size.width*2,size.height+maxOf(panelCorner.toPx(),64.dp.toPx()*glowFade())){this@drawWithContent.drawContent()}
                },contentAlignment=Alignment.TopCenter) {
                    WalletFlippingCard(card,cache,privateState,cardModifier.width(width).requiredHeight(width/WalletRules.ASPECT).graphicsLayer {
                        translationY=-headerPx*collapse*.25f
                        // Stay opaque until the glow and shadow have faded: a translucent layer composites offscreen at the
                        // card's bounds and would cut them down to a rectangle. Still gone at 80% collapse, as before.
                        val visible=((.8f-collapse)/.7f).coerceIn(0f,1f)
                        // A returning card shows even if its header was collapsed.
                        alpha=maxOf(visible,frame().reveal)
                    }.semantics{contentDescription=card.name}.clickable(interactionSource=remember{androidx.compose.foundation.interaction.MutableInteractionSource()},
                        indication=null,enabled=returnEnabled&&cardTappable&&squareOnFront&&!privateState.desiredBack,
                        onClickLabel=stringResource(R.string.wallet_back_wallet),onClick=onReturn),returnEnabled,{glow()*glowFade()},::glowFade)
                }
                GlassSurface(Modifier.fillMaxWidth().weight(1f,fill=false).padding(horizontal=16.dp).then(panelMotion),RoundedCornerShape(panelCorner),tintAlpha=1f,
                    prominent=true) {
                    // Cards in the panel take a deeper colour than it, as on the page background.
                    CompositionLocalProvider(LocalGlassInset provides true) {
                    // The panel arrives solid; only its content fades in as it nears its place, and out as it leaves.
                    LazyColumn(Modifier.fillMaxWidth().testTag("wallet-ledger").graphicsLayer {
                        val shown=frame().contentAlpha
                        alpha=shown
                        translationY=(1f-shown)*12.dp.toPx()
                        // Each drawing fades by itself rather than the whole list in an offscreen layer half the
                        // screen tall. What overlaps here is text and thin lines over cards close to the panel's own
                        // colour, so the panel showing through those cards under them is not seen.
                        compositingStrategy=CompositingStrategy.ModulateAlpha
                    },state=list,
                        contentPadding=PaddingValues(start=18.dp,end=18.dp,top=16.dp,bottom=24.dp)) {
                        if(card.boundCashAccountId==null && card.boundAccountId==null) {
                            item("unbound") {
                                val unboundTitle = if (card.bindingLost) R.string.wallet_linked_any_deleted
                                    else R.string.wallet_no_linked_any
                                Text(stringResource(unboundTitle), style = MaterialTheme.typography.titleMedium)
                                Spacer(Modifier.height(8.dp))
                                Text(stringResource(R.string.wallet_keep_card_as_collection_link), color = MaterialTheme.colorScheme.onSurfaceVariant)
                                PrimaryButton(edit, Modifier.padding(top = 20.dp)) { Text(stringResource(R.string.wallet_bind_main_account)) }
                            }
                        } else if(card.boundAccountId!=null) {
                            val currentSnap = snapshot
                            if (parentAccount == null || currentSnap == null) {
                                item { CircularProgressIndicator(Modifier.size(22.dp)) }
                            } else {
                                item("parent-overview") {
                                    cashSlots.parentOverview(
                                        parentAccount, currentSnap, parentTrend,
                                        { id -> if (returnEnabled) onOpenAccount(id) },
                                        { aid, cid -> if (returnEnabled) onOpenCash(aid, cid) },
                                        { aid, cid -> if (returnEnabled) onBalance(aid, cid) },
                                        { id -> if (returnEnabled) onOpenDeposits(id) },
                                        { id -> if (returnEnabled) onOpenInvestments(id) },
                                        Modifier.padding(bottom = 12.dp),
                                    )
                                }
                                item("parent-month") {
                                    WalletMonthHeaderRow(
                                        title = stringResource(R.string.wallet_all_funds_activity),
                                        month = ledger.month,
                                        today = today,
                                        bounds = bounds,
                                        zone = vm.zone,
                                        onMonth = vm::month,
                                        onPickMonth = { chooseMonth = true },
                                    )
                                }
                                walletLedgerItems(
                                    ledger = ledger,
                                    days = days,
                                    shownPeriod = shownPeriod,
                                    showSubAccount = true,
                                    cashSlots = cashSlots,
                                    onRetry = vm::retry,
                                    onMore = vm::more,
                                    onOpen = { entry -> if (returnEnabled) onEntry(entry.account_id, entry.cashAccountId, entry.id) },
                                )
                            }
                        } else if(account==null) item { CircularProgressIndicator(Modifier.size(22.dp)) }
                        else {
                            item("summary") {
                                cashSlots.balanceSummary(
                                    account, parent?.name.orEmpty(), trend,
                                    { if (returnEnabled) onBalance(account.account_id, account.id) },
                                    Modifier.padding(bottom = 12.dp), snapshot?.cash.orEmpty(), names,
                                ) {
                                    if (returnEnabled) onOpenCash(account.account_id, account.id)
                                }
                            }
                            item("month") {
                                val current=YearMonth.from(today)
                                val first=bounds.firstMs?.let{YearMonth.from(Instant.ofEpochMilli(it).atZone(vm.zone))}?:current
                                val last=bounds.lastMs?.let{YearMonth.from(Instant.ofEpochMilli(it).atZone(vm.zone))}?:current
                                val minimum=minOf(first,current);val maximum=maxOf(last,current)
                                val locale=LocalConfiguration.current.locales[0]
                                val profile=account.creditProfile
                                val currentCycle=ledger.currentCycle?.takeIf{profile!=null}
                                @Composable fun MonthControls() {
                                    IconButton({vm.month(maxOf(ledger.month.minusMonths(1),minimum))},Modifier.size(36.dp).testTag("wallet-month-previous"),
                                        enabled=ledger.month>minimum){ChevronIcon(false,stringResource(R.string.wallet_previous_month))}
                                    TextButton({chooseMonth=true},Modifier.testTag("wallet-month"),contentPadding=PaddingValues(horizontal=8.dp)) {
                                        Text(localMonthLabel(ledger.month,locale),style=MaterialTheme.typography.titleSmall,color=MaterialTheme.colorScheme.onSurface)
                                    }
                                    IconButton({vm.month(minOf(ledger.month.plusMonths(1),maximum))},Modifier.size(36.dp).testTag("wallet-month-next"),
                                        enabled=ledger.month<maximum){ChevronIcon(true,stringResource(R.string.wallet_next_month))}
                                }
                                if(profile==null || currentCycle==null) {
                                    // As on the sub-account page: the title, with the month and its arrows at the end of its line.
                                    Row(Modifier.fillMaxWidth().padding(top=4.dp).testTag("wallet-changes-header"),verticalAlignment=Alignment.CenterVertically) {
                                        Text(stringResource(R.string.wallet_funds_activity),Modifier.weight(1f).semantics{heading()},style=MaterialTheme.typography.titleMedium)
                                        MonthControls()
                                    }
                                } else Column(Modifier.fillMaxWidth().padding(top=4.dp)) {
                                    // As a credit sub-account's page: the title with by cycle or by month, then the arrows below.
                                    Row(Modifier.fillMaxWidth().testTag("wallet-changes-header"),verticalAlignment=Alignment.CenterVertically) {
                                        Text(stringResource(R.string.wallet_funds_activity),Modifier.weight(1f).semantics{heading()},style=MaterialTheme.typography.titleMedium)
                                        cashSlots.ledgerViewSwitch(ledger.cycle!=null,vm::byCycle)
                                    }
                                    Row(Modifier.fillMaxWidth().padding(top=4.dp),horizontalArrangement=Arrangement.Center,verticalAlignment=Alignment.CenterVertically) {
                                        val cycle=ledger.cycle
                                        if(cycle==null)MonthControls()
                                        else {
                                            // From the cycle of the first change, or this one if later, to the cycle of the last change or this one.
                                            fun cycleOf(ms:Long?)=ms?.let{CreditBillingCalendar.currentCycle(Instant.ofEpochMilli(it).atZone(vm.zone).toLocalDate(),profile).month}
                                            val firstCycle=minOf(cycleOf(bounds.firstMs)?:currentCycle.month,currentCycle.month)
                                            val lastCycle=maxOf(cycleOf(bounds.lastMs)?:currentCycle.month,currentCycle.month)
                                            IconButton({vm.cycle(maxOf(cycle.month.minusMonths(1),firstCycle))},Modifier.size(36.dp).testTag("wallet-cycle-previous"),
                                                enabled=cycle.month>firstCycle){ChevronIcon(false,stringResource(R.string.wallet_previous_cycle))}
                                            Text(cashSlots.cycleLabel(cycle,cycle.month==currentCycle.month,today),
                                                Modifier.padding(horizontal=8.dp).testTag("wallet-cycle"),style=MaterialTheme.typography.titleSmall)
                                            IconButton({vm.cycle(minOf(cycle.month.plusMonths(1),lastCycle))},Modifier.size(36.dp).testTag("wallet-cycle-next"),
                                                enabled=cycle.month<lastCycle){ChevronIcon(true,stringResource(R.string.wallet_next_cycle))}
                                        }
                                    }
                                }
                            }
                            val totals=cycleTotals
                            if(ledger.cycle!=null && totals!=null)item("cycle-totals"){cashSlots.cycleTotals(totals,account,Modifier.padding(top=8.dp))}
                            walletLedgerItems(
                                ledger = ledger,
                                days = days,
                                shownPeriod = shownPeriod,
                                showSubAccount = false,
                                cashSlots = cashSlots,
                                onRetry = vm::retry,
                                onMore = vm::more,
                                onOpen = { entry -> if (returnEnabled) onEntry(account.account_id, account.id, entry.id) },
                            )
                        }
                    }
                    }
                }
            }
        }
        if(chooseMonth) {
            val current=YearMonth.from(today)
            val first=bounds.firstMs?.let{YearMonth.from(Instant.ofEpochMilli(it).atZone(vm.zone))}?:current
            val last=bounds.lastMs?.let{YearMonth.from(Instant.ofEpochMilli(it).atZone(vm.zone))}?:current
            WalletMonthPicker(ledger.month,minOf(first,current),maxOf(last,current),{vm.month(it);chooseMonth=false},{chooseMonth=false})
        }

    }
}

@Composable
private fun WalletMonthHeaderRow(
    title: String,
    month: YearMonth,
    today: LocalDate,
    bounds: dev.valnook.domain.repository.LedgerBounds,
    zone: ZoneId,
    onMonth: (YearMonth) -> Unit,
    onPickMonth: () -> Unit,
) {
    val current = YearMonth.from(today)
    val first = bounds.firstMs?.let { YearMonth.from(Instant.ofEpochMilli(it).atZone(zone)) } ?: current
    val last = bounds.lastMs?.let { YearMonth.from(Instant.ofEpochMilli(it).atZone(zone)) } ?: current
    val minimum = minOf(first, current)
    val maximum = maxOf(last, current)
    val locale = LocalConfiguration.current.locales[0]
    Row(
        Modifier.fillMaxWidth().padding(top = 4.dp).testTag("wallet-changes-header"),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(title, Modifier.weight(1f).semantics { heading() }, style = MaterialTheme.typography.titleMedium)
        IconButton(
            { onMonth(maxOf(month.minusMonths(1), minimum)) },
            Modifier.size(36.dp).testTag("wallet-month-previous"),
            enabled = month > minimum,
        ) { ChevronIcon(false, stringResource(R.string.wallet_previous_month)) }
        TextButton(onPickMonth, Modifier.testTag("wallet-month"), contentPadding = PaddingValues(horizontal = 8.dp)) {
            Text(localMonthLabel(month, locale), style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.onSurface)
        }
        IconButton(
            { onMonth(minOf(month.plusMonths(1), maximum)) },
            Modifier.size(36.dp).testTag("wallet-month-next"),
            enabled = month < maximum,
        ) { ChevronIcon(true, stringResource(R.string.wallet_next_month)) }
    }
}

private fun LazyListScope.walletLedgerItems(
    ledger: WalletLedger,
    days: Map<LocalDate, List<CashEntry>>,
    shownPeriod: String,
    showSubAccount: Boolean,
    cashSlots: WalletCashSlots,
    onRetry: () -> Unit,
    onMore: () -> Unit,
    onOpen: (CashEntry) -> Unit,
) {
    if (ledger.loading && ledger.rows.isEmpty()) {
        item("loading") {
            Box(Modifier.fillMaxWidth().height(80.dp), contentAlignment = Alignment.Center) {
                CircularProgressIndicator(Modifier.size(22.dp))
            }
        }
    } else if (ledger.failed) {
        item("error") { TextButton(onRetry) { Text(stringResource(R.string.wallet_could_not_load_month_retry)) } }
    } else if (ledger.rows.isEmpty()) {
        item("empty") {
            if (ledger.cycle != null) cashSlots.emptyCycle(Modifier.padding(top = 8.dp))
            else cashSlots.emptyMonth(Modifier.padding(top = 4.dp))
        }
    } else {
        days.forEach { (date, rows) ->
            item("day-$date") { cashSlots.dayGroup(date, rows, showSubAccount, onOpen) }
        }
        if (ledger.more) {
            item("more") {
                if (ledger.appendFailed) {
                    TextButton(onMore) { Text(stringResource(R.string.wallet_retry_loading_more)) }
                } else {
                    LaunchedEffect(ledger.rows.size, shownPeriod) { onMore() }
                    Box(Modifier.fillMaxWidth().height(40.dp), contentAlignment = Alignment.Center) {
                        CircularProgressIndicator(Modifier.size(18.dp))
                    }
                }
            }
        }
    }
}

@Composable private fun WalletMonthPicker(selected:YearMonth,min:YearMonth,max:YearMonth,choose:(YearMonth)->Unit,dismiss:()->Unit) {
    var year by rememberSaveable { mutableStateOf(selected.year.toString()) }
    AnimatedGlassDialog(true,dismiss){DialogCard(stringResource(R.string.wallet_choose_month),buttons={
        TextButton(dismiss){Text(stringResource(R.string.wallet_cancel))}
    }){
        ValnookTextField(year,{year=it.filter(Char::isDigit).take(4)},label=stringResource(R.string.wallet_year),
            keyboardType=androidx.compose.ui.text.input.KeyboardType.Number,tag=null)
        // The month grid keeps its rows together.
        Column{for(row in 0..3)Row {for(column in 1..3){val m=row*3+column;val target=year.toIntOrNull()?.takeIf{it in 1..9999}?.let{YearMonth.of(it,m)}
            TextButton({target?.let(choose)},Modifier.weight(1f),enabled=target!=null&&target>=min&&target<=max){Text(m.toString())}
        }}}
    }}
}
