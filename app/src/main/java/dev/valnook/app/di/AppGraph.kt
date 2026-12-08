package dev.valnook.app.di

import android.content.Context
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import dev.valnook.data.database.ValnookDatabase
import dev.valnook.data.portability.AppBuildInfo
import dev.valnook.data.portability.RoomPortabilityEngine
import dev.valnook.data.repository.*
import dev.valnook.data.transaction.RoomFinancialCommands
import dev.valnook.domain.repository.*
import dev.valnook.domain.cloud.BackupScheduler
import dev.valnook.domain.cloud.CloudAccessProvider
import dev.valnook.domain.cloud.CloudBackupService
import java.time.Clock
import javax.inject.Singleton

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
    val portability: dev.valnook.domain.portability.DataPortability =
        dev.valnook.domain.portability.UnavailableDataPortability,
    val cloudBackup: CloudBackupService = dev.valnook.domain.cloud.UnavailableCloudBackupService,
    /** Real data only; demo data cannot be encrypted. */
    val encryption: dev.valnook.domain.encryption.BackupEncryptionService =
        dev.valnook.domain.encryption.UnavailableBackupEncryptionService,
    /** Card backs this device can no longer read; real data only. */
    val cardBacks: dev.valnook.domain.encryption.CardBackRecovery? = null,
    val wallet: WalletRepository? = null,
    val accountGroupWriter: AccountGroupWriter? = null,
    val walletPrivate: WalletPrivateRepository? = null,
    val fxSync: dev.valnook.domain.fx.FxRateSync = dev.valnook.domain.fx.UnavailableFxRateSync,
    /** Reads only; bills are written through [commands]. */
    val bills: BillRepository? = null,
    val billImages: dev.valnook.domain.repository.BillImageLibrary? = null,
    val billImageStorage: dev.valnook.domain.repository.BillImageStorage? = null,
    /** Real data only: demo mode shows no AI. */
    val ai: dev.valnook.domain.ai.AiService? = null,
    /** Conversations and shares; real data only, like [ai]. */
    val assistant: dev.valnook.domain.ai.AiAssistant? = null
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
    val backupKeys: dev.valnook.data.encryption.BackupKeyStore?,
    val webAdminReads: dev.valnook.domain.webadmin.WebAdminReadRepository,
    val walletPrivate: LocalWalletPrivateRepository,
    val bills: dev.valnook.domain.repository.BillRepository,
    val images: dev.valnook.data.image.BillImageStore,
    val billImages: dev.valnook.domain.repository.BillImageLibrary,
    val imageStorage: dev.valnook.domain.repository.BillImageStorage,
    val ai: dev.valnook.domain.ai.AiService,
    /** On this device only, cleared with all data. */
    val aiKeys: dev.valnook.data.ai.AiKeyStore,
    val aiChecks: dev.valnook.data.ai.AiCheckStore,
    val assistant: dev.valnook.data.ai.RoomAiAssistant
)

internal fun createDatabaseGraph(
    context: Context,
    database: ValnookDatabase,
    clock: Clock,
    buildInfo: AppBuildInfo,
    persistentPrivateCards: Boolean = true,
    /** Where AI requests go; tests script it. */
    aiTransport: dev.valnook.data.ai.AiTransport = dev.valnook.data.ai.UrlConnectionAiTransport()
): DatabaseGraph {
    val cash = RoomCash(database.cash())
    val deposits = RoomDeposits(database.deposits())
    // The device's own language, unaffected by the language chosen in this app.
    val localeManager = context.getSystemService(android.app.LocaleManager::class.java)
    val settings = RoomSettings(database, clock) {
        localeManager.systemLocales.get(0)?.language ?: java.util.Locale.getDefault().language
    }
    val images = dev.valnook.data.image.BillImageStore(billImagesDir(context, database), database, clock)
    // Backups of the real data follow this device's encryption setting; demo and test data stay plain.
    val backupKeys = if (persistentPrivateCards) dev.valnook.data.encryption.BackupKeyStore.create(context) else null
    // The key and check report belong to the device; a demo or test database gets throwaway ones.
    val aiKeys = if (persistentPrivateCards) dev.valnook.data.ai.EncryptedAiKeyStore(context) else dev.valnook.data.ai.MemoryAiKeyStore()
    val aiChecks = if (persistentPrivateCards) dev.valnook.data.ai.PreferencesAiCheckStore(context) else dev.valnook.data.ai.MemoryAiCheckStore()
    val english = { !appLanguageIsChinese(context) }
    val aiClient = dev.valnook.data.ai.AiClient(aiTransport)
    val ai = dev.valnook.data.ai.RoomAiService(database, aiKeys, aiChecks, clock, english, aiClient)
    // Conversations belong to the device like the key; a demo or test database gets a throwaway one.
    val chat = if (persistentPrivateCards) dev.valnook.data.ai.AiChatDatabase.open(context)
        else dev.valnook.data.ai.AiChatDatabase.inMemory(context)
    val aiPictures = dev.valnook.data.ai.StoreAiPictures(images)
    val bills = dev.valnook.data.repository.RoomBills(database)
    // Questions about bills count them as statistics do, at each bill's own day's rate; how assets are spread is
    // worked out as the statistics page does, from today's snapshot; billing cycles as a credit card's page counts them.
    val aiQueries = dev.valnook.data.ai.AiBillQueries(bills, dev.valnook.domain.repository.BillCounter(bills,
        settings.observeSettings(), RoomOverview(database).observeFxContext(), clock.zone), clock.zone,
        distribution = { dev.valnook.domain.calculation.AssetDistribution.calculate(RoomOverview(database).snapshot()) },
        cycles = dev.valnook.data.ai.AiCycleSource({ RoomOverview(database).snapshot().cash }, cash))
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
        instruments = RoomInstruments(database),
        cashPages = cash,
        depositPages = deposits,
        maintenance = RoomDataMaintenance(database, clock),
        portability = RoomPortabilityEngine(context, database, clock, buildInfo, keys = backupKeys,
            secureSource = backupKeys?.let { dev.valnook.data.encryption.SensitiveBackupSource(it, walletPrivate, aiKeys) }),
        backupKeys = backupKeys,
        webAdminReads = dev.valnook.data.webadmin.RoomWebAdminReadRepository(
            database, RoomOverview(database), RoomStatistics(database, clock),
            deposits, RoomInvestments(database)),
        walletPrivate = walletPrivate,
        bills = bills,
        images = images,
        billImages = dev.valnook.data.image.LocalBillImageLibrary(images,
            kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.IO)),
        imageStorage = dev.valnook.data.image.LocalBillImageStorage(images, database,
            dev.valnook.data.image.BillImagePreferences.of(context)),
        ai = ai,
        aiKeys = aiKeys,
        aiChecks = aiChecks,
        assistant = dev.valnook.data.ai.RoomAiAssistant(database, chat, ai, aiKeys, clock, english, aiPictures, aiPictures, aiClient,
            aiQueries)
    )
}

/**
 * Where a database's bill pictures live: the real database's in files/bill_images, a demo database's beside it under
 * its own name, an in-memory one's (tests) in a folder of its own in the cache, so none can touch another's files.
 */
internal fun billImagesDir(context: Context, database: ValnookDatabase): java.io.File =
    when (val name = database.openHelper.databaseName) {
        null -> java.io.File(context.cacheDir, "bill_images_memory/${System.identityHashCode(database)}")
        "valnook.db" -> java.io.File(context.filesDir, "bill_images")
        else -> java.io.File(context.filesDir, "bill_images_${name.removeSuffix(".db")}")
    }

/** The language the app shows: the one chosen in the app, else the device's. */
internal fun appLanguageIsChinese(context: Context): Boolean {
    val manager = context.getSystemService(android.app.LocaleManager::class.java)
    val locale = manager.applicationLocales.get(0) ?: manager.systemLocales.get(0) ?: java.util.Locale.getDefault()
    return locale.language == "zh"
}

internal fun currentBuildInfo(): AppBuildInfo = AppBuildInfo(
    applicationFamily = "valnook",
    appVersion = dev.valnook.app.BuildConfig.VERSION_NAME,
    appVersionCode = dev.valnook.app.BuildConfig.VERSION_CODE.toLong(),
    internalBuildRevision = dev.valnook.app.BuildConfig.INTERNAL_BUILD_ID,
    internalBuildLabel = dev.valnook.app.BuildConfig.INTERNAL_BUILD_ID,
    databaseSchemaVersion = dev.valnook.data.database.DATABASE_SCHEMA_VERSION
)

/** Kept apart from [AppModule], which device tests replace: their database has no key store anyway. */
@Module
@InstallIn(SingletonComponent::class)
internal object EncryptionModule {
    @Provides
    @Singleton
    fun backupEncryption(graph: DatabaseGraph, coordinator: dev.valnook.data.cloud.CloudBackupCoordinator):
        dev.valnook.domain.encryption.BackupEncryptionService =
        graph.backupKeys?.let { dev.valnook.data.encryption.createBackupEncryptionService(it, coordinator) }
            ?: dev.valnook.domain.encryption.UnavailableBackupEncryptionService

    /** Null where there is no key store, like the encryption service's absence above. */
    @Provides
    @Singleton
    fun cardBacks(graph: DatabaseGraph, coordinator: dev.valnook.data.cloud.CloudBackupCoordinator):
        dev.valnook.domain.encryption.CardBackRecovery? = graph.backupKeys?.let {
        dev.valnook.data.encryption.createCardBackRecovery(it, coordinator, graph.walletPrivate)
    }
}

@Module
@InstallIn(SingletonComponent::class)
object AppModule {
    @Provides
    @Singleton
    fun onboarding(@ApplicationContext context: Context): dev.valnook.app.onboarding.OnboardingStorage =
        dev.valnook.app.onboarding.OnboardingPreferences(context)

    @Provides
    @Singleton
    fun database(@ApplicationContext context: Context): ValnookDatabase = ValnookDatabase.open(context)

    @Provides
    @Singleton
    fun clock(): Clock = DeviceClock

    /**
     * The system clock in the device's current time zone, read on each use: after travelling, months and days follow
     * the new zone without restarting, as the dates shown with [java.time.ZoneId.systemDefault] already do.
     */
    private object DeviceClock : Clock() {
        override fun getZone(): java.time.ZoneId = java.time.ZoneId.systemDefault()
        override fun withZone(zone: java.time.ZoneId): Clock = system(zone)
        override fun instant(): java.time.Instant = java.time.Instant.now()
        override fun millis(): Long = System.currentTimeMillis()
    }

    @Provides
    @Singleton
    internal fun databaseGraph(
        @ApplicationContext context: Context,
        database: ValnookDatabase,
        clock: Clock
    ): DatabaseGraph = createDatabaseGraph(context, database, clock, currentBuildInfo())

    @Provides
    @Singleton
    fun cloudAccessProvider(gateway: dev.valnook.app.cloud.MicrosoftAuthorizationGateway): CloudAccessProvider = gateway

    @Provides
    @Singleton
    fun cloudAuthorization(gateway: dev.valnook.app.cloud.MicrosoftAuthorizationGateway):
        dev.valnook.feature.backup.CloudAuthorization = gateway

    @Provides
    @Singleton
    fun cloudBackupService(coordinator: dev.valnook.data.cloud.CloudBackupCoordinator): CloudBackupService = coordinator

    @Provides
    @Singleton
    fun fxSyncEngine(database: ValnookDatabase, clock: Clock): dev.valnook.data.fx.FxSyncEngine =
        dev.valnook.data.fx.createFxSyncCoordinator(database, clock)

    @Provides
    @Singleton
    fun backupScheduler(@ApplicationContext context: Context): BackupScheduler =
        dev.valnook.app.cloud.WorkManagerBackupScheduler(context)

    @Provides
    @Singleton
    internal fun cloudBackupCoordinator(
        @ApplicationContext context: Context,
        database: ValnookDatabase,
        graph: DatabaseGraph,
        accessProvider: CloudAccessProvider,
        scheduler: BackupScheduler
    ): dev.valnook.data.cloud.CloudBackupCoordinator = dev.valnook.data.cloud.createCloudBackupCoordinator(
        context, database, graph.portability, accessProvider, scheduler, images = graph.images,
        keys = graph.backupKeys)
}
