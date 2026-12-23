@file:OptIn(androidx.compose.animation.ExperimentalSharedTransitionApi::class)
package dev.valnook.feature.wallet

import android.graphics.ColorMatrixColorFilter
import android.graphics.RenderEffect
import android.graphics.Shader
import androidx.compose.ui.res.stringResource
import androidx.activity.compose.BackHandler
import androidx.compose.animation.*
import androidx.compose.animation.core.*
import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.graphics.rememberGraphicsLayer
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onPlaced
import androidx.compose.ui.unit.toSize
import androidx.compose.ui.graphics.asComposeRenderEffect
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.changedToUpIgnoreConsumed
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.Velocity
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import kotlin.math.roundToInt
import androidx.compose.ui.zIndex
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.valnook.designsystem.*
import dev.valnook.domain.model.*
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.CoroutineStart

data class WalletToolbar(val title:String,val detail:Boolean,val back:()->Unit,val add:()->Unit,val edit:()->Unit,val delete:()->Unit,val enabled:Boolean,val scrolled:Boolean,
    val flip:(()->Unit)?=null,val flipped:Boolean=false,val flipLoading:Boolean=false,
    /** False once the card starts returning, so the navigation bar comes back with it rather than after it. */
    val navigationHidden:Boolean=detail,
    val canAdd:Boolean=true,
    /** Visual detail state used by the top bar, false as soon as the card begins returning. */
    val showingDetail:Boolean=navigationHidden)

@Composable fun WalletScreen(vm:WalletViewModel,onToolbar:(WalletToolbar?)->Unit,
    onEntry:(Long,Long,Long)->Unit,onBalance:(Long,Long)->Unit,cashSlots:WalletCashSlots,
    overviewScroll:LazyListState=rememberLazyListState(),overviewBottomSpace:Dp=LocalPageBottomSpace.current,
    imageCache:WalletImageCache?=null,onResolveCardBacks:(()->Unit)?=null,
    onOpenAccount:(Long)->Unit={},onOpenCash:(Long,Long)->Unit={_,_->},
    onOpenDeposits:(Long)->Unit={},onOpenInvestments:(Long)->Unit={}) {
    val cards by vm.cards.collectAsStateWithLifecycle()
    val failed by vm.failed.collectAsStateWithLifecycle()
    val visit by vm.visit.collectAsStateWithLifecycle()
    val selected by vm.selected.collectAsStateWithLifecycle()
    val snapshot by vm.snapshot.collectAsStateWithLifecycle()
    val busy by vm.busy.collectAsStateWithLifecycle()
    val error by vm.operationFailed.collectAsStateWithLifecycle()
    val draft by vm.draft.collectAsStateWithLifecycle()
    val cache=imageCache?:remember(vm.sessionId){WalletImageCache(vm.repository)}
    val privateScope=rememberCoroutineScope()
    val reduced=rememberReducedMotion()
    val authenticator=LocalWalletAuthenticator.current
    val privateState=remember(vm.sessionId,selected,authenticator){
        WalletPrivateState(selected,vm.privateRepository,privateScope,authenticator,reduced)
    }
    WalletPrivateProtection(privateState)
    var preparingReturn by remember(selected){mutableStateOf(false)}
    var returning by remember { mutableStateOf(false) }
    val motion=remember { WalletSceneState(open=selected!=null,reduced=reduced) }
    fun <T> cardBounds(threshold:T):FiniteAnimationSpec<T> =
        if(reduced)snap() else if(returning)WalletMotion.cardReturn(threshold) else WalletMotion.cardEnter(threshold)
    var firstFrame by remember { mutableStateOf(true) }
    // Going back restarts this effect, which cancels an opening still under way; leave() carries on from the channels'
    // current values and speeds, and the card is let go only once every channel is back on the stack.
    LaunchedEffect(selected,returning) {
        val restored=firstFrame&&selected!=null;firstFrame=false
        if(selected==null){motion.snap(open=false);returning=false}
        else if(returning){motion.leave();vm.select(null)}
        else if(restored)motion.snap(open=true)
        else motion.enter()
    }
    // Unlike the other controls, going back does not wait for the card to arrive: the scene turns round where it is.
    // Going to the background on the way snaps the card to its front and cuts the turn short with a cancellation; the
    // return still goes ahead, or every control would stay off waiting for it.
    val returnToOverview:()->Unit={if(selected!=null&&!returning&&!preparingReturn&&!busy&&!privateState.editing){
        preparingReturn=true
        privateScope.launch { try { privateState.front() } finally { returning=true;preparingReturn=false } }
    }}
    var deleting by rememberSaveable { mutableStateOf<Long?>(null) }
    var detailScrolled by remember { mutableStateOf(false) }
    var detailGlowFade by remember { mutableFloatStateOf(1f) }
    val overviewScrolled by remember(overviewScroll){derivedStateOf{overviewScroll.firstVisibleItemIndex>0||overviewScroll.firstVisibleItemScrollOffset>0}}
    var collapsedTitle by remember { mutableStateOf<String?>(null) }
    val title=stringResource(R.string.wallet_wallet)
    val current=cards?.firstOrNull{it.id==selected}
    val showingDetail=selected!=null&&!returning
    val toolbarTitle=if(showingDetail) collapsedTitle?:current?.name?:title else title
    val scrolled=if(!showingDetail)overviewScrolled else detailScrolled
    val latestReturn by rememberUpdatedState(returnToOverview)
    DisposableEffect(vm,toolbarTitle,selected,current?.revision,cards?.size,busy,scrolled,returning,preparingReturn,motion.ready,
        privateState.editing,privateState.loading,privateState.desiredBack) {
        onToolbar(WalletToolbar(toolbarTitle,selected!=null,{latestReturn()},{vm.edit()},
            {privateScope.launch { privateState.front();vm.currentCard?.let{vm.edit(it)} }},{deleting=vm.selected.value},
            !busy&&!returning&&!preparingReturn&&motion.ready&&!privateState.editing,scrolled,
            if(privateState.available)privateState::flip else null,privateState.desiredBack,privateState.loading,
            showingDetail,canAdd=(cards?.size?:0)<WalletRules.MAX_CARDS,showingDetail=showingDetail))
        onDispose{onToolbar(null)}
    }
    BackHandler(selected!=null && draft==null&&!privateState.editing){returnToOverview()}
    LaunchedEffect(vm){while(true){vm.refreshTime();delay(30_000)}}
    if(cards==null) { if(failed) PageMessage(stringResource(R.string.wallet_unable_load_cards_reopen_wallet),isError=true) else PageLoading();return }
    val holder=rememberSaveableStateHolder()
    SharedTransitionLayout(Modifier.testTag("wallet-scene")) {
        val frame={if(selected==null)WalletSceneFrame.Rest else motion.frame}
        val glow={frame().glow}
        val selectedLayer=cards.orEmpty().lastIndex-cards.orEmpty().indexOfFirst{it.id==selected}
        // The card the scene moves: the selected one, and once a return hands it back, the one just returned.
        var leader by remember { mutableStateOf<Long?>(null) }
        SideEffect{if(selected!=null)leader=selected}
        val leaderLayer=cards.orEmpty().lastIndex-cards.orEmpty().indexOfFirst{it.id==(selected?:leader)}
        BoxWithConstraints(Modifier.fillMaxSize()) {
            val viewportHeight=with(LocalDensity.current){maxHeight.toPx()}
            val edgeClearance=with(LocalDensity.current){24.dp.toPx()}
            val peek=with(LocalDensity.current){60.dp.toPx()}
            val detailTop=with(LocalDensity.current){LocalPageTopSpace.current.toPx()}
            val stackWidth=(maxWidth-48.dp).coerceAtMost(440.dp)
            val detailScale=stackWidth.coerceAtMost(maxHeight*.7f)/stackWidth
            // The overview holds scrolled cards at this edge, so the back cards start from it, not from their slots.
            val stackTop=remember(selected,viewportHeight){overviewScroll.layoutInfo.beforeContentPadding.toFloat()}
            // The selected card's place in the overview, held at that edge too once it has scrolled past it.
            val selectedTop=remember(selected,viewportHeight) {
                val info=overviewScroll.layoutInfo
                val item=info.visibleItemsInfo.firstOrNull{it.index==selectedLayer}
                ((item?.offset?:((selectedLayer-overviewScroll.firstVisibleItemIndex)*peek-overviewScroll.firstVisibleItemScrollOffset).toInt())+
                    info.beforeContentPadding).coerceAtLeast(info.beforeContentPadding)
            }
            // Translate the entire foreground stack together, starting below the viewport.
            // Freeze this distance for the visit so animation never feeds back into layout.
            val frontTravel=remember(selected,viewportHeight) {
                val info=overviewScroll.layoutInfo
                val firstFront=info.visibleItemsInfo.firstOrNull{it.index==selectedLayer+1}
                (viewportHeight-(firstFront?.offset?:0)-info.beforeContentPadding+edgeClearance).coerceAtLeast(0f)
            }
            holder.SaveableStateProvider("overview") {
                CompositionLocalProvider(LocalPageBottomSpace provides overviewBottomSpace) {
                    Box(if(selected==null)Modifier else Modifier.clearAndSetSemantics{}) {
                    WalletStack(cards.orEmpty(),busy||selected!=null,reduced,cache,vm::select,vm::reorder,overviewScroll,
                        {vm.edit()},cardModifier={card->
                            val shared=rememberSharedContentState("${vm.sessionId}:${card.id}")
                            val layer=cards.orEmpty().lastIndex-cards.orEmpty().indexOfFirst{it.id==card.id}
                            val visibleFace=remember(layer,cards?.size){WalletStackVisibleShape(layer<cards.orEmpty().lastIndex)}
                            val front=layer>selectedLayer
                            // Both matched and unmatched cards participate in one ordered overlay.
                            // The front cards occlude the moving card before it reaches its slot. After a long run
                            // the card's bounds can still be settling their last pixel in the overlay once the scene
                            // has let it go, so the other cards stay there with it until it lands; drawn in place for
                            // that moment, they would end up under it.
                            // The cards behind it join it there only while the transition runs. Otherwise it is drawn
                            // in place, under the overlay: by the detail at rest, or by the stack once its bounds have
                            // landed, which on a return can be a few frames before the scene lets it go or after it
                            // has. Their lips in the overlay would cover its top edge; in place they stay behind it.
                            Modifier.renderInSharedTransitionScopeOverlay(layer.toFloat(),
                                renderInOverlay={
                                    if(layer<leaderLayer)selected!=null&&isTransitionActive
                                    else (selected!=null||isTransitionActive)&&!shared.isMatchFound
                                })
                                .sharedElementWithCallerManagedVisibility(shared,visible=card.id!=selected||returning,
                                    zIndexInOverlay=layer.toFloat(),boundsTransform={_,_->cardBounds(Rect.VisibilityThreshold)})
                                .graphicsLayer{
                                    val back=selected!=null&&layer<selectedLayer
                                    // Each card reads only the channel that moves it: the channels run on their own
                                    // springs, and every frame of one read here reruns this layer for every card.
                                    val now=when {
                                        back->motion.backFrame
                                        front->motion.frontFrame
                                        else->WalletSceneFrame.Rest
                                    }
                                    val fold=if(back)now.backFold else 0f
                                    // Each card further back is drawn smaller, as if further away, and tips back
                                    // about the top edge of the card ahead; both grow with the fold from nothing.
                                    val scale=(1f+(detailScale-1f)*fold)/(1f+WalletMotion.BACK_DEPTH*(selectedLayer-layer)*fold)
                                    val tilt=WalletMotion.BACK_TILT*fold
                                    val originalTop=(selectedTop-(selectedLayer-layer)*peek).coerceAtLeast(stackTop)
                                    val nextTop=(selectedTop-(selectedLayer-layer-1)*peek).coerceAtLeast(stackTop)
                                    // Each exposed lip is the gap to the card ahead and shrinks as the cards fold.
                                    // Cards held together at the edge have no gap. The stack hides them, but the
                                    // overlay draws them past that, so only the shape keeps them from covering the
                                    // selected card once it is drawn back in place. The card right behind the
                                    // selected one also covers the way a returning card runs past its slot.
                                    // Once stacked, even a collapsed detail cannot expose back cards.
                                    val gap=((nextTop-originalTop)/peek).coerceIn(0f,1f)
                                    val extra=if(layer==selectedLayer-1)now.lipExtra*(selectedTop-detailTop).coerceAtLeast(0f)/peek else 0f
                                    // The lip's height on the screen, and the part of the card that shows as it.
                                    // The outline clips the card before the layer scales and tilts it, so the lip
                                    // is measured on the card, and the card turns about the lip's lower edge: that
                                    // edge stays under the top edge of the card ahead and no wider than it, the
                                    // lip's top edge keeps its place, and all that tips towards the viewer lies
                                    // below the lip and is clipped away. The overlap under the card ahead is
                                    // scaled back up, so it stays two pixels or more on the screen.
                                    val lip=(gap*(1f-fold)+extra)*peek
                                    val shown=walletTiltedLip(lip,tilt,WalletMotion.BACK_CAMERA*72f*density)/scale
                                    val flat=kotlin.math.cos(Math.toRadians(tilt.toDouble())).toFloat()
                                    // Once this card's top edge is within a pixel of the selected card's, it and the
                                    // cards ahead of it show as a strip under a pixel tall, so it is not drawn and no
                                    // blur is made for it: a blurred card renders whole offscreen. Its own lip under
                                    // a pixel is not enough, as the lips of many spread cards add up to a strip
                                    // several pixels tall. The distance is the sum of the lips from here to there.
                                    val hidden=back&&(selectedTop-originalTop)*(1f-fold)+
                                        now.lipExtra*(selectedTop-detailTop).coerceAtLeast(0f)<1f
                                    alpha=if(hidden)0f else 1f
                                    transformOrigin=TransformOrigin(.5f,if(back&&size.height>0f)shown/size.height else 0f)
                                    scaleX=scale;scaleY=scale
                                    rotationX=tilt
                                    cameraDistance=WalletMotion.BACK_CAMERA*density
                                    translationY=when {
                                        front->now.frontOffset*frontTravel
                                        back->(detailTop-originalTop)*fold+lip-shown
                                        else->0f
                                    }
                                    shape=if(back)WalletStackVisibleShape(true,shown/peek,2.dp/(scale*flat))else visibleFace
                                    clip=selected!=null&&card.id!=selected
                                    // The cards stay opaque while they move; only the blur shows it, and it is gone
                                    // once they stop.
                                    val blur=when {
                                        front->now.frontBlur*WalletMotion.frontBlurRadius.toPx()
                                        back->now.backBlur*WalletMotion.backBlurRadius.toPx()
                                        else->0f
                                    }
                                    renderEffect=if(blur<.5f||hidden)null else opaqueCardBlur(blur)
                                }
                        },cardGlow={card->
                            // The returning card takes over the detail card's glow and fades it with the same motion.
                            if(card.id==selected)({glow()*detailGlowFade})else null
                        })
                    }
                }
            }
            current?.let { card ->
                holder.SaveableStateProvider("${card.id}:$visit") {
                    WalletDetail(vm,card,cache,cashSlots,onEntry,onBalance,
                        onOpenAccount=onOpenAccount,onOpenCash=onOpenCash,
                        onOpenDeposits=onOpenDeposits,onOpenInvestments=onOpenInvestments,
                        edit={vm.edit(card)},
                        {collapsedTitle=it},{detailScrolled=it},Modifier.sharedElementWithCallerManagedVisibility(
                            rememberSharedContentState("${vm.sessionId}:${card.id}"),visible=!returning,
                            zIndexInOverlay=(cards.orEmpty().lastIndex-cards.orEmpty().indexOfFirst{it.id==card.id}).toFloat(),
                            boundsTransform={_,_->cardBounds(Rect.VisibilityThreshold)}),
                        frame,returnToOverview,!busy&&!returning&&!preparingReturn&&motion.ready,privateState,
                        glow,{detailGlowFade=it})
                }
            }
            AnimatedVisibility(privateState.copyNotice != null,
                Modifier.align(Alignment.BottomCenter).navigationBarsPadding().padding(bottom=24.dp).zIndex(100f),
                enter=if(reduced)EnterTransition.None else WalletMotion.noticeIn(),
                exit=if(reduced)ExitTransition.None else WalletMotion.noticeOut()) {
                // Generic feedback only: never interpolate the copied field or its value.
                // 提示只包含通用状态，禁止拼接字段名称、卡号、有效期或 CVV。
                FloatingNotice(NoticeTone.Quiet,
                    Modifier.testTag("wallet-copy-notice").semantics(mergeDescendants=true) { liveRegion=LiveRegionMode.Polite },
                    RoundedCornerShape(24.dp)) {
                    Text(if(privateState.lastCopySucceeded)stringResource(R.string.wallet_copied)else stringResource(R.string.wallet_copy_failed_try_again),
                        Modifier.padding(horizontal=22.dp,vertical=12.dp),style=MaterialTheme.typography.bodyMedium)
                }
            }
        }
    }
    if(error && draft==null) AnimatedGlassDialog(true,{vm.operationFailed.value=false}) {
        DialogCard(null,buttons={TextButton({vm.operationFailed.value=false}){Text(stringResource(R.string.wallet_ok_2))}}) {
            Text(stringResource(R.string.wallet_changes_could_not_saved_your))
        }
    }
    cards?.firstOrNull{it.id==deleting}?.let { card ->
        AnimatedGlassDialog(true,{if(!busy)deleting=null}) {DialogCard(stringResource(R.string.wallet_delete_card_prompt),buttons={
            TextButton({deleting=null},enabled=!busy){Text(stringResource(R.string.wallet_cancel))}
            ValnookTextButton(stringResource(R.string.wallet_delete),{deleting=null;vm.delete(card)},Modifier.testTag("wallet-delete-confirm"),enabled=!busy,danger=true)
        }){
            Text(stringResource(R.string.wallet_card_any_private_back_details))
        }}
    }
    draft?.let { WalletEditor(vm,cache,it) }
    WalletPrivateDialogs(privateState,onResolveCardBacks)
}

@Composable private fun WalletStack(cards:List<WalletCard>,busy:Boolean,reduced:Boolean,cache:WalletImageCache,
    select:(Long)->Unit,reorder:(List<Long>,List<Long>)->Unit,list:LazyListState,add:()->Unit,
    cardModifier:@Composable (WalletCard)->Modifier,cardGlow:(WalletCard)->(()->Float)?) {
    if(cards.isEmpty()) {
        // Centred, and scrolling where it does not fit (landscape, large text), behind the bars like the cards would.
        val padding=pageContentPadding()
        BoxWithConstraints(Modifier.fillMaxSize()) {
            Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).heightIn(min=maxHeight).padding(padding).padding(24.dp),
                verticalArrangement=Arrangement.Center,horizontalAlignment=Alignment.CenterHorizontally) {
                Text(stringResource(R.string.wallet_place_your_cards),style=MaterialTheme.typography.headlineSmall)
                Spacer(Modifier.height(12.dp));Text(stringResource(R.string.wallet_collect_card_face_link_existing),color=MaterialTheme.colorScheme.onSurfaceVariant)
                Spacer(Modifier.height(24.dp));PrimaryButton(add,Modifier.testTag("wallet-add-empty")){Text(stringResource(R.string.wallet_add_card))}
            }
        };return
    }
    val haptics=androidx.compose.ui.platform.LocalHapticFeedback.current
    val original=cards.map{it.id}
    // A card's drag handler keeps running while the cards change (it restarts only with its keys), so it reads them
    // here as they are when the finger lifts, or the order it saves would be checked against cards no longer stored.
    val latestOriginal by rememberUpdatedState(original)
    var order by remember { mutableStateOf(original.reversed()) }
    var dragging by remember { mutableStateOf<Long?>(null) }
    var dragY by remember { mutableFloatStateOf(0f) }
    var startY by remember { mutableFloatStateOf(0f) }
    var startScroll by remember { mutableFloatStateOf(0f) }
    var settling by remember { mutableStateOf<Long?>(null) }
    val releasePosition=remember { Animatable(0f) }
    // Kept apart from releasePosition, which forgets its speed when its animation is cut short: a settle restarted
    // by an order change goes on at the speed the card had.
    var releaseSpeed by remember { mutableFloatStateOf(0f) }
    val tracker=remember { VelocityTracker() }
    val scope=rememberCoroutineScope()
    // The held card as it draws in the stack, drawn once more over all the cards; see the list's own drawing.
    val heldLayer=rememberGraphicsLayer()
    val places=remember { WalletStackPlaces() }
    LaunchedEffect(original,busy,dragging,settling){if(!busy && dragging==null&&settling==null)order=original.reversed()}
    val lookup=cards.associateBy{it.id}
    val upLabel=stringResource(R.string.wallet_move_up);val downLabel=stringResource(R.string.wallet_move_down)
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val width=(maxWidth-48.dp).coerceAtMost(440.dp)
        val height=width/WalletRules.ASPECT
        val density=LocalDensity.current
        val peek=with(density){60.dp.toPx()}
        val opening=with(density){8.dp.toPx()}
        fun scrollPosition()=list.firstVisibleItemIndex*peek+list.firstVisibleItemScrollOffset
        fun dragPosition()=startY+dragY+scrollPosition()-startScroll
        val stretch=remember(density) {
            WalletStackStretch(scope,with(density){WalletMotion.stretchLimit.toPx()},
                with(density){WalletMotion.stretchSpeedLimit.toPx()})
        }
        // A card that opened while the stack springs back would start from a place the scene does not know.
        val stretching by remember{derivedStateOf{stretch.offset!=0f}}
        // A list that cannot scroll, because its cards fit on the screen, hands no overscroll on; its leftover drag
        // and speed come here instead. None of it counts as consumed, so the navigation bar does not fold for a pull.
        val stretchWhenStill=remember(stretch) { object:NestedScrollConnection {
            fun still()=!list.canScrollForward&&!list.canScrollBackward
            override fun onPostScroll(consumed:Offset,available:Offset,source:NestedScrollSource):Offset {
                // Only the finger: the release's speed is handed over once, in onPostFling.
                if(still()&&source==NestedScrollSource.UserInput&&available.y!=0f)
                    stretch.applyToScroll(available,source){Offset.Zero}
                return Offset.Zero
            }
            override suspend fun onPostFling(consumed:Velocity,available:Velocity):Velocity {
                if(still()&&stretch.isInProgress)stretch.applyToFling(available){Velocity.Zero}
                return Velocity.Zero
            }
        } }
        // Pulled up past the bottom, the stack scrolls on: held cards stay at the top edge, the rest carry on up.
        fun pinScroll()=scrollPosition()-stretch.offset.coerceAtMost(0f)
        fun replaceOrder(next:List<Long>) {
            // A keyed LazyColumn otherwise follows the old first item when its index
            // changes, moving the viewport under a stationary finger.
            list.requestScrollToItem(list.firstVisibleItemIndex,list.firstVisibleItemScrollOffset)
            order=next
        }
        fun relocate() {
            val id=dragging?:return
            val from=order.indexOf(id)
            val to=walletDropIndex(dragPosition(),from,order.size,peek,opening)
            if(from>=0&&to>=0&&from!=to) {
                replaceOrder(order.toMutableList().apply{add(to,removeAt(from))})
                haptics.performHapticFeedback(androidx.compose.ui.hapticfeedback.HapticFeedbackType.SegmentFrequentTick)
            }
        }
        fun finishDrag(cancelled:Boolean) {
            val id=dragging?:return
            val position=dragPosition()
            val limit=with(density){WalletMotion.releaseSpeedLimit.toPx()}
            val speed=if(cancelled)0f else tracker.calculateVelocity().y.coerceIn(-limit,limit)
            scope.launch(start=CoroutineStart.UNDISPATCHED) {
                releaseSpeed=speed
                releasePosition.snapTo(position)
                settling=id
                dragging=null
                if(cancelled)replaceOrder(latestOriginal.reversed())
                else if(order.reversed()!=latestOriginal)reorder(latestOriginal,order.reversed())
            }
        }
        BackHandler(dragging!=null){finishDrag(true)}
        LaunchedEffect(settling,order) {
            val id=settling?:return@LaunchedEffect
            val index=order.indexOf(id)
            if(index>=0) {
                if(reduced)releasePosition.snapTo(index*peek)
                else releasePosition.animateTo(index*peek,WalletMotion.release(),releaseSpeed){releaseSpeed=velocity}
                // The card after it may still be on its way out from under it, and the held card stays drawn over
                // that card until it is in its place.
                order.getOrNull(index+1)?.let{next->withTimeoutOrNull(1000) {
                    snapshotFlow{places.slots[next]?.value?:((index+1)*peek)}.first{it==(index+1)*peek}
                }}
            }
            releaseSpeed=0f
            settling=null
        }
        LaunchedEffect(dragging) {
            while(dragging!=null) {
                val info=list.layoutInfo
                // Use the exposed card lip, not the hidden full card's lower edge.
                val position=dragPosition()-scrollPosition()
                val delta=when {position<info.viewportStartOffset+peek -> -12f
                    position+peek>info.viewportEndOffset-peek -> 12f;else->0f}
                if(delta!=0f){list.scrollBy(delta);relocate()}
                delay(16)
            }
        }
        LazyColumn(Modifier.fillMaxSize().onPlaced{places.list=it}.drawWithContent {
                drawContent()
                // The held card keeps its place among the cards, so moving down it slides under the card after it, and
                // the two change layers at once as they change places, like cards in a real stack. Only a card it
                // passed moving up, still on its way down to its slot, goes under it here; see below.
                val id=dragging?:settling?:return@drawWithContent
                val index=order.indexOf(id)
                // The last card is drawn over all the others anyway.
                val next=order.getOrNull(index+1)?:return@drawWithContent
                val after=order.getOrNull(index+2)
                // Read what moves the two cards after it, so this draws again whenever one of them moves.
                places.follow(next);places.follow(after)
                val slot=(index+1)*peek
                if((places.slots[next]?.value?:slot)>=slot-1f)return@drawWithContent
                val list=places.list?.takeIf{it.isAttached}?:return@drawWithContent
                val card=places.cards[id]?.takeIf{it.isAttached}?:return@drawWithContent
                fun top(other:Long?)=other?.let{places.cards[it]}?.takeIf{it.isAttached}?.let{card.localPositionOf(it,Offset.Zero).y}
                val first=top(next)?:return@drawWithContent
                val second=top(after)?:card.size.height.toFloat()
                // A card it moved up past slides down under it: covered while part of it is still above the held
                // card, and out from under it as it reaches the gap it rests at. Never above and below the held card
                // at once, as if it went through it.
                val scroll=pinScroll()
                val rest=(maxOf(slot,scroll)-maxOf(index*peek,scroll)).coerceAtLeast(1f)
                val under=(1f-first/rest).coerceIn(0f,1f)
                val bottom=first+(second-first).coerceAtLeast(0f)*under
                if(bottom<=0f)return@drawWithContent
                val at=list.localPositionOf(card,Offset.Zero)
                val visible=WalletStackVisibleShape(true,bottom/peek,0.dp).path(card.size.toSize(),this)
                clipRect { translate(at.x,at.y) { clipPath(visible) { drawLayer(heldLayer) } } }
            }.testTag("wallet-stack").then(if(reduced)Modifier else Modifier.nestedScroll(stretchWhenStill)),
            state=list,contentPadding=pageContentPadding(),
            userScrollEnabled=!busy&&dragging==null&&settling==null,overscrollEffect=if(reduced)null else stretch,
            horizontalAlignment=Alignment.CenterHorizontally,verticalArrangement=Arrangement.spacedBy(60.dp-height)) {
            itemsIndexed(order,key={_,id->id}) { index,id ->
                lookup[id]?.let { card ->
                    val dragIndex=order.indexOf(dragging)
                    val gap=when {dragIndex<0||id==dragging->0f;index<dragIndex->-opening;else->opening}
                    val slotMotion=animateFloatAsState(index*peek,if(reduced)snap() else WalletMotion.slot(),label="wallet-slot")
                    val openMotion=animateFloatAsState(gap,if(reduced)snap() else WalletMotion.slot(),label="wallet-opening")
                    val slot by slotMotion
                    val opened by openMotion
                    SideEffect{places.slots[id]=slotMotion;places.opens[id]=openMotion}
                    DisposableEffect(id){onDispose{places.cards.remove(id);places.slots.remove(id);places.opens.remove(id)}}
                    val priority=original.indexOf(id)
                    // The drag opening shifts held cards too instead of being absorbed by the top edge.
                    fun held()=if(id==settling)releasePosition.value else slot
                    fun position()=when(id){dragging->dragPosition();settling->releasePosition.value;else->slot+opened}
                    Box(Modifier.width(width).zIndex(index.toFloat())
                        // Hold cards under the toolbar so the cards below slide over them; the dragged card follows the finger.
                        .offset{IntOffset(0,if(id==dragging)0 else walletPinOffset(held(),pinScroll()).roundToInt())}
                        .graphicsLayer {
                            translationY=position()-index*peek+
                                walletStretchShift(stretch.offset,index,WalletMotion.SPREAD)
                            // Fully covered cards would only stack their shadows at the top edge.
                            alpha=if(dragging==null&&settling==null&&index<order.lastIndex&&walletPinCovered(held(),pinScroll(),peek))0f else 1f
                        }
                        .pointerInput(id) {
                            // The drag detector reports no movement for the lifting event, so it is sampled here,
                            // before the detector ends the drag. Without it a finger that stops and then lifts
                            // would still seem to be moving.
                            awaitPointerEventScope {
                                while(true) {
                                    val up=awaitPointerEvent(PointerEventPass.Initial).changes
                                        .firstOrNull{it.changedToUpIgnoreConsumed()}?:continue
                                    if(dragging==id)tracker.addPosition(up.uptimeMillis,
                                        Offset(0f,dragY+up.position.y-up.previousPosition.y))
                                }
                            }
                        }
                        .pointerInput(id,busy,peek) {
                            if(!busy)detectDragGesturesAfterLongPress(onDragStart=start@{
                                if(settling!=null)return@start
                                haptics.performHapticFeedback(androidx.compose.ui.hapticfeedback.HapticFeedbackType.LongPress)
                                startY=order.indexOf(id)*peek;startScroll=scrollPosition();dragY=0f;dragging=id
                                tracker.resetTracking()
                            },onDragCancel={finishDrag(true)},onDragEnd={finishDrag(false)}){change,delta->
                                if(dragging==id) {
                                    change.consume();dragY+=delta.y
                                    tracker.addPosition(change.uptimeMillis,Offset(0f,dragY))
                                    relocate()
                                }
                            }
                        }
                        .semantics { contentDescription=card.name; customActions=listOf(
                            CustomAccessibilityAction(upLabel){if(priority>0&&!busy){reorder(original,original.toMutableList().apply{add(priority-1,removeAt(priority))});true}else false},
                            CustomAccessibilityAction(downLabel){if(priority<original.lastIndex&&!busy){reorder(original,original.toMutableList().apply{add(priority+1,removeAt(priority))});true}else false}) }
                        .clip(RoundedCornerShape(18.dp))
                        .clickable(interactionSource=remember { androidx.compose.foundation.interaction.MutableInteractionSource() },
                            indication=null,enabled=!busy&&dragging==null&&settling==null&&!stretching){select(id)}
                        .onPlaced{places.cards[id]=it}
                        .drawWithContent {
                            if(id!=dragging&&id!=settling)drawContent()
                            else{heldLayer.record{this@drawWithContent.drawContent()};drawLayer(heldLayer)}
                        }) {
                        WalletCardView(card,cache,cardModifier(card),glow=cardGlow(card))
                    }
                }
            }
        }
    }
}

/**
 * Where the stack and its cards were last placed, and the motion of each card's slot. Plain fields: placed
 * coordinates always tell where a card is now, and a drawing that reads them follows the motion with [follow].
 */
private class WalletStackPlaces {
    var list:LayoutCoordinates?=null
    val cards=HashMap<Long,LayoutCoordinates>()
    val slots=HashMap<Long,State<Float>>()
    val opens=HashMap<Long,State<Float>>()
    /** Reads the card's slot motion, so the drawing or effect that calls this runs again whenever the card moves. */
    fun follow(id:Long?):Float=id?.let{(slots[it]?.value?:0f)+(opens[it]?.value?:0f)}?:0f
}

private val FillAlpha=ColorMatrixColorFilter(floatArrayOf(
    1f,0f,0f,0f,0f, 0f,1f,0f,0f,0f, 0f,0f,1f,0f,0f, 0f,0f,0f,0f,255f))

/** The effects made so far, by radius in half pixels; only the main thread draws the cards, so no lock. */
private val cardBlurs=HashMap<Int,androidx.compose.ui.graphics.RenderEffect>()

/**
 * Blurs a moving card by [radius] pixels without letting the page show through it. A blur mixes the transparent
 * pixels around the face's rounded corners and edges into the face, so on its own it leaves them half see-through.
 * The colour matrix then sets every pixel opaque again; it works on unpremultiplied colours, so those pixels keep
 * the face's own colour. The card's outline clips after the effect and cuts the corners back to shape.
 *
 * The radius is rounded to half a pixel and each effect is made once: every moving card asks for one on every frame.
 */
private fun opaqueCardBlur(radius:Float):androidx.compose.ui.graphics.RenderEffect {
    val halves=(radius*2f).roundToInt()
    return cardBlurs.getOrPut(halves) {
        val rounded=halves/2f
        RenderEffect.createChainEffect(RenderEffect.createColorFilterEffect(FillAlpha),
            RenderEffect.createBlurEffect(rounded,rounded,Shader.TileMode.CLAMP)).asComposeRenderEffect()
    }
}
