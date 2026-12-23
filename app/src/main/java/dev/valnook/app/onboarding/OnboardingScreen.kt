package dev.valnook.app.onboarding

import androidx.activity.compose.BackHandler
import androidx.compose.animation.*
import androidx.compose.animation.core.*
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.withLink
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import dev.valnook.app.R
import dev.valnook.designsystem.*
import dev.valnook.domain.model.AppLanguage
import dev.valnook.domain.model.Currency
import dev.valnook.domain.repository.SettingsRepository
import dev.valnook.domain.repository.SettingsWriter
import dev.valnook.feature.settings.*

@Composable
fun OnboardingGate(settings: SettingsRepository, writer: SettingsWriter, storage: OnboardingStorage,
    fxSync: dev.valnook.domain.fx.FxRateSync = dev.valnook.domain.fx.UnavailableFxRateSync,
    onComplete: () -> Unit = {}, content: @Composable () -> Unit) {
    // The caller keys this composition by session, so data deletion cannot retain a completed gate.
    val owner = remember { object : ViewModelStoreOwner { override val viewModelStore = ViewModelStore() } }
    DisposableEffect(owner) { onDispose { owner.viewModelStore.clear() } }
    val vm = viewModel(viewModelStoreOwner = owner) { OnboardingViewModel(storage, settings, writer, fxSync, onComplete) }
    OnboardingFlow(vm, content)
}

@Composable
internal fun OnboardingFlow(vm: OnboardingViewModel, content: @Composable () -> Unit) {
    val state by vm.state.collectAsStateWithLifecycle()
    if (!state.loaded) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            if (state.loadFailed) Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Text(stringResource(R.string.onboarding_save_error))
                TextButton({ vm.reload() }) { Text(stringResource(R.string.onboarding_retry)) }
            } else CircularProgressIndicator()
        }
        return
    }
    var privacy by rememberSaveable { mutableStateOf(false) }
    var timeZonePicker by rememberSaveable { mutableStateOf(false) }
    var timeZoneRegion by rememberSaveable { mutableStateOf<String?>(null) }
    var timeZoneTitle by remember { mutableStateOf<String?>(null) }
    val backLabel = stringResource(R.string.onboarding_back)
    BackHandler(privacy || timeZonePicker || state.draft.step == OnboardingStep.FINANCE) {
        when {
            privacy -> privacy = false
            timeZonePicker && timeZoneRegion != null -> timeZoneRegion = null
            timeZonePicker -> timeZonePicker = false
            else -> if (!state.busy) vm.back()
        }
    }
    if (privacy) {
        OnboardingGlassScaffold(
            title = stringResource(dev.valnook.feature.settings.R.string.settings_privacy_policy),
            backLabel = backLabel,
            onBack = { privacy = false },
            pageKey = "privacy",
        ) {
            PrivacyPolicyScreen()
        }
        return
    }
    if (timeZonePicker) {
        OnboardingGlassScaffold(
            title = timeZoneTitle ?: stringResource(dev.valnook.feature.settings.R.string.settings_ledger_time_zone),
            backLabel = backLabel,
            onBack = {
                if (timeZoneRegion != null) timeZoneRegion = null else timeZonePicker = false
            },
            pageKey = "tz-${timeZoneRegion.orEmpty()}",
        ) {
            dev.valnook.feature.settings.LedgerTimeZonePicker(
                selectedZoneId = state.draft.ledgerTimeZone.ifBlank {
                    dev.valnook.feature.settings.currentDeviceTimeZoneId()
                },
                onSelect = { chosen ->
                    vm.ledgerTimeZone(chosen)
                    timeZoneRegion = null
                    timeZonePicker = false
                },
                confirmChange = false,
                hostInGlassPage = true,
                onBack = {
                    timeZoneRegion = null
                    timeZonePicker = false
                },
                busy = state.busy,
                activeRegionCode = timeZoneRegion,
                onActiveRegionChange = { timeZoneRegion = it },
                onTitleChange = { timeZoneTitle = it },
            )
        }
        return
    }
    AnimatedContent(state.draft.step, modifier = Modifier.fillMaxSize(), transitionSpec = {
        val direction = if (targetState == OnboardingStep.WELCOME) 1 else -1
        (slideInHorizontally(tween(260)) { -direction * it } + fadeIn(tween(180))) togetherWith
            (slideOutHorizontally(tween(260)) { direction * it } + fadeOut(tween(160)))
    }, label = "onboarding-step") { step ->
        when (step) {
            OnboardingStep.COMPLETE, OnboardingStep.LEGACY -> content()
            OnboardingStep.WELCOME -> WelcomeScreen(state, vm, { privacy = true }, { timeZonePicker = true })
            OnboardingStep.FINANCE -> FinanceScreen(state, vm)
            OnboardingStep.READY -> ReadyScreen(state, vm::complete)
        }
    }
}

@Composable
private fun ReadyScreen(state: OnboardingState, onStart: () -> Unit) {
    val color = MaterialTheme.colorScheme.onSurface
    BoxWithConstraints(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing)) {
        val pageHeight = maxHeight
        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).heightIn(min = pageHeight)
            .padding(Space.xl), verticalArrangement = Arrangement.SpaceBetween,
            horizontalAlignment = Alignment.CenterHorizontally) {
            Column(Modifier.padding(top = (pageHeight * .16f).coerceAtMost(120.dp)),
                verticalArrangement = Arrangement.spacedBy(Space.lg), horizontalAlignment = Alignment.CenterHorizontally) {
                dev.valnook.designsystem.FaIcon(dev.valnook.designsystem.FaIcons.check, null, Modifier.size(76.dp), color)
                Text(stringResource(R.string.onboarding_ready), style = MaterialTheme.typography.headlineSmall)
                Text(stringResource(R.string.onboarding_demo_hint), style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = androidx.compose.ui.text.style.TextAlign.Center)
            }
            Column {
                state.error?.let { Text(stringResource(R.string.onboarding_save_error), color = MaterialTheme.colorScheme.error) }
                PrimaryButton(onStart, Modifier.fillMaxWidth().testTag("onboarding-enter"),
                    enabled = !state.busy) {
                    Text(stringResource(R.string.onboarding_start))
                }
            }
        }
    }
}

@Composable
private fun WelcomeScreen(state: OnboardingState, vm: OnboardingViewModel, onPrivacy: () -> Unit, onTimeZone: () -> Unit) {
    var languagePicker by rememberSaveable { mutableStateOf(false) }
    var started by rememberSaveable { mutableStateOf(state.draft.introSeen) }
    LaunchedEffect(Unit) { started = true; vm.introSeen() }
    BoxWithConstraints(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing).imePadding()) {
        val pageHeight = maxHeight
        val logoOffset by animateDpAsState(if (started) 0.dp else pageHeight / 2 - 110.dp,
            tween(900, easing = FastOutSlowInEasing), label = "welcome-logo")
        val nameAlpha by animateFloatAsState(if (started) 1f else 0f, tween(320, delayMillis = 550), label = "welcome-name")
        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).heightIn(min = pageHeight)
            .padding(horizontal = Space.xl, vertical = Space.md), verticalArrangement = Arrangement.SpaceBetween) {
            Box(Modifier.fillMaxWidth().height((pageHeight * .5f).coerceAtLeast(240.dp)), contentAlignment = Alignment.TopCenter) {
                Image(painterResource(R.drawable.ic_launcher_foreground), contentDescription = null,
                    modifier = Modifier.size(220.dp).offset { IntOffset(0, logoOffset.roundToPx()) }.testTag("onboarding-logo"))
                Text("Valnook", Modifier.padding(top = 196.dp).graphicsLayer { alpha = nameAlpha },
                    style = MaterialTheme.typography.headlineMedium)
            }
            Column(verticalArrangement = Arrangement.spacedBy(Space.md)) {
                SelectorField(stringResource(dev.valnook.feature.settings.R.string.settings_language),
                    languageLabel(state.language), { languagePicker = true }, !state.busy, glass = true)
                val tzLocale = androidx.compose.ui.platform.LocalConfiguration.current.locales[0]
                val tzSummary = dev.valnook.feature.settings.formatTimeZoneSummary(state.draft.ledgerTimeZone, tzLocale)
                Column(verticalArrangement = Arrangement.spacedBy(Space.xs)) {
                    Box(Modifier.testTag("onboarding-time-zone")) {
                        SelectorField(stringResource(dev.valnook.feature.settings.R.string.settings_ledger_time_zone),
                            tzSummary, onTimeZone, !state.busy, glass = true)
                    }
                    Text(stringResource(dev.valnook.feature.settings.R.string.onboarding_tz_hint),
                        Modifier.padding(horizontal = Space.xs),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                state.error?.let { Text(stringResource(R.string.onboarding_save_error), color = MaterialTheme.colorScheme.error) }
                PrimaryButton(vm::start, Modifier.fillMaxWidth().testTag("onboarding-start"),
                    enabled = state.draft.accepted && !state.busy) {
                    Text(stringResource(R.string.onboarding_start))
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    val consentLabel = stringResource(R.string.onboarding_agree) +
                        stringResource(dev.valnook.feature.settings.R.string.settings_privacy_policy)
                    Checkbox(state.draft.accepted, vm::accept, enabled = !state.busy,
                        modifier = Modifier.testTag("onboarding-consent").semantics { contentDescription = consentLabel })
                    Text(buildAnnotatedString {
                        append(stringResource(R.string.onboarding_agree))
                        withLink(LinkAnnotation.Clickable("privacy", TextLinkStyles(SpanStyle(
                            color = MaterialTheme.colorScheme.primary, textDecoration = TextDecoration.Underline))) {
                            onPrivacy()
                        }) { append(stringResource(dev.valnook.feature.settings.R.string.settings_privacy_policy)) }
                    }, Modifier.weight(1f).testTag("onboarding-privacy"), style = MaterialTheme.typography.bodyMedium)
                }
            }
        }
    }
    GlassChoiceDialog(languagePicker, stringResource(dev.valnook.feature.settings.R.string.settings_language),
        AppLanguage.entries, state.language, { languageLabel(it) }, onSelect = {
            languagePicker = false
            vm.language(it)
        }, onDismiss = { languagePicker = false }, tag = "onboarding-language",
        optionTag = { "onboarding-language-${it.name}" }, busy = state.busy)
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun OnboardingGlassScaffold(
    title: String,
    backLabel: String,
    onBack: () -> Unit,
    pageKey: Any,
    actions: @Composable RowScope.() -> Unit = {},
    content: @Composable () -> Unit,
) {
    val backdrop = rememberGlassBackdrop()
    val scrollState = rememberTopAppBarState()
    val scrollBehavior = TopAppBarDefaults.pinnedScrollBehavior(scrollState)
    var reportedScrolled by remember(pageKey) { mutableStateOf<Boolean?>(null) }
    val reporter = remember(pageKey) { TopBarScrollReporter { reportedScrolled = it } }
    LaunchedEffect(pageKey) { scrollState.contentOffset = 0f }
    val scrolledUnder by remember(scrollState) { derivedStateOf { scrollState.contentOffset < -0.5f } }
    val toolbarBackground = animateFloatAsState(
        if (reportedScrolled ?: scrolledUnder) 1f else 0f, tween(120), label = "onboarding-toolbar-bg",
    )
    val density = LocalDensity.current
    var topBarHeightPx by remember { mutableIntStateOf(0) }
    Scaffold(
        modifier = Modifier.nestedScroll(scrollBehavior.nestedScrollConnection),
        contentWindowInsets = WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal),
        topBar = {
            GlassTopBar(backdrop = backdrop, shown = { toolbarBackground.value },
                onBarHeightPx = { topBarHeightPx = it }) { barColors ->
                TopAppBar(
                    title = { Text(title) },
                    navigationIcon = { BackButton(backLabel, onBack) },
                    actions = actions,
                    colors = barColors,
                    scrollBehavior = scrollBehavior,
                )
            }
        },
    ) { padding ->
        val topSpace = if (topBarHeightPx > 0) with(density) { topBarHeightPx.toDp() }
            else padding.calculateTopPadding()
        val bottomSpace = WindowInsets.systemBars.union(WindowInsets.displayCutout)
            .asPaddingValues().calculateBottomPadding()
        val direction = LocalLayoutDirection.current
        val viewportPadding = PaddingValues(start = padding.calculateLeftPadding(direction),
            end = padding.calculateRightPadding(direction))
        CompositionLocalProvider(
            LocalPageBottomSpace provides bottomSpace,
            LocalPageTopSpace provides topSpace,
            LocalTopBarScrollReporter provides reporter,
        ) {
            GlassPage(backdrop, Modifier.fillMaxSize()) {
                Box(Modifier.fillMaxSize().padding(viewportPadding).consumeWindowInsets(padding).imePadding()) {
                    content()
                }
            }
        }
    }
}

@Composable
private fun FinanceScreen(state: OnboardingState, vm: OnboardingViewModel) {
    var pendingBase by rememberSaveable { mutableStateOf<String?>(null) }
    val focus = LocalFocusManager.current
    // Nothing is fetched before setup finishes, so the pickers here leave rates out; they show them once in use.
    CompositionLocalProvider(LocalCurrencyPickerRates provides CurrencyPickerRates(shown = false)) {
        OnboardingGlassScaffold(
            title = stringResource(R.string.onboarding_finance),
            backLabel = stringResource(R.string.onboarding_back),
            onBack = { if (!state.busy) vm.back() },
            pageKey = "finance",
            actions = {
                Text("2 / 2", Modifier.padding(end = Space.md), style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            },
        ) {
            val scrollState = rememberScrollState()
            SyncTopBarScrolled(scrollState)
            Column(Modifier.fillMaxSize()) {
                Column(Modifier.weight(1f).verticalScroll(scrollState)
                    .padding(start = Space.xl, top = LocalPageTopSpace.current + Space.md,
                        end = Space.xl, bottom = Space.md),
                    verticalArrangement = Arrangement.spacedBy(Space.md)) {
                    Text(stringResource(R.string.onboarding_finance_hint), style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                    // Same card as the switch on the rates page in Settings.
                    GlassCard {
                        SwitchRow(stringResource(dev.valnook.feature.settings.R.string.settings_fx_auto), state.draft.autoFx,
                            vm::autoFx, Modifier.testTag("onboarding-fx-auto"), enabled = !state.busy,
                            summary = stringResource(dev.valnook.feature.settings.R.string.settings_fx_auto_summary))
                    }
                    Text(stringResource(if (state.draft.autoFx) R.string.onboarding_fx_auto_hint else R.string.onboarding_fx_auto_later_hint),
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.testTag("onboarding-fx-auto-hint"))
                    // With automatic rates only the base is chosen here; the rate rows are fetched after finishing.
                    FxRateEditor(state.draft.base, if (state.draft.autoFx) emptyList() else state.draft.rates, state.busy, onBase = {
                        if (it != state.draft.base) {
                            if (state.draft.rates.isNotEmpty() && !state.draft.autoFx) pendingBase = it.code else vm.base(it)
                        }
                    }, onAdd = vm::addRate, onUpdate = vm::updateRate, onRemove = vm::removeRate,
                        readOnly = state.draft.autoFx, showDefaultHint = !state.draft.autoFx,
                        noBaseHint = stringResource(R.string.onboarding_no_base))
                    state.error?.let {
                        Text(settingsErrorMessage(it), color = MaterialTheme.colorScheme.error, modifier = Modifier.testTag("onboarding-error"))
                    }
                }
                PrimaryButton({ focus.clearFocus(); vm.finish() },
                    Modifier.fillMaxWidth().padding(start = Space.xl, top = Space.md, end = Space.xl,
                        bottom = Space.md + LocalPageBottomSpace.current).testTag("onboarding-finish"),
                    enabled = state.draft.base != null && !state.busy) {
                    Text(stringResource(if (state.busy) R.string.onboarding_saving else R.string.onboarding_finish))
                }
            }
        }
    }
    if (state.fxNotice) dev.valnook.feature.settings.FxNetworkNoticeDialog(vm::cancelFxNotice, vm::acceptFxNotice)
    AnimatedGlassDialog(pendingBase != null, { pendingBase = null }) {
        DialogCard(stringResource(R.string.onboarding_change_base), buttons = {
            TextButton({ pendingBase = null }) { Text(stringResource(R.string.onboarding_cancel)) }
            TextButton({ pendingBase?.let { vm.base(Currency.of(it)) }; pendingBase = null }) {
                Text(stringResource(R.string.onboarding_confirm))
            }
        }) {
            Text(stringResource(R.string.onboarding_change_base_hint))
        }
    }
}
