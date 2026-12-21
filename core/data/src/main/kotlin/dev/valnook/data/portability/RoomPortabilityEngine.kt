package dev.valnook.data.portability

import android.content.Context
import android.os.storage.StorageManager
import dev.valnook.crypto.AfterUnlock
import dev.valnook.crypto.BackupContainer
import dev.valnook.crypto.ContainerHeader
import dev.valnook.crypto.ContainerKind
import dev.valnook.crypto.CorruptedDataException
import dev.valnook.crypto.KeyDecisions
import dev.valnook.crypto.KeyFile
import dev.valnook.crypto.LocalKeyState
import dev.valnook.crypto.RestoreKeyDecision
import dev.valnook.crypto.RestoreSource
import dev.valnook.crypto.RootKey
import dev.valnook.data.database.ValnookDatabase
import dev.valnook.data.encryption.ArchiveCrypto
import dev.valnook.data.encryption.ArchiveKey
import dev.valnook.data.encryption.BackupKeyStore
import dev.valnook.data.encryption.RestoredKey
import dev.valnook.data.encryption.RestoredKeys
import dev.valnook.domain.encryption.BackupUnlock
import dev.valnook.domain.model.AppLanguage
import dev.valnook.domain.model.AppearanceSettings
import dev.valnook.domain.model.AppearanceStore
import dev.valnook.domain.portability.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.UUID

class RoomPortabilityEngine(
    context: Context,
    private val db: ValnookDatabase,
    private val clock: Clock,
    private val buildInfo: AppBuildInfo,
    private val limits: BackupReadLimits = BackupReadLimits(),
    /** Backup encryption of the real data; null for demo and test databases, whose backups stay plain. */
    private val keys: BackupKeyStore? = null,
    /** What encrypted backups carry besides the data; asked only for an encrypted backup. */
    private val secureSource: SecureBackupSource? = null,
    /**
     * The appearance backups carry and a restore puts back; null for tests that leave it out, whose backups carry the
     * defaults and whose restores leave it alone.
     */
    private val appearance: AppearanceStore? = null
) {
    private val appContext = context.applicationContext
    private val workRoot = File(appContext.cacheDir, "valnook-portability").also(BackupSnapshotWriter::secureDirectory)
    private val archiveReader = ArchiveReader(appContext, buildInfo, limits, workRoot)
    private val importer = RestoreImporter(db, clock)

    fun buildInfo(): AppBuildInfo = buildInfo

    suspend fun generation(): Long = db.audit().generation()

    suspend fun createBackup(
        backupId: String,
        output: OutputStream,
        progress: (PortabilityProgress) -> Unit
    ): PortableFileResult {
        val key = ArchiveCrypto.currentKey(keys)
        try {
            val archive = writeArchive(backupId, key, progress)
            try {
                progress(PortabilityProgress(PortabilityStage.COPYING_OUTPUT, archive.result.recordCount))
                archive.file.inputStream().use { it.copyTo(output, COPY_BUFFER_SIZE) }
                output.flush()
                progress(PortabilityProgress(PortabilityStage.COMPLETE, archive.result.recordCount))
                return archive.result
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                throw PortabilityException(PortabilityErrorCode.OUTPUT_UNAVAILABLE, error)
            } finally {
                archive.file.parentFile?.deleteRecursively()
            }
        } finally {
            key?.root?.close()
        }
    }

    /** A checked archive in the private work folder; the caller deletes [file]'s folder. */
    internal class WrittenArchive(val file: File, val result: PortableFileResult)

    /**
     * A backup for the cloud, moved to [CloudArchive.file]. [imageKeys] are the bill pictures it holds, read before
     * encryption; [keyId] names the root key it is encrypted with, null for a plain archive.
     */
    internal class CloudArchive(val file: File, val result: PortableFileResult, val imageKeys: Set<String>,
        val keyId: String?)

    /** Writes a backup into [target] for a cloud upload, encrypted when encryption is on. */
    internal suspend fun createCloudBackup(backupId: String, target: File): CloudArchive {
        val key = ArchiveCrypto.currentKey(keys)
        try {
            var imageKeys = emptySet<String>()
            val archive = writeArchive(backupId, key, {}) { imageKeys = archiveImageKeys(it) }
            try {
                withContext(Dispatchers.IO) {
                    if (!archive.file.renameTo(target)) {
                        archive.file.inputStream().use { input -> target.outputStream().use { input.copyTo(it) } }
                    }
                }
            } finally {
                archive.file.parentFile?.deleteRecursively()
            }
            return CloudArchive(target, archive.result, imageKeys, key?.file?.keyId?.hex)
        } finally {
            key?.root?.close()
        }
    }

    /**
     * What [secureSource] gives for an archive encrypted with [key]; null when it gives nothing. A failing source or
     * entries of another root key fail the backup rather than leave out what the user asked it to carry.
     */
    private suspend fun secureEntries(key: ArchiveKey): SecureEntries? {
        val entries = try {
            secureSource?.entries(key)
        } catch (error: Exception) {
            throw PortabilityException(PortabilityErrorCode.OUTPUT_UNAVAILABLE, error)
        }?.takeUnless { it.isEmpty } ?: return null
        if (!entries.belongsTo(key.file.keyId)) throw PortabilityException(PortabilityErrorCode.OUTPUT_UNAVAILABLE)
        return entries
    }

    /** The pictures a backup ZIP holds, read from its attachment rows. */
    private fun archiveImageKeys(archive: File): Set<String> = java.util.zip.ZipFile(archive).use { zip ->
        val entry = zip.getEntry("data/bill_attachments.jsonl") ?: return emptySet()
        zip.getInputStream(entry).bufferedReader(Charsets.UTF_8).useLines { lines ->
            lines.filter { it.isNotBlank() }.map { org.json.JSONObject(it).getString("image_key") }
                .filter(dev.valnook.domain.model.BillImageRules::validKey).toSet()
        }
    }

    /**
     * Writes a backup archive and checks it: the ZIP is read back as a restore would, then, with [key], encrypted and
     * decrypted once more against the ZIP's hash. The result's hash and size are of [WrittenArchive.file], so of the
     * ciphertext when encrypted. With [key], the ZIP also holds what [secureSource] gives for it. [inspectPlain] sees
     * the checked ZIP before encryption.
     */
    internal suspend fun writeArchive(
        backupId: String,
        key: ArchiveKey?,
        progress: (PortabilityProgress) -> Unit,
        inspectPlain: (File) -> Unit = {}
    ): WrittenArchive {
        progress(PortabilityProgress(PortabilityStage.PREPARING_SNAPSHOT))
        val secure = key?.let { secureEntries(it) }
        val value = readSnapshot {
            BackupSnapshotWriter(it, clock, buildInfo, workRoot, limits,
                appearance?.settings?.value ?: AppearanceSettings()).create(backupId, secure)
        }
        try {
            progress(PortabilityProgress(PortabilityStage.VALIDATING_PACKAGE, value.recordCount))
            val check = archiveReader.stage(value.archive, value.packageSha256, "self-check.val_backup", generation(),
                key?.file?.keyId)
            try {
                if (check.secure?.walletCopies?.size != secure?.walletCopies?.size ||
                    (check.secure?.aiKey == null) != (secure?.aiKey == null) ||
                    (check.secure?.quoteKeys == null) != (secure?.quoteKeys == null) ||
                    (check.secure?.walletKeyFile == null) != (secure?.walletKeyFile == null)) {
                    throw PortabilityException(PortabilityErrorCode.OUTPUT_UNAVAILABLE)
                }
            } finally {
                archiveReader.close(check)
            }
            withContext(Dispatchers.IO) { inspectPlain(value.archive) }
            var file = value.archive
            var sha256 = value.packageSha256
            if (key != null) {
                // The ZIP and its encrypted copy exist together; the check decrypts without writing a file.
                if (!hasRoom(workRoot, maxOf(MINIMUM_FREE_SPACE, value.archive.length() * 2))) {
                    throw PortabilityException(PortabilityErrorCode.STORAGE_FULL)
                }
                val encrypted = File(value.archive.parentFile, "encrypted.val_backup")
                sha256 = withContext(Dispatchers.IO) {
                    ArchiveCrypto.encryptChecked(value.archive, value.packageSha256, encrypted, key, backupId,
                        Instant.parse(value.manifest.createdAtUtc))
                }
                value.archive.delete()
                file = encrypted
            }
            return WrittenArchive(file, PortableFileResult(
                fileName = BackupSnapshotWriter.fileName(clock.instant(), backupId),
                byteCount = file.length(),
                sha256 = sha256,
                recordCount = value.recordCount,
                createdAtUtc = value.manifest.createdAtUtc,
                outputVerified = false
            ))
        } catch (error: Exception) {
            value.archive.parentFile?.deleteRecursively()
            if (error is PortabilityException || error is CancellationException) throw error
            throw PortabilityException(PortabilityErrorCode.OUTPUT_UNAVAILABLE, error)
        }
    }

    /**
     * Copies [input] into the work folder and stages it for a restore. An encrypted backup is decrypted there first:
     * with this device's key when the backup was made with it, otherwise with [unlock], and without either it fails
     * with [PortabilityErrorCode.SECRET_REQUIRED]. Restoring a file never changes this device's key. A cloud backup
     * comes with its folder's [cloudKeyFile]: opened with [unlock], the folder's key is taken over when the restore
     * commits, if that file vouches for it.
     */
    suspend fun prepareRestore(
        input: InputStream,
        sourceName: String,
        unlock: BackupUnlock? = null,
        cloudKeyFile: ByteArray? = null,
        progress: (PortabilityProgress) -> Unit
    ): StagedRestore {
        progress(PortabilityProgress(PortabilityStage.COPYING_INPUT))
        val inputDir = File(workRoot, "input-${UUID.randomUUID()}").also(BackupSnapshotWriter::secureDirectory)
        val packageFile = File(inputDir, "candidate.val_backup")
        val digest = MessageDigest.getInstance("SHA-256")
        var bytes = 0L
        try {
            FileOutputStream(packageFile).use { output ->
                val buffer = ByteArray(COPY_BUFFER_SIZE)
                while (true) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    bytes = try { Math.addExact(bytes, read.toLong()) } catch (_: ArithmeticException) { limit() }
                    if (bytes > limits.maxArchiveBytes) limit()
                    if (!hasRoom(appContext.cacheDir, maxOf(MINIMUM_FREE_SPACE, bytes * 2))) {
                        throw PortabilityException(PortabilityErrorCode.STORAGE_FULL)
                    }
                    digest.update(buffer, 0, read)
                    output.write(buffer, 0, read)
                }
            }
            if (bytes == 0L) throw PortabilityException(PortabilityErrorCode.INVALID_ARCHIVE)
            progress(PortabilityProgress(PortabilityStage.VALIDATING_INPUT))
            val sha256 = digest.digest().joinToString("") { "%02x".format(it) }
            val head = packageFile.inputStream().use { it.readNBytes(BackupContainer.SNIFF_SIZE) }
            if (BackupContainer.sniff(head) != ContainerKind.ENCRYPTED) {
                unlock?.clear()
                return archiveReader.stage(packageFile, sha256, sourceName, generation()).alsoDropPackage()
            }
            val header = ArchiveCrypto.readHeader(packageFile)
            val plain = File(inputDir, "candidate-plain.val_backup")
            val (root, restored) = restoreRoot(header, unlock, cloudKeyFile)
            try {
                return root.use {
                    // The copy, its plaintext and the extracted files: three times the archive in all.
                    if (!hasRoom(appContext.cacheDir, maxOf(MINIMUM_FREE_SPACE, bytes * 2))) {
                        throw PortabilityException(PortabilityErrorCode.STORAGE_FULL)
                    }
                    withContext(Dispatchers.IO) { ArchiveCrypto.decryptToFile(packageFile, root, plain) }
                    packageFile.delete()
                    val staged = archiveReader.stage(plain, sha256, sourceName, generation(), header.keyId)
                        .alsoDropPackage()
                    // Checked and opened while the key is at hand: it is closed before the user decides, and a commit
                    // needs none. A key file not signed by this root key is never kept to open copies with.
                    var aiKey: ByteArray? = null
                    val quoteKeys = try {
                        if (staged.secure?.walletKeyFile?.verify(root) == false) throw CorruptedDataException()
                        aiKey = staged.secure?.aiKey?.open(root)
                        staged.secure?.quoteKeys?.open(root)
                    } catch (error: Exception) {
                        aiKey?.fill(0)
                        archiveReader.close(staged)
                        throw PortabilityException(PortabilityErrorCode.INVALID_ARCHIVE, error)
                    }
                    staged.copy(encryptedKeyId = header.keyId.hex, restoredKey = restored, aiKey = aiKey,
                        quoteKeys = quoteKeys)
                }
            } catch (error: Throwable) {
                restored?.close()
                throw error
            }
        } catch (error: PortabilityException) {
            inputDir.deleteRecursively()
            throw error
        } catch (cancelled: CancellationException) {
            inputDir.deleteRecursively()
            throw cancelled
        } catch (error: Exception) {
            inputDir.deleteRecursively()
            throw PortabilityException(PortabilityErrorCode.INPUT_UNAVAILABLE, error)
        }
    }

    /**
     * The key that opens [header]: this device's own when it made the backup, else the one [unlock] opens. For a cloud
     * backup the second is also the key to take over when [cloudKeyFile] vouches for it.
     */
    private fun restoreRoot(header: ContainerHeader, unlock: BackupUnlock?,
        cloudKeyFile: ByteArray?): Pair<RootKey, RestoredKey?> {
        val local = keys?.localState() ?: LocalKeyState.OFF
        val source = if (cloudKeyFile != null && keys != null) RestoreSource.CLOUD else RestoreSource.LOCAL_FILE
        val decision = KeyDecisions.forRestore(local, header.keyId, source)
        if (decision == RestoreKeyDecision.UseLocalKey) {
            unlock?.clear()
            return local.root!! to null
        }
        local.root?.close()
        val root = unlockArchive(header, unlock ?: throw PortabilityException(PortabilityErrorCode.SECRET_REQUIRED),
            cloudKeyFile)
        val after = (decision as RestoreKeyDecision.NeedSecret).afterUnlock
        // A key file older than the one this device last took from the folder is an old one put back: its key only
        // decrypts this backup, so the preview does not offer to take it over ([RestoredKeys.stage] checks it again).
        val restored = if (after == AfterUnlock.KEEP_LOCAL) null
            else RestoredKey.checked(root, cloudKeyFile, replaces = after == AfterUnlock.ASK_OVERWRITE)
                ?.let { key ->
                    key.takeIf { it.file.keyId == header.keyId && !KeyDecisions.isOlder(it.file, keys!!.lastTaken()) }
                        ?: null.also { key.close() }
                }
        if (restored != null && RestoredKeys.changePending(keys!!)) {
            restored.close()
            root.close()
            throw PortabilityException(PortabilityErrorCode.ENCRYPTION_CHANGE_PENDING)
        }
        return root to restored
    }

    /**
     * The header's locks are those of the day the backup was made. For a cloud backup the folder's key file holds the
     * current ones, so a passphrase changed since then opens it too.
     */
    private fun unlockArchive(header: ContainerHeader, unlock: BackupUnlock, cloudKeyFile: ByteArray?): RootKey {
        val file = cloudKeyFile?.let { runCatching { KeyFile.parse(it) }.getOrNull() }
            ?.takeIf { it.keyId == header.keyId } ?: return ArchiveCrypto.unlock(header, unlock)
        // Unchanged since the backup: the same lock, and for a passphrase the same Argon2 salt and parameters, gives
        // the same result, so a secret the header refuses is not run through another derivation for the same answer.
        val sameLock = when (unlock) {
            is BackupUnlock.Passphrase ->
                header.kdf == file.kdf && header.passphraseRoot.contentEquals(file.passphraseRoot)
            is BackupUnlock.RecoveryKey -> header.recoveryRoot.contentEquals(file.recoveryRoot)
        }
        if (sameLock) return ArchiveCrypto.unlock(header, unlock)
        val again = when (unlock) {
            is BackupUnlock.Passphrase -> BackupUnlock.Passphrase(unlock.chars.copyOf())
            is BackupUnlock.RecoveryKey -> BackupUnlock.RecoveryKey(unlock.chars.copyOf())
        }
        try {
            return try {
                ArchiveCrypto.unlock(header, unlock)
            } catch (error: PortabilityException) {
                if (error.errorCode != PortabilityErrorCode.WRONG_SECRET) throw error
                ArchiveCrypto.unlock(file, again)
            }
        } finally {
            again.clear()
        }
    }

    /**
     * The archive copy (for an encrypted backup, its plaintext) is read in full once staged; it does not wait beside
     * the extracted files while the preview is open.
     */
    private fun StagedRestore.alsoDropPackage(): StagedRestore = also { packageFile.delete() }

    private fun BackupUnlock.clear() = when (this) {
        is BackupUnlock.Passphrase -> chars.fill('\u0000')
        is BackupUnlock.RecoveryKey -> chars.fill('\u0000')
    }

    /**
     * Commits [staged]. A key the restore brings ([StagedRestore.restoredKey]) waits beside the current one during the
     * commit and becomes this device's key right after it; a kill in between is settled at the next app start. That
     * commit holds [BackupKeyStore.changes], so no backup run or key operation sees the key change half way.
     */
    suspend fun commitRestore(staged: StagedRestore, progress: (PortabilityProgress) -> Unit): RestoreResult {
        progress(PortabilityProgress(PortabilityStage.RESTORING, staged.totalRecordCount))
        val keys = keys
        val restored = staged.restoredKey
        val commit = if (keys == null || restored == null) importer.commit(staged, staged.generationAtPreview)
            else keys.changes.withLock { commitTakingKey(keys, staged, restored) }
        // The restore stands if the appearance cannot be saved; the device then keeps its own.
        val restoredAppearance = staged.appearance
        if (appearance != null && restoredAppearance != null) withContext(NonCancellable) {
            runCatching { appearance.save(restoredAppearance) }
        }
        progress(PortabilityProgress(PortabilityStage.COMPLETE, staged.totalRecordCount))
        return RestoreResult(commit.attemptId, commit.datasetGeneration, commit.committedAtUtc,
            commit.ledgerTimeZoneChanged, commit.ledgerTimeZoneFallback)
    }

    private suspend fun commitTakingKey(keys: BackupKeyStore, staged: StagedRestore,
        restored: RestoredKey): RestoreCommit {
        if (RestoredKeys.changePending(keys)) throw PortabilityException(PortabilityErrorCode.ENCRYPTION_CHANGE_PENDING)
        if (!stillTakes(keys, restored)) return importer.commit(staged, staged.generationAtPreview)
        try {
            RestoredKeys.stage(keys, restored, db.audit().maintenanceState().last_restore_attempt_id)
        } catch (error: Exception) {
            throw PortabilityException(PortabilityErrorCode.ENCRYPTION_KEY_UNAVAILABLE, error)
        }
        var failure: Throwable? = null
        try {
            return importer.commit(staged, staged.generationAtPreview)
        } catch (error: Throwable) {
            failure = error
            throw error
        } finally {
            withContext(NonCancellable) {
                try {
                    RestoredKeys.settle(keys, db.audit().maintenanceState().last_restore_attempt_id,
                        clock.millis(), dropUncommitted = true)
                } catch (error: Exception) {
                    // Settled again at the next backup run or app start; the commit's own outcome stands.
                    failure?.addSuppressed(error)
                }
            }
        }
    }

    /**
     * Whether [restored] is still to become this device's key, decided again now: this device may have turned
     * encryption on or off, or taken another key, since the preview. A replacement the user was not asked about is a
     * stale preview.
     */
    private fun stillTakes(keys: BackupKeyStore, restored: RestoredKey): Boolean {
        val local = keys.localState()
        val decision = try {
            KeyDecisions.forRestore(local, restored.file.keyId, RestoreSource.CLOUD)
        } finally {
            local.root?.close()
        }
        if (decision !is RestoreKeyDecision.NeedSecret) return false
        return when (decision.afterUnlock) {
            AfterUnlock.KEEP_LOCAL -> false
            AfterUnlock.SAVE -> true
            AfterUnlock.ASK_OVERWRITE ->
                if (restored.replaces) true else throw PortabilityException(PortabilityErrorCode.STALE_PREVIEW)
        }
    }

    fun close(staged: StagedRestore) {
        staged.aiKey?.fill(0)
        staged.quoteKeys?.fill(0)
        staged.restoredKey?.close()
        archiveReader.close(staged)
    }

    /**
     * Runs [block] on a copy of the database as it was at one moment, so writing a backup or a workbook, which takes
     * long, never holds the write lock: saving goes on meanwhile. The copy is made on a read-only connection of its own
     * (a reader does not block writers in WAL mode). It is a plain copy of all the data, so it stays in the private
     * work folder and goes when [block] ends; a copy left by a process that died is cleared with that folder at start.
     */
    internal suspend fun <T> readSnapshot(block: suspend (ValnookDatabase) -> T): T {
        val file = File(workRoot, "snapshot-${UUID.randomUUID()}.db")
        try {
            withContext(Dispatchers.IO) { copyDatabaseInto(file) }
            val copy = ValnookDatabase.staging(appContext, file.path)
            try { return block(copy) } finally { copy.close() }
        } finally {
            android.database.sqlite.SQLiteDatabase.deleteDatabase(file)
        }
    }

    private fun copyDatabaseInto(file: File) {
        val path = db.openHelper.readableDatabase.path
        // An in-memory database (tests) has no file another connection could open; it is copied on its own connection.
        if (path == null || path == ":memory:" || path.isBlank()) {
            db.openHelper.writableDatabase.execSQL("VACUUM INTO ?", arrayOf<Any>(file.path))
            return
        }
        android.database.sqlite.SQLiteDatabase.openDatabase(path, null, android.database.sqlite.SQLiteDatabase.OPEN_READONLY)
            .use { it.execSQL("VACUUM INTO ?", arrayOf<Any>(file.path)) }
    }

    suspend fun exportWorkbook(
        reportId: String,
        language: AppLanguage,
        demo: Boolean,
        output: OutputStream,
        progress: (PortabilityProgress) -> Unit
    ): PortableFileResult {
        progress(PortabilityProgress(PortabilityStage.PREPARING_SNAPSHOT))
        val workbook = readSnapshot { SpreadsheetWriter(it, clock, buildInfo, workRoot).create(reportId, language, demo) }
        try {
            progress(PortabilityProgress(PortabilityStage.COPYING_OUTPUT, workbook.recordCount))
            workbook.file.inputStream().use { it.copyTo(output, COPY_BUFFER_SIZE) }
            output.flush()
            progress(PortabilityProgress(PortabilityStage.COMPLETE, workbook.recordCount))
            return PortableFileResult(workbook.fileName, workbook.file.length(), workbook.sha256,
                workbook.recordCount, workbook.createdAtUtc, outputVerified = false)
        } catch (error: PortabilityException) {
            throw error
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            throw PortabilityException(PortabilityErrorCode.OUTPUT_UNAVAILABLE, error)
        } finally {
            workbook.file.parentFile?.deleteRecursively()
        }
    }

    fun preview(staged: StagedRestore): RestorePreview = RestorePreview(
        candidateId = staged.candidateId,
        sourceName = staged.sourceName,
        packageSha256 = staged.packageSha256,
        backupId = staged.manifest.backupId,
        createdAtUtc = staged.manifest.createdAtUtc,
        appVersion = staged.manifest.producer.appVersion,
        appVersionCode = staged.manifest.producer.appVersionCode,
        internalBuildRevision = staged.manifest.producer.internalBuildRevision,
        databaseSchemaVersion = staged.manifest.producer.databaseSchemaVersion,
        formatVersion = BackupContract.FORMAT_VERSION,
        dataSchemaVersion = staged.manifest.dataSchemaVersion,
        accountCount = staged.manifest.accountCount,
        cashAccountCount = staged.manifest.cashAccountCount,
        tradeCount = staged.manifest.tradeCount,
        totalRecordCount = staged.totalRecordCount,
        auditEventCount = staged.manifest.auditEventCount,
        auditCoverageStartUtc = staged.auditCoverageStartMs?.let { UTC.format(Instant.ofEpochMilli(it)) },
        auditCoverageComplete = staged.auditCoverageComplete,
        warnings = buildList {
            add("OVERWRITES_ALL_FINANCIAL_AND_DISPLAY_DATA")
            if (staged.encryptedKeyId == null) add("UNENCRYPTED_ARCHIVE")
            if (!staged.auditCoverageComplete) add("LEGACY_AUDIT_HISTORY_INCOMPLETE")
        },
        encrypted = staged.encryptedKeyId != null,
        keyId = staged.encryptedKeyId,
        keyChange = when {
            staged.restoredKey == null -> RestoreKeyChange.NONE
            staged.restoredKey.replaces -> RestoreKeyChange.REPLACE
            else -> RestoreKeyChange.SAVE
        }
    )

    private fun limit(): Nothing = throw PortabilityException(PortabilityErrorCode.LIMIT_EXCEEDED)

    /**
     * Whether [dir]'s volume has [needed] bytes free. Cached files the system may clear count as free: usableSpace
     * leaves them out and would refuse a backup or restore the device has room for. When they are needed they are
     * cleared here, with [MINIMUM_FREE_SPACE] more, so a copy that checks after every block does not ask again for
     * each one. Blocks on the storage service: call it where file work already runs.
     */
    private fun hasRoom(dir: File, needed: Long): Boolean {
        if (dir.usableSpace >= needed) return true
        val storage = appContext.getSystemService(StorageManager::class.java) ?: return false
        return try {
            val volume = storage.getUuidForPath(dir)
            val allocatable = storage.getAllocatableBytes(volume)
            if (allocatable < needed) return false
            storage.allocateBytes(volume, minOf(allocatable, needed + MINIMUM_FREE_SPACE))
            true
        } catch (_: IOException) {
            false
        }
    }

    private companion object {
        const val COPY_BUFFER_SIZE = 64 * 1024
        const val MINIMUM_FREE_SPACE = 16L * 1024L * 1024L
        val UTC: DateTimeFormatter = DateTimeFormatter.ISO_INSTANT.withZone(ZoneOffset.UTC)
    }
}
