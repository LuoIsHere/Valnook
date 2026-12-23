package dev.valnook.app.navigation
import androidx.activity.compose.LocalOnBackPressedDispatcherOwner
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalAccessibilityManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.createSavedStateHandle
import androidx.lifecycle.viewmodel.navigation3.rememberViewModelStoreNavEntryDecorator
import androidx.navigation3.runtime.*
import androidx.navigation3.ui.NavDisplay
import dev.valnook.app.BuildConfig
import dev.valnook.app.R
import dev.valnook.app.bills.BillDisplayPreferences
import dev.valnook.app.di.ActiveSession
import dev.valnook.app.di.AppSessionManager
import dev.valnook.app.di.DataMode
import dev.valnook.app.lock.LocalContentCovered
import dev.valnook.app.onboarding.OnboardingGate
import dev.valnook.app.update.AppUpdates
import dev.valnook.app.update.AutoCheckOutcome
import dev.valnook.app.update.AutoUpdateCheckEffect
import dev.valnook.app.update.AutoUpdateNotice
import dev.valnook.feature.settings.NewVersionDialog
import dev.valnook.app.update.releaseNotesPrompt
import dev.valnook.app.quick.LaunchRequests
import dev.valnook.app.quick.QuickEntryPreferences
import dev.valnook.designsystem.AccountAvatar
import dev.valnook.designsystem.AccountImageLoader
import dev.valnook.designsystem.BackButton
import dev.valnook.designsystem.FloatingNotice
import dev.valnook.designsystem.rememberGlassLimits
import dev.valnook.designsystem.GlassTopBar
import dev.valnook.designsystem.ProvideGlassTopHeader
import dev.valnook.designsystem.GlassSurface
import dev.valnook.designsystem.LocalAccountImageLoader
import dev.valnook.designsystem.LocalBillImages
import dev.valnook.designsystem.LocalCurrencyPickerRates
import dev.valnook.designsystem.LocalLedgerZone
import dev.valnook.designsystem.LocalPageBottomSpace
import dev.valnook.designsystem.LocalPageHeaderBackground
import dev.valnook.designsystem.LocalPageTitle
import dev.valnook.designsystem.LocalPageTopBarHeight
import dev.valnook.designsystem.LocalPageTopSpace
import dev.valnook.designsystem.LocalTopBarScrollReporter
import dev.valnook.designsystem.Space
import dev.valnook.designsystem.TopBarScrollReporter
import dev.valnook.designsystem.ValnookDialog
import dev.valnook.designsystem.ValnookTheme
import dev.valnook.designsystem.GlassPage
import dev.valnook.designsystem.MotionSprings
import dev.valnook.designsystem.NoticeTone
import dev.valnook.designsystem.rememberGlassBackdrop
import dev.valnook.designsystem.rememberPageHeaderBackground
import dev.valnook.designsystem.rememberReducedMotion
import dev.valnook.domain.ai.AiFeatures
import dev.valnook.domain.cloud.CloudBackupError
import dev.valnook.domain.cloud.CloudBackupRuntimeState
import dev.valnook.domain.fx.FxContext
import dev.valnook.domain.model.AppSettings
import dev.valnook.domain.model.GainLossColorScheme
import dev.valnook.domain.webadmin.WebAdminPhase
import dev.valnook.domain.webadmin.WebAdminService
import dev.valnook.feature.accounts.AccountDeletionDialog
import dev.valnook.feature.accounts.AccountOverviewSummary
import dev.valnook.feature.accounts.AccountsViewModel
import dev.valnook.feature.ai.aiSummaryText
import dev.valnook.feature.backup.billImagesSummaryText
import dev.valnook.feature.backup.cloudFailureReason
import dev.valnook.feature.bills.BillStatsPage
import dev.valnook.feature.bills.BillStatsViewModel
import dev.valnook.feature.bills.ReimbursementsViewModel
import dev.valnook.feature.bills.reimbursementSummaryText
import dev.valnook.feature.cash.LocalCreditCycles
import dev.valnook.feature.encryption.encryptionSummaryText
import dev.valnook.feature.investments.InstrumentDeletionDialog
import dev.valnook.domain.model.AppearanceSettings
import dev.valnook.feature.settings.glassStyle
import dev.valnook.feature.settings.FxToolbarState
import dev.valnook.feature.settings.NavigationToolbarState
import dev.valnook.feature.settings.SettingsHome
import dev.valnook.feature.settings.SettingsViewModel
import dev.valnook.feature.settings.UnsavedChangesDialog
import dev.valnook.feature.statistics.DistributionViewModel
import dev.valnook.feature.statistics.StatisticsScreen
import dev.valnook.feature.statistics.StatisticsViewModel
import dev.valnook.feature.wallet.*
import dev.valnook.feature.webadmin.WebAdminLockScreen
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ValnookRoot(
    sessions: AppSessionManager,
    webAdmin: WebAdminService,
    /** The device's appearance; the classic look unless the activity passes the saved one. */
    appearance: AppearanceSettings = AppearanceSettings.Classic,
    /** Saves a changed [appearance]; true once saved. */
    onAppearanceChange: suspend (AppearanceSettings) -> Boolean = { false },
    /** Bill pages asked for by a fresh start or a shortcut, each opened once. */
    launchRequests: LaunchRequests = remember { LaunchRequests() },
    /** The release notes after an update and checking for updates; without it neither is offered (tests of other parts). */
    updates: AppUpdates? = null,
    onReminderScheduleChanged: () -> Unit = {},
    calendarDayRequests: MutableStateFlow<Long?> = remember { MutableStateFlow(null) },
    onExit: () -> Unit = {}
) {
    val active by sessions.session.collectAsState()
    val cloudState by sessions.observeCloudState().collectAsStateWithLifecycle(
        CloudBackupRuntimeState())
    // Tagged with the session they belong to: after switching, the previous session's settings are kept until the
    // new ones arrive, and must not build its first frame.
    val sessionSettings by remember(active.id) {
        val id = active.id
        active.graph.settings.observeSettings().map<AppSettings, Pair<String, AppSettings>?> { id to it }
    }.collectAsStateWithLifecycle(null)
    val loadedSettings = sessionSettings?.takeIf { it.first == active.id }?.second ?: return
    val webState by webAdmin.state.collectAsStateWithLifecycle()
    val webScope = rememberCoroutineScope()
    LaunchedEffect(active.id, loadedSettings.language) {
        if (active.mode == DataMode.REAL) sessions.syncPlatformLanguage(active.id, loadedSettings.language)
    }
    key(active.id) {
        val glassLimits = rememberGlassLimits()
        ValnookTheme(redGain = loadedSettings.gainLossColors == GainLossColorScheme.RED_GAIN,
            glassStyle = appearance.glassStyle(glassLimits), pageGlow = appearance.pageGlow,
            glassTuning = appearance.glassTuning) {
            if (webState.phase == WebAdminPhase.ACTIVE) {
                WebAdminLockScreen(webState.client) {
                    webScope.launch { webAdmin.stop() }
                }
            } else Box(Modifier.fillMaxSize()) {
                // A new install records its version on finishing onboarding, so it is not taken for an update.
                OnboardingGate(active.graph.settings, active.graph.settingsWriter, sessions.onboarding,
                    active.graph.fxSync, onComplete = { updates?.preferences?.markSeen(BuildConfig.VERSION_NAME) }) {
                    // The gate's AnimatedContent passes full-screen min constraints; this Box loosens them for the banner.
                    Box(Modifier.fillMaxSize()) {
                        // Pages asked for from outside the session's navigation, such as by a notice below.
                        val pageRequests = remember(active.id) { MutableStateFlow<NavKey?>(null) }
                        SessionRoot(active, loadedSettings, sessions, webAdmin, appearance, onAppearanceChange, launchRequests,
                            pageRequests, updates, onReminderScheduleChanged, calendarDayRequests, onExit)
                        val fxNotice by remember(active.id) { active.graph.fxSync.observeNotice() }
                            .collectAsStateWithLifecycle(null)
                        val quoteNotice by remember(active.id) { active.graph.quoteSync.observeNotice() }
                            .collectAsStateWithLifecycle(null)
                        val noticeScope = rememberCoroutineScope()
                        var updateOutcome by remember(active.id) { mutableStateOf<AutoCheckOutcome?>(null) }
                        // Background failures stack under the status bar, above every page.
                        Column(Modifier.align(Alignment.TopCenter).fillMaxWidth()
                            .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal)),
                            verticalArrangement = Arrangement.spacedBy(Space.sm)) {
                            CloudFailureBanner(cloudState, sessions::consumeCloudBanner)
                            FxNoticeBanner(fxNotice, { id -> noticeScope.launch { active.graph.fxSync.consumeNotice(id) } })
                            QuoteNoticeBanner(quoteNotice, { id -> noticeScope.launch { active.graph.quoteSync.consumeNotice(id) } },
                                { pageRequests.value = PriceSettingsKey })
                            AutoUpdateNotice(updateOutcome, { updateOutcome = null }, { pageRequests.value = AboutKey })
                        }
                        if (updates != null) {
                            val aiOn by remember(active.id) {
                                active.graph.ai?.observeSettings()?.map { it.enabled } ?: flowOf(false)
                            }.collectAsStateWithLifecycle(null)
                            val notesPending = releaseNotesPrompt(updates.preferences, aiOn) { pageRequests.value = PrivacyPolicyKey }
                            // The daily check comes after the release notes, and only on a screen that can be seen.
                            AutoUpdateCheckEffect(updates, !notesPending && !LocalContentCovered.current) { updateOutcome = it }
                            (updateOutcome as? AutoCheckOutcome.NewVersion)?.takeIf { it.asks }?.let { found ->
                                NewVersionDialog(found.release, BuildConfig.VERSION_NAME) { updateOutcome = null }
                            }
                        }
                    }
                }
            }
        }
    }
}

/** Why the last background cloud backup failed. Shown once: consumed when it hides, after three seconds in view. */
@Composable
internal fun CloudFailureBanner(
    state: CloudBackupRuntimeState,
    onConsume: suspend (String) -> Unit,
    modifier: Modifier = Modifier
) {
    val eventId = state.pendingBannerEventId ?: return
    val accessibility = LocalAccessibilityManager.current
    var visible by remember(eventId) { mutableStateOf(true) }
    val consume by rememberUpdatedState(onConsume)
    val covered = LocalContentCovered.current
    LaunchedEffect(eventId, covered) {
        if (covered) return@LaunchedEffect
        val timeout = accessibility?.calculateRecommendedTimeoutMillis(
            originalTimeoutMillis = 3_000,
            containsIcons = false,
            containsText = true,
            containsControls = false
        ) ?: 3_000L
        delay(timeout)
        visible = false
        consume(eventId)
    }
    if (visible) FloatingNotice(stringResource(R.string.cloud_failure_title),
        cloudFailureReason(state.pendingBannerError ?: CloudBackupError.INTERNAL), NoticeTone.Failure,
        modifier.fillMaxWidth().padding(horizontal = Space.md).testTag("cloud-failure-banner"))
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SessionRoot(
    active: ActiveSession,
    settings: AppSettings,
    sessions: AppSessionManager,
    webAdmin: WebAdminService,
    appearance: AppearanceSettings,
    onAppearanceChange: suspend (AppearanceSettings) -> Boolean,
    launchRequests: LaunchRequests,
    pageRequests: MutableStateFlow<NavKey?>,
    updates: AppUpdates?,
    onReminderScheduleChanged: () -> Unit,
    calendarDayRequests: MutableStateFlow<Long?>,
    onExit: () -> Unit
) {
    val graph = active.graph
    val currentAppearance by rememberUpdatedState(appearance)
    val visibleRoots = settings.navigation.visibleInOrder.map { it.rootKey() }
    val firstRoot = visibleRoots.firstOrNull() ?: SettingsKey
    val initialRoots = remember {
        visibleRoots.filter { it != firstRoot } + firstRoot
    }
    val stack = rememberNavBackStack(*initialRoots.toTypedArray())
    val current = stack.last()
    LaunchedEffect(settings.navigation) {
        val invalidCurrentRoot = stack.last().isRoot() && stack.last() !in visibleRoots
        stack.toList().filter { it.isRoot() && it !in visibleRoots }.forEach { stack.remove(it) }
        visibleRoots.filter { it !in stack }.forEach { stack.add(0, it) }
        if (invalidCurrentRoot) {
            stack.remove(firstRoot)
            stack.add(firstRoot)
        }
    }
    // The sub-account and instrument pages deepest in the stack keep their names loaded while a page sits above
    // them, so coming back shows the title at once rather than after a new query.
    val cashKey = stack.lastOrNull { it is CashKey } as CashKey?
    val instrumentKey = stack.lastOrNull { it is InstrumentKey } as InstrumentKey?
    val selectedCash by remember(graph,cashKey) {
        cashKey?.let { graph.cash.observeCashAccount(it.cashAccountId) } ?: flowOf(null)
    }.collectAsStateWithLifecycle(null)
    val selectedInstrument by remember(graph,instrumentKey) {
        instrumentKey?.let { graph.instruments.observeInstrument(it.id) } ?: flowOf(null)
    }.collectAsStateWithLifecycle(null)
    val accounts by remember(graph) { graph.accounts.observe_accounts() }.collectAsStateWithLifecycle(emptyList())
    val fxContext by remember(graph) { graph.overview.observeFxContext() }
        .collectAsStateWithLifecycle(FxContext())
    val pickerRates = remember(settings, fxContext) { currencyPickerRates(settings, fxContext) }
    val accountName: (Long) -> String = { id -> accounts.firstOrNull { it.id == id }?.name.orEmpty() }
    val scope = rememberCoroutineScope()
    val open: (NavKey) -> Unit = { route -> if (stack.last() != route) stack.add(route) }
    // A form's account choice comes back here from its page.
    val accountPicks = remember(graph.sessionId) { AccountPicks() }
    var walletToolbar by remember(graph.sessionId) { mutableStateOf<WalletToolbar?>(null) }
    val walletOverview = rememberWalletOverview(active)
    val appContext = LocalContext.current.applicationContext
    // While the wallet is still in the back stack (a page opened on it, another tab in front), keep the bar it last
    // reported. Coming back, the first frames would otherwise draw the overview's title and navigation bar before
    // the page reports its card detail again.
    val updateWalletToolbar = remember(graph.sessionId) { { value: WalletToolbar? ->
        if (value != null || stack.none { it == WalletKey || it == HiddenWalletKey }) walletToolbar = value
    } }
    val selectRoot: (NavKey) -> Unit = { route ->
        if (current.isRoot() && current != route) {
            if(current == WalletKey)walletToolbar?.back?.invoke()
            stack.remove(route)
            stack.add(route)
        }
    }
    var navigationToolbar by remember(graph.sessionId) { mutableStateOf<NavigationToolbarState?>(null) }
    val updateNavigationToolbar = remember(graph.sessionId) {
        { value: NavigationToolbarState? -> navigationToolbar = value }
    }
    var fxToolbar by remember(graph.sessionId) { mutableStateOf<FxToolbarState?>(null) }
    val updateFxToolbar = remember(graph.sessionId) {
        { value: FxToolbarState? -> fxToolbar = value }
    }
    var leavePrompt by remember(graph.sessionId) { mutableStateOf(false) }
    // The AI settings page keeps drafts saved with its buttons; leaving with changes asks first.
    var aiDirty by remember(graph.sessionId) { mutableStateOf(false) }
    // The quick start asked the AI settings below it to enter its example.
    var aiGuideFill by remember(graph.sessionId) { mutableStateOf(false) }
    val toolbars = remember(graph.sessionId) { RootToolbars() }
    // The AI button above "+": only while a conversation feature is usable, with a dot while drafts wait.
    val aiFeatures by remember(graph.ai) { graph.ai?.observeFeatures() ?: flowOf(AiFeatures()) }
        .collectAsStateWithLifecycle(AiFeatures())
    val aiPending by remember(graph.assistant) { graph.assistant?.observePendingDrafts() ?: flowOf(false) }
        .collectAsStateWithLifecycle(false)
    val quickEntry = remember { QuickEntryPreferences.of(appContext) }
    val quickSettings by quickEntry.settings.collectAsStateWithLifecycle()
    val billDisplay = remember { BillDisplayPreferences.of(appContext) }
    val showAccountGroupInBills by billDisplay.showAccountGroup.collectAsStateWithLifecycle()
    val ledgerZone by active.graph.ledgerZone.collectAsStateWithLifecycle()
    // A pinned "AI bookkeeping" shortcut outlives turning the AI off; its bill page then says why it is not the chat.
    var aiShortcutNotice by remember(graph.sessionId) { mutableStateOf(false) }
    QuickLaunchEffects(active, launchRequests, open) { aiShortcutNotice = true }
    LaunchedEffect(graph.sessionId) {
        pageRequests.collect { route ->
            if (route != null) {
                pageRequests.value = null
                open(route)
            }
        }
    }
    LaunchedEffect(graph.sessionId) {
        calendarDayRequests.collect { day ->
            if (day != null) {
                calendarDayRequests.value = null
                val onBar = dev.valnook.domain.model.NavigationItemId.CALENDAR in settings.navigation.visible
                val route = if (onBar) CalendarKey(day) else HiddenCalendarKey(day)
                open(route)
            }
        }
    }
    val pop: () -> Unit = {
        if (stack.last() == BackupKey) scope.launch { sessions.cancelPendingRestore(active.id) }
        if (!stack.last().isRoot()) stack.removeAt(stack.lastIndex)
        else if (stack.last() != firstRoot) {
            stack.remove(firstRoot)
            stack.add(firstRoot)
        } else onExit()
    }
    // The toolbar's back and the system back both come here: a page that saves from the toolbar asks first while
    // its draft has changes. Leaving drops the page, and with it the draft.
    val back: () -> Unit = {
        val unsaved = when (stack.last()) {
            NavigationSettingsKey -> navigationToolbar?.dirty == true
            FxSettingsKey -> fxToolbar?.dirty == true
            AiSettingsKey -> aiDirty
            else -> false
        }
        if (unsaved) leavePrompt = true else pop()
    }
    // The toolbar's arrow goes the way of the system back, so a page's own BackHandler (a step back inside a flow, or
    // staying put while work runs) applies to both. [back] is reached through NavDisplay's handler, or directly when
    // no handler is enabled.
    val backDispatcher = LocalOnBackPressedDispatcherOwner.current?.onBackPressedDispatcher
    val toolbarBack: () -> Unit = {
        if (backDispatcher?.hasEnabledCallbacks() == true) backDispatcher.onBackPressed() else back()
    }
    val walletCurrent = current == WalletKey || current == HiddenWalletKey
    val walletDetail = walletCurrent && walletToolbar?.detail == true
    val walletNavigationHidden = walletCurrent && walletToolbar?.navigationHidden == true
    val walletShowingDetail = walletCurrent && walletToolbar?.showingDetail == true
    val reducedMotion = rememberReducedMotion()
    val title = rootTitle(current, walletToolbar?.title, accountName,
        { id -> selectedInstrument?.takeIf { it.id == id }?.name }, { id -> selectedCash?.takeIf { it.id == id }?.name },
        toolbars.aiChat?.title, toolbars.ledgerTimeZoneTitle)
    val offset = with(LocalDensity.current) { 16.dp.roundToPx() }
    val barHeight = (56f + 32f * (LocalDensity.current.fontScale.coerceAtLeast(1f) - 1f)).dp
    val backdrop = rememberGlassBackdrop()
    val accountImages = remember(graph.sessionId) { AccountImageLoader(graph.overview::accountIconImage) }
    // The account, sub-account and instrument pages' balance moves up into the bar, so the bar stays clear there:
    // nothing scrolls under it. Every other page runs under the bar, which shows it through glass.
    val balanceInBar = current is AccountKey || current is CashKey || current is InstrumentKey
    val glassTop = !balanceInBar
    val toolbarScrollState = rememberToolbarScrollState(stack)
    val toolbarScrollBehavior = TopAppBarDefaults.pinnedScrollBehavior(toolbarScrollState)
    // Only whether content is under the bar reaches composition, not every pixel of a scroll.
    val scrolledUnder by remember(toolbarScrollState) { derivedStateOf { toolbarScrollState.contentOffset < -0.5f } }
    val pageScrolledOverrides = remember(graph.sessionId) { mutableStateMapOf<Any, Boolean>() }
    val reportedScrolled = pageScrolledOverrides[current] ?: pageScrolledOverrides[current.toString()]
    val effectiveScrolled = when {
        balanceInBar -> false
        walletCurrent -> walletToolbar?.scrolled == true
        reportedScrolled != null -> reportedScrolled
        else -> scrolledUnder
    }
    val toolbarBackground = animateFloatAsState(
        if (effectiveScrolled) 1f else 0f,
        animationSpec = tween(120), label = "toolbar-background")
    // A page's fixed header right under the bar fades in with it, so the two never show as separate bands.
    val pageHeaderBackground = rememberPageHeaderBackground(toolbarBackground, if (glassTop) backdrop else null)
    val topHeaders = remember(graph.sessionId) { mutableStateMapOf<NavKey, @Composable () -> Unit>() }
    val setTopHeader: (NavKey, (@Composable () -> Unit)?) -> Unit = remember(graph.sessionId) {
        { key, slot -> if (slot == null) topHeaders.remove(key) else topHeaders[key] = slot }
    }
    val density = LocalDensity.current
    var topBarHeightPx by remember { mutableIntStateOf(0) }
    val topHeaderHeights = remember(graph.sessionId, density.fontScale) { mutableStateMapOf<String, Dp>() }
    val topHeaderHeight: (String) -> Dp = { group ->
        topHeaderHeights[group] ?: if (group == "bills") 110.dp else 48.dp
    }
    // Whether the keyboard is open, not its height on each frame of its animation.
    val ime = WindowInsets.ime
    val keyboardOpen by remember(ime, density) { derivedStateOf { ime.getBottom(density) > 0 } }
    val showCapsule = current.isRoot() && !keyboardOpen && !walletDetail
    var overlayHeightPx by remember { mutableIntStateOf(0) }
    // The bars and cutout only: the viewport's own padding keeps pages above the keyboard, and leaving it out here
    // keeps the keyboard's animation from recomposing the whole scaffold on every frame.
    val systemBottom = WindowInsets.systemBars.union(WindowInsets.displayCutout).asPaddingValues().calculateBottomPadding()
    val bottomSpace = if (showCapsule) with(density) { overlayHeightPx.toDp() } else systemBottom
    // The bottom navigation folds to one tab while a root page scrolls down (see NavigationCollapse). It is left
    // alone under a card's details, the keyboard or a sub-page, so it comes back as it was.
    val navigationFolded = rememberSaveable(graph.sessionId) { mutableStateOf(false) }
    val navigationCollapse = remember(graph.sessionId) {
        NavigationCollapse(navigationFolded, with(density) { 24.dp.toPx() })
    }
    val navigationPaused = !current.isRoot() || keyboardOpen || walletDetail || walletNavigationHidden
    SideEffect { navigationCollapse.paused = navigationPaused }
    // The same top the toolbar's background goes by.
    val atPageTop = !effectiveScrolled
    LaunchedEffect(atPageTop, navigationPaused) { if (atPageTop) navigationCollapse.atTop() }
    // Another root page opens with the whole bar; coming back from a sub-page keeps the bar as it was.
    var lastRoot by remember(graph.sessionId) { mutableStateOf<NavKey?>(null) }
    LaunchedEffect(current) {
        if (current.isRoot() && current != lastRoot) {
            if (lastRoot != null) navigationCollapse.expand()
            lastRoot = current
        }
    }
    val navigationFold by animateFloatAsState(
        targetValue = if (navigationCollapse.folded) 1f else 0f,
        animationSpec = if (reducedMotion) snap() else MotionSprings.current.fold(),
        visibilityThreshold = 0.001f,
        label = "navigation-fold",
    )
    var switching by remember { mutableStateOf(false) }
    var switchFailed by remember { mutableStateOf(false) }

    // Per page: while one page leaves and the next arrives, the leaving page's reset must not clear the new one's room.
    val titleReserves = remember(graph.sessionId) { mutableStateMapOf<NavKey, Int>() }
    val updateTitleReserve: (NavKey, Int) -> Unit = remember(graph.sessionId) { { key: NavKey, value: Int ->
        if (value == 0) titleReserves.remove(key) else titleReserves[key] = value } }
    if (aiShortcutNotice) ValnookDialog({ aiShortcutNotice = false }, confirmButton = {
        TextButton({ aiShortcutNotice = false }, Modifier.testTag("ai-shortcut-notice-ok")) {
            Text(stringResource(R.string.shortcut_ai_unavailable_ok))
        }
    }, Modifier.testTag("ai-shortcut-notice"), text = { Text(stringResource(R.string.shortcut_ai_unavailable)) })
    if (leavePrompt) UnsavedChangesDialog(onKeep = { leavePrompt = false },
        onDiscard = { leavePrompt = false; pop() })
    var deleteTarget by remember(graph.sessionId) { mutableStateOf<Pair<Long, Long?>?>(null) }
    var instrumentDeleteTarget by remember(graph.sessionId) { mutableStateOf<Long?>(null) }
    instrumentDeleteTarget?.let { instrumentId ->
        InstrumentDeletionDialog(graph.commands, instrumentId,
            onDismiss = { instrumentDeleteTarget = null }, onDeleted = {
                instrumentDeleteTarget = null
                // Leave every page about the instrument: its detail, its editor and what was opened from them.
                val first = stack.indexOfFirst { (it is InstrumentKey && it.id == instrumentId) ||
                    (it is InstrumentEditKey && it.id == instrumentId) }
                if (first > 0) while (stack.size > first) stack.removeAt(stack.lastIndex)
            })
    }
    deleteTarget?.let { (accountId, cashId) ->
        AccountDeletionDialog(graph.commands, accountId, cashId,
            onDismiss = { deleteTarget = null }, onDeleted = {
                deleteTarget = null
                // Drop routes/drafts referencing the removed data.
                val target: NavKey = if (cashId != null) AccountKey(accountId)
                    else if (AccountsKey in visibleRoots) AccountsKey else HiddenAccountsKey
                stack.removeAll { !it.isRoot() }
                if (target.isRoot()) stack.remove(target)
                stack.add(target)
            }, discardDraft = current is AccountEditKey)
    }
    Box(Modifier.fillMaxSize()) {
        Scaffold(modifier = Modifier.nestedScroll(toolbarScrollBehavior.nestedScrollConnection)
            .nestedScroll(navigationCollapse.connection),
            contentWindowInsets = WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal), topBar = {
            GlassTopBar(
                backdrop = if (glassTop) backdrop else null,
                shown = { toolbarBackground.value },
                barModifier = Modifier.testTag("root-toolbar"),
                backgroundModifier = Modifier.testTag("root-toolbar-background"),
                headerKey = if (glassTop && topHeaders[current] != null) current else null,
                header = if (glassTop) topHeaders[current] else null,
                onBarHeightPx = { topBarHeightPx = it },
                onHeaderHeightPx = { slotKey, heightPx ->
                    (slotKey as? NavKey)?.let(::topHeaderGroup)?.let { group ->
                        topHeaderHeights[group] = with(density) { heightPx.toDp() }
                    }
                },
            ) { barColors ->
            TopAppBar(title = {
                Column {
                    Row(verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (current is AccountKey) accounts.firstOrNull { it.id == current.id }?.icon?.let { icon ->
                            CompositionLocalProvider(LocalAccountImageLoader provides accountImages) {
                                AccountAvatar(icon.symbol, icon.imageKey, size = 32.dp)
                            }
                        }
                        // Both titles stay centred while the box eases between their heights, so a one-line title
                        // replacing a two-line one neither starts high nor drops once the old one has gone.
                        if (walletCurrent) AnimatedContent(walletShowingDetail to title,
                            Modifier.weight(1f).testTag("wallet-title"),
                            transitionSpec = {
                                when {
                                    reducedMotion -> (EnterTransition.None togetherWith ExitTransition.None)
                                        .using(SizeTransform(clip = false) { _, _ -> snap() })
                                    initialState.first != targetState.first ->
                                        NavigationMotion.walletTitle(entering = targetState.first)
                                            .using(NavigationMotion.walletTitleSize(entering = targetState.first))
                                    else -> (fadeIn(tween(160)) togetherWith fadeOut(tween(160)))
                                        .using(SizeTransform(clip = false) { _, _ -> tween(160) })
                                }
                            },
                            contentAlignment = Alignment.CenterStart, label = "wallet-title") { (_, value) ->
                            Text(value, maxLines = 2, overflow = TextOverflow.Ellipsis)
                        } else Text(title, Modifier.weight(1f).padding(end =
                            with(density) { (titleReserves[current] ?: 0).toDp() }), maxLines = 2,
                            overflow = TextOverflow.Ellipsis)
                    }
                    if (active.mode == DataMode.DEMO) Text(
                        stringResource(dev.valnook.feature.settings.R.string.settings_demo_banner),
                        style = MaterialTheme.typography.bodySmall)
                }
            }, colors = barColors, expandedHeight = barHeight, navigationIcon = {
                if (walletCurrent && current.isRoot()) {
                    AnimatedVisibility(
                        visible = walletShowingDetail,
                        enter = if (reducedMotion) EnterTransition.None else NavigationMotion.walletBackEnter(),
                        exit = if (reducedMotion) ExitTransition.None else NavigationMotion.walletBackExit(),
                        label = "wallet-back",
                    ) {
                        BackButton(stringResource(R.string.nav_back), { walletToolbar?.back?.invoke() })
                    }
                } else if (!current.isRoot()) {
                    BackButton(stringResource(R.string.nav_back),
                        { if (walletDetail) walletToolbar?.back?.invoke() else toolbarBack() })
                }
            }, actions = {
                val reminderPrefs = remember(appContext) { dev.valnook.app.reminder.DeviceReminderPreferences.of(appContext) }
                val reminderSettings by reminderPrefs.settings.collectAsStateWithLifecycle()
                val hasPostNotifications = androidx.core.content.ContextCompat.checkSelfPermission(
                    appContext, android.Manifest.permission.POST_NOTIFICATIONS,
                ) == android.content.pm.PackageManager.PERMISSION_GRANTED
                val reminderAttention = active.mode != DataMode.DEMO && reminderSettings.enabled && !hasPostNotifications
                RootTopBarActions(current, walletShowingDetail, walletToolbar, navigationToolbar, fxToolbar, toolbars, open,
                    onDeleteAccount = { account, cash -> deleteTarget = account to cash },
                    onDeleteInstrument = { instrumentDeleteTarget = it }, reducedMotion = reducedMotion,
                    reminderAttention = reminderAttention)
            }, scrollBehavior = toolbarScrollBehavior)
            }
        }) { padding ->
            val baseTopSpace = if (topBarHeightPx > 0) with(density) { topBarHeightPx.toDp() }
                else padding.calculateTopPadding()
            CompositionLocalProvider(LocalAccountImageLoader provides accountImages,
                LocalBillImages provides graph.billImages,
                LocalCreditCycles provides graph.cashPages,
                LocalPageBottomSpace provides bottomSpace,
                LocalPageTopSpace provides if (glassTop) baseTopSpace else 0.dp,
                LocalPageHeaderBackground provides pageHeaderBackground,
                LocalPageTopBarHeight provides barHeight,
                LocalPageTitle provides title,
                LocalCurrencyPickerRates provides pickerRates,
                LocalLedgerZone provides ledgerZone) {
                val direction = LocalLayoutDirection.current
                val viewportPadding = if (glassTop) PaddingValues(
                    start = padding.calculateLeftPadding(direction), end = padding.calculateRightPadding(direction)) else padding
                // The page's background fills the whole window behind the bars, the insets and the keyboard, once, and
                // is what the glass shows.
                GlassPage(if (glassTop) backdrop else null, Modifier.fillMaxSize()) {
                // Edge-to-edge windows are not resized for the keyboard; keep every page viewport above it.
                Box(Modifier.fillMaxSize().padding(viewportPadding).consumeWindowInsets(padding).imePadding()
                    .testTag("page-viewport")) {
                    val scrollDecorator = remember(pageScrolledOverrides) {
                        NavEntryDecorator<NavKey>(
                            onPop = { contentKey -> pageScrolledOverrides.remove(contentKey) },
                        ) { entry ->
                            val reporter = remember(entry.contentKey, pageScrolledOverrides) {
                                TopBarScrollReporter { scrolled ->
                                    if (scrolled == null) pageScrolledOverrides.remove(entry.contentKey)
                                    else pageScrolledOverrides[entry.contentKey] = scrolled
                                }
                            }
                            CompositionLocalProvider(LocalTopBarScrollReporter provides reporter) {
                                entry.Content()
                            }
                        }
                    }
                    NavDisplay(backStack = stack, onBack = back, sizeTransform = null,
                        entryDecorators = listOf(rememberSaveableStateHolderNavEntryDecorator(),
                            rememberViewModelStoreNavEntryDecorator(), scrollDecorator),
                        transitionSpec = { NavigationMotion.forward(offset) },
                        popTransitionSpec = { NavigationMotion.back(offset) },
                        predictivePopTransitionSpec = { NavigationMotion.no_preview() }, entryProvider = entryProvider {
                            accountEntries(graph, open, back, toolbars.onEditSort, toolbars.onAccountEdit, toolbars.onAccountGroups,
                                updateTitleReserve, { showAccountGroupInBills }, billDisplay::setShowAccountGroup) { parent, cash ->
                                deleteTarget = parent to cash
                            }
                            investmentEntries(graph, open, back, accountName, updateTitleReserve, accountPicks, toolbars.onType, toolbars.onInstrument,
                                toolbars.onDividend)
                            ledgerEntries(graph, open, back, accountName, toolbars.onBalance, updateTitleReserve, toolbars.onDeposit)
                            // A page left off the bar opens from settings as its hidden key: the same page.
                            val walletPage = @Composable {
                                WalletScreen(pageViewModel { WalletViewModel(graph.sessionId, requireNotNull(graph.wallet),
                                    graph.overview, graph.cashPages, graph.clock, createSavedStateHandle(),walletOverview.cards,
                                    graph.walletPrivate,graph.cash,graph.ledgerZone,graph.statistics) }, updateWalletToolbar,
                                    { parent, cash, id -> open(CashEntryKey(parent,cash,id)) },
                                    { parent, cash -> open(CashBalanceEditKey(parent,cash)) },walletCashSlots,walletOverview.scroll,
                                    maxOf(systemBottom,with(density){overlayHeightPx.toDp()}),walletOverview.cache,
                                    onResolveCardBacks = if (graph.cardBacks != null && graph.encryption.available)
                                        ({ open(EncryptionKey) }) else null,
                                    onOpenAccount = { id -> open(AccountKey(id)) },
                                    onOpenCash = { parent, cash -> open(CashKey(parent, cash)) },
                                    onOpenDeposits = { id ->
                                        open(AccountKey(id, dev.valnook.feature.accounts.AccountDetailSection.DEPOSITS.name))
                                    },
                                    onOpenInvestments = { id ->
                                        open(AccountKey(id, dev.valnook.feature.accounts.AccountDetailSection.INVESTMENTS.name))
                                    })
                            }
                            entry<WalletKey> { walletPage() }
                            billEntries(graph, open, pop, toolbars.onBills, toolbars.onBillCategories, toolbars.onBillTags,
                                backdrop, setTopHeader, topHeaderHeight = { topHeaderHeight("bills") },
                                showAccountGroup = { showAccountGroupInBills })
                            entry<HiddenWalletKey> { walletPage() }
                            val statisticsPage = @Composable { key: NavKey ->
                                val headerCallback = remember(key, setTopHeader) {
                                    { slot: (@Composable () -> Unit)? -> setTopHeader(key, slot) }
                                }
                                ProvideGlassTopHeader(backdrop, headerCallback, headerHeight = { topHeaderHeight("statistics") }) {
                                    StatisticsScreen(pageViewModel {
                                        StatisticsViewModel(graph.statistics, graph.clock, createSavedStateHandle(), graph.ledgerZone)
                                    }, summary = {
                                        AccountOverviewSummary(pageViewModel {
                                            AccountsViewModel(graph.overview)
                                        })
                                    }, ledger = graph.bills?.let { bills -> { expense ->
                                        BillStatsPage(pageViewModel {
                                            BillStatsViewModel(bills, graph.settings.observeSettings(),
                                                graph.overview.observeFxContext(), graph.clock, createSavedStateHandle(),
                                                ledgerZone = graph.ledgerZone)
                                        }, expense,
                                            onCategory = { id, month -> open(BillStatsCategoryKey(id, expense, month.toString())) },
                                            onDay = { open(BillsDayKey(it.toString())) },
                                            onTag = { id, month -> open(BillTagStatsKey(id, month.toString())) },
                                            onUntagged = { open(BillsUntaggedKey(it.toString(), expense)) })
                                    } }, distribution = pageViewModel {
                                        DistributionViewModel(graph.overview)
                                    })
                                }
                            }
                            entry<StatisticsKey> { statisticsPage(StatisticsKey) }
                            entry<HiddenStatisticsKey> { statisticsPage(HiddenStatisticsKey) }
                            entry<CalendarKey> { key ->
                                CalendarRoute(graph, key.initialEpochDay, toolbars.onCalendar, open)
                            }
                            entry<HiddenCalendarKey> { key ->
                                CalendarRoute(graph, key.initialEpochDay, toolbars.onCalendar, open)
                            }
                            entry<ReminderSettingsKey> {
                                ReminderSettingsRoute(active.mode == DataMode.DEMO, onReminderScheduleChanged)
                            }
                            entry<SettingsKey> {
                                val vm = pageViewModel {
                                    SettingsViewModel(graph.settings, graph.settingsWriter, createSavedStateHandle(), graph.fxSync)
                                }
                                val bills = graph.bills
                                val reimbursements by remember(bills) {
                                    bills?.let { ReimbursementsViewModel.observeSummary(it,
                                        graph.settings.observeSettings(), graph.overview.observeFxContext()) }
                                        ?: flowOf(null)
                                }.collectAsStateWithLifecycle(null)
                                val reimbursementText = reimbursementSummaryText(reimbursements)
                                val tagCount by remember(bills) { bills?.observeTags()?.map { it.size } ?: flowOf(null) }
                                    .collectAsStateWithLifecycle(null)
                                val todayDay = java.time.Instant.ofEpochMilli(graph.clock.millis())
                                    .atZone(ledgerZone).toLocalDate().toEpochDay()
                                val recurringStats by remember(graph.recurring, todayDay) {
                                    graph.recurring?.observeAll()?.map { items ->
                                        val activeCount = items.count { it.state == dev.valnook.domain.model.RecurringState.ACTIVE }
                                        val attentionCount = items.count { item ->
                                            (item.state == dev.valnook.domain.model.RecurringState.PAUSED &&
                                                item.pauseReason != null &&
                                                item.pauseReason != dev.valnook.domain.model.RecurringPauseReason.USER) ||
                                                (item.state == dev.valnook.domain.model.RecurringState.ACTIVE &&
                                                    item.waitingCount(todayDay) > 0)
                                        }
                                        activeCount to attentionCount
                                    } ?: flowOf(0 to 0)
                                }.collectAsStateWithLifecycle(0 to 0)
                                val (recurringActive, recurringAttention) = recurringStats
                                val activeText = if (recurringActive > 0) {
                                    androidx.compose.ui.res.pluralStringResource(
                                        dev.valnook.feature.settings.R.plurals.settings_recurring_active,
                                        recurringActive,
                                        recurringActive,
                                    )
                                } else null
                                val attentionText = if (recurringAttention > 0) {
                                    androidx.compose.ui.res.pluralStringResource(
                                        dev.valnook.feature.settings.R.plurals.settings_recurring_attention,
                                        recurringAttention,
                                        recurringAttention,
                                    )
                                } else null
                                val recurringSummary = listOfNotNull(activeText, attentionText)
                                    .joinToString(" · ")
                                    .ifEmpty { stringResource(dev.valnook.feature.settings.R.string.settings_recurring_none) }
                                val reminderPrefs = remember(appContext) {
                                    dev.valnook.app.reminder.DeviceReminderPreferences.of(appContext)
                                }
                                val reminderSettings by reminderPrefs.settings.collectAsStateWithLifecycle()
                                var hasPostPermission by remember {
                                    mutableStateOf(
                                        androidx.core.content.ContextCompat.checkSelfPermission(
                                            appContext, android.Manifest.permission.POST_NOTIFICATIONS,
                                        ) == android.content.pm.PackageManager.PERMISSION_GRANTED,
                                    )
                                }
                                androidx.lifecycle.compose.LifecycleEventEffect(androidx.lifecycle.Lifecycle.Event.ON_RESUME) {
                                    hasPostPermission = androidx.core.content.ContextCompat.checkSelfPermission(
                                        appContext, android.Manifest.permission.POST_NOTIFICATIONS,
                                    ) == android.content.pm.PackageManager.PERMISSION_GRANTED
                                }
                                val enabledTypes = listOf(
                                    reminderSettings.creditDueEnabled,
                                    reminderSettings.creditStatementEnabled,
                                    reminderSettings.creditTempLimitEnabled,
                                    reminderSettings.recurringEnabled,
                                    reminderSettings.depositEnabled,
                                ).count { it }
                                val remindersSummary = when {
                                    active.mode == DataMode.DEMO ->
                                        stringResource(dev.valnook.feature.settings.R.string.settings_reminders_demo)
                                    !reminderSettings.enabled ->
                                        stringResource(dev.valnook.feature.settings.R.string.settings_reminders_off)
                                    !hasPostPermission ->
                                        stringResource(dev.valnook.feature.settings.R.string.settings_reminders_no_permission)
                                    enabledTypes == 0 ->
                                        stringResource(dev.valnook.feature.settings.R.string.settings_reminders_no_types)
                                    else -> {
                                        val hour = (reminderSettings.timeMinutes / 60).toString().padStart(2, '0')
                                        val minute = (reminderSettings.timeMinutes % 60).toString().padStart(2, '0')
                                        val timeStr = "$hour:$minute"
                                        androidx.compose.ui.res.pluralStringResource(
                                            dev.valnook.feature.settings.R.plurals.settings_reminders_on,
                                            enabledTypes,
                                            timeStr,
                                            enabledTypes,
                                        )
                                    }
                                }
                                val ai = graph.ai
                                val aiSummary by remember(ai) {
                                    ai?.let { dev.valnook.feature.ai.aiSummary(it) } ?: flowOf(null)
                                }.collectAsStateWithLifecycle(null)
                                val quoteStatus by remember(graph.quoteSync) { graph.quoteSync.observeStatus() }
                                    .collectAsStateWithLifecycle(null)
                                val encryption = graph.encryption
                                val encryptionState by remember(encryption) {
                                    if (encryption.available) encryption.observeState() else flowOf(null)
                                }.collectAsStateWithLifecycle(null)
                                val imageUsage by remember(graph.billImageStorage) {
                                    graph.billImageStorage?.observeUsage() ?: flowOf(null)
                                }.collectAsStateWithLifecycle(null)
                                SettingsHome(vm, active.mode == DataMode.DEMO, switching, switchFailed,
                                    { open(FxSettingsKey) }, { enable ->
                                        if (!switching) scope.launch {
                                            switching = true
                                            switchFailed = false
                                            runCatching { if (enable) sessions.enterDemo() else sessions.exitDemo() }
                                                .onFailure {
                                                    switching = false
                                                    switchFailed = true
                                                }
                                        }
                                    }, { open(ClearDataKey) }, { open(NavigationSettingsKey) }, { open(BackupKey) },
                                    { open(WebAdminKey) },
                                    { open(it.hiddenKey()) }, BuildConfig.VERSION_NAME, BuildConfig.INTERNAL_BUILD_ID,
                                    BuildConfig.VERSION_CODE, appearance, onAppearance = { open(AppearanceKey) }, onAbout = { open(AboutKey) },
                                    onCardFaces = { open(WalletFaceLibraryKey) },
                                    onReimbursements = if (bills != null) ({ open(ReimbursementsKey) }) else null,
                                    reimbursementSummary = reimbursementText,
                                    onBillImages = if (graph.billImageStorage != null) ({ open(BillImagesKey) }) else null,
                                    billImagesSummary = billImagesSummaryText(imageUsage),
                                    onAi = if (ai != null) ({ open(AiSettingsKey) }) else null,
                                    aiSummary = aiSummary?.let { (report, host) -> aiSummaryText(report, host) }.orEmpty(),
                                    onPrices = if (quoteStatus?.available == true) ({ open(PriceSettingsKey) }) else null,
                                    pricesSummary = quoteStatus?.let { dev.valnook.feature.prices.priceSummaryText(it) }
                                        .orEmpty(),
                                    onQuickEntry = if (bills != null) ({ open(QuickEntryKey) }) else null,
                                    quickEntrySummary = dev.valnook.feature.settings.quickEntrySummary(quickSettings),
                                    onBillTags = if (bills != null) ({ open(BillTagsKey) }) else null,
                                    billTagsSummary = dev.valnook.feature.settings.billTagsSummary(tagCount),
                                    onEncryption = if (encryption.available) ({ open(EncryptionKey) }) else null,
                                    encryptionSummary = encryptionState?.let { encryptionSummaryText(it) }.orEmpty(),
                                    onLedgerTimeZone = { open(LedgerTimeZoneSettingsKey) },
                                    onRecurringBills = if (bills != null && graph.recurring != null) ({ open(RecurringBillsKey) }) else null,
                                    recurringBillsSummary = recurringSummary,
                                    onReminders = { open(ReminderSettingsKey) },
                                    remindersSummary = remindersSummary)
                            }
                            aiEntries(graph, open, pop, appContext, toolbars, { aiGuideFill }, { aiGuideFill = it },
                                { aiDirty = it })
                            priceEntries(graph, open, pop)
                            settingsEntries(active, sessions, webAdmin, open, back, pop, appContext, scope, toolbars,
                                walletOverview.cache, quickEntry, { quickSettings }, { aiFeatures.chatEntry },
                                { stack.last() }, updateNavigationToolbar, updateFxToolbar, { currentAppearance },
                                onAppearanceChange, updates)
                        })
                }
                }
            }
        }
        // Sub-pages and the keyboard still remove the bar at once; only wallet card details animate it.
        if (current.isRoot() && !keyboardOpen) AnimatedVisibility(!walletNavigationHidden,
            Modifier.align(Alignment.BottomCenter).fillMaxWidth(),
            enter = NavigationMotion.bar_enter(), exit = NavigationMotion.bar_exit()) {
            // Taps wait until the card has returned, like the wallet toolbar actions. The buttons themselves stay while
            // the bar slides away under a card: dropping them would shrink the bar, and with it the card stack's bottom
            // space, so a stack scrolled to its end would be pulled back and not return to where it was.
            FloatingNavigationBar(current, settings.navigation.visibleInOrder, { if (!walletDetail) selectRoot(it) },
                Modifier.fillMaxWidth().onSizeChanged { overlayHeightPx = it.height }
                    .testTag("floating-navigation-overlay"), backdrop,
                fold = { navigationFold }, onExpand = navigationCollapse::expand,
                onAddBill = if (graph.bills != null) ({ if (!walletDetail) open(BillEditorKey()) }) else null,
                onAiChat = if (graph.bills != null && aiFeatures.chatEntry) ({ if (!walletDetail) open(AiChatKey) }) else null,
                aiPending = aiPending)
        }
    }
}

private fun topHeaderGroup(key: NavKey): String? = when (key) {
    BillsKey, HiddenBillsKey, is BillsDayKey, is BillsUntaggedKey -> "bills"
    StatisticsKey, HiddenStatisticsKey -> "statistics"
    else -> null
}
