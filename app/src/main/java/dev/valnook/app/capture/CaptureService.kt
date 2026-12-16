package dev.valnook.app.capture

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.media.Image
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Handler
import android.os.IBinder
import android.util.Log
import dev.valnook.app.R
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicReference

/**
 * One picture of the whole screen, [width] by [height] pixels at [density], asked for by [CaptureActivity] with the
 * user's [consent]. [clear] completes once the system's dialog has left the screen; [picture] is the first one after
 * that, or null when there is none.
 */
internal class CaptureRequest(val resultCode: Int, val consent: Intent, val width: Int, val height: Int, val density: Int) {
    val clear = CompletableDeferred<Unit>()
    val picture = CompletableDeferred<Bitmap?>()
}

/**
 * Takes the picture a [CaptureRequest] asks for and ends. A service only because Android hands the screen to nothing
 * but a foreground service of this type; it sees the screen for about a second and keeps no more than the last frame.
 */
class CaptureService : Service() {
    private val scope = MainScope()

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val request = waiting.getAndSet(null)
        val foreground = enterForeground()
        if (request == null || !foreground) {
            request?.picture?.complete(null)
            stopSelf(startId)
            return START_NOT_STICKY
        }
        scope.launch {
            try { request.picture.complete(take(request)) }
            finally {
                // Also when the service is ended first, so the page never waits for nothing.
                request.picture.complete(null)
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf(startId)
            }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        super.onDestroy()
        scope.cancel()
    }

    /** False when the system refuses, as when the consent has been used or taken back. */
    private fun enterForeground(): Boolean {
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL, getString(R.string.capture_tile), NotificationManager.IMPORTANCE_LOW))
        val notification = Notification.Builder(this, CHANNEL).setSmallIcon(R.drawable.ic_tile_capture)
            .setContentTitle(getString(R.string.capture_running)).build()
        return try {
            startForeground(NOTIFICATION, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
            true
        } catch (error: SecurityException) { refused(error) } catch (error: IllegalStateException) { refused(error) }
    }

    private fun refused(error: Exception): Boolean {
        Log.w(TAG, "No picture of the screen", error)
        return false
    }

    private suspend fun take(request: CaptureRequest): Bitmap? {
        val projection = try {
            getSystemService(MediaProjectionManager::class.java).getMediaProjection(request.resultCode, request.consent)
        } catch (error: SecurityException) { refused(error); null } catch (error: IllegalStateException) { refused(error); null }
            ?: return null
        val frames = LatestFrame(request.width, request.height, Handler(mainLooper))
        var ended = false
        val callback = object : MediaProjection.Callback() {
            // The user stopped it from the status bar, or the phone was locked.
            override fun onStop() { ended = true }
        }
        try {
            projection.registerCallback(callback, Handler(mainLooper))
            val display = projection.createVirtualDisplay(TAG, request.width, request.height, request.density,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, frames.surface, null, null)
            try {
                return withTimeoutOrNull(LIMIT_MS) {
                    request.clear.await()
                    frames.arrived.await()
                    if (ended) null else frames.bitmap()
                }
            } finally { display?.release() }
        } catch (error: SecurityException) { refused(error); return null } finally {
            projection.unregisterCallback(callback)
            projection.stop()
            frames.close()
        }
    }

    companion object {
        private const val TAG = "ScreenCapture"
        private const val CHANNEL = "screen_capture"
        private const val NOTIFICATION = 1
        /** From the consent to the picture; the screen has settled long before. */
        internal const val LIMIT_MS = 3_000L
        /** The consent cannot be kept, so a request is only ever handed over within this process. */
        private val waiting = AtomicReference<CaptureRequest?>()

        /** Starts taking [request]'s picture. Its answer is null at once when the system does not let the service start. */
        internal fun take(context: Context, request: CaptureRequest) {
            waiting.getAndSet(request)?.picture?.complete(null)
            try { context.startForegroundService(Intent(context, CaptureService::class.java)) }
            catch (error: IllegalStateException) {
                Log.w(TAG, "No picture of the screen", error)
                waiting.set(null)
                request.picture.complete(null)
            }
        }
    }
}

/**
 * The screen's frames as they come, keeping only the last: one is drawn when something on the screen changes, so the
 * last is what the screen shows now. Used on the main thread only.
 */
private class LatestFrame(private val width: Int, private val height: Int, handler: Handler) {
    // One kept, one being drawn into, and one between them while they change places.
    private val reader = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 3)
    private var last: Image? = null
    val arrived = CompletableDeferred<Unit>()
    val surface get() = reader.surface!!

    init {
        reader.setOnImageAvailableListener({
            it.acquireLatestImage()?.let { image ->
                last?.close()
                last = image
                arrived.complete(Unit)
            }
        }, handler)
    }

    fun bitmap(): Bitmap? = last?.planes?.single()?.let { pictureOf(it.buffer, width, height, it.rowStride) }

    fun close() {
        last?.close()
        last = null
        reader.close()
    }
}
