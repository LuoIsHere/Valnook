package dev.valnook.app

import android.content.Context
import androidx.room.Room
import dagger.Module
import dagger.Provides
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import dagger.hilt.testing.TestInstallIn
import dev.valnook.app.di.AppModule
import dev.valnook.app.di.DatabaseGraph
import dev.valnook.app.di.createDatabaseGraph
import dev.valnook.app.di.currentBuildInfo
import dev.valnook.data.database.ValnookDatabase
import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import javax.inject.Singleton
import dev.valnook.domain.cloud.CloudAccessProvider
import dev.valnook.domain.cloud.CloudAccessResult
import dev.valnook.domain.cloud.CloudBackupService
import dev.valnook.domain.cloud.BackupScheduler
import dev.valnook.feature.backup.CloudAuthorization
import dev.valnook.feature.backup.UnavailableCloudAuthorization

@Module
@TestInstallIn(components = [SingletonComponent::class], replaces = [AppModule::class])
object TestModule {
    @Provides
    @Singleton
    fun onboarding(@ApplicationContext context: Context): dev.valnook.app.onboarding.OnboardingStorage =
        dev.valnook.app.onboarding.OnboardingPreferences(context.getSharedPreferences("onboarding-session-fixture", 0)).apply {
            save(dev.valnook.app.onboarding.OnboardingDraft(step = dev.valnook.app.onboarding.OnboardingStep.LEGACY))
        }

    /** This version's release notes count as seen, so they cover no other test's screen; their own tests clear it. */
    @Provides
    @Singleton
    fun appUpdates(@ApplicationContext context: Context): dev.valnook.app.update.AppUpdatePreferences {
        val prefs = context.getSharedPreferences("app-updates-fixture", 0)
        prefs.edit().clear().commit()
        return dev.valnook.app.update.AppUpdatePreferences(prefs).apply { markSeen(BuildConfig.VERSION_NAME) }
    }

    /** Never GitHub: each test scripts the answer. */
    @Provides
    @Singleton
    fun scriptedUpdates(): ScriptedUpdateSource = ScriptedUpdateSource()

    @Provides
    fun updateSource(scripted: ScriptedUpdateSource): dev.valnook.domain.update.UpdateSource = scripted

    @Provides
    @Singleton
    fun database(@ApplicationContext context: Context): ValnookDatabase =
        Room.inMemoryDatabaseBuilder(context, ValnookDatabase::class.java)
            .addCallback(ValnookDatabase.seed).addCallback(ValnookDatabase.defaults)
            // Fixture history must precede the fixed October 3 test clock, not the host date.
            // 测试内存库的历史起点必须早于固定测试时钟，不能使用宿主机日期。
            .addCallback(object : androidx.room.RoomDatabase.Callback() {
                override fun onCreate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
                    val baseline = java.time.LocalDate.of(2026, 10, 1)
                    db.execSQL("UPDATE statistics_state SET baseline_at_ms=?,earliest_invalidated_epoch_day=? WHERE id=1",
                        arrayOf(baseline.atStartOfDay(ZoneId.of("Asia/Hong_Kong")).toInstant().toEpochMilli(), baseline.toEpochDay()))
                    // Tests find controls by their Chinese text. With "follow the system" the root would reset the
                    // app language to the device's, so the fixture chooses Simplified Chinese (see HiltTestRunner).
                    db.execSQL("INSERT INTO app_settings(id,base_currency,revision,language,gain_loss_scheme,navigation_order," +
                        "navigation_visible,ledger_time_zone) VALUES(1,NULL,0,'ZH_HANS','GREEN_GAIN'," +
                        "'BILLS,ACCOUNTS,WALLET,INVESTMENTS,STATISTICS,SETTINGS'," +
                        "'ACCOUNTS,WALLET,INVESTMENTS,STATISTICS,SETTINGS','Asia/Hong_Kong')")
                }
            })
            .build()

    @Provides
    @Singleton
    fun ledgerZone(): dev.valnook.data.time.LedgerZone = dev.valnook.data.time.LedgerZone(ZoneId.of("Asia/Hong_Kong"))

    @Provides
    @Singleton
    fun clock(): Clock = Clock.fixed(
        Instant.parse("2026-10-03T04:00:00Z"),
        ZoneId.of("Asia/Hong_Kong"),
    )

    @Provides
    @Singleton
    @dev.valnook.app.di.DeviceZone
    fun deviceClock(clock: Clock): Clock = clock

    @Provides
    @Singleton
    internal fun databaseGraph(@ApplicationContext context: Context, database: ValnookDatabase, clock: Clock,
        ledgerZone: dev.valnook.data.time.LedgerZone): DatabaseGraph =
        createDatabaseGraph(context, database, clock, currentBuildInfo(), persistentPrivateCards = false,
            aiTransport = ScriptedAiTransport, ledgerZone = ledgerZone).also { TestGraphs.real = it }

    @Provides @Singleton fun cloudAccessProvider(): CloudAccessProvider = CloudAccessProvider { CloudAccessResult.Unavailable }
    @Provides @Singleton fun backupScheduler(): BackupScheduler = object : BackupScheduler {
        override suspend fun replace(nextDueAtUtcMs: Long, referenceUtcMs: Long, cycleId: String, dataGeneration: Long,
            connectionGeneration: Long, scheduleGeneration: Long) = Unit
        override suspend fun cancel() = Unit
    }
    @Provides @Singleton internal fun cloudBackupCoordinator(@ApplicationContext context: Context,
        database: ValnookDatabase, graph: DatabaseGraph, access: CloudAccessProvider,
        scheduler: BackupScheduler): dev.valnook.data.cloud.CloudBackupCoordinator =
        dev.valnook.data.cloud.createCloudBackupCoordinator(context, database, graph.portability, access, scheduler)
    @Provides @Singleton fun cloudBackupService(
        coordinator: dev.valnook.data.cloud.CloudBackupCoordinator): CloudBackupService = coordinator
    @Provides @Singleton fun cloudAuthorization(): CloudAuthorization = UnavailableCloudAuthorization
    // UI tests never go online; automatic rates stay inert unless a test supplies its own engine.
    @Provides @Singleton fun fxSyncEngine(): dev.valnook.fx.FxSyncEngine = dev.valnook.fx.DisabledFxSyncEngine
    @Provides @Singleton fun quoteSyncEngine(): dev.valnook.quote.QuoteSyncEngine = TestQuoteEngine
}

/**
 * The price data engine UI tests get: inert, unless a test puts its own in [engine] before injecting, which the new
 * session then uses. A test that sets it puts [dev.valnook.quote.DisabledQuoteSyncEngine] back afterwards.
 */
internal object TestQuoteEngine : dev.valnook.quote.QuoteSyncEngine {
    @Volatile var engine: dev.valnook.quote.QuoteSyncEngine = dev.valnook.quote.DisabledQuoteSyncEngine
    override fun observeStatus() = engine.observeStatus()
    override fun observeNotice() = engine.observeNotice()
    override fun consumeNotice(id: String) = engine.consumeNotice(id)
    override fun observeGaps() = engine.observeGaps()
    override fun attach(gate: dev.valnook.quote.QuoteWriteGate) = engine.attach(gate)
    override fun request(trigger: dev.valnook.quote.QuoteSyncTrigger) = engine.request(trigger)
    override suspend fun sync(trigger: dev.valnook.quote.QuoteSyncTrigger) = engine.sync(trigger)
    override fun actions(gate: dev.valnook.quote.QuoteWriteGate) = engine.actions(gate)
}

/** The test's real database graph, for what pages cannot reach (the AI check report). */
internal object TestGraphs { lateinit var real: DatabaseGraph }
