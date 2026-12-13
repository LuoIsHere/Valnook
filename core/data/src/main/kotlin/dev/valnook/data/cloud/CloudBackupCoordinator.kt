package dev.valnook.data.cloud

import android.content.Context
import androidx.room.withTransaction
import dev.valnook.data.database.CloudBackupAttemptEntity
import dev.valnook.data.database.CloudBackupIndexEntity
import dev.valnook.data.database.CloudBackupStateEntity
import dev.valnook.data.database.ValnookDatabase
import dev.valnook.data.portability.BackupContract
import dev.valnook.data.portability.RoomPortabilityEngine
import dev.valnook.domain.cloud.*
import dev.valnook.domain.encryption.EncryptionError
import dev.valnook.domain.encryption.EncryptionException
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest
import java.time.Instant
import java.time.format.DateTimeFormatter
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import dev.valnook.domain.coroutines.runCatchingCancellable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import dev.valnook.crypto.BackupContainer
import dev.valnook.crypto.ContainerKind
import dev.valnook.crypto.KeyDecision
import dev.valnook.crypto.KeyDecisions
import dev.valnook.crypto.KeyFile
import dev.valnook.crypto.KeyPauseReason
import dev.valnook.crypto.RemoteKeyFile
import dev.valnook.data.encryption.BackupKeyStore
import dev.valnook.data.encryption.CachedKeyFile
import dev.valnook.data.encryption.KeyOperation
import dev.valnook.data.encryption.RestoredKeys
import kotlinx.coroutines.withContext

/** How long this app's copy may stay unverified before rotation removes it: longer than any upload and check. */
internal const val UNVERIFIED_COPY_GRACE_MS = 3L * 24 * 60 * 60 * 1000

class CloudBackupCoordinator internal constructor(
    context: Context,
    private val database: ValnookDatabase,
    private val portability: RoomPortabilityEngine,
    private val accessProvider: CloudAccessProvider,
    private val drive: CloudDriveApi,
    private val scheduler: BackupScheduler,
    private val networkClock: NetworkUtcClock,
    private val network: NetworkAvailability,
    /** The bill picture files; without it backups leave pictures alone. */
    private val images: dev.valnook.data.image.BillImageStore? = null,
    /** Backup encryption of the real data; without it backups stay plain and the key file is never read. */
    private val keys: BackupKeyStore? = null
) : CloudBackupService {
    private val appContext = context.applicationContext
    private val store = PersistentCloudBackupStore(database)
    /**
     * Held by a backup run, by key operations and by a restore that brings a key ([BackupKeyStore.changes], so all
     * three exclude each other). A run skips when another run holds it.
     */
    private val runLock = keys?.changes ?: Mutex()

    /**
     * Set while a backup run is on its way, from before it waits for [runLock] until it ends. A second run ends at
     * once instead of repeating the first; a key change or restore holding the lock only makes a run wait.
     */
    private val cycleRunning = AtomicBoolean(false)
    /** Set while the run holding [runLock] is a manual one, which a schedule change leaves running. */
    @Volatile private var manualRunning = false
    private val imageProgress = kotlinx.coroutines.flow.MutableStateFlow(CloudImageStatus())
    /** One picture transfer at a time: a backup's upload or a fetch. */
    private val imageTransfer = kotlinx.coroutines.sync.Mutex()
    @Volatile private var imageStop = false
    private val imagePrefs = appContext.getSharedPreferences("valnook_cloud_images", Context.MODE_PRIVATE)
    private val noticeRead = kotlinx.coroutines.flow.MutableStateFlow(imagePrefs.getBoolean("notice_read", false))

    init {
        val move = imagePrefs.getString("move_way", null)
            ?.let { way -> CloudImageMove.entries.firstOrNull { it.name == way } }
        if (move != null) {
            imageProgress.value = CloudImageStatus(toMove = imagePrefs.getInt("move_left", 0), move = move)
        }
    }

    /** What a backup's move between pools left for the next ones: [left] pictures to move the way [move] says. */
    private fun recordMove(left: Int, move: CloudImageMove) {
        val kept = saveMoveLeft(left, move)
        imageProgress.update { it.copy(moving = null, toMove = kept, move = move.takeIf { kept > 0 }) }
    }

    /**
     * Keeps [left] for the next app start, also while a move goes on, so a run stopped or killed half way still leaves
     * its count. Returns it, never below zero.
     */
    private fun saveMoveLeft(left: Int, move: CloudImageMove): Int {
        val kept = left.coerceAtLeast(0)
        imagePrefs.edit().putInt("move_left", kept).putString("move_way", move.name.takeIf { kept > 0 }).apply()
        return kept
    }
    private val cloudRoot = File(appContext.cacheDir, "valnook-cloud").also(::secureDirectory)
    // One coordinator per process, made before anything runs: a download staged for a restore by a process that
    // died is never released, so it goes now.
    private val restoreRoot = File(cloudRoot, "restore").also(::secureDirectory)
        .also { root -> root.listFiles()?.forEach { it.deleteRecursively() } }
    override val cloudAllowed: Boolean = true

    init {
        images?.readablePools = ::readableImagePools
    }

    /**
     * The encrypted picture folders this device can read, by image key id: those of the image keys in its key file,
     * while encryption is on here and the root key is at hand, and those of image keys retired here whose pictures
     * are on their way back. Pictures whose cloud copy is elsewhere stay on the device.
     */
    private fun readableImagePools(): Set<String> {
        val keys = keys ?: return emptySet()
        val retired = keys.retiredIds().mapTo(mutableSetOf()) { it.hex }
        if (!keys.enabled || keys.root()?.also { it.close() } == null) return retired
        return retired + keys.cache()?.parsed()?.imageKeyIds?.map { it.hex }.orEmpty()
    }

    override fun observeState(): Flow<CloudBackupRuntimeState> =
        combine(store.observe(), store.observeIndex(), keys?.summary ?: flowOf(null)) { state, backups, _ ->
            state.toDomain(backups)
        }

    /** Runs [block] while no backup runs, waiting for one that does; key operations use it. */
    internal suspend fun <T> exclusive(block: suspend () -> T): T = runLock.withLock { block() }

    /**
     * The connected OneDrive folder, for the backup key file and the backups in it. Only used while [exclusive] or a
     * backup run holds the run lock, except to [read] the key file for a first look that decides nothing.
     */
    internal inner class KeyFolder(private val token: String, val folderId: String) {
        suspend fun read(): RemoteKeyFileBlob? = drive.readKeyFile(token, folderId)
        suspend fun create(bytes: ByteArray): String = drive.createKeyFile(token, folderId, bytes) {}
        suspend fun replace(bytes: ByteArray, eTag: String): String = drive.replaceKeyFile(token, folderId, bytes, eTag) {}
        suspend fun backups(): List<RemoteBackupFile> = listManaged(token, folderId)

        /**
         * Whether the folder holds a backup with root key [keyId] that this device uploaded and checked byte for byte.
         * A backup only marked verified, by another device or by hand, does not count.
         */
        suspend fun checkedHere(keyId: String): Boolean = backups().any { file ->
            val attemptId = file.properties["attemptId"]
            file.properties["verificationState"] == "verified" && file.properties["keyId"] == keyId &&
                attemptId != null && store.attempt(attemptId)?.let {
                    it.state == BackupAttemptState.SUCCEEDED.name && it.drive_file_id == file.id &&
                        it.folder_id == folderId && it.provider == drive.provider.name &&
                        it.archive_sha256 == file.properties["archiveSha256"]
                } == true
        }

        /**
         * Deletes [backups] from OneDrive, each on its own, then refreshes the saved list. One OneDrive refuses for
         * good (its directory holds a file the user put there, it changed meanwhile) is left where it is, so it never
         * holds up the rest. Throws the first failure worth trying again (no network, a server error) once the others
         * had their turn.
         */
        suspend fun trash(backups: List<RemoteBackupFile>) {
            var retry: Exception? = null
            backups.forEach { backup ->
                try {
                    if (backup.properties["verificationState"] == "verified") drive.trash(token, backup.id) {}
                    else drive.trashUnverified(token, backup.id) {}
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    if (passing(error) && retry == null) retry = error
                }
            }
            if (backups.isNotEmpty()) runCatching { refreshWithToken(token) }
            retry?.let { throw it }
        }
    }

    /** Whether the device has a network now; says nothing of OneDrive itself. */
    internal fun online(): Boolean = network.connected()

    /** Whether a OneDrive folder is connected, online or not. */
    internal suspend fun folderConnected(): Boolean = store.state().let {
        it.provider == drive.provider.name && it.folder_id != null && it.account_reference != null
    }

    /**
     * The connected folder, or null while not connected or offline. Throws [CloudBackupException] when access to the
     * account fails.
     */
    internal suspend fun keyFolder(): KeyFolder? {
        val state = store.state()
        if (state.provider != drive.provider.name || state.folder_id == null || state.account_reference == null ||
            !network.connected()) return null
        keys?.connectedTo(state.folder_id)
        return KeyFolder(requireAccess(state.account_reference), state.folder_id)
    }

    /** A failure that may pass on another try: no network, a server error, a session to renew. */
    private fun passing(error: Exception): Boolean = when (error) {
        is IOException -> true
        is DriveRequestException -> error.statusCode.let { it == null || it >= 500 || it in setOf(401, 408, 429) }
        is CloudBackupException -> error.error in setOf(CloudBackupError.NO_NETWORK, CloudBackupError.RATE_LIMITED,
            CloudBackupError.AUTH_REQUIRED, CloudBackupError.SESSION_EXPIRED)
        else -> false
    }

    /**
     * Finishes a key switch a failure or kill cut short, then applies a key that a committed restore brought, or drops
     * one whose restore did not commit when [dropUncommitted] (only when no restore can be under way). The caller
     * holds the run lock, or nothing else runs.
     */
    internal suspend fun settleKeys(dropUncommitted: Boolean) {
        val keys = keys ?: return
        keys.resumeSwitch(System.currentTimeMillis())
        RestoredKeys.settle(keys, database.audit().maintenanceState().last_restore_attempt_id,
            System.currentTimeMillis(), dropUncommitted)
    }

    /**
     * Unfinished key file steps, run before each backup run decides on the key file ([inRun] true) and after each
     * verified backup. Set by the encryption service; failures are left for the next time.
     */
    internal var keySteps: (suspend (folder: KeyFolder, inRun: Boolean) -> Unit)? = null

    /**
     * Set by the encryption service: tries the key file steps left waiting for OneDrive once more; true while any
     * still wait.
     */
    internal var keyResume: (suspend () -> Boolean)? = null

    /** Key file steps wait for OneDrive: [runKeySync] runs as background work once the network is there. */
    internal suspend fun syncKeysLater() = scheduler.syncKeysWhenOnline()

    /**
     * The background work [syncKeysLater] asked for. True when key file steps still wait and it should be tried again
     * later.
     */
    suspend fun runKeySync(): Boolean = keyResume?.invoke() ?: false

    /** Runs [keySteps]; returns why they failed, null when they went through or there are none. */
    private suspend fun runKeySteps(token: String, folderId: String): Exception? {
        val steps = keySteps ?: return null
        return try {
            steps(KeyFolder(token, folderId), true)
            null
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            error
        }
    }

    /** A key problem was dealt with: a key pause ends and automatic backups are scheduled again. */
    internal suspend fun keyPauseResolved() {
        val now = networkClock.nowUtcMs() ?: System.currentTimeMillis()
        val next = store.updateReturning { current ->
            if (current.pause_reason !in KEY_PAUSES) return@updateReturning current to null
            current.copy(
                pause_reason = BackupPauseReason.NONE.name,
                schedule_generation = current.schedule_generation + 1,
                next_due_at_utc_ms = if (current.automatic_enabled) safeAddHours(now, current.interval_hours) else null,
                scheduled_cycle_id = if (current.automatic_enabled) UUID.randomUUID().toString() else null,
                attempt_state = BackupAttemptState.IDLE.name,
                latest_error = null,
                updated_at_ms = now
            ).let { it to it }
        } ?: return
        if (next.next_due_at_utc_ms != null) scheduleExisting(next, now)
    }

    override suspend fun reconcileSchedule() {
        reconcileRestorePause()
        val state = store.state()
        if (state.provider != drive.provider.name || !state.automatic_enabled || state.pause_reason != BackupPauseReason.NONE.name ||
            state.folder_id == null || state.next_due_at_utc_ms == null) {
            scheduler.cancel()
            return
        }
        // A run in progress schedules what comes next when it ends.
        if (cycleRunning.get()) return
        val now = try {
            trustedNow(state)
        } catch (error: CloudBackupException) {
            val status = if (error.error == CloudBackupError.AUTH_REQUIRED)
                BackupAttemptState.AUTH_REQUIRED else BackupAttemptState.WAITING_NETWORK_TIME
            markWaiting(status, error.error)
            return
        } ?: run {
            markWaiting(BackupAttemptState.WAITING_NETWORK_TIME, CloudBackupError.NETWORK_TIME_UNAVAILABLE)
            return
        }
        if (!network.connected() && now >= state.next_due_at_utc_ms) {
            markWaiting(BackupAttemptState.WAITING_NETWORK, CloudBackupError.NO_NETWORK)
        }
        scheduleExisting(state, now)
    }

    /**
     * At app start, before anything else runs: a key a cloud restore brought is applied when that restore committed,
     * and dropped when it did not; then the schedule is brought up to date. A backup shown in progress with no run in
     * this process was cut short by the end of the last one: it shows as cancelled, like any other cut short, until
     * its work runs again.
     */
    suspend fun initialize() {
        if (!cycleRunning.get()) releaseProgress()
        try {
            settleKeys(dropUncommitted = true)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // The key stays waiting with its progress; the next backup run or start applies it. Failing here would
            // end the process at every start.
        }
        reconcileSchedule()
    }

    override suspend fun connect(grant: CloudAuthorizationGrant) {
        if (grant.provider != drive.provider || grant.accessToken.isBlank()) {
            throw CloudBackupException(CloudBackupError.AUTH_FAILED)
        }
        val before = store.state()
        val (account, folder) = try {
            drive.currentUser(grant.accessToken) to drive.resolveOrCreateFolder(grant.accessToken)
        } catch (error: DriveRequestException) {
            throw mapDrive(error, CloudBackupError.AUTH_FAILED)
        }
        if (account.accountReference.isBlank() || account.accountDisplay.isBlank()) {
            throw CloudBackupException(CloudBackupError.AUTH_FAILED)
        }
        val now = runCatchingCancellable { trustedNow(grant.accessToken) }.getOrNull()
            ?: System.currentTimeMillis()
        store.updateClearingIndex { current ->
            if (current.connection_generation != before.connection_generation) stale()
            current.copy(
            provider = drive.provider.name,
            account_reference = grant.accountReference ?: account.accountReference,
            account_display = account.accountDisplay,
            folder_id = folder.id,
            connection_generation = current.connection_generation + 1,
            schedule_generation = current.schedule_generation + 1,
            next_due_at_utc_ms = null,
            scheduled_cycle_id = null,
            automatic_enabled = false,
            last_success_at_utc_ms = null,
            last_attempt_at_utc_ms = null,
            cleanup_incomplete = false,
            attempt_state = BackupAttemptState.IDLE.name,
            latest_error = null,
            pending_banner_event_id = null,
            pending_banner_error = null,
            backups_refreshed_at_utc_ms = null,
            pause_reason = withoutKeyPause(current.pause_reason),
            updated_at_ms = now
        ) }
        keys?.connectedTo(folder.id)
        scheduler.cancel()
        refreshWithToken(grant.accessToken)
    }

    // Bill pictures

    override fun observeImages(): Flow<CloudImageStatus> =
        combine(imageProgress, database.bills().observeImageCounts(), noticeRead, store.observe()) { progress, counts, read, state ->
            progress.copy(notUploaded = counts.not_uploaded, onlyInCloud = counts.only_in_cloud, onDevice = counts.on_device,
                missing = counts.missing, noticeNeeded = state.folder_id != null && !read)
        }

    override fun stopImageTransfer() { imageStop = true }

    override fun acknowledgeImageNotice() {
        imagePrefs.edit().putBoolean("notice_read", true).apply()
        noticeRead.value = true
    }

    override suspend fun refreshImages() {
        if (images == null) return
        val state = store.state()
        if (state.folder_id == null || state.account_reference == null || !network.connected()) return
        val token = requireAccess(state.account_reference)
        readingPools(token, state.folder_id).use { pools ->
            val listed = listPools(token, state.folder_id, pools)
            if (listed.isNotEmpty()) recordListing(pools, listed, candidates(), state.connection_generation)
        }
    }

    private fun imageProblem(problem: CloudImageProblem?) =
        imageProgress.update { it.copy(problem = problem, uploading = null) }

    /**
     * Set by the encryption service: gives this device's key file its first image key when it has none (a file made
     * before pictures were encrypted) and writes it to the folder. The caller holds the run lock; failures to reach
     * OneDrive are thrown and the step is tried again by the next run.
     */
    internal var imageKeySteps: (suspend (folder: KeyFolder) -> Unit)? = null

    /**
     * The picture pools of this device now: the plain pool alone while encryption is off here; while it is on, those of
     * its key file, which must be the folder's (gone up), active and signed by the root key at hand. Null while
     * encryption is on and the file gives no pools: no root key, or no image key yet. With [addKey], within a backup
     * run, a file without an image key gets one first.
     */
    private suspend fun picturePools(token: String, folderId: String, addKey: Boolean): PicturePools? {
        val keys = keys ?: return PicturePools.plain()
        if (!keys.enabled) return PicturePools.plain(keys.retiredImageKeys(folderId))
        fun current(): PicturePools? {
            val file = keys.cache()?.takeIf { it.uploaded }?.parsed()
                ?.takeIf { it.keyId == keys.keyId && it.status == dev.valnook.crypto.KeyFileStatus.ACTIVE } ?: return null
            return keys.root()?.use { root ->
                if (!file.verify(root)) return@use null
                // Generations the key file holds again (encryption turned back on with the same key) are its own.
                keys.dropRetired(file.imageKeyIds)
                PicturePools.encrypting(file, root, keys.retiredImageKeys(folderId))
            }
        }
        current()?.let { return it }
        if (!addKey) return null
        imageKeySteps?.invoke(KeyFolder(token, folderId))
        return current()
    }

    /**
     * The pools to read pictures from outside a backup run. Without encrypted pools at hand (no root key, no image key,
     * one that does not open), pictures in the plain pool can still be read.
     */
    private suspend fun readingPools(token: String, folderId: String): PicturePools = try {
        picturePools(token, folderId, addKey = false)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        null
    } ?: PicturePools.plain()

    /** The pools of a backup run's pictures, with the folder of their target pool in OneDrive. */
    private class RunPictures(val pools: PicturePools, val folder: String)

    /**
     * Before the snapshot goes up: claims the pool new pictures go to and writes there the list of pictures the
     * snapshot holds, so every backup kept later has one. Null when there is nothing about pictures to do or they
     * cannot be handled now; encryption on without pools to use counts as the latter.
     */
    private suspend fun prepareImages(token: String, folderId: String, backupId: String, keys: Set<String>,
        generation: Generation, cycleId: String, automatic: Boolean): RunPictures? {
        // Pictures wait until the OneDrive notice, which says they go up too, has been read.
        if (images == null || !noticeRead.value) return null
        var pools: PicturePools? = null
        return try {
            // Never a folder in OneDrive for someone who has not used pictures.
            if (keys.isEmpty() && database.bills().imageFiles().none { it.cloud_size != null || it.cloud_delete_requested_at_ms != null })
                return null
            pools = picturePools(token, folderId, addKey = true)
            if (pools == null) {
                // Never in the clear while encryption is on: the pictures wait for the next run.
                imageProblem(CloudImageProblem.INCOMPLETE)
                return null
            }
            val pool = pools.target
            val folder = drive.claimImageFolder(token, folderId, pool) { assertGeneration(generation, cycleId, automatic) }
                ?: return null.also { pools.close() }
            drive.writeImageList(token, folder, pool, backupId, pools.encodeList(pool, backupId, keys)) {
                assertGeneration(generation, cycleId, automatic)
            }
            imageProblem(null)
            RunPictures(pools, folder)
        } catch (cancelled: CancellationException) {
            pools?.close()
            throw cancelled
        } catch (_: ImageFolderConflict) {
            pools?.close()
            imageProblem(CloudImageProblem.FOLDER_CONFLICT); null
        } catch (error: CloudBackupException) {
            pools?.close()
            if (error.error == CloudBackupError.SESSION_EXPIRED) throw error
            imageProblem(CloudImageProblem.INCOMPLETE); null
        } catch (_: Exception) {
            pools?.close()
            imageProblem(CloudImageProblem.INCOMPLETE); null
        }
    }

    /**
     * After the data is backed up: uploads to the target pool the pictures bills hold that OneDrive lacks there,
     * checking each against the hash OneDrive reports, then lets go of those no kept backup holds. While encrypting, a
     * picture already in an older generation's pool stays there and is not sent again. A stop leaves the rest for next
     * time.
     */
    private suspend fun syncImages(token: String, folderId: String, run: RunPictures, generation: Generation,
        cycleId: String, automatic: Boolean) {
        val store = images ?: return
        val pools = run.pools
        val target = pools.target
        imageStop = false
        imageTransfer.withLock {
            store.hold().use {
                try {
                    val candidates = candidates()
                    val listed = listPools(token, folderId, pools, run.folder)
                    recordListing(pools, listed, candidates, generation.connection)
                    val found = listed.associate { it.pool to it.byImage(pools, candidates) }
                    val inTarget = found[target].orEmpty()
                    val wanted = database.bills().imageKeysInUse().filter { key ->
                        if (!store.has(key)) return@filter false
                        val size = store.file(key).length()
                        if (inTarget[key]?.size == pools.storedSize(target, size)) return@filter false
                        !(pools.encrypting && found.any { (pool, files) ->
                            pool is ImagePool.Encrypted && files[key]?.size == pools.storedSize(pool, size)
                        })
                    }
                    imageProgress.update { it.copy(uploading = 0 to wanted.size) }
                    wanted.forEachIndexed { index, key ->
                        if (imageStop) throw CloudBackupException(CloudBackupError.UPLOAD_FAILED)
                        assertGeneration(generation, cycleId, automatic)
                        val bytes = withContext(Dispatchers.IO) { store.file(key).readBytes() }
                        if (digestOf(bytes) != key) {
                            // A damaged file must not reach OneDrive; it can come back from there if it is there.
                            store.dropCorrupt(key)
                        } else {
                            val sealed = pools.seal(target, key, bytes)
                            val uploaded = drive.uploadImage(token, run.folder, target, pools.name(target, key), sealed) {
                                assertGeneration(generation, cycleId, automatic)
                            }
                            if (uploaded.size != sealed.size.toLong() ||
                                (uploaded.quickXor != null && uploaded.quickXor != QuickXorHash.of(sealed))) {
                                deleteBadUpload(token, target, uploaded)
                                throw CloudBackupException(CloudBackupError.VERIFY_FAILED)
                            }
                            listed.first { it.pool == target }.add(uploaded)
                            recordUploaded(target, key, uploaded)
                        }
                        imageProgress.update { it.copy(uploading = index + 1 to wanted.size) }
                    }
                    imageProgress.update { it.copy(uploading = null, problem = null) }
                    val sources = listed.filter { it.pool in pools.migrating }
                    val damaged = mutableSetOf<String>()
                    if (sources.isNotEmpty()) try {
                        migratePictures(token, folderId, pools, listed, sources, damaged, generation, cycleId,
                            automatic)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        // Every picture is still in one pool or the other; the next run goes on from there.
                    }
                    // Damaged copies stay where they are and are never moved, so they are not counted as waiting. A
                    // connection ended during the run took its count with it (see disconnect).
                    if (isGenerationCurrent(generation, cycleId, automatic)) {
                        recordMove(sources.sumOf { it.files.size } - damaged.size,
                            if (pools.encrypting) CloudImageMove.ENCRYPT else CloudImageMove.DECRYPT)
                    }
                    try {
                        cleanImages(token, folderId, pools, listed, generation, cycleId, automatic)
                        finishRetired(token, folderId, pools, listed) { assertGeneration(generation, cycleId, automatic) }
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        // Clean-up is tried again after the next backup; nothing is lost by waiting.
                    }
                    // With every picture safely in OneDrive, the automatic clean-up may let old ones leave this device;
                    // not after a disconnect, which leaves them in an account this device no longer reaches.
                    if (isGenerationCurrent(generation, cycleId, automatic)) {
                        store.autoClean(dev.valnook.data.image.BillImagePreferences.of(appContext))
                    }
                } catch (cancelled: CancellationException) {
                    imageProblem(CloudImageProblem.INCOMPLETE)
                    throw cancelled
                } catch (_: Exception) {
                    imageProblem(CloudImageProblem.INCOMPLETE)
                }
            }
        }
    }

    /** At most this many pictures go up in one run's move between pools, and at most [migrationSteps] are handled. */
    internal var migrationUploads = 50
    internal var migrationSteps = 200

    /**
     * Moves the lists and pictures of [sources] into the target pool.
     *
     * Lists first: those of backups still in the folder, or written in the last three days, are written into the
     * target (merged with one already there) before they leave their source; older lists of gone backups are left to
     * [cleanImages]. The pictures they name are among those whose encrypted names can be told.
     *
     * Then pictures, one by one: the copy on this device when it is sound, else the source's, downloaded, opened and
     * checked; sealed for the target, uploaded and checked like any upload, and only then deleted from its source. A
     * picture already in the target, or while encrypting in any encrypted pool that stays, of the right size, is only
     * deleted from its source. A damaged source copy is left where it is. Every step can be done again, so a run cut
     * short goes on next time. Emptied pools are left to [finishRetired]; the plain one stays, as an older app may
     * still use it. Pictures left behind as damaged are added to [damaged]; [CloudImageStatus.moving] shows the run
     * from its start, lists included, and the count left is kept as it goes.
     */
    private suspend fun migratePictures(token: String, folderId: String, pools: PicturePools, listed: List<PoolFiles>,
        sources: List<PoolFiles>, damaged: MutableSet<String>, generation: Generation, cycleId: String,
        automatic: Boolean) {
        val store = images ?: return
        if (sources.isEmpty()) return
        val target = listed.first { it.pool == pools.target }
        val guard: suspend () -> Unit = { assertGeneration(generation, cycleId, automatic) }
        val way = if (pools.encrypting) CloudImageMove.ENCRYPT else CloudImageMove.DECRYPT
        // What later runs still have to move, counted as recordMove counts it. Kept each time it is shown, so a run
        // stopped or killed half way still leaves it; only after the guard, as an ended connection takes it along.
        fun left() = saveMoveLeft(sources.sumOf { it.files.size } - damaged.size, way)
        guard()
        // Shown from the start: the lists move first, which can take minutes while the backup already shows as done.
        val pictures = left()
        if (pictures > 0) imageProgress.update { it.copy(moving = 0 to pictures, toMove = pictures, move = way) }
        try {
            val named = mutableSetOf<String>()
            trustedNow(token)?.let { now ->
                val backups = listManaged(token, folderId).mapNotNull { it.properties["backupId"] }.toSet()
                fun kept(id: String, file: RemoteImageFile) = id in backups || runCatching {
                    now - Instant.parse(file.createdTime).toEpochMilli() < ImagePool.GRACE_MS
                }.getOrDefault(true)
                val merged = mutableSetOf<String>()
                for (source in sources) {
                    for ((id, file) in listAllLists(token, source.folder, source.pool)) {
                        if (imageStop) return
                        if (!kept(id, file)) continue
                        val images = drive.readImageList(token, source.folder, source.pool, id)
                            ?.let { pools.decodeList(source.pool, it, id) } ?: continue
                        val there = drive.readImageList(token, target.folder, target.pool, id)
                            ?.let { pools.decodeList(target.pool, it, id) }.orEmpty()
                        named += images + there
                        merged += id
                        if (!there.containsAll(images)) {
                            drive.writeImageList(token, target.folder, target.pool, id,
                                pools.encodeList(target.pool, id, there + images), guard)
                        }
                        deleteMoved(token, source.pool, file, guard)
                    }
                }
                // A list moved by an earlier run is in the target now, and the pictures it names that are still in an
                // encrypted source can only be told by the names it gives.
                if (sources.any { it.pool is ImagePool.Encrypted }) {
                    for ((id, file) in listAllLists(token, target.folder, target.pool)) {
                        if (imageStop) return
                        if (id in merged || !kept(id, file)) continue
                        drive.readImageList(token, target.folder, target.pool, id)
                            ?.let { pools.decodeList(target.pool, it, id) }?.let { named += it }
                    }
                }
            }
            val candidates = candidates() + named + sources.flatMap { it.byImage(pools, emptySet()).keys }
            val found = listed.filter { it !in sources }.associate { it.pool to it.byImage(pools, candidates) }
            val work = sources.flatMap { source -> source.byImage(pools, candidates).map { (image, file) ->
                Triple(source, image, file)
            } }
            var uploads = 0
            var steps = 0
            for ((source, image, file) in work) {
                if (imageStop || uploads >= migrationUploads || steps >= migrationSteps) break
                guard()
                val remaining = left()
                imageProgress.update { it.copy(moving = steps to work.size, toMove = remaining, move = way) }
                steps++
                val plainSize = file.size - pools.storedSize(source.pool, 0)
                val safe = found.any { (pool, files) ->
                    (pool == target.pool || (pools.encrypting && pool is ImagePool.Encrypted)) &&
                        files[image]?.size == pools.storedSize(pool, plainSize)
                }
                if (!safe) {
                    val plain = soundCopy(token, store, source, image, file, pools)
                    if (plain == null) {
                        // Gone from the source, or left there damaged.
                        if (source.files.any { it.id == file.id }) damaged += image
                        continue
                    }
                    val sealed = pools.seal(target.pool, image, plain)
                    val uploaded = drive.uploadImage(token, target.folder, target.pool, pools.name(target.pool, image),
                        sealed, guard)
                    if (uploaded.size != sealed.size.toLong() ||
                        (uploaded.quickXor != null && uploaded.quickXor != QuickXorHash.of(sealed))) {
                        deleteBadUpload(token, target.pool, uploaded)
                        throw CloudBackupException(CloudBackupError.VERIFY_FAILED)
                    }
                    target.add(uploaded)
                    recordUploaded(target.pool, image, uploaded)
                    uploads++
                }
                deleteMoved(token, source.pool, file, guard)
                source.remove(file)
            }
        } finally {
            imageProgress.update { it.copy(moving = null) }
        }
    }

    /**
     * Deletes [file] from the pool it was moved out of. Already gone counts as done: another device moving the same
     * pool at the same time may have deleted it first.
     */
    private suspend fun deleteMoved(token: String, pool: ImagePool, file: RemoteImageFile, guard: suspend () -> Unit) {
        try {
            drive.deleteImageFile(token, pool, file, guard)
        } catch (error: DriveRequestException) {
            if (error.statusCode != 404) throw error
        }
    }

    /** Best effort: an upload that failed its check goes again; its own failure is not the one to report. */
    private suspend fun deleteBadUpload(token: String, pool: ImagePool, file: RemoteImageFile) {
        try {
            drive.deleteImageFile(token, pool, file) {}
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
        }
    }

    /**
     * Forgets the retired image keys whose pools hold nothing any more (no folder, or no picture and no list left),
     * deleting those folders first. Until then the keys stay, so no picture they sealed becomes unreadable. A pool not
     * listed counts as gone only when OneDrive says its folder is not there: one found but no longer taken for
     * Valnook's (its notice changed, other files put in) may still hold pictures only that key opens.
     */
    private suspend fun finishRetired(token: String, folderId: String, pools: PicturePools, listed: List<PoolFiles>,
        guard: suspend () -> Unit) {
        val keys = keys ?: return
        val done = pools.retired.filter { id ->
            val listing = listed.firstOrNull { it.pool == ImagePool.Encrypted(id) }
                ?: return@filter drive.imageFolderMissing(token, folderId, ImagePool.Encrypted(id))
            listing.files.isEmpty() && listAllLists(token, listing.folder, listing.pool).isEmpty() &&
                drive.deleteImageFolder(token, listing.folder, listing.pool, guard)
        }
        if (done.isNotEmpty()) keys.dropRetired(done)
    }

    /**
     * Picture [image] as it should be: this device's copy when it matches its hash, else [file] from [source], opened
     * and checked. Null when the source copy is gone or damaged.
     */
    private suspend fun soundCopy(token: String, store: dev.valnook.data.image.BillImageStore, source: PoolFiles,
        image: String, file: RemoteImageFile, pools: PicturePools): ByteArray? {
        if (store.has(image)) {
            val local = withContext(Dispatchers.IO) { runCatching { store.file(image).readBytes() }.getOrNull() }
            if (local != null && digestOf(local) == image) return local
        }
        val stored = try {
            download(token, source.folder, source.pool, file.name,
                pools.storedSize(source.pool, dev.valnook.domain.model.BillImageRules.MAX_BYTES.toLong()))
        } catch (error: DriveRequestException) {
            if (error.statusCode == 404) return null.also { source.remove(file) }
            throw error
        } catch (_: CloudBackupException) {
            return null
        }
        val plain = try { pools.open(source.pool, image, stored) } catch (_: Exception) { return null }
        return plain.takeIf { digestOf(it) == image }
    }

    /**
     * Lets go of pictures in the pools of [listed]: those the user asked to delete there at once (unless a bill holds
     * them again), and any other that no bill, no kept backup's list and no list made in the last three days holds,
     * three days after it went up. A list made lately may be another device's for a backup still on its way. When a
     * kept backup has no list this device can read, nothing else goes. Lists of backups that are gone follow after the
     * same three days. Pools this device cannot read are never touched.
     */
    private suspend fun cleanImages(token: String, folderId: String, pools: PicturePools, listed: List<PoolFiles>,
        generation: Generation, cycleId: String, automatic: Boolean) {
        val dao = database.bills()
        val inUse = dao.imageKeysInUse().toSet()
        val guard: suspend () -> Unit = { assertGeneration(generation, cycleId, automatic) }
        try {
            val now = trustedNow(token) ?: return
            fun old(file: RemoteImageFile) = runCatching {
                now - Instant.parse(file.createdTime).toEpochMilli() >= ImagePool.GRACE_MS
            }.getOrDefault(false)
            dao.imageFiles().filter { it.cloud_delete_requested_at_ms != null }.forEach { record ->
                if (record.image_key in inUse) dao.putImageFile(record.copy(cloud_delete_requested_at_ms = null))
                // A copy in a pool this device cannot read waits for a device that can.
                else if (pools.canRead(record.cloud_pool)) {
                    listed.forEach { listing ->
                        listing.named(pools.name(listing.pool, record.image_key)).forEach { file ->
                            drive.deleteImageFile(token, listing.pool, file, guard)
                            listing.remove(file)
                        }
                    }
                    forgetCloud(record.image_key)
                }
            }
            val managed = listManaged(token, folderId)
            val backups = managed.mapNotNull { it.properties["backupId"] }.toSet()
            val verified = managed.filter { it.properties["verificationState"] == "verified" }
                .mapNotNull { it.properties["backupId"] }.toSet()
            val lists = listed.associate { it.pool to (it.folder to listAllLists(token, it.folder, it.pool)) }
            suspend fun read(pool: ImagePool, id: String): Set<String>? {
                val folder = lists.getValue(pool).first
                return drive.readImageList(token, folder, pool, id)?.let { pools.decodeList(pool, it, id) }
            }
            val held = inUse.toMutableSet()
            for (id in verified) {
                val pool = lists.entries.firstOrNull { id in it.value.second }?.key ?: return
                held += read(pool, id) ?: return
            }
            for ((pool, entry) in lists) {
                for ((id, file) in entry.second) {
                    if (id !in verified && !old(file)) held += read(pool, id) ?: return
                }
            }
            listed.forEach { listing ->
                val keep = pools.names(listing.pool, held).keys
                listing.files.filter { it.name !in keep && old(it) }.forEach { file ->
                    drive.deleteImageFile(token, listing.pool, file, guard)
                    listing.remove(file)
                }
            }
            lists.forEach { (pool, entry) ->
                entry.second.filter { (id, file) -> id !in backups && old(file) }
                    .forEach { (_, file) -> drive.deleteImageFile(token, pool, file, guard) }
            }
        } finally {
            // What is left, as far as this run got.
            recordListing(pools, listed, candidates(), generation.connection)
        }
    }

    override suspend fun fetchImages(keys: Collection<String>): Int {
        val store = images ?: return 0
        val wanted = keys.filter { dev.valnook.domain.model.BillImageRules.validKey(it) && !store.has(it) }.distinct()
        if (wanted.isEmpty()) return 0
        val state = requireConnection()
        val token = requireAccess(state.account_reference ?: throw CloudBackupException(CloudBackupError.AUTH_REQUIRED))
        return readingPools(token, state.folder_id!!).use { pools ->
            val folders = pools.readable.mapNotNull { pool ->
                drive.findImageFolder(token, state.folder_id!!, pool)?.let { pool to it }
            }.toMap()
            if (folders.isEmpty()) 0 else fetch(token, pools, folders, wanted)
        }
    }

    override suspend fun fetchMissingImages(attachedSinceMs: Long?): Int {
        val store = images ?: return 0
        val state = requireConnection()
        val token = requireAccess(state.account_reference ?: throw CloudBackupException(CloudBackupError.AUTH_REQUIRED))
        return readingPools(token, state.folder_id!!).use { pools ->
            val listed = listPools(token, state.folder_id!!, pools)
            if (listed.isEmpty()) return@use 0
            recordListing(pools, listed, candidates(), state.connection_generation)
            val wanted = database.bills().imageKeysAttachedSince(attachedSinceMs).filter { !store.has(it) }
            fetch(token, pools, listed.associate { it.pool to it.folder }, wanted)
        }
    }

    /**
     * Downloads [wanted] from the pools of [folders]: first the one the picture's record names, then the others, best
     * ranked first. Each copy must open (an encrypted one) and match its hash; one that does not is passed over for the
     * next. A picture none of them holds, though its recorded pool was looked in, is no longer in OneDrive.
     */
    private suspend fun fetch(token: String, pools: PicturePools, folders: Map<ImagePool, String>,
        wanted: List<String>): Int {
        val store = images ?: return 0
        val dao = database.bills()
        imageStop = false
        var arrived = 0
        imageTransfer.withLock {
            try {
                imageProgress.update { it.copy(fetching = 0 to wanted.size) }
                for ((index, key) in wanted.withIndex()) {
                    if (imageStop) break
                    val record = dao.imageFile(key)
                    val recorded = record?.takeIf { it.cloud_size != null }?.let { ImagePool.of(it.cloud_pool) }
                    val order = folders.keys.sortedByDescending { if (it == recorded) Int.MAX_VALUE else pools.rank(it.record) }
                    var absent = true
                    for (pool in order) {
                        try {
                            val stored = download(token, folders.getValue(pool), pool, pools.name(pool, key),
                                pools.storedSize(pool, dev.valnook.domain.model.BillImageRules.MAX_BYTES.toLong()))
                            absent = false
                            if (store.putFetched(key, pools.open(pool, key, stored))) {
                                arrived++
                                break
                            }
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (error: DriveRequestException) {
                            if (error.statusCode != 404) absent = false
                        } catch (_: Exception) {
                            // Damaged, too large or not this picture: the next pool may hold a good copy.
                            absent = false
                        }
                    }
                    // Not in OneDrive any more: it is missing, not waiting there. A copy recorded in a pool not
                    // looked in (one this device cannot read, or whose folder is gone) is left as it is.
                    if (absent && !store.has(key) && (recorded == null || recorded in folders)) forgetCloud(key)
                    imageProgress.update { it.copy(fetching = index + 1 to wanted.size) }
                }
            } finally {
                imageProgress.update { it.copy(fetching = null) }
            }
        }
        return arrived
    }

    /** The stored bytes of [name] in [pool]; more than [limit] bytes fail. */
    private suspend fun download(token: String, folder: String, pool: ImagePool, name: String, limit: Long): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        drive.downloadImage(token, folder, pool, name, object : OutputStream() {
            override fun write(value: Int) = write(byteArrayOf(value.toByte()), 0, 1)
            override fun write(bytes: ByteArray, offset: Int, length: Int) {
                if (out.size() + length > limit) throw CloudBackupException(CloudBackupError.VERIFY_FAILED)
                out.write(bytes, offset, length)
            }
        })
        return out.toByteArray()
    }

    /** A readable pool's folder in OneDrive and the picture files listed there. */
    private class PoolFiles(val pool: ImagePool, val folder: String, files: List<RemoteImageFile>) {
        private val all = files.toMutableList()
        val files: List<RemoteImageFile> get() = all.toList()
        fun named(name: String) = all.filter { it.name == name }
        fun add(file: RemoteImageFile) { all.removeAll { it.name == file.name }; all += file }
        fun remove(file: RemoteImageFile) { all.removeAll { it.id == file.id } }

        /** The files by picture, where the name can be told: any plain one, encrypted ones of [candidates]. */
        fun byImage(pools: PicturePools, candidates: Collection<String>): Map<String, RemoteImageFile> {
            val names = if (pool == ImagePool.Plain) null else pools.names(pool, candidates)
            return all.mapNotNull { file ->
                val image = if (names == null) ImagePool.Plain.keyOf(file.name) else names[file.name]
                image?.let { it to file }
            }.toMap()
        }
    }

    /** The pictures whose encrypted names are worth telling: those bills hold and those this device has a record of. */
    private suspend fun candidates(): Set<String> = database.bills().let { dao ->
        dao.imageKeysInUse().toSet() + dao.imageFiles().map { it.image_key }
    }

    /** Lists every readable pool whose folder is in OneDrive; [targetFolder] is the target pool's, when known. */
    private suspend fun listPools(token: String, folderId: String, pools: PicturePools,
        targetFolder: String? = null): List<PoolFiles> = pools.readable.mapNotNull { pool ->
        val folder = (if (pool == pools.target) targetFolder else null)
            ?: drive.findImageFolder(token, folderId, pool) ?: return@mapNotNull null
        PoolFiles(pool, folder, listAllImages(token, folder, pool))
    }

    private suspend fun listAllImages(token: String, folder: String, pool: ImagePool): List<RemoteImageFile> {
        val files = linkedMapOf<String, RemoteImageFile>()
        var page: String? = null
        val seen = mutableSetOf<String>()
        do {
            if (page != null && (!seen.add(page) || seen.size > 10_000)) throw CloudBackupException(CloudBackupError.DOWNLOAD_FAILED)
            val response = drive.listImages(token, folder, pool, page)
            response.files.forEach { file -> if (pool.isPicture(file.name)) files[file.name] = file }
            page = response.nextPageToken
        } while (page != null)
        return files.values.toList()
    }

    private suspend fun listAllLists(token: String, folder: String, pool: ImagePool): Map<String, RemoteImageFile> {
        val files = linkedMapOf<String, RemoteImageFile>()
        var page: String? = null
        val seen = mutableSetOf<String>()
        do {
            if (page != null && (!seen.add(page) || seen.size > 1000)) throw CloudBackupException(CloudBackupError.DOWNLOAD_FAILED)
            val response = drive.listImageLists(token, folder, pool, page)
            response.files.forEach { file -> pool.backupOf(file.name)?.let { files[it] = file } }
            page = response.nextPageToken
        } while (page != null)
        return files
    }

    /**
     * What complete listings of the pools in [listed] hold, as this device's records: a picture in more than one is
     * recorded in the best ranked ([PicturePools.rank]); a record of a listed pool whose picture none of them holds is
     * forgotten. A record of a pool not listed (unreadable here, or with no folder) stays unless a listed pool ranks
     * at least as well. Encrypted names are told only for [candidates].
     *
     * One transaction, reading the records inside it, so a picture deleted or cleared meanwhile is not written back
     * as it was; and nothing at all once [connection] has ended, whose records disconnecting has already dropped. A
     * record whose copy is as recorded is left as it is.
     */
    private suspend fun recordListing(pools: PicturePools, listed: List<PoolFiles>, candidates: Collection<String>,
        connection: Long) {
        val now = System.currentTimeMillis()
        val best = mutableMapOf<String, Pair<ImagePool, RemoteImageFile>>()
        listed.forEach { listing ->
            listing.byImage(pools, candidates).forEach { (image, file) ->
                val held = best[image]
                if (held == null || pools.rank(listing.pool.record) > pools.rank(held.first.record)) {
                    best[image] = listing.pool to file
                }
            }
        }
        val listedRecords = listed.map { it.pool.record }.toSet()
        database.withTransaction {
            if (database.cloudBackup().state().connection_generation != connection) return@withTransaction
            val dao = database.bills()
            dao.imageFiles().forEach { record ->
                val found = best.remove(record.image_key)
                val elsewhere = record.cloud_size != null && record.cloud_pool !in listedRecords
                when {
                    found != null -> if (!elsewhere || pools.rank(found.first.record) >= pools.rank(record.cloud_pool)) {
                        val (pool, file) = found
                        if (record.cloud_size != file.size || record.cloud_quick_xor != file.quickXor ||
                            record.cloud_pool != pool.record) dao.putImageFile(record.cloud(pool, file, now))
                    }
                    record.cloud_size != null && !elsewhere -> forgetCloud(record.image_key)
                }
            }
            best.forEach { (image, found) ->
                dao.putImageFile(dev.valnook.data.database.BillImageFileEntity(image, null, null, null, null, null)
                    .cloud(found.first, found.second, now))
            }
        }
    }

    /** A picture just uploaded to [pool], the target, which ranks above any other. */
    private suspend fun recordUploaded(pool: ImagePool, image: String, file: RemoteImageFile) {
        val dao = database.bills()
        dao.putImageFile((dao.imageFile(image) ?: dev.valnook.data.database.BillImageFileEntity(image, null, null, null,
            null, null)).cloud(pool, file, System.currentTimeMillis()))
    }

    private fun dev.valnook.data.database.BillImageFileEntity.cloud(pool: ImagePool, file: RemoteImageFile, now: Long) =
        copy(cloud_size = file.size, cloud_quick_xor = file.quickXor, cloud_seen_at_ms = now, cloud_pool = pool.record)

    /** OneDrive no longer has this picture, or was asked to let it go. */
    private suspend fun forgetCloud(key: String) {
        val dao = database.bills()
        val old = dao.imageFile(key) ?: return
        if (old.local_saved_at_ms == null) dao.deleteImageFile(key)
        else dao.putImageFile(old.copy(cloud_size = null, cloud_quick_xor = null, cloud_seen_at_ms = null,
            cloud_delete_requested_at_ms = null, cloud_pool = null))
    }

    private fun digestOf(bytes: ByteArray) = dev.valnook.domain.model.WalletImageFormat.digest(bytes)

    override suspend fun disconnect() {
        val now = networkClock.nowUtcMs() ?: System.currentTimeMillis()
        store.updateClearingIndex { current -> current.copy(
            account_reference = null,
            account_display = null,
            folder_id = null,
            connection_generation = current.connection_generation + 1,
            automatic_enabled = false,
            schedule_generation = current.schedule_generation + 1,
            next_due_at_utc_ms = null,
            scheduled_cycle_id = null,
            attempt_state = BackupAttemptState.CANCELLED.name,
            latest_error = null,
            pending_banner_event_id = null,
            pending_banner_error = null,
            backups_refreshed_at_utc_ms = null,
            pause_reason = withoutKeyPause(current.pause_reason),
            updated_at_ms = now
        ) }
        scheduler.cancel()
        // A manual backup still running stops at its next step anyway; this ends its work too, waiting or not.
        scheduler.cancelManual()
        // What this device knew about OneDrive's pictures belongs to that connection; the files there stay. A run
        // still on its way records nothing more about them (see recordListing).
        database.bills().forgetCloudCopies()
        database.bills().dropEmptyImageRecords()
        imageProgress.value = CloudImageStatus()
        imagePrefs.edit().remove("move_left").remove("move_way").apply()
    }

    /**
     * Hands the backup to the scheduler's background work, so it finishes after the user leaves the app; progress and
     * result show in [observeState] as usual. Offline it runs here at once, which only records that it waits for the
     * network, as before.
     */
    override suspend fun manualBackup() {
        requireConnection()
        val cycleId = UUID.randomUUID().toString()
        if (!network.connected()) {
            executeCycle(cycleId, automatic = false, expected = null)
            return
        }
        val idle = !cycleRunning.get()
        // Shown at once: the background work may take a moment to start, and its checks before PREPARING take
        // several requests. A run already going on shows its own progress.
        if (idle) showConnecting()
        if (!scheduler.runNow(cycleId, replace = idle)) executeCycle(cycleId, automatic = false, expected = null)
    }

    /**
     * The manual backup [manualBackup] handed to background work. Ends at once while another cycle runs. Nobody waits
     * for its result, so a failure before the upload is recorded here, as the run records later ones itself.
     */
    suspend fun runManual(cycleId: String) {
        try {
            executeCycle(cycleId, automatic = false, expected = null)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            val kind = earlyErrorKind(error, CloudBackupError.LOCAL_PREPARATION_FAILED)
            val status = if (kind == CloudBackupError.AUTH_REQUIRED) BackupAttemptState.AUTH_REQUIRED
                else BackupAttemptState.FAILED
            store.update { current ->
                if (current.provider != drive.provider.name || current.folder_id == null) current
                else current.copy(attempt_state = status.name, latest_error = kind.name,
                    pending_banner_event_id = UUID.randomUUID().toString(), pending_banner_error = kind.name,
                    updated_at_ms = System.currentTimeMillis())
            }
        }
    }

    /**
     * [dataGeneration] is what the data was when the cycle was scheduled. It is not checked: every edit advances it,
     * and the cycle should back up those edits. A restore invalidates the cycle through the schedule generation.
     */
    suspend fun executeScheduled(
        cycleId: String,
        @Suppress("UNUSED_PARAMETER") dataGeneration: Long,
        connectionGeneration: Long,
        scheduleGeneration: Long
    ): Boolean {
        val before = store.state()
        if (before.provider != drive.provider.name || before.connection_generation != connectionGeneration ||
            before.schedule_generation != scheduleGeneration) return false
        try {
            executeCycle(cycleId, automatic = true,
                expected = Generation(connectionGeneration, scheduleGeneration))
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            // The cycle is kept and tried again, with the reason.
            markWaiting(BackupAttemptState.WAITING_NETWORK, earlyErrorKind(error, CloudBackupError.NO_NETWORK))
        }
        val state = store.state()
        return state.automatic_enabled && state.scheduled_cycle_id == cycleId &&
            state.connection_generation == connectionGeneration &&
            state.schedule_generation == scheduleGeneration && state.attempt_state in WAITING_STATES
    }

    override suspend fun refresh() {
        val state = requireConnection()
        val token = requireAccess(state.account_reference!!)
        val account = try { drive.currentUser(token) } catch (error: DriveRequestException) {
            throw mapDrive(error, CloudBackupError.AUTH_FAILED)
        }
        refreshWithToken(token)
        store.update { current ->
            if (current.connection_generation != state.connection_generation) stale()
            current.copy(account_display = account.accountDisplay.takeIf { it.isNotBlank() } ?: current.account_display)
        }
    }

    override suspend fun setAutomatic(enabled: Boolean) {
        val state = requireConnection()
        val now = trustedNow(state)
        if (now == null) {
            markWaiting(BackupAttemptState.WAITING_NETWORK_TIME, CloudBackupError.NETWORK_TIME_UNAVAILABLE)
            throw CloudBackupException(CloudBackupError.NETWORK_TIME_UNAVAILABLE)
        }
        val next: CloudBackupStateEntity = store.updateReturning { current ->
            if (current.connection_generation != state.connection_generation) stale()
            val generation = current.schedule_generation + 1
            val schedulingAllowed = enabled && current.pause_reason == BackupPauseReason.NONE.name
            // A manual backup on its way goes on (it is not tied to the schedule), so its progress stays on screen.
            val keepProgress = manualRunning && current.attempt_state in PROGRESS_STATES
            current.copy(
                automatic_enabled = enabled,
                schedule_generation = generation,
                next_due_at_utc_ms = if (schedulingAllowed) safeAddHours(now, current.interval_hours) else null,
                scheduled_cycle_id = if (schedulingAllowed) UUID.randomUUID().toString() else null,
                attempt_state = if (keepProgress) current.attempt_state else BackupAttemptState.IDLE.name,
                latest_error = if (keepProgress) current.latest_error else null,
                updated_at_ms = now
            ).let { it to it }
        }
        if (next.next_due_at_utc_ms != null) scheduleExisting(next, now) else scheduler.cancel()
    }

    override suspend fun setIntervalHours(hours: Int) {
        if (hours !in 1..MAX_BACKUP_INTERVAL_HOURS) throw CloudBackupException(CloudBackupError.INVALID_INTERVAL)
        val state = requireConnection()
        val now = trustedNow(state)
            ?: throw CloudBackupException(CloudBackupError.NETWORK_TIME_UNAVAILABLE)
        val next: CloudBackupStateEntity = store.updateReturning { current ->
            if (current.connection_generation != state.connection_generation) stale()
            val generation = current.schedule_generation + 1
            current.copy(
                interval_hours = hours,
                schedule_generation = generation,
                next_due_at_utc_ms = if (current.automatic_enabled && current.pause_reason == BackupPauseReason.NONE.name)
                    safeAddHours(now, hours) else null,
                scheduled_cycle_id = if (current.automatic_enabled && current.pause_reason == BackupPauseReason.NONE.name)
                    UUID.randomUUID().toString() else null,
                updated_at_ms = now
            ).let { it to it }
        }
        if (next.next_due_at_utc_ms != null) scheduleExisting(next, now) else scheduler.cancel()
    }

    override suspend fun resumeAfterRestore() {
        val state = requireConnection()
        val now = trustedNow(state)
            ?: throw CloudBackupException(CloudBackupError.NETWORK_TIME_UNAVAILABLE)
        val next: CloudBackupStateEntity = store.updateReturning { current ->
            if (current.connection_generation != state.connection_generation) stale()
            if (current.folder_id == null) throw CloudBackupException(CloudBackupError.AUTH_REQUIRED)
            current.copy(
                pause_reason = BackupPauseReason.NONE.name,
                schedule_generation = current.schedule_generation + 1,
                next_due_at_utc_ms = if (current.automatic_enabled) safeAddHours(now, current.interval_hours) else null,
                scheduled_cycle_id = if (current.automatic_enabled) UUID.randomUUID().toString() else null,
                attempt_state = BackupAttemptState.IDLE.name,
                latest_error = null,
                updated_at_ms = now
            ).let { it to it }
        }
        if (next.next_due_at_utc_ms != null) scheduleExisting(next, now) else scheduler.cancel()
    }

    override suspend fun downloadOriginal(fileId: String, output: OutputStream) {
        val state = requireConnection()
        val token = requireAccess(state.account_reference!!)
        requireManagedFile(token, state.folder_id!!, fileId)
        try {
            drive.download(token, fileId, output)
        } catch (error: DriveRequestException) {
            if (error.statusCode == 404) backupGone(token, fileId)
            throw mapDrive(error, CloudBackupError.DOWNLOAD_FAILED)
        }
    }

    override suspend fun stageForRestore(fileId: String): CloudRestoreDownload {
        val state = requireConnection()
        val token = requireAccess(state.account_reference!!)
        val metadata = requireManagedFile(token, state.folder_id!!, fileId)
        if (!metadata.toIndex(state, 0).toDescriptor(portability.buildInfo()).compatible) {
            throw CloudBackupException(CloudBackupError.BACKUP_INCOMPATIBLE)
        }
        val localId = UUID.randomUUID().toString()
        val directory = File(restoreRoot, localId).also(::secureDirectory)
        val file = File(directory, "candidate.val_backup")
        try {
            FileOutputStream(file).use { drive.download(token, fileId, it) }
            if (file.length() != metadata.size || digest(file, "SHA-256") != metadata.properties["archiveSha256"]) verifyFailed()
            val keyFile = if (checkEncryptedArchive(file, metadata)) {
                drive.readKeyFile(token, state.folder_id!!)?.bytes
            } else null
            if (store.state().connection_generation != state.connection_generation) stale()
            return CloudRestoreDownload(localId, metadata.name, keyFile)
        } catch (error: Exception) {
            directory.deleteRecursively()
            if (error is CloudBackupException) throw error
            if (error is DriveRequestException && error.statusCode == 404) backupGone(token, fileId)
            throw if (error is DriveRequestException) mapDrive(error, CloudBackupError.DOWNLOAD_FAILED)
            else CloudBackupException(CloudBackupError.DOWNLOAD_FAILED, error)
        }
    }

    /**
     * Whether [file] is encrypted, after checking it is the backup [metadata] describes: the header, which decryption
     * authenticates, must name the same backup, time and key, so an archive moved under another backup's metadata
     * (or folder) is caught before it is restored.
     */
    private suspend fun checkEncryptedArchive(file: File, metadata: RemoteBackupFile): Boolean =
        withContext(Dispatchers.IO) {
            val head = file.inputStream().use { it.readNBytes(BackupContainer.SNIFF_SIZE) }
            val encrypted = BackupContainer.sniff(head) == ContainerKind.ENCRYPTED
            if (encrypted != (metadata.properties["encryption"] == ENCRYPTION_V1)) verifyFailed()
            if (encrypted) {
                val header = try {
                    file.inputStream().use { BackupContainer.readHeader(it) }
                } catch (_: Exception) {
                    verifyFailed()
                }
                val created = runCatching { Instant.parse(metadata.properties["snapshotCreatedAtUtc"]) }.getOrNull()
                if (header.backupId != metadata.properties["backupId"] || header.createdAt != created ||
                    header.keyId.hex != metadata.properties["keyId"]) verifyFailed()
            }
            encrypted
        }

    override fun openStagedRestore(localId: String): InputStream {
        if (!SAFE_ID.matches(localId)) throw CloudBackupException(CloudBackupError.DOWNLOAD_FAILED)
        val file = File(File(restoreRoot, localId), "candidate.val_backup")
        val root = restoreRoot.canonicalFile
        if (!file.canonicalFile.toPath().startsWith(root.toPath()) || !file.isFile) {
            throw CloudBackupException(CloudBackupError.DOWNLOAD_FAILED)
        }
        return FileInputStream(file)
    }

    override fun releaseStagedRestore(localId: String) {
        if (SAFE_ID.matches(localId)) File(restoreRoot, localId).deleteRecursively()
    }

    override suspend fun consumeBanner(eventId: String) {
        store.update { current ->
            if (current.pending_banner_event_id == eventId) current.copy(
                pending_banner_event_id = null, pending_banner_error = null,
                updated_at_ms = System.currentTimeMillis()) else current
        }
    }

    /**
     * Only steps before the upload throw out of a cycle (it settles upload errors itself): refreshing access, the
     * network time, reconciling an earlier upload or reading the key file failed. [fallback] for anything else.
     */
    private fun earlyErrorKind(error: Exception, fallback: CloudBackupError): CloudBackupError = when (error) {
        is CloudBackupException -> error.error
        is DriveRequestException -> mapDrive(error, CloudBackupError.NO_NETWORK).error
        else -> fallback
    }

    private suspend fun executeCycle(cycleId: String, automatic: Boolean, expected: Generation?) {
        if (!cycleRunning.compareAndSet(false, true)) return
        try {
            runLock.lock()
        } catch (cancelled: Throwable) {
            cycleRunning.set(false)
            throw cancelled
        }
        try {
            manualRunning = !automatic
            runCycle(cycleId, automatic, expected)
        } finally {
            // A run that ended with no state of its own (nothing to do, or a failure its caller records next) leaves
            // the last result showing, not CONNECTING.
            withContext(NonCancellable) { endConnecting() }
            manualRunning = false
            // Before the lock goes: a run arriving now waits for it rather than ending as if this one still ran.
            cycleRunning.set(false)
            runLock.unlock()
        }
    }

    private suspend fun runCycle(cycleId: String, automatic: Boolean, expected: Generation?) {
        var archive: File? = null
        var attempt: CloudBackupAttemptEntity? = null
        var pictures: RunPictures? = null
        try {
            // Nothing else writes archives while no cycle runs: any left (a kill, a cancel) are plain copies of the data.
            cloudRoot.listFiles { file -> file.isDirectory && file.name.startsWith("attempt-") }
                ?.forEach { it.deleteRecursively() }
            reconcileRestorePause()
            var state = requireConnection()
            val actual = Generation(state.connection_generation, state.schedule_generation,
                state.observed_restore_attempt_id)
            if (expected != null && (expected.connection != actual.connection || expected.schedule != actual.schedule)) {
                return
            }
            if (automatic && (!state.automatic_enabled || state.pause_reason != BackupPauseReason.NONE.name ||
                    state.scheduled_cycle_id != cycleId)) return
            // WorkManager runs a cycle again after stopping it. One whose attempt ended is done; one cut short goes on.
            if (store.cycleFinished(cycleId)) return
            if (!network.connected()) {
                markWaiting(BackupAttemptState.WAITING_NETWORK, CloudBackupError.NO_NETWORK)
                return
            }
            showConnecting()
            val token = requireAccess(state.account_reference!!)
            val now = trustedNow(token)
            if (now == null) {
                markWaiting(BackupAttemptState.WAITING_NETWORK_TIME, CloudBackupError.NETWORK_TIME_UNAVAILABLE)
                return
            }
            assertGeneration(actual, cycleId, automatic)
            val reconciled = reconcileUnknown(token, state.folder_id!!, actual, cycleId, automatic)
            if (reconciled != null) {
                val (found, file) = reconciled
                attempt = found
                archive = found.local_archive_path?.let(::File)
                // A failure here leaves the attempt as it was, to be reconciled again.
                val withdrawn = withdrawnPlain(token, state.folder_id!!, file, actual, cycleId, automatic)
                if (withdrawn == null) {
                    attempt = finishVerifiedAttempt(found, token, state.folder_id!!, actual, cycleId, automatic)
                    archive?.parentFile?.deleteRecursively()
                    archive = null
                    return
                }
                attempt = settleWithdrawn(found, withdrawn, token)
                archive?.parentFile?.deleteRecursively()
                archive = null
                // Unless the key file paused backups, this run goes on to back up as it now allows.
                if (withdrawn is KeyDecision.Pause) return
            }
            if (!checkKeyFile(token, state.folder_id!!, now, actual, cycleId, automatic)) return
            assertGeneration(actual, cycleId, automatic)
            store.update { it.copy(attempt_state = BackupAttemptState.PREPARING.name,
                latest_error = null, updated_at_ms = now) }
            val backupId = UUID.randomUUID().toString()
            val attemptId = UUID.randomUUID().toString()
            val directory = File(cloudRoot, "attempt-$attemptId").also(::secureDirectory)
            val archiveFile = File(directory, "archive.val_backup")
            archive = archiveFile
            // Recorded only. Edits after this point do not invalidate the snapshot already taken.
            val dataGeneration = database.audit().generation()
            val written = try {
                portability.createCloudBackup(backupId, archiveFile)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                finishBeforeUpload(error, automatic, now, actual, cycleId)
                return
            }
            val result = written.result
            assertGeneration(actual, cycleId, automatic)
            val md5 = digest(archiveFile, "MD5")
            attempt = CloudBackupAttemptEntity(
                attempt_id = attemptId, cycle_id = cycleId, backup_id = backupId,
                data_generation = dataGeneration, connection_generation = actual.connection,
                schedule_generation = actual.schedule, folder_id = state.folder_id!!,
                planned_drive_file_id = null, drive_file_id = null,
                local_archive_path = archiveFile.absolutePath, archive_sha256 = result.sha256,
                provider = drive.provider.name, archive_md5 = md5, archive_size = archiveFile.length(), started_at_utc_ms = now,
                finished_at_utc_ms = null, state = BackupAttemptState.UPLOADING.name, error = null)
            if (!store.claim(attempt)) {
                releaseProgress()
                return
            }
            assertGeneration(actual, cycleId, automatic)
            store.update { it.copy(attempt_state = BackupAttemptState.UPLOADING.name,
                last_attempt_at_utc_ms = now, latest_error = null, updated_at_ms = now) }
            pictures = prepareImages(token, state.folder_id!!, backupId, written.imageKeys, actual, cycleId, automatic)
            val properties = metadata(attempt, result.createdAtUtc, written.keyId)
            val uploaded = try {
                drive.upload(token, state.folder_id!!, archiveFile, result.fileName, properties) {
                    assertGeneration(actual, cycleId, automatic)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                attempt = finishAfterUploadError(attempt, error, automatic, actual, cycleId)
                return
            }
            assertGeneration(actual, cycleId, automatic)
            attempt = attempt.copy(drive_file_id = uploaded.id, state = BackupAttemptState.VERIFYING.name)
            store.saveAttempt(attempt)
            store.update { it.copy(attempt_state = BackupAttemptState.VERIFYING.name, updated_at_ms = now) }
            val checked = try {
                assertRemote(uploaded, attempt)
                // The only byte check of this upload. The marker is bound to the checked version, and the state
                // returned after marking shows whether that still holds.
                drive.verify(token, uploaded, attempt.archive_sha256, attempt.archive_size)
                val confirmed = drive.markVerified(token, uploaded,
                    uploaded.properties + ("verificationState" to "verified")) {
                    assertGeneration(actual, cycleId, automatic)
                }
                assertRemote(confirmed, attempt)
                if (confirmed.properties["verificationState"] != "verified") verifyFailed()
                confirmed
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                attempt = finishAfterUploadError(attempt, error, automatic, actual, cycleId, verify = true)
                return
            }
            val withdrawn = try {
                withdrawnPlain(token, state.folder_id!!, checked, actual, cycleId, automatic)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                // Not known whether it may stay: the next cycle reconciles it and checks again.
                attempt = finishAfterUploadError(attempt, error, automatic, actual, cycleId, verify = true)
                return
            }
            if (withdrawn != null) {
                attempt = settleWithdrawn(attempt, withdrawn, token)
                if (withdrawn !is KeyDecision.Pause) {
                    onCycleFinished(BackupAttemptState.CANCELLED, null, attempt.finished_at_utc_ms ?: now, automatic,
                        success = false, cleanupIncomplete = false, actual, cycleId)
                }
                return
            }
            attempt = finishVerifiedAttempt(attempt, token, state.folder_id!!, actual, cycleId, automatic)
            archive.parentFile?.deleteRecursively()
            archive = null
            // A key change waiting for this backup (a new root key) moves on.
            keySteps?.let { steps ->
                try { steps(KeyFolder(token, state.folder_id!!), false) }
                catch (cancelled: CancellationException) { throw cancelled }
                catch (_: Exception) {}
            }
            // The data is backed up; pictures follow, and whatever stops them leaves that backup as it is. The backup
            // has ended its cycle, which moved an automatic schedule on to the next one: from here the pictures are
            // checked as a manual run is, against the connection and restores only.
            // The backup shows as done by now, but this run goes on: the flag keeps "Back up now" waiting for it.
            pictures?.let {
                imageProgress.update { status -> status.copy(checking = true) }
                try { syncImages(token, state.folder_id!!, it, actual, cycleId, automatic = false) }
                finally { imageProgress.update { status -> status.copy(checking = false) } }
            }
        } catch (cancelled: CancellationException) {
            // Leaving the backup page cancels a manual backup: the screen must not stay "in progress". The attempt
            // keeps its state, so the next cycle reconciles an upload that may have finished. Stopped before it wrote
            // anything, it leaves the last result showing.
            withContext(NonCancellable) { endConnecting(); releaseProgress() }
            throw cancelled
        } catch (error: CloudBackupException) {
            if (error.error != CloudBackupError.SESSION_EXPIRED) throw error
            attempt?.let {
                val at = networkClock.nowUtcMs() ?: System.currentTimeMillis()
                val cancelled = it.copy(finished_at_utc_ms = at, state = BackupAttemptState.CANCELLED.name,
                    error = CloudBackupError.SESSION_EXPIRED.name)
                store.saveAttempt(cancelled)
                attempt = cancelled
            }
            endConnecting()
            releaseProgress()
        } finally {
            // Never kept, even when the outcome is unknown: reconciling only checks the remote copy.
            archive?.parentFile?.deleteRecursively()
            pictures?.pools?.close()
        }
    }

    /**
     * Reads the backup key file and applies [KeyDecisions.decide] before anything is written. True to go on, plain or
     * encrypted as this device's key store says; false when the run ends here, with a pause or failure recorded.
     */
    private suspend fun checkKeyFile(token: String, folderId: String, now: Long, generation: Generation,
        cycleId: String, automatic: Boolean): Boolean {
        val keys = keys ?: return true
        // A key a committed cloud restore brought, if a kill stopped it from being applied.
        settleKeys(dropUncommitted = false)
        // A key switch whose key could not be read just now: neither the old state nor the new one is sure yet, and
        // a device turning encryption on must not back up in the clear meanwhile.
        if (keys.progress()?.operation == KeyOperation.SWITCH) retryLater(CloudBackupError.LOCAL_PREPARATION_FAILED)
        val stepFailure = runKeySteps(token, folderId)
        try {
            // Twice at most: a file that appears between reading and creating it is read again.
            repeat(2) {
                val (decision, blob) = keyDecision(keys, token, folderId)
                when (decision) {
                    KeyDecision.BackupPlain, KeyDecision.BackupEncrypted -> return keyCleared()
                    is KeyDecision.Adopt -> {
                        adopt(keys, blob!!)
                        return keyCleared()
                    }
                    KeyDecision.UploadFirst -> {
                        val cache = keys.cache() ?: return pauseForKey(KeyPauseReason.KEY_UNAVAILABLE, now)
                        try {
                            val eTag = drive.createKeyFile(token, folderId, cache.bytes) {
                                assertGeneration(generation, cycleId, automatic)
                            }
                            keys.saveCache(CachedKeyFile(cache.bytes, eTag, uploaded = true))
                            return keyCleared()
                        } catch (_: KeyFileExists) {
                        }
                    }
                    // The key step that runs first in every run settles it; this run did not get it through.
                    KeyDecision.FinishOwnOperation -> retryLater(stepFailure.let { failure ->
                        if (failure is EncryptionException && failure.error == EncryptionError.KEY_STORE_UNAVAILABLE)
                            CloudBackupError.LOCAL_PREPARATION_FAILED
                        else failure?.let { earlyErrorKind(it, CloudBackupError.NO_NETWORK) }
                            ?: CloudBackupError.NO_NETWORK
                    })
                    is KeyDecision.Pause -> {
                        // A key that could not be read just now is no reason to stop automatic backups.
                        if (decision.reason == KeyPauseReason.KEY_UNAVAILABLE && keys.enabled && !keys.rootLost()) {
                            retryLater(CloudBackupError.LOCAL_PREPARATION_FAILED)
                        }
                        return pauseForKey(decision.reason, now)
                    }
                }
            }
            // The file kept appearing and going between reading and creating it.
            retryLater(CloudBackupError.NO_NETWORK)
        } catch (error: DriveRequestException) {
            // No network, a server error or a session to renew passes: thrown like the other steps before the upload,
            // so an automatic run waits and is tried again rather than failing until the next interval.
            if (passing(error)) {
                releaseProgress()
                throw mapDrive(error, CloudBackupError.NO_NETWORK)
            }
            onCycleFinished(BackupAttemptState.FAILED, mapDrive(error, CloudBackupError.UPLOAD_FAILED).error, now,
                automatic, false, false, generation, cycleId)
            return false
        }
    }

    /** Another device changed the passphrase or recovery key: same key, new locks. */
    private fun adopt(keys: BackupKeyStore, blob: RemoteKeyFileBlob) {
        keys.saveCache(CachedKeyFile(blob.bytes, blob.eTag, uploaded = true))
    }

    /**
     * Takes up the folder's key file when another device changed its passphrase or recovery key, so that a change made
     * here next builds on it: built on the older copy, it would ask for a secret that no longer opens the file, or lose
     * to the newer file when it goes up. Whatever else the folder holds is left for the next backup run to decide on.
     * Returns false, doing nothing, while not connected or offline; throws when OneDrive refuses. The caller holds the
     * run lock.
     */
    internal suspend fun followKeyFile(): Boolean {
        val keys = keys ?: return false
        val state = store.state()
        if (state.provider != drive.provider.name || state.folder_id == null || state.account_reference == null ||
            !network.connected()) return false
        val (decision, blob) = keyDecision(keys, requireAccess(state.account_reference), state.folder_id)
        if (decision is KeyDecision.Adopt) adopt(keys, blob!!)
        return true
    }

    /**
     * Reads the folder's key file and applies [KeyDecisions.decide] to it and this device's keys. A newer file ends the
     * acceptance of a turned-off one first. Returns the decision with the file read, null when there is none.
     */
    private suspend fun keyDecision(keys: BackupKeyStore, token: String,
        folderId: String): Pair<KeyDecision, RemoteKeyFileBlob?> {
        keys.connectedTo(folderId)
        val blob = drive.readKeyFile(token, folderId)
        val remote = when {
            blob == null -> RemoteKeyFile.Absent
            else -> runCatching { RemoteKeyFile.Present(KeyFile.parse(blob.bytes)) }
                .getOrDefault(RemoteKeyFile.Unreadable)
        }
        val local = keys.localState()
        if (KeyDecisions.supersedesAcknowledged(local, remote)) keys.forgetAcknowledged()
        val decision = try { KeyDecisions.decide(local, remote) } finally { local.root?.close() }
        return decision to blob
    }

    /**
     * A plain backup stays only while the key file still allows one: encryption turned on by another device while
     * this one uploaded would otherwise leave the data readable next to the encrypted backups. Trashes [file] and
     * returns the decision that withdrew it; null when it stays.
     */
    private suspend fun withdrawnPlain(token: String, folderId: String, file: RemoteBackupFile, generation: Generation,
        cycleId: String, automatic: Boolean): KeyDecision? {
        val keys = keys ?: return null
        if (file.properties["encryption"] == ENCRYPTION_V1) return null
        val decision = keyDecision(keys, token, folderId).first
        if (decision == KeyDecision.BackupPlain) return null
        assertGeneration(generation, cycleId, automatic)
        drive.trash(token, file.id) { assertGeneration(generation, cycleId, automatic) }
        return decision
    }

    /**
     * Records a withdrawn plain backup as cancelled and applies a pause [decision] calls for. The caller ends or goes
     * on with the run otherwise.
     */
    private suspend fun settleWithdrawn(attempt: CloudBackupAttemptEntity, decision: KeyDecision,
        token: String): CloudBackupAttemptEntity {
        val at = networkClock.nowUtcMs() ?: System.currentTimeMillis()
        val withdrawn = attempt.copy(finished_at_utc_ms = at, state = BackupAttemptState.CANCELLED.name, error = null)
        store.saveAttempt(withdrawn)
        if (decision is KeyDecision.Pause) pauseForKey(decision.reason, at)
        try {
            refreshWithToken(token)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // A later refresh drops it from the list.
        }
        return withdrawn
    }

    /** A key pause belongs to the folder's key file: another connection reads its own file at its first run. */
    private fun withoutKeyPause(pause: String): String =
        if (pause in KEY_PAUSES) BackupPauseReason.NONE.name else pause

    /**
     * The run cannot go on now but should soon: this device's own key step did not get through, or its key could not
     * be read just now. Thrown, so a scheduled run is kept and tried again and a manual one reports [error]; nothing
     * pauses.
     */
    private suspend fun retryLater(error: CloudBackupError): Nothing {
        releaseProgress()
        throw CloudBackupException(error)
    }

    /** The key file allows backing up again: a key pause from an earlier run ends, and the run goes on. */
    private suspend fun keyCleared(): Boolean {
        store.update { current ->
            if (current.pause_reason !in KEY_PAUSES) current
            else current.copy(pause_reason = BackupPauseReason.NONE.name, updated_at_ms = System.currentTimeMillis())
        }
        return true
    }

    /** Automatic backups stop until the user deals with [reason]; nothing is uploaded. */
    private suspend fun pauseForKey(reason: KeyPauseReason, now: Long): Boolean {
        val pause = when (reason) {
            KeyPauseReason.KEY_REQUIRED -> BackupPauseReason.KEY_REQUIRED
            KeyPauseReason.DISABLED_ELSEWHERE -> BackupPauseReason.KEY_DISABLED_ELSEWHERE
            KeyPauseReason.DISABLED_UNCONFIRMED -> BackupPauseReason.KEY_DISABLED_UNCONFIRMED
            KeyPauseReason.TAMPERED -> BackupPauseReason.KEY_TAMPERED
            KeyPauseReason.MISSING -> BackupPauseReason.KEY_MISSING
            KeyPauseReason.KEY_UNAVAILABLE -> BackupPauseReason.KEY_UNAVAILABLE
        }
        store.update { current -> current.copy(
            pause_reason = pause.name,
            schedule_generation = current.schedule_generation + 1,
            next_due_at_utc_ms = null,
            scheduled_cycle_id = null,
            attempt_state = BackupAttemptState.IDLE.name,
            latest_error = null,
            updated_at_ms = now) }
        scheduler.cancel()
        return false
    }

    private suspend fun finishBeforeUpload(error: Exception, automatic: Boolean, at: Long,
        generation: Generation, cycleId: String) {
        if (!isGenerationCurrent(generation, cycleId, automatic)) { releaseProgress(); return }
        val kind = if (error is dev.valnook.domain.portability.PortabilityException &&
            error.errorCode == dev.valnook.domain.portability.PortabilityErrorCode.STORAGE_FULL)
            CloudBackupError.LOW_STORAGE else CloudBackupError.LOCAL_PREPARATION_FAILED
        onCycleFinished(BackupAttemptState.PREPARATION_FAILED, kind, at, automatic, false, false,
            generation, cycleId)
    }

    private suspend fun finishAfterUploadError(
        attempt: CloudBackupAttemptEntity,
        error: Exception,
        automatic: Boolean,
        generation: Generation,
        cycleId: String,
        verify: Boolean = false
    ): CloudBackupAttemptEntity {
        val at = networkClock.nowUtcMs() ?: System.currentTimeMillis()
        if (!isGenerationCurrent(generation, cycleId, automatic)) {
            return attempt.copy(finished_at_utc_ms = at, state = BackupAttemptState.CANCELLED.name,
                error = CloudBackupError.SESSION_EXPIRED.name).also { store.saveAttempt(it); releaseProgress() }
        }
        // After the upload the file is there. Unless it plainly does not match, it is checked again by the next cycle
        // rather than left unverified for good. (OneDrive only deletes verified backups, so a mismatch stays.)
        val uploaded = verify && attempt.drive_file_id != null
        val mismatch = error is CloudBackupException && error.error == CloudBackupError.VERIFY_FAILED
        val unknown = (error is DriveRequestException && error.outcomeUnknown) || (uploaded && !mismatch)
        val cloudError = when {
            error is CloudBackupException -> error.error
            unknown -> CloudBackupError.UPLOAD_UNKNOWN
            error is DriveRequestException && error.statusCode == 401 -> CloudBackupError.AUTH_REQUIRED
            error is DriveRequestException && error.statusCode == 403 -> CloudBackupError.DRIVE_PERMISSION
            error is DriveRequestException && error.statusCode == 429 -> CloudBackupError.RATE_LIMITED
            error is DriveRequestException && error.statusCode == 507 -> CloudBackupError.CLOUD_QUOTA
            verify -> CloudBackupError.VERIFY_FAILED
            else -> CloudBackupError.UPLOAD_FAILED
        }
        val state = if (unknown) BackupAttemptState.UNKNOWN_RESULT else BackupAttemptState.FAILED
        val finished = attempt.copy(finished_at_utc_ms = at, state = state.name, error = cloudError.name)
        store.saveAttempt(finished)
        onCycleFinished(state, cloudError, at, automatic, false, false, generation, cycleId)
        return finished
    }

    private suspend fun onCycleFinished(
        status: BackupAttemptState,
        error: CloudBackupError?,
        at: Long,
        automatic: Boolean,
        success: Boolean,
        cleanupIncomplete: Boolean,
        expected: Generation,
        cycleId: String
    ) {
        val next: CloudBackupStateEntity? = store.updateReturning { current ->
            if (!current.allows(expected, cycleId, automatic)) return@updateReturning current to null
            val shouldSchedule = current.automatic_enabled && current.pause_reason == BackupPauseReason.NONE.name
            val generation = if (shouldSchedule) current.schedule_generation + 1 else current.schedule_generation
            current.copy(
                attempt_state = status.name,
                latest_error = error?.name,
                last_success_at_utc_ms = if (success) at else current.last_success_at_utc_ms,
                cleanup_incomplete = cleanupIncomplete,
                schedule_generation = generation,
                next_due_at_utc_ms = if (shouldSchedule) safeAddHours(at, current.interval_hours) else current.next_due_at_utc_ms,
                scheduled_cycle_id = if (shouldSchedule) UUID.randomUUID().toString() else current.scheduled_cycle_id,
                pending_banner_event_id = if (error != null && status in FAILURE_STATES) UUID.randomUUID().toString()
                    else if (success) null else current.pending_banner_event_id,
                pending_banner_error = if (error != null && status in FAILURE_STATES) error.name
                    else if (success) null else current.pending_banner_error,
                updated_at_ms = at
            ).let { it to it }
        }
        if (next == null) return
        if (next.automatic_enabled && next.pause_reason == BackupPauseReason.NONE.name &&
            next.next_due_at_utc_ms != null) scheduleExisting(next, at)
        else if (automatic) scheduler.cancel()
    }

    private suspend fun finishVerifiedAttempt(
        attempt: CloudBackupAttemptEntity,
        token: String,
        folderId: String,
        generation: Generation,
        cycleId: String,
        automatic: Boolean
    ): CloudBackupAttemptEntity {
        assertGeneration(generation, cycleId, automatic)
        var cleanupIncomplete = false
        var remaining: List<RemoteBackupFile>? = null
        try {
            remaining = rotate(token, folderId, generation, cycleId, automatic)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: CloudBackupException) {
            if (error.error == CloudBackupError.SESSION_EXPIRED) throw error
            cleanupIncomplete = true
        } catch (_: Exception) {
            cleanupIncomplete = true
        }
        assertGeneration(generation, cycleId, automatic)
        val finishedAt = runCatchingCancellable { trustedNow(token) }.getOrNull() ?: attempt.started_at_utc_ms
        val finished = attempt.copy(finished_at_utc_ms = finishedAt,
            state = BackupAttemptState.SUCCEEDED.name, error = null)
        store.saveAttempt(finished)
        try {
            // A complete rotation already knows what is left; list again only when it stopped part way.
            val values = remaining ?: listManaged(token, folderId)
            assertGeneration(generation, cycleId, automatic)
            saveIndex(store.state(), generation.connection, values, finishedAt)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // The verified restore point remains valid; a later refresh can repopulate the list.
        }
        onCycleFinished(BackupAttemptState.SUCCEEDED, null, finishedAt, automatic,
            success = true, cleanupIncomplete = cleanupIncomplete, generation, cycleId)
        return finished
    }

    /**
     * Trashes verified backups beyond the retention count, then this app's copies still unverified after
     * [UNVERIFIED_COPY_GRACE_MS], and returns the managed backups left.
     */
    private suspend fun rotate(token: String, folderId: String, generation: Generation,
        cycleId: String, automatic: Boolean): List<RemoteBackupFile> {
        val managed = listManaged(token, folderId)
        val valid = managed.filter {
            it.properties["verificationState"] == "verified"
        }.sortedWith(compareByDescending<RemoteBackupFile> { it.createdTime }.thenByDescending { it.id })
        val trashed = valid.drop(CLOUD_BACKUP_RETENTION_COUNT).map { old ->
            assertGeneration(generation, cycleId, automatic)
            drive.trash(token, old.id) { assertGeneration(generation, cycleId, automatic) }
            old.id
        }.toMutableSet()
        trashed += trashStaleUnverified(token, managed, generation, cycleId, automatic)
        return managed.filterNot { it.id in trashed }
    }

    /**
     * A copy whose check was cut short and never reconciled stays unverified, and the verified-only rotation
     * would keep it for good. Wait long enough that another device still checking its own upload is never
     * touched; without a trusted time, wait for a later cycle. Best effort: a copy that cannot go now is
     * tried again next time, and does not make this backup's cleanup incomplete.
     */
    private suspend fun trashStaleUnverified(token: String, managed: List<RemoteBackupFile>, generation: Generation,
        cycleId: String, automatic: Boolean): Set<String> {
        val stale = managed.filter { it.properties["verificationState"] == "uploaded-unverified" }
        if (stale.isEmpty()) return emptySet()
        val now = try { trustedNow(token) } catch (cancelled: CancellationException) { throw cancelled } catch (_: Exception) { null }
            ?: return emptySet()
        val trashed = mutableSetOf<String>()
        stale.filter { file ->
            runCatching { Instant.parse(file.createdTime).toEpochMilli() }.getOrNull()
                ?.let { now - it >= UNVERIFIED_COPY_GRACE_MS } == true
        }.forEach { file ->
            assertGeneration(generation, cycleId, automatic)
            try {
                drive.trashUnverified(token, file.id) { assertGeneration(generation, cycleId, automatic) }
                trashed += file.id
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: CloudBackupException) {
                if (error.error == CloudBackupError.SESSION_EXPIRED) throw error
            } catch (_: Exception) {
                // Left for the next rotation.
            }
        }
        return trashed
    }

    /** The latest attempt, when its upload turns out to be there and checked, with the file it uploaded. */
    private suspend fun reconcileUnknown(token: String, folderId: String, generation: Generation,
        cycleId: String, automatic: Boolean): Pair<CloudBackupAttemptEntity, RemoteBackupFile>? {
        // Also an upload or check a cancel or a kill cut short: no cycle runs now, so those states are stale.
        val attempt = store.latestAttempt()?.takeIf {
            it.provider == drive.provider.name && it.state in RECONCILED_STATES && it.folder_id == folderId
        } ?: return null
        val found = listManaged(token, folderId).firstOrNull {
            it.id == attempt.drive_file_id || it.properties["attemptId"] == attempt.attempt_id
        } ?: return null
        if (runCatching { assertRemote(found, attempt) }.isFailure) return null
        try { drive.verify(token, found, attempt.archive_sha256, attempt.archive_size) }
        catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { return null }
        val confirmed = try {
            when (found.properties["verificationState"]) {
                // Already marked: reread it, so a change after the listing is still caught.
                "verified" -> drive.metadata(token, found.id)
                "uploaded-unverified" -> drive.markVerified(token, found,
                    found.properties + ("verificationState" to "verified")) {
                    assertGeneration(generation, cycleId, automatic)
                }
                else -> return null
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            return null
        }
        if (runCatching { assertRemote(confirmed, attempt) }.isFailure ||
            confirmed.properties["verificationState"] != "verified") return null
        return attempt.copy(drive_file_id = confirmed.id, state = BackupAttemptState.VERIFYING.name,
            error = null) to confirmed
    }

    private suspend fun refreshWithToken(token: String) {
        val state = requireConnection()
        saveIndex(state, state.connection_generation, listManaged(token, state.folder_id!!), System.currentTimeMillis())
    }

    private suspend fun saveIndex(state: CloudBackupStateEntity, connectionGeneration: Long,
        values: List<RemoteBackupFile>, refreshedAtUtcMs: Long) {
        val rows = values.mapIndexed { position, file -> file.toIndex(state, position) }
        if (!store.replaceIndex(connectionGeneration, rows, refreshedAtUtcMs)) stale()
    }

    /** Another device removed this backup. The list was out of date, so bring it up to date, as far as that is possible now. */
    private suspend fun backupGone(token: String, fileId: String): Nothing {
        store.removeFromIndex(fileId)
        try {
            refreshWithToken(token)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // The missing backup has already left the list; a later refresh picks up anything else.
        }
        throw CloudBackupException(CloudBackupError.BACKUP_NOT_FOUND)
    }

    private suspend fun listManaged(token: String, folderId: String): List<RemoteBackupFile> {
        val result = mutableListOf<RemoteBackupFile>()
        var page: String? = null
        val seen = mutableSetOf<String>()
        do {
            if (page != null && (!seen.add(page) || seen.size > 1000)) throw CloudBackupException(CloudBackupError.DOWNLOAD_FAILED)
            val response = drive.listPage(token, folderId, page)
            result += response.files.filter { it.isManagedBackup(folderId) }
            page = response.nextPageToken
        } while (page != null)
        return result.sortedWith(compareByDescending<RemoteBackupFile> { it.createdTime }.thenByDescending { it.id })
    }

    private suspend fun requireManagedFile(token: String, folderId: String, fileId: String): RemoteBackupFile {
        val value = try { drive.metadata(token, fileId) } catch (error: DriveRequestException) {
            if (error.statusCode == 404) backupGone(token, fileId)
            throw mapDrive(error, CloudBackupError.DOWNLOAD_FAILED)
        }
        if (!value.isManagedBackup(folderId)) backupGone(token, fileId)
        return value
    }

    private suspend fun trustedNow(state: CloudBackupStateEntity): Long? {
        networkClock.nowUtcMs()?.let { return it }
        if (!network.connected()) return null
        return trustedNow(requireAccess(state.account_reference
            ?: throw CloudBackupException(CloudBackupError.AUTH_REQUIRED)))
    }

    private suspend fun trustedNow(token: String): Long? {
        networkClock.nowUtcMs()?.let { return it }
        return try {
            drive.serverUtcMs(token)
        } catch (error: DriveRequestException) {
            throw mapDrive(error, CloudBackupError.NETWORK_TIME_UNAVAILABLE)
        }
    }

    private suspend fun requireAccess(accountReference: String): String = when (val result = accessProvider.access(accountReference)) {
        is CloudAccessResult.Granted -> result.accessToken
        CloudAccessResult.AuthorizationRequired -> {
            store.update { it.copy(attempt_state = BackupAttemptState.AUTH_REQUIRED.name,
                latest_error = CloudBackupError.AUTH_REQUIRED.name, updated_at_ms = System.currentTimeMillis()) }
            throw CloudBackupException(CloudBackupError.AUTH_REQUIRED)
        }
        CloudAccessResult.Unavailable -> throw CloudBackupException(CloudBackupError.AUTH_FAILED)
    }

    private suspend fun requireConnection(): CloudBackupStateEntity = store.state().also {
        if (it.provider != drive.provider.name || it.folder_id == null || it.account_reference == null) throw CloudBackupException(CloudBackupError.AUTH_REQUIRED)
    }

    private suspend fun assertGeneration(expected: Generation, cycleId: String, automatic: Boolean) {
        if (!isGenerationCurrent(expected, cycleId, automatic)) stale()
    }

    private suspend fun isGenerationCurrent(expected: Generation, cycleId: String,
        automatic: Boolean): Boolean = store.state().allows(expected, cycleId, automatic)

    /**
     * Whether a run begun at [expected] may still act: the same connection and folder, and no restore since it began.
     * An automatic run must also still be the scheduled cycle, which turning automatic backups off or a new interval
     * replaces. A manual run is not tied to the schedule, so changing it while one runs does not cancel that one.
     */
    private fun CloudBackupStateEntity.allows(expected: Generation, cycleId: String, automatic: Boolean): Boolean =
        provider == drive.provider.name && connection_generation == expected.connection && folder_id != null &&
            observed_restore_attempt_id == expected.restore &&
            (!automatic || schedule_generation == expected.schedule && scheduled_cycle_id == cycleId &&
                pause_reason != BackupPauseReason.AFTER_RESTORE.name)

    private suspend fun reconcileRestorePause() {
        val maintenance = database.audit().maintenanceState()
        val restoreId = maintenance.last_restore_attempt_id ?: return
        store.update { state ->
            if (state.observed_restore_attempt_id == restoreId) state
            else state.copy(
                pause_reason = BackupPauseReason.AFTER_RESTORE.name,
                schedule_generation = state.schedule_generation + 1,
                next_due_at_utc_ms = null,
                scheduled_cycle_id = null,
                attempt_state = BackupAttemptState.CANCELLED.name,
                observed_restore_attempt_id = restoreId,
                updated_at_ms = maintenance.last_restore_committed_at_ms ?: System.currentTimeMillis())
        }
    }

    /**
     * An abandoned cycle must not leave its progress on screen. Whatever abandoned it (disconnecting, a schedule
     * change, a restore) already scheduled what comes next; states it set are left alone.
     */
    private suspend fun releaseProgress() {
        store.update { current -> if (current.attempt_state !in PROGRESS_STATES) current else current.copy(
            attempt_state = BackupAttemptState.CANCELLED.name, updated_at_ms = System.currentTimeMillis()) }
    }

    /** The state [BackupAttemptState.CONNECTING] was shown over, put back by [endConnecting]. */
    @Volatile private var connectingOver: String? = null

    /**
     * Shows that a run is on its way. Leaves a run's progress alone, and keeps the last error, which shows again with
     * the result it belongs to when [endConnecting] puts that back.
     */
    private suspend fun showConnecting() {
        val over = store.updateReturning { current ->
            if (current.attempt_state in PROGRESS_STATES) current to null
            else current.copy(attempt_state = BackupAttemptState.CONNECTING.name,
                updated_at_ms = System.currentTimeMillis()) to current.attempt_state
        }
        if (over != null) connectingOver = over
    }

    /** Puts back what [showConnecting] covered, unless the run has shown anything since. */
    private suspend fun endConnecting() {
        val over = connectingOver ?: BackupAttemptState.IDLE.name
        store.update { current ->
            if (current.attempt_state != BackupAttemptState.CONNECTING.name) current
            else current.copy(attempt_state = over, updated_at_ms = System.currentTimeMillis())
        }
    }

    private suspend fun markWaiting(status: BackupAttemptState, error: CloudBackupError) {
        store.update { current -> current.copy(attempt_state = status.name, latest_error = error.name,
            updated_at_ms = System.currentTimeMillis()) }
    }

    private suspend fun scheduleExisting(state: CloudBackupStateEntity, referenceUtcMs: Long) {
        val due = state.next_due_at_utc_ms ?: return
        val cycle = state.scheduled_cycle_id ?: return
        scheduler.replace(due, referenceUtcMs, cycle, database.audit().generation(), state.connection_generation,
            state.schedule_generation)
    }

    /** [keyId] names the root key of an encrypted archive; null for a plain one. */
    private fun metadata(attempt: CloudBackupAttemptEntity, createdAtUtc: String, keyId: String?): Map<String, String> {
        val info = portability.buildInfo()
        return linkedMapOf(
            "app" to "valnook",
            "role" to "backup",
            "backupId" to attempt.backup_id,
            "attemptId" to attempt.attempt_id,
            // Encrypted backups get a format version older apps do not accept, so they never try to open one.
            "formatVersion" to (if (keyId != null) BackupContract.ENCRYPTED_FORMAT_VERSION
                else BackupContract.FORMAT_VERSION).toString(),
            "encryption" to (if (keyId != null) ENCRYPTION_V1 else "none"),
            "dataSchemaVersion" to BackupContract.DATA_SCHEMA_VERSION.toString(),
            "appVersion" to info.appVersion,
            "internalBuildRevision" to info.internalBuildRevision,
            "databaseSchemaVersion" to info.databaseSchemaVersion.toString(),
            "verificationState" to "uploaded-unverified",
            "archiveSha256" to attempt.archive_sha256,
            "snapshotCreatedAtUtc" to createdAtUtc
        ).also { if (keyId != null) it["keyId"] = keyId }
    }

    private fun assertRemote(file: RemoteBackupFile, attempt: CloudBackupAttemptEntity) {
        if (file.trashed || attempt.folder_id !in file.parents || file.size != attempt.archive_size ||
            (file.md5Checksum != null && !file.md5Checksum.equals(attempt.archive_md5, ignoreCase = true)) ||
            file.properties["app"] != "valnook" || file.properties["role"] != "backup" ||
            file.properties["backupId"] != attempt.backup_id ||
            file.properties["attemptId"] != attempt.attempt_id ||
            file.properties["archiveSha256"] != attempt.archive_sha256) verifyFailed()
    }

    private fun verifyFailed(): Nothing = throw CloudBackupException(CloudBackupError.VERIFY_FAILED)
    private fun stale(): Nothing = throw CloudBackupException(CloudBackupError.SESSION_EXPIRED)

    private fun RemoteBackupFile.isManagedBackup(folderId: String): Boolean = !trashed && folderId in parents &&
        name.endsWith(".val_backup") && properties["app"] == "valnook" && properties["role"] == "backup"

    private fun RemoteBackupFile.toIndex(state: CloudBackupStateEntity, position: Int) = CloudBackupIndexEntity(
        id, state.provider, state.account_reference!!, state.folder_id!!, position, name,
        properties["snapshotCreatedAtUtc"].orEmpty(), createdTime, size,
        properties["appVersion"].orEmpty(), properties["internalBuildRevision"].orEmpty(),
        properties["databaseSchemaVersion"]?.toIntOrNull() ?: -1, properties["formatVersion"]?.toIntOrNull() ?: -1,
        properties["dataSchemaVersion"]?.toIntOrNull() ?: -1, properties["verificationState"].orEmpty())

    /** Whether it can be restored depends on the running version, so it is worked out on each read and never saved. */
    private fun CloudBackupIndexEntity.toDescriptor(info: dev.valnook.data.portability.AppBuildInfo) = CloudBackupDescriptor(
        file_id, file_name, snapshot_created_at_utc, drive_created_at_utc, byte_count, app_version, internal_build_revision,
        database_schema_version, format_version, data_schema_version, verification_state,
        verification_state == "verified" &&
            (format_version == BackupContract.FORMAT_VERSION || format_version == BackupContract.ENCRYPTED_FORMAT_VERSION) &&
            data_schema_version <= BackupContract.DATA_SCHEMA_VERSION && database_schema_version <= info.databaseSchemaVersion,
        encrypted = format_version == BackupContract.ENCRYPTED_FORMAT_VERSION)

    private fun CloudBackupStateEntity.toDomain(backups: List<CloudBackupIndexEntity>) = if (provider != drive.provider.name) CloudBackupRuntimeState() else CloudBackupRuntimeState(
        connected = folder_id != null && account_reference != null,
        accountReference = account_reference,
        accountDisplay = account_display,
        folderName = folder_id?.let { CLOUD_BACKUP_FOLDER_NAME },
        automaticEnabled = automatic_enabled,
        intervalHours = interval_hours,
        pauseReason = enumOr(pause_reason, BackupPauseReason.NONE),
        attemptState = enumOr(attempt_state, BackupAttemptState.IDLE),
        latestError = latest_error?.let { enumOr(it, CloudBackupError.INTERNAL) },
        lastAttemptAtUtc = last_attempt_at_utc_ms?.let(::utc),
        lastSuccessAtUtc = last_success_at_utc_ms?.let(::utc),
        nextDueAtUtc = next_due_at_utc_ms?.let(::utc),
        cleanupIncomplete = cleanup_incomplete,
        backups = backups.filter { it.provider == provider && it.account_reference == account_reference && it.folder_id == folder_id }
            .map { it.toDescriptor(portability.buildInfo()) },
        backupsRefreshedAtUtc = backups_refreshed_at_utc_ms?.let(::utc),
        pendingBannerEventId = pending_banner_event_id,
        pendingBannerError = pending_banner_error?.let { enumOr(it, CloudBackupError.INTERNAL) },
        plainBackupsSinceEncryption = plainSinceEncryption(backups.filter {
            it.provider == provider && it.account_reference == account_reference && it.folder_id == folder_id })
    )

    /** A plain backup uploaded after encryption was turned on here, so by a device that does not encrypt. */
    private fun plainSinceEncryption(backups: List<CloudBackupIndexEntity>): Boolean {
        val keys = keys ?: return false
        if (!keys.enabled) return false
        val since = keys.enabledAtMs
        return backups.any { backup ->
            backup.format_version == BackupContract.FORMAT_VERSION &&
                (runCatching { Instant.parse(backup.drive_created_at_utc).toEpochMilli() }.getOrNull() ?: 0L) > since
        }
    }

    private fun mapDrive(error: DriveRequestException, fallback: CloudBackupError): CloudBackupException =
        CloudBackupException(when (error.statusCode) {
            401 -> CloudBackupError.AUTH_REQUIRED
            403 -> CloudBackupError.DRIVE_PERMISSION
            404 -> CloudBackupError.DRIVE_FOLDER_NOT_FOUND
            429 -> CloudBackupError.RATE_LIMITED
            507 -> CloudBackupError.CLOUD_QUOTA
            else -> fallback
        }, error)

    /** Off the caller's thread: a manual backup or a cloud restore starts on the main one, and archives are large. */
    private suspend fun digest(file: File, algorithm: String): String = withContext(Dispatchers.IO) {
        val digest = MessageDigest.getInstance(algorithm)
        file.inputStream().use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                digest.update(buffer, 0, count)
            }
        }
        digest.digest().joinToString("") { "%02x".format(it) }
    }

    private fun safeAddHours(start: Long, hours: Int): Long = try {
        Math.addExact(start, Math.multiplyExact(hours.toLong(), 3_600_000L))
    } catch (error: ArithmeticException) {
        throw CloudBackupException(CloudBackupError.INVALID_INTERVAL, error)
    }

    private fun secureDirectory(file: File) {
        if (!file.exists() && !file.mkdirs()) throw CloudBackupException(CloudBackupError.LOW_STORAGE)
        file.setReadable(false, false); file.setWritable(false, false); file.setExecutable(false, false)
        file.setReadable(true, true); file.setWritable(true, true); file.setExecutable(true, true)
    }

    /**
     * What a cycle depends on. Data edits are not part of it. [restore] is the last restore this device had taken note
     * of when the run began: one committed during the run is noted under another id, and the run stops.
     */
    private data class Generation(val connection: Long, val schedule: Long, val restore: String? = null)

    private companion object {
        val SAFE_ID = Regex("[0-9a-fA-F-]{36}")
        const val ENCRYPTION_V1 = "v1"
        val KEY_PAUSES = BackupPauseReason.entries.filter { it.fromKey }.map { it.name }.toSet()
        val FAILURE_STATES = setOf(BackupAttemptState.FAILED, BackupAttemptState.UNKNOWN_RESULT,
            BackupAttemptState.PREPARATION_FAILED)
        val PROGRESS_STATES = setOf(BackupAttemptState.CONNECTING.name, BackupAttemptState.PREPARING.name,
            BackupAttemptState.UPLOADING.name, BackupAttemptState.VERIFYING.name)
        val RECONCILED_STATES = setOf(BackupAttemptState.UNKNOWN_RESULT.name, BackupAttemptState.UPLOADING.name,
            BackupAttemptState.VERIFYING.name)
        val WAITING_STATES = setOf(BackupAttemptState.WAITING_NETWORK.name,
            BackupAttemptState.WAITING_NETWORK_TIME.name)
        fun utc(value: Long): String = DateTimeFormatter.ISO_INSTANT.format(Instant.ofEpochMilli(value))
        inline fun <reified T : Enum<T>> enumOr(value: String, fallback: T): T =
            enumValues<T>().firstOrNull { it.name == value } ?: fallback
    }
}

fun createCloudBackupCoordinator(
    context: Context,
    database: ValnookDatabase,
    portability: RoomPortabilityEngine,
    accessProvider: CloudAccessProvider,
    scheduler: BackupScheduler,
    networkUtcClock: NetworkUtcClock = AndroidNetworkUtcClock,
    images: dev.valnook.data.image.BillImageStore? = null,
    keys: BackupKeyStore? = null
): CloudBackupCoordinator = GraphTokens(accessProvider).let { tokens -> CloudBackupCoordinator(
    context = context,
    database = database,
    portability = portability,
    accessProvider = tokens,
    drive = OneDriveRestApi(tokens = tokens),
    scheduler = scheduler,
    networkClock = networkUtcClock,
    network = AndroidNetworkAvailability(context),
    images = images,
    keys = keys
) }
