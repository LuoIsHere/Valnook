package dev.valnook.tools.decrypt

import dev.valnook.crypto.BackupContainer
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.PrintStream
import java.security.MessageDigest
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

class BackupCommandTest {
    @get:Rule val temp = TemporaryFolder()

    private val out = ByteArrayOutputStream()
    private val err = ByteArrayOutputStream()

    private fun run(secret: String?, vararg args: String): Int =
        Cli(PrintStream(out, true, "UTF-8"), PrintStream(err, true, "UTF-8"), { secret?.toCharArray() },
            BuildInfo("1.2.3", "unknown")).run(args.toList())

    private val output get() = out.toString("UTF-8")
    private val errors get() = err.toString("UTF-8")

    private fun fixture(path: String): File {
        val target = File(temp.root, path.substringAfterLast('/'))
        javaClass.getResourceAsStream("/fixtures/$path")!!.use { input -> target.outputStream().use(input::copyTo) }
        return target
    }

    private fun sha256(file: File) =
        MessageDigest.getInstance("SHA-256").digest(file.readBytes()).joinToString("") { "%02x".format(it) }

    /** Only the input and what the test expects: no temporary file is ever left behind. */
    private fun assertFolderHolds(vararg names: String) =
        assertEquals(names.toSortedSet(), temp.root.list()!!.toSortedSet())

    @Test
    fun the_passphrase_gives_the_original_archive_next_to_the_backup() {
        val backup = fixture("v1/backup.val_backup")
        assertEquals(0, run(PASSPHRASE, "backup", backup.path))
        val result = File(temp.root, "backup-decrypted.val_backup")
        assertEquals(PLAIN_SHA256, sha256(result))
        assertTrue(output.contains("Decrypted to ${result.absolutePath}"))
        assertFalse(output.contains("left out"))
        assertFolderHolds("backup.val_backup", "backup-decrypted.val_backup")
    }

    @Test
    fun the_recovery_key_gives_the_same_archive_where_out_says() {
        val backup = fixture("v1/backup.val_backup")
        val target = File(temp.newFolder("restore"), "mine.val_backup")
        assertEquals(0, run(RECOVERY_KEY.lowercase(), "backup", backup.path, "--recovery-key", "--out", target.path))
        assertEquals(PLAIN_SHA256, sha256(target))
    }

    @Test
    fun a_wrong_secret_exits_with_3_and_writes_nothing() {
        val backup = fixture("v1/backup.val_backup")
        assertEquals(3, run("Another pass, v1!", "backup", backup.path))
        assertTrue(errors.contains("wrong"))
        val otherKey = "1XGBQ-J55WN-YMVJ9-QJ6T4-83H9E-R3R60-QC403-75V9G-QGVT2-3WWGF-AZ1AR"
        assertEquals(3, run(otherKey, "backup", backup.path, "--recovery-key"))
        assertFolderHolds("backup.val_backup")
    }

    @Test
    fun a_changed_or_cut_backup_exits_with_4_and_writes_nothing() {
        val backup = fixture("v1/backup.val_backup")
        val bytes = backup.readBytes()
        backup.writeBytes(bytes.copyOf().also { it[it.size - 40] = (it[it.size - 40].toInt() xor 1).toByte() })
        assertEquals(4, run(PASSPHRASE, "backup", backup.path))
        backup.writeBytes(bytes.copyOf(bytes.size - 100))
        assertEquals(4, run(PASSPHRASE, "backup", backup.path))
        assertTrue(errors.contains("damaged"))
        assertFolderHolds("backup.val_backup")
    }

    @Test
    fun a_passphrase_valnook_cannot_have_is_refused_before_hashing() {
        val backup = fixture("v1/backup.val_backup")
        assertEquals(2, run("pass\u00e9word", "backup", backup.path))
        assertEquals(2, run(null, "backup", backup.path))
        assertFolderHolds("backup.val_backup")
    }

    @Test
    fun plain_and_unknown_files_are_left_alone() {
        val plain = fixture("v1/plain.zip")
        assertEquals(0, run(null, "backup", plain.path))
        assertTrue(output.contains("needs no decryption"))
        val other = temp.newFile("notes.txt").apply { writeText("not a backup") }
        assertEquals(5, run(null, "backup", other.path))
        assertFolderHolds("plain.zip", "notes.txt")
    }

    @Test
    fun an_existing_output_is_replaced_only_with_force() {
        val backup = fixture("v1/backup.val_backup")
        val target = File(temp.root, "backup-decrypted.val_backup").apply { writeText("keep me") }
        assertEquals(2, run(PASSPHRASE, "backup", backup.path))
        assertTrue(errors.contains("--force"))
        assertEquals("keep me", target.readText())
        assertEquals(2, run(PASSPHRASE, "backup", backup.path, "--out", backup.path, "--force"))
        assertEquals(0, run(PASSPHRASE, "backup", backup.path, "--force"))
        assertEquals(PLAIN_SHA256, sha256(target))
    }

    @Test
    fun secure_entries_are_left_out_and_everything_else_is_kept() {
        val plain = fixture("v1/plain.zip")
        val original = entries(plain)
        val withSecure = temp.newFile("secure.zip")
        ZipOutputStream(withSecure.outputStream()).use { zip ->
            original.forEach { (name, bytes) -> zip.putNextEntry(ZipEntry(name)); zip.write(bytes) }
            zip.putNextEntry(ZipEntry(Archive.AI_KEY))
            zip.write(ByteArray(64) { 7 })
        }
        val backup = encryptLikeFixture(withSecure)
        assertEquals(0, run(PASSPHRASE, "backup", backup.path, "--out", File(temp.root, "out.val_backup").path))
        val result = entries(File(temp.root, "out.val_backup"))
        assertEquals(original.keys.toList(), result.keys.toList())
        original.forEach { (name, bytes) -> assertArrayEquals(name, bytes, result.getValue(name)) }
        assertTrue(output.contains("left out"))
        ZipFile(File(temp.root, "out.val_backup")).use { assertEquals(original.size, it.size()) }
    }

    /** [plain] in a container under the v1 fixture's header and root key, as Valnook would write it. */
    private fun encryptLikeFixture(plain: File): File {
        val fixture = fixture("v1/backup.val_backup")
        val header = fixture.inputStream().use(BackupContainer::readHeader)
        val target = File(temp.root, "made.val_backup")
        BackupContainer.unlockWithPassphrase(header, PASSPHRASE.toCharArray()).use { root ->
            plain.inputStream().use { input ->
                target.outputStream().use { output -> BackupContainer.encrypt(input, output, header, root) }
            }
        }
        return target
    }

    private fun entries(zip: File): Map<String, ByteArray> {
        val entries = linkedMapOf<String, ByteArray>()
        ZipInputStream(zip.inputStream()).use { input ->
            while (true) entries[(input.nextEntry ?: break).name] = input.readBytes()
        }
        return entries
    }

    private companion object {
        const val PASSPHRASE = " Fixture pass, v1! "
        const val RECOVERY_KEY = "7D3V6-QVMH2-QE3SK-AQ9JY-FYDW8-73WPQ-2MNQN-BVG3S-9K3TE-92MEW-4WRF0"
        const val PLAIN_SHA256 = "db7fdcae5e0f57d42ca939fe61286c8d9fce8aa49282de32b9fb623f80fc5bed"
    }
}
