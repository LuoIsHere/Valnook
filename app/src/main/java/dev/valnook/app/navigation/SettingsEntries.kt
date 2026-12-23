package dev.valnook.app.navigation

import android.content.Context
import dev.valnook.designsystem.PageLoading
import dev.valnook.designsystem.PageMessage
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.flow.MutableStateFlow
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.createSavedStateHandle
import androidx.navigation3.runtime.EntryProviderScope
import androidx.navigation3.runtime.NavKey
import dev.valnook.app.BuildConfig
import dev.valnook.app.capture.requestCaptureTile
import dev.valnook.app.di.ActiveSession
import dev.valnook.app.di.AppSessionManager
import dev.valnook.app.di.DataMode
import dev.valnook.app.lock.AppLock
import dev.valnook.app.quick.QuickEntryPreferences
import dev.valnook.domain.webadmin.WebAdminService
import dev.valnook.feature.backup.BackupScreen
import dev.valnook.feature.backup.BackupViewModel
import dev.valnook.feature.backup.BillImagesScreen
import dev.valnook.feature.backup.BillImagesViewModel
import dev.valnook.feature.encryption.EncryptionScreen
import dev.valnook.feature.encryption.EncryptionViewModel
import dev.valnook.feature.settings.AboutScreen
import dev.valnook.feature.settings.AppearanceScreen
import dev.valnook.feature.settings.GlassTuningScreen
import dev.valnook.domain.model.AppearanceSettings
import dev.valnook.feature.settings.ClearDataScreen
import dev.valnook.feature.settings.FxSettingsScreen
import dev.valnook.feature.settings.FxToolbarState
import dev.valnook.feature.settings.GainLossColorsScreen
import dev.valnook.feature.settings.LanguageSettingsScreen
import dev.valnook.feature.settings.LedgerTimeZoneSettingsScreen
import dev.valnook.feature.settings.LicenseScreen
import dev.valnook.feature.settings.NavigationSettingsScreen
import dev.valnook.feature.settings.NavigationSettingsViewModel
import dev.valnook.feature.settings.NavigationToolbarState
import dev.valnook.feature.settings.PrivacyPolicyScreen
import dev.valnook.feature.settings.QuickEntrySettings
import dev.valnook.feature.settings.QuickEntrySettingsScreen
import dev.valnook.feature.settings.SettingsViewModel
import dev.valnook.feature.settings.ThirdPartyNoticesScreen
import dev.valnook.feature.wallet.LocalWalletAuthenticator
import dev.valnook.feature.wallet.WalletFaceLibraryScreen
import dev.valnook.feature.wallet.WalletFaceLibraryViewModel
import dev.valnook.feature.wallet.WalletImageCache
import dev.valnook.feature.webadmin.WebAdminScreen
import dev.valnook.feature.webadmin.WebAdminViewModel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/**
 * The pages opened from settings, other than the settings home itself. [quickSettings], [aiChatEntry], [currentKey] and
 * [appearance] are read when a page draws or a callback runs, so pass getters backed by state.
 */
internal fun EntryProviderScope<NavKey>.settingsEntries(
    active: ActiveSession,
    sessions: AppSessionManager,
    webAdmin: WebAdminService,
    open: (NavKey) -> Unit,
    back: () -> Unit,
    pop: () -> Unit,
    appContext: Context,
    scope: CoroutineScope,
    toolbars: RootToolbars,
    faceCache: WalletImageCache,
    quickEntry: QuickEntryPreferences,
    quickSettings: () -> QuickEntrySettings,
    aiChatEntry: () -> Boolean,
    currentKey: () -> NavKey,
    onNavigationToolbar: (NavigationToolbarState?) -> Unit,
    onFxToolbar: (FxToolbarState?) -> Unit,
    appearance: () -> AppearanceSettings,
    onAppearanceChange: suspend (AppearanceSettings) -> Boolean,
    updates: dev.valnook.app.update.AppUpdates?,
) {
    val graph = active.graph
    val demo = active.mode == DataMode.DEMO
    entry<WalletFaceLibraryKey> {
        WalletFaceLibraryScreen(pageViewModel { WalletFaceLibraryViewModel(requireNotNull(graph.wallet)) }, faceCache,
            toolbars.onWalletFaces)
    }
    entry<AboutKey> {
        // Checking sends nothing of the data, so it works in demo mode too.
        val autoCheck by remember(updates) { updates?.autoCheck ?: MutableStateFlow(false) }.collectAsStateWithLifecycle()
        AboutScreen(BuildConfig.VERSION_NAME, BuildConfig.VERSION_CODE, { open(PrivacyPolicyKey) },
            { open(LicenseKey) }, BuildConfig.INTERNAL_BUILD_ID, { open(ThirdPartyKey) }, updates?.let { it::check },
            autoCheck, { on -> updates?.setAutoCheck(on) })
    }
    entry<LicenseKey> { LicenseScreen() }
    entry<ThirdPartyKey> { ThirdPartyNoticesScreen() }
    entry<PrivacyPolicyKey> { PrivacyPolicyScreen() }
    entry<BackupKey> {
        BackupScreen(pageViewModel {
            BackupViewModel(graph.portability, graph.settings, demo, graph.cloudBackup, sessions.cloudAuthorization,
                graph.encryption)
        }, demo,
            onBillImages = if (graph.billImageStorage != null) ({ open(BillImagesKey) }) else null,
            onEncryption = if (graph.encryption.available) ({ open(EncryptionKey) }) else null)
    }
    entry<EncryptionKey> {
        EncryptionScreen(pageViewModel {
            EncryptionViewModel(graph.encryption, graph.cloudBackup, graph.cardBacks, AppLock.of(appContext))
        }, LocalWalletAuthenticator.current)
    }
    entry<QuickEntryKey> {
        val context = LocalContext.current
        QuickEntrySettingsScreen(quickSettings(), aiChatEntry(), quickEntry::setLaunch, quickEntry::setTarget,
            quickEntry::setShare, quickEntry::setTrashOriginals, onAddTile = { requestCaptureTile(context) })
    }
    entry<BillImagesKey> {
        BillImagesScreen(pageViewModel {
            BillImagesViewModel(requireNotNull(graph.billImageStorage), graph.cloudBackup, graph.clock)
        })
    }
    entry<WebAdminKey> {
        WebAdminScreen(pageViewModel { WebAdminViewModel(webAdmin) }, demo)
    }
    entry<AppearanceKey> { AppearanceScreen(appearance(), onAppearanceChange) { open(GlassTuningKey) } }
    entry<GlassTuningKey> { GlassTuningScreen(appearance(), onAppearanceChange) }
    entry<NavigationSettingsKey> {
        NavigationSettingsScreen(pageViewModel {
            NavigationSettingsViewModel(graph.settings, graph.settingsWriter, createSavedStateHandle())
        }, onToolbarChange = onNavigationToolbar,
            // Saved: back to settings, unless the page was already left.
            onSaved = { if (currentKey() == NavigationSettingsKey) pop() })
    }
    entry<FxSettingsKey> {
        FxSettingsScreen(pageViewModel {
            SettingsViewModel(graph.settings, graph.settingsWriter, createSavedStateHandle(), graph.fxSync)
        }, onToolbarChange = onFxToolbar)
    }
    entry<LedgerTimeZoneSettingsKey> {
        LedgerTimeZoneSettingsScreen(pageViewModel {
            SettingsViewModel(graph.settings, graph.settingsWriter, createSavedStateHandle())
        }, onSaved = { if (currentKey() == LedgerTimeZoneSettingsKey) pop() },
            onTitleChange = toolbars.onLedgerTimeZoneTitle)
    }
    entry<LanguageSettingsKey> {
        LanguageSettingsScreen(pageViewModel {
            SettingsViewModel(graph.settings, graph.settingsWriter, createSavedStateHandle())
        }, onClose = back)
    }
    entry<GainLossColorsKey> {
        GainLossColorsScreen(pageViewModel {
            SettingsViewModel(graph.settings, graph.settingsWriter, createSavedStateHandle())
        }, onClose = back)
    }
    entry<ClearDataKey> {
        var challenge by remember(active.id) { mutableStateOf<String?>(null) }
        var unavailable by remember(active.id) { mutableStateOf(false) }
        LaunchedEffect(active.id) {
            runCatching { sessions.issueClearChallenge() }
                .onSuccess { challenge = it }
                .onFailure { unavailable = true }
        }
        challenge?.let { value ->
            ClearDataScreen(value, { input -> sessions.clearRealData(value, input) },
                { scope.launch { sessions.cancelClearChallenge(value) } }, back)
        }
        if (unavailable) PageMessage(stringResource(dev.valnook.feature.settings.R.string.settings_clear_failed), isError = true)
        else if (challenge == null) PageLoading()
    }
}
