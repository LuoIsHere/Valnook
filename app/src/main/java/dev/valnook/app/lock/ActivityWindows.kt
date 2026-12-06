package dev.valnook.app.lock

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.view.View
import android.view.inspector.WindowInspector

/**
 * The windows an activity shows above its own: dialogs, bottom sheets, menus and date pickers. A cover drawn in the
 * activity's window stays below them, so while the start-up lock is up they are hidden as [android.app.Dialog.hide]
 * does, by their root view, and shown again as they were. Their contents and whatever was typed in them stay.
 *
 * Only windows that were shown are hidden, and only those are shown again. Main thread only.
 */
internal class ActivityWindows(private val activity: Activity) {
    private val hidden = mutableListOf<View>()

    /** Hides each window of the activity that is shown now; call it again to catch windows opened since. */
    fun hide() {
        val main = activity.window.decorView
        for (root in WindowInspector.getGlobalWindowViews()) {
            if (root === main || root.visibility != View.VISIBLE || root.context.owner() !== activity) continue
            root.visibility = View.GONE
            hidden += root
        }
    }

    /** Shows again what [hide] hid. A window closed meanwhile is already gone; changing its view does nothing. */
    fun restore() {
        hidden.forEach { it.visibility = View.VISIBLE }
        hidden.clear()
    }

    // Dialogs and sheets wrap the activity in a themed context, menus use it directly; windows of another activity
    // in this process (the share page) are left alone.
    private fun Context.owner(): Activity? {
        var context: Context? = this
        while (context is ContextWrapper) {
            if (context is Activity) return context
            context = context.baseContext
        }
        return null
    }
}
