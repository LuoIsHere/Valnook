package dev.valnook.data.cloud

import dev.valnook.domain.cloud.*
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.OutputStream
import java.net.URI
import java.net.URLEncoder
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.json.JSONObject

/** All mutable state is remote or request-local; identities cannot leak between accounts. */
internal class OneDriveRestApi(
    private val http: CloudHttpTransport = UrlConnectionCloudTransport(),
    private val wait: suspend (Long) -> Unit = { delay(it) },
    private val backupFolderName: String = CLOUD_BACKUP_FOLDER_NAME,
    /** Swaps a token Graph turns down for a fresh one of the same account; without it a 401 is thrown at once. */
    private val tokens: GraphTokens? = null
) : CloudDriveApi {
    override val provider = CloudProvider.ONEDRIVE

    override suspend fun serverUtcMs(accessToken: String): Long? {
        val response = request("GET", "$GRAPH/me/drive/special/approot?\$select=id", accessToken)
        return response.header("Date")?.let {
            runCatching { ZonedDateTime.parse(it, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant().toEpochMilli() }.getOrNull()
        }
    }

    override suspend fun currentUser(accessToken: String): RemoteBackupUser {
        val user = json(request("GET", "$GRAPH/me?\$select=id,displayName,mail,userPrincipalName", accessToken))
        fun field(name: String) = if (user.isNull(name)) "" else user.optString(name).trim()
        val name = field("displayName")
        val email = field("mail").ifBlank {
            // Guest UPNs are tenant identifiers, not the user's email address.
            field("userPrincipalName").takeUnless { it.contains("#EXT#", ignoreCase = true) }.orEmpty()
        }
        val display = listOf(name, email).filter { it.isNotBlank() }
            .distinctBy { it.lowercase(java.util.Locale.ROOT) }.joinToString(" · ")
        return RemoteBackupUser(user.getString("id"), display.ifBlank { "Microsoft account" })
    }

    override suspend fun resolveOrCreateFolder(accessToken: String): RemoteBackupFolder {
        val app = json(request("GET", "$GRAPH/me/drive/special/approot", accessToken))
        val drive = app.getJSONObject("parentReference").getString("driveId")
        val parent = app.getString("id")
        val folder = childFolder(accessToken, drive, parent, backupFolderName)
        return RemoteBackupFolder(Ref(drive, folder).folderHandle, backupFolderName)
    }

    override suspend fun upload(accessToken: String, folderId: String, localFile: File, fileName: String,
        appProperties: Map<String, String>, beforeRemoteSideEffect: suspend () -> Unit): RemoteBackupFile = withContext(Dispatchers.IO) {
        val root = Ref.folder(folderId)
        val backupId = appProperties.getValue("backupId")
        require(UUID.fromString(backupId).toString() == backupId)
        beforeRemoteSideEffect()
        val directory = childFolder(accessToken, root.drive, root.root, backupId, beforeRemoteSideEffect)
        val ref = root.copy(directory = directory)
        // Persist the attempt identity first, so a lost final upload response remains discoverable.
        writeMetadata(accessToken, ref, appProperties + ("fileName" to fileName), null, beforeRemoteSideEffect)
        beforeRemoteSideEffect()
        val session = json(request("POST", "${ref.directoryUrl}:/snapshot.val_backup:/createUploadSession", accessToken,
            JSONObject().put("item", JSONObject().put("@microsoft.graph.conflictBehavior", "fail")).toString().toByteArray(), guard = beforeRemoteSideEffect))
        val uploadUrl = safeDownloadUrl(session.getString("uploadUrl"))
        val chunk = ByteArray(320 * 1024 * 10)
        var offset = 0L
        localFile.inputStream().use { input ->
            while (offset < localFile.length()) {
                var length = 0
                val expected = minOf(chunk.size.toLong(), localFile.length() - offset).toInt()
                while (length < expected) {
                    val read = input.read(chunk, length, expected - length)
                    if (read < 0) throw DriveRequestException(null, true)
                    length += read
                }
                beforeRemoteSideEffect()
                val response = request("PUT", uploadUrl, null, chunk.copyOf(length), mapOf(
                    "Content-Type" to "application/octet-stream",
                    "Content-Range" to "bytes $offset-${offset + length - 1}/${localFile.length()}"), beforeRemoteSideEffect)
                offset += length
                if (offset < localFile.length() && response.status != 202) throw DriveRequestException(null, true)
                if (offset == localFile.length() && response.status !in listOf(200, 201)) throw DriveRequestException(null, true)
            }
        }
        val archive = json(request("GET", "${ref.directoryUrl}:/snapshot.val_backup", accessToken))
        metadata(accessToken, ref.copy(item = archive.getString("id")).handle)
    }

    override suspend fun metadata(accessToken: String, fileId: String): RemoteBackupFile {
        val ref = Ref.file(fileId)
        // Validate ancestry on every operation; do not trust a handle supplied by UI or disk.
        val directory = json(request("GET", ref.directoryUrl, accessToken))
        if (directory.getJSONObject("parentReference").getString("id") != ref.root) denied()
        val archive = json(request("GET", ref.itemUrl, accessToken))
        if (archive.getJSONObject("parentReference").getString("id") != ref.directory ||
            archive.getString("name") != "snapshot.val_backup") denied()
        val meta = readMetadata(accessToken, ref)
        if (meta.optInt("protocolVersion") != 1) denied()
        val properties = meta.getJSONObject("properties").let { value ->
            value.keys().asSequence().associateWith { value.getString(it) }
        }.toMutableMap()
        if (properties["backupId"] != directory.getString("name") || properties["app"] != "valnook") denied()
        val version = archive.getString("eTag")
        if (meta.optString("archiveId") != ref.item || meta.optString("archiveETag") != version)
            properties["verificationState"] = "uploaded-unverified"
        return RemoteBackupFile(ref.handle, properties["fileName"] ?: "Valnook.val_backup",
            archive.getString("createdDateTime"), archive.getLong("size"), null,
            listOf(ref.folderHandle), properties, archive.has("deleted"), version)
    }

    override suspend fun verify(accessToken: String, file: RemoteBackupFile, expectedSha256: String, expectedSize: Long) {
        // Read exactly the version [file] describes; a newer version fails here instead of being checked by mistake.
        val version = file.version ?: invalid()
        try {
            verifyBytes(expectedSha256, expectedSize) {
                downloadContent(accessToken, "${Ref.file(file.id).itemUrl}/content", it, version)
            }
        } catch (error: DriveRequestException) {
            if (error.statusCode == 412) invalid()
            throw error
        }
    }

    override suspend fun markVerified(accessToken: String, verified: RemoteBackupFile, appProperties: Map<String, String>,
        beforeRemoteSideEffect: suspend () -> Unit): RemoteBackupFile {
        // The marker names the checked version. If the archive changes at any time after the check, even during
        // the download redirect, its eTag no longer matches and metadata() reports it unverified.
        writeMetadata(accessToken, Ref.file(verified.id), appProperties, verified.version ?: invalid(), beforeRemoteSideEffect)
        return metadata(accessToken, verified.id)
    }

    override suspend fun listPage(accessToken: String, folderId: String, pageToken: String?): RemoteBackupPage {
        val root = Ref.folder(folderId)
        val url = pageToken?.also(::safeGraphUrl) ?: "${root.rootUrl}/children?\$top=100"
        val page = json(request("GET", url, accessToken))
        val items = page.getJSONArray("value")
        val files = mutableListOf<RemoteBackupFile>()
        for (index in 0 until items.length()) {
            val item = items.getJSONObject(index)
            if (!item.has("folder") || runCatching { UUID.fromString(item.getString("name")) }.isFailure) continue
            val ref = root.copy(directory = item.getString("id"))
            try {
                // Rotation leaves the emptied directory behind; the listing already says it holds nothing.
                if (item.getJSONObject("folder").optInt("childCount", -1) == 0) continue
                val archive = json(request("GET", "${ref.directoryUrl}:/snapshot.val_backup", accessToken))
                files += metadata(accessToken, ref.copy(item = archive.getString("id")).handle)
            } catch (error: DriveRequestException) {
                if (error.statusCode !in listOf(404, 412)) throw error
            } catch (_: org.json.JSONException) {
                // A user-created or incomplete directory is not a valid restore point.
            } catch (error: CloudBackupException) {
                if (error.error != CloudBackupError.DRIVE_PERMISSION) throw error
            }
        }
        return RemoteBackupPage(files, page.optString("@odata.nextLink").takeIf { it.isNotBlank() })
    }

    override suspend fun trash(accessToken: String, fileId: String, beforeRemoteSideEffect: suspend () -> Unit) =
        deleteBackup(accessToken, fileId, verified = true, beforeRemoteSideEffect)

    override suspend fun trashUnverified(accessToken: String, fileId: String, beforeRemoteSideEffect: suspend () -> Unit) =
        deleteBackup(accessToken, fileId, verified = false, beforeRemoteSideEffect)

    private suspend fun deleteBackup(accessToken: String, fileId: String, verified: Boolean,
        beforeRemoteSideEffect: suspend () -> Unit) {
        val file = metadata(accessToken, fileId)
        if ((file.properties["verificationState"] == "verified") != verified) invalid()
        val ref = Ref.file(fileId)
        // Delete only our two known files, never unrelated content a user placed in the folder.
        val children = json(request("GET", "${ref.directoryUrl}/children", accessToken))
        val values = children.getJSONArray("value")
        if (children.has("@odata.nextLink") || values.length() != 2 || (0 until values.length()).any {
            values.getJSONObject(it).getString("name") !in setOf("snapshot.val_backup", "metadata.json")
        }) denied()
        val meta = (0 until values.length()).map { values.getJSONObject(it) }
            .first { it.getString("name") == "metadata.json" }
        beforeRemoteSideEffect()
        request("DELETE", ref.itemUrl, accessToken, headers = mapOf("If-Match" to file.version!!), guard = beforeRemoteSideEffect)
        beforeRemoteSideEffect()
        request("DELETE", "$GRAPH/drives/${segment(ref.drive)}/items/${segment(meta.getString("id"))}",
            accessToken, headers = mapOf("If-Match" to meta.getString("eTag")), guard = beforeRemoteSideEffect)
        // Leave an empty directory. Recursively deleting it could race with a user's new file.

    }

    override suspend fun download(accessToken: String, fileId: String, output: OutputStream) {
        val file = metadata(accessToken, fileId)
        downloadContent(accessToken, "${Ref.file(fileId).itemUrl}/content", output, file.version)
    }

    // Bill pictures. A pool's folder handle is "drive|folder"; files are "drive|item".

    override suspend fun claimImageFolder(accessToken: String, folderId: String, pool: ImagePool,
        beforeRemoteSideEffect: suspend () -> Unit): String = withContext(Dispatchers.IO) {
        val root = Ref.folder(folderId)
        val found = imageFolderItem(accessToken, root, pool)
        if (found == null) {
            beforeRemoteSideEffect()
            val parent = pool.path.dropLast(1).fold(root.root) { at, name ->
                poolParent(accessToken, root.drive, at, name, beforeRemoteSideEffect)
            }
            val id = childFolder(accessToken, root.drive, parent, pool.path.last(), beforeRemoteSideEffect)
            writeNotice(accessToken, root.drive, id, pool, beforeRemoteSideEffect)
            return@withContext "${root.drive}|$id"
        }
        val id = found.getString("id")
        when (noticeOf(accessToken, root.drive, id, pool)) {
            true -> "${root.drive}|$id"
            false -> throw ImageFolderConflict()
            // The notice was removed: still Valnook's when nothing but its own files is in it.
            null -> if (onlyPoolFiles(accessToken, root.drive, id, pool)) {
                writeNotice(accessToken, root.drive, id, pool, beforeRemoteSideEffect)
                "${root.drive}|$id"
            } else throw ImageFolderConflict()
        }
    }

    override suspend fun findImageFolder(accessToken: String, folderId: String, pool: ImagePool): String? =
        withContext(Dispatchers.IO) {
            val root = Ref.folder(folderId)
            val found = try { imageFolderItem(accessToken, root, pool) } catch (_: ImageFolderConflict) { null }
                ?: return@withContext null
            val id = found.getString("id")
            val ours = when (noticeOf(accessToken, root.drive, id, pool)) {
                true -> true
                false -> false
                null -> onlyPoolFiles(accessToken, root.drive, id, pool)
            }
            if (ours) "${root.drive}|$id" else null
        }

    override suspend fun imageFolderMissing(accessToken: String, folderId: String, pool: ImagePool): Boolean =
        withContext(Dispatchers.IO) {
            // Only a 404 on the pool's path; a file in the folder's place, or a folder that is not Valnook's, is there.
            try { imageFolderItem(accessToken, Ref.folder(folderId), pool) == null } catch (_: ImageFolderConflict) { false }
        }

    override suspend fun listImages(accessToken: String, imageFolder: String, pool: ImagePool,
        pageToken: String?): RemoteImagePage {
        val (drive, folder) = imageFolder.split('|').also { require(it.size == 2) }
        return page(accessToken, drive, folder, pageToken) { pool.isPicture(it) }
    }

    override suspend fun uploadImage(accessToken: String, imageFolder: String, pool: ImagePool, name: String,
        bytes: ByteArray, beforeRemoteSideEffect: suspend () -> Unit): RemoteImageFile = withContext(Dispatchers.IO) {
        require(pool.isPicture(name))
        val (drive, folder) = imageFolder.split('|').also { require(it.size == 2) }
        val base = "$GRAPH/drives/${segment(drive)}/items/${segment(folder)}"
        beforeRemoteSideEffect()
        // Never replaces: a file of that name already holds those very bytes. A plain picture is named by their hash;
        // an encrypted one by its picture's, and the same picture encrypts to the same bytes under one image key.
        val item = try {
            json(request("PUT", "$base:/${segment(name)}:/content?@microsoft.graph.conflictBehavior=fail", accessToken, bytes,
                mapOf("Content-Type" to pool.contentType), beforeRemoteSideEffect))
        } catch (error: DriveRequestException) {
            if (error.statusCode != 409) throw error
            json(request("GET", "$base:/${segment(name)}", accessToken))
        }
        imageFile(drive, item)
    }

    override suspend fun downloadImage(accessToken: String, imageFolder: String, pool: ImagePool, name: String,
        output: OutputStream) = withContext(Dispatchers.IO) {
        require(pool.isPicture(name))
        val (drive, folder) = imageFolder.split('|').also { require(it.size == 2) }
        downloadContent(accessToken, "$GRAPH/drives/${segment(drive)}/items/${segment(folder)}:/${segment(name)}:/content",
            output, null)
    }

    override suspend fun deleteImageFile(accessToken: String, pool: ImagePool, file: RemoteImageFile,
        beforeRemoteSideEffect: suspend () -> Unit) = withContext(Dispatchers.IO) {
        val (drive, item) = file.id.split('|').also { require(it.size == 2) }
        if (!pool.isPicture(file.name) && pool.backupOf(file.name) == null) denied()
        val url = "$GRAPH/drives/${segment(drive)}/items/${segment(item)}"
        beforeRemoteSideEffect()
        // Already gone counts as deleted: another device moving or cleaning the same pool may have been first, or an
        // earlier try went through without its answer arriving.
        try {
            try {
                request("DELETE", url, accessToken, headers = file.version?.let { mapOf("If-Match" to it) } ?: emptyMap(),
                    guard = beforeRemoteSideEffect)
            } catch (error: DriveRequestException) {
                if (error.statusCode != 412) throw error
                // OneDrive changes a file's version on its own soon after an upload. A picture's name stands for its
                // content, so the same name and size is still the same file: delete it as it is now, and nothing else.
                val current = json(request("GET", url, accessToken))
                if (current.getString("name") != file.name || current.optLong("size", -1) != file.size) throw error
                beforeRemoteSideEffect()
                request("DELETE", url, accessToken, headers = mapOf("If-Match" to current.getString("eTag")),
                    guard = beforeRemoteSideEffect)
            }
        } catch (error: DriveRequestException) {
            if (error.statusCode != 404) throw error
        }
        Unit
    }

    override suspend fun writeImageList(accessToken: String, imageFolder: String, pool: ImagePool, backupId: String,
        bytes: ByteArray, beforeRemoteSideEffect: suspend () -> Unit) = withContext(Dispatchers.IO) {
        val (drive, folder) = imageFolder.split('|').also { require(it.size == 2) }
        beforeRemoteSideEffect()
        val lists = childFolder(accessToken, drive, folder, ImagePool.LISTS, beforeRemoteSideEffect)
        val type = if (pool is ImagePool.Plain) "application/json" else "application/octet-stream"
        request("PUT", "$GRAPH/drives/${segment(drive)}/items/${segment(lists)}:/${segment(pool.listName(backupId))}:/content",
            accessToken, bytes, mapOf("Content-Type" to type), beforeRemoteSideEffect)
        Unit
    }

    override suspend fun readImageList(accessToken: String, imageFolder: String, pool: ImagePool,
        backupId: String): ByteArray? = withContext(Dispatchers.IO) {
        val (drive, folder) = imageFolder.split('|').also { require(it.size == 2) }
        try {
            bounded(ImagePool.MAX_LIST_BYTES) { out ->
                downloadContent(accessToken, "$GRAPH/drives/${segment(drive)}/items/${segment(folder)}:/${ImagePool.LISTS}/" +
                    "${segment(pool.listName(backupId))}:/content", out, null)
            }
        } catch (error: DriveRequestException) { if (error.statusCode == 404) null else throw error }
    }

    override suspend fun listImageLists(accessToken: String, imageFolder: String, pool: ImagePool,
        pageToken: String?): RemoteImagePage = withContext(Dispatchers.IO) {
        val (drive, folder) = imageFolder.split('|').also { require(it.size == 2) }
        if (pageToken != null) return@withContext page(accessToken, drive, folder, pageToken) { pool.backupOf(it) != null }
        val lists = try {
            json(request("GET", "$GRAPH/drives/${segment(drive)}/items/${segment(folder)}:/${ImagePool.LISTS}", accessToken))
        } catch (error: DriveRequestException) { if (error.statusCode == 404) null else throw error }
        if (lists == null || !lists.has("folder")) RemoteImagePage(emptyList(), null)
        else page(accessToken, drive, lists.getString("id"), null) { pool.backupOf(it) != null }
    }

    override suspend fun deleteImageFolder(accessToken: String, imageFolder: String, pool: ImagePool,
        beforeRemoteSideEffect: suspend () -> Unit): Boolean = withContext(Dispatchers.IO) {
        val (drive, folder) = imageFolder.split('|').also { require(it.size == 2) }
        val page = json(request("GET",
            "$GRAPH/drives/${segment(drive)}/items/${segment(folder)}/children?\$top=200&\$select=id,name,file,folder",
            accessToken))
        if (page.optString("@odata.nextLink").isNotBlank()) return@withContext false
        val items = page.getJSONArray("value")
        val left = (0 until items.length()).map { items.getJSONObject(it) }.all { item ->
            when (item.getString("name")) {
                ImagePool.NOTICE -> item.has("file")
                ImagePool.LISTS -> item.optJSONObject("folder")?.optInt("childCount", -1) == 0
                else -> false
            }
        }
        if (!left || !(noticeOf(accessToken, drive, folder, pool) ?: true)) return@withContext false
        beforeRemoteSideEffect()
        try {
            request("DELETE", "$GRAPH/drives/${segment(drive)}/items/${segment(folder)}", accessToken,
                guard = beforeRemoteSideEffect)
        } catch (error: DriveRequestException) {
            if (error.statusCode != 404) throw error
        }
        true
    }

    // Backup encryption's key file, beside the backup directories. Listings only take UUID-named folders, so it is
    // never taken for a backup.

    override suspend fun readKeyFile(accessToken: String, folderId: String): RemoteKeyFileBlob? = withContext(Dispatchers.IO) {
        val root = Ref.folder(folderId)
        val item = try { json(request("GET", "${root.rootUrl}:/$KEY_FILE", accessToken)) }
            catch (error: DriveRequestException) { if (error.statusCode == 404) return@withContext null else throw error }
        val eTag = item.getString("eTag")
        if (!item.has("file") || item.optLong("size", -1) !in 0L..KEY_FILE_LIMIT.toLong()) {
            return@withContext RemoteKeyFileBlob(ByteArray(0), eTag)
        }
        val url = "$GRAPH/drives/${segment(root.drive)}/items/${segment(item.getString("id"))}/content"
        // Read exactly the version listed, so the bytes and the version a replace names are the same file.
        val bytes = try { bounded(KEY_FILE_LIMIT) { downloadContent(accessToken, url, it, eTag) } }
            catch (error: DriveRequestException) {
                if (error.statusCode == 412) throw DriveRequestException(503, false) else throw error
            }
            catch (_: CloudBackupException) { ByteArray(0) }
        RemoteKeyFileBlob(bytes, eTag)
    }

    override suspend fun createKeyFile(accessToken: String, folderId: String, bytes: ByteArray,
        beforeRemoteSideEffect: suspend () -> Unit): String = withContext(Dispatchers.IO) {
        val root = Ref.folder(folderId)
        try {
            json(request("PUT", "${root.rootUrl}:/$KEY_FILE:/content?@microsoft.graph.conflictBehavior=fail", accessToken,
                bytes, mapOf("Content-Type" to "application/json"), beforeRemoteSideEffect)).getString("eTag")
        } catch (error: DriveRequestException) {
            if (error.statusCode == 409) throw KeyFileExists()
            throw error
        }
    }

    override suspend fun replaceKeyFile(accessToken: String, folderId: String, bytes: ByteArray, eTag: String,
        beforeRemoteSideEffect: suspend () -> Unit): String = withContext(Dispatchers.IO) {
        val root = Ref.folder(folderId)
        try {
            json(request("PUT", "${root.rootUrl}:/$KEY_FILE:/content", accessToken, bytes,
                mapOf("Content-Type" to "application/json", "If-Match" to eTag), beforeRemoteSideEffect)).getString("eTag")
        } catch (error: DriveRequestException) {
            // Gone meanwhile is a change too: the caller reads again and decides.
            if (error.statusCode == 412 || error.statusCode == 404) throw KeyFileChanged()
            throw error
        }
    }

    override suspend fun deleteKeyFile(accessToken: String, folderId: String, eTag: String,
        beforeRemoteSideEffect: suspend () -> Unit) = withContext(Dispatchers.IO) {
        val root = Ref.folder(folderId)
        try {
            request("DELETE", "${root.rootUrl}:/$KEY_FILE", accessToken, headers = mapOf("If-Match" to eTag),
                guard = beforeRemoteSideEffect)
        } catch (error: DriveRequestException) {
            if (error.statusCode == 412) throw KeyFileChanged()
            if (error.statusCode != 404) throw error
        }
        Unit
    }

    private suspend fun imageFolderItem(token: String, root: Ref, pool: ImagePool): JSONObject? {
        val path = pool.path.joinToString("/") { segment(it) }
        val found = try { json(request("GET", "${root.rootUrl}:/$path", token)) }
            catch (error: DriveRequestException) { if (error.statusCode == 404) return null else throw error }
        if (!found.has("folder")) throw ImageFolderConflict()
        return found
    }

    /** The folder [name] in [parent] on the way to a pool, made when missing; a file of that name is a conflict. */
    private suspend fun poolParent(token: String, drive: String, parent: String, name: String,
        guard: suspend () -> Unit): String {
        val found = try { json(request("GET", "$GRAPH/drives/${segment(drive)}/items/${segment(parent)}:/${segment(name)}", token)) }
            catch (error: DriveRequestException) { if (error.statusCode == 404) null else throw error }
        if (found != null) {
            if (!found.has("folder")) throw ImageFolderConflict()
            return found.getString("id")
        }
        return childFolder(token, drive, parent, name, guard)
    }

    /** True when the notice is Valnook's, false when a file of that name says something else, null when there is none. */
    private suspend fun noticeOf(token: String, drive: String, folder: String, pool: ImagePool): Boolean? {
        val bytes = try {
            bounded(64 * 1024) { out ->
                downloadContent(token, "$GRAPH/drives/${segment(drive)}/items/${segment(folder)}:/${ImagePool.NOTICE}:/content", out, null)
            }
        } catch (error: DriveRequestException) { if (error.statusCode == 404) return null else throw error }
          catch (_: CloudBackupException) { return false }
        return pool.isNotice(bytes.toString(Charsets.UTF_8))
    }

    /** Whether the folder holds only [pool]'s pictures and a refs folder of its lists, as Valnook leaves it. */
    private suspend fun onlyPoolFiles(token: String, drive: String, folder: String, pool: ImagePool): Boolean {
        var next: String? = null
        do {
            val url = next?.also(::safeGraphUrl) ?: "$GRAPH/drives/${segment(drive)}/items/${segment(folder)}/children?\$top=200"
            val page = json(request("GET", url, token))
            val items = page.getJSONArray("value")
            for (index in 0 until items.length()) {
                val item = items.getJSONObject(index)
                val name = item.getString("name")
                val fine = when {
                    item.has("folder") -> name == ImagePool.LISTS &&
                        page(token, drive, item.getString("id"), null) { true }.let { lists ->
                            lists.nextPageToken == null && lists.files.all { pool.backupOf(it.name) != null }
                        }
                    else -> pool.isPicture(name)
                }
                if (!fine) return false
            }
            next = page.optString("@odata.nextLink").takeIf { it.isNotBlank() }
        } while (next != null)
        return true
    }

    private suspend fun writeNotice(token: String, drive: String, folder: String, pool: ImagePool,
        guard: suspend () -> Unit) {
        guard()
        request("PUT", "$GRAPH/drives/${segment(drive)}/items/${segment(folder)}:/${ImagePool.NOTICE}:/content", token,
            pool.noticeText.toByteArray(Charsets.UTF_8), mapOf("Content-Type" to "text/plain; charset=utf-8"), guard)
    }

    /** One page of files in [folder] whose names pass [keep]; folders are left out. */
    private suspend fun page(token: String, drive: String, folder: String, pageToken: String?,
        keep: (String) -> Boolean): RemoteImagePage {
        val url = pageToken?.also(::safeGraphUrl)
            ?: "$GRAPH/drives/${segment(drive)}/items/${segment(folder)}/children?\$top=200&\$select=id,name,size,file,folder,createdDateTime,eTag"
        val page = json(request("GET", url, token))
        val items = page.getJSONArray("value")
        val files = (0 until items.length()).map { items.getJSONObject(it) }
            .filter { !it.has("folder") && it.has("file") && keep(it.getString("name")) }
            .map { imageFile(drive, it) }
        return RemoteImagePage(files, page.optString("@odata.nextLink").takeIf { it.isNotBlank() })
    }

    private fun imageFile(drive: String, item: JSONObject) = RemoteImageFile(
        id = "$drive|${item.getString("id")}",
        name = item.getString("name"),
        size = item.optLong("size", -1),
        quickXor = item.optJSONObject("file")?.optJSONObject("hashes")?.optString("quickXorHash")?.takeIf { it.isNotBlank() },
        createdTime = item.optString("createdDateTime"),
        version = item.optString("eTag").takeIf { it.isNotBlank() })

    private suspend fun bounded(limit: Int, read: suspend (OutputStream) -> Unit): ByteArray {
        val bytes = ByteArrayOutputStream()
        read(object : OutputStream() {
            override fun write(value: Int) { if (bytes.size() >= limit) denied(); bytes.write(value) }
            override fun write(buffer: ByteArray, offset: Int, length: Int) {
                if (bytes.size() + length > limit) denied()
                bytes.write(buffer, offset, length)
            }
        })
        return bytes.toByteArray()
    }

    private suspend fun readMetadata(token: String, ref: Ref): JSONObject {
        val bytes = ByteArrayOutputStream()
        val bounded = object : OutputStream() {
            override fun write(value: Int) { if (bytes.size() >= 64 * 1024) denied(); bytes.write(value) }
            override fun write(buffer: ByteArray, offset: Int, length: Int) {
                if (bytes.size() + length > 64 * 1024) denied()
                bytes.write(buffer, offset, length)
            }
        }
        downloadContent(token, "${ref.directoryUrl}:/metadata.json:/content", bounded, null)
        return JSONObject(bytes.toString("UTF-8"))
    }

    private suspend fun writeMetadata(token: String, ref: Ref, properties: Map<String, String>, version: String?,
        guard: suspend () -> Unit) {
        val body = JSONObject().put("protocolVersion", 1).put("properties", JSONObject(properties))
        if (version != null) body.put("archiveId", ref.item).put("archiveETag", version)
        guard()
        request("PUT", "${ref.directoryUrl}:/metadata.json:/content", token,
            body.toString().toByteArray(), mapOf("Content-Type" to "application/json"), guard)
    }

    private suspend fun downloadContent(token: String, url: String, output: OutputStream, version: String?) {
        val response = request("GET", url, token, headers = version?.let { mapOf("If-Match" to it) } ?: emptyMap(), output = output)
        if (response.status == 302) {
            val location = safeDownloadUrl(response.header("Location") ?: denied())
            request("GET", location, null, output = output)
        }
    }

    private suspend fun childFolder(token: String, drive: String, parent: String, name: String, guard: suspend () -> Unit = {}): String {
        val base = "$GRAPH/drives/${segment(drive)}/items/${segment(parent)}"
        val found = try { json(request("GET", "$base:/${segment(name)}", token)) }
            catch (error: DriveRequestException) { if (error.statusCode == 404) null else throw error }
        if (found != null) { if (!found.has("folder")) denied(); return found.getString("id") }
        return try {
            json(request("POST", "$base/children", token, JSONObject().put("name", name)
                .put("folder", JSONObject()).put("@microsoft.graph.conflictBehavior", "fail").toString().toByteArray(), guard = guard)).getString("id")
        } catch (error: DriveRequestException) {
            if (error.statusCode != 409) throw error
            val existing = json(request("GET", "$base:/${segment(name)}", token))
            if (!existing.has("folder")) denied()
            existing.getString("id")
        }
    }

    private suspend fun request(method: String, url: String, token: String?, body: ByteArray? = null,
        headers: Map<String, String> = emptyMap(), guard: suspend () -> Unit = {}, output: OutputStream? = null): CloudHttpResponse {
        if (token != null) safeGraphUrl(url) else safeDownloadUrl(url)
        var bearer = token?.let { tokens?.current(it) ?: it }
        var renewed = false
        var throttled = 0
        while (true) {
            guard()
            val request = CloudHttpRequest(method, url, buildMap {
                put("Accept", "application/json")
                if (bearer != null) put("Authorization", "Bearer $bearer")
                if (body != null) put("Content-Type", "application/json")
                putAll(headers)
            }, body)
            val response = try { http.execute(request, output) }
                catch (cancelled: CancellationException) { throw cancelled }
                catch (error: CloudBackupException) { throw error }
                catch (error: DriveRequestException) { throw error }
                catch (_: Exception) { throw DriveRequestException(null, method != "GET") }
            if (response.status in 200..299 || (response.status == 302 && method == "GET" && token != null && output != null)) return response
            // Once per request, a token turned down is swapped for a fresh one of the same account and the request
            // sent again. A request turned down with 401 was not carried out, so sending it again does nothing twice.
            if (response.status == 401 && bearer != null && !renewed) {
                renewed = true
                bearer = tokens?.refresh(bearer) ?: throw DriveRequestException(401, false)
            } else if (response.status == 429 && throttled < 2) {
                throttled++
                val seconds = response.header("Retry-After")?.toLongOrNull() ?: 1
                if (seconds !in 0..30) throw DriveRequestException(429, false)
                wait(seconds * 1000)
            } else throw DriveRequestException(response.status, method != "GET" && response.status >= 500)
        }
    }

    private data class Ref(val drive: String, val root: String, val directory: String = "", val item: String = "") {
        val folderHandle get() = "$drive|$root"
        val handle get() = "$drive|$root|$directory|$item"
        val rootUrl get() = "$GRAPH/drives/${segment(drive)}/items/${segment(root)}"
        val directoryUrl get() = "$GRAPH/drives/${segment(drive)}/items/${segment(directory)}"
        val itemUrl get() = "$GRAPH/drives/${segment(drive)}/items/${segment(item)}"
        companion object {
            fun folder(handle: String): Ref { val p = handle.split('|'); require(p.size == 2 && p.all { it.isNotBlank() }); return Ref(p[0], p[1]) }
            fun file(handle: String): Ref { val p = handle.split('|'); require(p.size == 4 && p.all { it.isNotBlank() }); return Ref(p[0], p[1], p[2], p[3]) }
        }
    }

    companion object {
        private const val GRAPH = "https://graph.microsoft.com/v1.0"
        private const val KEY_FILE = dev.valnook.crypto.KeyFile.FILE_NAME
        /** One byte over the key file limit, so a longer file reads as too long instead of being cut. */
        private const val KEY_FILE_LIMIT = dev.valnook.crypto.KeyFile.MAX_SIZE + 1
        private fun json(response: CloudHttpResponse) = JSONObject(response.body.toString(Charsets.UTF_8))
        private fun segment(value: String) = URLEncoder.encode(value, "UTF-8").replace("+", "%20")
        private fun denied(): Nothing = throw CloudBackupException(CloudBackupError.DRIVE_PERMISSION)
        private fun invalid(): Nothing = throw CloudBackupException(CloudBackupError.VERIFY_FAILED)
        private fun safeGraphUrl(url: String) {
            val uri = URI(url)
            if (uri.scheme != "https" || uri.host != "graph.microsoft.com" || uri.port !in listOf(-1, 443) ||
                uri.userInfo != null || uri.fragment != null || !uri.path.startsWith("/v1.0/")) denied()
        }
        private fun safeDownloadUrl(url: String): String {
            val uri = URI(url)
            if (uri.scheme != "https" || uri.host.isNullOrBlank() || uri.userInfo != null || uri.fragment != null ||
                uri.port !in listOf(-1, 443)) denied()
            return url
        }
    }
}
