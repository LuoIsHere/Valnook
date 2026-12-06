package dev.valnook.data

import android.content.Context
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.security.keystore.KeyInfo
import android.security.keystore.KeyProperties
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.valnook.data.ai.EncryptedAiKeyStore
import dev.valnook.data.database.ValnookDatabase
import dev.valnook.data.database.WalletPrivateIdentity
import dev.valnook.data.repository.EncryptedPrivateRecords
import dev.valnook.data.repository.LocalWalletPrivateRepository
import dev.valnook.data.repository.RoomWallet
import dev.valnook.domain.repository.WalletPrivateContent
import dev.valnook.domain.repository.WalletPrivateException
import dev.valnook.domain.repository.WalletPrivateProblem
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.File
import java.security.KeyStore
import java.time.Clock
import java.util.UUID
import javax.crypto.SecretKey
import javax.crypto.SecretKeyFactory
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * The card key bound to the user, on the real keystore with a real screen lock, which this test sets and clears with
 * `locksettings`. Runs only with `-e screenLock true`, on an emulator whose screen lock may be changed: it starts by
 * clearing the test PIN and always clears it again. Takes over a minute: the key's window has to run out.
 */
@OptInTest
@RunWith(AndroidJUnit4::class)
class WalletScreenLockTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val name = "wallet-lock-test-${UUID.randomUUID()}"
    private val legacyName = "$name-legacy"
    private lateinit var db: ValnookDatabase
    private val fixture = WalletPrivateContent("TEST-ONLY-4000 1234 5678 9010", "TEST-EXP", "123", "4567",
        0xff1234abL, 0xffa1b2c3L, revision = 1, showNumberSpacing = false, holder = "TEST HOLDER")

    private fun shell(command: String): String = ParcelFileDescriptor.AutoCloseInputStream(
        instrumentation.uiAutomation.executeShellCommand(command)).bufferedReader().readText().trim()

    @Before fun prepare() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("screenLock") == "true")
        shell("locksettings clear --old $PIN")
        db = Room.inMemoryDatabaseBuilder(context, ValnookDatabase::class.java)
            .addCallback(ValnookDatabase.seed).build()
    }

    @After fun clean() {
        if (!::db.isInitialized) return
        shell("locksettings clear --old $PIN")
        db.close()
        File(context.noBackupFilesDir, name).deleteRecursively()
        File(context.noBackupFilesDir, legacyName).deleteRecursively()
        context.deleteSharedPreferences(name)
        KeyStore.getInstance("AndroidKeyStore").apply {
            load(null)
            deleteEntry("${context.packageName}.$name")
            deleteEntry("${context.packageName}.$legacyName")
        }
        EncryptedAiKeyStore(context).destroy()
    }

    /** Bound to the user, as in the app; [screenLockSet] replaced only to reach the keystore without a lock. */
    private fun repository(screenLockSet: (() -> Boolean)? = null) =
        if (screenLockSet == null) LocalWalletPrivateRepository(context, db, directoryName = name,
            preferencesName = name, legacyDirectoryName = legacyName)
        else LocalWalletPrivateRepository(context, db, directoryName = name, preferencesName = name,
            legacyDirectoryName = legacyName, screenLockSet = screenLockSet)

    private suspend fun expect(problem: WalletPrivateProblem, block: suspend () -> Unit) {
        val failure = runCatching { block() }.exceptionOrNull()
        assertEquals(problem, (failure as? WalletPrivateException)?.problem)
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

    @Test fun the_card_key_needs_a_screen_lock_and_a_recent_confirmation_and_the_ai_key_needs_neither() = runBlocking {
        val id = RoomWallet(db, Clock.systemUTC()).save(null, null, "Lock fixture", null, null)
        // Kept as an earlier version did, under a key not bound to the user.
        val token = UUID.randomUUID().toString()
        db.walletPrivateIdentity().insert(WalletPrivateIdentity(id, token))
        val plain = ByteArrayOutputStream().apply {
            DataOutputStream(this).use {
                it.writeInt(3); it.writeUTF(fixture.number); it.writeUTF(fixture.expiry)
                it.writeUTF(fixture.cvv1); it.writeUTF(fixture.cvv2)
                it.writeLong(fixture.backColor); it.writeLong(fixture.edgeColor); it.writeLong(fixture.revision)
                it.writeBoolean(fixture.showNumberSpacing); it.writeUTF(fixture.holder)
            }
        }.toByteArray()
        EncryptedPrivateRecords(File(context.noBackupFilesDir, legacyName), "${context.packageName}.$legacyName")
            .write(token, plain)
        val oldFile = File(context.noBackupFilesDir, "$legacyName/$token.bin")
        val old = oldFile.readBytes()
        val vault = repository()

        // No lock: nothing is read or moved, and the keystore will not make the key even when asked.
        expect(WalletPrivateProblem.NO_SCREEN_LOCK) { vault.read(id) }
        expect(WalletPrivateProblem.NO_SCREEN_LOCK) { repository(screenLockSet = { true }).read(id) }
        assertArrayEquals(old, oldFile.readBytes())

        // Setting the PIN counts as confirming the user: the key is made and the card back moves over.
        shell("locksettings set-pin $PIN")
        assertEquals(fixture, vault.read(id))
        assertTrue(File(context.noBackupFilesDir, legacyName).listFiles().orEmpty().isEmpty())
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        assertFalse(store.containsAlias("${context.packageName}.$legacyName"))
        val key = store.getKey("${context.packageName}.$name", null) as SecretKey
        val info = SecretKeyFactory.getInstance(key.algorithm, "AndroidKeyStore")
            .getKeySpec(key, KeyInfo::class.java) as KeyInfo
        assertTrue(info.isUserAuthenticationRequired)
        assertEquals(60, info.userAuthenticationValidityDurationSeconds)
        assertEquals(KeyProperties.AUTH_BIOMETRIC_STRONG or KeyProperties.AUTH_DEVICE_CREDENTIAL,
            info.userAuthenticationType)
        assertFalse(info.isInvalidatedByBiometricEnrollment)
        val saved = vault.save(id, fixture)
        val ai = EncryptedAiKeyStore(context)
        ai.write("TEST-ONLY-ai-key")

        // A minute later the card key refuses until the user is confirmed again; the AI key does not.
        SystemClock.sleep(65_000)
        expect(WalletPrivateProblem.AUTHENTICATION_REQUIRED) { vault.read(id) }
        expect(WalletPrivateProblem.AUTHENTICATION_REQUIRED) { vault.save(id, saved) }
        assertEquals("TEST-ONLY-ai-key", ai.read())

        // Unlocking the screen with the PIN confirms the user as well.
        unlock()
        assertEquals(saved, vault.read(id))
        assertEquals(saved.revision + 1, vault.save(id, saved).revision)
    }

    private companion object {
        /** A throwaway PIN for the emulator, cleared after the test. */
        const val PIN = "1357"
    }
}
