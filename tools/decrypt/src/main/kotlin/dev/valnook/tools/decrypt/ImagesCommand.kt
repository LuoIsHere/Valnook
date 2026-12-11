package dev.valnook.tools.decrypt

import dev.valnook.crypto.CorruptedDataException
import dev.valnook.crypto.ImageKey
import dev.valnook.crypto.IncompatibleFormatException
import dev.valnook.crypto.KeyFile
import dev.valnook.crypto.KeyFileStatus
import dev.valnook.crypto.KeyId
import dev.valnook.crypto.RootKey
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull
import java.io.File
import java.io.PrintStream
import java.security.MessageDigest
import java.util.UUID

/**
 * `images <folder>`: decrypts the bill pictures in a backup folder's encrypted picture folders with the folder's
 * current passphrase or recovery key. A picture's file name is a keyed hash of its SHA-256, so only pictures named in
 * a backup's picture list can be found and opened; each comes out as `<SHA-256>.webp`, the name Valnook gives it in
 * the backup data and in its unencrypted picture folder.
 *
 * Folder layout, as Valnook writes it under Valnook_backup:
 * - bill_images_encrypted/<image key id>/<name>.bin: a picture, encrypted with that image key;
 * - bill_images_encrypted/<image key id>/refs/<backup id>.bin: the encrypted list of the pictures one backup holds;
 * - bill_images/<SHA-256>.webp: pictures uploaded while encryption was off, not encrypted.
 */
internal class ImagesCommand(private val out: PrintStream, private val secrets: SecretSource) {
    fun run(args: Args): Exit {
        val path = args.single("images", "backup folder")
        val folder = Inputs.backupFolder(path)
            ?: throw Stop(Exit.USAGE, "No ${KeyFile.FILE_NAME} in $path. Point at the ${Inputs.BACKUP_FOLDER} folder.")
        val force = args.flag(FORCE)
        val outPath = args.value(OUT) ?: throw Stop(Exit.USAGE, "images needs --out <folder>. ${Args.SEE_HELP}")
        val target = if (force) Outputs.folder(File(outPath)) else Outputs.newFolder(File(outPath))
        val backupId = args.value(BACKUP)?.also {
            if (!isBackupId(it)) {
                throw Stop(Exit.USAGE,
                    "$it is not a backup ID. Use the name of a backup's folder in ${Inputs.BACKUP_FOLDER}.")
            }
        }
        val keyFile = KeyFile.parse(Inputs.readLimited(File(folder, KeyFile.FILE_NAME), KeyFile.MAX_SIZE))
        val plain = File(folder, PLAIN_FOLDER).takeIf { it.isDirectory }
        val pools = File(folder, ENCRYPTED_FOLDER).listFiles().orEmpty()
            .filter { it.isDirectory && keyIdOf(it.name) != null }.sortedBy { it.name }
        if (pools.isEmpty()) {
            out.println("This folder has no encrypted pictures.")
            plain?.let { out.println("The pictures in $it are not encrypted and need no decryption.") }
            return Exit.OK
        }

        val prompt = SecretPrompt(secrets, args.flag(RECOVERY_KEY))
        val tally = Tally(target, force)
        Unlocked.open(prompt, keyFile.keyId, keyFile.kdf, keyFile.passphraseRoot, keyFile.recoveryRoot).use { unlocked ->
            // A key file that its own root key did not sign is not Valnook's; nothing in it is trusted.
            if (!keyFile.verify(unlocked.root)) throw CorruptedDataException()
            pools.forEach { decryptPool(it, keyFile, unlocked.root, backupId, tally) }
        }
        if (backupId != null && tally.lists == 0) {
            throw Stop(Exit.USAGE, "No picture list for backup $backupId in this folder.")
        }
        report(tally, keyFile, plain)
        return if (tally.failed.isEmpty()) Exit.OK else Exit.DAMAGED
    }

    /** What happened to each picture; written pictures count once, whichever image key and list named them. */
    private class Tally(val target: File, val force: Boolean) {
        var lists = 0
        var missing = 0
        val written = mutableSetOf<String>()
        val failed = mutableListOf<String>()
        val skipped = mutableListOf<String>()
    }

    private fun decryptPool(pool: File, keyFile: KeyFile, root: RootKey, backupId: String?, tally: Tally) {
        val id = checkNotNull(keyIdOf(pool.name))
        val key = try {
            keyFile.openImageKey(root, id)
        } catch (_: CorruptedDataException) {
            tally.failed += "the picture key of $pool"
            return
        }
        if (key == null) {
            tally.skipped += pool.path
            return
        }
        key.use {
            val lists = File(pool, LISTS).listFiles().orEmpty().filter { file ->
                val listId = file.name.removeSuffix(LIST_SUFFIX)
                file.isFile && file.name.endsWith(LIST_SUFFIX) && isBackupId(listId) &&
                    (backupId == null || listId == backupId)
            }.sortedBy { it.name }
            val images = sortedSetOf<String>()
            for (list in lists) {
                tally.lists++
                try {
                    images += readList(key, list.name.removeSuffix(LIST_SUFFIX), list)
                } catch (_: CorruptedDataException) {
                    tally.failed += "the picture list $list"
                } catch (_: IncompatibleFormatException) {
                    tally.failed += "the picture list $list"
                }
            }
            images.filter { it !in tally.written }.forEach { decryptPicture(pool, key, it, tally) }
        }
    }

    /** The pictures [file], backup [backupId]'s list under [key], names; checked as strictly as Valnook does. */
    private fun readList(key: ImageKey, backupId: String, file: File): List<String> {
        val json = key.openList(backupId, Inputs.readLimited(file, MAX_LIST_BYTES))
        val list = try {
            Json.parseToJsonElement(json.toString(Charsets.UTF_8)) as? JsonObject
        } catch (e: SerializationException) {
            throw CorruptedDataException(e)
        } ?: throw CorruptedDataException()
        val version = (list["protocolVersion"] as? JsonPrimitive)?.intOrNull
        if (version != LIST_VERSION) throw IncompatibleFormatException("Unknown picture list version $version")
        val images = (list["images"] as? JsonArray)?.map { (it as? JsonPrimitive)?.takeIf { p -> p.isString }?.content }
        if (text(list, "backupId") != backupId || text(list, "imageKeyId") != key.id.hex || images == null ||
            images.any { it == null || !IMAGE.matches(it) }) {
            throw CorruptedDataException()
        }
        return images.filterNotNull()
    }

    private fun text(json: JsonObject, name: String): String? =
        (json[name] as? JsonPrimitive)?.takeIf { it.isString }?.content

    private fun decryptPicture(pool: File, key: ImageKey, image: String, tally: Tally) {
        val file = File(pool, key.name(image) + PICTURE_SUFFIX)
        if (!file.isFile) {
            tally.missing++
            return
        }
        try {
            val plain = key.open(image, Inputs.readLimited(file, MAX_PICTURE_BYTES + ImageKey.SEAL_OVERHEAD))
            if (sha256(plain) != image) throw CorruptedDataException()
            write(tally, "$image.webp", plain)
            tally.written += image
        } catch (_: CorruptedDataException) {
            tally.failed += "the picture $file"
        }
    }

    private fun write(tally: Tally, name: String, bytes: ByteArray) {
        val folder = tally.target
        if (!folder.isDirectory && !folder.mkdirs()) throw java.io.IOException("Cannot create $folder")
        val temporary = Outputs.temporary(folder)
        try {
            temporary.writeBytes(bytes)
            Outputs.finish(temporary, File(folder, name), tally.force)
        } finally {
            temporary.delete()
        }
    }

    private fun report(tally: Tally, keyFile: KeyFile, plain: File?) {
        out.println("Decrypted ${tally.written.size} picture(s) to ${tally.target}")
        if (tally.lists == 0) {
            out.println("No picture list was found. Pictures are found through the lists in the refs folders: " +
                "download the whole ${Inputs.BACKUP_FOLDER} folder.")
        }
        if (tally.missing > 0) {
            out.println("${tally.missing} picture(s) named in a picture list are not in the folder.")
        }
        tally.skipped.forEach { out.println("Skipped $it: the key file has no key for it.") }
        tally.failed.forEach { out.println("Could not open $it: it is damaged or was changed.") }
        if (keyFile.status == KeyFileStatus.DISABLED) {
            out.println("Encryption is turned off for this folder. These are pictures from while it was on.")
        }
        plain?.let { out.println("The pictures in $it are not encrypted and need no decryption.") }
    }

    companion object {
        const val OUT = "--out"
        const val BACKUP = "--backup"
        const val FORCE = "--force"
        const val RECOVERY_KEY = "--recovery-key"
        val VALUE_OPTIONS = setOf(OUT, BACKUP)
        val FLAG_OPTIONS = setOf(FORCE, RECOVERY_KEY)

        const val ENCRYPTED_FOLDER = "bill_images_encrypted"
        const val PLAIN_FOLDER = "bill_images"
        const val LISTS = "refs"
        const val LIST_SUFFIX = ".bin"
        const val PICTURE_SUFFIX = ".bin"
        const val LIST_VERSION = 2

        /** A list is small; anything larger is not one of Valnook's. */
        const val MAX_LIST_BYTES = 2 * 1024 * 1024

        /** The largest picture Valnook stores, after compression. */
        const val MAX_PICTURE_BYTES = 600 * 1024

        private val IMAGE = Regex("[0-9a-f]{64}")

        /** Backup IDs of picture lists are UUIDs in their canonical form. */
        fun isBackupId(id: String) = runCatching { UUID.fromString(id).toString() == id }.getOrDefault(false)

        private fun keyIdOf(name: String): KeyId? = runCatching { KeyId.parse(name) }.getOrNull()

        private fun sha256(bytes: ByteArray) =
            MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
    }
}
