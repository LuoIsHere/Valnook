package dev.valnook.data

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.valnook.crypto.BackupContainer
import dev.valnook.crypto.ContainerKind
import dev.valnook.crypto.KdfParams
import dev.valnook.crypto.KeyFile
import dev.valnook.crypto.KeyId
import dev.valnook.crypto.Passphrase
import dev.valnook.crypto.RecoveryKey
import dev.valnook.crypto.RootKey
import dev.valnook.crypto.WalletCopy
import dev.valnook.crypto.WalletKeyPair
import dev.valnook.data.database.DATABASE_SCHEMA_VERSION
import dev.valnook.data.database.ValnookDatabase
import dev.valnook.data.encryption.BackupKeyStore
import dev.valnook.data.encryption.CachedKeyFile
import dev.valnook.data.portability.AppBuildInfo
import dev.valnook.data.portability.RoomPortabilityEngine
import dev.valnook.data.repository.RoomOverview
import dev.valnook.data.transaction.RoomFinancialCommands
import dev.valnook.domain.encryption.BackupUnlock
import dev.valnook.domain.portability.PortabilityErrorCode
import dev.valnook.domain.portability.PortabilityException
import dev.valnook.domain.repository.SaveAccount
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.MessageDigest
import java.time.Clock
import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Local backup files when backup encryption is on: written encrypted, opened with the right key only. */
@RunWith(AndroidJUnit4::class)
class EncryptedBackupTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val clock = Clock.systemUTC()
    private val databases = mutableListOf<ValnookDatabase>()
    private val storeNames = mutableListOf<String>()

    private val kdf = KdfParams(KdfParams.MIN_MEMORY_KIB, 1, 1, ByteArray(16) { 7 })
    private val passphrase = "Synthetic test pass, 1"
    private val recovery = RecoveryKey.generate()
    private val root = RootKey.generate()
    private val keyId = KeyId.generate()

    @After fun clean() {
        databases.forEach { it.close() }
        storeNames.forEach { name ->
            BackupKeyStore.create(context, name, name).clear()
            File(context.noBackupFilesDir, name).deleteRecursively()
            context.deleteSharedPreferences(name)
        }
        context.cacheDir.resolve("valnook-portability").deleteRecursively()
    }

    private fun store(on: Boolean): BackupKeyStore {
        val name = "backup-key-test-${UUID.randomUUID()}"
        storeNames += name
        val store = BackupKeyStore.create(context, name, name)
        if (on) {
            val file = Passphrase.derive(passphrase.toCharArray(), kdf).use {
                KeyFile.create(root, keyId, kdf, it, recovery, WalletKeyPair.generate())
            }
            store.turnOn(root, keyId, CachedKeyFile(file.encode(), null, uploaded = false), 1L)
        }
        return store
    }

    private fun database() = ValnookDatabase.inMemory(context).also { databases += it }

    private fun engine(db: ValnookDatabase, keys: BackupKeyStore?) = RoomPortabilityEngine(context, db, clock,
        AppBuildInfo("valnook", "0.0.20", 20, "20261204.1", "encryption-test", DATABASE_SCHEMA_VERSION), keys = keys)

    private suspend fun backupOf(keys: BackupKeyStore?): ByteArray {
        val source = database()
        RoomFinancialCommands(source, clock).execute(SaveAccount(UUID.randomUUID().toString(), null, null,
            "Synthetic bank", "", emptyList()))
        return ByteArrayOutputStream().also { engine(source, keys).createBackup(UUID.randomUUID().toString(), it) {} }
            .toByteArray()
    }

    private suspend fun restore(bytes: ByteArray, keys: BackupKeyStore?, unlock: BackupUnlock? = null): ValnookDatabase {
        val target = database()
        val engine = engine(target, keys)
        val staged = engine.prepareRestore(ByteArrayInputStream(bytes), "encrypted.val_backup", unlock) {}
        try {
            val preview = engine.preview(staged)
            assertTrue(preview.encrypted)
            assertEquals(keyId.hex, preview.keyId)
            assertFalse("UNENCRYPTED_ARCHIVE" in preview.warnings)
            engine.commitRestore(staged) {}
        } finally {
            engine.close(staged)
        }
        return target
    }

    private suspend fun expectError(code: PortabilityErrorCode, block: suspend () -> Unit) {
        try {
            block()
            throw AssertionError("no $code")
        } catch (error: PortabilityException) {
            assertEquals(code, error.errorCode)
        }
    }

    private fun accounts(db: ValnookDatabase) = runBlocking { RoomOverview(db).snapshot().accounts.map { it.name } }

    @Test fun encrypted_round_trip_with_this_devices_key_needs_no_secret() = runBlocking {
        val keys = store(on = true)
        val bytes = backupOf(keys)
        assertEquals(ContainerKind.ENCRYPTED, BackupContainer.sniff(bytes.copyOf(8)))
        assertTrue("Synthetic bank" in accounts(restore(bytes, keys)))
    }

    @Test fun another_device_needs_the_passphrase_or_recovery_key() = runBlocking {
        val bytes = backupOf(store(on = true))
        for (other in listOf(null, store(on = false))) {
            expectError(PortabilityErrorCode.SECRET_REQUIRED) { restore(bytes, other) }
            expectError(PortabilityErrorCode.WRONG_SECRET) {
                restore(bytes, other, BackupUnlock.Passphrase("Synthetic test pass, 2".toCharArray()))
            }
            expectError(PortabilityErrorCode.WRONG_SECRET) {
                restore(bytes, other, BackupUnlock.RecoveryKey("not a recovery key".toCharArray()))
            }
        }
        val typed = passphrase.toCharArray()
        assertTrue("Synthetic bank" in accounts(restore(bytes, null, BackupUnlock.Passphrase(typed))))
        assertTrue("the typed passphrase is cleared", typed.all { it == '\u0000' })
        val lowerCase = recovery.formatted().lowercase().replace("-", " ").toCharArray()
        assertTrue("Synthetic bank" in accounts(restore(bytes, store(on = false), BackupUnlock.RecoveryKey(lowerCase))))
    }

    @Test fun one_changed_byte_is_rejected() = runBlocking {
        val keys = store(on = true)
        val bytes = backupOf(keys)
        fun flip(index: Int) = bytes.copyOf().also { it[index] = (it[index].toInt() xor 1).toByte() }
        for (index in listOf(bytes.size / 2, bytes.size - 1)) {
            expectError(PortabilityErrorCode.INVALID_ARCHIVE) { restore(flip(index), keys) }
        }
        // In the header JSON: unreadable as a header, or caught by the check that covers every header byte.
        try {
            restore(flip(20), keys)
            throw AssertionError("decrypted")
        } catch (error: PortabilityException) {
            assertTrue(error.errorCode in setOf(PortabilityErrorCode.INVALID_ARCHIVE, PortabilityErrorCode.INCOMPATIBLE_VERSION))
        }
    }

    @Test fun no_export_in_the_clear_when_the_key_is_unavailable() = runBlocking {
        val keys = store(on = true)
        java.security.KeyStore.getInstance("AndroidKeyStore").apply {
            load(null); deleteEntry("${context.packageName}.${storeNames.last()}")
        }
        val source = database()
        val output = ByteArrayOutputStream()
        expectError(PortabilityErrorCode.ENCRYPTION_KEY_UNAVAILABLE) {
            engine(source, BackupKeyStore.create(context, storeNames.last(), storeNames.last()))
                .createBackup(UUID.randomUUID().toString(), output) {}
        }
        assertEquals(0, output.size())
        assertTrue(keys.enabled)
    }

    @Test fun backups_stay_plain_zip_while_encryption_is_off() = runBlocking {
        val bytes = backupOf(store(on = false))
        assertEquals(ContainerKind.PLAIN_ZIP, BackupContainer.sniff(bytes.copyOf(8)))
        val target = database()
        val engine = engine(target, null)
        val staged = engine.prepareRestore(ByteArrayInputStream(bytes), "plain.val_backup") {}
        try {
            val preview = engine.preview(staged)
            assertFalse(preview.encrypted)
            assertTrue("UNENCRYPTED_ARCHIVE" in preview.warnings)
        } finally {
            engine.close(staged)
        }
    }

    /** The fixed fixture of the format, opened with this device's Tink build. */
    @Test fun the_fixture_opens_on_the_device() {
        val assets = InstrumentationRegistry.getInstrumentation().context.assets
        val encrypted = assets.open("v1/backup.val_backup").use { it.readBytes() }
        val secrets = JSONObject(assets.open("v1/fixture.json").use { it.readBytes() }.toString(Charsets.UTF_8))
        fun sha256(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes)
            .joinToString("") { "%02x".format(it) }
        val header = BackupContainer.readHeader(ByteArrayInputStream(encrypted))
        val byPassphrase = BackupContainer.unlockWithPassphrase(header, secrets.getString("passphrase").toCharArray())
        val byRecovery = BackupContainer.unlockWithRecoveryKey(header, RecoveryKey.parse(secrets.getString("recoveryKey"))!!)
        assertArrayEquals(byPassphrase.copyBytes(), byRecovery.copyBytes())
        val plain = ByteArrayOutputStream().also { BackupContainer.decrypt(ByteArrayInputStream(encrypted), it, byPassphrase) }
        assertEquals(secrets.getString("plainSha256"), sha256(plain.toByteArray()))
    }

    /**
     * The fixed key file fixture, checked with this device's Tink build: its signature, and the root key and the card
     * key pair it locks, opened with its passphrase and with its recovery key.
     */
    @Test fun the_key_file_fixture_checks_out_on_the_device() {
        val assets = InstrumentationRegistry.getInstrumentation().context.assets
        val bytes = assets.open("keyfile-v1/${KeyFile.FILE_NAME}").use { it.readBytes() }
        val secrets = JSONObject(assets.open("keyfile-v1/fixture.json").use { it.readBytes() }.toString(Charsets.UTF_8))
        val file = KeyFile.parse(bytes)
        assertEquals(secrets.getString("keyId"), file.keyId.hex)
        val expected = secrets.getString("rootKeyHex")
        fun RootKey.hex() = copyBytes().joinToString("") { "%02x".format(it) }
        RootKey.fromBytes(expected.chunked(2).map { it.toInt(16).toByte() }.toByteArray()).use {
            assertTrue(file.verify(it))
        }
        Passphrase.derive(secrets.getString("passphrase").toCharArray(), file.kdf).use { key ->
            file.openRoot(key).use { assertEquals(expected, it.hex()) }
            WalletKeyPair.open(file, key).close()
        }
        RecoveryKey.parse(secrets.getString("recoveryKey"))!!.use { key ->
            file.openRoot(key).use { assertEquals(expected, it.hex()) }
            WalletKeyPair.open(file, key).close()
        }
    }

    /** The fixed encrypted picture fixture, opened with this device's Tink build (AES-SIV and the image key lock). */
    @Test fun the_picture_fixture_opens_on_the_device() {
        val assets = InstrumentationRegistry.getInstrumentation().context.assets
        fun read(name: String) = assets.open("image-v1/$name").use { it.readBytes() }
        val secrets = JSONObject(read("fixture.json").toString(Charsets.UTF_8))
        val file = KeyFile.parse(read(KeyFile.FILE_NAME))
        val image = secrets.getString("image")
        val plain = read("picture.bin")
        val rootBytes = secrets.getString("rootKeyHex").chunked(2).map { it.toInt(16).toByte() }.toByteArray()
        RootKey.fromBytes(rootBytes).use { root ->
            assertTrue(file.verify(root))
            file.openImageKey(root, file.currentImageKeyId!!)!!.use { key ->
                assertEquals(secrets.getString("name"), key.name(image))
                assertArrayEquals(plain, key.open(image, read("picture.sealed")))
                assertArrayEquals(read("picture.sealed"), key.seal(image, plain))
                assertArrayEquals(read("list.json"), key.openList(secrets.getString("backupId"), read("list.sealed")))
            }
        }
    }

    /**
     * The fixed passphrase copies of a card back, opened with this device's Tink build (HPKE) through the key file
     * fixture's passphrase; a copy sealed here opens too.
     */
    @Test fun the_wallet_copy_fixture_opens_on_the_device() {
        val assets = InstrumentationRegistry.getInstrumentation().context.assets
        fun read(name: String) = assets.open(name).use { it.readBytes() }
        val keys = JSONObject(read("keyfile-v1/fixture.json").toString(Charsets.UTF_8))
        val secrets = JSONObject(read("wallet-copy-v1/fixture.json").toString(Charsets.UTF_8))
        val file = KeyFile.parse(read("keyfile-v1/${KeyFile.FILE_NAME}"))
        val full = WalletCopy.parse(read("wallet-copy-v1/copy.bin"))
        val bare = WalletCopy.parse(read("wallet-copy-v1/copy-without-cvv.bin"))
        Passphrase.derive(keys.getString("passphrase").toCharArray(), file.kdf).use { key ->
            WalletKeyPair.open(file, key).use { wallet ->
                fun WalletCopy.text(section: WalletCopy.Section) = open(wallet, section)?.toString(Charsets.UTF_8)
                assertEquals(file.keyId, full.keyId)
                assertEquals(secrets.getLong("cardId"), full.cardId)
                assertEquals(secrets.getLong("revision"), full.revision)
                assertEquals(secrets.getString("details"), full.text(WalletCopy.Section.DETAILS))
                assertEquals(secrets.getString("cvv"), full.text(WalletCopy.Section.CVV))
                assertEquals(secrets.getString("details"), bare.text(WalletCopy.Section.DETAILS))
                assertEquals(null, bare.text(WalletCopy.Section.CVV))
                val sealed = WalletCopy.seal(file.walletPublicKey, file.keyId, 1, 1, "TEST-ONLY".toByteArray(), null)
                assertEquals("TEST-ONLY", WalletCopy.parse(sealed.encode()).text(WalletCopy.Section.DETAILS))
            }
        }
    }
}
