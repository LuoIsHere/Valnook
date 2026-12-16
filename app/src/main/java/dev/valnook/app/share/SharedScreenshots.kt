package dev.valnook.app.share

import android.app.Activity
import android.app.PendingIntent
import android.content.ContentResolver
import android.content.ContentValues
import android.database.Cursor
import android.net.Uri
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.createSavedStateHandle
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import dev.valnook.app.R
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Moves the screenshots a share came with to the phone's trash, never deleting for good. Only pictures the system's
 * media library keeps in a folder called Screenshots: any other picture, or one shared from an app's own storage, stays.
 * Needs no permission: the share sheet of a fresh screenshot grants writing to it, otherwise the system asks the user.
 * Some devices' screenshot tools share a copy from their own storage instead: nothing there leads to the original.
 */
internal class SharedScreenshots(private val resolver: ContentResolver) {
    enum class Result {
        NOTHING,
        /** Only a copy was shared; whether the original is still there is not known. */
        COPY,
        MOVED,
    }

    /** [request]: the system's question about those it would not let go unasked; allowing it makes them [Result.MOVED]. */
    data class Outcome(val result: Result, val request: PendingIntent?)

    private enum class Attempt { MOVED, REFUSED, GONE }

    fun trash(pictures: List<Uri>): Outcome {
        val shared = pictures.distinct()
        val attempts = shared.filter(::isScreenshot).associateWith(::moveToTrash)
        val refused = attempts.filterValues { it == Attempt.REFUSED }.keys
        return Outcome(when {
            Attempt.MOVED in attempts.values -> Result.MOVED
            shared.any(::isScreenshotCopy) -> Result.COPY
            else -> Result.NOTHING
        }, if (refused.isEmpty()) null else ask(refused))
    }

    /** In the media library's screenshot folder, and not in the trash already. */
    private fun isScreenshot(uri: Uri): Boolean = uri.scheme == ContentResolver.SCHEME_CONTENT &&
        uri.authority == MediaStore.AUTHORITY &&
        first(uri, MediaStore.MediaColumns.RELATIVE_PATH, MediaStore.MediaColumns.IS_TRASHED) { row ->
            // Pictures/Screenshots/ on most phones, DCIM/Screenshots/ on some.
            row.getInt(1) == 0 && row.getString(0)?.trimEnd('/')?.substringAfterLast('/').equals("Screenshots", ignoreCase = true)
        } == true

    /** From another app's storage under a screenshot's name, such as Screenshot_20260101_120000.jpg. */
    private fun isScreenshotCopy(uri: Uri): Boolean = uri.scheme == ContentResolver.SCHEME_CONTENT &&
        uri.authority != MediaStore.AUTHORITY &&
        first(uri, OpenableColumns.DISPLAY_NAME) { it.getString(0)?.startsWith("Screenshot", ignoreCase = true) } == true

    /** [read] of the one row [uri] names; null when there is none or it may not be read. */
    private fun <T> first(uri: Uri, vararg columns: String, read: (Cursor) -> T?): T? = try {
        resolver.query(uri, columns, null, null, null)?.use { if (it.moveToFirst()) read(it) else null }
    } catch (_: SecurityException) { null } catch (_: IllegalArgumentException) { null }

    private fun moveToTrash(uri: Uri): Attempt = try {
        val values = ContentValues().apply { put(MediaStore.MediaColumns.IS_TRASHED, 1) }
        if (resolver.update(uri, values, null, null) > 0) Attempt.MOVED else Attempt.GONE
    } catch (_: SecurityException) { Attempt.REFUSED }
    catch (_: IllegalArgumentException) { Attempt.GONE }
    catch (_: IllegalStateException) { Attempt.GONE }

    private fun ask(pictures: Collection<Uri>): PendingIntent? =
        try { MediaStore.createTrashRequest(resolver, pictures, true) }
        catch (_: IllegalArgumentException) { null } catch (_: SecurityException) { null }
}

/**
 * One share's screenshots after its first bill is saved: moved once, however often the page is made again. A page the
 * system ended halfway leaves them where they are rather than trying again.
 */
internal class SharedScreenshotsViewModel(private val screenshots: SharedScreenshots, private val saved: SavedStateHandle) : ViewModel() {
    sealed interface Phase {
        /** No bill saved yet. */
        data object Waiting : Phase
        data object Moving : Phase
        /** The system's question is to be shown; [asked] once it is. */
        data class Ask(val request: PendingIntent) : Phase
        data object Asking : Phase
        data class Settled(val result: SharedScreenshots.Result) : Phase
    }

    private var result = SharedScreenshots.Result.NOTHING
    private val state = MutableStateFlow(when (saved.get<String>(PHASE)) {
        null -> Phase.Waiting
        // The answer still comes to the page made again.
        ASKING -> Phase.Asking
        else -> Phase.Settled(SharedScreenshots.Result.NOTHING)
    })
    val phase: StateFlow<Phase> = state.asStateFlow()
    /** The user has been told what became of them. */
    private var told = false

    /** [picture] was read for the bill: one that could not be read is not on it, so its original stays. */
    fun read(picture: Uri) {
        saved[READ] = ArrayList(saved.get<ArrayList<Uri>>(READ).orEmpty() + picture)
    }

    fun start() {
        if (state.value != Phase.Waiting) return
        saved[PHASE] = MOVING
        state.value = Phase.Moving
        val pictures = saved.get<ArrayList<Uri>>(READ).orEmpty()
        viewModelScope.launch {
            // Leaving the page meanwhile does not stop it.
            val outcome = withContext(NonCancellable + Dispatchers.IO) { screenshots.trash(pictures) }
            result = outcome.result
            if (outcome.request == null) settle(result) else state.value = Phase.Ask(outcome.request)
        }
    }

    fun asked() {
        saved[PHASE] = ASKING
        state.value = Phase.Asking
    }

    fun answered(allowed: Boolean) = settle(if (allowed) SharedScreenshots.Result.MOVED else result)

    /** Waits until nothing is under way, and says what became of the screenshots. */
    suspend fun settled(): SharedScreenshots.Result =
        (phase.first { it == Phase.Waiting || it is Phase.Settled } as? Phase.Settled)?.result ?: SharedScreenshots.Result.NOTHING

    /** What became of them, once: to tell the user. */
    fun takeResult(): SharedScreenshots.Result {
        val settled = state.value as? Phase.Settled
        if (told || settled == null) return SharedScreenshots.Result.NOTHING
        told = true
        return settled.result
    }

    private fun settle(result: SharedScreenshots.Result) {
        saved[PHASE] = SETTLED
        state.value = Phase.Settled(result)
    }

    private companion object {
        const val PHASE = "phase"
        const val READ = "read"
        const val MOVING = "moving"
        const val ASKING = "asking"
        const val SETTLED = "settled"
    }
}

@Composable
internal fun sharedScreenshots(resolver: ContentResolver): SharedScreenshotsViewModel =
    viewModel(key = "share-originals", factory = viewModelFactory { initializer {
        SharedScreenshotsViewModel(SharedScreenshots(resolver), createSavedStateHandle())
    } })

/** Shows the system's question when there is one, and says what became of the screenshots; [quiet] leaves saying it to the caller. */
@Composable
internal fun SharedScreenshotsPrompt(originals: SharedScreenshotsViewModel, quiet: () -> Boolean) {
    val context = LocalContext.current
    val question = rememberLauncherForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) {
        originals.answered(it.resultCode == Activity.RESULT_OK)
    }
    LaunchedEffect(originals) {
        originals.phase.collect { phase ->
            if (phase is SharedScreenshotsViewModel.Phase.Ask) {
                originals.asked()
                question.launch(IntentSenderRequest.Builder(phase.request).build())
            } else if (!quiet()) when (originals.takeResult()) {
                SharedScreenshots.Result.MOVED -> Toast.makeText(context, R.string.share_original_trashed, Toast.LENGTH_SHORT).show()
                SharedScreenshots.Result.COPY -> Toast.makeText(context, R.string.share_original_copy, Toast.LENGTH_LONG).show()
                SharedScreenshots.Result.NOTHING -> {}
            }
        }
    }
}
