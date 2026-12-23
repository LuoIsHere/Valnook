package dev.valnook.feature.bills

import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.valnook.designsystem.*
import dev.valnook.domain.model.BillTag
import dev.valnook.domain.model.BillTagRules
import dev.valnook.domain.model.ErrorCode
import java.text.Normalizer
import java.util.Locale

/**
 * Names compared as the app stores them apart: full and half width alike, case ignored, runs of spaces as one. Only
 * for finding tags here; the database decides what clashes.
 */
internal fun tagKey(name: String): String =
    Normalizer.normalize(name.trim(), Normalizer.Form.NFKC).lowercase(Locale.ROOT).replace(Regex("\\s+"), " ")

/** "#..." being typed at the end of a note, with the "#" in either width. */
private val TAG_QUERY = Regex("(^|\\s)[#\uFF03]([^\\s#\uFF03,\uFF0C\u3001]{0,${BillTagRules.MAX_NAME_LENGTH}})$")

/** What follows a "#" typed at the end of [note], possibly nothing; null when the note does not end in one. */
internal fun tagQuery(note: String): String? = TAG_QUERY.find(note)?.groupValues?.get(2)

/** [note] without the "#..." at its end, and without the spaces left before it. */
internal fun noteWithoutTagQuery(note: String): String =
    TAG_QUERY.find(note)?.let { note.substring(0, it.range.first).trimEnd() } ?: note

/** The tags among [tags] whose names hold [query], in their own order; hidden ones only when [withHidden]. */
internal fun matchingTags(tags: List<BillTag>, query: String, withHidden: Boolean = false): List<BillTag> {
    val key = tagKey(query)
    return tags.filter { (withHidden || !it.hidden) && tagKey(it.name).contains(key) }
}

/** Whether [query] can be a new tag: a name a tag may have that no tag, hidden or not, has already. */
internal fun canCreateTag(tags: List<BillTag>, query: String): Boolean =
    BillTagRules.validName(query) && tags.none { tagKey(it.name) == tagKey(query) }

/**
 * The "#" at the end of the note box, opening the tag sheet; in the theme's accent once the bill has tags, and read
 * out with how many.
 */
@Composable internal fun TagNoteButton(selected: Int, onClick: () -> Unit) {
    val label = if (selected == 0) stringResource(R.string.bill_tags) else stringResource(R.string.bill_tags_selected, selected)
    Box(Modifier.size(28.dp).clip(RoundedCornerShape(8.dp)).clickable(role = Role.Button, onClick = onClick)
        .semantics { contentDescription = label }.testTag("bill-tags-open"), contentAlignment = Alignment.Center) {
        FaIcon(FaIcons.hashtag, null, Modifier.size(14.dp),
            if (selected > 0) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

/**
 * The low row under the note. While "#..." is typed at the end of the note: the tags that match it and, if none has
 * that name, making it. Otherwise the bill's tags first (a tap opens the sheet, so none is taken off by mistake), then
 * the notes used before.
 */
@Composable internal fun NoteSuggestionRow(
    note: String,
    tags: List<BillTag>,
    selectedTags: List<BillTag>,
    recentNotes: List<String>,
    tagError: ErrorCode?,
    onPickTagFromNote: (BillTag) -> Unit,
    onCreateTagFromNote: (String) -> Unit,
    onSelectRecentNote: (String) -> Unit,
    onOpenTags: () -> Unit,
) {
    val query = tagQuery(note)
    Row(Modifier.fillMaxWidth().height(22.dp).horizontalScroll(rememberScrollState()).padding(horizontal = 16.dp)
        .testTag("bill-note-suggestions"),
        horizontalArrangement = Arrangement.spacedBy(Space.md), verticalAlignment = Alignment.CenterVertically) {
        if (query != null) {
            val selected = selectedTags.map { it.id }.toSet()
            matchingTags(tags, query).filter { it.id !in selected }.forEach { tag ->
                TagPill(tag.name, tag.colorKey, Modifier.testTag("bill-note-tag-${tag.id}"),
                    onClick = { onPickTagFromNote(tag) })
            }
            if (query.isNotEmpty() && canCreateTag(tags, query) && selected.size < BillTagRules.MAX_PER_BILL)
                SuggestionText(stringResource(R.string.bill_tag_create, query.trim()), "bill-note-tag-create") {
                    onCreateTagFromNote(query.trim())
                }
            tagError?.let { Text(tagErrorText(it), style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.error, maxLines = 1) }
        } else {
            selectedTags.forEach { tag ->
                TagPill(tag.name, tag.colorKey, Modifier.testTag("bill-selected-tag-${tag.id}"), onClick = onOpenTags)
            }
            recentNotes.filter { it != note }.forEach { recent ->
                SuggestionText(recent, "bill-recent-note") { onSelectRecentNote(recent) }
            }
        }
    }
}

@Composable private fun SuggestionText(text: String, tag: String, onClick: () -> Unit) {
    Text(text, Modifier.widthIn(max = 160.dp).clip(RoundedCornerShape(6.dp)).clickable(onClick = onClick)
        .padding(horizontal = 4.dp).testTag(tag), style = MaterialTheme.typography.labelSmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
}

/**
 * Choosing the bill's tags: every tag in the user's order, filtered by what is typed, with making a new one when no
 * tag has that name. A tap puts a tag on or takes it off at once. A hidden tag shows only while the bill has it, and
 * once taken off cannot be chosen again. [onManageTags] opens the tags page; null leaves the link out (entries that
 * cannot open other pages).
 */
@OptIn(ExperimentalLayoutApi::class, ExperimentalMaterial3Api::class)
@Composable internal fun BillTagSheet(
    tags: List<BillTag>,
    selectedTags: List<BillTag>,
    tagBusy: Boolean,
    tagError: ErrorCode?,
    onToggle: (Long) -> Unit,
    onCreate: (String) -> Unit,
    onClearError: () -> Unit,
    onManageTags: (() -> Unit)?,
    onDismiss: () -> Unit,
) {
    var query by rememberSaveable { mutableStateOf("") }
    val selected = selectedTags.map { it.id }.toSet()
    val full = selected.size >= BillTagRules.MAX_PER_BILL
    ValnookBottomSheet(onDismiss, Modifier.testTag("bill-tag-sheet")) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 20.dp).padding(bottom = 16.dp),
            verticalArrangement = Arrangement.spacedBy(Space.md)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(stringResource(R.string.bill_tags), Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                TextButton(onDismiss, Modifier.testTag("bill-tag-sheet-done")) { Text(stringResource(R.string.bill_done)) }
            }
            GlassTextField(query, { query = it.take(BillTagRules.MAX_NAME_LENGTH * 2); onClearError() },
                stringResource(R.string.bill_tags_search), Modifier.fillMaxWidth().testTag("bill-tag-query"))
            if (tags.isEmpty()) Text(stringResource(R.string.bill_tags_intro), style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
            val shown = matchingTags(tags, query, withHidden = true).filter { !it.hidden || it.id in selected }
            // A long list scrolls inside the sheet instead of pushing the rest out of it.
            val dark = MaterialTheme.colorScheme.background.luminance() < 0.5f
            FlowRow(Modifier.heightIn(max = 280.dp).verticalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(Space.sm)) {
                shown.forEach { tag ->
                    val on = tag.id in selected
                    val color = billColor(tag.colorKey)
                    ValnookFilterChip(
                        selected = on,
                        onClick = { onToggle(tag.id) },
                        label = { Text("#" + tag.name, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                        modifier = Modifier.testTag("bill-tag-chip-${tag.id}"),
                        enabled = on || (!full && !tag.hidden),
                        leadingIcon = { TagColorDot(tag.colorKey, Modifier.size(10.dp)) },
                        trailingIcon = if (on) ({
                            FaIcon(FaIcons.check, null, Modifier.size(12.dp),
                                tint = if (dark) Color(0xFFF2F2F4) else Color(0xFF202023))
                        }) else null,
                        colors = valnookTagChipColors(color),
                        border = valnookFilterChipBorder(
                            enabled = on || (!full && !tag.hidden),
                            selected = on,
                            selectedBorderColor = color,
                        ),
                    )
                }
                if (query.isNotBlank() && canCreateTag(tags, query) && !full)
                    AssistChip({ onCreate(query.trim()); query = "" },
                        { Text(stringResource(R.string.bill_tag_create, query.trim()),
                            maxLines = 1, overflow = TextOverflow.Ellipsis) },
                        Modifier.testTag("bill-tag-create"),
                        enabled = !tagBusy, leadingIcon = { FaIcon(FaIcons.plus, null, Modifier.size(12.dp)) })
            }
            if (full) Text(stringResource(R.string.bill_tags_full), style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
            tagError?.let { HintMessage(tagErrorText(it), isError = true) }
            if (onManageTags != null) TextButton(onManageTags, Modifier.testTag("bill-tags-manage")) {
                Text(stringResource(R.string.bill_tags_manage))
            }
        }
    }
}
