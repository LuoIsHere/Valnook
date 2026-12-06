package dev.valnook.data.encryption

import android.os.ParcelFileDescriptor
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.valnook.data.OptInTest
import dev.valnook.data.repository.LocalWalletPrivateRepository
import dev.valnook.data.repository.RoomWallet
import dev.valnook.domain.encryption.CardBackState
import dev.valnook.domain.encryption.CardBackStatus
import dev.valnook.domain.repository.WalletPrivateContent
import dev.valnook.domain.repository.WalletPrivateException
import dev.valnook.domain.repository.WalletPrivateProblem
import java.io.File
import java.security.KeyStore
import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Changing and removing the screen lock, on the real keystore: another PIN keeps the card key, removing the lock takes
 * it away, and the passphrase copies bring the backs back. The lock is set and cleared with `locksettings`. Runs only
 * with `-e screenLock true`, on an emulator whose screen lock may be changed: it clears the test PINs before and after.
 */
@OptInTest
@RunWith(AndroidJUnit4::class)
internal class WalletLockResetTest : EncryptionTestBase() {
    private val name = "wallet-lock-reset-test-${UUID.randomUUID()}"
    private val fixture = WalletPrivateContent("TEST-ONLY-4000 1234 5678 9010", "TEST-EXP", "123", "4567",
        0xff1234abL, 0xffa1b2c3L, showNumberSpacing = false, holder = "TEST HOLDER")
    private var prepared = false

    private fun shell(command: String): String = ParcelFileDescriptor.AutoCloseInputStream(
        InstrumentationRegistry.getInstrumentation().uiAutomation.executeShellCommand(command))
        .bufferedReader().readText().trim()

    @Before fun prepare() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("screenLock") == "true")
        clearLock()
        prepared = true
    }

    @After fun cleanWallet() {
        if (!prepared) return
        clearLock()
        listOf(name, "$name-copies", "$name-legacy").forEach { File(context.noBackupFilesDir, it).deleteRecursively() }
        context.deleteSharedPreferences(name)
        KeyStore.getInstance("AndroidKeyStore").apply {
            load(null)
            deleteEntry("${context.packageName}.$name")
            deleteEntry("${context.packageName}.$name-legacy")
        }
    }

    private suspend fun expect(problem: WalletPrivateProblem, block: suspend () -> Unit) {
        val failure = runCatching { block() }.exceptionOrNull()
        assertEquals(problem, (failure as? WalletPrivateException)?.problem)
    }

    /** Whichever test PIN is set; clearing with the other one does nothing. */
    private fun clearLock() {
        shell("locksettings clear --old $PIN")
        shell("locksettings clear --old $OTHER_PIN")
    }

    /** Removing the lock deletes the card key; setting one again counts as confirming the user. */
    private fun resetLock() {
        shell("locksettings clear --old $PIN")
        shell("locksettings set-pin $PIN")
    }

    @Test fun a_removed_screen_lock_loses_the_backs_until_the_passphrase_brings_them_back_or_they_are_cleared() =
        runBlocking {
            val device = Device()
            device.connect()
            device.service.enable(first.toCharArray())
            // Bound to the user, as in the app.
            val repository = LocalWalletPrivateRepository(context, device.db, directoryName = name,
                preferencesName = name, copyKeys = device.keys, copiesDirectoryName = "$name-copies",
                legacyDirectoryName = "$name-legacy")
            val recovery = WalletRecovery(device.keys, device.cloud, repository)
            val cards = RoomWallet(device.db, clock)
            val one = cards.save(null, null, "Lock reset fixture", null, null)
            val two = cards.save(null, null, "Lock reset fixture", null, null)
            shell("locksettings set-pin $PIN")
            val saved = listOf(one, two).associateWith { repository.save(it, fixture) }
            assertEquals(CardBackStatus(CardBackState.PROTECTED), recovery.status())

            // Without the lock nothing opens, and the backs count as lost already.
            shell("locksettings clear --old $PIN")
            expect(WalletPrivateProblem.NO_SCREEN_LOCK) { repository.read(one) }
            assertEquals(CardBackStatus(CardBackState.NO_SCREEN_LOCK, lost = 2, recoverable = 2), recovery.status())

            // With a lock again they read as invalidated until the passphrase brings them back.
            shell("locksettings set-pin $PIN")
            expect(WalletPrivateProblem.KEY_INVALIDATED) { repository.read(one) }
            assertEquals(CardBackStatus(CardBackState.LOST, lost = 2, recoverable = 2), recovery.status())
            assertEquals(2, recovery.open(pass(first)).restore())
            saved.forEach { (id, content) -> assertEquals(content, repository.read(id)) }
            assertEquals(CardBackStatus(CardBackState.PROTECTED), recovery.status())

            // Lost again and cleared instead: the cards stay with empty backs, which save under a new key.
            resetLock()
            assertEquals(2, recovery.clearLost())
            listOf(one, two).forEach { id ->
                assertNotNull(device.db.wallet().card(id))
                assertEquals(WalletPrivateContent(), repository.read(id))
            }
            assertEquals(1L, repository.save(one, fixture).revision)
            assertEquals(CardBackStatus(CardBackState.PROTECTED), recovery.status())
        }

    @Test fun another_pin_keeps_the_card_key() = runBlocking {
        val device = Device()
        val repository = LocalWalletPrivateRepository(context, device.db, directoryName = name,
            preferencesName = name, legacyDirectoryName = "$name-legacy")
        val id = RoomWallet(device.db, clock).save(null, null, "Lock change fixture", null, null)
        shell("locksettings set-pin $PIN")
        val saved = repository.save(id, fixture)

        // Setting the new PIN counts as confirming the user, so the read shows the key itself is still there.
        shell("locksettings set-pin --old $PIN $OTHER_PIN")
        assertEquals(saved, repository.read(id))
        assertEquals(CardBackStatus(CardBackState.PROTECTED), repository.cardBackStatus())
        assertEquals(saved.revision + 1, repository.save(id, saved).revision)
    }

    private companion object {
        /** Throwaway PINs for the emulator, cleared after the test. */
        const val PIN = "1357"
        const val OTHER_PIN = "2468"
    }
}
