package dev.valnook.app.di

import android.app.LocaleManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.LocaleList
import android.os.Process
import android.os.SystemClock
import androidx.core.content.ContextCompat
import dagger.hilt.android.qualifiers.ApplicationContext
import dev.valnook.app.bills.RecurringPreferences
import dev.valnook.app.capture.CapturedPictures
import dev.valnook.data.recurring.RecurringBillRunner
import dev.valnook.app.onboarding.OnboardingDraft
import dev.valnook.app.onboarding.OnboardingPreferences
import dev.valnook.app.onboarding.OnboardingStorage
import dev.valnook.app.webadmin.WebBillSource
import dev.valnook.data.database.DemoDateShift
import dev.valnook.data.database.ValnookDatabase
import dev.valnook.data.encryption.SensitiveRestore
import dev.valnook.data.image.BillImagePreferences
import dev.valnook.data.portability.RoomPortabilityEngine
import dev.valnook.data.portability.StagedRestore
import dev.valnook.data.quote.CloseDates
import dev.valnook.data.repository.RoomAccountGroupWriter
import dev.valnook.data.repository.RoomStatistics
import dev.valnook.data.repository.RoomWallet
import dev.valnook.domain.calculation.CreditCycleSummary
import dev.valnook.domain.cloud.CloudBackupService
import dev.valnook.domain.cloud.UnavailableCloudBackupService
import dev.valnook.domain.encryption.BackupEncryptionService
import dev.valnook.domain.encryption.BackupUnlock
import dev.valnook.domain.encryption.CardBackRecovery
import dev.valnook.domain.encryption.UnavailableBackupEncryptionService
import dev.valnook.domain.fx.FxSyncTrigger
import dev.valnook.domain.model.AppLanguage
import dev.valnook.domain.model.CashAccount
import dev.valnook.domain.model.DomainException
import dev.valnook.domain.model.ErrorCode
import dev.valnook.domain.model.InstrumentPricePoint
import dev.valnook.domain.model.OperationResult
import dev.valnook.domain.portability.DataPortability
import dev.valnook.domain.portability.PortabilityErrorCode
import dev.valnook.domain.portability.PortabilityException
import dev.valnook.domain.portability.PortabilityProgress
import dev.valnook.domain.portability.PortableFileResult
import dev.valnook.domain.portability.RestoreChallenge
import dev.valnook.domain.portability.RestorePreview
import dev.valnook.domain.portability.RestoreResult
import dev.valnook.domain.repository.*
import dev.valnook.domain.repository.BillImageLibrary
import dev.valnook.domain.webadmin.WebAdminError
import dev.valnook.domain.webadmin.WebAdminException
import dev.valnook.domain.webadmin.WebAdminReadRepository
import dev.valnook.domain.webadmin.WebMutationReceipt
import dev.valnook.domain.webadmin.WebWriteLease
import dev.valnook.feature.ai.AiAvatars
import dev.valnook.feature.ai.AiNotices
import dev.valnook.feature.backup.CloudAuthorization
import dev.valnook.feature.backup.UnavailableCloudAuthorization
import dev.valnook.fx.DisabledFxSyncEngine
import dev.valnook.fx.FxSyncEngine
import dev.valnook.domain.quote.UnavailableQuoteSync
import dev.valnook.quote.DisabledQuoteSyncEngine
import dev.valnook.quote.QuoteSyncEngine
import dev.valnook.quote.QuoteSyncTrigger
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.security.SecureRandom
import java.time.Clock
import java.time.LocalDate
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.time.Duration.Companion.minutes
import kotlin.time.TimeSource
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

enum class DataMode { REAL, DEMO }

data class ActiveSession(val id: String, val mode: DataMode, val graph: AppGraph)

/** The first real session's id; see [AppSessionManager]. */
internal const val REAL_SESSION_ID = "real"

@Singleton
class AppSessionManager @Inject internal constructor(
    @ApplicationContext private val context: Context,
    private val realDatabaseGraph: DatabaseGraph,
    private val realDatabase: ValnookDatabase,
    private val clock: Clock,
    private val cloudCoordinator: CloudBackupService =
        UnavailableCloudBackupService,
    val cloudAuthorization: CloudAuthorization =
        UnavailableCloudAuthorization,
    val onboarding: OnboardingStorage =
        OnboardingPreferences(context),
    private val fxEngine: FxSyncEngine = DisabledFxSyncEngine,
    private val quoteEngine: QuoteSyncEngine = DisabledQuoteSyncEngine,
    private val encryption: BackupEncryptionService =
        UnavailableBackupEncryptionService,
    private val cardBacks: CardBackRecovery? = null,
) {
    /** Single non-reentrant boundary for writes, switches, and destructive maintenance. */
    private val writeMutex = Mutex()
    private val gate = object : SessionGate {
        override suspend fun <T> locked(block: suspend () -> T): T = writeMutex.withLock { block() }
        override val mobileOwnsWrites get() = writeOwner is WriteOwner.Mobile
        override fun requireCurrent(sessionId: String) = this@AppSessionManager.requireCurrent(sessionId)
        override fun requireMobileWrite(sessionId: String) = this@AppSessionManager.requireMobileWrite(sessionId)
    }
    private var demoDatabase: ValnookDatabase? = null
    private var demoDatabaseName: String? = null
    @Volatile private var demoDatabaseGraph: DatabaseGraph? = null
    private var pendingClear: PendingClear? = null
    private var pendingRestore: PendingRestore? = null
    /** A restore has asked for its code and waits for the answer. */
    private val confirmingRestore = MutableStateFlow(false)
    /** The real data's generations that background updates brought about since the web admin took over writing. */
    private val backgroundGenerations = mutableSetOf<Long>()
    private var activeFileJob: ActiveFileJob? = null
    private val recurringPrefs = RecurringPreferences.of(context)
    private val demoUnreadRecurring = MutableStateFlow(0)
    private val recurringScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val recurringMutex = Mutex()
    private var recurringTimerJob: Job? = null
    @Volatile private var inForeground = false
    @Volatile private var writeOwner: WriteOwner = WriteOwner.Mobile
    @Volatile private var webAdminReservation: WebAdminReservation? = null
    // The same every launch, so state saved before the system ended the process (the page stack, drafts) is found
    // again. Entering demo, clearing data or restoring a backup still starts a session with a new id.
    private val initialId = REAL_SESSION_ID
    @Volatile private var currentSessionId = initialId
    private val mutable = MutableStateFlow(ActiveSession(initialId, DataMode.REAL,
        bind(realDatabaseGraph, initialId, DataMode.REAL)))
    val session = mutable.asStateFlow()
    init {
        fxEngine.attach(::backgroundWrite)
        quoteEngine.attach(::backgroundWrite)
        val zoneScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        zoneScope.launch {
            syncLedgerZone(realDatabaseGraph)
            alignCloses()
        }
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            // Reconcile unreferenced ciphertext after interrupted deletion/restore; no values are decoded.
            runCatching { writeMutex.withLock { realDatabaseGraph.walletPrivate.cleanup() } }
            // Pictures of AI drafts still waiting are held first, so the sweep keeps them; old conversations go.
            runCatching { realDatabaseGraph.assistant.restorePins() }
            runCatching { realDatabaseGraph.assistant.expire() }
            // Bill pictures left by a form a crash closed, and records of files that are gone.
            runCatching { realDatabaseGraph.images.sweep() }
            // The automatic clean-up: pictures OneDrive holds that were saved here longer ago than the chosen months.
            runCatching { realDatabaseGraph.images.autoClean(BillImagePreferences.of(context)) }
            // Camera shots and pictures of the screen a closed form never read; a day old, so one taken just before
            // the app was ended stays.
            runCatching {
                val dayAgo = System.currentTimeMillis() - 24L * 60 * 60 * 1000
                File(context.cacheDir, "bill_camera").listFiles()?.filter { it.lastModified() < dayAgo }?.forEach { it.delete() }
                CapturedPictures.deleteBefore(context, dayAgo)
            }
            // Staging left by a process that died during a restore, an export or a cloud backup: plain copies of the
            // data, never used again. Only what is older than this process: a cloud backup background work started
            // meanwhile writes its snapshot here without the write lock. Not while a preview waits for confirmation
            // or a file job runs.
            runCatching {
                val started = System.currentTimeMillis() -
                    (SystemClock.elapsedRealtime() - Process.getStartElapsedRealtime())
                writeMutex.withLock {
                    if (pendingRestore == null && activeFileJob == null)
                        File(context.cacheDir, "valnook-portability").listFiles()
                            ?.filter { it.lastModified() < started }?.forEach { it.deleteRecursively() }
                }
            }
        }
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            // Passphrase copies of card backs go with backup encryption: once it is turned off, cleanup deletes them.
            var wasOn = false
            realDatabaseGraph.backupKeys?.summary?.collect { summary ->
                if (wasOn && !summary.enabled) {
                    runCatching { writeMutex.withLock { realDatabaseGraph.walletPrivate.cleanup() } }
                }
                wasOn = summary.enabled
            }
        }
    }

    /**
     * A write of the exchange rate or price update. It waits for restore, clear and other local writes, and also while
     * a restore asks for its code, which is refused once the data has moved on; a code never answered holds it for
     * [CONFIRM_WAIT] at most. The web admin's lease does not hold it: the generations it brings about are remembered
     * for [executeWebCommand] instead.
     */
    private suspend fun backgroundWrite(block: suspend () -> Unit) {
        val deadline = TimeSource.Monotonic.markNow() + CONFIRM_WAIT
        while (true) {
            withTimeoutOrNull(-deadline.elapsedNow()) { confirmingRestore.first { !it } }
            writeMutex.withLock {
                if (confirmingRestore.value && deadline.hasNotPassedNow()) return@withLock
                val audit = realDatabaseGraph.database.audit()
                val before = audit.generation()
                block()
                backgroundGenerations.addAll(before + 1..audit.generation())
                return
            }
        }
    }

    private suspend fun syncLedgerZone(target: DatabaseGraph) {
        runCatching {
            val dao = target.database.overview()
            val row = dao.settings()
            if (row != null && row.ledger_time_zone.isBlank()) {
                val device = dev.valnook.data.time.canonicalDeviceZoneId()
                dao.backfillLedgerTimeZone(device)
                target.ledgerZone.update(dev.valnook.data.time.resolveZoneId(device).first)
            } else {
                target.ledgerZone.update(dev.valnook.data.time.resolveZoneId(row?.ledger_time_zone).first)
            }
        }
    }

    /**
     * Closes are dated, and daily statistics kept, by the ledger time zone, which may have changed while the app was
     * not running, or just now.
     */
    private suspend fun alignCloses() {
        runCatching { writeMutex.withLock { CloseDates.align(realDatabaseGraph.database, realDatabaseGraph.ledgerZone.current, clock.millis()) } }
    }

    fun observeCloudState() = cloudCoordinator.observeState()
    fun observeCloudImages() = cloudCoordinator.observeImages()
    suspend fun consumeCloudBanner(eventId: String) = cloudCoordinator.consumeBanner(eventId)
    suspend fun reconcileCloudSchedule() = cloudCoordinator.reconcileSchedule()

    fun reconcileReminderSchedule() {
        dev.valnook.app.reminder.ReminderAlarmScheduler.reconcile(
            context,
            realDatabaseGraph.ledgerZone.current,
            clock.millis(),
        )
    }

    suspend fun runReminderCheck() {
        val prefs = dev.valnook.app.reminder.DeviceReminderPreferences.of(context)
        val settings = prefs.current()
        if (!settings.enabled) {
            dev.valnook.app.reminder.ReminderAlarmScheduler.cancel(context)
            return
        }
        val zone = realDatabaseGraph.ledgerZone.current
        val nowMs = clock.millis()
        if (!dev.valnook.app.reminder.ReminderNotifier.hasPermission(context)) {
            dev.valnook.app.reminder.ReminderAlarmScheduler.scheduleNext(context, nowMs, zone, settings)
            return
        }
        if (realDatabaseGraph.database.audit().maintenanceState().maintenance_in_progress) {
            dev.valnook.app.reminder.ReminderAlarmScheduler.scheduleNext(context, nowMs, zone, settings)
            return
        }
        val todayDay = dev.valnook.app.reminder.ReminderAlarmScheduler.todayEpochDay(nowMs, zone)
        val events = realDatabaseGraph.calendar.upcomingEvents(todayDay, 4)
        val planned = dev.valnook.domain.reminder.ReminderPlanner.planForDay(todayDay, events, settings)
        val sent = prefs.readSentKeys(todayDay)
        val due = planned.filter { it.dedupKey !in sent }
        val posted = dev.valnook.app.reminder.ReminderNotifier.notify(context, due)
        prefs.recordSentKeys(posted, todayDay)
        prefs.setLastCheckedEpochDay(todayDay)
        dev.valnook.app.reminder.ReminderAlarmScheduler.scheduleNext(context, nowMs, zone, settings)
    }

    /** Daily automatic exchange rates, for the real dataset only. */
    fun requestFxSync() {
        if (mutable.value.mode == DataMode.REAL) fxEngine.request(FxSyncTrigger.START)
    }

    /** The daily price update for the real data; it decides on its own whether a new trading day is due. */
    fun requestQuoteSync() {
        if (mutable.value.mode == DataMode.REAL) quoteEngine.request(QuoteSyncTrigger.START)
    }

    /** Marks the app foregrounded, runs due recurring bills, and arms the in-process timer. */
    fun onForegroundStarted() {
        inForeground = true
        requestRecurring()
    }

    /** Marks the app backgrounded and cancels the in-process recurring timer. */
    fun onForegroundStopped() {
        inForeground = false
        recurringTimerJob?.cancel()
        recurringTimerJob = null
    }

    /** Checks due recurring bills for the active session (real or demo) and reschedules the foreground timer. */
    fun requestRecurring() {
        recurringScope.launch {
            recurringMutex.withLock {
                val active = mutable.value
                val graph = if (active.mode == DataMode.REAL) realDatabaseGraph
                else demoDatabaseGraph ?: return@withLock
                val runner = RecurringBillRunner(graph.database, graph.clock) { cmd, src ->
                    if (active.mode == DataMode.REAL) {
                        var outcome: OperationResult? = null
                        backgroundWrite { outcome = graph.commands.execute(cmd, src) }
                        requireNotNull(outcome)
                    } else {
                        writeMutex.withLock {
                            requireCurrent(active.id)
                            graph.commands.execute(cmd, src)
                        }
                    }
                }
                var recordedTotal = 0
                var passes = 0
                while (passes < MAX_RECURRING_PASSES) {
                    val outcome = runCatching { runner.runDue() }.getOrNull() ?: break
                    recordedTotal += outcome.recordedCount
                    passes++
                    if (!outcome.hasMore) break
                }
                if (recordedTotal > 0 && mutable.value.id == active.id) {
                    if (active.mode == DataMode.REAL) recurringPrefs.addRecorded(recordedTotal)
                    else demoUnreadRecurring.value += recordedTotal
                }
                scheduleRecurringTimerLocked(runner, graph.clock)
            }
        }
    }

    private suspend fun scheduleRecurringTimerLocked(runner: RecurringBillRunner, targetClock: Clock) {
        recurringTimerJob?.cancel()
        recurringTimerJob = null
        if (!inForeground) return
        val nextAtMs = runCatching { runner.nextDueAtMs() }.getOrNull() ?: return
        val delayMs = (nextAtMs - targetClock.millis()).coerceIn(MIN_TIMER_DELAY_MS, MAX_TIMER_DELAY_MS)
        recurringTimerJob = recurringScope.launch {
            delay(delayMs)
            if (inForeground) requestRecurring()
        }
    }

    suspend fun enterDemo() = writeMutex.withLock {
        rejectWhenWebAdminOpen()
        if (mutable.value.mode == DataMode.DEMO) return@withLock
        if (activeFileJob != null) throw PortabilityException(
            PortabilityErrorCode.JOB_IN_PROGRESS)
        cancelPendingRestoreLocked()
        pendingClear = null
        val displayPreferences = realDatabaseGraph.settings.observeSettings().first()
        clearAbandonedDemoDatabases()
        val databaseName = "$DEMO_DATABASE_PREFIX${UUID.randomUUID()}.db"
        // The demo bills' pictures are in place before the database opens, so none is ever taken for missing.
        withContext(Dispatchers.IO) { copyDemoImages(databaseName) }
        val database = ValnookDatabase.fromAsset(context, databaseName, DEMO_DATABASE_ASSET)
        try {
            withContext(Dispatchers.IO) {
                DemoDateShift.shift(database.openHelper.writableDatabase,
                    DEMO_TODAY, LocalDate.now(clock))
            }
            val demoZone = dev.valnook.data.time.LedgerZone(realDatabaseGraph.ledgerZone.current)
            val demoClock = dev.valnook.data.time.LedgerClock({ demoZone.current }, clock::millis)
            val raw = createDatabaseGraph(context, database, demoClock, realDatabaseGraph.portability.buildInfo(),
                persistentPrivateCards = false, ledgerZone = demoZone)
            var fixtureSettings = raw.settings.observeSettings().first()
            fixtureSettings = raw.settingsWriter.applyChange(
                SaveLanguage(fixtureSettings.revision, displayPreferences.language))
            if (fixtureSettings.gainLossColors != displayPreferences.gainLossColors) {
                fixtureSettings = raw.settingsWriter.applyChange(
                    SaveGainLossColors(fixtureSettings.revision, displayPreferences.gainLossColors))
            }
            if (displayPreferences.ledgerTimeZone.isNotBlank() &&
                fixtureSettings.ledgerTimeZone != displayPreferences.ledgerTimeZone) {
                val saved = raw.settingsWriter.applyChange(
                    SaveLedgerTimeZone(fixtureSettings.revision, displayPreferences.ledgerTimeZone))
                demoZone.update(dev.valnook.data.time.resolveZoneId(saved.ledgerTimeZone).first)
            }
            val id = UUID.randomUUID().toString()
            currentSessionId = id
            demoDatabase = database
            demoDatabaseName = databaseName
            demoDatabaseGraph = raw
            demoUnreadRecurring.value = 0
            mutable.value = ActiveSession(id, DataMode.DEMO, bind(raw, id, DataMode.DEMO))
            requestRecurring()
        } catch (error: Exception) {
            database.close()
            context.deleteDatabase(databaseName)
            deleteDemoImages(databaseName)
            throw error
        }
    }

    suspend fun exitDemo() = writeMutex.withLock {
        rejectWhenWebAdminOpen()
        if (mutable.value.mode != DataMode.DEMO) return@withLock
        if (activeFileJob != null) throw PortabilityException(
            PortabilityErrorCode.JOB_IN_PROGRESS)
        cancelPendingRestoreLocked()
        pendingClear = null
        demoUnreadRecurring.value = 0
        publishRealSession()
        demoDatabase?.close()
        demoDatabaseName?.let(context::deleteDatabase)
        demoDatabaseName?.let(::deleteDemoImages)
        demoDatabaseGraph = null
        demoDatabase = null
        demoDatabaseName = null
        requestRecurring()
    }

    suspend fun issueClearChallenge(): String = writeMutex.withLock {
        rejectWhenWebOwnsWrites()
        val active = mutable.value
        if (active.mode != DataMode.REAL) throw DomainException(ErrorCode.SESSION_EXPIRED)
        rejectWhenFileJobIsActive()
        val alphabet = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789"
        val random = SecureRandom()
        val challenge = buildString { repeat(6) { append(alphabet[random.nextInt(alphabet.length)]) } }
        pendingClear = PendingClear(active.id, challenge)
        challenge
    }

    suspend fun cancelClearChallenge(challenge: String) = writeMutex.withLock {
        if (pendingClear?.challenge == challenge) pendingClear = null
    }

    suspend fun cancelPendingRestore(sessionId: String) = writeMutex.withLock {
        if (mutable.value.id == sessionId && pendingRestore?.sessionId == sessionId) {
            cancelPendingRestoreLocked()
        }
    }

    suspend fun syncPlatformLanguage(sessionId: String, language: AppLanguage) = writeMutex.withLock {
        val active = mutable.value
        if (active.id != sessionId || active.mode != DataMode.REAL) return@withLock
        val tags = when (language) {
            AppLanguage.SYSTEM -> ""
            AppLanguage.ZH_HANS -> "zh-Hans"
            AppLanguage.ENGLISH -> "en"
        }
        val localeManager = context.getSystemService(LocaleManager::class.java)
        val requested = LocaleList.forLanguageTags(tags)
        if (localeManager.applicationLocales != requested) localeManager.applicationLocales = requested
    }

    suspend fun clearRealData(challenge: String, input: String) = writeMutex.withLock {
        rejectWhenWebOwnsWrites()
        val active = mutable.value
        rejectWhenFileJobIsActive()
        val pending = pendingClear
        if (active.mode != DataMode.REAL || pending == null || pending.sessionId != active.id ||
            pending.challenge != challenge || input != challenge) {
            throw DomainException(ErrorCode.SESSION_EXPIRED)
        }
        pendingClear = null
        cancelPendingRestoreLocked()
        // Always revoke the old generation before the mutex is released, including cancellation paths.
        try {
            withContext(NonCancellable) {
                realDatabaseGraph.maintenance.clearBusinessData()
                realDatabaseGraph.images.clearAll()
                realDatabaseGraph.walletPrivate.cleanup(clearPreferences = true)
                // The AI key, its check report, the chat pictures and the price data keys belong to the device and go
                // too.
                withContext(Dispatchers.IO) {
                    realDatabaseGraph.aiKeys.destroy()
                    realDatabaseGraph.quoteKeys.destroy()
                    realDatabaseGraph.aiChecks.clear()
                    realDatabaseGraph.aiBalances.clear()
                    AiAvatars.directory(context).deleteRecursively()
                    realDatabaseGraph.assistant.clearAll()
                    AiNotices.clear(context)
                    recurringPrefs.clear()
                    dev.valnook.app.reminder.DeviceReminderPreferences.of(context).clear()
                    dev.valnook.app.reminder.ReminderAlarmScheduler.cancel(context)
                }
                withContext(Dispatchers.IO) {
                    onboarding.save(OnboardingDraft())
                }
            }
        } finally {
            syncLedgerZone(realDatabaseGraph)
            alignCloses()
            publishRealSession()
        }
    }

    private fun publishRealSession() {
        publishSession(realDatabaseGraph, DataMode.REAL)
    }

    private fun publishSession(source: DatabaseGraph, mode: DataMode) {
        val id = UUID.randomUUID().toString()
        currentSessionId = id
        mutable.value = ActiveSession(id, mode, bind(source, id, mode))
    }

    internal suspend fun reserveWebAdminServer(reservationId: String) = writeMutex.withLock {
        if (webAdminReservation != null || writeOwner !is WriteOwner.Mobile) {
            throw WebAdminException(
                WebAdminError.SESSION_BUSY)
        }
        if (activeFileJob != null || pendingRestore != null || pendingClear != null) {
            throw WebAdminException(
                WebAdminError.MAINTENANCE_ACTIVE)
        }
        webAdminReservation = WebAdminReservation(reservationId, mutable.value.mode)
    }

    internal suspend fun releaseWebAdminServer(reservationId: String) = writeMutex.withLock {
        if (webAdminReservation?.id == reservationId) webAdminReservation = null
    }

    internal suspend fun acquireWebWriteLease(webSessionId: String): WebWriteLease =
        writeMutex.withLock {
            val reservation = webAdminReservation ?: throw WebAdminException(
                WebAdminError.SESSION_EXPIRED)
            if (mutable.value.mode != reservation.mode) throw WebAdminException(
                WebAdminError.SESSION_EXPIRED)
            if (writeOwner !is WriteOwner.Mobile) throw WebAdminException(
                WebAdminError.SESSION_BUSY)
            if (activeFileJob != null || pendingRestore != null || pendingClear != null) {
                throw WebAdminException(
                    WebAdminError.MAINTENANCE_ACTIVE)
            }
            val graph = databaseGraphFor(reservation.mode)
            writeOwner = WriteOwner.Web(webSessionId)
            backgroundGenerations.clear()
            publishSession(graph, reservation.mode)
            WebWriteLease(webSessionId, graph.database.audit().generation())
        }

    internal suspend fun releaseWebWriteLease(webSessionId: String) = writeMutex.withLock {
        if ((writeOwner as? WriteOwner.Web)?.sessionId == webSessionId) {
            val reservation = webAdminReservation
            writeOwner = WriteOwner.Mobile
            if (reservation != null && mutable.value.mode == reservation.mode) {
                publishSession(databaseGraphFor(reservation.mode), reservation.mode)
            } else {
                publishRealSession()
            }
        }
    }

    internal fun webAdminReads(): WebAdminReadRepository =
        webAdminGraph().webAdminReads

    internal fun webAdminClock(): java.time.Clock = webAdminGraph().clock

    /** One instrument's recent prices in the database the web session uses, read-only. */
    internal suspend fun webAdminPriceHistory(instrumentId: Long): List<InstrumentPricePoint> =
        webAdminGraph().instruments.observePriceHistory(instrumentId).first()

    /** Bills of the database the web session uses, read-only. */
    internal fun webAdminBills(): WebBillSource =
        webAdminGraph().let { WebBillSource(it.bills, it.overview, it.settings, it.clock, it.recurring) }

    /**
     * A credit sub-account's current cycle and last statement, counted as its page in the app counts them, in the
     * database the web session uses; null when its statement day or due rule gives no cycles.
     */
    internal suspend fun webAdminCreditCycle(cash: CashAccount):
        CreditCycleSummary? {
        val profile = cash.creditProfile ?: return null
        val graph = webAdminGraph()
        return try {
            graph.cashPages.observeCreditCycleSummary(cash.id, profile, LocalDate.now(graph.clock),
                graph.clock.zone).first()
        } catch (_: DomainException) { null }
    }

    internal suspend fun previewWebAccountDeletion(webSessionId: String, accountId: Long, cashId: Long?) = writeMutex.withLock {
        requireWebOwner(webSessionId)
        webAdminGraph().commands.previewAccountDeletion(accountId, cashId)
    }

    internal suspend fun cancelWebAccountDeletion(webSessionId: String, ticket: String) = writeMutex.withLock {
        requireWebOwner(webSessionId)
        webAdminGraph().commands.cancelAccountDeletion(ticket)
    }

    internal suspend fun executeWebCommand(
        webSessionId: String,
        expectedGeneration: Long,
        command: FinancialCommand
    ): WebMutationReceipt = writeMutex.withLock {
        requireWebOwner(webSessionId)
        val graph = webAdminGraph()
        // A page made before a background update can still be saved: the command checks the revision of each record
        // it changes, so only one that was updated is refused.
        val generation = graph.database.audit().generation()
        val current = generation == expectedGeneration || (expectedGeneration < generation &&
            webAdminReservation?.mode == DataMode.REAL &&
            (expectedGeneration + 1..generation).all(backgroundGenerations::contains))
        if (!current) throw DomainException(ErrorCode.STALE_RECORD)
        val result = graph.commands.execute(command, CommandSource.WEB_ADMIN)
        WebMutationReceipt(result, graph.database.audit().generation())
    }

    internal suspend fun webOperationResult(webSessionId: String, operationId: String): OperationResult? =
        writeMutex.withLock {
            requireWebOwner(webSessionId)
            webAdminGraph().commands.operationResult(operationId)
        }

    private fun webAdminGraph(): DatabaseGraph {
        val reservation = webAdminReservation ?: throw DomainException(ErrorCode.SESSION_EXPIRED)
        if (mutable.value.mode != reservation.mode) throw DomainException(ErrorCode.SESSION_EXPIRED)
        return databaseGraphFor(reservation.mode)
    }

    private fun databaseGraphFor(mode: DataMode): DatabaseGraph = when (mode) {
        DataMode.REAL -> realDatabaseGraph
        DataMode.DEMO -> demoDatabaseGraph ?: throw DomainException(ErrorCode.SESSION_EXPIRED)
    }

    private fun bind(source: DatabaseGraph, sessionId: String, mode: DataMode): AppGraph = AppGraph(
        sessionId = sessionId,
        accounts = source.accounts,
        cash = source.cash,
        deposits = source.deposits,
        investments = source.investments,
        commands = SessionCommands(sessionId, source.commands, gate, onRecurringChanged = ::requestRecurring),
        clock = source.clock,
        overview = source.overview,
        statistics = RoomStatistics(source.database, source.clock) {
            currentSessionId == sessionId
        },
        settings = source.settings,
        settingsWriter = SessionSettingsWriter(
            sessionId, mode, source, fxEngine, gate,
            onLedgerZoneChanged = {
                requestRecurring()
                reconcileReminderSchedule()
            },
        ),
        instruments = source.instruments,
        cashPages = source.cashPages,
        depositPages = source.depositPages,
        portability = SessionPortability(sessionId, mode, source.portability),
        cloudBackup = SessionCloudBackup(sessionId, mode, cloudCoordinator, gate),
        encryption = if (mode == DataMode.REAL && encryption.available) SessionBackupEncryption(sessionId, encryption, gate)
            else UnavailableBackupEncryptionService,
        cardBacks = if (mode == DataMode.REAL) cardBacks?.let { SessionCardBacks(sessionId, it, gate) } else null,
        fxSync = SessionFxSync(sessionId, mode, fxEngine, gate),
        quoteSync = if (mode == DataMode.REAL) quoteEngine.actions { block -> gate.mobileWrite(sessionId) { block() } }
            else UnavailableQuoteSync,
        bills = source.bills,
        recurring = source.recurring,
        calendar = source.calendar,
        unreadRecurringRecorded = if (mode == DataMode.REAL) recurringPrefs.unreadRecorded else demoUnreadRecurring.asStateFlow(),
        consumeUnreadRecurring = {
            if (mode == DataMode.REAL) recurringPrefs.consumeUnread() else demoUnreadRecurring.value = 0
        },
        requestRecurringRun = ::requestRecurring,
        billImageStorage = source.imageStorage,
        ai = if (mode == DataMode.REAL) source.ai else null,
        assistant = if (mode == DataMode.REAL) source.assistant else null,
        billImages = object : BillImageLibrary by source.billImages {
            // Pictures come back from OneDrive only for the real data, through this session's checks.
            override suspend fun fetch(keys: Collection<String>): Int = if (mode != DataMode.REAL) 0 else
                runCatching { SessionCloudBackup(sessionId, mode, cloudCoordinator, gate).fetchImages(keys) }.getOrDefault(0)
        },
        wallet = SessionWallet(sessionId, RoomWallet(source.database, source.clock),
            { source.walletPrivate.cleanup() }, gate),
        walletPrivate = if (mode == DataMode.DEMO) null else SessionWalletPrivate(sessionId, source.walletPrivate, gate),
        accountGroupWriter = SessionAccountGroupWriter(sessionId,
            RoomAccountGroupWriter(source.database, source.clock, source.commands), gate),
        ledgerZone = source.ledgerZone.flow,
    )

    private fun clearAbandonedDemoDatabases() {
        context.databaseList().filter { it.startsWith(DEMO_DATABASE_PREFIX) }.forEach(context::deleteDatabase)
        context.filesDir.listFiles { file -> file.name.startsWith("bill_images_$DEMO_DATABASE_PREFIX") }
            ?.forEach { it.deleteRecursively() }
    }

    /** The bundled demo bills' pictures, into the folder [billImagesDir] gives this demo database. */
    private fun copyDemoImages(databaseName: String) {
        val target = File(context.filesDir, "bill_images_${databaseName.removeSuffix(".db")}")
        target.mkdirs()
        context.assets.list(DEMO_IMAGES_ASSET).orEmpty().forEach { name ->
            context.assets.open("$DEMO_IMAGES_ASSET/$name").use { input ->
                File(target, name).outputStream().use { input.copyTo(it) }
            }
        }
    }

    /** A demo database's pictures go with it. */
    private fun deleteDemoImages(databaseName: String) {
        File(context.filesDir, "bill_images_${databaseName.removeSuffix(".db")}").deleteRecursively()
    }

    private inner class SessionPortability(
        private val sessionId: String,
        private val mode: DataMode,
        private val engine: RoomPortabilityEngine
    ) : DataPortability {
        override val backupAndRestoreAllowed: Boolean = mode == DataMode.REAL

        override suspend fun createBackup(
            backupId: String,
            output: OutputStream,
            progress: (PortabilityProgress) -> Unit
        ): PortableFileResult = fileJob(sessionId) {
            requireReal()
            engine.createBackup(backupId, output, progress)
        }

        override suspend fun prepareRestore(
            input: InputStream,
            sourceName: String,
            progress: (PortabilityProgress) -> Unit
        ): RestorePreview = prepareRestore(input, sourceName, null, null, progress)

        override suspend fun prepareRestore(
            input: InputStream,
            sourceName: String,
            unlock: BackupUnlock?,
            cloudKeyFile: ByteArray?,
            progress: (PortabilityProgress) -> Unit
        ): RestorePreview = fileJob(sessionId) {
            requireReal()
            val staged = engine.prepareRestore(input, sourceName, unlock, cloudKeyFile, progress)
            try {
                writeMutex.withLock {
                    requireCurrent(sessionId)
                    cancelPendingRestoreLocked()
                    pendingRestore = PendingRestore(sessionId, staged)
                }
            } catch (error: Throwable) {
                engine.close(staged)
                throw error
            }
            engine.preview(staged)
        }

        override suspend fun issueRestoreChallenge(candidateId: String): RestoreChallenge =
            writeMutex.withLock {
                requireMobilePortability(sessionId)
                requireReal()
                val pending = pendingRestore?.takeIf {
                    it.sessionId == sessionId && it.staged.candidateId == candidateId
                } ?: expired()
                val generation = engine.generation()
                pending.staged = pending.staged.copy(generationAtPreview = generation)
                val challenge = randomChallenge()
                pending.challenge = challenge
                pending.challengeGeneration = generation
                confirmingRestore.value = true
                RestoreChallenge(candidateId, challenge)
            }

        override suspend fun commitRestore(
            candidateId: String,
            challenge: String,
            confirmation: String,
            progress: (PortabilityProgress) -> Unit
        ): RestoreResult = writeMutex.withLock {
            requireMobilePortability(sessionId)
            requireReal()
            val pending = pendingRestore?.takeIf {
                it.sessionId == sessionId && it.staged.candidateId == candidateId
            } ?: expired()
            val expected = pending.challenge
            pending.challenge = null
            confirmingRestore.value = false
            if (expected == null || expected != challenge) expired()
            if (confirmation != expected) throw PortabilityException(
                PortabilityErrorCode.CONFIRMATION_MISMATCH)
            if (engine.generation() != pending.challengeGeneration) {
                throw PortabilityException(
                    PortabilityErrorCode.STALE_PREVIEW)
            }
            val result = engine.commitRestore(pending.staged, progress)
            withContext(NonCancellable) {
                // The service keys and card back copies an encrypted backup carried. Before the cleanup, which would
                // otherwise drop key files kept for older copies.
                runCatching {
                    SensitiveRestore(realDatabaseGraph.walletPrivate,
                        realDatabaseGraph.aiKeys, realDatabaseGraph.quoteKeys) { provider ->
                        realDatabaseGraph.database.quotes().forgetKeyCheck(provider.name)
                    }.afterCommit(pending.staged)
                }
                // FK cascades have already invalidated all local card identities transactionally.
                runCatching { realDatabaseGraph.walletPrivate.cleanup() }
                // The restored AI settings may name the same base URL; balances still need a consent given here.
                realDatabaseGraph.aiBalances.clear()
                engine.close(pending.staged)
                pendingRestore = null
                syncLedgerZone(realDatabaseGraph)
                runCatching {
                    CloseDates.align(realDatabaseGraph.database, realDatabaseGraph.ledgerZone.current, clock.millis())
                }
                publishRealSession()
                cloudCoordinator.reconcileSchedule()
                requestRecurring()
                reconcileReminderSchedule()
            }
            // Which of the restored bills' pictures OneDrive holds, so they show as there to fetch, not as missing.
            CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
                runCatching { cloudCoordinator.refreshImages() }
            }
            result
        }

        override suspend fun cancelRestore(candidateId: String) = writeMutex.withLock {
            val pending = pendingRestore
            if (pending != null && pending.sessionId == sessionId && pending.staged.candidateId == candidateId) {
                cancelPendingRestoreLocked()
            }
        }

        override suspend fun exportWorkbook(
            reportId: String,
            language: AppLanguage,
            demo: Boolean,
            output: OutputStream,
            progress: (PortabilityProgress) -> Unit
        ): PortableFileResult = fileJob(sessionId) {
            if (demo != (mode == DataMode.DEMO)) expired()
            engine.exportWorkbook(reportId, language, demo, output, progress)
        }

        private fun requireReal() {
            if (mode != DataMode.REAL) throw PortabilityException(
                PortabilityErrorCode.DEMO_RESTRICTED)
        }
    }

    private suspend fun <T> fileJob(sessionId: String, block: suspend () -> T): T {
        val jobId = writeMutex.withLock {
            requireMobilePortability(sessionId)
            if (activeFileJob != null) throw PortabilityException(
                PortabilityErrorCode.JOB_IN_PROGRESS)
            UUID.randomUUID().toString().also { activeFileJob = ActiveFileJob(it, sessionId) }
        }
        try {
            return block().also { writeMutex.withLock { requireMobilePortability(sessionId) } }
        } finally {
            writeMutex.withLock { if (activeFileJob?.id == jobId) activeFileJob = null }
        }
    }

    private fun cancelPendingRestoreLocked() {
        pendingRestore?.let { it.engineClose() }
        pendingRestore = null
        confirmingRestore.value = false
    }

    private fun PendingRestore.engineClose() = realDatabaseGraph.portability.close(staged)

    private fun randomChallenge(): String {
        val alphabet = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789"
        val random = SecureRandom()
        return buildString { repeat(6) { append(alphabet[random.nextInt(alphabet.length)]) } }
    }

    private fun expired(): Nothing = throw PortabilityException(
        PortabilityErrorCode.SESSION_EXPIRED)

    private fun requireCurrent(sessionId: String) {
        if (mutable.value.id != sessionId) throw DomainException(ErrorCode.SESSION_EXPIRED)
    }

    private fun requireMobileWrite(sessionId: String) {
        if (writeOwner !is WriteOwner.Mobile) throw DomainException(ErrorCode.WEB_ADMIN_ACTIVE)
        requireCurrent(sessionId)
    }

    private fun requireMobilePortability(sessionId: String) {
        if (writeOwner !is WriteOwner.Mobile) throw PortabilityException(
            PortabilityErrorCode.WEB_ADMIN_ACTIVE)
        requireCurrent(sessionId)
    }

    private fun requireWebOwner(webSessionId: String) {
        if ((writeOwner as? WriteOwner.Web)?.sessionId != webSessionId) {
            throw DomainException(ErrorCode.SESSION_EXPIRED)
        }
    }

    private fun rejectWhenWebOwnsWrites() {
        if (writeOwner !is WriteOwner.Mobile) throw DomainException(ErrorCode.WEB_ADMIN_ACTIVE)
    }

    private fun rejectWhenWebAdminOpen() {
        if (webAdminReservation != null || writeOwner !is WriteOwner.Mobile) {
            throw DomainException(ErrorCode.WEB_ADMIN_ACTIVE)
        }
    }

    private fun rejectWhenFileJobIsActive() {
        if (activeFileJob != null) throw PortabilityException(
            PortabilityErrorCode.JOB_IN_PROGRESS)
    }

    private data class PendingClear(val sessionId: String, val challenge: String)
    private data class WebAdminReservation(val id: String, val mode: DataMode)
    private sealed interface WriteOwner {
        data object Mobile : WriteOwner
        data class Web(val sessionId: String) : WriteOwner
    }
    private data class ActiveFileJob(val id: String, val sessionId: String)
    private data class PendingRestore(
        val sessionId: String,
        var staged: StagedRestore,
        var challenge: String? = null,
        var challengeGeneration: Long = -1
    )

    companion object {
        /** The day the bundled demo dataset was made as "today"; entering the demo moves it onto the real today. */
        val DEMO_TODAY: LocalDate = LocalDate.of(2026, 11, 21)
        private const val DEMO_DATABASE_ASSET = "database/valnook-demo-v30.db"
        private const val DEMO_IMAGES_ASSET = "database/demo-bill-images"
        private const val DEMO_DATABASE_PREFIX = "valnook-demo-"
        /** How long a restore's unanswered code holds up background updates. */
        private val CONFIRM_WAIT = 10.minutes
        private const val MAX_RECURRING_PASSES = 5
        private const val MIN_TIMER_DELAY_MS = 1_000L
        private const val MAX_TIMER_DELAY_MS = 24L * 60 * 60 * 1000
    }
}
