package dev.valnook.data.cloud

import android.content.Context
import androidx.room.withTransaction
import dev.valnook.crypto.KeyFileStatus
import dev.valnook.data.cloud.CloudBackupCoordinator.KeyFolder
import dev.valnook.data.database.BillImageFileEntity
import dev.valnook.data.database.CloudBackupStateEntity
import dev.valnook.data.database.ValnookDatabase
import dev.valnook.data.encryption.BackupKeyStore
import dev.valnook.data.image.BillImagePreferences
import dev.valnook.data.image.BillImageStore
import dev.valnook.domain.cloud.*
import dev.valnook.domain.model.BillImageRules
import dev.valnook.domain.model.WalletImageFormat
import java.io.ByteArrayOutputStream
import java.io.OutputStream
import java.time.Instant
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** What the image sync needs from the backup coordinator, which owns the connection. */
internal interface CloudImageAccess {
    suspend fun requireAccess(accountReference: String): String
    suspend fun requireConnection(): CloudBackupStateEntity
    suspend fun trustedNow(token: String): Long?
    fun keyFolder(token: String, folderId: String): KeyFolder
    suspend fun listManaged(token: String, folderId: String): List<RemoteBackupFile>
}

/**
 * Whether a backup run still owns the connection: [ensureCurrent] throws once a disconnect, schedule change or restore
 * has made it stale, [isCurrent] only tells. [connection] is the connection generation the run started with.
 */
internal class RunCheck(val connection: Long, val ensureCurrent: suspend () -> Unit, val isCurrent: suspend () -> Boolean)

/**
 * Bill pictures in OneDrive, for [CloudBackupCoordinator]: the upload after each backup, moves between the plain and
 * encrypted pools, clean-up of pictures no kept backup holds, fetching pictures back to this device, and the status the
 * backup page shows. It does not connect, schedule or back up data; the coordinator does, and hands each run's checks
 * in as a [RunCheck]. One picture transfer runs at a time.
 */
internal class CloudImageSync(
    context: Context,
    private val database: ValnookDatabase,
    private val drive: CloudDriveApi,
    private val network: NetworkAvailability,
    private val store: PersistentCloudBackupStore,
    /** The bill picture files; without it backups leave pictures alone. */
    private val images: BillImageStore?,
    private val keys: BackupKeyStore?,
    private val access: CloudImageAccess,
) {
    private val appContext = context.applicationContext

    private val imageProgress = MutableStateFlow(CloudImageStatus())
    /** One picture transfer at a time: a backup's upload or a fetch. */
    private val imageTransfer = Mutex()
    @Volatile private var imageStop = false
    private val imagePrefs = appContext.getSharedPreferences("valnook_cloud_images", Context.MODE_PRIVATE)
    private val noticeRead = MutableStateFlow(imagePrefs.getBoolean("notice_read", false))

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

    fun observeImages(): Flow<CloudImageStatus> =
        combine(imageProgress, database.bills().observeImageCounts(), noticeRead, store.observe()) { progress, counts, read, state ->
            progress.copy(notUploaded = counts.not_uploaded, onlyInCloud = counts.only_in_cloud, onDevice = counts.on_device,
                missing = counts.missing, noticeNeeded = state.folder_id != null && !read)
        }

    fun stopImageTransfer() { imageStop = true }

    fun acknowledgeImageNotice() {
        imagePrefs.edit().putBoolean("notice_read", true).apply()
        noticeRead.value = true
    }

    suspend fun refreshImages() {
        if (images == null) return
        val state = store.state()
        if (state.folder_id == null || state.account_reference == null || !network.connected()) return
        val token = access.requireAccess(state.account_reference)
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
    var imageKeySteps: (suspend (folder: KeyFolder) -> Unit)? = null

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
                ?.takeIf { it.keyId == keys.keyId && it.status == KeyFileStatus.ACTIVE } ?: return null
            return keys.root()?.use { root ->
                if (!file.verify(root)) return@use null
                // Generations the key file holds again (encryption turned back on with the same key) are its own.
                keys.dropRetired(file.imageKeyIds)
                PicturePools.encrypting(file, root, keys.retiredImageKeys(folderId))
            }
        }
        current()?.let { return it }
        if (!addKey) return null
        imageKeySteps?.invoke(access.keyFolder(token, folderId))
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
    class RunPictures(val pools: PicturePools, val folder: String)

    /**
     * Before the snapshot goes up: claims the pool new pictures go to and writes there the list of pictures the
     * snapshot holds, so every backup kept later has one. Null when there is nothing about pictures to do or they
     * cannot be handled now; encryption on without pools to use counts as the latter.
     */
    suspend fun prepareImages(token: String, folderId: String, backupId: String, keys: Set<String>,
        runCheck: RunCheck): RunPictures? {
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
            val folder = drive.claimImageFolder(token, folderId, pool) { runCheck.ensureCurrent() }
                ?: return null.also { pools.close() }
            drive.writeImageList(token, folder, pool, backupId, pools.encodeList(pool, backupId, keys)) {
                runCheck.ensureCurrent()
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
    suspend fun syncImages(token: String, folderId: String, run: RunPictures, runCheck: RunCheck) {
        val store = images ?: return
        val pools = run.pools
        val target = pools.target
        imageStop = false
        imageTransfer.withLock {
            store.hold().use {
                try {
                    val candidates = candidates()
                    val listed = listPools(token, folderId, pools, run.folder)
                    recordListing(pools, listed, candidates, runCheck.connection)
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
                        runCheck.ensureCurrent()
                        val bytes = withContext(Dispatchers.IO) { store.file(key).readBytes() }
                        if (digestOf(bytes) != key) {
                            // A damaged file must not reach OneDrive; it can come back from there if it is there.
                            store.dropCorrupt(key)
                        } else {
                            val sealed = pools.seal(target, key, bytes)
                            val uploaded = drive.uploadImage(token, run.folder, target, pools.name(target, key), sealed) {
                                runCheck.ensureCurrent()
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
                        migratePictures(token, folderId, pools, listed, sources, damaged, runCheck)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        // Every picture is still in one pool or the other; the next run goes on from there.
                    }
                    // Damaged copies stay where they are and are never moved, so they are not counted as waiting. A
                    // connection ended during the run took its count with it (see disconnect).
                    if (runCheck.isCurrent()) {
                        recordMove(sources.sumOf { it.files.size } - damaged.size,
                            if (pools.encrypting) CloudImageMove.ENCRYPT else CloudImageMove.DECRYPT)
                    }
                    try {
                        cleanImages(token, folderId, pools, listed, runCheck)
                        finishRetired(token, folderId, pools, listed) { runCheck.ensureCurrent() }
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        // Clean-up is tried again after the next backup; nothing is lost by waiting.
                    }
                    // With every picture safely in OneDrive, the automatic clean-up may let old ones leave this device;
                    // not after a disconnect, which leaves them in an account this device no longer reaches.
                    if (runCheck.isCurrent()) {
                        store.autoClean(BillImagePreferences.of(appContext))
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
    var migrationUploads = 50
    var migrationSteps = 200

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
        sources: List<PoolFiles>, damaged: MutableSet<String>, runCheck: RunCheck) {
        val store = images ?: return
        if (sources.isEmpty()) return
        val target = listed.first { it.pool == pools.target }
        val guard: suspend () -> Unit = { runCheck.ensureCurrent() }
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
            access.trustedNow(token)?.let { now ->
                val backups = access.listManaged(token, folderId).mapNotNull { it.properties["backupId"] }.toSet()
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
    private suspend fun soundCopy(token: String, store: BillImageStore, source: PoolFiles,
        image: String, file: RemoteImageFile, pools: PicturePools): ByteArray? {
        if (store.has(image)) {
            val local = withContext(Dispatchers.IO) { runCatching { store.file(image).readBytes() }.getOrNull() }
            if (local != null && digestOf(local) == image) return local
        }
        val stored = try {
            download(token, source.folder, source.pool, file.name,
                pools.storedSize(source.pool, BillImageRules.MAX_BYTES.toLong()))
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
        runCheck: RunCheck) {
        val dao = database.bills()
        val inUse = dao.imageKeysInUse().toSet()
        val guard: suspend () -> Unit = { runCheck.ensureCurrent() }
        try {
            val now = access.trustedNow(token) ?: return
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
            val managed = access.listManaged(token, folderId)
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
            recordListing(pools, listed, candidates(), runCheck.connection)
        }
    }

    suspend fun fetchImages(keys: Collection<String>): Int {
        val store = images ?: return 0
        val wanted = keys.filter { BillImageRules.validKey(it) && !store.has(it) }.distinct()
        if (wanted.isEmpty()) return 0
        val state = access.requireConnection()
        val token = access.requireAccess(state.account_reference ?: throw CloudBackupException(CloudBackupError.AUTH_REQUIRED))
        return readingPools(token, state.folder_id!!).use { pools ->
            val folders = pools.readable.mapNotNull { pool ->
                drive.findImageFolder(token, state.folder_id!!, pool)?.let { pool to it }
            }.toMap()
            if (folders.isEmpty()) 0 else fetch(token, pools, folders, wanted)
        }
    }

    suspend fun fetchMissingImages(attachedSinceMs: Long?): Int {
        val store = images ?: return 0
        val state = access.requireConnection()
        val token = access.requireAccess(state.account_reference ?: throw CloudBackupException(CloudBackupError.AUTH_REQUIRED))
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
                                pools.storedSize(pool, BillImageRules.MAX_BYTES.toLong()))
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
        val out = ByteArrayOutputStream()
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
                dao.putImageFile(BillImageFileEntity(image, null, null, null, null, null)
                    .cloud(found.first, found.second, now))
            }
        }
    }

    /** A picture just uploaded to [pool], the target, which ranks above any other. */
    private suspend fun recordUploaded(pool: ImagePool, image: String, file: RemoteImageFile) {
        val dao = database.bills()
        dao.putImageFile((dao.imageFile(image) ?: BillImageFileEntity(image, null, null, null,
            null, null)).cloud(pool, file, System.currentTimeMillis()))
    }

    private fun BillImageFileEntity.cloud(pool: ImagePool, file: RemoteImageFile, now: Long) =
        copy(cloud_size = file.size, cloud_quick_xor = file.quickXor, cloud_seen_at_ms = now, cloud_pool = pool.record)

    /** OneDrive no longer has this picture, or was asked to let it go. */
    private suspend fun forgetCloud(key: String) {
        val dao = database.bills()
        val old = dao.imageFile(key) ?: return
        if (old.local_saved_at_ms == null) dao.deleteImageFile(key)
        else dao.putImageFile(old.copy(cloud_size = null, cloud_quick_xor = null, cloud_seen_at_ms = null,
            cloud_delete_requested_at_ms = null, cloud_pool = null))
    }

    private fun digestOf(bytes: ByteArray) = WalletImageFormat.digest(bytes)

    /** Shows that a backup run is checking its pictures, between its upload and their sync. */
    fun checking(on: Boolean) = imageProgress.update { it.copy(checking = on) }

    /**
     * What this device knew about OneDrive's pictures belongs to the connection that just ended; the files there stay.
     * A run still on its way records nothing more about them (see recordListing).
     */
    suspend fun forgetConnection() {
        database.bills().forgetCloudCopies()
        database.bills().dropEmptyImageRecords()
        imageProgress.value = CloudImageStatus()
        imagePrefs.edit().remove("move_left").remove("move_way").apply()
    }
}
