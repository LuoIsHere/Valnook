package dev.valnook.tools.decrypt

import dev.valnook.crypto.BackupContainer
import dev.valnook.crypto.ContainerHeader
import dev.valnook.crypto.ContainerKind
import dev.valnook.crypto.CorruptedDataException
import dev.valnook.crypto.KeyFile
import java.io.File
import java.io.InputStream
import java.io.PrintStream
import java.util.zip.ZipFile

/**
 * `backup <file>`: turns an encrypted backup into an unencrypted one that Valnook restores like any other, and with
 * `--secure` also saves the card details and the AI service key it carries. The archive is decrypted to a temporary
 * file, which counts only once the last segment has checked out; anything that fails before then leaves no output.
 *
 * A backup is locked with the passphrase and recovery key in effect when it was made. With `--key-file`, the locks of
 * that key file are used instead: a key file of the same root key, such as the one in OneDrive, lets today's secrets
 * open a backup made before they were changed.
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
        val keyFile = args.value(KEY_FILE)?.let { KeyFile.parse(Inputs.readLimited(Inputs.keyFile(it), KeyFile.MAX_SIZE)) }
        val prompt = SecretPrompt(secrets, args.flag(RECOVERY_KEY))

        val result = input.inputStream().buffered().use { stream ->
            // The header and the key file first: a file this version cannot read, or a key file of another key, is
            // reported before anyone types a secret.
            val header = BackupContainer.readHeader(stream)
            if (keyFile != null && keyFile.keyId != header.keyId) {
                throw Stop(Exit.USAGE, "The key file belongs to another key than this backup. Leave out $KEY_FILE " +
                    "and use the passphrase or recovery key that was in effect when the backup was made.")
            }
            unlock(prompt, header, keyFile).use { unlocked ->
                write(header, stream, unlocked, keyFile, target, force, secureFolder)
            }
        }
        out.println("Decrypted to $target")
        out.println("It is not encrypted. Keep it private, away from synced folders, and restore it in Valnook with " +
            "\"Restore from backup\".")
        report(result, secureFolder)
        return Exit.OK
    }

    /** The root key of [header], opened through the locks of [keyFile] when given, which must be signed by it. */
    private fun unlock(prompt: SecretPrompt, header: ContainerHeader, keyFile: KeyFile?): Unlocked {
        if (keyFile == null) {
            return Unlocked.open(prompt, header.keyId, header.kdf, header.passphraseRoot, header.recoveryRoot)
        }
        val unlocked = Unlocked.open(prompt, keyFile.keyId, keyFile.kdf, keyFile.passphraseRoot, keyFile.recoveryRoot)
        if (!keyFile.verify(unlocked.root)) {
            unlocked.close()
            throw CorruptedDataException()
        }
        return unlocked
    }

    /** What [write] did besides the backup itself. */
    private class Result(val leftOut: Boolean, val export: SecureExport?, val written: List<File>)

    private fun write(header: ContainerHeader, body: InputStream, unlocked: Unlocked, keyFile: KeyFile?, target: File,
        force: Boolean, secureFolder: File?): Result {
        val folder = target.parentFile
        val decrypted = Outputs.temporary(folder)
        var stripped: File? = null
        var export: SecureExport? = null
        try {
            decrypted.outputStream().buffered().use { BackupContainer.decrypt(header, body, it, unlocked.root) }
            val leftOut = Archive.names(decrypted).any(Archive::isSecure)
            if (leftOut && secureFolder != null) {
                export = ZipFile(decrypted).use { SecureExport.read(it, header.keyId, unlocked, keyFile) }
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
            secureFolder == null && result.leftOut -> out.println("This backup also holds card details or service " +
                "keys. They were left out, because Valnook restores them only from an encrypted backup. Add " +
                "--secure <folder> to save them as plain text.")
            secureFolder == null -> Unit
            export == null || export.isEmpty -> out.println("This backup holds no card details or service keys. " +
                "Nothing was written to $secureFolder.")
            else -> {
                if (export.cardCount > 0) out.println("Card details of ${export.cardCount} card(s) are in " +
                    File(secureFolder, SecureExport.CARDS_FILE))
                result.written.firstOrNull { it.name == SecureExport.AI_KEY_FILE }
                    ?.let { out.println("The AI service key is in $it") }
                result.written.firstOrNull { it.name == SecureExport.QUOTE_KEYS_FILE }
                    ?.let { out.println("The price data services' keys are in $it") }
                out.println("These files are not encrypted. Delete them when you no longer need them.")
            }
        }
    }

    companion object {
        const val OUT = "--out"
        const val SECURE = "--secure"
        const val FORCE = "--force"
        const val RECOVERY_KEY = "--recovery-key"
        const val KEY_FILE = "--key-file"
        val VALUE_OPTIONS = setOf(OUT, SECURE, KEY_FILE)
        val FLAG_OPTIONS = setOf(FORCE, RECOVERY_KEY)

        /** `<name>-decrypted.val_backup` next to [input]. */
        fun defaultTarget(input: File): File {
            val stem = input.name.substringBeforeLast('.').ifEmpty { input.name }
            return File(input.absoluteFile.parentFile, "$stem-decrypted.val_backup")
        }
    }
}
