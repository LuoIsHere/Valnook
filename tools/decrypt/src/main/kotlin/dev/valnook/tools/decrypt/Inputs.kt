package dev.valnook.tools.decrypt

import dev.valnook.crypto.CorruptedDataException
import dev.valnook.crypto.KeyFile
import java.io.File
import java.io.InputStream

/** Reading what the user points the tool at. Nothing here writes. */
internal object Inputs {
    const val BACKUP_FOLDER = "Valnook_backup"

    /** [path] as an existing file, or a usage error that names it. */
    fun file(path: String): File {
        val file = File(path)
        if (!file.isFile) throw Stop(Exit.USAGE, "No file at $path.")
        return file
    }

    /**
     * The key file for [path]: the file itself, or the one in a backup folder, given as the folder or as the folder
     * that holds Valnook_backup (as OneDrive's download unpacks it).
     */
    fun keyFile(path: String): File {
        val given = File(path)
        if (given.isFile) return given
        backupFolder(path)?.let { return File(it, KeyFile.FILE_NAME) }
        throw Stop(Exit.USAGE, "No ${KeyFile.FILE_NAME} in $path. Point at the $BACKUP_FOLDER folder.")
    }

    /** The backup folder [path] names, as itself or as its parent; null when neither holds a key file. */
    fun backupFolder(path: String): File? {
        val given = File(path)
        return listOf(given, File(given, BACKUP_FOLDER)).firstOrNull { File(it, KeyFile.FILE_NAME).isFile }
    }

    /** The first [count] bytes of [file], fewer when it is shorter. */
    fun head(file: File, count: Int): ByteArray = file.inputStream().use { it.readNBytes(count) }

    /** All of [input], or [CorruptedDataException] past [max] bytes: nothing Valnook writes is that large. */
    fun readLimited(input: InputStream, max: Int): ByteArray {
        val bytes = input.readNBytes(max + 1)
        if (bytes.size > max) throw CorruptedDataException()
        return bytes
    }

    fun readLimited(file: File, max: Int): ByteArray {
        if (file.length() > max) throw CorruptedDataException()
        return file.inputStream().use { readLimited(it, max) }
    }
}
