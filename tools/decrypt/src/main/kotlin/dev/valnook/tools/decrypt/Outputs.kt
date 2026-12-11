package dev.valnook.tools.decrypt

import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/**
 * Writing results. Everything is written to a temporary file next to its target and renamed into place only when
 * complete, so a failed or interrupted run never leaves a half-written file under the final name.
 */
internal object Outputs {
    /** [path] as an output file: its folder must exist, and an existing file is replaced only when [force] is set. */
    fun file(path: File, force: Boolean, vararg inputs: File): File {
        val target = path.absoluteFile
        if (inputs.any { it.canonicalFile == target.canonicalFile }) {
            throw Stop(Exit.USAGE, "The output would replace the file being read. Choose another --out.")
        }
        if (target.isDirectory) throw Stop(Exit.USAGE, "$target is a folder. --out takes a file name here.")
        if (target.exists() && !force) throw Stop(Exit.USAGE, "$target already exists. Add --force to replace it.")
        if (target.parentFile?.isDirectory != true) throw Stop(Exit.USAGE, "There is no folder ${target.parentFile}.")
        return target
    }

    /** [path] as a folder for new files: it must not exist yet or be empty, so nothing in it is replaced or mixed in. */
    fun newFolder(path: File): File {
        val folder = path.absoluteFile
        if (folder.exists() && (!folder.isDirectory || !folder.list().isNullOrEmpty())) {
            throw Stop(Exit.USAGE, "$folder is not an empty folder. Name a new or empty one.")
        }
        return folder
    }

    /** [path] as a folder to write into, new or existing; files in it with the names written are replaced. */
    fun folder(path: File): File {
        val folder = path.absoluteFile
        if (folder.exists() && !folder.isDirectory) throw Stop(Exit.USAGE, "$folder is a file. --out takes a folder here.")
        return folder
    }

    /**
     * A new empty file in [folder] for a result in progress; removed at exit too, if the caller never gets to. Where
     * the file system has owner permissions, only the owner can read it, and the finished file keeps that.
     */
    fun temporary(folder: File): File =
        Files.createTempFile(folder.toPath(), "valnook-decrypt-", ".part").toFile().apply { deleteOnExit() }

    /** Renames the finished [temporary] file to [target]; without [force] an existing target is an error. */
    fun finish(temporary: File, target: File, force: Boolean) {
        val options = if (force) arrayOf(StandardCopyOption.REPLACE_EXISTING) else emptyArray()
        Files.move(temporary.toPath(), target.toPath(), *options)
    }
}
