package dev.valnook.data.encryption

import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.valnook.crypto.Passphrase
import dev.valnook.crypto.WalletCopy
import dev.valnook.crypto.WalletKeyPair
import dev.valnook.data.ai.MemoryAiKeyStore
import dev.valnook.data.cloud.FakeDrive
import dev.valnook.data.database.QuoteLocalStateEntity
import dev.valnook.data.portability.SecureEntries
import dev.valnook.data.portability.StagedRestore
import dev.valnook.data.quote.MemoryQuoteKeyStore
import dev.valnook.data.quote.QuoteKeysText
import dev.valnook.data.repository.LocalWalletPrivateRepository
import dev.valnook.data.repository.RoomWallet
import dev.valnook.domain.cloud.BackupAttemptState
import dev.valnook.domain.cloud.CLOUD_BACKUP_RETENTION_COUNT
import dev.valnook.domain.encryption.CardBackState
import dev.valnook.domain.encryption.CardBackStatus
import dev.valnook.domain.encryption.BackupUnlock
import dev.valnook.domain.encryption.EncryptionError
import dev.valnook.domain.encryption.SensitiveSync
import dev.valnook.domain.quote.QuoteProviderId
import dev.valnook.domain.quote.QuoteProviderId.EODHD
import dev.valnook.domain.quote.QuoteProviderId.FINNHUB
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
    private inner class Phone(aiKey: String? = "TEST-ONLY sk-sync",
        savedQuoteKeys: Map<QuoteProviderId, String> = mapOf(EODHD to "TEST-ONLY-sync-e", FINNHUB to "TEST-ONLY-sync-f")) {
        private val name = "sync-wallet-${UUID.randomUUID()}".also { walletNames += it }
        val aiKeys = MemoryAiKeyStore(aiKey)
        val quoteKeys = MemoryQuoteKeyStore(savedQuoteKeys)
        lateinit var vault: LocalWalletPrivateRepository
        lateinit var locked: LocalWalletPrivateRepository
        val device = Device(secure = { device ->
            vault = wallet(device, userAuthentication = false)
            locked = wallet(device, userAuthentication = true)
            SensitiveBackupSource(device.keys, locked, aiKeys, quoteKeys)
        })

        private fun wallet(device: Device, userAuthentication: Boolean) = LocalWalletPrivateRepository(context,
            device.db, directoryName = name, preferencesName = name, copyKeys = device.keys,
            copiesDirectoryName = "$name-copies", legacyDirectoryName = "$name-legacy",
            userAuthentication = userAuthentication, screenLockSet = { !userAuthentication })

        /** A card with a card back, and so its passphrase copy while encryption is on. */
        suspend fun card(): Long = RoomWallet(device.db, Clock.systemUTC()).save(null, null, "Sync fixture", null, null)
            .also { vault.save(it, back) }

        /** The passphrase copy files kept here. */
        fun copyFiles(): List<File> = File(context.noBackupFilesDir, "$name-copies").listFiles().orEmpty().toList()

        fun recovery() = WalletRecovery(device.keys, device.cloud, vault)

        /** Backup [fileId] from OneDrive as a file the user saved, read through this phone's connection. */
        suspend fun file(fileId: String): ByteArray {
            val download = device.cloud.stageForRestore(fileId)
            try {
                return device.cloud.openStagedRestore(download.localId).use { it.readBytes() }
            } finally {
                device.cloud.releaseStagedRestore(download.localId)
            }
        }

        /** Restores [bytes] as a local file, opened with [unlock] unless this phone holds the key. */
        suspend fun restoreFile(bytes: ByteArray, unlock: BackupUnlock) =
            device.engine.prepareRestore(bytes.inputStream(), "synthetic.val_backup", unlock) {}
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
            SensitiveRestore(phone.vault, phone.aiKeys, phone.quoteKeys) { provider ->
                phone.device.db.quotes().forgetKeyCheck(provider.name) }.afterCommit(staged)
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

    @Test fun price_data_keys_travel_only_when_chosen_and_replace_this_devices_on_restore() = runBlocking {
        val old = Phone(aiKey = null)
        old.device.connect()
        val key = old.device.service.enable(first.toCharArray())
        // Saved, but not chosen: not carried.
        assertNull(carried(old.device, old.device.backUp()))
        old.device.service.setSensitiveSync(SensitiveSync(quoteKeys = true))
        assertEquals(SensitiveSync(quoteKeys = true), old.device.service.observeSensitiveSync().first())
        val fileId = old.device.backUp()
        val carriedKeys = carried(old.device, fileId)!!
        assertNull(carriedKeys.aiKey)
        assertTrue(carriedKeys.walletCopies.isEmpty())
        old.device.keys.root()!!.use { root ->
            assertEquals(mapOf(EODHD to "TEST-ONLY-sync-e", FINNHUB to "TEST-ONLY-sync-f"),
                QuoteKeysText.decode(carriedKeys.quoteKeys!!.open(root)))
        }

        // A device with a Finnhub key of its own, already checked, and a record of its last update.
        val phone = Phone(aiKey = null, savedQuoteKeys = mapOf(FINNHUB to "TEST-ONLY-own-f"))
        phone.device.connect()
        phone.device.db.quotes().saveLocalState(QuoteLocalStateEntity(auto_enabled = true, notice_dismissed = true,
            eodhd_key_verified = true, finnhub_key_verified = true, last_checked_day = 20_433, last_run_at_ms = 1))
        val staged = preview(phone.device, fileId, recovery(key))
        commit(phone, staged)
        assertTrue(staged.quoteKeys!!.all { it == 0.toByte() })
        assertEquals("TEST-ONLY-sync-e", phone.quoteKeys.read(EODHD))
        assertEquals("TEST-ONLY-sync-f", phone.quoteKeys.read(FINNHUB))
        // The keys count as unchecked and the update record goes; the device's own switch and notice stay.
        val state = phone.device.db.quotes().localState()!!
        assertEquals(QuoteLocalStateEntity(auto_enabled = true, notice_dismissed = true), state.copy(closes_zone = null))
        assertEquals(SensitiveSync(), phone.device.keys.sensitiveSync)

        // A backup carrying only one key, handed to a device with encryption off, leaves its other key alone.
        old.quoteKeys.clear(FINNHUB)
        val oneKey = old.file(old.device.backUp())
        val handed = Phone(aiKey = null, savedQuoteKeys = mapOf(FINNHUB to "TEST-ONLY-own-f"))
        commit(handed, handed.restoreFile(oneKey, recovery(key)))
        assertEquals("TEST-ONLY-sync-e", handed.quoteKeys.read(EODHD))
        assertEquals("TEST-ONLY-own-f", handed.quoteKeys.read(FINNHUB))

        // The same key again, as when restoring this device's own backup: what was checked stays checked. The key the
        // backup does not carry keeps its check too.
        handed.device.db.quotes().saveLocalState(QuoteLocalStateEntity(eodhd_key_verified = true, finnhub_key_verified = true))
        commit(handed, handed.restoreFile(oneKey, recovery(key)))
        assertTrue(handed.device.db.quotes().localState()!!.run { eodhd_key_verified && finnhub_key_verified })

        // Off with encryption, like every other switch.
        old.device.service.disable(first.toCharArray())
        assertEquals(SensitiveSync(), old.device.service.observeSensitiveSync().first())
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

        // Handed the file, a device with encryption off gets the AI key and the card back to recover: the backup
        // carried the key file its copy opens with. Encryption stays off, and the copy waits through the cleanup
        // every start runs.
        val handed = Phone(aiKey = null)
        commit(handed, handed.restoreFile(old.file(fileId), recovery(key)))
        assertEquals("TEST-ONLY sk-sync", handed.aiKeys.read())
        assertFalse(handed.device.keys.enabled)
        handed.vault.cleanup()
        assertEquals(CardBackStatus(CardBackState.LOST, lost = 1, recoverable = 1), handed.vault.cardBackStatus())
        assertEquals(1, handed.recovery().open(recovery(key)).restore())
        assertEquals(back.copy(cvv1 = "", cvv2 = "", revision = 1), handed.vault.read(card))
        // Brought back with encryption off: the copy and the key file kept for it go.
        assertTrue(handed.copyFiles().isEmpty())
        assertNull(handed.device.keys.walletKeyFile(remote().keyId))
        assertEquals(CardBackStatus(CardBackState.PROTECTED), handed.vault.cardBackStatus())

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

    @Test fun a_device_on_another_key_recovers_with_the_backups_passphrase_and_seals_again_to_its_own() = runBlocking {
        val old = Phone()
        old.device.connect()
        old.device.service.enable(first.toCharArray())
        val card = old.card()
        old.device.service.setSensitiveSync(SensitiveSync(cards = true, cvv = true))
        val bytes = old.file(old.device.backUp())
        val oldKey = remote().keyId

        // Another folder, and a key of this device's own.
        drive = FakeDrive()
        val phone = Phone()
        phone.device.connect()
        phone.device.service.enable(second.toCharArray())
        val ownKey = remote().keyId
        commit(phone, phone.restoreFile(bytes, pass(first)))
        assertEquals(listOf(card), phone.vault.lostBacks().map { it.cardId })
        // Its own passphrase opens nothing here; the backup's does.
        expect(EncryptionError.WRONG_SECRET) { phone.recovery().open(pass(second)) }
        assertEquals(1, phone.recovery().open(pass(first)).restore())
        assertEquals(back.copy(revision = 1), phone.vault.read(card))
        // That read sealed the copy again to this device's key, so the backup's key file is no longer kept.
        assertEquals(listOf(card), phone.vault.copiesFor(ownKey).map { it.cardId })
        assertNull(phone.device.keys.walletKeyFile(oldKey))
    }

    @Test fun turning_encryption_off_before_recovering_keeps_the_restored_card_backs_to_recover() = runBlocking {
        // Copies sealed to the key in use: its key file is kept as it stood when encryption went off.
        val phone = Phone(aiKey = null)
        phone.device.connect()
        phone.device.service.enable(first.toCharArray())
        val card = phone.card()
        phone.device.service.setSensitiveSync(SensitiveSync(cards = true))
        commit(phone, preview(phone.device, phone.device.backUp(), pass(first)))
        val key = remote().keyId
        phone.device.service.disable(first.toCharArray())
        assertFalse(phone.device.keys.enabled)
        phone.vault.cleanup()
        assertEquals(CardBackStatus(CardBackState.LOST, lost = 1, recoverable = 1), phone.vault.cardBackStatus())
        assertEquals(1, phone.recovery().open(pass(first)).restore())
        assertEquals(back.copy(cvv1 = "", cvv2 = "", revision = 1), phone.vault.read(card))
        assertTrue(phone.copyFiles().isEmpty())
        assertNull(phone.device.keys.walletKeyFile(key))

        // Copies sealed to another key, on a device with a key of its own: that key's files go, the backup's stays.
        // Each device in a folder of its own: the first one is turned off.
        drive = FakeDrive()
        val old = Phone()
        old.device.connect()
        old.device.service.enable(first.toCharArray())
        val oldCard = old.card()
        old.device.service.setSensitiveSync(SensitiveSync(cards = true, cvv = true))
        val bytes = old.file(old.device.backUp())
        val oldKey = remote().keyId
        drive = FakeDrive()
        val other = Phone()
        other.device.connect()
        other.device.service.enable(second.toCharArray())
        val ownKey = remote().keyId
        commit(other, other.restoreFile(bytes, pass(first)))
        other.device.service.disable(second.toCharArray())
        other.vault.cleanup()
        assertNull(other.device.keys.walletKeyFile(ownKey))
        assertEquals(CardBackStatus(CardBackState.LOST, lost = 1, recoverable = 1), other.vault.cardBackStatus())
        assertEquals(1, other.recovery().open(pass(first)).restore())
        assertEquals(back.copy(revision = 1), other.vault.read(oldCard))
        assertTrue(other.copyFiles().isEmpty())
        assertNull(other.device.keys.walletKeyFile(oldKey))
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
