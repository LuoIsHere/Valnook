package dev.valnook.app.capture

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Insets
import android.media.projection.MediaProjectionConfig
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.util.Log
import android.view.WindowInsets
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.StringRes
import androidx.lifecycle.lifecycleScope
import dev.valnook.app.R
import dev.valnook.app.appearance.ThemePreferences
import dev.valnook.app.appearance.configurationOverride
import dev.valnook.app.share.ShareActivity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException
import java.lang.ref.WeakReference

/**
 * The way from the Quick Settings tile to a bill: asks the system for the screen, takes one picture of what is under
 * it and opens the bill page with that. It shows nothing itself and stays in front until the page is open, as only a
 * page in front may open another. The task is its own, so closing the bill returns to the app the user was in.
 */
class CaptureActivity : ComponentActivity() {
    private val focused = MutableStateFlow(false)
    private var capture: Job? = null
    /** Made again by the system: the question is already on the screen, or its answer on the way. */
    private var restored = false

    private val consent = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val data = result.data
        if (result.resultCode != Activity.RESULT_OK || data == null) finish() else capture(result.resultCode, data)
    }

    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(newBase)
        ThemePreferences(newBase).read().configurationOverride()?.let(::applyOverrideConfiguration)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // A second tap on the tile starts over: the earlier page and its question go.
        open?.get()?.takeIf { it !== this }?.finishAndRemoveTask()
        open = WeakReference(this)
        restored = savedInstanceState != null
        if (!restored) ask()
    }

    override fun onDestroy() {
        super.onDestroy()
        if (open?.get() === this) open = null
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        focused.value = hasFocus
        // Made again after the process ended with nothing left to wait for: it would cover the screen unseen.
        if (hasFocus && restored && capture == null) finish()
    }

    private fun ask() {
        val manager = getSystemService(MediaProjectionManager::class.java)
        // The whole screen straight away: one app's window would first have to be chosen.
        val question = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
            manager.createScreenCaptureIntent(MediaProjectionConfig.createConfigForDefaultDisplay())
            else manager.createScreenCaptureIntent()
        try { consent.launch(question) } catch (error: ActivityNotFoundException) {
            Log.w(TAG, "No screen capture on this device", error)
            end(R.string.capture_failed)
        }
    }

    private fun capture(resultCode: Int, data: Intent) {
        val screen = windowManager.maximumWindowMetrics
        // Also those the page below has hidden: they come back with this page in front.
        val bars = screen.windowInsets.getInsetsIgnoringVisibility(WindowInsets.Type.systemBars())
        val request = CaptureRequest(resultCode, data, screen.bounds.width(), screen.bounds.height(),
            resources.configuration.densityDpi)
        capture = lifecycleScope.launch {
            CaptureService.take(this@CaptureActivity, request)
            val picture = withTimeoutOrNull(CaptureService.LIMIT_MS + SPARE_MS) {
                focused.first { it }
                delay(SETTLE_MS)
                request.clear.complete(Unit)
                request.picture.await()
            } ?: return@launch end(R.string.capture_failed)
            val page = withContext(Dispatchers.Default) { trimmed(picture, bars) }
            if (withContext(Dispatchers.Default) { isBlack(page) }) return@launch end(R.string.capture_blocked)
            val name = try { withContext(Dispatchers.IO) { CapturedPictures.store(this@CaptureActivity, page) } }
                catch (error: IOException) { return@launch unsaved(error) }
                catch (error: IllegalStateException) { return@launch unsaved(error) }
            startActivity(ShareActivity.captured(this@CaptureActivity, name))
            finish()
        }
    }

    private fun trimmed(picture: Bitmap, bars: Insets): Bitmap = withoutBars(picture.width, picture.height, bars).let {
        Bitmap.createBitmap(picture, it.left, it.top, it.width(), it.height())
    }

    private fun unsaved(error: Exception) {
        Log.w(TAG, "The picture could not be stored", error)
        end(R.string.capture_failed)
    }

    private fun end(@StringRes message: Int) {
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
        finish()
    }

    companion object {
        private const val TAG = "ScreenCapture"
        /** The system's dialog fades for just under half a second after the consent; until then the screen is dimmed. */
        private const val SETTLE_MS = 500L
        private const val SPARE_MS = 1_000L
        private var open: WeakReference<CaptureActivity>? = null

        /** Starts in a task of its own each time: a bill still open from an earlier picture stays in recents. */
        fun intent(context: Context): Intent = Intent(context, CaptureActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_MULTIPLE_TASK)
    }
}
