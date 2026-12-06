package dev.valnook.app

import android.content.Context
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.lifecycleScope
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.valnook.data.database.ValnookDatabase
import dev.valnook.data.repository.LocalWalletPrivateRepository
import dev.valnook.data.repository.RoomWallet
import dev.valnook.domain.repository.WalletAuthentication
import dev.valnook.domain.repository.WalletPrivateContent
import dev.valnook.domain.repository.WalletPrivateException
import dev.valnook.domain.repository.WalletPrivateProblem
import dev.valnook.feature.wallet.SystemWalletAuthenticator
import java.io.File
import java.security.KeyStore
import java.time.Clock
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * The system prompt the wallet asks with, answered on a real screen lock that this test sets and clears with
 * `locksettings`. Runs only with `-e screenLock true`, on an emulator whose screen lock may be changed: it clears the
 * test PIN before and after. Takes over a minute: the card key's window has to run out.
 */
@OptInTest
@RunWith(AndroidJUnit4::class)
class WalletPromptTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val name = "wallet-prompt-test-${UUID.randomUUID()}"
    private lateinit var db: ValnookDatabase
    private val stops = AtomicInteger()
    private var stayOn = "0"
    private val fixture = WalletPrivateContent("TEST-ONLY-4000 1234 5678 9010", "TEST-EXP", "123", "4567",
        0xff1234abL, 0xffa1b2c3L, showNumberSpacing = false, holder = "TEST HOLDER")

    private fun shell(command: String): String = ParcelFileDescriptor.AutoCloseInputStream(
        instrumentation.uiAutomation.executeShellCommand(command)).bufferedReader().readText().trim()

    @Before fun prepare() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("screenLock") == "true")
        shell("locksettings clear --old $PIN")
        // The screen must not time out and lock during the wait below: the prompt cannot open over the keyguard.
        stayOn = shell("settings get global stay_on_while_plugged_in").takeIf { it.toIntOrNull() != null } ?: "0"
        shell("svc power stayon true")
        db = Room.inMemoryDatabaseBuilder(context, ValnookDatabase::class.java)
            .addCallback(ValnookDatabase.seed).build()
        rule.runOnUiThread {
            rule.activity.lifecycle.addObserver(LifecycleEventObserver { _, event ->
                if (event == Lifecycle.Event.ON_STOP) stops.incrementAndGet()
            })
        }
    }

    @After fun clean() {
        if (!::db.isInitialized) return
        shell("locksettings clear --old $PIN")
        shell("settings put global stay_on_while_plugged_in $stayOn")
        db.close()
        File(context.noBackupFilesDir, name).deleteRecursively()
        File(context.noBackupFilesDir, "$name-legacy").deleteRecursively()
        context.deleteSharedPreferences(name)
        KeyStore.getInstance("AndroidKeyStore").apply {
            load(null)
            deleteEntry("${context.packageName}.$name")
            deleteEntry("${context.packageName}.$name-legacy")
        }
    }

    /**
     * Opens the prompt over the activity, gives it time to show, then runs [answer], which can tell whether the prompt
     * has ended yet, and waits for the outcome.
     */
    private fun ask(answer: (ended: () -> Boolean) -> Unit): WalletAuthentication {
        val outcome = CompletableDeferred<WalletAuthentication>()
        val authenticator = SystemWalletAuthenticator(rule.activity)
        rule.runOnUiThread { rule.activity.lifecycleScope.launch { outcome.complete(authenticator.authenticate()) } }
        SystemClock.sleep(2500)
        answer { outcome.isCompleted }
        return runBlocking { withTimeout(15_000) { outcome.await() } }
    }

    private fun typePin() {
        shell("input text $PIN")
        SystemClock.sleep(300)
        shell("input keyevent KEYCODE_ENTER")
    }

    @Test fun the_prompt_confirms_with_the_screen_lock_and_lets_a_refused_save_through() = runBlocking {
        shell("input keyevent KEYCODE_WAKEUP")
        shell("wm dismiss-keyguard")
        // Without a lock nothing is shown: there is nothing to confirm with.
        assertEquals(WalletAuthentication.NO_SCREEN_LOCK, ask {})

        shell("locksettings set-pin $PIN")
        val repository = LocalWalletPrivateRepository(context, db, directoryName = name, preferencesName = name,
            legacyDirectoryName = "$name-legacy")
        val id = RoomWallet(db, Clock.systemUTC()).save(null, null, "Prompt fixture", null, null)
        // Setting the PIN counted as confirming the user.
        val saved = repository.save(id, fixture)
        val draft = saved.copy(number = "TEST-ONLY-NEW")

        // A minute later the save is refused until the prompt is answered, then goes through.
        SystemClock.sleep(65_000)
        val refused = runCatching { repository.save(id, draft) }.exceptionOrNull()
        assertEquals(WalletPrivateProblem.AUTHENTICATION_REQUIRED, (refused as? WalletPrivateException)?.problem)
        assertEquals(WalletAuthentication.CONFIRMED, ask { typePin() })
        assertEquals(saved.revision + 1, repository.save(id, draft).revision)
        assertEquals("TEST-ONLY-NEW", repository.read(id).number)

        // Going back closes it as cancelled. The first press may only close the keyboard over the PIN field.
        assertEquals(WalletAuthentication.CANCELLED, ask { ended ->
            shell("input keyevent KEYCODE_BACK")
            SystemClock.sleep(1500)
            if (!ended()) shell("input keyevent KEYCODE_BACK")
        })

        // Cancelling the caller closes it; the next one opens and confirms as usual.
        val authenticator = SystemWalletAuthenticator(rule.activity)
        var job: Job? = null
        rule.runOnUiThread { job = rule.activity.lifecycleScope.launch { authenticator.authenticate() } }
        SystemClock.sleep(2500)
        rule.runOnUiThread { job!!.cancel() }
        SystemClock.sleep(1500)
        assertEquals(WalletAuthentication.CONFIRMED, ask { typePin() })

        // The prompt never stopped the activity, so the wallet's details are not concealed by it.
        assertEquals(0, stops.get())
    }

    private companion object {
        /** A throwaway PIN for the emulator, cleared after the test. */
        const val PIN = "1357"
    }
}
