package dev.valnook.feature.bills

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.valnook.designsystem.*
import dev.valnook.domain.model.BillCategory
import dev.valnook.domain.model.BillCategoryKind
import dev.valnook.domain.model.BillTag
import dev.valnook.domain.repository.BillAccountChoice

/**
 * Picks the category to filter by. It opens on [kind]'s categories and can switch to the other kind. Each top-level
 * category picks itself with its sub-categories; its arrow shows those to pick one alone. Hidden categories are not
 * offered, except the one [selectedId] names. Picking closes the sheet.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable internal fun CategoryFilterSheet(categories: List<BillCategory>, selectedId: Long?, kind: BillCategoryKind,
    onPick: (Long?) -> Unit, onDismiss: () -> Unit) {
    var shownKind by rememberSaveable { mutableStateOf(kind) }
    // The selected sub-category's parent starts open, so the choice is in view.
    var open by rememberSaveable {
        mutableStateOf(setOfNotNull(categories.firstOrNull { it.id == selectedId }?.parentId))
    }
    val groups = remember(categories, shownKind, selectedId) { filterCategoryGroups(categories, shownKind, selectedId) }
    fun pick(id: Long?) { onPick(id); onDismiss() }
    ValnookBottomSheet(onDismiss, Modifier.testTag("bills-category-sheet"),
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        Column(Modifier.padding(horizontal = Space.cardInset), verticalArrangement = Arrangement.spacedBy(Space.sm)) {
            SheetHeader(stringResource(R.string.bills_filter_category)) {
                TextButton({ pick(null) }, Modifier.testTag("bills-category-any"), enabled = selectedId != null) {
                    Text(stringResource(R.string.bills_filter_any_category))
                }
            }
            CapsuleChoiceRow(BillCategoryKind.entries, shownKind, { shownKind = it }, Modifier.fillMaxWidth(),
                optionModifier = { Modifier.testTag("bills-category-kind-${it.name}") }) {
                Text(stringResource(if (it == BillCategoryKind.EXPENSE) R.string.bill_expense else R.string.bill_income))
            }
        }
        LazyColumn(Modifier.fillMaxWidth().padding(top = Space.sm).testTag("bills-category-options"),
            contentPadding = sheetBottomPadding(Space.lg)) {
            groups.forEach { group ->
                val parent = group.parent
                val expanded = parent.id in open && group.children.isNotEmpty()
                item(key = parent.id) {
                    CategoryOption(parent, parent.id == selectedId, child = false, onClick = { pick(parent.id) }) {
                        if (group.children.isNotEmpty()) {
                            val label = stringResource(if (expanded) R.string.bills_filter_hide_subcategories
                                else R.string.bills_filter_show_subcategories)
                            IconButton({ open = if (expanded) open - parent.id else open + parent.id },
                                Modifier.semantics { contentDescription = label }.testTag("bills-category-expand-${parent.id}")) {
                                FaIcon(FaIcons.chevronDown, null, Modifier.size(14.dp).rotate(if (expanded) 180f else 0f),
                                    MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }
                    }
                }
                if (expanded) items(group.children, key = { it.id }) { child ->
                    CategoryOption(child, child.id == selectedId, child = true, onClick = { pick(child.id) }) {}
                }
            }
        }
    }
}

/** One category to pick: its icon and name, a check when it is the one chosen, and [trailing] at the end. */
@Composable private fun CategoryOption(category: BillCategory, selected: Boolean, child: Boolean, onClick: () -> Unit,
    trailing: @Composable () -> Unit) {
    Row(Modifier.fillMaxWidth().heightIn(min = 52.dp).clickable(role = Role.Button, onClick = onClick)
        .semantics { this.selected = selected }.testTag("bills-category-${category.id}")
        .padding(start = if (child) 56.dp else Space.cardInset, end = Space.sm),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Space.md)) {
        CategoryIcon(category.iconKey, category.colorKey, size = if (child) 30.dp else 36.dp, selected = selected)
        Text(categoryName(category), Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis,
            style = if (child) MaterialTheme.typography.bodyMedium else MaterialTheme.typography.bodyLarge)
        if (selected) FaIcon(FaIcons.check, null, Modifier.size(14.dp))
        // Rows line up whether or not they have an arrow.
        Box(Modifier.size(48.dp), contentAlignment = Alignment.Center) { trailing() }
    }
}

/**
 * Picks the sub-account to filter by, listed under its account in the accounts' order and named by both, as the bill
 * account picker names it. Picking closes the sheet.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable internal fun AccountFilterSheet(accounts: List<BillAccountChoice>, selectedId: Long?, onPick: (Long?) -> Unit,
    onDismiss: () -> Unit) {
    fun pick(id: Long?) { onPick(id); onDismiss() }
    // The accounts come in their display order, each account's sub-accounts together.
    val groups = remember(accounts) { accounts.groupBy { it.accountId }.values.toList() }
    ValnookBottomSheet(onDismiss, Modifier.testTag("bills-account-sheet"),
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        SheetHeader(stringResource(R.string.bills_filter_account), Modifier.padding(horizontal = Space.cardInset)) {
            TextButton({ pick(null) }, Modifier.testTag("bills-account-any"), enabled = selectedId != null) {
                Text(stringResource(R.string.bills_filter_any_account))
            }
        }
        LazyColumn(Modifier.fillMaxWidth().testTag("bills-account-options"), contentPadding = sheetBottomPadding(Space.lg)) {
            groups.forEach { group ->
                val first = group.first()
                item(key = "account-${first.accountId}") {
                    Text(first.accountName, Modifier.padding(start = Space.cardInset + 4.dp, top = Space.md, bottom = 2.dp),
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                items(group, key = { it.cashAccountId }) { choice ->
                    val selected = choice.cashAccountId == selectedId
                    Row(Modifier.fillMaxWidth().padding(horizontal = Space.sm).clip(RoundedCornerShape(12.dp))
                        .clickable(role = Role.Button) { pick(choice.cashAccountId) }.semantics { this.selected = selected }
                        .testTag("bills-account-${choice.cashAccountId}").padding(horizontal = Space.sm, vertical = Space.sm),
                        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Space.md)) {
                        AccountAvatar(choice.iconSymbol, choice.iconImageKey, size = 36.dp)
                        Column(Modifier.weight(1f)) {
                            Text(choice.label(), maxLines = 2, overflow = TextOverflow.Ellipsis)
                            Text(choice.currency.code, style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        if (selected) FaIcon(FaIcons.check, null, Modifier.size(14.dp))
                    }
                }
            }
        }
    }
}

/**
 * Picks the tags to filter by: any number of them (a bill with any one is listed), or bills without tags, which
 * excludes the rest. Hidden tags are offered too, as older bills still have them. A tap applies at once; the sheet
 * stays open for more.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable internal fun TagFilterSheet(tags: List<BillTag>, filter: BillFilter, onToggle: (Long) -> Unit,
    onUntagged: (Boolean) -> Unit, onClear: () -> Unit, onDismiss: () -> Unit) {
    val any = filter.tagIds.isEmpty() && !filter.untagged
    ValnookBottomSheet(onDismiss, Modifier.testTag("bills-tag-sheet"),
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        SheetHeader(stringResource(R.string.bill_tags), Modifier.padding(horizontal = Space.cardInset)) {
            TextButton(onClear, Modifier.testTag("bills-tag-any"), enabled = !any) {
                Text(stringResource(R.string.bills_filter_any_tag))
            }
        }
        LazyColumn(Modifier.fillMaxWidth().testTag("bills-tag-options"), contentPadding = sheetBottomPadding(Space.lg)) {
            item(key = "untagged") {
                TagOption(stringResource(R.string.bills_filter_untagged), null, filter.untagged, "bills-tag-untagged") {
                    onUntagged(!filter.untagged)
                }
            }
            items(tags, key = { it.id }) { tag ->
                TagOption("#" + tag.name + if (tag.hidden) " · " + stringResource(R.string.bill_category_hidden) else "",
                    tag.colorKey, tag.id in filter.tagIds, "bills-tag-${tag.id}") { onToggle(tag.id) }
            }
            if (tags.isEmpty()) item(key = "none") {
                Text(stringResource(R.string.bills_filter_no_tags), Modifier.padding(Space.cardInset),
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

/** One choice in the tag filter: the tag's colour (none for "without tags"), its name, and a check when chosen. */
@Composable private fun TagOption(label: String, colorKey: String?, selected: Boolean, tag: String, onClick: () -> Unit) {
    val rowBg = if (selected) MaterialTheme.colorScheme.onSurface.copy(alpha = 0.06f) else Color.Transparent
    Row(Modifier.fillMaxWidth().heightIn(min = 52.dp).padding(horizontal = Space.sm).clip(RoundedCornerShape(12.dp))
        .background(rowBg)
        .clickable(role = Role.Checkbox, onClick = onClick).semantics { this.selected = selected }.testTag(tag)
        .padding(horizontal = Space.sm), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Space.md)) {
        Box(Modifier.size(20.dp), contentAlignment = Alignment.Center) { if (colorKey != null) TagColorDot(colorKey) }
        Text(label, Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
        if (selected) FaIcon(FaIcons.check, null, Modifier.size(14.dp))
    }
}
