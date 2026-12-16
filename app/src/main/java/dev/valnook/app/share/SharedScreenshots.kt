package dev.valnook.app.share

import android.app.Activity
import android.app.PendingIntent
import android.content.ContentResolver
import android.content.ContentValues
import android.net.Uri
import android.provider.MediaStore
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
 */
internal class SharedScreenshots(private val resolver: ContentResolver) {
    /** [moved]: at least one is in the trash now. [request]: the system's question about those it would not let go unasked. */
    data class Outcome(val moved: Boolean, val request: PendingIntent?)

    private enum class Attempt { MOVED, REFUSED, GONE }

    fun trash(pictures: List<Uri>): Outcome {
        val attempts = pictures.distinct().filter(::isScreenshot).associateWith(::moveToTrash)
        val refused = attempts.filterValues { it == Attempt.REFUSED }.keys
        return Outcome(Attempt.MOVED in attempts.values, if (refused.isEmpty()) null else ask(refused))
    }

    private fun isScreenshot(uri: Uri): Boolean {
        if (uri.scheme != ContentResolver.SCHEME_CONTENT || uri.authority != MediaStore.AUTHORITY) return false
        val folder = try {
            resolver.query(uri, arrayOf(MediaStore.MediaColumns.RELATIVE_PATH), null, null, null)
                ?.use { if (it.moveToFirst()) it.getString(0) else null }
        } catch (_: SecurityException) { null } catch (_: IllegalArgumentException) { null }
        // Pictures/Screenshots/ on most phones, DCIM/Screenshots/ on some.
        return folder?.trimEnd('/')?.substringAfterLast('/').equals("Screenshots", ignoreCase = true)
    }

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
        data class Settled(val moved: Boolean) : Phase
    }

    private var moved = false
    private val state = MutableStateFlow(when (saved.get<String>(PHASE)) {
        null -> Phase.Waiting
        // The answer still comes to the page made again.
        ASKING -> Phase.Asking
        else -> Phase.Settled(false)
    })
    val phase: StateFlow<Phase> = state.asStateFlow()
    /** The user has been told they were moved. */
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
            moved = outcome.moved
            if (outcome.request == null) settle(moved) else state.value = Phase.Ask(outcome.request)
        }
    }

    fun asked() {
        saved[PHASE] = ASKING
        state.value = Phase.Asking
    }

    fun answered(allowed: Boolean) = settle(moved || allowed)

    /** Waits until nothing is under way; true when a screenshot went to the trash. */
    suspend fun settled(): Boolean = (phase.first { it == Phase.Waiting || it is Phase.Settled } as? Phase.Settled)?.moved == true

    /** True once, when a screenshot went to the trash: to tell the user. */
    fun takeMoved(): Boolean {
        if (told || (state.value as? Phase.Settled)?.moved != true) return false
        told = true
        return true
    }

    private fun settle(moved: Boolean) {
        saved[PHASE] = SETTLED
        state.value = Phase.Settled(moved)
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

/** Shows the system's question when there is one, and says when a screenshot has gone; [quiet] leaves saying it to the caller. */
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
            } else if (!quiet() && originals.takeMoved()) {
                Toast.makeText(context, R.string.share_original_trashed, Toast.LENGTH_SHORT).show()
            }
        }
    }
}
