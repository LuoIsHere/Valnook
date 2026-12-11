package dev.valnook.tools.decrypt

import dev.valnook.crypto.KeyFile
import dev.valnook.crypto.Passphrase
import dev.valnook.crypto.RecoveryKey
import dev.valnook.crypto.WalletKeyPair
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

class ImagesCommandTest {
    @get:Rule val temp = TemporaryFolder()

    private val out = ByteArrayOutputStream()
    private val err = ByteArrayOutputStream()

    private fun run(secret: String?, vararg args: String): Int =
        Cli(PrintStream(out, true, "UTF-8"), PrintStream(err, true, "UTF-8"), { secret?.toCharArray() },
            BuildInfo("1.2.3", "unknown")).run(args.toList())

    private val output get() = out.toString("UTF-8")

    private val folder get() = File(temp.root, "OneDrive/${Inputs.BACKUP_FOLDER}")
    private val target get() = File(temp.root, "pictures")

    private val first = "synthetic picture one".toByteArray()
    private val second = "synthetic picture two".toByteArray()
    private val third = "synthetic picture three".toByteArray()

    private fun sha256(bytes: ByteArray) =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    /**
     * Writes a key file of the key file fixture's key with a picture key added, and each backup's pictures and list
     * encrypted with it, as Valnook uploads them. Returns each picture's encrypted file by its SHA-256.
     */
    private fun upload(backups: Map<String, List<ByteArray>>): Map<String, File> {
        val base = TestBackups.keyFile()
        val files = mutableMapOf<String, File>()
        TestBackups.root().use { root ->
            val keyFile = Passphrase.derive(TestBackups.KEY_PASSPHRASE.toCharArray(), base.kdf).use { passphrase ->
                RecoveryKey.parse(TestBackups.KEY_RECOVERY)!!.use { recovery ->
                    WalletKeyPair.open(base, passphrase).use { wallet ->
                        KeyFile.create(root, base.keyId, base.kdf, passphrase, recovery, wallet, after = base)
                    }
                }
            }
            folder.mkdirs()
            File(folder, KeyFile.FILE_NAME).writeBytes(keyFile.encode())
            keyFile.openImageKey(root, keyFile.currentImageKeyId!!)!!.use { key ->
                val pool = File(folder, "${ImagesCommand.ENCRYPTED_FOLDER}/${key.id.hex}")
                File(pool, ImagesCommand.LISTS).mkdirs()
                for ((backupId, pictures) in backups) {
                    val images = pictures.map(::sha256)
                    pictures.forEach { bytes ->
                        val image = sha256(bytes)
                        files[image] = File(pool, key.name(image) + ".bin").apply { writeBytes(key.seal(image, bytes)) }
                    }
                    val list = "{\"protocolVersion\":2,\"backupId\":\"$backupId\",\"imageKeyId\":\"${key.id.hex}\"," +
                        "\"images\":[${images.sorted().joinToString(",") { "\"$it\"" }}]}"
                    File(pool, "${ImagesCommand.LISTS}/$backupId.bin").writeBytes(key.sealList(backupId, list.toByteArray()))
                }
            }
        }
        return files
    }

    private fun assertWritten(vararg pictures: ByteArray) {
        assertEquals(pictures.map { "${sha256(it)}.webp" }.toSortedSet(), target.list()!!.toSortedSet())
        pictures.forEach { assertArrayEquals(it, File(target, "${sha256(it)}.webp").readBytes()) }
    }

    @Test
    fun every_listed_picture_is_decrypted_once_under_its_hash() {
        upload(mapOf(BACKUP_1 to listOf(first, second), BACKUP_2 to listOf(second, third)))
        assertEquals(0, run(TestBackups.KEY_PASSPHRASE, "images", folder.parentFile.path, "--out", target.path))
        assertWritten(first, second, third)
        assertTrue(output.contains("Decrypted 3 picture(s)"))
    }

    @Test
    fun backup_limits_it_to_that_backups_pictures() {
        upload(mapOf(BACKUP_1 to listOf(first, second), BACKUP_2 to listOf(third)))
        assertEquals(0, run(TestBackups.KEY_RECOVERY, "images", folder.path, "--out", target.path, "--backup", BACKUP_2,
            "--recovery-key"))
        assertWritten(third)
        out.reset()
        assertEquals(2, run(TestBackups.KEY_PASSPHRASE, "images", folder.path, "--out", "$target-2", "--backup",
            "00000000-0000-4000-8000-000000000000"))
        assertEquals(2, run(TestBackups.KEY_PASSPHRASE, "images", folder.path, "--out", "$target-3", "--backup", "latest"))
    }

    @Test
    fun missing_and_damaged_pictures_are_reported_and_the_rest_still_written() {
        val files = upload(mapOf(BACKUP_1 to listOf(first, second, third)))
        files.getValue(sha256(second)).delete()
        val damaged = files.getValue(sha256(third))
        damaged.writeBytes(damaged.readBytes().also { it[0] = (it[0].toInt() xor 1).toByte() })
        assertEquals(4, run(TestBackups.KEY_PASSPHRASE, "images", folder.path, "--out", target.path))
        assertWritten(first)
        assertTrue(output.contains("1 picture(s) named in a picture list are not in the folder"))
        assertTrue(output.contains("Could not open the picture $damaged"))
    }

    @Test
    fun a_wrong_passphrase_writes_nothing() {
        upload(mapOf(BACKUP_1 to listOf(first)))
        assertEquals(3, run("Another key file pass!", "images", folder.path, "--out", target.path))
        assertFalse(target.exists())
    }

    @Test
    fun the_output_folder_must_be_empty_unless_forced() {
        upload(mapOf(BACKUP_1 to listOf(first)))
        target.mkdirs()
        val stale = File(target, "${sha256(first)}.webp").apply { writeText("stale") }
        assertEquals(2, run(TestBackups.KEY_PASSPHRASE, "images", folder.path, "--out", target.path))
        assertEquals("stale", stale.readText())
        assertEquals(0, run(TestBackups.KEY_PASSPHRASE, "images", folder.path, "--out", target.path, "--force"))
        assertWritten(first)
        assertEquals(2, run(TestBackups.KEY_PASSPHRASE, "images", folder.path))
    }

    @Test
    fun unencrypted_pictures_need_no_secret() {
        folder.mkdirs()
        File(folder, KeyFile.FILE_NAME).writeBytes(TestBackups.resource("keyfile-v1/valnook-key.json"))
        File(folder, "${ImagesCommand.PLAIN_FOLDER}/${sha256(first)}.webp").apply { parentFile.mkdirs() }.writeBytes(first)
        assertEquals(0, run(null, "images", folder.path, "--out", target.path))
        assertTrue(output.contains("no encrypted pictures"))
        assertTrue(output.contains("need no decryption"))
        assertFalse(target.exists())
    }

    private companion object {
        const val BACKUP_1 = "6f1c2b9e-3d4a-4f5b-8c7d-1e2f3a4b5c6d"
        const val BACKUP_2 = "0a9b8c7d-6e5f-4a3b-9c2d-1e0f9a8b7c6d"
    }
}
