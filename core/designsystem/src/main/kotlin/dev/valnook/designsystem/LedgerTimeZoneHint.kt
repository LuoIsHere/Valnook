package dev.valnook.designsystem

import android.icu.text.TimeZoneNames
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import dev.valnook.core.designsystem.R
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.Locale

/** Formats a UTC offset with the true minus sign, such as "UTC+08:00" or "UTC−05:00". */
fun formatUtcOffset(offset: ZoneOffset): String {
    val total = offset.totalSeconds
    if (total == 0) return "UTC+00:00"
    val sign = if (total < 0) "−" else "+"
    val abs = kotlin.math.abs(total)
    val hours = abs / 3600
    val minutes = (abs % 3600) / 60
    return "UTC$sign${hours.toString().padStart(2, '0')}:${minutes.toString().padStart(2, '0')}"
}

/** Formats a zone short label for hints and dialogs, e.g. "上海（UTC+08:00）" or "Shanghai (UTC+08:00)". */
fun formatLedgerZoneShort(zone: ZoneId, locale: Locale, nowMs: Long = System.currentTimeMillis()): String {
    val offset = formatUtcOffset(zone.rules.getOffset(Instant.ofEpochMilli(nowMs)))
    val city = runCatching {
        TimeZoneNames.getInstance(locale).getExemplarLocationName(zone.id)
    }.getOrNull()?.takeIf { it.isNotBlank() } ?: zone.id.substringAfterLast('/').replace('_', ' ')
    return if (locale.language == "zh") "$city（$offset）" else "$city ($offset)"
}

/** Subtle hint shown under time inputs only when the ledger time zone differs from the device's current zone. */
@Composable
fun LedgerTimeZoneHint(modifier: Modifier = Modifier) {
    val ledgerZone = LocalLedgerZone.current
    val device = deviceZone()
    if (ledgerZone == device) return
    val locale = LocalConfiguration.current.locales[0]
    val label = remember(ledgerZone, locale) { formatLedgerZoneShort(ledgerZone, locale) }
    Text(
        stringResource(R.string.time_zone_edit_hint, label),
        modifier.testTag("ledger-time-zone-hint"),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}
