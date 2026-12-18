package dev.valnook.designsystem

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.unit.dp

/** What a [FloatingNotice] tells, which picks its colours. */
enum class NoticeTone {
    /** Something the user relies on failed, such as a backup: in the error colours. */
    Failure,

    /** Something in the background did not work and nothing is lost, such as a rate update: in the notice colours. */
    Notice,

    /** A brief confirmation, such as a copy: in a quiet surface colour. */
    Quiet
}

/**
 * A notice that floats over the page for a few seconds. It is opaque in both glass styles and over a glowing page: it
 * is read at a glance and soon gone, so it never lets the page through. A faint shadow sets it off the page. The caller
 * places it and lays out what it says; [onClick], when given, makes the whole notice a button.
 */
@Composable
fun FloatingNotice(tone: NoticeTone, modifier: Modifier = Modifier, shape: Shape = MaterialTheme.shapes.medium,
    onClick: (() -> Unit)? = null, content: @Composable () -> Unit) {
    val (container, onContainer) = noticeColors(tone)
    if (onClick != null) Surface(onClick, modifier, shape = shape, color = container, contentColor = onContainer,
        shadowElevation = NOTICE_SHADOW, content = content)
    else Surface(modifier, shape = shape, color = container, contentColor = onContainer,
        shadowElevation = NOTICE_SHADOW, content = content)
}

/** A [FloatingNotice] with a title and up to three lines of reason, as a failure in the background is told. */
@Composable
fun FloatingNotice(title: String, reason: String, tone: NoticeTone, modifier: Modifier = Modifier,
    onClick: (() -> Unit)? = null) {
    FloatingNotice(tone, modifier, onClick = onClick) {
        Column(Modifier.padding(horizontal = Space.md, vertical = Space.sm)) {
            Text(title, style = MaterialTheme.typography.titleSmall)
            Text(reason, style = MaterialTheme.typography.bodySmall, maxLines = 3)
        }
    }
}

@Composable
private fun noticeColors(tone: NoticeTone): NoticePalette = MaterialTheme.colorScheme.run {
    when (tone) {
        NoticeTone.Failure -> NoticePalette(error, onError)
        NoticeTone.Notice -> LocalNoticePalette.current
        NoticeTone.Quiet -> NoticePalette(surfaceContainerHigh.copy(alpha = 0.96f), onSurfaceVariant)
    }
}

private val NOTICE_SHADOW = 2.dp
