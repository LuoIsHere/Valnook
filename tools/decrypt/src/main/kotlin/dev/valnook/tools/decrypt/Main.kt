package dev.valnook.tools.decrypt

import dev.valnook.crypto.CorruptedDataException
import dev.valnook.crypto.IncompatibleFormatException
import dev.valnook.crypto.KdfMemoryException
import dev.valnook.crypto.WrongSecretException
import java.io.FileNotFoundException
import java.io.IOException
import java.io.PrintStream
import java.nio.file.NoSuchFileException
import kotlin.system.exitProcess

fun main(args: Array<String>) {
    exitProcess(Cli(System.out, System.err, ConsoleSecrets).run(args.toList()))
}

/**
 * The command line: picks the command, runs it, and turns what went wrong into one message on [err] and an [Exit]
 * code. Results go to [out]; nothing secret is printed to either.
 */
internal class Cli(
    private val out: PrintStream,
    private val err: PrintStream,
    private val secrets: SecretSource,
    private val build: BuildInfo = BuildInfo.load(),
) {
    fun run(args: List<String>): Int = try {
        dispatch(args).code
    } catch (stop: Stop) {
        fail(stop.exit, stop.message.orEmpty())
    } catch (_: WrongSecretException) {
        fail(Exit.WRONG_SECRET, "The passphrase or recovery key is wrong. A backup opens with the passphrase that " +
            "was in effect when it was made, or with the recovery key.")
    } catch (_: KdfMemoryException) {
        fail(Exit.IO, "Not enough memory to check the passphrase. Set VALNOOK_DECRYPT_OPTS=-Xmx1g and try again.")
    } catch (_: CorruptedDataException) {
        // Before IOException: it is one, so that it passes through stream code.
        fail(Exit.DAMAGED, "The file is damaged or was changed after Valnook wrote it. Nothing was written.")
    } catch (e: IncompatibleFormatException) {
        fail(Exit.INCOMPATIBLE, "This file was made by a newer Valnook or another program (${e.message}).")
    } catch (e: FileNotFoundException) {
        fail(Exit.IO, "Cannot open ${e.message}.")
    } catch (e: NoSuchFileException) {
        fail(Exit.IO, "Cannot find ${e.file}.")
    } catch (e: IOException) {
        fail(Exit.IO, "Reading or writing failed: ${e.message}")
    }

    private fun dispatch(args: List<String>): Exit {
        val rest = args.drop(1)
        return when (val command = args.firstOrNull()) {
            null, "help", "-h", "--help" -> {
                out.print(Help.text(build))
                Exit.OK
            }
            "--version", "version" -> {
                out.print(Help.version(build))
                Exit.OK
            }
            "info" -> InfoCommand(out).run(Args.parse(rest))
            "backup" -> BackupCommand(out, secrets)
                .run(Args.parse(rest, BackupCommand.VALUE_OPTIONS, BackupCommand.FLAG_OPTIONS))
            "images" -> ImagesCommand(out, secrets)
                .run(Args.parse(rest, ImagesCommand.VALUE_OPTIONS, ImagesCommand.FLAG_OPTIONS))
            else -> throw Stop(Exit.USAGE, "Unknown command \"$command\". ${Args.SEE_HELP}")
        }
    }

    private fun fail(exit: Exit, message: String): Int {
        err.println("valnook-decrypt: $message")
        return exit.code
    }
}
