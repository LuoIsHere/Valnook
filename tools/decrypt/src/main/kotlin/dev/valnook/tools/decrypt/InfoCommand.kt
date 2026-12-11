package dev.valnook.tools.decrypt

import dev.valnook.crypto.BackupContainer
import dev.valnook.crypto.ContainerKind
import dev.valnook.crypto.KdfParams
import dev.valnook.crypto.KeyFile
import dev.valnook.crypto.KeyFileStatus
import java.io.File
import java.io.PrintStream

/**
 * `info <file>`: what a backup or key file is and which key it uses, from its clear header alone. Needs no secret, so
 * it checks no signature: it tells the user which passphrase to try, not whether the file is genuine.
 */
internal class InfoCommand(private val out: PrintStream) {
    fun run(args: Args): Exit {
        val path = args.single("info", "file")
        val file = if (File(path).isDirectory) Inputs.keyFile(path) else Inputs.file(path)
        when (BackupContainer.sniff(Inputs.head(file, BackupContainer.SNIFF_SIZE))) {
            ContainerKind.ENCRYPTED -> backup(file)
            ContainerKind.PLAIN_ZIP -> out.println(
                "Unencrypted backup (a ZIP file). It needs no decryption: unzip it, or restore it in Valnook.")
            ContainerKind.UNKNOWN -> keyFile(file)
        }
        return Exit.OK
    }

    private fun backup(file: File) {
        val header = file.inputStream().use(BackupContainer::readHeader)
        out.println("Encrypted Valnook backup")
        out.println("  Backup ID:          ${header.backupId}")
        out.println("  Created:            ${header.createdAt}")
        out.println("  Key ID:             ${header.keyId.hex}")
        out.println("  Passphrase hashing: ${describe(header.kdf)}")
        out.println("It opens with the passphrase or recovery key that was in effect when it was made.")
    }

    private fun keyFile(file: File) {
        // A key file is a small JSON object; anything else is not worth parsing.
        val first = Inputs.head(file, 1).firstOrNull()
        if (first != '{'.code.toByte() || file.length() > KeyFile.MAX_SIZE) {
            throw Stop(Exit.INCOMPATIBLE, "Not a Valnook backup or key file.")
        }
        val key = KeyFile.parse(Inputs.readLimited(file, KeyFile.MAX_SIZE))
        out.println("Valnook key file")
        out.println("  Key ID:             ${key.keyId.hex}")
        out.println("  Revision:           ${key.revision}")
        out.println("  Status:             ${status(key.status)}")
        out.println("  Picture keys:       ${key.imageKeyIds.size} generation(s)")
        out.println("  Passphrase hashing: ${describe(key.kdf)}")
        out.println("Its pictures open with the folder's current passphrase or recovery key.")
    }

    private fun status(status: KeyFileStatus) = when (status) {
        KeyFileStatus.ACTIVE -> "active (new backups are encrypted)"
        KeyFileStatus.DISABLED -> "turned off (earlier encrypted backups and pictures still open)"
    }

    private fun describe(kdf: KdfParams) =
        "Argon2id, ${kdf.memoryKib} KiB, ${kdf.iterations} iteration(s), parallelism ${kdf.parallelism}"
}
