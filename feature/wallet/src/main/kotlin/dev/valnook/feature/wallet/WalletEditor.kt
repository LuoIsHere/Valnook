package dev.valnook.feature.wallet

import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Matrix
import android.view.WindowManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.snap
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogWindowProvider
import androidx.core.net.toUri
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.valnook.designsystem.*
import dev.valnook.domain.model.*
import dev.valnook.domain.repository.WalletPrivateContent
import dev.valnook.domain.repository.walletCvvValid
import kotlinx.coroutines.*

@Composable internal fun WalletEditor(vm: WalletViewModel, cache: WalletImageCache, value: WalletDraft) {
    val busy by vm.busy.collectAsStateWithLifecycle()
    val error by vm.operationFailed.collectAsStateWithLifecycle()
    val snapshot by vm.snapshot.collectAsStateWithLifecycle()
    val cards by vm.cards.collectAsStateWithLifecycle()
    val failure by vm.failure.collectAsStateWithLifecycle()
    var pickingParent by rememberSaveable { mutableStateOf(false) }
    var pickingSub by rememberSaveable { mutableStateOf(false) }
    var pickingFace by rememberSaveable { mutableStateOf(false) }
    var uri by rememberSaveable { mutableStateOf<String?>(null) }

    val canEditBack = value.id == null && vm.privateRepository != null
    val backController = rememberAddCardBackController(vm, canEditBack)
    val context = LocalContext.current
    val authenticator = LocalWalletAuthenticator.current
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { selected ->
        if (selected != null) {
            runCatching { context.contentResolver.takePersistableUriPermission(selected, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
            uri = selected.toString()
        }
    }
    val maximumHeight = with(LocalDensity.current) { LocalWindowInfo.current.containerSize.height.toDp() } * .85f
    val requestCancel = {
        if (!busy && uri == null) {
            if (backController.hasBackDraft) backController.showDiscard = true else vm.draft.value = null
        }
    }

    AnimatedGlassDialog(true, requestCancel) {
        ApplyDialogSecureFlag(backController.showingBack || backController.hasBackDraft)
        WalletEditorCard(
            vm = vm,
            value = value,
            cache = cache,
            snapshot = snapshot,
            cards = cards.orEmpty(),
            busy = busy,
            error = error,
            failure = failure,
            canEditBack = canEditBack,
            backController = backController,
            authenticator = authenticator,
            maximumHeight = maximumHeight,
            requestCancel = requestCancel,
            onPickPhoto = {
                picker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
            },
            onPickFace = { pickingFace = true },
            onPickParent = { pickingParent = true },
            onPickSub = { pickingSub = true },
        )
    }

    WalletEditorDialogs(
        vm = vm, value = value, snapshot = snapshot, cache = cache,
        pickingParent = pickingParent, onCloseParent = { pickingParent = false },
        pickingSub = pickingSub, onCloseSub = { pickingSub = false },
        pickingFace = pickingFace, onCloseFace = { pickingFace = false },
        controller = backController,
    )
    uri?.let { selected ->
        WalletCrop(
            selected,
            { image -> vm.draft.value = vm.draft.value?.copy(imageKey = image.key, image = image, faceStyle = null) },
        ) {
            runCatching { context.contentResolver.releasePersistableUriPermission(selected.toUri(), Intent.FLAG_GRANT_READ_URI_PERMISSION) }
            uri = null
        }
    }
}

@Composable
private fun WalletEditorCard(
    vm: WalletViewModel,
    value: WalletDraft,
    cache: WalletImageCache,
    snapshot: AssetSnapshot?,
    cards: List<WalletCard>,
    busy: Boolean,
    error: Boolean,
    failure: ErrorCode?,
    canEditBack: Boolean,
    backController: AddCardBackController,
    authenticator: dev.valnook.domain.repository.WalletAuthenticator?,
    maximumHeight: androidx.compose.ui.unit.Dp,
    requestCancel: () -> Unit,
    onPickPhoto: () -> Unit,
    onPickFace: () -> Unit,
    onPickParent: () -> Unit,
    onPickSub: () -> Unit,
) {
    val keyboard = LocalSoftwareKeyboardController.current
    val focus = LocalFocusManager.current
    val nameValid = runCatching { WalletRules.name(value.name) }.isSuccess
    val backValid = !backController.tooLong &&
        walletCvvValid(backController.backDraft.cvv1) && walletCvvValid(backController.backDraft.cvv2)
    DialogCard(
        modifier = Modifier.heightIn(max = maximumHeight),
        title = {
            WalletEditorTitle(
                isAdd = value.id == null,
                showingBack = backController.showingBack,
                showPalette = canEditBack && backController.showingBack && backController.hasScreenLock,
                enabled = !busy,
                onTogglePalette = {
                    focus.clearFocus(); keyboard?.hide()
                    backController.showPalette = !backController.showPalette
                },
            )
        },
        buttons = {
            TextButton(requestCancel, enabled = !busy) { Text(stringResource(R.string.wallet_cancel)) }
            PrimaryButton(
                onClick = {
                    focus.clearFocus(); keyboard?.hide()
                    vm.save(
                        backDraft = if (canEditBack) backController.backDraft else null,
                        authenticator = authenticator,
                        onPrivateNotice = { backController.notice = it },
                        onSavedWithBack = { backController.reset() },
                    )
                },
                enabled = !busy && nameValid && backValid,
                modifier = Modifier.testTag("wallet-save"),
            ) { Text(if (busy) stringResource(R.string.wallet_saving) else stringResource(R.string.wallet_save)) }
        },
    ) {
        Column(
            Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            WalletEditorCardPreview(
                value = value, cache = cache, canEditBack = canEditBack, controller = backController, enabled = !busy,
                onFlipRequest = { focus.clearFocus(); keyboard?.hide(); backController.requestFlip() },
            )
            if (backController.showingBack) {
                WalletEditorBackBody(backController, !busy, nameValid)
            } else {
                WalletEditorFrontBody(
                    vm = vm, value = value, snapshot = snapshot, cards = cards, busy = busy,
                    onPickPhoto = { focus.clearFocus(); keyboard?.hide(); onPickPhoto() },
                    onPickFace = { focus.clearFocus(); keyboard?.hide(); onPickFace() },
                    onPickParent = onPickParent, onPickSub = onPickSub,
                )
            }
            if (error) HintMessage(
                when (failure) {
                    ErrorCode.WALLET_FACE_LIBRARY_FULL -> faceErrorText(failure)
                    ErrorCode.WALLET_CARD_LIMIT -> stringResource(R.string.wallet_card_limit_reached, WalletRules.MAX_CARDS)
                    else -> stringResource(R.string.wallet_could_not_save_your_draft)
                },
                isError = true,
            )
        }
    }
}

@Stable
private class AddCardBackController(
    private val privateRepo: dev.valnook.domain.repository.WalletPrivateRepository?,
    private val scope: CoroutineScope,
    private val reduced: Boolean,
) {
    // Ephemeral in-memory only; never put into rememberSaveable or logs.
    var backDraft by mutableStateOf(WalletPrivateContent())
    var showingBack by mutableStateOf(false)
    var showPalette by mutableStateOf(false)
    var tooLong by mutableStateOf(false)
    var showWarning by mutableStateOf(false)
    var showDiscard by mutableStateOf(false)
    var notice by mutableStateOf<WalletPrivateNotice?>(null)
    var tipDismissed by mutableStateOf(true)
    var hasScreenLock by mutableStateOf(true)
    val angle = Animatable(0f)
    val hasBackDraft: Boolean get() = backDraft != WalletPrivateContent()

    suspend fun loadPrefs() {
        val repo = privateRepo ?: return
        tipDismissed = runCatching { repo.addCardBackTipDismissed() }.getOrDefault(true)
        hasScreenLock = runCatching { repo.hasScreenLock() }.getOrDefault(true)
    }

    fun dismissTip() {
        if (tipDismissed) return
        tipDismissed = true
        val repo = privateRepo ?: return
        scope.launch { runCatching { repo.dismissAddCardBackTip() } }
    }

    fun requestFlip() {
        val repo = privateRepo ?: return
        dismissTip()
        if (showingBack) {
            flipTo(false)
            return
        }
        scope.launch {
            hasScreenLock = runCatching { repo.hasScreenLock() }.getOrDefault(true)
            val dismissed = runCatching { repo.warningDismissed() }.getOrDefault(false)
            if (dismissed) flipTo(true) else showWarning = true
        }
    }

    fun confirmWarning(dontShowAgain: Boolean) {
        showWarning = false
        val repo = privateRepo ?: return
        scope.launch {
            if (dontShowAgain) runCatching { repo.dismissWarning() }
            flipTo(true)
        }
    }

    fun reset() {
        backDraft = WalletPrivateContent()
        showingBack = false
        showPalette = false
        tooLong = false
        showWarning = false
        showDiscard = false
        scope.launch(start = CoroutineStart.UNDISPATCHED) { angle.snapTo(0f) }
    }

    private fun flipTo(back: Boolean) {
        showingBack = back
        if (!back) showPalette = false
        scope.launch {
            val target = if (back) 180f else 0f
            if (reduced) angle.snapTo(target) else angle.animateTo(target, WalletMotion.flip())
        }
    }
}

@Composable
private fun rememberAddCardBackController(vm: WalletViewModel, enabled: Boolean): AddCardBackController {
    val scope = rememberCoroutineScope()
    val reduced = rememberReducedMotion()
    val controller = remember(vm.sessionId, enabled) {
        AddCardBackController(if (enabled) vm.privateRepository else null, scope, reduced)
    }
    LaunchedEffect(controller, enabled) { if (enabled) controller.loadPrefs() }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    DisposableEffect(controller, lifecycle, enabled) {
        val observer = LifecycleEventObserver { _, event ->
            if (enabled && event == Lifecycle.Event.ON_STOP) controller.reset()
        }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }
    return controller
}

@Composable
private fun ApplyDialogSecureFlag(secure: Boolean) {
    val view = LocalView.current
    DisposableEffect(view, secure) {
        val window = (view.parent as? DialogWindowProvider)?.window
        val already = window?.attributes?.flags?.and(WindowManager.LayoutParams.FLAG_SECURE) != 0
        if (secure) window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        onDispose { if (secure && !already) window?.clearFlags(WindowManager.LayoutParams.FLAG_SECURE) }
    }
}

@Composable
private fun WalletEditorTitle(
    isAdd: Boolean,
    showingBack: Boolean,
    showPalette: Boolean,
    enabled: Boolean,
    onTogglePalette: () -> Unit,
) {
    val paletteDesc = stringResource(R.string.wallet_card_back_colors)
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(
            stringResource(
                when {
                    showingBack -> R.string.wallet_private_card_details_2
                    isAdd -> R.string.wallet_add_card
                    else -> R.string.wallet_edit_card
                },
            ),
            Modifier.weight(1f),
        )
        if (showPalette) {
            IconButton(
                onTogglePalette,
                Modifier.testTag("wallet-add-palette").semantics { contentDescription = paletteDesc },
                enabled = enabled,
            ) { WalletPaletteIcon() }
        }
    }
}

@Composable
private fun WalletEditorCardPreview(
    value: WalletDraft,
    cache: WalletImageCache,
    canEditBack: Boolean,
    controller: AddCardBackController,
    enabled: Boolean,
    onFlipRequest: () -> Unit,
) {
    val density = LocalDensity.current.density
    val frontUp by remember(controller) { derivedStateOf { controller.angle.value < 90f } }
    Box(Modifier.fillMaxWidth()) {
        Box(
            Modifier.fillMaxWidth().aspectRatio(WalletRules.ASPECT).graphicsLayer {
                rotationY = controller.angle.value
                cameraDistance = 14f * density
            },
        ) {
            if (frontUp || !canEditBack) {
                WalletCardView(
                    WalletCard(
                        value.id ?: 0, value.name, value.imageKey, value.boundCashId,
                        0, 0, 0, 0, faceStyle = value.faceStyle, boundAccountId = value.boundAccountId,
                    ),
                    cache, preview = value.image,
                )
            } else {
                Box(Modifier.fillMaxSize().clip(RoundedCornerShape(18.dp)).graphicsLayer { rotationY = 180f }) {
                    if (!controller.hasScreenLock) WalletLockedBack(Modifier.fillMaxSize(), actionsEnabled = enabled)
                    else WalletCardBack(controller.backDraft, Modifier.fillMaxSize(), actionsEnabled = false)
                }
            }
        }
        if (canEditBack) {
            val flipLabel = walletFlipLabel(!controller.showingBack)
            IconButton(
                onClick = onFlipRequest,
                enabled = enabled,
                modifier = Modifier.align(Alignment.TopEnd).padding(8.dp).size(36.dp)
                    .clip(CircleShape).background(Color.Black.copy(alpha = 0.42f))
                    .testTag("wallet-add-flip").semantics { contentDescription = flipLabel },
            ) {
                Box { CompositionLocalProvider(LocalContentColor provides Color.White) { WalletFlipIcon(Modifier.size(18.dp)) } }
            }
            if (!controller.showingBack && !controller.tipDismissed) {
                AddCardBackTipBubble(
                    onDismiss = controller::dismissTip,
                    modifier = Modifier.align(Alignment.TopEnd).padding(top = 48.dp, end = 6.dp),
                )
            }
        }
    }
}

@Composable
private fun AddCardBackTipBubble(onDismiss: () -> Unit, modifier: Modifier = Modifier) {
    val bg = MaterialTheme.colorScheme.inverseSurface
    val fg = MaterialTheme.colorScheme.inverseOnSurface
    Column(
        modifier.clickable(onClick = onDismiss).testTag("wallet-add-back-tip"),
        horizontalAlignment = Alignment.End,
    ) {
        Canvas(Modifier.padding(end = 14.dp).size(width = 12.dp, height = 6.dp)) {
            val path = Path().apply {
                moveTo(size.width / 2f, 0f)
                lineTo(size.width, size.height)
                lineTo(0f, size.height)
                close()
            }
            drawPath(path, bg)
        }
        Surface(shape = RoundedCornerShape(10.dp), color = bg, shadowElevation = 4.dp) {
            Text(
                stringResource(R.string.wallet_add_card_back_tip),
                Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                style = MaterialTheme.typography.labelMedium,
                color = fg,
            )
        }
    }
}

@Composable
private fun WalletEditorBackBody(controller: AddCardBackController, enabled: Boolean, nameValid: Boolean) {
    if (!controller.hasScreenLock) {
        Text(
            stringResource(R.string.wallet_private_needs_screen_lock),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        return
    }
    if (controller.showPalette) {
        PrivatePalette(controller.backDraft, { controller.backDraft = it }, enabled)
    }
    WalletPrivateBackFields(
        value = controller.backDraft,
        enabled = enabled,
        tooLong = controller.tooLong,
        onTooLong = { controller.tooLong = it },
        onChange = { controller.backDraft = it },
    )
    if (!nameValid) {
        HintMessage(stringResource(R.string.wallet_back_needs_card_name), isError = true)
    }
}

@Composable
private fun WalletEditorFrontBody(
    vm: WalletViewModel,
    value: WalletDraft,
    snapshot: AssetSnapshot?,
    cards: List<WalletCard>,
    busy: Boolean,
    onPickPhoto: () -> Unit,
    onPickFace: () -> Unit,
    onPickParent: () -> Unit,
    onPickSub: () -> Unit,
) {
    ValnookTextField(
        value.name, { vm.draft.value = value.copy(name = it) },
        label = stringResource(R.string.wallet_card_name), enabled = !busy,
        supporting = stringResource(R.string.wallet_1_40_characters_only_shown), tag = "wallet-name",
    )
    FlowRow {
        TextButton(onPickPhoto, enabled = !busy, modifier = Modifier.testTag("wallet-photo")) {
            Text(stringResource(R.string.wallet_choose_image))
        }
        TextButton(onPickFace, enabled = !busy, modifier = Modifier.testTag("wallet-face-library-pick")) {
            Text(stringResource(R.string.wallet_from_card_faces))
        }
        if (value.imageKey != null || value.image != null) {
            TextButton({ vm.draft.value = value.copy(imageKey = null, image = null) }, enabled = !busy) {
                Text(stringResource(R.string.wallet_remove_image))
            }
        }
    }
    WalletFacePicker(value.faceStyle, !busy, value.imageKey != null || value.image != null) { style ->
        vm.draft.value = value.copy(faceStyle = style, imageKey = null, image = null)
    }
    Text(
        stringResource(R.string.wallet_use_blank_redacted_card_face),
        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    val boundParent = snapshot?.accounts?.firstOrNull { it.id == value.boundAccountId }
    val boundCash = snapshot?.cash?.firstOrNull { it.id == value.boundCashId }
    val boundCashParent = snapshot?.accounts?.firstOrNull { it.id == boundCash?.account_id }
    val hasAnySub = snapshot?.cash.orEmpty().isNotEmpty()
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        SecondaryButton(onPickParent, Modifier.testTag("wallet-bind-account"), enabled = !busy, size = ButtonSize.COMPACT) {
            Text(boundParent?.name ?: stringResource(R.string.wallet_bind_main_account))
        }
        SecondaryButton(
            onPickSub, Modifier.testTag("wallet-bind-subaccount"),
            enabled = !busy && hasAnySub, size = ButtonSize.COMPACT,
        ) {
            Text(
                if (boundCash == null) stringResource(R.string.wallet_bind_sub_account)
                else "${boundCashParent?.name} · ${boundCash.name} · ${boundCash.currency.code}",
            )
        }
    }
    if (!hasAnySub && boundCash == null) {
        Text(
            stringResource(R.string.wallet_no_subaccounts_to_link),
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
    if (value.boundAccountId != null && cards.any { it.id != value.id && it.boundAccountId == value.boundAccountId }) {
        Text(
            stringResource(R.string.wallet_shared_main_account_hint),
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    } else if (value.boundCashId != null && cards.any { it.id != value.id && it.boundCashAccountId == value.boundCashId }) {
        Text(
            stringResource(R.string.wallet_these_cards_show_all_records),
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun WalletEditorDialogs(
    vm: WalletViewModel,
    value: WalletDraft,
    snapshot: AssetSnapshot?,
    cache: WalletImageCache,
    pickingParent: Boolean,
    onCloseParent: () -> Unit,
    pickingSub: Boolean,
    onCloseSub: () -> Unit,
    pickingFace: Boolean,
    onCloseFace: () -> Unit,
    controller: AddCardBackController,
) {
    if (pickingParent) {
        AnimatedGlassDialog(true, onCloseParent) {
            DialogCard(stringResource(R.string.wallet_choose_main_account), Modifier.heightIn(max = 480.dp)) {
                Column(Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState())) {
                    TextButton({ vm.draft.value = value.copy(boundAccountId = null); onCloseParent() }) {
                        Text(stringResource(R.string.wallet_no_linked_account_2))
                    }
                    snapshot?.accounts?.forEach { parent ->
                        TextButton(
                            { vm.draft.value = value.copy(boundAccountId = parent.id, boundCashId = null); onCloseParent() },
                            Modifier.fillMaxWidth(),
                        ) { Text(parent.name) }
                    }
                }
            }
        }
    }
    if (pickingSub) {
        AnimatedGlassDialog(true, onCloseSub) {
            DialogCard(stringResource(R.string.wallet_choose_sub_account), Modifier.heightIn(max = 480.dp)) {
                Column(Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState())) {
                    TextButton({ vm.draft.value = value.copy(boundCashId = null); onCloseSub() }) {
                        Text(stringResource(R.string.wallet_no_linked_account_2))
                    }
                    snapshot?.accounts?.forEach { parent ->
                        val accounts = snapshot.cash.filter { it.account_id == parent.id }
                        if (accounts.isNotEmpty()) Text(parent.name, Modifier.padding(top = 12.dp), style = MaterialTheme.typography.titleSmall)
                        accounts.forEach { account ->
                            TextButton(
                                { vm.draft.value = value.copy(boundCashId = account.id, boundAccountId = null); onCloseSub() },
                                Modifier.fillMaxWidth(),
                            ) {
                                val kind = if (account.creditProfile != null) R.string.wallet_credit else R.string.wallet_savings
                                Text("${account.name} · ${account.currency.code} · ${stringResource(kind)}")
                            }
                        }
                    }
                }
            }
        }
    }
    if (pickingFace) {
        val faces by remember(vm) { vm.repository.observeFaces() }.collectAsStateWithLifecycle(null)
        WalletFacePickerDialog(
            faces, cache, value.image?.key ?: value.imageKey,
            { face -> vm.draft.value = vm.draft.value?.copy(imageKey = face.key, image = null, faceStyle = null); onCloseFace() },
            onCloseFace,
        )
    }
    if (controller.showWarning) {
        WalletPrivateWarningDialog({ controller.showWarning = false }, controller::confirmWarning)
    }
    if (controller.showDiscard) {
        AnimatedGlassDialog(true, { controller.showDiscard = false }, properties = PrivateDialogProperties) {
            DialogCard(stringResource(R.string.wallet_discard_unsaved_changes), buttons = {
                TextButton({ controller.showDiscard = false }) { Text(stringResource(R.string.wallet_keep_editing)) }
                TextButton({ controller.reset(); vm.draft.value = null }, Modifier.testTag("wallet-private-discard")) {
                    Text(stringResource(R.string.wallet_discard))
                }
            }) {}
        }
    }
    controller.notice?.let { shown -> WalletPrivateNoticeDialog(shown, { controller.notice = null }) }
}

@Composable internal fun WalletCrop(uri:String,onImage:(WalletImage)->Unit,onClose:()->Unit) {
    val context=LocalContext.current;val scope=rememberCoroutineScope()
    var source by remember(uri){mutableStateOf<Bitmap?>(null)}
    var failed by remember { mutableStateOf(false) };var busy by remember { mutableStateOf(false) }
    var zoom by rememberSaveable{mutableFloatStateOf(1f)}
    var x by rememberSaveable{mutableFloatStateOf(0f)};var y by rememberSaveable{mutableFloatStateOf(0f)}
    // Store the image on the main thread: the effect may resume wherever the decode finished.
    LaunchedEffect(uri){try{val bitmap=withContext(Dispatchers.IO){WalletImageCodec.read(context,uri.toUri())}
        withContext(Dispatchers.Main.immediate){source=bitmap}}
        catch(c:CancellationException){throw c}catch(_:Exception){failed=true}}
    AnimatedGlassDialog(true,{if(!busy)onClose()}) {
        val bitmap=source
        DialogCard(stringResource(R.string.wallet_adjust_card_face),buttons={
            TextButton(onClose,enabled=!busy){Text(stringResource(R.string.wallet_cancel))}
            PrimaryButton({scope.launch{busy=true;failed=false;try{val image=withContext(Dispatchers.Default){WalletImageCodec.encode(requireNotNull(bitmap),zoom,x,y)};onImage(image);onClose()}
                catch(c:CancellationException){throw c}catch(_:Exception){failed=true}finally{busy=false}}},enabled=bitmap!=null&&!busy,modifier=Modifier.testTag("wallet-crop-confirm")){Text(stringResource(R.string.wallet_use_image))}
        }) {
            if(bitmap!=null) {
                Canvas(Modifier.fillMaxWidth().aspectRatio(WalletRules.ASPECT).clip(RoundedCornerShape(18.dp))
                    .testTag("wallet-crop").pointerInput(busy){detectTransformGestures{_,pan,scale,_->if(!busy){
                    zoom=(zoom*scale).coerceIn(1f,6f);x=(x+pan.x).coerceIn(-2000f,2000f);y=(y+pan.y).coerceIn(-2000f,2000f)
                }}}) {
                    val cover = maxOf(size.width / bitmap.width, size.height / bitmap.height) * zoom
                    val m = Matrix().apply {
                        postTranslate(-bitmap.width / 2f, -bitmap.height / 2f)
                        postScale(cover, cover)
                        postTranslate(size.width / 2f + x, size.height / 2f + y)
                    }
                    drawIntoCanvas { it.nativeCanvas.drawBitmap(bitmap, m, null) }
                }
                Text(
                    stringResource(R.string.wallet_move_pinch_crop_fixed_card),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                TextButton(
                    {
                        val rotated = Bitmap.createBitmap(
                            bitmap, 0, 0, bitmap.width, bitmap.height, Matrix().apply { postRotate(90f) }, true,
                        )
                        source = rotated; zoom = 1f; x = 0f; y = 0f
                    },
                    enabled = !busy,
                ) { Text(stringResource(R.string.wallet_rotate_90)) }
            } else if(failed) Text(stringResource(R.string.wallet_unable_process_image_use_static),color=MaterialTheme.colorScheme.error)
            else CircularProgressIndicator(Modifier.size(24.dp))
        }
    }
}
