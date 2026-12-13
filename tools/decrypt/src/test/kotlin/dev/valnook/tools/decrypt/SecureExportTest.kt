package dev.valnook.tools.decrypt

import dev.valnook.crypto.AiKeyBlock
import dev.valnook.crypto.KdfParams
import dev.valnook.crypto.KeyFile
import dev.valnook.crypto.KeyId
import dev.valnook.crypto.Passphrase
import dev.valnook.crypto.QuoteKeysBlock
import dev.valnook.crypto.WalletCopy
import dev.valnook.crypto.WalletKeyPair
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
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

class SecureExportTest {
    @get:Rule val temp = TemporaryFolder()

    private val out = ByteArrayOutputStream()
    private val err = ByteArrayOutputStream()

    private fun run(secret: String?, vararg args: String): Int =
        Cli(PrintStream(out, true, "UTF-8"), PrintStream(err, true, "UTF-8"), { secret?.toCharArray() },
            BuildInfo("1.2.3", "unknown")).run(args.toList())

    private val output get() = out.toString("UTF-8")

    /** The plain fixture archive with a wallet table naming card 42 only. */
    private val plainEntries: Map<String, ByteArray> by lazy {
        TestBackups.entries(TestBackups.resource("v1/plain.zip")) +
            (Archive.WALLET_CARDS to "{\"id\":\"42\",\"name\":\"Test card\"}\n".toByteArray())
    }

    /** An encrypted backup with two card copies, one without CVVs, an AI key and price data keys, all synthetic. */
    private fun backupWithSecrets(copyKeyId: KeyId? = null): File {
        val keyFile = TestBackups.keyFile()
        val copies = listOf(
            WalletCopy.seal(keyFile.walletPublicKey, copyKeyId ?: keyFile.keyId, 42, 5, DETAILS.toByteArray(),
                "{\"cvv1\":\"123\",\"cvv2\":\"\"}".toByteArray()),
            WalletCopy.seal(keyFile.walletPublicKey, keyFile.keyId, 43, 1, DETAILS.toByteArray(), null),
        )
        val aiKey = TestBackups.root().use { AiKeyBlock.seal(it, keyFile.keyId, AI_KEY.toByteArray()) }
        val quoteKeys = TestBackups.root().use { QuoteKeysBlock.seal(it, keyFile.keyId, QUOTE_KEYS.toByteArray()) }
        val entries = plainEntries + mapOf(
            Archive.WALLET_COPIES to WalletCopy.encodeList(copies),
            Archive.AI_KEY to aiKey.encode(),
            Archive.WALLET_KEY_FILE to keyFile.encode(),
            Archive.QUOTE_KEYS to quoteKeys.encode(),
        )
        return File(temp.root, "secrets.val_backup").apply { writeBytes(TestBackups.encrypted(TestBackups.zip(entries))) }
    }

    /**
     * The key file fixture after its passphrase was changed to [NEW_PASSPHRASE], as OneDrive's download unpacks it.
     * Returns the folder that holds Valnook_backup.
     */
    private fun changedKeyDownload(): File {
        val base = TestBackups.keyFile()
        val kdf = KdfParams(KdfParams.MIN_MEMORY_KIB, 1, 1, ByteArray(KdfParams.SALT_SIZE) { 0x22 })
        val changed = TestBackups.root().use { root ->
            Passphrase.derive(TestBackups.KEY_PASSPHRASE.toCharArray(), base.kdf).use { old ->
                WalletKeyPair.open(base, old).use { wallet ->
                    Passphrase.derive(NEW_PASSPHRASE.toCharArray(), kdf).use { base.withPassphrase(it, kdf, root, wallet) }
                }
            }
        }
        val folder = File(temp.root, "OneDrive/${Inputs.BACKUP_FOLDER}").apply { mkdirs() }
        File(folder, KeyFile.FILE_NAME).writeBytes(changed.encode())
        return folder.parentFile
    }

    @Test
    fun a_key_file_lets_the_new_passphrase_open_an_older_backup_and_its_cards() {
        val backup = backupWithSecrets()
        val download = changedKeyDownload()
        assertEquals(3, run(NEW_PASSPHRASE, "backup", backup.path))
        assertEquals(3, run(TestBackups.KEY_PASSPHRASE, "backup", backup.path, "--key-file", download.path))

        val folder = File(temp.root, "secure")
        assertEquals(0, run(NEW_PASSPHRASE, "backup", backup.path, "--key-file", download.path, "--secure", folder.path))
        val cards = Json.parseToJsonElement(File(folder, SecureExport.CARDS_FILE).readText()).jsonArray
        assertEquals(2, cards.size)
        assertEquals(JsonPrimitive("1234 5678 9012 3456"), cards[0].jsonObject["number"])
        assertEquals(JsonPrimitive("123"), cards[0].jsonObject["cvv1"])
        assertEquals(AI_KEY, File(folder, SecureExport.AI_KEY_FILE).readText())
        val restored = TestBackups.entries(File(temp.root, "secrets-decrypted.val_backup").readBytes())
        assertEquals(plainEntries.keys.toList(), restored.keys.toList())
    }

    @Test
    fun secure_saves_the_cards_and_the_ai_key_and_the_backup_leaves_them_out() {
        val backup = backupWithSecrets()
        val folder = File(temp.root, "secure")
        assertEquals(0, run(TestBackups.KEY_PASSPHRASE, "backup", backup.path, "--secure", folder.path))

        val cards = Json.parseToJsonElement(File(folder, SecureExport.CARDS_FILE).readText()).jsonArray
        assertEquals(2, cards.size)
        val first = cards[0].jsonObject
        assertEquals(JsonPrimitive(42), first["cardId"])
        assertEquals(JsonPrimitive("Test card"), first["name"])
        assertEquals(JsonPrimitive("1234 5678 9012 3456"), first["number"])
        assertEquals(JsonPrimitive("123"), first["cvv1"])
        assertEquals(JsonPrimitive(""), first["cvv2"])
        assertEquals(JsonPrimitive(4278190080), first["backColor"])
        assertEquals(JsonPrimitive(5), first["revision"])
        val second = cards[1].jsonObject
        assertEquals(JsonNull, second["name"])
        assertEquals(JsonNull, second["cvv1"])
        assertEquals(AI_KEY, File(folder, SecureExport.AI_KEY_FILE).readText())
        assertEquals(QUOTE_KEYS, File(folder, SecureExport.QUOTE_KEYS_FILE).readText())

        val restored = TestBackups.entries(File(temp.root, "secrets-decrypted.val_backup").readBytes())
        assertEquals(plainEntries.keys.toList(), restored.keys.toList())
        plainEntries.forEach { (name, bytes) -> assertArrayEquals(name, bytes, restored.getValue(name)) }
        assertTrue(output.contains("2 card(s)"))
        assertTrue(output.contains(SecureExport.QUOTE_KEYS_FILE))
        assertTrue(output.contains("not encrypted"))
    }

    @Test
    fun the_recovery_key_saves_the_same() {
        val backup = backupWithSecrets()
        assertEquals(0, run(TestBackups.KEY_PASSPHRASE, "backup", backup.path, "--secure", "${temp.root}/a",
            "--out", "${temp.root}/a.val_backup"))
        assertEquals(0, run(TestBackups.KEY_RECOVERY, "backup", backup.path, "--recovery-key", "--secure", "${temp.root}/b",
            "--out", "${temp.root}/b.val_backup"))
        for (name in listOf(SecureExport.CARDS_FILE, SecureExport.AI_KEY_FILE, SecureExport.QUOTE_KEYS_FILE)) {
            assertEquals(File("${temp.root}/a", name).readText(), File("${temp.root}/b", name).readText())
        }
    }

    @Test
    fun secure_needs_a_new_or_empty_folder() {
        val backup = backupWithSecrets()
        val folder = temp.newFolder("used").apply { File(this, "keep.txt").writeText("keep") }
        assertEquals(2, run(TestBackups.KEY_PASSPHRASE, "backup", backup.path, "--secure", folder.path))
        assertEquals(listOf("keep.txt"), folder.list()!!.toList())
        assertFalse(File(temp.root, "secrets-decrypted.val_backup").exists())
    }

    @Test
    fun a_backup_without_secrets_writes_no_secure_folder() {
        val backup = TestBackups.copy("v1/backup.val_backup", temp.root)
        val folder = File(temp.root, "secure")
        assertEquals(0, run(" Fixture pass, v1! ", "backup", backup.path, "--secure", folder.path))
        assertTrue(output.contains("holds no card details"))
        assertFalse(folder.exists())
    }

    @Test
    fun a_copy_of_another_key_is_damage_and_nothing_is_written() {
        val backup = backupWithSecrets(copyKeyId = KeyId.generate())
        val folder = File(temp.root, "secure")
        assertEquals(4, run(TestBackups.KEY_PASSPHRASE, "backup", backup.path, "--secure", folder.path))
        assertFalse(folder.exists())
        assertEquals(listOf("secrets.val_backup"), temp.root.list()!!.toList())
    }

    private companion object {
        const val DETAILS = "{\"number\":\"1234 5678 9012 3456\",\"expiry\":\"12/30\",\"holder\":\"TEST HOLDER\"," +
            "\"backColor\":4278190080,\"edgeColor\":4294967295,\"showNumberSpacing\":true}"
        const val AI_KEY = "TEST-ONLY sk-tool-secure-export"
        const val QUOTE_KEYS = "EODHD=TEST-ONLY-eodhd-tool\nFINNHUB=TEST-ONLY-finnhub-tool\n"
        const val NEW_PASSPHRASE = "Changed synthetic pass"
    }
}
