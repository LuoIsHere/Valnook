package dev.valnook.app.share

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Process
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.createSavedStateHandle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import dagger.hilt.android.AndroidEntryPoint
import dev.valnook.app.appearance.applySavedTheme
import dev.valnook.app.capture.CapturedPictures
import dev.valnook.app.di.AppGraph
import dev.valnook.app.di.AppSessionManager
import dev.valnook.app.di.DataMode
import dev.valnook.app.lock.AppLock
import dev.valnook.app.navigation.currencyPickerRates
import dev.valnook.app.quick.QuickEntryPreferences
import dev.valnook.designsystem.AccountImageLoader
import dev.valnook.designsystem.BackButton
import dev.valnook.designsystem.BillImageCodec
import dev.valnook.designsystem.CurrencyPickerRates
import dev.valnook.designsystem.GlassPage
import dev.valnook.designsystem.GlassTopBar
import dev.valnook.designsystem.LocalAccountImageLoader
import dev.valnook.designsystem.LocalBillImages
import dev.valnook.designsystem.LocalCurrencyPickerRates
import dev.valnook.designsystem.LocalLedgerZone
import dev.valnook.designsystem.LocalPageBottomSpace
import dev.valnook.designsystem.LocalPageTopSpace
import dev.valnook.designsystem.LocalTopBarScrollReporter
import dev.valnook.designsystem.TopBarScrollReporter
import dev.valnook.designsystem.ValnookDialog
import dev.valnook.designsystem.ValnookTheme
import dev.valnook.designsystem.rememberGlassBackdrop
import dev.valnook.designsystem.rememberGlassLimits
import dev.valnook.data.appearance.DeviceAppearanceStore
import dev.valnook.domain.model.AppearanceSettings
import dev.valnook.feature.settings.glassStyle
import dev.valnook.domain.ai.AiBillDraft
import dev.valnook.domain.ai.AiFeatures
import dev.valnook.domain.fx.FxContext
import dev.valnook.domain.model.BillImage
import dev.valnook.domain.model.BillImageRules
import dev.valnook.domain.model.BillType
import dev.valnook.domain.model.GainLossColorScheme
import dev.valnook.domain.repository.BillRepository
import dev.valnook.feature.ai.AiChatScreen
import dev.valnook.feature.ai.AiChatToolbarState
import dev.valnook.feature.ai.AiChatViewModel
import dev.valnook.feature.ai.AiDraftSaver
import dev.valnook.feature.ai.AiNotices
import dev.valnook.feature.ai.PictureNotice
import dev.valnook.feature.bills.BillEditorScreen
import dev.valnook.feature.bills.BillEditorViewModel
import dev.valnook.feature.bills.BillPrefill
import dev.valnook.feature.bills.BillTab
import dev.valnook.feature.settings.QuickLaunchTarget
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import java.time.LocalDateTime
import javax.inject.Inject

/**
 * "Valnook bill" in the system share sheet (turned off in Settings → Quick bookkeeping): text, or up to four
 * pictures. It runs in the sharing app's task, so leaving it goes back there. With AI on it opens the AI chat and
 * sends the share there as the user's message (pictures only when the model reads them); otherwise the bill page
 * opens with the text in the note and the pictures on the bill. A picture the app took of the screen comes in the
 * same way, see [captured].
 */
@AndroidEntryPoint
class ShareActivity : ComponentActivity() {
    @Inject lateinit var sessions: AppSessionManager
    /** Whether this share keeps existing data out of view; decided when it first opens and kept through a rotation. */
    private var restricted = false
    /** When this page last went out of view, on the lock's clock; null while in view and across a configuration change. */
    private var leftAt: Long? = null
    /** This page opened one of its own (a picker, the camera); cleared once it is in front again. */
    private var departed = false

    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(newBase)
        applySavedTheme(newBase)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        window.isNavigationBarContrastEnforced = false
        val shared = sharedContent(firstOpen = savedInstanceState == null)
        if (shared.text.isEmpty() && shared.pictures.isEmpty()) {
            Toast.makeText(this, dev.valnook.feature.ai.R.string.ai_share_nothing, Toast.LENGTH_SHORT).show()
            finish()
            return
        }
        // Shared while the main screen would be locked: no earlier conversation and no balance is shown, and
        // nothing is looked up.
        val lock = AppLock.of(this)
        restricted = savedInstanceState?.getBoolean(RESTRICTED) ?: lock.restrictsShare()
        // Made again from saved state, as after this process ended: a page that showed existing data closes when it
        // may no longer show it. Not remade restricted instead: the chat it restores may hold an earlier conversation.
        if (savedInstanceState != null && !restricted) {
            val left = savedInstanceState.takeIf { it.containsKey(LEFT_AT) }?.getLong(LEFT_AT)
            val newProcess = savedInstanceState.getLong(PROCESS) != Process.getStartElapsedRealtime()
            if (lock.shareCloses(left, savedInstanceState.getBoolean(DEPARTED), newProcess)) {
                finish()
                return
            }
        }
        // This page sits in the sharing app's task, and its recents picture would keep what it showed; with the
        // lock on, none is kept.
        lifecycleScope.launch { lock.enabled.collect { setRecentsScreenshotEnabled(!it) } }
        val appearance = DeviceAppearanceStore.of(this)
        setContent {
            val appearanceSettings by appearance.settings.collectAsState()
            EntryRoot(sessions, EntryStart.Shared(shared), restricted, appearance = appearanceSettings) { finish() }
        }
    }

    /** The picture taken of the screen when one is named, otherwise what another app shared. */
    private fun sharedContent(firstOpen: Boolean): SharedContent {
        val taken = takenPicture() ?: return SharedContent.of(intent)
        // Made again, the page has read the picture already: what was typed stays even when the file is gone.
        return SharedContent("", if (!firstOpen || taken.exists()) listOf(Uri.fromFile(taken)) else emptyList())
    }

    private fun takenPicture() = CapturedPictures.file(this, intent.getStringExtra(CAPTURED))

    override fun onDestroy() {
        super.onDestroy()
        if (isFinishing) takenPicture()?.delete()
    }

    override fun onStart() {
        super.onStart()
        // Back in view: a page that showed existing data closes once it was away too long, as it cannot ask for the user.
        val left = leftAt ?: return
        leftAt = null
        if (!restricted && AppLock.of(this).shareCloses(left, departed, newProcess = false)) finish()
    }

    override fun onResume() {
        super.onResume()
        departed = false
    }

    override fun onStop() {
        super.onStop()
        if (!isChangingConfigurations) leftAt = AppLock.of(this).now()
    }

    // Called after onStop, so a page saved on its way out of view keeps when and how it left.
    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean(RESTRICTED, restricted)
        outState.putLong(PROCESS, Process.getStartElapsedRealtime())
        leftAt?.let { outState.putLong(LEFT_AT, it) }
        outState.putBoolean(DEPARTED, departed)
    }

    // The pickers and the camera of the bill page and the chat start here, as does any startActivity.
    @Deprecated("Deprecated in ComponentActivity")
    override fun startActivityForResult(intent: Intent, requestCode: Int, options: Bundle?) {
        departed = true
        try {
            @Suppress("DEPRECATION") super.startActivityForResult(intent, requestCode, options)
        } catch (error: Throwable) {
            departed = false
            throw error
        }
    }

    companion object {
        private const val RESTRICTED = "restricted"
        private const val LEFT_AT = "leftAt"
        private const val PROCESS = "process"
        private const val DEPARTED = "departed"
        private const val CAPTURED = "captured"

        /** Opens the page with the picture [CapturedPictures] stored as [name], deleted once the page closes. */
        internal fun captured(context: Context, name: String): Intent =
            Intent(context, ShareActivity::class.java).putExtra(CAPTURED, name)
    }
}

/** What another app shared: its words (subject and text) and the pictures, at most four. */
internal data class SharedContent(val text: String, val pictures: List<Uri>) {
    companion object {
        fun of(intent: Intent?): SharedContent {
            if (intent == null) return SharedContent("", emptyList())
            val words = listOfNotNull(intent.getStringExtra(Intent.EXTRA_SUBJECT), intent.getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString())
                .map { it.trim() }.filter { it.isNotEmpty() }.distinct().joinToString("\n")
            val pictures = when (intent.action) {
                Intent.ACTION_SEND -> listOfNotNull(intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java))
                Intent.ACTION_SEND_MULTIPLE -> intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM, Uri::class.java).orEmpty()
                else -> emptyList()
            }.filter { uri -> intent.type?.startsWith("image/") == true || uri.scheme == "content" }
                .take(dev.valnook.domain.ai.AiRules.MAX_IMAGES)
            return SharedContent(words, pictures)
        }
    }
}

/**
 * The bill page in the share: a new bill from [prefill] (a draft's form under its [operation], or the share as it
 * came), or saved bill [billId] to change again. [key] names its view model, whose saved state holds the form.
 * [byHand]: opened from the chat with a message's words and pictures, the model having made no draft of them.
 */
private data class EditorRequest(val key: Int, val prefill: String?, val operation: String?, val closesShare: Boolean,
    val billId: Long? = null, val byHand: Boolean = false)

/**
 * Keeps the open bill page through the activity being made again, so the form is found under the same key. Only for
 * the same [session]: demo data ends with the process, and a form on its accounts means nothing to the real data.
 */
private fun editorSaver(session: String) = listSaver<EditorRequest?, Any?>(
    save = { it?.run { listOf(session, key, prefill, operation, closesShare, billId, byHand) }.orEmpty() },
    restore = {
        if (it[0] != session) null
        else EditorRequest(it[1] as Int, it[2] as String?, it[3] as String?, it[4] as Boolean, it[5] as Long?, it[6] as Boolean)
    })

/** What a page outside the main screen opens with. */
internal sealed interface EntryStart {
    /** What another app shared: the AI chat gets it as the user's message, or the bill page holds it. */
    data class Shared(val content: SharedContent) : EntryStart
    /** A page asked for by name, as by a launcher shortcut: the bill page, or the AI chat while it can be used. */
    data class Page(val target: QuickLaunchTarget) : EntryStart
}

/**
 * The bill page and the AI chat outside the main screen: for a share, or for a page asked for while the main screen
 * would be locked. [restricted] keeps existing data out of view: no balance, no earlier conversation, no look-ups.
 * [onClose] ends it; saved is true when the bill page it opened with saved a bill, which the user has been told.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun EntryRoot(sessions: AppSessionManager, start: EntryStart, restricted: Boolean = false,
    appearance: AppearanceSettings = AppearanceSettings.Classic,
    onClose: (saved: Boolean) -> Unit) {
    val shared = (start as? EntryStart.Shared)?.content ?: SharedContent("", emptyList())
    val page = (start as? EntryStart.Page)?.target
    val active by sessions.session.collectAsStateWithLifecycle()
    val graph = active.graph
    val ledgerZone by graph.ledgerZone.collectAsStateWithLifecycle()
    val settings by graph.settings.observeSettings().collectAsStateWithLifecycle(null)
    val fxContext by remember(graph) { graph.overview.observeFxContext() }.collectAsStateWithLifecycle(FxContext())
    // The currency picker names the base currency and today's rates as in the app; until the settings are read it
    // shows no rate line rather than saying no base currency is set.
    val pickerRates = remember(settings, fxContext) {
        settings?.let { currencyPickerRates(it, fxContext) } ?: CurrencyPickerRates(shown = false)
    }
    val features by remember(graph.ai) { graph.ai?.observeFeatures() ?: flowOf(AiFeatures()) }.collectAsStateWithLifecycle(null)
    val bills = graph.bills
    val glassLimits = rememberGlassLimits()
    ValnookTheme(redGain = settings?.gainLossColors == GainLossColorScheme.RED_GAIN,
        glassStyle = appearance.glassStyle(glassLimits), pageGlow = appearance.pageGlow,
        glassTuning = appearance.glassTuning) {
        val loaded = features
        if (bills == null || loaded == null) { Surface(Modifier.fillMaxSize()) {}; return@ValnookTheme }
        val context = LocalContext.current
        val resolver = context.contentResolver
        val originals = sharedScreenshots(resolver)
        val sources = remember(shared, originals) {
            shared.pictures.map { uri -> suspend { BillImageCodec.prepare(resolver, uri).also { originals.read(uri) } } }
        }
        val saver = remember(graph.sessionId) {
            AiDraftSaver(bills, graph.commands, graph.settings.observeSettings(), graph.overview.observeFxContext(), graph.clock,
                graph.billImages, BillPrefill, graph.recurring)
        }
        // Accounts with a picture of their own show it in the account picker, as in the app.
        val accountImages = remember(graph.sessionId) { AccountImageLoader(graph.overview::accountIconImage) }
        // Decided once, when the page opens: with AI on, the AI chat (pictures once the model reads them), otherwise
        // straight to the bill page.
        val ai = graph.ai
        val assistant = graph.assistant
        val offered = rememberSaveable { ai != null && assistant != null && when (page) {
            null -> loaded.enabled && (shared.pictures.isEmpty() || loaded.shareImage)
            // Restricted, the chat looks nothing up, so it is worth opening only while it writes bills.
            QuickLaunchTarget.AI -> if (restricted) loaded.enabled && loaded.billChat else loaded.chatEntry
            QuickLaunchTarget.MANUAL -> false
        } }
        // As in the app: the AI chat asked for but not usable opens the bill page, which says why.
        var unavailable by rememberSaveable { mutableStateOf(page == QuickLaunchTarget.AI && !offered) }
        // The first pictures to go to the model ask first, as in the chat; declining puts them on a bill instead.
        var asking by rememberSaveable { mutableStateOf(offered && shared.pictures.isNotEmpty() && !AiNotices.picturesSeen(context)) }
        var declined by rememberSaveable { mutableStateOf(false) }
        val useAi = offered && !declined
        var editor by rememberSaveable(stateSaver = remember(graph.sessionId) { editorSaver(graph.sessionId) }) {
            mutableStateOf<EditorRequest?>(null)
        }
        var nextKey by rememberSaveable { mutableIntStateOf(0) }
        var chatToolbar by remember { mutableStateOf<AiChatToolbarState?>(null) }

        val chat: AiChatViewModel? = if (useAi && !asking && ai != null && assistant != null) viewModel(key = "share-chat",
            factory = viewModelFactory { initializer {
                AiChatViewModel(assistant, ai, bills, saver, graph.billImages, createSavedStateHandle(), restricted, graph.clock)
            } }) else null
        if (asking) PictureNotice({ asking = false; declined = true }) { AiNotices.markPicturesSeen(context); asking = false }
        else if (chat != null) { if (page == null) LaunchedEffect(chat) { chat.sendShared(shared.text, sources) } }
        else LaunchedEffect(Unit) {
            // Without AI the share is a bill to write: its pictures are stored, the page opens with them. A page asked
            // for opens as a new bill does in the app.
            if (editor == null) editor = EditorRequest(++nextKey,
                if (page == null) manualPrefill(shared.text, sources, graph.billImages, saver, graph.clock) else null, null, closesShare = true)
        }
        if (unavailable) UnavailableNotice { unavailable = false }

        // The bill page saved what came in: the page closes once the originals are settled.
        var closing by rememberSaveable { mutableStateOf(false) }
        // A share's first saved bill takes its screenshots off the phone, when Settings says so and never from demo data.
        val shareSaved = {
            if (shared.pictures.isNotEmpty() && active.mode == DataMode.REAL &&
                QuickEntryPreferences.of(context).settings.value.trashOriginals) originals.start()
        }
        if (page == null && chat != null) LaunchedEffect(chat) { chat.shareSaved.first { it }; shareSaved() }
        SharedScreenshotsPrompt(originals, quiet = { closing })
        if (closing) ClosingSaved(originals) { onClose(true) }

        val request = editor
        val back: () -> Unit = {
            if (request != null && !request.closesShare) { editor = null; chat?.refresh() } else onClose(false)
        }
        BackHandler(onBack = back)
        // As in the app: the sides here, the top in the glass bar, and the bottom left to each page (and the keyboard below).
        val title = if (request?.billId != null) stringResource(dev.valnook.app.R.string.title_edit_bill)
            else if (request != null) stringResource(dev.valnook.feature.ai.R.string.ai_share_new_bill)
            else chatToolbar?.title ?: stringResource(dev.valnook.feature.ai.R.string.ai_chat_title)
        ShareScaffold(title, back, pageKey = request?.key ?: "chat") {
            CompositionLocalProvider(LocalBillImages provides graph.billImages,
                LocalAccountImageLoader provides accountImages, LocalCurrencyPickerRates provides pickerRates,
                LocalLedgerZone provides ledgerZone) {
                if (request != null) {
                    BillEditorScreen(editorViewModel(request, graph, bills), onDone = {
                        if (request.closesShare) { shareSaved(); closing = true }
                        else {
                            editor = null
                            if (request.byHand) chat?.savedByHand()
                            chat?.refresh()
                        }
                    }, onManageCategories = null, balances = !restricted)
                } else if (chat != null) AiChatScreen(chat,
                    onEdit = { prefill, operation -> editor = EditorRequest(++nextKey, prefill, operation, closesShare = false) },
                    // The bill details live in the app itself; here a saved draft only says so.
                    onOpenBill = null,
                    onManual = { prefill -> editor = EditorRequest(++nextKey, prefill, null, closesShare = false, byHand = true) },
                    onToolbar = { chatToolbar = it },
                    // A saved card's bill opens here too, not in the app.
                    onEditBill = { billId -> editor = EditorRequest(++nextKey, null, null, closesShare = false, billId = billId) })
                else Surface(Modifier.fillMaxSize()) {}
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ShareScaffold(title: String, onBack: () -> Unit, pageKey: Any, content: @Composable () -> Unit) {
    val backdrop = rememberGlassBackdrop()
    val scrollState = rememberTopAppBarState()
    val scrollBehavior = TopAppBarDefaults.pinnedScrollBehavior(scrollState)
    var reportedScrolled by remember(pageKey) { mutableStateOf<Boolean?>(null) }
    val reporter = remember(pageKey) { TopBarScrollReporter { reportedScrolled = it } }
    LaunchedEffect(pageKey) { scrollState.contentOffset = 0f }
    val scrolledUnder by remember(scrollState) { derivedStateOf { scrollState.contentOffset < -0.5f } }
    val toolbarBackground = animateFloatAsState(
        if (reportedScrolled ?: scrolledUnder) 1f else 0f, tween(120), label = "share-toolbar-bg",
    )
    val density = LocalDensity.current
    var topBarHeightPx by remember { mutableIntStateOf(0) }
    Scaffold(modifier = Modifier.nestedScroll(scrollBehavior.nestedScrollConnection),
        contentWindowInsets = WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal), topBar = {
        GlassTopBar(backdrop = backdrop, shown = { toolbarBackground.value },
            onBarHeightPx = { topBarHeightPx = it }) { barColors ->
            TopAppBar(title = { Text(title) }, navigationIcon = {
                BackButton(stringResource(dev.valnook.feature.ai.R.string.ai_share_back), onBack)
            }, colors = barColors, scrollBehavior = scrollBehavior)
        }
    }) { padding ->
        val topSpace = if (topBarHeightPx > 0) with(density) { topBarHeightPx.toDp() }
            else padding.calculateTopPadding()
        val bottom = WindowInsets.systemBars.union(WindowInsets.displayCutout)
            .asPaddingValues().calculateBottomPadding()
        val direction = LocalLayoutDirection.current
        val viewportPadding = PaddingValues(start = padding.calculateLeftPadding(direction),
            end = padding.calculateRightPadding(direction))
        CompositionLocalProvider(
            LocalPageBottomSpace provides bottom,
            LocalPageTopSpace provides topSpace,
            LocalTopBarScrollReporter provides reporter,
        ) {
            GlassPage(backdrop, Modifier.fillMaxSize()) {
                Box(Modifier.fillMaxSize().padding(viewportPadding).consumeWindowInsets(padding).imePadding()
                    .testTag("share-root")) {
                    content()
                }
            }
        }
    }
}

@Composable
private fun editorViewModel(request: EditorRequest, graph: AppGraph, bills: BillRepository): BillEditorViewModel =
    viewModel(key = "editor-${request.key}", factory = viewModelFactory { initializer {
        BillEditorViewModel(request.billId, null, BillTab.EXPENSE, bills, graph.commands, graph.settings.observeSettings(),
            graph.overview.observeFxContext(), graph.clock, createSavedStateHandle(), graph.billImages, request.prefill, request.operation)
    } })

/** Says the bill is saved and closes, once the screenshots it came from are settled. */
@Composable
private fun ClosingSaved(originals: SharedScreenshotsViewModel, onClose: () -> Unit) {
    val context = LocalContext.current
    LaunchedEffect(originals) {
        val (text, length) = when (originals.settled()) {
            SharedScreenshots.Result.MOVED -> dev.valnook.app.R.string.share_saved_original_trashed to Toast.LENGTH_SHORT
            SharedScreenshots.Result.COPY -> dev.valnook.app.R.string.share_saved_original_copy to Toast.LENGTH_LONG
            SharedScreenshots.Result.NOTHING -> dev.valnook.feature.ai.R.string.ai_share_saved to Toast.LENGTH_SHORT
        }
        Toast.makeText(context, text, length).show()
        onClose()
    }
}

/** The AI chat was asked for but cannot be used; the bill page is open instead. */
@Composable
private fun UnavailableNotice(onDismiss: () -> Unit) {
    ValnookDialog(onDismiss, confirmButton = {
        TextButton(onDismiss, Modifier.testTag("ai-shortcut-notice-ok")) {
            Text(stringResource(dev.valnook.app.R.string.shortcut_ai_unavailable_ok))
        }
    }, Modifier.testTag("ai-shortcut-notice"), text = { Text(stringResource(dev.valnook.app.R.string.shortcut_ai_unavailable)) })
}

/** The bill page's form for a share as it came: the words in the note, the pictures (stored first) on the bill. */
private suspend fun manualPrefill(text: String, sources: List<suspend () -> ByteArray>,
    library: dev.valnook.domain.repository.BillImageLibrary?, saver: AiDraftSaver, clock: java.time.Clock): String {
    val stored = mutableListOf<BillImage>()
    if (library != null) sources.take(BillImageRules.MAX_PER_BILL).forEach { source ->
        try { library.store(source()).let { image -> if (stored.none { it.key == image.key }) stored += image } }
        catch (cancelled: CancellationException) { throw cancelled } catch (_: Exception) {}
    }
    val draft = AiBillDraft(BillType.EXPENSE, null, "", occurredAt = LocalDateTime.now(clock).withSecond(0).withNano(0), note = text)
    return saver.prefill(draft, stored).also {
        // The bill page holds them from here; storing held them only until then.
        library?.saved(stored.map { it.key })
    }
}
