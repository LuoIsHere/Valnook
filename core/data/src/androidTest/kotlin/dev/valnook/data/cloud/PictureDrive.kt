package dev.valnook.data.cloud

import dev.valnook.domain.cloud.CloudProvider
import java.io.File
import java.io.OutputStream
import java.time.Instant

/**
 * A drive with backups, picture folders and the backup key file kept in memory, for picture tests. Each pool
 * ([ImagePool.path]) holds its pictures and lists by file name with the time they were made; names are checked and
 * files never replaced, as OneDrive does. The key file is written only over the version a writer names. [now] is the
 * drive's clock in milliseconds.
 */
internal class PictureDrive(private val now: () -> Long) : CloudDriveApi {
    class Pool {
        val pictures = linkedMapOf<String, Pair<ByteArray, String>>()
        val lists = linkedMapOf<String, Pair<ByteArray, String>>()
        var notice = false
    }

    override val provider = CloudProvider.ONEDRIVE
    val files = mutableListOf<RemoteBackupFile>()
    private val contents = mutableMapOf<String, ByteArray>()
    val pools = linkedMapOf<List<String>, Pool>()
    val order = mutableListOf<String>()
    /** Pools whose folder name is taken by something that is not Valnook's. */
    val foreign = mutableSetOf<List<String>>()
    var wrongHash = false
    var failUploadNumber: Int? = null
    var pictureUploads = 0
    /** Called before each picture upload with the pool and name; a test throws there to act as a kill. */
    var beforePictureUpload: (ImagePool, String) -> Unit = { _, _ -> }
    /** Called before each picture or list deletion with the pool and name; a test throws there to act as a kill. */
    var beforeDelete: (ImagePool, String) -> Unit = { _, _ -> }
    /** Deleting a file that is not there fails with 404, as OneDrive answers. */
    var missingDeleteFails = false
    private var uploads = 0
    val folder = RemoteBackupFolder("managed-folder", "Valnook_backup")
    private fun stamp() = Instant.ofEpochMilli(now()).toString()

    fun pool(pool: ImagePool): Pool = pools.getOrPut(pool.path) { Pool() }

    /** The plain pool's pictures, by file name. */
    val pictures get() = pool(ImagePool.Plain).pictures
    val noticeWritten get() = pool(ImagePool.Plain).notice
    var foreignFolder: Boolean
        get() = ImagePool.Plain.path in foreign
        set(value) { if (value) foreign += ImagePool.Plain.path else foreign -= ImagePool.Plain.path }

    /** The pictures the plain list of [backupId] names; null when there is none. */
    fun plainList(backupId: String): Set<String>? =
        pool(ImagePool.Plain).lists[ImagePool.Plain.listName(backupId)]?.let { ImagePool.Plain.decodeList(it.first, backupId) }

    fun seedPlainList(backupId: String, keys: Set<String>, created: String) {
        pool(ImagePool.Plain).lists[ImagePool.Plain.listName(backupId)] =
            ImagePool.Plain.encodeList(backupId, keys) to created
    }

    fun seedPicture(key: String, created: String) { pictures["$key.webp"] = byteArrayOf(1, 2, 3) to created }

    fun seedVerified(backupId: String, withList: Boolean) {
        files += RemoteBackupFile("old-$backupId", "Valnook_old.val_backup", "2026-09-01T00:00:00Z", 100, null,
            listOf(folder.id), mapOf("app" to "valnook", "role" to "backup", "verificationState" to "verified",
                "backupId" to backupId, "formatVersion" to "1", "dataSchemaVersion" to "13", "databaseSchemaVersion" to "27",
                "appVersion" to "0.0.19", "internalBuildRevision" to "fixture", "snapshotCreatedAtUtc" to "2026-09-01T00:00:00Z"),
            false)
        if (withList) seedPlainList(backupId, emptySet(), "2026-09-01T00:00:00Z")
    }

    override suspend fun serverUtcMs(accessToken: String) = now()
    override suspend fun currentUser(accessToken: String) = RemoteBackupUser("synthetic-account", "Test account")
    override suspend fun resolveOrCreateFolder(accessToken: String) = folder
    override suspend fun upload(accessToken: String, folderId: String, localFile: File, fileName: String,
        appProperties: Map<String, String>, beforeRemoteSideEffect: suspend () -> Unit): RemoteBackupFile {
        uploads++
        order += "snapshot"
        val id = "new-$uploads"
        contents[id] = localFile.readBytes()
        return RemoteBackupFile(id, fileName, stamp(), localFile.length(), null, listOf(folderId), appProperties, false)
            .also(files::add)
    }
    override suspend fun verify(accessToken: String, file: RemoteBackupFile, expectedSha256: String, expectedSize: Long) =
        verifyBytes(expectedSha256, expectedSize) { it.write(contents.getValue(file.id)) }
    override suspend fun metadata(accessToken: String, fileId: String) =
        files.firstOrNull { it.id == fileId } ?: throw DriveRequestException(404, false)
    override suspend fun markVerified(accessToken: String, verified: RemoteBackupFile, appProperties: Map<String, String>,
        beforeRemoteSideEffect: suspend () -> Unit): RemoteBackupFile {
        val index = files.indexOfFirst { it.id == verified.id }
        return files[index].copy(properties = appProperties).also { files[index] = it }
    }
    override suspend fun listPage(accessToken: String, folderId: String, pageToken: String?) =
        RemoteBackupPage(files.filter { !it.trashed }, null)
    override suspend fun trash(accessToken: String, fileId: String, beforeRemoteSideEffect: suspend () -> Unit) {
        val index = files.indexOfFirst { it.id == fileId }
        files[index] = files[index].copy(trashed = true)
    }
    override suspend fun trashUnverified(accessToken: String, fileId: String, beforeRemoteSideEffect: suspend () -> Unit) =
        trash(accessToken, fileId, beforeRemoteSideEffect)
    override suspend fun download(accessToken: String, fileId: String, output: OutputStream) =
        output.write(contents.getValue(fileId))

    // The folder handle is the pool's path, so a call made with the wrong pool's handle fails.
    private fun handle(pool: ImagePool) = pool.path.joinToString("/")
    private fun at(folder: String, pool: ImagePool): Pool {
        check(folder == handle(pool)) { "folder $folder is not ${handle(pool)}" }
        check(pool.path in pools) { "no folder ${handle(pool)}" }
        return pool(pool)
    }

    override suspend fun claimImageFolder(accessToken: String, folderId: String, pool: ImagePool,
        beforeRemoteSideEffect: suspend () -> Unit): String {
        if (pool.path in foreign) throw ImageFolderConflict()
        pool(pool).notice = true
        return handle(pool)
    }
    override suspend fun findImageFolder(accessToken: String, folderId: String, pool: ImagePool) =
        if (pool.path in foreign || pool.path !in pools) null else handle(pool)

    private fun entry(name: String, bytes: ByteArray, created: String) = RemoteImageFile("id-$name", name,
        bytes.size.toLong(), QuickXorHash.of(bytes).let { if (wrongHash) "x$it" else it }, created, "etag-$name")

    override suspend fun listImages(accessToken: String, imageFolder: String, pool: ImagePool,
        pageToken: String?): RemoteImagePage {
        // Two to a page, as a real listing comes in pages.
        val all = at(imageFolder, pool).pictures.entries.filter { pool.isPicture(it.key) }
        val offset = pageToken?.toInt() ?: 0
        val page = all.drop(offset).take(2).map { (name, value) -> entry(name, value.first, value.second) }
        return RemoteImagePage(page, (offset + 2).takeIf { it < all.size }?.toString())
    }
    override suspend fun uploadImage(accessToken: String, imageFolder: String, pool: ImagePool, name: String,
        bytes: ByteArray, beforeRemoteSideEffect: suspend () -> Unit): RemoteImageFile {
        require(pool.isPicture(name)) { name }
        val target = at(imageFolder, pool)
        beforePictureUpload(pool, name)
        pictureUploads++
        if (pictureUploads == failUploadNumber) throw DriveRequestException(503, false)
        order += "picture"
        val stored = target.pictures.getOrPut(name) { bytes to stamp() }
        return entry(name, stored.first, stored.second)
    }
    override suspend fun downloadImage(accessToken: String, imageFolder: String, pool: ImagePool, name: String,
        output: OutputStream) {
        require(pool.isPicture(name)) { name }
        output.write((at(imageFolder, pool).pictures[name] ?: throw DriveRequestException(404, false)).first)
    }
    override suspend fun deleteImageFile(accessToken: String, pool: ImagePool, file: RemoteImageFile,
        beforeRemoteSideEffect: suspend () -> Unit) {
        val target = pool(pool)
        beforeDelete(pool, file.name)
        val gone = when {
            pool.isPicture(file.name) -> target.pictures.remove(file.name) == null
            pool.backupOf(file.name) != null -> target.lists.remove(file.name) == null
            else -> error("not a pool file: ${file.name}")
        }
        if (gone && missingDeleteFails) throw DriveRequestException(404, false)
    }
    override suspend fun writeImageList(accessToken: String, imageFolder: String, pool: ImagePool, backupId: String,
        bytes: ByteArray, beforeRemoteSideEffect: suspend () -> Unit) {
        at(imageFolder, pool).lists[pool.listName(backupId)] = bytes to stamp()
    }
    override suspend fun readImageList(accessToken: String, imageFolder: String, pool: ImagePool, backupId: String) =
        at(imageFolder, pool).lists[pool.listName(backupId)]?.first
    override suspend fun deleteImageFolder(accessToken: String, imageFolder: String, pool: ImagePool,
        beforeRemoteSideEffect: suspend () -> Unit): Boolean {
        val target = at(imageFolder, pool)
        if (target.pictures.isNotEmpty() || target.lists.isNotEmpty()) return false
        pools.remove(pool.path)
        return true
    }

    var keyFile: RemoteKeyFileBlob? = null
    private var keyVersion = 0
    /** Every key file request fails as if OneDrive could not be reached. */
    var keyFileOffline = false
    /** Runs once before the next key file write: a test changes the file there, as another device would first. */
    var beforeKeyWrite: (() -> Unit)? = null
    private fun keyRequest() { if (keyFileOffline) throw DriveRequestException(503, false) }
    private fun beforeWrite() { keyRequest(); beforeKeyWrite?.also { beforeKeyWrite = null }?.invoke() }
    /** Another device's write of [bytes]. */
    fun writeKeyFile(bytes: ByteArray) { keyFile = RemoteKeyFileBlob(bytes, "key-${++keyVersion}") }

    override suspend fun readKeyFile(accessToken: String, folderId: String): RemoteKeyFileBlob? {
        keyRequest()
        return keyFile
    }
    override suspend fun createKeyFile(accessToken: String, folderId: String, bytes: ByteArray,
        beforeRemoteSideEffect: suspend () -> Unit): String {
        beforeWrite()
        if (keyFile != null) throw KeyFileExists()
        writeKeyFile(bytes)
        return keyFile!!.eTag
    }
    override suspend fun replaceKeyFile(accessToken: String, folderId: String, bytes: ByteArray, eTag: String,
        beforeRemoteSideEffect: suspend () -> Unit): String {
        beforeWrite()
        if (keyFile?.eTag != eTag) throw KeyFileChanged()
        writeKeyFile(bytes)
        return keyFile!!.eTag
    }
    override suspend fun deleteKeyFile(accessToken: String, folderId: String, eTag: String,
        beforeRemoteSideEffect: suspend () -> Unit) {
        beforeWrite()
        if (keyFile != null && keyFile?.eTag != eTag) throw KeyFileChanged()
        keyFile = null
    }

    override suspend fun listImageLists(accessToken: String, imageFolder: String, pool: ImagePool, pageToken: String?) =
        RemoteImagePage(at(imageFolder, pool).lists.map { (name, value) ->
            RemoteImageFile("list-$name", name, value.first.size.toLong(), null, value.second, null)
        }, null)
}
