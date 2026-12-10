package dev.valnook.app.quick

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import dagger.hilt.android.AndroidEntryPoint
import dev.valnook.app.appearance.ThemePreferences
import dev.valnook.app.appearance.configurationOverride
import dev.valnook.app.di.AppSessionManager
import dev.valnook.app.share.EntryRoot
import dev.valnook.app.share.EntryStart
import dev.valnook.feature.settings.QuickLaunchTarget
import javax.inject.Inject

/**
 * The bill page or the AI chat while the main screen would be locked, as a launcher shortcut opens them then. It
 * needs no unlocking because it shows no existing data: no balance, no earlier conversation, nothing looked up.
 * Account names and the notes used before still show, to write the bill with. It runs in a task of its own that
 * recents leave out, and ends on back or once the bill page saves, so the user is back where they came from rather
 * than at the locked main screen. Any part of the app may open it with [intent].
 */
@AndroidEntryPoint
class RestrictedEntryActivity : ComponentActivity() {
    @Inject lateinit var sessions: AppSessionManager

    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(newBase)
        ThemePreferences(newBase).read().configurationOverride()?.let(::applyOverrideConfiguration)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val target = intent.getStringExtra(TARGET)?.let { name -> QuickLaunchTarget.entries.firstOrNull { it.name == name } }
        if (target == null) {
            finish()
            return
        }
        enableEdgeToEdge()
        window.isNavigationBarContrastEnforced = false
        // Its recents picture would keep what was typed while the app is locked.
        setRecentsScreenshotEnabled(false)
        setContent {
            EntryRoot(sessions, EntryStart.Page(target), restricted = true) { saved ->
                if (saved) Toast.makeText(this, dev.valnook.feature.ai.R.string.ai_share_saved, Toast.LENGTH_SHORT).show()
                finish()
            }
        }
    }

    companion object {
        private const val TARGET = "target"

        /** Opens [target] restricted, in a task of its own; one already open this way is replaced. */
        fun intent(context: Context, target: QuickLaunchTarget): Intent =
            Intent(context, RestrictedEntryActivity::class.java).putExtra(TARGET, target.name)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
    }
}
