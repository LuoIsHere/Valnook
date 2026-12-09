package dev.valnook.data.cloud

import java.io.File
import java.io.OutputStream

internal data class RemoteBackupFolder(val id: String, val name: String)

internal data class RemoteBackupUser(
    val accountReference: String,
    val accountDisplay: String
)

internal data class RemoteBackupFile(
    val id: String,
    val name: String,
    val createdTime: String,
    val size: Long,
    val md5Checksum: String?,
    val parents: List<String>,
    val properties: Map<String, String>,
    val trashed: Boolean,
    val version: String? = null
)

internal data class RemoteBackupPage(val files: List<RemoteBackupFile>, val nextPageToken: String?)

internal class DriveRequestException(
    val statusCode: Int?,
    val outcomeUnknown: Boolean,
    cause: Throwable? = null
) : IllegalStateException("Drive request failed", cause)

/** The backup folder's key file as read, with the version a later replace or delete must match. */
internal class RemoteKeyFileBlob(val bytes: ByteArray, val eTag: String)

/** Creating the key file failed because one is already there. */
internal class KeyFileExists : IllegalStateException("A key file is already there")

/** The key file changed since it was read; nothing was written. */
internal class KeyFileChanged : IllegalStateException("The key file changed")

internal interface CloudDriveApi {
    val provider: dev.valnook.domain.cloud.CloudProvider
    /** Compare actual remote bytes, never trust an editable metadata verification flag. */
    suspend fun verify(accessToken: String, file: RemoteBackupFile, expectedSha256: String, expectedSize: Long) =
        verifyBytes(expectedSha256, expectedSize) { download(accessToken, file.id, it) }

    /** UTC from the authenticated Drive HTTPS response. No account or file data is requested. */
    suspend fun serverUtcMs(accessToken: String): Long?
    suspend fun currentUser(accessToken: String): RemoteBackupUser
    suspend fun resolveOrCreateFolder(accessToken: String): RemoteBackupFolder
    suspend fun upload(
        accessToken: String,
        folderId: String,
        localFile: File,
        fileName: String,
        appProperties: Map<String, String>,
        beforeRemoteSideEffect: suspend () -> Unit
    ): RemoteBackupFile
    suspend fun metadata(accessToken: String, fileId: String): RemoteBackupFile
    /**
     * Publishes the verified marker for [verified], exactly as it was when its bytes were checked, and returns the
     * remote state after writing. It does not check the bytes again: call it only with a file that just passed [verify].
     */
    suspend fun markVerified(
        accessToken: String,
        verified: RemoteBackupFile,
        appProperties: Map<String, String>,
        beforeRemoteSideEffect: suspend () -> Unit
    ): RemoteBackupFile
    suspend fun listPage(accessToken: String, folderId: String, pageToken: String?): RemoteBackupPage
    suspend fun trash(accessToken: String, fileId: String, beforeRemoteSideEffect: suspend () -> Unit)
    /** Like [trash], for this app's copy that never got the verified marker; a verified backup is refused. */
    suspend fun trashUnverified(accessToken: String, fileId: String, beforeRemoteSideEffect: suspend () -> Unit)
    suspend fun download(accessToken: String, fileId: String, output: OutputStream)

    // Bill pictures, in the pools ImagePool describes. A drive without them returns null from the folder calls and is
    // never asked for more. Lists go up and come back as bytes: encoding and encryption are the caller's.

    /**
     * Valnook's folder of [pool] in the backup folder [folderId], made with its notice when there is none. Throws
     * [ImageFolderConflict] when a folder of that name, or a folder on the way to it, is not Valnook's.
     */
    suspend fun claimImageFolder(accessToken: String, folderId: String, pool: ImagePool,
        beforeRemoteSideEffect: suspend () -> Unit): String? = null
    /** The folder of [pool] when it exists and is Valnook's; nothing is written. */
    suspend fun findImageFolder(accessToken: String, folderId: String, pool: ImagePool): String? = null
    /**
     * True only when the folder of [pool] is not there at all; a folder there that is not taken for Valnook's is not
     * missing. Nothing is written.
     */
    suspend fun imageFolderMissing(accessToken: String, folderId: String, pool: ImagePool): Boolean =
        findImageFolder(accessToken, folderId, pool) == null
    /** Pictures in the folder, one page at a time; other files are left out. */
    suspend fun listImages(accessToken: String, imageFolder: String, pool: ImagePool, pageToken: String?): RemoteImagePage =
        unsupported()
    /** Stores a picture under [name]; one already there with that name is returned as it is. */
    suspend fun uploadImage(accessToken: String, imageFolder: String, pool: ImagePool, name: String, bytes: ByteArray,
        beforeRemoteSideEffect: suspend () -> Unit): RemoteImageFile = unsupported()
    /** Writes picture [name] to [output]; a DriveRequestException with 404 when it is not there. */
    suspend fun downloadImage(accessToken: String, imageFolder: String, pool: ImagePool, name: String,
        output: OutputStream): Unit = unsupported()
    /** Deletes a picture or a list of [pool], only as it was when listed; one already gone counts as deleted. */
    suspend fun deleteImageFile(accessToken: String, pool: ImagePool, file: RemoteImageFile,
        beforeRemoteSideEffect: suspend () -> Unit): Unit = unsupported()
    /** Writes backup [backupId]'s list, replacing one already there. */
    suspend fun writeImageList(accessToken: String, imageFolder: String, pool: ImagePool, backupId: String,
        bytes: ByteArray, beforeRemoteSideEffect: suspend () -> Unit): Unit = unsupported()
    /** Backup [backupId]'s list as stored, or null when there is none; at most [ImagePool.MAX_LIST_BYTES]. */
    suspend fun readImageList(accessToken: String, imageFolder: String, pool: ImagePool, backupId: String): ByteArray? =
        unsupported()
    suspend fun listImageLists(accessToken: String, imageFolder: String, pool: ImagePool,
        pageToken: String?): RemoteImagePage = unsupported()

    // The key file of backup encryption, one per backup folder. A drive without it has none and refuses writes.

    /**
     * Deletes [pool]'s folder [imageFolder] when it holds nothing but its notice and an empty lists folder. False,
     * deleting nothing, when anything else is there.
     */
    suspend fun deleteImageFolder(accessToken: String, imageFolder: String, pool: ImagePool,
        beforeRemoteSideEffect: suspend () -> Unit): Boolean = false

    /**
     * The key file in the backup folder [folderId], or null when there is none. Bytes beyond the key file limit, or
     * something that is not a file under that name, come back as bytes that do not parse.
     */
    suspend fun readKeyFile(accessToken: String, folderId: String): RemoteKeyFileBlob? = null
    /** Creates the key file and returns its version; [KeyFileExists] when one is there already. Never replaces. */
    suspend fun createKeyFile(accessToken: String, folderId: String, bytes: ByteArray,
        beforeRemoteSideEffect: suspend () -> Unit): String = unsupported()
    /** Replaces the key file only while it is still version [eTag]; returns the new version, else [KeyFileChanged]. */
    suspend fun replaceKeyFile(accessToken: String, folderId: String, bytes: ByteArray, eTag: String,
        beforeRemoteSideEffect: suspend () -> Unit): String = unsupported()
    /** Deletes the key file only while it is still version [eTag]; done when it is gone already. */
    suspend fun deleteKeyFile(accessToken: String, folderId: String, eTag: String,
        beforeRemoteSideEffect: suspend () -> Unit): Unit = unsupported()
}

private fun unsupported(): Nothing = throw UnsupportedOperationException("This drive does not support that")

/** Hashes what [download] writes and fails unless it is exactly [expectedSize] bytes with [expectedSha256]. */
internal suspend fun verifyBytes(expectedSha256: String, expectedSize: Long, download: suspend (OutputStream) -> Unit) {
    val hash = java.security.MessageDigest.getInstance("SHA-256")
    var count = 0L
    download(object : OutputStream() {
        override fun write(value: Int) { write(byteArrayOf(value.toByte()), 0, 1) }
        override fun write(bytes: ByteArray, offset: Int, length: Int) {
            count += length
            if (count > expectedSize) throw dev.valnook.domain.cloud.CloudBackupException(dev.valnook.domain.cloud.CloudBackupError.VERIFY_FAILED)
            hash.update(bytes, offset, length)
        }
    })
    if (count != expectedSize || hash.digest().joinToString("") { "%02x".format(it) } != expectedSha256)
        throw dev.valnook.domain.cloud.CloudBackupException(dev.valnook.domain.cloud.CloudBackupError.VERIFY_FAILED)
}
