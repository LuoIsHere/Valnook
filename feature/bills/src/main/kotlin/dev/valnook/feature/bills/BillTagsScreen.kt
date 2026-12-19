package dev.valnook.feature.bills

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import dev.valnook.designsystem.*
import dev.valnook.domain.model.*
import dev.valnook.domain.repository.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.launch
import java.util.UUID

/** The tag being edited: a new one when [id] is null. */
data class TagDraft(val id: Long?, val revision: Long?, val name: String, val colorKey: String)

data class BillTagsState(
    val tags: List<BillTag> = emptyList(),
    /** Bills still in place with each tag; a tag no bill has is absent. */
    val usage: Map<Long, Int> = emptyMap(),
    val loaded: Boolean = false,
    val arranging: Boolean = false,
    val busy: Boolean = false,
    val error: ErrorCode? = null,
)

class BillTagsViewModel(bills: BillRepository, private val commands: FinancialCommands) : ViewModel() {
    private val ui = MutableStateFlow(BillTagsState())
    val state: StateFlow<BillTagsState> = combine(bills.observeTags(), bills.observeTagUsage(), ui) { tags, usage, u ->
        u.copy(tags = tags, usage = usage, loaded = true)
    }.stateIn(viewModelScope, SharingStarted.Eagerly, BillTagsState())

    fun arrange(on: Boolean) { ui.value = ui.value.copy(arranging = on) }

    private fun run(command: FinancialCommand, after: () -> Unit = {}) {
        if (ui.value.busy) return
        ui.value = ui.value.copy(busy = true, error = null)
        viewModelScope.launch {
            try { commands.execute(command); ui.value = ui.value.copy(busy = false); after() }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (error: DomainException) { ui.value = ui.value.copy(busy = false, error = error.code) }
            catch (_: Exception) { ui.value = ui.value.copy(busy = false, error = ErrorCode.FORMAT) }
        }
    }

    fun save(draft: TagDraft, after: () -> Unit) {
        if (!BillTagRules.validName(draft.name)) { ui.value = ui.value.copy(error = ErrorCode.NAME); return }
        run(SaveBillTag(UUID.randomUUID().toString(), draft.id, draft.revision, draft.name, draft.colorKey), after)
    }

    fun setHidden(tag: BillTag, hidden: Boolean) = run(SetBillTagHidden(UUID.randomUUID().toString(), tag.id, tag.revision, hidden))

    fun reorder(orderedIds: List<Long>) = run(ReorderBillTags(UUID.randomUUID().toString(), orderedIds))

    fun delete(draft: TagDraft, after: () -> Unit) {
        run(DeleteBillTag(UUID.randomUUID().toString(), draft.id ?: return, draft.revision ?: return), after)
    }

    fun merge(draft: TagDraft, into: Long, after: () -> Unit) {
        run(MergeBillTag(UUID.randomUUID().toString(), draft.id ?: return, draft.revision ?: return, into), after)
    }

    fun clearError() { ui.value = ui.value.copy(error = null) }
}

/** What the tags page puts in the title bar: adding a tag. */
data class BillTagsToolbarState(val add: () -> Unit)

/** The sentence for a tag error; a name that cannot be a tag says what a name may hold. */
@Composable internal fun tagErrorText(code: ErrorCode): String =
    if (code == ErrorCode.NAME) stringResource(R.string.bill_tag_name_invalid) else errorText(code.name)

/**
 * Settings > Bill tags: every tag in the user's order with how many bills have it. A tag can be renamed, recoloured,
 * hidden, merged into another or deleted; deleting or merging never deletes a bill. [onViewBills] opens a tag's bills;
 * null leaves that out.
 */
@Composable fun BillTagsScreen(vm: BillTagsViewModel, onToolbar: (BillTagsToolbarState?) -> Unit = {},
    onViewBills: ((Long) -> Unit)? = null) {
    val state by vm.state.collectAsStateWithLifecycle()
    var editing by remember { mutableStateOf<TagDraft?>(null) }
    fun create() { vm.clearError(); editing = TagDraft(null, null, "", BillTagRules.nextColor(state.tags.size)) }
    DisposableEffect(Unit) {
        onToolbar(BillTagsToolbarState { create() })
        onDispose { onToolbar(null) }
    }
    if (!state.loaded) { PageLoading(); return }
    val lineHeight = with(LocalDensity.current) { MaterialTheme.typography.bodyLarge.lineHeight.toDp() }
    val sortRowHeight = maxOf(48.dp, lineHeight + 20.dp) + 1.dp
    val byKey = state.tags.associateBy { it.id.toString() }
    LazyColumn(Modifier.fillMaxSize().testTag("bill-tags"), contentPadding = pageContentPadding(),
        verticalArrangement = Arrangement.spacedBy(Space.md)) {
        if (state.tags.isEmpty()) {
            item {
                GlassCard(Modifier.testTag("bill-tags-empty")) {
                    Column(Modifier.padding(Space.cardInset), verticalArrangement = Arrangement.spacedBy(Space.sm)) {
                        Text(stringResource(R.string.bill_tags_empty), style = MaterialTheme.typography.bodyMedium)
                        TextButton(::create, Modifier.testTag("bill-tags-create")) { Text(stringResource(R.string.bill_tag_new)) }
                    }
                }
            }
            return@LazyColumn
        }
        item {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(stringResource(R.string.bill_tags_hint), Modifier.weight(1f), style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                if (state.tags.size > 1) TextButton({ vm.arrange(!state.arranging) }, Modifier.testTag("bill-tags-arrange")) {
                    Text(stringResource(if (state.arranging) R.string.bill_done else R.string.bill_arrange))
                }
            }
        }
        state.error?.takeIf { editing == null }?.let { item { HintMessage(tagErrorText(it), isError = true) } }
        if (state.arranging) item {
            GlassCard {
                ReorderList(state.tags.map { ReorderItem(it.id.toString(), it.name) }, { keys -> vm.reorder(keys.map(String::toLong)) },
                    stringResource(R.string.bill_arrange), stringResource(R.string.bill_move_up), stringResource(R.string.bill_move_down),
                    Modifier.height(sortRowHeight * state.tags.size - 1.dp),
                    leadingContent = { item -> byKey[item.key]?.let { TagColorDot(it.colorKey) } }, dividerInset = 44.dp)
            }
        } else item {
            GlassCard(Modifier.testTag("bill-tags-list")) {
                state.tags.forEachIndexed { index, tag ->
                    if (index > 0) FormDivider()
                    TagLine(tag, state.usage[tag.id] ?: 0, onOpen = {
                        vm.clearError(); editing = TagDraft(tag.id, tag.revision, tag.name, tag.colorKey)
                    }, onToggleHidden = { vm.setHidden(tag, !tag.hidden) })
                }
            }
        }
    }
    editing?.let { draft ->
        TagEditor(draft, state, onSave = { vm.save(it) { editing = null } },
            onDelete = { vm.delete(draft) { editing = null } },
            onMerge = { into -> vm.merge(draft, into) { editing = null } },
            onViewBills = onViewBills?.let { open -> { open(draft.id!!); editing = null } },
            onDismiss = { editing = null; vm.clearError() })
    }
}

@Composable private fun TagLine(tag: BillTag, usage: Int, onOpen: () -> Unit, onToggleHidden: () -> Unit) {
    Row(Modifier.fillMaxWidth().clickable(role = Role.Button, onClick = onOpen)
        .padding(start = 16.dp, end = 4.dp, top = 8.dp, bottom = 8.dp).testTag("bill-tag-line-${tag.id}"),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Space.md)) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            TagPill(tag.name, tag.colorKey)
            Text(pluralStringResource(R.plurals.bill_tag_usage, usage, usage) +
                if (tag.hidden) " · " + stringResource(R.string.bill_category_hidden) else "",
                style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        val hideLabel = stringResource(if (tag.hidden) R.string.bill_category_show else R.string.bill_category_hide)
        IconButton(onToggleHidden, Modifier.semantics { contentDescription = hideLabel }.testTag("bill-tag-hide-${tag.id}")) {
            FaIcon(if (tag.hidden) FaIcons.eyeSlash else FaIcons.eye, null, Modifier.size(16.dp),
                MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

/** Name and colour of a tag; an existing one can also open its bills, be merged into another or be deleted. */
@Composable private fun TagEditor(initial: TagDraft, state: BillTagsState, onSave: (TagDraft) -> Unit, onDelete: () -> Unit,
    onMerge: (Long) -> Unit, onViewBills: (() -> Unit)?, onDismiss: () -> Unit) {
    var draft by remember(initial) { mutableStateOf(initial) }
    var confirm by remember(initial) { mutableStateOf<String?>(null) }
    val usage = draft.id?.let { state.usage[it] } ?: 0
    ValnookDialog(onDismissRequest = { if (!state.busy) onDismiss() }, modifier = Modifier.testTag("bill-tag-editor"),
        title = { Text(stringResource(if (draft.id == null) R.string.bill_tag_new else R.string.bill_tag_edit)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(Space.md)) {
                GlassTextField(draft.name, { draft = draft.copy(name = it.take(BillTagRules.MAX_NAME_LENGTH * 2)) },
                    stringResource(R.string.bill_category_name), Modifier.fillMaxWidth().testTag("bill-tag-name"))
                Text(stringResource(R.string.bill_category_color), style = MaterialTheme.typography.bodySmall)
                BillColorRow(draft.colorKey) { draft = draft.copy(colorKey = it) }
                if (draft.id != null) {
                    Text(pluralStringResource(R.plurals.bill_tag_usage, usage, usage), style = MaterialTheme.typography.bodySmall)
                    Row(horizontalArrangement = Arrangement.spacedBy(Space.xs)) {
                        if (onViewBills != null && usage > 0)
                            TextButton(onViewBills, Modifier.testTag("bill-tag-view")) { Text(stringResource(R.string.bill_tag_view_bills)) }
                        if (state.tags.size > 1) TextButton({ confirm = "merge" }, Modifier.testTag("bill-tag-merge"),
                            enabled = !state.busy) { Text(stringResource(R.string.bill_tag_merge)) }
                    }
                }
                if (confirm == null) state.error?.let { HintMessage(tagErrorText(it), isError = true) }
            }
        },
        confirmButton = {
            TextButton({ onSave(draft) }, Modifier.testTag("bill-tag-save"), enabled = !state.busy && draft.name.isNotBlank()) {
                Text(stringResource(R.string.bill_save))
            }
        },
        dismissButton = {
            if (draft.id != null) ValnookTextButton(stringResource(R.string.bill_delete), { confirm = "delete" },
                Modifier.testTag("bill-tag-delete"), enabled = !state.busy, danger = true)
            else TextButton({ if (!state.busy) onDismiss() }) { Text(stringResource(R.string.bill_cancel)) }
        })
    val saved = state.tags.firstOrNull { it.id == draft.id }
    when (confirm) {
        "delete" -> ValnookDialog(onDismissRequest = { if (!state.busy) confirm = null },
            modifier = Modifier.testTag("bill-tag-delete-dialog"),
            title = { Text(stringResource(R.string.bill_tag_delete_title)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(Space.sm)) {
                    Text(if (usage == 0) stringResource(R.string.bill_tag_delete_unused)
                        else pluralStringResource(R.plurals.bill_tag_delete_confirm, usage, usage, saved?.name ?: draft.name))
                    state.error?.let { HintMessage(tagErrorText(it), isError = true) }
                }
            },
            confirmButton = {
                ValnookTextButton(stringResource(R.string.bill_delete), onDelete, Modifier.testTag("bill-tag-delete-confirm"),
                    enabled = !state.busy, danger = true)
            },
            dismissButton = { TextButton({ if (!state.busy) confirm = null }) { Text(stringResource(R.string.bill_cancel)) } })
        "merge" -> TagMergeDialog(saved ?: return, usage, state, onMerge, onDismiss = { confirm = null })
    }
}

/** Picks the tag to merge [from] into, then says what happens to its bills before it goes. */
@Composable private fun TagMergeDialog(from: BillTag, usage: Int, state: BillTagsState, onMerge: (Long) -> Unit,
    onDismiss: () -> Unit) {
    var into by remember(from) { mutableStateOf<BillTag?>(null) }
    ValnookDialog(onDismissRequest = { if (!state.busy) onDismiss() }, modifier = Modifier.testTag("bill-tag-merge-dialog"),
        title = { Text(stringResource(R.string.bill_tag_merge)) },
        text = {
            Column(Modifier.heightIn(max = 420.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(Space.sm)) {
                Column(Modifier.selectableGroup()) {
                    state.tags.filter { it.id != from.id }.forEach { target ->
                        RadioRow(target.name, into?.id == target.id, { into = target },
                            Modifier.testTag("bill-tag-merge-into-${target.id}"), contentPadding = PaddingValues(vertical = 2.dp)) {
                            TagColorDot(target.colorKey)
                        }
                    }
                }
                into?.let { target ->
                    val message = if (usage == 0) stringResource(R.string.bill_tag_merge_confirm_unused, from.name)
                    else pluralStringResource(R.plurals.bill_tag_merge_confirm, usage, from.name, usage, target.name)
                    Text(message, Modifier.testTag("bill-tag-merge-summary"), maxLines = 6,
                        overflow = TextOverflow.Ellipsis)
                }
                state.error?.let { HintMessage(tagErrorText(it), isError = true) }
            }
        },
        confirmButton = {
            TextButton({ into?.let { onMerge(it.id) } }, Modifier.testTag("bill-tag-merge-confirm"),
                enabled = into != null && !state.busy) { Text(stringResource(R.string.bill_tag_merge_action)) }
        },
        dismissButton = { TextButton({ if (!state.busy) onDismiss() }) { Text(stringResource(R.string.bill_cancel)) } })
}
