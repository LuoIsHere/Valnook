package dev.valnook.data.encryption

import android.os.ParcelFileDescriptor
import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.valnook.data.OptInTest
import dev.valnook.data.ai.MemoryAiKeyStore
import dev.valnook.data.repository.LocalWalletPrivateRepository
import dev.valnook.data.repository.RoomWallet
import dev.valnook.domain.encryption.CardBackState
import dev.valnook.domain.encryption.CardBackStatus
import dev.valnook.domain.encryption.SensitiveSync
import dev.valnook.domain.repository.WalletPrivateContent
import dev.valnook.domain.repository.WalletPrivateException
import dev.valnook.domain.repository.WalletPrivateProblem
import java.io.File
import java.security.KeyStore
import java.time.Clock
import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * A new device restoring an encrypted backup from OneDrive gets its card backs back with the recovery key alone, and
 * writing them back still waits for the user: on the real keystore, with a real screen lock that this test sets and
 * clears with `locksettings`. Runs only with `-e screenLock true`, on an emulator whose screen lock may be changed: it
 * clears the test PIN before and after. Takes over a minute: the card key's window has to run out. Synthetic cards
 * and keys only.
 */
@OptInTest
@RunWith(AndroidJUnit4::class)
internal class SensitiveRestoreLockTest : EncryptionTestBase() {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val walletNames = mutableListOf<String>()
    private var prepared = false
    private val back = WalletPrivateContent("TEST-ONLY-4000 0000 0000 0010", "TEST-EXP", "321", "",
        0xff1234abL, 0xffa1b2c3L, showNumberSpacing = false, holder = "TEST HOLDER")

    private fun shell(command: String): String = ParcelFileDescriptor.AutoCloseInputStream(
        instrumentation.uiAutomation.executeShellCommand(command)).bufferedReader().readText().trim()

    @Before fun prepare() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("screenLock") == "true")
        shell("locksettings clear --old $PIN")
        prepared = true
    }

    @After fun cleanLock() {
        if (!prepared) return
        shell("locksettings clear --old $PIN")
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

    /** A device whose card backs are bound to the user, as in the app, and whose backups carry what it was set to. */
    private inner class Phone(aiKey: String? = null) {
        private val name = "restore-lock-${UUID.randomUUID()}".also { walletNames += it }
        val aiKeys = MemoryAiKeyStore(aiKey)
        lateinit var wallet: LocalWalletPrivateRepository
        val device = Device(secure = { device ->
            wallet = LocalWalletPrivateRepository(context, device.db, directoryName = name, preferencesName = name,
                copyKeys = device.keys, copiesDirectoryName = "$name-copies", legacyDirectoryName = "$name-legacy")
            SensitiveBackupSource(device.keys, wallet, aiKeys)
        })
    }

    /** Wakes the screen and unlocks it with the PIN, which also confirms the user to the keystore. */
    private fun unlock() {
        shell("input keyevent KEYCODE_SLEEP")
        SystemClock.sleep(2000)
        shell("input keyevent KEYCODE_WAKEUP")
        SystemClock.sleep(1500)
        shell("wm dismiss-keyguard")
        SystemClock.sleep(2000)
        shell("input text $PIN")
        SystemClock.sleep(300)
        shell("input keyevent 66")
        SystemClock.sleep(3000)
    }

    @Test fun a_new_device_recovers_card_backs_with_the_recovery_key_and_writes_them_once_the_user_is_confirmed() =
        runBlocking {
            // Setting the PIN counts as confirming the user, so the old device saves its card back right away.
            shell("input keyevent KEYCODE_WAKEUP")
            shell("wm dismiss-keyguard")
            shell("locksettings set-pin $PIN")
            val old = Phone(aiKey = "TEST-ONLY sk-lock")
            old.device.connect()
            val key = old.device.service.enable(first.toCharArray())
            val card = RoomWallet(old.device.db, Clock.systemUTC()).save(null, null, "Lock fixture", null, null)
            old.wallet.save(card, back)
            old.device.service.setSensitiveSync(SensitiveSync(cards = true, cvv = true, aiKey = true))
            val fileId = old.device.backUp()

            // The new device has nothing of the old one's: only OneDrive and the recovery key.
            val phone = Phone()
            phone.device.connect()
            val staged = preview(phone.device, fileId, recovery(key))
            try {
                phone.device.engine.commitRestore(staged) {}
                SensitiveRestore(phone.wallet, phone.aiKeys).afterCommit(staged)
                phone.wallet.cleanup()
            } finally {
                phone.device.engine.close(staged)
            }
            assertEquals("TEST-ONLY sk-lock", phone.aiKeys.read())
            assertEquals(CardBackStatus(CardBackState.LOST, lost = 1, recoverable = 1), phone.wallet.cardBackStatus())

            // A minute on: the recovery key opens the copies, but writing them back waits for the user.
            SystemClock.sleep(65_000)
            val opened = WalletRecovery(phone.device.keys, phone.device.cloud, phone.wallet).open(recovery(key))
            assertEquals(1, opened.count)
            val refused = runCatching { opened.restore() }.exceptionOrNull()
            assertEquals(WalletPrivateProblem.AUTHENTICATION_REQUIRED, (refused as? WalletPrivateException)?.problem)
            unlock()
            assertEquals(1, opened.restore())
            assertEquals(back.copy(revision = 1), phone.wallet.read(card))
            assertEquals(CardBackStatus(CardBackState.PROTECTED), phone.wallet.cardBackStatus())
        }

    private companion object {
        /** A throwaway PIN for the emulator, cleared after the test. */
        const val PIN = "1357"
    }
}
