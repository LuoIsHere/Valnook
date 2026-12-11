package dev.valnook.tools.decrypt

import dev.valnook.crypto.BackupContainer
import dev.valnook.crypto.ContainerHeader
import dev.valnook.crypto.ContainerKind
import dev.valnook.crypto.RootKey
import java.io.File
import java.io.InputStream
import java.io.PrintStream

/**
 * `backup <file>`: turns an encrypted backup into an unencrypted one that Valnook restores like any other. The
 * archive is decrypted to a temporary file, which counts only once the last segment has checked out; anything that
 * fails before then leaves no output.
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
        val prompt = SecretPrompt(secrets, args.flag(RECOVERY_KEY))

        val leftOut = input.inputStream().buffered().use { stream ->
            // The header first: a file this version cannot read is reported before anyone types a secret.
            val header = BackupContainer.readHeader(stream)
            unlock(header, prompt).use { root -> write(header, stream, root, target, force) }
        }
        out.println("Decrypted to $target")
        out.println("It is not encrypted. Keep it private, away from synced folders, and restore it in Valnook with " +
            "\"Restore from backup\".")
        if (leftOut) {
            out.println("This backup also holds card details or the AI service key. They were left out, because " +
                "Valnook restores them only from an encrypted backup.")
        }
        return Exit.OK
    }

    private fun unlock(header: ContainerHeader, prompt: SecretPrompt): RootKey =
        if (prompt.recovery) {
            prompt.recoveryKey().use { BackupContainer.unlockWithRecoveryKey(header, it) }
        } else {
            val passphrase = prompt.passphrase()
            try {
                BackupContainer.unlockWithPassphrase(header, passphrase)
            } finally {
                passphrase.fill('\u0000')
            }
        }

    /** Decrypts the archive into [target]; true when `secure/` entries were left out. */
    private fun write(header: ContainerHeader, body: InputStream, root: RootKey, target: File, force: Boolean): Boolean {
        val folder = target.parentFile
        val decrypted = Outputs.temporary(folder)
        var stripped: File? = null
        try {
            decrypted.outputStream().buffered().use { BackupContainer.decrypt(header, body, it, root) }
            val hasSecure = Archive.names(decrypted).any(Archive::isSecure)
            val result = if (hasSecure) {
                Outputs.temporary(folder).also {
                    stripped = it
                    Archive.copyWithoutSecure(decrypted, it)
                }
            } else {
                decrypted
            }
            Outputs.finish(result, target, force)
            return hasSecure
        } finally {
            decrypted.delete()
            stripped?.delete()
        }
    }

    companion object {
        const val OUT = "--out"
        const val FORCE = "--force"
        const val RECOVERY_KEY = "--recovery-key"
        val VALUE_OPTIONS = setOf(OUT)
        val FLAG_OPTIONS = setOf(FORCE, RECOVERY_KEY)

        /** `<name>-decrypted.val_backup` next to [input]. */
        fun defaultTarget(input: File): File {
            val stem = input.name.substringBeforeLast('.').ifEmpty { input.name }
            return File(input.absoluteFile.parentFile, "$stem-decrypted.val_backup")
        }
    }
}
