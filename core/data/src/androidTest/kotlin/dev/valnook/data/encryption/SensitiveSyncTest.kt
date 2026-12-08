package dev.valnook.data.encryption

import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.valnook.crypto.Passphrase
import dev.valnook.crypto.WalletCopy
import dev.valnook.crypto.WalletKeyPair
import dev.valnook.data.ai.MemoryAiKeyStore
import dev.valnook.data.portability.SecureEntries
import dev.valnook.data.portability.StagedRestore
import dev.valnook.data.repository.LocalWalletPrivateRepository
import dev.valnook.data.repository.RoomWallet
import dev.valnook.domain.cloud.BackupAttemptState
import dev.valnook.domain.cloud.CLOUD_BACKUP_RETENTION_COUNT
import dev.valnook.domain.encryption.EncryptionError
import dev.valnook.domain.encryption.SensitiveSync
import dev.valnook.domain.repository.WalletPrivateContent
import dev.valnook.domain.repository.WalletPrivateException
import dev.valnook.domain.repository.WalletPrivateProblem
import java.io.File
import java.security.KeyStore
import java.time.Clock
import java.util.UUID
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith

/** What encrypted backups carry besides the data, as each device sets it. Synthetic cards and keys only. */
@RunWith(AndroidJUnit4::class)
internal class SensitiveSyncTest : EncryptionTestBase() {
    private val walletNames = mutableListOf<String>()
    private val back = WalletPrivateContent("TEST-ONLY-4000 0000 0000 0002", "TEST-EXP", "123", "4567",
        0xff1234abL, 0xffa1b2c3L, showNumberSpacing = false, holder = "TEST HOLDER")

    @After fun cleanWallets() {
        val keystore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        walletNames.forEach { name ->
            for (directory in listOf(name, "$name-copies", "$name-legacy")) {
                File(context.noBackupFilesDir, directory).deleteRecursively()
            }
            context.deleteSharedPreferences(name)
            keystore.deleteEntry("${context.packageName}.$name")
            keystore.deleteEntry("${context.packageName}.$name-legacy")
        }
    }

    /**
     * A device whose backups carry what its key store says. Card backs are saved through [vault]; backups read them
     * through [locked], where opening any card back needs the user, who is never asked here (no screen lock either).
     */
    private inner class Phone(aiKey: String? = "TEST-ONLY sk-sync") {
        private val name = "sync-wallet-${UUID.randomUUID()}".also { walletNames += it }
        val aiKeys = MemoryAiKeyStore(aiKey)
        lateinit var vault: LocalWalletPrivateRepository
        lateinit var locked: LocalWalletPrivateRepository
        val device = Device(secure = { device ->
            vault = wallet(device, userAuthentication = false)
            locked = wallet(device, userAuthentication = true)
            SensitiveBackupSource(device.keys, locked, aiKeys)
        })

        private fun wallet(device: Device, userAuthentication: Boolean) = LocalWalletPrivateRepository(context,
            device.db, directoryName = name, preferencesName = name, copyKeys = device.keys,
            copiesDirectoryName = "$name-copies", legacyDirectoryName = "$name-legacy",
            userAuthentication = userAuthentication, screenLockSet = { !userAuthentication })

        /** A card with a card back, and so its passphrase copy while encryption is on. */
        suspend fun card(): Long = RoomWallet(device.db, Clock.systemUTC()).save(null, null, "Sync fixture", null, null)
            .also { vault.save(it, back) }
    }

    /** What backup [fileId] carries besides the data, read on [device] as a restore would. */
    private suspend fun carried(device: Device, fileId: String): SecureEntries? {
        val staged = preview(device, fileId, pass(first))
        try {
            return staged.secure
        } finally {
            device.engine.close(staged)
        }
    }

    /** Restores [staged] on [phone] as the app does: the commit, what the backup carried besides it, the cleanup. */
    private suspend fun commit(phone: Phone, staged: StagedRestore) {
        try {
            phone.device.engine.commitRestore(staged) {}
            SensitiveRestore(phone.vault, phone.aiKeys).afterCommit(staged)
            phone.vault.cleanup()
        } finally {
            phone.device.engine.close(staged)
        }
    }

    @Test fun nothing_extra_travels_until_switched_on_and_turning_encryption_off_turns_it_all_off() = runBlocking {
        val phone = Phone()
        val device = phone.device
        device.connect()
        expect(EncryptionError.STATE_CHANGED) { device.service.setSensitiveSync(SensitiveSync(cards = true)) }
        device.service.enable(first.toCharArray())
        val card = phone.card()
        assertEquals(SensitiveSync(), device.service.observeSensitiveSync().first())
        assertNull(carried(device, device.backUp()))

        device.service.setSensitiveSync(SensitiveSync(cards = true, cvv = true, aiKey = true))
        assertEquals(SensitiveSync(cards = true, cvv = true, aiKey = true), device.service.observeSensitiveSync().first())
        val carriedAll = carried(device, device.backUp())!!
        val copy = carriedAll.walletCopies.single()
        assertEquals(card, copy.cardId)
        assertTrue(copy.hasCvv)
        device.keys.root()!!.use { root ->
            assertEquals("TEST-ONLY sk-sync", carriedAll.aiKey!!.open(root).toString(Charsets.UTF_8))
        }

        device.service.disable(first.toCharArray())
        assertEquals(SensitiveSync(), device.service.observeSensitiveSync().first())
        expect(EncryptionError.STATE_CHANGED) { device.service.setSensitiveSync(SensitiveSync(aiKey = true)) }
        // On again with the same key: the switches start off, as on any device.
        device.service.reenable(pass(first))
        assertEquals(SensitiveSync(), device.keys.sensitiveSync)
        assertNull(carried(device, device.backUp()))
    }

    @Test fun six_scheduled_backups_on_the_newest_still_carries_the_cards_without_asking_the_user() = runBlocking {
        val phone = Phone(aiKey = null)
        val device = phone.device
        device.connect()
        device.service.enable(first.toCharArray())
        val card = phone.card()
        device.service.setSensitiveSync(SensitiveSync(cards = true, aiKey = true))
        // What backups read through: the card back itself is out of reach without the user.
        try {
            phone.locked.read(card)
            fail("read without the user")
        } catch (error: WalletPrivateException) {
            assertEquals(WalletPrivateProblem.NO_SCREEN_LOCK, error.problem)
        }

        device.cloud.setAutomatic(true)
        repeat(CLOUD_BACKUP_RETENTION_COUNT + 1) {
            val due = scheduler.latest!!
            device.cloud.executeScheduled(due.cycleId, due.data, due.connection, due.schedule)
            assertEquals(BackupAttemptState.SUCCEEDED, device.cloud.observeState().first().attemptState)
        }
        val kept = drive.files.filter { !it.trashed }
        assertEquals(CLOUD_BACKUP_RETENTION_COUNT, kept.size)

        val newest = carried(device, kept.last().id)!!
        // No AI key saved, so none carried; the copy goes without its CVVs, as they were not chosen.
        assertNull(newest.aiKey)
        val copy = newest.walletCopies.single()
        assertEquals(card, copy.cardId)
        assertFalse(copy.hasCvv)
        // The passphrase alone opens it, as on a new device.
        val file = remote()
        Passphrase.derive(first.toCharArray(), file.kdf).use { key ->
            WalletKeyPair.open(file, key).use { wallet ->
                assertNotNull(copy.open(wallet, WalletCopy.Section.DETAILS))
                assertNull(copy.open(wallet, WalletCopy.Section.CVV))
            }
        }
    }

    @Test fun a_new_device_takes_the_ai_key_and_recovers_card_backs_with_the_recovery_key_alone() = runBlocking {
        val old = Phone()
        old.device.connect()
        val key = old.device.service.enable(first.toCharArray())
        val card = old.card()
        old.device.service.setSensitiveSync(SensitiveSync(cards = true, aiKey = true))
        val fileId = old.device.backUp()

        // Handed the file, a device with encryption off gets the AI key but no card back to recover: it has no key
        // file to open the copies with.
        val handed = Phone(aiKey = null)
        val download = old.device.cloud.stageForRestore(fileId)
        val bytes = try {
            old.device.cloud.openStagedRestore(download.localId).use { it.readBytes() }
        } finally {
            old.device.cloud.releaseStagedRestore(download.localId)
        }
        commit(handed, handed.device.engine.prepareRestore(bytes.inputStream(), "synthetic.val_backup",
            recovery(key)) {})
        assertEquals("TEST-ONLY sk-sync", handed.aiKeys.read())
        assertFalse(handed.device.keys.enabled)
        assertTrue(handed.vault.lostBacks().isEmpty())

        // Restoring from OneDrive, a new device takes the folder's key over, and with it the copies.
        val phone = Phone(aiKey = "TEST-ONLY sk-new-device")
        phone.device.connect()
        val staged = preview(phone.device, fileId, recovery(key))
        commit(phone, staged)
        assertTrue(staged.aiKey!!.all { it == 0.toByte() })
        assertEquals("TEST-ONLY sk-sync", phone.aiKeys.read())
        assertTrue(phone.device.keys.enabled)
        // The switches are each device's own: a restore leaves this one's off.
        assertEquals(SensitiveSync(), phone.device.keys.sensitiveSync)
        assertEquals(listOf(card), phone.vault.lostBacks().map { it.cardId })
        val backs = WalletRecovery(phone.device.keys, phone.device.cloud, phone.vault)
        assertEquals(1, backs.open(recovery(key)).restore())
        assertTrue(phone.vault.lostBacks().isEmpty())
        // The CVVs were not chosen to travel.
        assertEquals(back.copy(cvv1 = "", cvv2 = "", revision = 1), phone.vault.read(card))
    }

    @Test fun a_backup_without_the_ai_key_leaves_this_devices_key_and_brings_the_cvvs_back() = runBlocking {
        val phone = Phone(aiKey = null)
        phone.device.connect()
        phone.device.service.enable(first.toCharArray())
        val card = phone.card()
        phone.device.service.setSensitiveSync(SensitiveSync(cards = true, cvv = true, aiKey = true))
        val fileId = phone.device.backUp()
        phone.aiKeys.write("TEST-ONLY sk-kept")

        commit(phone, preview(phone.device, fileId, pass(first)))
        assertEquals("TEST-ONLY sk-kept", phone.aiKeys.read())
        // The restore unlinked every card back; the one the backup carried is there to recover.
        val lost = phone.vault.lostBacks().single()
        assertEquals(card, lost.cardId)
        assertTrue(lost.copy!!.hasCvv)
        assertEquals(1, WalletRecovery(phone.device.keys, phone.device.cloud, phone.vault).open(pass(first)).restore())
        assertEquals(back.copy(revision = 1), phone.vault.read(card))
    }
}
