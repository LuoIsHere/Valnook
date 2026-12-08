package dev.valnook.data.encryption

import dev.valnook.data.testBuild
import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import dev.valnook.crypto.KdfParams
import dev.valnook.crypto.KeyId
import dev.valnook.crypto.KeyFile
import dev.valnook.crypto.KeyFileStatus
import dev.valnook.crypto.Passphrase
import dev.valnook.crypto.RecoveryKey
import dev.valnook.crypto.RootKey
import dev.valnook.crypto.WalletKeyPair
import dev.valnook.data.cloud.RemoteKeyFileBlob
import dev.valnook.data.portability.StagedRestore
import java.security.KeyStore
import dev.valnook.data.cloud.CloudBackupCoordinator
import dev.valnook.data.cloud.FakeDrive
import dev.valnook.data.cloud.FakeScheduler
import dev.valnook.data.cloud.MutableNetwork
import dev.valnook.data.cloud.MutableNetworkClock
import dev.valnook.data.database.ValnookDatabase
import dev.valnook.data.portability.RoomPortabilityEngine
import dev.valnook.data.portability.SecureBackupSource
import dev.valnook.domain.cloud.BackupAttemptState
import dev.valnook.domain.cloud.BackupPauseReason
import dev.valnook.domain.cloud.CloudAccessProvider
import dev.valnook.domain.cloud.CloudAccessResult
import dev.valnook.domain.cloud.CloudAuthorizationGrant
import dev.valnook.domain.encryption.BackupEncryptionState
import dev.valnook.domain.encryption.BackupUnlock
import dev.valnook.domain.encryption.EncryptionError
import dev.valnook.domain.encryption.EncryptionException
import dev.valnook.domain.encryption.EncryptionProblem
import dev.valnook.domain.encryption.EncryptionSetupMode
import dev.valnook.domain.encryption.NewRecoveryKey
import dev.valnook.domain.portability.PortabilityErrorCode
import dev.valnook.domain.portability.PortabilityException
import java.io.File
import java.security.SecureRandom
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import dev.valnook.data.repository.EncryptedPrivateRecords
import dev.valnook.data.repository.PrivateRecords

/**
 * Simulated devices sharing a fake OneDrive, each with its own database, key store, cloud backups and encryption
 * service. Made-up passphrases and cheap key derivation only.
 */
internal abstract class EncryptionTestBase {
    protected val context = ApplicationProvider.getApplicationContext<Context>()
    protected var drive = FakeDrive()
    protected val scheduler = FakeScheduler()
    protected val network = MutableNetwork(true)
    protected val networkClock = MutableNetworkClock(Instant.parse("2026-10-03T06:00:00Z").toEpochMilli())
    protected val clock = Clock.fixed(Instant.parse("2026-10-03T06:00:00Z"), ZoneOffset.UTC)
    protected val build = testBuild()
    protected val databases = mutableListOf<ValnookDatabase>()
    protected val keyNames = mutableListOf<String>()

    protected val first = "Synthetic pass one 1"
    protected val second = "Synthetic pass two 2"
    protected val third = "Synthetic pass three 3"

    @After fun clean() {
        databases.forEach { it.close() }
        keyNames.forEach { name ->
            BackupKeyStore.create(context, name, name).clear()
            File(context.noBackupFilesDir, name).deleteRecursively()
            context.deleteSharedPreferences(name)
        }
    }

    /**
     * One device: its database, key store, cloud backups and encryption service. [restarted] is the same storage.
     * [secure] gives what its encrypted backups carry besides the data; none by default.
     */
    protected inner class Device(
        val db: ValnookDatabase = Room.inMemoryDatabaseBuilder(context, ValnookDatabase::class.java)
            .addCallback(ValnookDatabase.seed).build().also { databases += it },
        val keyName: String = "service-key-test-${UUID.randomUUID()}".also { keyNames += it },
        secure: (Device) -> SecureBackupSource? = { null },
    ) {
        /** Fails key store reads or writes on demand, like a busy or broken keystore. */
        val records = FlakyRecords(EncryptedPrivateRecords(File(context.noBackupFilesDir, keyName),
            "${context.packageName}.$keyName", { BackupKeyStore.isRecordName(it) }))
        val keys = BackupKeyStore(context, File(context.noBackupFilesDir, keyName), records, keyName)
        val engine = RoomPortabilityEngine(context, db, clock, build, keys = keys, secureSource = secure(this))
        val cloud = CloudBackupCoordinator(context, db, engine,
            CloudAccessProvider { CloudAccessResult.Granted("synthetic-access-token") }, drive, scheduler,
            networkClock, network, keys = keys)
        val service = RoomBackupEncryptionService(keys, cloud, Clock.systemUTC()) {
            KdfParams(KdfParams.MIN_MEMORY_KIB, 1, 1, ByteArray(16).also(SecureRandom()::nextBytes))
        }

        fun restarted() = Device(db, keyName)
        suspend fun connect() = cloud.connect(CloudAuthorizationGrant("synthetic-access-token"))
        suspend fun state() = service.observeState().first()
        suspend fun pause() = cloud.observeState().first().pauseReason

        /** Backs up and returns the new backup's id. */
        suspend fun backUp(): String {
            cloud.manualBackup()
            assertEquals(BackupAttemptState.SUCCEEDED, cloud.observeState().first().attemptState)
            return drive.files.last().id
        }
    }

    protected fun pass(text: String) = BackupUnlock.Passphrase(text.toCharArray())
    protected fun recovery(key: NewRecoveryKey) = BackupUnlock.RecoveryKey(key.text.toCharArray())
    protected fun remote() = KeyFile.parse(drive.keyFile!!.bytes)

    /** Whether a device that holds no key opens backup [fileId] from OneDrive with [unlock]. */
    protected suspend fun opens(fileId: String, unlock: BackupUnlock): Boolean {
        val reader = Device()
        reader.connect()
        val download = reader.cloud.stageForRestore(fileId)
        try {
            val staged = reader.cloud.openStagedRestore(download.localId).use {
                reader.engine.prepareRestore(it, download.fileName, unlock, download.keyFile) {}
            }
            reader.engine.close(staged)
            return true
        } catch (error: PortabilityException) {
            if (error.errorCode == PortabilityErrorCode.WRONG_SECRET) return false
            throw error
        } finally {
            reader.cloud.releaseStagedRestore(download.localId)
        }
    }

    protected suspend fun expect(error: EncryptionError, block: suspend () -> Unit) {
        try {
            block()
            fail("no $error")
        } catch (thrown: EncryptionException) {
            assertEquals(error, thrown.error)
        }
    }

    protected class Killed : RuntimeException("synthetic kill")

    /** Runs [block] with the process "killed" right after step [point] is saved. */
    protected suspend fun killedAfter(device: Device, point: String, block: suspend () -> Unit) {
        device.service.afterStep = { if (it == point) throw Killed() }
        try {
            block()
        } catch (_: Killed) {
        }
        device.service.afterStep = {}
    }

    /** Previews backup [fileId] from OneDrive on [device] with [unlock]; the caller commits or closes it. */
    protected suspend fun preview(device: Device, fileId: String, unlock: BackupUnlock): StagedRestore {
        val download = device.cloud.stageForRestore(fileId)
        try {
            return device.cloud.openStagedRestore(download.localId).use {
                device.engine.prepareRestore(it, download.fileName, unlock, download.keyFile) {}
            }
        } finally {
            device.cloud.releaseStagedRestore(download.localId)
        }
    }

    protected suspend fun expectRestore(error: PortabilityErrorCode, block: suspend () -> Unit) {
        try {
            block()
            fail("no $error")
        } catch (thrown: PortabilityException) {
            assertEquals(error, thrown.errorCode)
        }
    }

    /** A new root key and its key file, locked with [passphrase]; the caller closes the key. */
    protected fun newKey(passphrase: String): Pair<RootKey, KeyFile> {
        val kdf = KdfParams(KdfParams.MIN_MEMORY_KIB, 1, 1, ByteArray(16).also(SecureRandom()::nextBytes))
        val root = RootKey.generate()
        RecoveryKey.generate().use { recovery ->
            WalletKeyPair.generate().use { wallet ->
                val file = Passphrase.derive(passphrase.toCharArray(), kdf).use {
                    KeyFile.create(root, KeyId.generate(), kdf, it, recovery, wallet)
                }
                return root to file
            }
        }
    }

    protected fun forgedDisabledFile(): ByteArray {
        val kdf = KdfParams(KdfParams.MIN_MEMORY_KIB, 1, 1, ByteArray(16).also(SecureRandom()::nextBytes))
        RootKey.generate().use { root ->
            RecoveryKey.generate().use { recovery ->
                WalletKeyPair.generate().use { wallet ->
                    val file = Passphrase.derive(third.toCharArray(), kdf).use {
                        KeyFile.create(root, KeyId.generate(), kdf, it, recovery, wallet)
                    }
                    return file.withStatus(KeyFileStatus.DISABLED, root).encode()
                }
            }
        }
    }
}

/**
 * [PrivateRecords] whose reads, writes or deletes throw [failReads], [failWrites] or [failDeletes] while set; reads of
 * [failOnly] only, writes of [failWritesOnly] only, deletes of [failDeletesOnly] only.
 */
internal class FlakyRecords(private val inner: PrivateRecords) : PrivateRecords {
    var failReads: Exception? = null
    var failOnly: String? = null
    var failWrites: Exception? = null
    var failWritesOnly: String? = null
    var failDeletes: Exception? = null
    var failDeletesOnly: String? = null
    override fun read(name: String): ByteArray? {
        failReads?.takeIf { failOnly == null || failOnly == name }?.let { throw it }
        return inner.read(name)
    }
    override fun write(name: String, bytes: ByteArray) {
        failWrites?.takeIf { failWritesOnly == null || failWritesOnly == name }?.let { bytes.fill(0); throw it }
        inner.write(name, bytes)
    }
    override fun names(): Set<String> = inner.names()
    override fun delete(name: String) {
        failDeletes?.takeIf { failDeletesOnly == null || failDeletesOnly == name }?.let { throw it }
        inner.delete(name)
    }
    override fun destroyKey() = inner.destroyKey()
    override fun keyLost(): Boolean = inner.keyLost()
}
