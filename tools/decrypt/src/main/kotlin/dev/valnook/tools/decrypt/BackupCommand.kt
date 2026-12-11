package dev.valnook.tools.decrypt

import dev.valnook.crypto.BackupContainer
import dev.valnook.crypto.ContainerHeader
import dev.valnook.crypto.ContainerKind
import java.io.File
import java.io.InputStream
import java.io.PrintStream
import java.util.zip.ZipFile

/**
 * `backup <file>`: turns an encrypted backup into an unencrypted one that Valnook restores like any other, and with
 * `--secure` also saves the card details and the AI service key it carries. The archive is decrypted to a temporary
 * file, which counts only once the last segment has checked out; anything that fails before then leaves no output.
 */
internal class BackupCommand(private val out: PrintStream, private val secrets: SecretSource) {
    fun run(args: Args): Exit {
        val input = Inputs.file(args.single("backup", "backup file"))
        when (BackupContainer.sniff(Inputs.head(input, BackupContainer.SNIFF_SIZE))) {
            ContainerKind.ENCRYPTED -> Unit
            ContainerKind.PLAIN_ZIP -> {
                out.println("${input.name} is not encrypted. It needs no decryption: restore it in Valnook as it is.")
                return Exit.OK
            }
            ContainerKind.UNKNOWN -> throw Stop(Exit.INCOMPATIBLE, "${input.name} is not a Valnook backup.")
        }
        val force = args.flag(FORCE)
        val target = Outputs.file(args.value(OUT)?.let(::File) ?: defaultTarget(input), force, input)
        val secureFolder = args.value(SECURE)?.let { Outputs.newFolder(File(it)) }
        val prompt = SecretPrompt(secrets, args.flag(RECOVERY_KEY))

        val result = input.inputStream().buffered().use { stream ->
            // The header first: a file this version cannot read is reported before anyone types a secret.
            val header = BackupContainer.readHeader(stream)
            Unlocked.open(prompt, header.keyId, header.kdf, header.passphraseRoot, header.recoveryRoot).use { unlocked ->
                write(header, stream, unlocked, target, force, secureFolder)
            }
        }
        out.println("Decrypted to $target")
        out.println("It is not encrypted. Keep it private, away from synced folders, and restore it in Valnook with " +
            "\"Restore from backup\".")
        report(result, secureFolder)
        return Exit.OK
    }

    /** What [write] did besides the backup itself. */
    private class Result(val leftOut: Boolean, val export: SecureExport?, val written: List<File>)

    private fun write(header: ContainerHeader, body: InputStream, unlocked: Unlocked, target: File, force: Boolean,
        secureFolder: File?): Result {
        val folder = target.parentFile
        val decrypted = Outputs.temporary(folder)
        var stripped: File? = null
        var export: SecureExport? = null
        try {
            decrypted.outputStream().buffered().use { BackupContainer.decrypt(header, body, it, unlocked.root) }
            val leftOut = Archive.names(decrypted).any(Archive::isSecure)
            if (leftOut && secureFolder != null) {
                export = ZipFile(decrypted).use { SecureExport.read(it, header.keyId, unlocked) }
            }
            val result = if (leftOut) {
                Outputs.temporary(folder).also {
                    stripped = it
                    Archive.copyWithoutSecure(decrypted, it)
                }
            } else {
                decrypted
            }
            Outputs.finish(result, target, force)
            val written = if (export == null || export.isEmpty) emptyList() else export.write(checkNotNull(secureFolder))
            return Result(leftOut, export, written)
        } finally {
            export?.clear()
            decrypted.delete()
            stripped?.delete()
        }
    }

    private fun report(result: Result, secureFolder: File?) {
        val export = result.export
        when {
            secureFolder == null && result.leftOut -> out.println("This backup also holds card details or the AI " +
                "service key. They were left out, because Valnook restores them only from an encrypted backup. Add " +
                "--secure <folder> to save them as plain text.")
            secureFolder == null -> Unit
            export == null || export.isEmpty -> out.println("This backup holds no card details or AI service key. " +
                "Nothing was written to $secureFolder.")
            else -> {
                if (export.cardCount > 0) out.println("Card details of ${export.cardCount} card(s) are in " +
                    File(secureFolder, SecureExport.CARDS_FILE))
                result.written.firstOrNull { it.name == SecureExport.AI_KEY_FILE }
                    ?.let { out.println("The AI service key is in $it") }
                out.println("These files are not encrypted. Delete them when you no longer need them.")
            }
        }
    }

    companion object {
        const val OUT = "--out"
        const val SECURE = "--secure"
        const val FORCE = "--force"
        const val RECOVERY_KEY = "--recovery-key"
        val VALUE_OPTIONS = setOf(OUT, SECURE)
        val FLAG_OPTIONS = setOf(FORCE, RECOVERY_KEY)

        /** `<name>-decrypted.val_backup` next to [input]. */
        fun defaultTarget(input: File): File {
            val stem = input.name.substringBeforeLast('.').ifEmpty { input.name }
            return File(input.absoluteFile.parentFile, "$stem-decrypted.val_backup")
        }
    }
}
