package dev.valnook.app

import android.graphics.Bitmap
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.captureToImage
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File

/**
 * Screenshots are for looking at by hand, not for any check: they are written only when the run asks for them with
 * `-e shots true`, so an ordinary run skips the capture and the file.
 */
object TestShots {
    val enabled: Boolean get() = InstrumentationRegistry.getArguments().getString("shots") == "true"

    /** When [enabled], what [node] shows, as `<folder>/<name>.png` in the app's external files directory. */
    fun capture(node: SemanticsNodeInteraction, folder: String, name: String) {
        if (!enabled) return
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val output = File(context.getExternalFilesDir(null), "$folder/$name.png")
        output.parentFile!!.mkdirs()
        val bitmap = node.captureToImage().asAndroidBitmap()
        output.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        bitmap.recycle()
    }
}
