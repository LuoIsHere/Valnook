package dev.valnook.tools.decrypt

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.PrintStream

class CliTest {
    @get:Rule val temp = TemporaryFolder()

    private val out = ByteArrayOutputStream()
    private val err = ByteArrayOutputStream()
    private val build = BuildInfo("1.2.3", "2026-12-11 08:00:00 UTC")

    private fun run(vararg args: String): Int =
        Cli(PrintStream(out, true, "UTF-8"), PrintStream(err, true, "UTF-8"), { null }, build).run(args.toList())

    private val output get() = out.toString("UTF-8")
    private val errors get() = err.toString("UTF-8")

    private fun fixture(path: String, into: File = temp.root): File {
        val target = File(into, path.substringAfterLast('/'))
        target.parentFile.mkdirs()
        javaClass.getResourceAsStream("/fixtures/$path")!!.use { input -> target.outputStream().use(input::copyTo) }
        return target
    }

    @Test
    fun help_shows_the_banner_the_build_and_one_copyright_line() {
        assertEquals(0, run("help"))
        val text = output
        assertTrue(text.contains("\\ V /"))
        assertTrue(text.contains("valnook-decrypt 1.2.3 (built 2026-12-11 08:00:00 UTC)"))
        assertEquals(1, text.lines().count { it.contains("Copyright") })
        assertTrue(text.contains(Help.COPYRIGHT))
        assertTrue(text.all { it == '\n' || it in ' '..'~' })
        assertEquals("", errors)
    }

    @Test
    fun no_command_and_the_help_options_show_the_same_help() {
        assertEquals(0, run())
        val expected = output
        for (option in listOf("-h", "--help")) {
            out.reset()
            assertEquals(0, run(option))
            assertEquals(expected, output)
        }
    }

    @Test
    fun version_names_the_build_and_the_formats_it_reads() {
        assertEquals(0, run("--version"))
        assertEquals("valnook-decrypt 1.2.3 (built 2026-12-11 08:00:00 UTC)\nReads: ${Help.FORMATS}\n", output)
    }

    @Test
    fun usage_mistakes_exit_with_2_and_say_what_is_wrong() {
        assertEquals(2, run("decrypt"))
        assertTrue(errors.contains("Unknown command \"decrypt\""))
        err.reset()
        assertEquals(2, run("info", "--verbose", "x"))
        assertTrue(errors.contains("Unknown option --verbose"))
        err.reset()
        assertEquals(2, run("info"))
        assertEquals(2, run("info", "a", "b"))
        assertEquals(2, run("info", File(temp.root, "missing.val_backup").path))
        assertTrue(errors.contains("No file at"))
        assertEquals("", output)
    }

    @Test
    fun info_reads_an_encrypted_backup_header_without_a_secret() {
        val backup = fixture("v1/backup.val_backup")
        assertEquals(0, run("info", backup.path))
        val text = output
        assertTrue(text.contains("Encrypted Valnook backup"))
        assertTrue(text.contains("Backup ID:          fixture-v1"))
        assertTrue(text.contains("Key ID:             d98b3a2cba241637e5259faf09254991"))
        assertTrue(text.contains("Argon2id, 19456 KiB, 1 iteration(s), parallelism 1"))
    }

    @Test
    fun info_says_a_plain_backup_needs_no_decryption() {
        assertEquals(0, run("info", fixture("v1/plain.zip").path))
        assertTrue(output.contains("needs no decryption"))
    }

    @Test
    fun info_reads_a_key_file_given_as_the_file_or_its_folder() {
        val folder = File(temp.root, "OneDrive/${Inputs.BACKUP_FOLDER}")
        val keyFile = fixture("keyfile-v1/valnook-key.json", folder)
        for (path in listOf(keyFile, folder, folder.parentFile)) {
            out.reset()
            assertEquals(0, run("info", path.path))
            val text = output
            assertTrue(text.contains("Valnook key file"))
            assertTrue(text.contains("Key ID:             4e05ef697b3e31cfb8136176dd4d1228"))
            assertTrue(text.contains("Revision:           1"))
            assertTrue(text.contains("Status:             active"))
        }
        assertEquals(2, run("info", temp.newFolder("empty").path))
    }

    @Test
    fun info_refuses_other_files_and_reports_a_cut_header_as_damaged() {
        val other = temp.newFile("photo.jpg").apply { writeBytes(ByteArray(100) { it.toByte() }) }
        assertEquals(5, run("info", other.path))
        val notKeyFile = temp.newFile("other.json").apply { writeText("{\"hello\":1}") }
        assertEquals(5, run("info", notKeyFile.path))
        val cut = temp.newFile("cut.val_backup").apply {
            writeBytes(fixture("v1/backup.val_backup").readBytes().copyOf(40))
        }
        assertEquals(4, run("info", cut.path))
        assertTrue(errors.contains("damaged"))
    }
}
