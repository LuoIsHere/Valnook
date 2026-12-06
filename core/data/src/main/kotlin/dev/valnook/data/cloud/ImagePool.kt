package dev.valnook.data.cloud

import dev.valnook.crypto.CorruptedDataException
import dev.valnook.crypto.ImageKey
import dev.valnook.crypto.KeyId
import dev.valnook.domain.model.BillImageRules
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/**
 * One of Valnook's picture folders ("pools") beside the backups. Each holds one file per picture and, in refs/, one
 * list per backup of the pictures it holds, plus a notice file that says what the folder is and marks it as Valnook's.
 *
 * - [Plain]: bill_images/. Pictures named by the SHA-256 of their bytes (".webp"), lists as JSON (".json"). Used while
 *   backup encryption is off; while it is on, pictures only leave it.
 * - [Encrypted]: bill_images_encrypted/<image key id>/, one per image key generation (see [ImageKey]). Pictures and
 *   lists are encrypted; a picture is named by the HMAC of its key, a list by its backup id (both ".bin").
 *
 * A pool only describes a folder and its names; the drive moves the bytes and the image keys encrypt them. [record] is
 * how this device's picture records name the pool (bill_image_files.cloud_pool).
 */
internal sealed class ImagePool {
    /** Folder names from the backup folder down. */
    abstract val path: List<String>
    abstract val marker: String
    abstract val contentType: String
    abstract val record: String?
    protected abstract val pictureSuffix: String
    protected abstract val listSuffix: String

    val noticeText: String get() = NOTICE_BODY + "$marker\n"

    /** Whether [name] can be a picture file of this pool. */
    fun isPicture(name: String): Boolean =
        name.endsWith(pictureSuffix) && HEX64.matches(name.removeSuffix(pictureSuffix))

    fun listName(backupId: String): String {
        require(validBackupId(backupId))
        return backupId + listSuffix
    }

    /** The backup a list file of this pool belongs to, or null when [name] is not one. */
    fun backupOf(name: String): String? =
        name.removeSuffix(listSuffix).takeIf { name.endsWith(listSuffix) && validBackupId(it) }

    /** Whether [text] is this pool's notice: its last line is the marker. */
    fun isNotice(text: String): Boolean = text.trimEnd().lines().lastOrNull()?.trim() == marker

    data object Plain : ImagePool() {
        override val path = listOf(FOLDER)
        override val marker = "valnook-bill-images: 1"
        override val contentType = "image/webp"
        override val record: String? = null
        override val pictureSuffix = ".webp"
        override val listSuffix = ".json"

        fun pictureName(key: String): String {
            require(BillImageRules.validKey(key))
            return "$key.webp"
        }

        fun keyOf(name: String): String? = name.removeSuffix(pictureSuffix).takeIf { isPicture(name) }

        fun encodeList(backupId: String, keys: Collection<String>): ByteArray = JSONObject()
            .put("protocolVersion", 1).put("backupId", backupId).put("images", JSONArray(keys.sorted()))
            .toString().toByteArray(Charsets.UTF_8)

        /** The pictures a list names, or null when it is not a valid list for [backupId]. */
        fun decodeList(bytes: ByteArray, backupId: String): Set<String>? =
            readList(bytes, backupId, version = 1, imageKeyId = null)
    }

    /** The pool of image key [keyId]. Its names and lists need that key: see [pictureName], [encodeList]. */
    data class Encrypted(val keyId: KeyId) : ImagePool() {
        override val path get() = listOf(ENCRYPTED_FOLDER, keyId.hex)
        override val marker get() = ENCRYPTED_MARKER
        override val contentType get() = "application/octet-stream"
        override val record: String get() = keyId.hex
        override val pictureSuffix get() = ".bin"
        override val listSuffix get() = ".bin"

        fun pictureName(key: ImageKey, image: String): String = mine(key).name(image) + pictureSuffix

        fun encodeList(key: ImageKey, backupId: String, keys: Collection<String>): ByteArray {
            val json = JSONObject().put("protocolVersion", 2).put("backupId", backupId).put("imageKeyId", keyId.hex)
                .put("images", JSONArray(keys.sorted())).toString().toByteArray(Charsets.UTF_8)
            return mine(key).sealList(backupId, json)
        }

        /** The pictures an encrypted list names, or null when it does not open or is not a valid list for [backupId]. */
        fun decodeList(key: ImageKey, bytes: ByteArray, backupId: String): Set<String>? {
            val json = try {
                mine(key).openList(backupId, bytes)
            } catch (_: CorruptedDataException) {
                return null
            }
            return readList(json, backupId, version = 2, imageKeyId = keyId.hex)
        }

        private fun mine(key: ImageKey): ImageKey = key.also { require(it.id == keyId) { "image key of another pool" } }
    }

    companion object {
        const val FOLDER = "bill_images"
        const val ENCRYPTED_FOLDER = "bill_images_encrypted"
        const val ENCRYPTED_MARKER = "valnook-bill-images-encrypted: 1"
        const val LISTS = "refs"
        const val NOTICE = "README_DO_NOT_EDIT.txt"

        /** Pictures this many days older than any list that holds them may go; a backup still on its way is never caught. */
        const val GRACE_MS = 3L * 24 * 60 * 60 * 1000

        /** A list is small; anything larger is not one of Valnook's. */
        const val MAX_LIST_BYTES = 2 * 1024 * 1024

        private const val NOTICE_BODY =
            "此文件夹由 Valnook 自动管理，用来备份账单图片。请不要手动放入、修改、重命名或删除其中的文件，否则图片可能无法恢复。\n" +
                "This folder is managed by Valnook and holds backups of bill images. Do not add, change, rename or " +
                "delete files here, or images may not be restorable.\n"

        private val HEX64 = Regex("[0-9a-f]{64}")

        /** The pool a picture record names: [Plain] for null, else an encrypted one; null for a value that is neither. */
        fun of(record: String?): ImagePool? =
            if (record == null) Plain else runCatching { Encrypted(KeyId.parse(record)) }.getOrNull()

        private fun validBackupId(id: String) = runCatching { UUID.fromString(id).toString() == id }.getOrDefault(false)

        private fun readList(bytes: ByteArray, backupId: String, version: Int, imageKeyId: String?): Set<String>? =
            runCatching {
                val root = JSONObject(bytes.toString(Charsets.UTF_8))
                if (root.getInt("protocolVersion") != version || root.getString("backupId") != backupId) return null
                if (imageKeyId != null && root.getString("imageKeyId") != imageKeyId) return null
                val array = root.getJSONArray("images")
                (0 until array.length()).map { array.getString(it) }.also { keys ->
                    if (keys.any { !BillImageRules.validKey(it) }) return null
                }.toSet()
            }.getOrNull()
    }
}

/** A file in a picture folder: a picture, or a backup's list. [id] is the drive's handle for it. */
internal data class RemoteImageFile(
    val id: String,
    val name: String,
    val size: Long,
    /** OneDrive's QuickXorHash of the content, when it reports one. */
    val quickXor: String?,
    val createdTime: String,
    val version: String?
)

internal data class RemoteImagePage(val files: List<RemoteImageFile>, val nextPageToken: String?)

/** A folder where a picture folder should be is in the backup folder and is not Valnook's; it is never touched. */
internal class ImageFolderConflict : IllegalStateException("The picture folder is not Valnook's")
