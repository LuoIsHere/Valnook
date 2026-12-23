package dev.valnook.feature.settings

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.valnook.designsystem.BackButton
import dev.valnook.designsystem.FaIcon
import dev.valnook.designsystem.FaIcons
import dev.valnook.designsystem.GlassCard
import dev.valnook.designsystem.PageFailure
import dev.valnook.designsystem.PageLoading
import dev.valnook.designsystem.RowChevron
import dev.valnook.designsystem.Space
import dev.valnook.designsystem.SyncTopBarScrolled
import dev.valnook.designsystem.ValnookDialog
import dev.valnook.designsystem.glassCardItems
import dev.valnook.designsystem.pageContentPadding
import java.time.ZoneId

/** Settings host for the ledger time zone picker; confirms before applying and returns when saved. */
@Composable
fun LedgerTimeZoneSettingsScreen(
    vm: SettingsViewModel,
    onSaved: () -> Unit,
    onTitleChange: (String?) -> Unit = {},
) {
    val state by vm.state.collectAsStateWithLifecycle()
    if (!state.loaded) {
        if (state.loadFailed) PageFailure(stringResource(R.string.settings_load_failed), vm::reload) else PageLoading()
        return
    }
    var pendingSave by remember { mutableStateOf(false) }
    LaunchedEffect(state.saved, pendingSave) {
        if (pendingSave && state.saved && !state.busy) {
            pendingSave = false
            onSaved()
        }
    }
    val currentId = state.savedSettings.ledgerTimeZone.ifBlank { currentDeviceTimeZoneId() }
    val unrecognized = state.savedSettings.ledgerTimeZone.isNotBlank() &&
        runCatching { ZoneId.of(state.savedSettings.ledgerTimeZone) }.isFailure
    LedgerTimeZonePicker(
        selectedZoneId = if (unrecognized) currentDeviceTimeZoneId() else canonicalTimeZoneId(currentId),
        onSelect = { chosen ->
            pendingSave = true
            vm.saveLedgerTimeZone(chosen)
        },
        confirmChange = true,
        hostInGlassPage = true,
        busy = state.busy,
        errorText = state.error?.let { settingsErrorMessage(it) },
        onTitleChange = onTitleChange,
    )
}

/**
 * Shared two-level time zone picker used in Settings ([hostInGlassPage] = true, [confirmChange] = true)
 * and Onboarding ([hostInGlassPage] = false, [confirmChange] = false).
 */
@Composable
fun LedgerTimeZonePicker(
    selectedZoneId: String,
    onSelect: (String) -> Unit,
    modifier: Modifier = Modifier,
    confirmChange: Boolean = false,
    hostInGlassPage: Boolean = true,
    onBack: () -> Unit = {},
    busy: Boolean = false,
    errorText: String? = null,
    activeRegionCode: String? = null,
    onActiveRegionChange: ((String?) -> Unit)? = null,
    onTitleChange: (String?) -> Unit = {},
) {
    val locale = LocalConfiguration.current.locales[0]
    val chinese = locale.language == "zh"
    val nowMs = remember { System.currentTimeMillis() }
    val directory = remember(locale) { loadTimeZoneDirectory(locale, nowMs) }
    val deviceId = remember { currentDeviceTimeZoneId() }
    val deviceEntry = remember(deviceId, locale) { describeTimeZone(deviceId, locale, nowMs) }
    val canonicalSelected = remember(selectedZoneId) { canonicalTimeZoneId(selectedZoneId.ifBlank { deviceId }) }

    var query by rememberSaveable { mutableStateOf("") }
    var internalRegionCode by rememberSaveable { mutableStateOf<String?>(null) }
    val currentRegionCode = if (onActiveRegionChange != null) activeRegionCode else internalRegionCode
    val setRegionCode: (String?) -> Unit = { code ->
        if (onActiveRegionChange != null) onActiveRegionChange(code) else internalRegionCode = code
    }
    var pendingZone by remember { mutableStateOf<TimeZoneEntry?>(null) }

    val activeRegion = currentRegionCode?.let { code -> directory.regions.firstOrNull { it.code == code } }
    val regionTitle = activeRegion?.let { stringResource(R.string.tz_region_zones_title, it.name) }
    SideEffect { onTitleChange(regionTitle) }
    DisposableEffect(onTitleChange) { onDispose { onTitleChange(null) } }
    BackHandler(enabled = activeRegion != null) { setRegionCode(null) }

    val searching = query.isNotBlank()
    val searchResults = remember(directory, query) { if (searching) directory.search(query) else emptyList() }
    val listState = rememberLazyListState()
    var initialScrolled by rememberSaveable { mutableStateOf(false) }

    LaunchedEffect(directory, canonicalSelected) {
        if (!initialScrolled && currentRegionCode == null && !searching) {
            initialScrolled = true
            val index = directory.regionOf(canonicalSelected)?.let { directory.regions.indexOf(it) } ?: -1
            // Items before region rows: desc, search, optional error, device, region-header.
            val headerCount = if (errorText != null) 5 else 4
            if (index >= 0) listState.scrollToItem(headerCount + index)
        }
    }

    val handleBack: () -> Unit = { if (activeRegion != null) setRegionCode(null) else onBack() }

    val choose: (TimeZoneEntry) -> Unit = { entry ->
        if (!busy) {
            when {
                entry.id == canonicalSelected -> if (!confirmChange) onSelect(entry.id)
                confirmChange -> pendingZone = entry
                else -> onSelect(entry.id)
            }
        }
    }

    val containerModifier = if (hostInGlassPage) modifier.fillMaxSize().imePadding()
    else modifier.fillMaxSize()
        .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal + WindowInsetsSides.Bottom))
        .imePadding()
    val listPadding = if (hostInGlassPage) pageContentPadding() else PaddingValues(horizontal = Space.md, vertical = Space.sm)

    Column(containerModifier) {
        PickerHeader(hostInGlassPage, activeRegion, handleBack)
        if (activeRegion != null) {
            RegionZonesList(activeRegion, canonicalSelected, listPadding, choose)
        } else {
            RegionDirectoryList(
                directory = directory,
                deviceEntry = deviceEntry,
                deviceId = deviceId,
                canonicalSelected = canonicalSelected,
                chinese = chinese,
                query = query,
                onQueryChange = { query = it },
                searchResults = searchResults,
                listState = listState,
                listPadding = listPadding,
                errorText = errorText,
                onOpenRegion = { setRegionCode(it.code) },
                onChoose = choose,
            )
        }
    }

    pendingZone?.let { target ->
        TimeZoneConfirmDialog(
            zoneLabel = target.shortLabel(chinese),
            busy = busy,
            onConfirm = {
                val id = target.id
                pendingZone = null
                onSelect(id)
            },
            onDismiss = { if (!busy) pendingZone = null },
        )
    }
}

@Composable
private fun PickerHeader(hostInGlassPage: Boolean, activeRegion: TimeZoneRegion?, onBack: () -> Unit) {
    if (!hostInGlassPage) {
        Row(Modifier.fillMaxWidth().padding(horizontal = Space.xs, vertical = Space.xs),
            verticalAlignment = Alignment.CenterVertically) {
            BackButton(stringResource(R.string.tz_back), onBack)
            Text(
                if (activeRegion != null) stringResource(R.string.tz_region_zones_title, activeRegion.name)
                else stringResource(R.string.settings_ledger_time_zone),
                style = MaterialTheme.typography.titleLarge,
            )
        }
    }
}

@Composable
private fun RegionZonesList(
    region: TimeZoneRegion,
    selectedId: String,
    listPadding: PaddingValues,
    onChoose: (TimeZoneEntry) -> Unit,
) {
    val zoneListState = rememberLazyListState()
    SyncTopBarScrolled(zoneListState)
    LazyColumn(Modifier.fillMaxSize().testTag("tz-zone-list"), state = zoneListState, contentPadding = listPadding,
        verticalArrangement = Arrangement.spacedBy(Space.sm)) {
        item("zones") {
            GlassCard {
                region.zones.forEachIndexed { index, entry ->
                    if (index > 0) HorizontalDivider(Modifier.padding(horizontal = Space.cardInset))
                    ZoneRow(entry.city, entry.detailLine(), entry.id == selectedId,
                        Modifier.testTag("tz-zone-${entry.id}")) { onChoose(entry) }
                }
            }
        }
    }
}

@Composable
private fun RegionDirectoryList(
    directory: TimeZoneDirectory,
    deviceEntry: TimeZoneEntry,
    deviceId: String,
    canonicalSelected: String,
    chinese: Boolean,
    query: String,
    onQueryChange: (String) -> Unit,
    searchResults: List<TimeZoneEntry>,
    listState: LazyListState,
    listPadding: PaddingValues,
    errorText: String?,
    onOpenRegion: (TimeZoneRegion) -> Unit,
    onChoose: (TimeZoneEntry) -> Unit,
) {
    val searching = query.isNotBlank()
    SyncTopBarScrolled(listState)
    // Pieces of glassCardItems must meet seamlessly without list-level vertical spacing.
    LazyColumn(Modifier.fillMaxSize().testTag("tz-list"), state = listState, contentPadding = listPadding) {
        item("desc") {
            Column(Modifier.padding(horizontal = Space.xs), verticalArrangement = Arrangement.spacedBy(Space.xs)) {
                Text(stringResource(R.string.tz_intro_ledger), style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                Text(stringResource(R.string.tz_intro_ops), style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        item("search") {
            OutlinedTextField(
                value = query,
                onValueChange = onQueryChange,
                modifier = Modifier.fillMaxWidth().padding(top = Space.sm).testTag("tz-search"),
                singleLine = true,
                placeholder = { Text(stringResource(R.string.tz_search_hint)) },
                leadingIcon = { FaIcon(FaIcons.search, null, Modifier.size(16.dp)) },
                trailingIcon = if (query.isNotEmpty()) {
                    { IconButton({ onQueryChange("") }) { FaIcon(FaIcons.xmark, null, Modifier.size(16.dp)) } }
                } else null,
            )
        }
        if (errorText != null) {
            item("error") {
                Text(errorText, Modifier.padding(start = Space.xs, top = Space.sm, end = Space.xs).testTag("tz-error"),
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
            }
        }
        if (searching) {
            if (searchResults.isEmpty()) {
                item("empty") {
                    Text(stringResource(R.string.tz_no_match),
                        Modifier.padding(start = Space.xs, top = Space.sm + Space.md, end = Space.xs, bottom = Space.md)
                            .testTag("tz-empty"),
                        style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            } else {
                item("results") {
                    GlassCard(Modifier.padding(top = Space.sm)) {
                        searchResults.forEachIndexed { index, entry ->
                            if (index > 0) HorizontalDivider(Modifier.padding(horizontal = Space.cardInset))
                            ZoneRow(entry.city, entry.searchDetailLine(), entry.id == canonicalSelected,
                                Modifier.testTag("tz-zone-${entry.id}")) { onChoose(entry) }
                        }
                    }
                }
            }
        } else {
            item("device") {
                GlassCard(Modifier.padding(top = Space.sm)) {
                    ZoneRow(
                        title = stringResource(R.string.tz_device_current),
                        subtitle = deviceEntry.summaryLabel(chinese),
                        selected = canonicalSelected == deviceId,
                        modifier = Modifier.testTag("tz-device-current"),
                        onClick = { onChoose(deviceEntry) },
                    )
                }
            }
            item("region-header") {
                Column(Modifier.padding(top = Space.sm)) {
                    SettingsSectionTitle(stringResource(R.string.tz_section_regions))
                }
            }
            glassCardItems(
                items = directory.regions,
                key = { it.code },
                name = "region",
                gap = Space.sm,
                divider = { HorizontalDivider(Modifier.padding(horizontal = Space.cardInset)) },
            ) { region ->
                val single = region.zones.singleOrNull()
                RegionRow(
                    name = region.name,
                    range = region.offsetRangeText(chinese),
                    selected = single?.id == canonicalSelected,
                    hasChildren = single == null,
                    modifier = Modifier.testTag("tz-region-${region.code}"),
                ) {
                    if (single != null) onChoose(single) else onOpenRegion(region)
                }
            }
            item("bottom-space") { Spacer(Modifier.height(Space.sm * 2)) }
        }
    }
}

@Composable
private fun TimeZoneConfirmDialog(zoneLabel: String, busy: Boolean, onConfirm: () -> Unit, onDismiss: () -> Unit) {
    ValnookDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.tz_confirm_title)) },
        text = { Text(stringResource(R.string.tz_confirm_body, zoneLabel)) },
        confirmButton = {
            TextButton(onClick = onConfirm, enabled = !busy, modifier = Modifier.testTag("tz-confirm-yes")) {
                Text(stringResource(R.string.tz_confirm_action))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss, enabled = !busy, modifier = Modifier.testTag("tz-confirm-cancel")) {
                Text(stringResource(R.string.tz_confirm_cancel))
            }
        },
    )
}

@Composable
private fun RegionRow(
    name: String,
    range: String,
    selected: Boolean,
    hasChildren: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    Row(
        modifier.fillMaxWidth().heightIn(min = 52.dp).clip(RoundedCornerShape(12.dp))
            .clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = Space.cardInset, vertical = Space.sm),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(name, style = MaterialTheme.typography.titleMedium)
            Text(range, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        when {
            selected -> FaIcon(FaIcons.check, null, Modifier.size(16.dp), MaterialTheme.colorScheme.primary)
            hasChildren -> RowChevron()
        }
    }
}

@Composable
private fun ZoneRow(
    title: String,
    subtitle: String,
    selected: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    Row(
        modifier.fillMaxWidth().heightIn(min = 52.dp).clip(RoundedCornerShape(12.dp))
            .clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = Space.cardInset, vertical = Space.sm),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(title, style = MaterialTheme.typography.titleMedium)
            Text(subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        if (selected) FaIcon(FaIcons.check, null, Modifier.size(16.dp), MaterialTheme.colorScheme.primary)
    }
}
