package dev.valnook.data.cloud

import dev.valnook.domain.cloud.*
import java.io.File
import java.io.OutputStream
import java.security.MessageDigest
import java.time.Instant

// Fakes shared by the cloud backup and backup encryption device tests. Synthetic data only.

internal class MutableNetworkClock(var value: Long) : NetworkUtcClock {
    override suspend fun nowUtcMs(): Long = value
}
internal class MutableNetwork(var connected: Boolean) : NetworkAvailability {
    override fun connected() = connected
}
internal class FakeScheduler : BackupScheduler {
    data class Scheduled(val due: Long, val reference: Long, val cycleId: String, val data: Long,
        val connection: Long, val schedule: Long)
    var latest: Scheduled? = null
    var cancelCalls = 0
    override suspend fun replace(nextDueAtUtcMs: Long, referenceUtcMs: Long, cycleId: String, dataGeneration: Long,
        connectionGeneration: Long, scheduleGeneration: Long) {
        latest = Scheduled(nextDueAtUtcMs, referenceUtcMs, cycleId, dataGeneration, connectionGeneration,
            scheduleGeneration)
    }
    override suspend fun cancel() { cancelCalls++; latest = null }
    /** When true, manual backups are handed over here instead of running in the caller. */
    var takesManual = false
    val manual = mutableListOf<String>()
    var replaced = 0
    override suspend fun runNow(cycleId: String, replace: Boolean) = takesManual.also {
        if (it) manual += cycleId
        if (it && replace) replaced++
    }
    var keySyncs = 0
    override suspend fun syncKeysWhenOnline() { keySyncs++ }
}

internal class FakeDrive : CloudDriveApi {
    override val provider = CloudProvider.ONEDRIVE
    val files = mutableListOf<RemoteBackupFile>()
    val contents = mutableMapOf<String, ByteArray>()
    val trashedIds = mutableListOf<String>()
    var corruptUploadChecksum = false
    var uploadedBytes = 0L
    var uploadCalls = 0
    var listCalls = 0
    var currentUserCalls = 0
    var serverUtcCalls = 0
    var failAfterUploadWithUnknownOutcome = false
    var failUpload: DriveRequestException? = null
    var failTrash = false
    var failTrashUnverified = false
    val trashedUnverifiedIds = mutableListOf<String>()
    var failDownload: DriveRequestException? = null
    var afterFirstUploadGate: (suspend () -> Unit)? = null
    private val keyFiles = mutableMapOf<String, RemoteKeyFileBlob>()
    /** The key file of the folder connecting resolves to now. */
    var keyFile: RemoteKeyFileBlob?
        get() = keyFiles[folder.id]
        set(value) { if (value == null) keyFiles.remove(folder.id) else keyFiles[folder.id] = value }
    private var keyVersion = 0
    /** The folder connecting resolves to: another account's or a recreated one after [switchFolder]. */
    var folder = RemoteBackupFolder("managed-folder", "Valnook_backup")
        private set
    fun switchFolder(id: String) { folder = RemoteBackupFolder(id, "Valnook_backup") }
    /** Backups whose deletion OneDrive refuses for good, like a directory holding a file the user put there. */
    val trashDenied = mutableSetOf<String>()
    /** The next this many key file reads fail as if OneDrive could not be reached. */
    var failKeyReads = 0

    override suspend fun serverUtcMs(accessToken: String): Long {
        serverUtcCalls++
        return Instant.parse("2026-10-03T06:00:00Z").toEpochMilli()
    }

    override suspend fun currentUser(accessToken: String): RemoteBackupUser {
        currentUserCalls++
        return RemoteBackupUser("synthetic-account", "Test account")
    }
    override suspend fun resolveOrCreateFolder(accessToken: String) = folder
    override suspend fun upload(accessToken: String, folderId: String, localFile: File,
        fileName: String, appProperties: Map<String, String>,
        beforeRemoteSideEffect: suspend () -> Unit): RemoteBackupFile {
        beforeRemoteSideEffect(); uploadCalls++; uploadedBytes = localFile.length()
        afterFirstUploadGate?.invoke()
        beforeRemoteSideEffect()
        failUpload?.let { throw it }
        val md5 = digest(localFile, "MD5").let { if (corruptUploadChecksum) "0".repeat(32) else it }
        val id = "new-$uploadCalls"
        contents[id] = localFile.readBytes()
        val result = RemoteBackupFile(id, fileName, "2026-10-03T06:00:00Z", localFile.length(), md5,
            listOf(folderId), appProperties, false).also(files::add)
        if (failAfterUploadWithUnknownOutcome) throw DriveRequestException(null, true)
        return result
    }
    override suspend fun metadata(accessToken: String, fileId: String) =
        files.firstOrNull { it.id == fileId } ?: throw DriveRequestException(404, false)
    override suspend fun markVerified(accessToken: String, verified: RemoteBackupFile,
        appProperties: Map<String, String>,
        beforeRemoteSideEffect: suspend () -> Unit): RemoteBackupFile {
        beforeRemoteSideEffect()
        val index = files.indexOfFirst { it.id == verified.id }
        val value = files[index].copy(properties = appProperties)
        files[index] = value
        return value
    }
    override suspend fun listPage(accessToken: String, folderId: String, pageToken: String?): RemoteBackupPage {
        listCalls++
        val offset = pageToken?.toInt() ?: 0
        val page = files.filter { folderId in it.parents && !it.trashed }.drop(offset).take(2)
        val next = (offset + page.size).takeIf { it < files.count { file -> folderId in file.parents && !file.trashed } }
        return RemoteBackupPage(page, next?.toString())
    }
    override suspend fun trash(accessToken: String, fileId: String,
        beforeRemoteSideEffect: suspend () -> Unit) {
        // Like OneDrive: the directory is checked before anything is deleted.
        if (fileId in trashDenied) throw CloudBackupException(CloudBackupError.DRIVE_PERMISSION)
        beforeRemoteSideEffect()
        if (failTrash) throw DriveRequestException(503, false)
        trashedIds += fileId
        val index = files.indexOfFirst { it.id == fileId }
        files[index] = files[index].copy(trashed = true)
    }
    override suspend fun trashUnverified(accessToken: String, fileId: String,
        beforeRemoteSideEffect: suspend () -> Unit) {
        if (fileId in trashDenied) throw CloudBackupException(CloudBackupError.DRIVE_PERMISSION)
        beforeRemoteSideEffect()
        if (failTrashUnverified) throw DriveRequestException(503, false)
        val index = files.indexOfFirst { it.id == fileId }
        check(files[index].properties["verificationState"] != "verified")
        trashedUnverifiedIds += fileId
        files[index] = files[index].copy(trashed = true)
    }
    /** Key file requests fail as if OneDrive could not be reached. */
    var keyFileOffline = false
    var keyFileWrites = 0
    /** Key file writes reach OneDrive but their reply is lost, so the caller cannot tell they went through. */
    var loseKeyWriteReply = false
    private fun keyRequest() { if (keyFileOffline) throw DriveRequestException(503, false) }
    override suspend fun readKeyFile(accessToken: String, folderId: String): RemoteKeyFileBlob? {
        keyRequest()
        if (failKeyReads > 0) { failKeyReads--; throw DriveRequestException(503, false) }
        return keyFiles[folderId]
    }
    override suspend fun createKeyFile(accessToken: String, folderId: String, bytes: ByteArray,
        guard: suspend () -> Unit): String {
        guard(); keyRequest()
        if (keyFiles[folderId] != null) throw KeyFileExists()
        keyFileWrites++
        return "key-${++keyVersion}".also { keyFiles[folderId] = RemoteKeyFileBlob(bytes, it); lostReply() }
    }
    private fun lostReply() { if (loseKeyWriteReply) throw DriveRequestException(null, true) }
    override suspend fun replaceKeyFile(accessToken: String, folderId: String, bytes: ByteArray, eTag: String,
        guard: suspend () -> Unit): String {
        guard(); keyRequest()
        if (keyFiles[folderId]?.eTag != eTag) throw KeyFileChanged()
        keyFileWrites++
        return "key-${++keyVersion}".also { keyFiles[folderId] = RemoteKeyFileBlob(bytes, it); lostReply() }
    }
    override suspend fun deleteKeyFile(accessToken: String, folderId: String, eTag: String,
        guard: suspend () -> Unit) {
        guard(); keyRequest()
        if (keyFiles[folderId] != null && keyFiles[folderId]?.eTag != eTag) throw KeyFileChanged()
        keyFiles.remove(folderId)
    }
    override suspend fun download(accessToken: String, fileId: String, output: OutputStream) {
        failDownload?.let { throw it }
        output.write(contents[fileId] ?: byteArrayOf(1, 2, 3))
    }
    /** This app's copy whose check never finished, uploaded at [createdTime]. */
    fun seedUnverified(id: String, createdTime: String) {
        files += RemoteBackupFile(id, "Valnook_$id.val_backup", createdTime, 100, "0".repeat(32), listOf(folder.id), mapOf(
            "app" to "valnook", "role" to "backup", "verificationState" to "uploaded-unverified",
            "backupId" to "backup-$id", "attemptId" to "attempt-$id", "formatVersion" to "1", "dataSchemaVersion" to "1",
            "databaseSchemaVersion" to "10", "appVersion" to "0.0.5", "internalBuildRevision" to "fixture",
            "snapshotCreatedAtUtc" to createdTime), false)
    }
    fun seedVerified(order: Int, databaseSchema: Int = 10) {
        files += RemoteBackupFile("old-$order", "Valnook_old_$order.val_backup",
            "2026-09-${order.toString().padStart(2, '0')}T00:00:00Z", 100, "0".repeat(32),
            listOf(folder.id), mapOf(
                "app" to "valnook", "role" to "backup", "verificationState" to "verified",
                "backupId" to "backup-$order", "formatVersion" to "1", "dataSchemaVersion" to "1",
                "databaseSchemaVersion" to databaseSchema.toString(), "appVersion" to "0.0.5",
                "internalBuildRevision" to "fixture", "snapshotCreatedAtUtc" to "2026-09-01T00:00:00Z"
            ), false)
    }
    private fun digest(file: File, algorithm: String): String {
        val digest = MessageDigest.getInstance(algorithm)
        file.inputStream().use { input ->
            val buffer = ByteArray(8192)
            while (true) {
                val count = input.read(buffer); if (count < 0) break
                digest.update(buffer, 0, count)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }
}
