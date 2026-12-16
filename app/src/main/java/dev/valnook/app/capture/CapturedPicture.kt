package dev.valnook.app.capture

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Insets
import android.graphics.Rect
import androidx.core.graphics.createBitmap
import java.io.File
import java.nio.ByteBuffer
import java.util.UUID

/**
 * Pictures of the screen on their way from [CaptureActivity] to the bill page. Each is a file in the app's cache under
 * a random name and goes when that page closes; one left by a process that ended is swept a day later.
 */
internal object CapturedPictures {
    private val NAME = Regex("screen-[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}\\.png")

    private fun folder(context: Context) = File(context.cacheDir, "capture")

    /** Writes [picture] and returns the name [file] finds it by; throws when it cannot be written. */
    fun store(context: Context, picture: Bitmap): String {
        val folder = folder(context).apply { mkdirs() }
        val file = File(folder, "screen-${UUID.randomUUID()}.png")
        var stored = false
        try {
            file.outputStream().use { check(picture.compress(Bitmap.CompressFormat.PNG, PNG_QUALITY, it)) }
            stored = true
        } finally { if (!stored) file.delete() }
        return file.name
    }

    /**
     * The file a picture stored as [name] has, whether or not it is still there. Null for anything [store] did not
     * name: the page that asks also opens for other apps, which could pass a path of their own.
     */
    fun file(context: Context, name: String?): File? =
        if (name != null && NAME.matches(name)) File(folder(context), name) else null

    fun deleteBefore(context: Context, timeMs: Long) {
        folder(context).listFiles()?.filter { it.lastModified() < timeMs }?.forEach { it.delete() }
    }

    /** Ignored for PNG, which keeps every pixel. */
    private const val PNG_QUALITY = 100
}

/**
 * The [width] by [height] picture in [pixels], four bytes each, whose rows start [rowStride] bytes apart: graphics
 * memory often pads them, and may leave the padding of the last row out.
 */
internal fun pictureOf(pixels: ByteBuffer, width: Int, height: Int, rowStride: Int): Bitmap {
    val size = rowStride * height
    val whole = if (pixels.remaining() >= size) pixels
        else ByteBuffer.allocate(size).apply { put(pixels); rewind() }
    val padded = createBitmap(rowStride / BYTES_PER_PIXEL, height)
    padded.copyPixelsFromBuffer(whole)
    return if (padded.width == width) padded
        else Bitmap.createBitmap(padded, 0, 0, width, height).also { padded.recycle() }
}

/**
 * The part of a [width] by [height] screen between its [bars]: what they show (time, notifications) is not part of
 * the page, and they are drawn black while the capture page is in front. The whole screen when nothing would be left.
 */
internal fun withoutBars(width: Int, height: Int, bars: Insets): Rect {
    val page = Rect(bars.left, bars.top, width - bars.right, height - bars.bottom)
    return if (page.width() > 0 && page.height() > 0) page else Rect(0, 0, width, height)
}

/**
 * True when nothing in [picture] is brighter than near black. A page that forbids screenshots comes out this way; a
 * dark page has text or lines that do not.
 */
internal fun isBlack(picture: Bitmap): Boolean {
    val row = IntArray(picture.width)
    for (y in 0 until picture.height step SAMPLE_STEP) {
        picture.getPixels(row, 0, picture.width, 0, y, picture.width, 1)
        for (x in row.indices step SAMPLE_STEP) {
            val pixel = row[x]
            if (pixel shr 16 and 0xFF > NEAR_BLACK || pixel shr 8 and 0xFF > NEAR_BLACK || pixel and 0xFF > NEAR_BLACK) return false
        }
    }
    return true
}

private const val BYTES_PER_PIXEL = 4
/** Every third pixel each way, close enough together to meet any line of text. */
private const val SAMPLE_STEP = 3
private const val NEAR_BLACK = 8
