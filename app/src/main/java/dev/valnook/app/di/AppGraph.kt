package dev.valnook.app.di

import android.app.LocaleManager
import android.content.Context
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import dev.valnook.app.BuildConfig
import dev.valnook.app.cloud.MicrosoftAuthorizationGateway
import dev.valnook.app.cloud.WorkManagerBackupScheduler
import dev.valnook.app.onboarding.OnboardingPreferences
import dev.valnook.app.onboarding.OnboardingStorage
import dev.valnook.data.ai.AiBalanceConsentStore
import dev.valnook.data.ai.AiBillQueries
import dev.valnook.data.ai.AiChatDatabase
import dev.valnook.data.ai.AiCheckStore
import dev.valnook.data.ai.AiClient
import dev.valnook.data.ai.AiCycleSource
import dev.valnook.data.ai.AiKeyStore
import dev.valnook.data.ai.AiReimbursements
import dev.valnook.data.ai.AiTransport
import dev.valnook.data.ai.EncryptedAiKeyStore
import dev.valnook.data.ai.MemoryAiBalanceConsentStore
import dev.valnook.data.ai.MemoryAiCheckStore
import dev.valnook.data.ai.MemoryAiKeyStore
import dev.valnook.data.quote.EncryptedQuoteKeyStore
import dev.valnook.data.quote.MemoryQuoteKeyStore
import dev.valnook.data.quote.QuoteKeyStore
import dev.valnook.data.ai.PreferencesAiBalanceConsentStore
import dev.valnook.data.ai.PreferencesAiCheckStore
import dev.valnook.data.ai.RoomAiAssistant
import dev.valnook.data.ai.RoomAiHistory
import dev.valnook.data.ai.RoomAiService
import dev.valnook.data.ai.StoreAiPictures
import dev.valnook.data.ai.UrlConnectionAiTransport
import dev.valnook.data.appearance.DeviceAppearanceStore
import dev.valnook.data.appearance.SessionAppearanceStore
import dev.valnook.data.cloud.CloudBackupCoordinator
import dev.valnook.data.cloud.createCloudBackupCoordinator
import dev.valnook.data.database.DATABASE_SCHEMA_VERSION
import dev.valnook.data.database.ValnookDatabase
import dev.valnook.data.encryption.BackupKeyStore
import dev.valnook.data.encryption.SensitiveBackupSource
import dev.valnook.data.encryption.createBackupEncryptionService
import dev.valnook.data.encryption.createCardBackRecovery
import dev.valnook.data.image.BillImagePreferences
import dev.valnook.data.image.BillImageStore
import dev.valnook.data.image.LocalBillImageLibrary
import dev.valnook.data.image.LocalBillImageStorage
import dev.valnook.data.portability.AppBuildInfo
import dev.valnook.data.portability.RoomPortabilityEngine
import dev.valnook.data.repository.*
import dev.valnook.data.repository.RoomBills
import dev.valnook.data.transaction.RoomFinancialCommands
import dev.valnook.domain.ai.AiAssistant
import dev.valnook.domain.ai.AiService
import dev.valnook.domain.cloud.BackupScheduler
import dev.valnook.domain.cloud.CloudAccessProvider
import dev.valnook.domain.cloud.CloudBackupService
import dev.valnook.domain.cloud.UnavailableCloudBackupService
import dev.valnook.domain.encryption.BackupEncryptionService
import dev.valnook.domain.encryption.CardBackRecovery
import dev.valnook.domain.encryption.UnavailableBackupEncryptionService
import dev.valnook.domain.fx.FxRateSync
import dev.valnook.domain.fx.UnavailableFxRateSync
import dev.valnook.domain.portability.DataPortability
import dev.valnook.domain.portability.UnavailableDataPortability
import dev.valnook.domain.repository.*
import dev.valnook.domain.repository.BillCounter
import dev.valnook.domain.repository.BillImageLibrary
import dev.valnook.domain.repository.BillImageStorage
import dev.valnook.domain.webadmin.WebAdminReadRepository
import dev.valnook.feature.backup.CloudAuthorization
import dev.valnook.feature.bills.ReimbursementsViewModel
import dev.valnook.fx.FxSyncEngine
import dev.valnook.fx.createFxSyncCoordinator
import dev.valnook.quote.QuoteSyncEngine
import dev.valnook.quote.createQuoteSyncCoordinator
import dev.valnook.webadmin.RoomWebAdminReadRepository
import java.io.File
import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import java.util.Locale
import javax.inject.Qualifier
import javax.inject.Singleton
import dev.valnook.data.time.LedgerClock
import dev.valnook.data.time.LedgerZone
import dev.valnook.data.time.deviceZoneId
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first

/** The only graph exposed to screens. Every mutable capability is bound to [sessionId]. */
class AppGraph(
    val sessionId: String,
    val accounts: AccountRepository,
    val cash: CashRepository,
    val deposits: DepositRepository,
    val investments: InvestmentRepository,
    val commands: FinancialCommands,
    val clock: Clock,
    val overview: OverviewRepository,
    val statistics: StatisticsRepository,
    val settings: SettingsRepository,
    val settingsWriter: SettingsWriter,
    val instruments: InstrumentRepository,
    val cashPages: PagedCashRepository,
    val depositPages: PagedDepositRepository,
    val portability: DataPortability =
        UnavailableDataPortability,
    val cloudBackup: CloudBackupService = UnavailableCloudBackupService,
    /** Real data only; demo data cannot be encrypted. */
    val encryption: BackupEncryptionService =
        UnavailableBackupEncryptionService,
    /** Card backs this device can no longer read; real data only. */
    val cardBacks: CardBackRecovery? = null,
    val wallet: WalletRepository? = null,
    val accountGroupWriter: AccountGroupWriter? = null,
    val walletPrivate: WalletPrivateRepository? = null,
    val fxSync: FxRateSync = UnavailableFxRateSync,
    /** Price data; real data only, the demo never goes online. */
    val quoteSync: dev.valnook.domain.quote.QuoteSync = dev.valnook.domain.quote.UnavailableQuoteSync,
    /** Reads only; bills are written through [commands]. */
    val bills: BillRepository? = null,
    /** Reads only; recurring bills are written through [commands]. */
    val recurring: RecurringBillRepository? = null,
    val calendar: dev.valnook.domain.calendar.CalendarRepository? = null,
    val unreadRecurringRecorded: kotlinx.coroutines.flow.StateFlow<Int> = kotlinx.coroutines.flow.MutableStateFlow(0),
    val consumeUnreadRecurring: () -> Unit = {},
    val requestRecurringRun: () -> Unit = {},
    val billImages: BillImageLibrary? = null,
    val billImageStorage: BillImageStorage? = null,
    /** Real data only: demo mode shows no AI. */
    val ai: AiService? = null,
    /** Conversations and shares; real data only, like [ai]. */
    val assistant: AiAssistant? = null,
    val ledgerZone: kotlinx.coroutines.flow.StateFlow<ZoneId> = kotlinx.coroutines.flow.MutableStateFlow(clock.zone),
)

/** Raw database capabilities stay inside the session manager and are never handed to UI code. */
internal data class DatabaseGraph(
    val database: ValnookDatabase,
    val accounts: AccountRepository,
    val cash: CashRepository,
    val deposits: DepositRepository,
    val investments: InvestmentRepository,
    val commands: FinancialCommands,
    val clock: Clock,
    val overview: OverviewRepository,
    val settings: SettingsRepository,
    val settingsWriter: SettingsWriter,
    val instruments: InstrumentRepository,
    val cashPages: PagedCashRepository,
    val depositPages: PagedDepositRepository,
    val maintenance: DataMaintenance,
    val portability: RoomPortabilityEngine,
    /** Backup encryption state of this device; null for demo and test databases. */
    val backupKeys: BackupKeyStore?,
    val webAdminReads: WebAdminReadRepository,
    val walletPrivate: LocalWalletPrivateRepository,
    val bills: dev.valnook.domain.repository.BillRepository,
    val recurring: RecurringBillRepository,
    val calendar: dev.valnook.domain.calendar.CalendarRepository,
    val images: BillImageStore,
    val billImages: BillImageLibrary,
    val imageStorage: BillImageStorage,
    val ai: AiService,
    /** On this device only, cleared with all data. */
    val aiKeys: AiKeyStore,
    val aiChecks: AiCheckStore,
    /** The consent to send balances; on this device only, taken back with all data and by a restore. */
    val aiBalances: AiBalanceConsentStore,
    val assistant: RoomAiAssistant,
    /** The price data services' keys; on this device only unless carried by an encrypted backup, cleared with all data. */
    val quoteKeys: QuoteKeyStore,
    val ledgerZone: LedgerZone = LedgerZone(clock.zone),
)

internal fun createDatabaseGraph(
    context: Context,
    database: ValnookDatabase,
    clock: Clock,
    buildInfo: AppBuildInfo,
    persistentPrivateCards: Boolean = true,
    /** Where AI requests go; tests script it. */
    aiTransport: AiTransport = UrlConnectionAiTransport(),
    ledgerZone: LedgerZone = LedgerZone(clock.zone),
): DatabaseGraph {
    val cash = RoomCash(database.cash())
    val deposits = RoomDeposits(database.deposits())
    // The device's own language, unaffected by the language chosen in this app.
    val localeManager = context.getSystemService(LocaleManager::class.java)
    val settings = RoomSettings(database, clock) {
        localeManager.systemLocales.get(0)?.language ?: Locale.getDefault().language
    }
    val images = BillImageStore(billImagesDir(context, database), database, clock)
    // Backups of the real data follow this device's encryption setting; demo and test data stay plain.
    val backupKeys = if (persistentPrivateCards) BackupKeyStore.create(context) else null
    // The key and check report belong to the device; a demo or test database gets throwaway ones.
    val aiKeys = if (persistentPrivateCards) EncryptedAiKeyStore(context) else MemoryAiKeyStore()
    val aiChecks = if (persistentPrivateCards) PreferencesAiCheckStore(context) else MemoryAiCheckStore()
    val aiBalances = if (persistentPrivateCards) PreferencesAiBalanceConsentStore(context) else MemoryAiBalanceConsentStore()
    val quoteKeys = if (persistentPrivateCards) EncryptedQuoteKeyStore(context) else MemoryQuoteKeyStore()
    // Backups carry this device's appearance; a demo or test database works on a copy a restore there cannot change.
    val appearance = DeviceAppearanceStore.of(context).let { device ->
        if (persistentPrivateCards) device else SessionAppearanceStore(device.settings.value)
    }
    val english = { !appLanguageIsChinese(context) }
    val aiClient = AiClient(aiTransport)
    val ai = RoomAiService(database, aiKeys, aiChecks, clock, english, aiClient, consents = aiBalances)
    // Conversations belong to the device like the key; a demo or test database gets a throwaway one.
    val chat = if (persistentPrivateCards) AiChatDatabase.open(context)
        else AiChatDatabase.inMemory(context)
    val aiPictures = StoreAiPictures(images)
    val bills = RoomBills(database) { java.time.LocalDate.now(clock).toEpochDay() }
    val recurring = RoomRecurringBills(database)
    val calendar = dev.valnook.data.calendar.RoomCalendarRepository(database, cash, clock)
    // Questions about bills count them as statistics do, at each bill's own day's rate; how assets are spread is
    // worked out from today's snapshot as the statistics page does, less the subaccounts hidden from the Accounts page;
    // billing cycles as a credit card's page counts them.
    val aiQueries = AiBillQueries(bills, BillCounter(bills,
        settings.observeSettings(), RoomOverview(database).observeFxContext()) { clock.zone }, { clock.zone },
        assets = { RoomOverview(database).snapshot() },
        cycles = AiCycleSource({ RoomOverview(database).snapshot().cash }, cash), clock = clock,
        // Summed by the Reimbursements page's own code, so the AI and that page always agree.
        reimbursements = {
            val summary = ReimbursementsViewModel.summary(bills.observeReimbursable().first(), settings.observeSettings().first(),
                RoomOverview(database).observeFxContext().first())
            AiReimbursements(summary.count, summary.pending.takeIf { !summary.partial }, summary.byCurrency)
        }, history = RoomAiHistory(database, clock), recurring = { recurring.all() })
    val walletPrivate = LocalWalletPrivateRepository(context, database, persistentPrivateCards, copyKeys = backupKeys)
    return DatabaseGraph(
        database = database,
        accounts = RoomAccounts(database),
        cash = cash,
        deposits = deposits,
        investments = RoomInvestments(database),
        commands = RoomFinancialCommands(database, clock, images),
        clock = clock,
        overview = RoomOverview(database),
        settings = settings,
        settingsWriter = settings,
        instruments = RoomInstruments(database) { clock.zone },
        cashPages = cash,
        depositPages = deposits,
        maintenance = RoomDataMaintenance(database, clock),
        portability = RoomPortabilityEngine(context, database, clock, buildInfo, keys = backupKeys,
            secureSource = backupKeys?.let { SensitiveBackupSource(it, walletPrivate, aiKeys, quoteKeys) },
            appearance = appearance),
        backupKeys = backupKeys,
        webAdminReads = RoomWebAdminReadRepository(
            database, RoomOverview(database), RoomStatistics(database, clock),
            deposits, RoomInvestments(database)),
        walletPrivate = walletPrivate,
        bills = bills,
        recurring = recurring,
        calendar = calendar,
        images = images,
        billImages = LocalBillImageLibrary(images,
            CoroutineScope(SupervisorJob() + Dispatchers.IO)),
        imageStorage = LocalBillImageStorage(images, database,
            BillImagePreferences.of(context)),
        ai = ai,
        aiKeys = aiKeys,
        aiChecks = aiChecks,
        aiBalances = aiBalances,
        assistant = RoomAiAssistant(database, chat, ai, aiKeys, clock, english, aiPictures, aiPictures, aiClient,
            aiQueries),
        quoteKeys = quoteKeys,
        ledgerZone = ledgerZone,
    )
}

/**
 * Where a database's bill pictures live: the real database's in files/bill_images, a demo database's beside it under
 * its own name, an in-memory one's (tests) in a folder of its own in the cache, so none can touch another's files.
 */
internal fun billImagesDir(context: Context, database: ValnookDatabase): File =
    when (val name = database.openHelper.databaseName) {
        null -> File(context.cacheDir, "bill_images_memory/${System.identityHashCode(database)}")
        "valnook.db" -> File(context.filesDir, "bill_images")
        else -> File(context.filesDir, "bill_images_${name.removeSuffix(".db")}")
    }

/** The language the app shows: the one chosen in the app, else the device's. */
internal fun appLanguageIsChinese(context: Context): Boolean {
    val manager = context.getSystemService(LocaleManager::class.java)
    val locale = manager.applicationLocales.get(0) ?: manager.systemLocales.get(0) ?: Locale.getDefault()
    return locale.language == "zh"
}

internal fun currentBuildInfo(): AppBuildInfo = AppBuildInfo(
    applicationFamily = "valnook",
    appVersion = BuildConfig.VERSION_NAME,
    appVersionCode = BuildConfig.VERSION_CODE.toLong(),
    internalBuildRevision = BuildConfig.INTERNAL_BUILD_ID,
    internalBuildLabel = BuildConfig.INTERNAL_BUILD_ID,
    databaseSchemaVersion = DATABASE_SCHEMA_VERSION
)

/** Kept apart from [AppModule], which device tests replace: their database has no key store anyway. */
@Module
@InstallIn(SingletonComponent::class)
internal object EncryptionModule {
    @Provides
    @Singleton
    fun backupEncryption(graph: DatabaseGraph, coordinator: CloudBackupCoordinator):
        BackupEncryptionService =
        graph.backupKeys?.let { createBackupEncryptionService(it, coordinator) }
            ?: UnavailableBackupEncryptionService

    /** Null where there is no key store, like the encryption service's absence above. */
    @Provides
    @Singleton
    fun cardBacks(graph: DatabaseGraph, coordinator: CloudBackupCoordinator):
        CardBackRecovery? = graph.backupKeys?.let {
        createCardBackRecovery(it, coordinator, graph.walletPrivate)
    }
}

@Qualifier
@Retention(AnnotationRetention.BINARY)
annotation class DeviceZone

@Module
@InstallIn(SingletonComponent::class)
object AppModule {
    @Provides
    @Singleton
    fun onboarding(@ApplicationContext context: Context): OnboardingStorage =
        OnboardingPreferences(context)

    @Provides
    @Singleton
    fun appUpdates(@ApplicationContext context: Context): dev.valnook.app.update.AppUpdatePreferences =
        dev.valnook.app.update.AppUpdatePreferences(context)

    @Provides
    @Singleton
    fun updateSource(): dev.valnook.domain.update.UpdateSource = dev.valnook.update.GitHubUpdateSource()

    @Provides
    @Singleton
    fun database(@ApplicationContext context: Context): ValnookDatabase = ValnookDatabase.open(context)

    @Provides
    @Singleton
    fun ledgerZone(): LedgerZone = LedgerZone()

    @Provides
    @Singleton
    fun clock(ledgerZone: LedgerZone): Clock = LedgerClock({ ledgerZone.current })

    @Provides
    @Singleton
    @DeviceZone
    fun deviceClock(): Clock = LedgerClock(::deviceZoneId)

    @Provides
    @Singleton
    internal fun databaseGraph(
        @ApplicationContext context: Context,
        database: ValnookDatabase,
        clock: Clock,
        ledgerZone: LedgerZone,
    ): DatabaseGraph = createDatabaseGraph(context, database, clock, currentBuildInfo(), ledgerZone = ledgerZone)

    @Provides
    @Singleton
    fun cloudAccessProvider(gateway: MicrosoftAuthorizationGateway): CloudAccessProvider = gateway

    @Provides
    @Singleton
    fun cloudAuthorization(gateway: MicrosoftAuthorizationGateway):
        CloudAuthorization = gateway

    @Provides
    @Singleton
    fun cloudBackupService(coordinator: CloudBackupCoordinator): CloudBackupService = coordinator

    @Provides
    @Singleton
    fun fxSyncEngine(database: ValnookDatabase, clock: Clock): FxSyncEngine =
        createFxSyncCoordinator(database, clock)

    @Provides
    @Singleton
    internal fun quoteSyncEngine(database: ValnookDatabase, graph: DatabaseGraph, clock: Clock): QuoteSyncEngine =
        createQuoteSyncCoordinator(database, graph.quoteKeys, clock)

    @Provides
    @Singleton
    fun backupScheduler(@ApplicationContext context: Context): BackupScheduler =
        WorkManagerBackupScheduler(context)

    @Provides
    @Singleton
    internal fun cloudBackupCoordinator(
        @ApplicationContext context: Context,
        database: ValnookDatabase,
        graph: DatabaseGraph,
        accessProvider: CloudAccessProvider,
        scheduler: BackupScheduler
    ): CloudBackupCoordinator = createCloudBackupCoordinator(
        context, database, graph.portability, accessProvider, scheduler, images = graph.images,
        keys = graph.backupKeys)
}
