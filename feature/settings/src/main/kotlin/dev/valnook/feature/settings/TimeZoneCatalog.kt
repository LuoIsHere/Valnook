package dev.valnook.feature.settings

import android.icu.text.TimeZoneNames
import android.icu.util.TimeZone as IcuTimeZone
import dev.valnook.designsystem.deviceZone
import dev.valnook.designsystem.formatUtcOffset
import java.text.Collator
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.Locale

/** Pure data entry for one IANA time zone, searchable in both the active locale and English. */
data class TimeZoneEntry(
    val id: String,
    val regionCode: String,
    val regionName: String,
    val regionNameEn: String,
    val city: String,
    val cityEn: String,
    val genericName: String,
    val genericNameEn: String,
    val offsetSeconds: Int,
) {
    val offset: ZoneOffset get() = ZoneOffset.ofTotalSeconds(offsetSeconds)
    val offsetText: String get() = formatUtcOffset(offset)

    /** e.g. "上海（UTC+08:00）" or "Shanghai (UTC+08:00)". */
    fun shortLabel(chinese: Boolean): String = if (chinese) "$city（$offsetText）" else "$city ($offsetText)"

    /** e.g. "上海 · 中国（UTC+08:00）" or "Shanghai · China (UTC+08:00)". */
    fun summaryLabel(chinese: Boolean): String {
        val place = listOf(city, regionName).filter { it.isNotBlank() }.joinToString(" · ")
        return if (chinese) "$place（$offsetText）" else "$place ($offsetText)"
    }

    /** Second line in the level-2 zone list: "北美东部时间 · America/New_York · UTC−05:00". */
    fun detailLine(): String = listOf(genericName, id, offsetText).filter { it.isNotBlank() }.joinToString(" · ")

    /** Second line in flat search results: adds the country or region name. */
    fun searchDetailLine(): String =
        listOf(regionName, genericName, id, offsetText).filter { it.isNotBlank() }.joinToString(" · ")

    internal fun matchesOffset(query: OffsetQuery): Boolean = when (query) {
        is OffsetQuery.Hours -> offsetSeconds / 3600 == query.hours && (offsetSeconds % 3600 == 0 || query.partial)
        is OffsetQuery.Exact -> offsetSeconds == query.seconds
    }
}

data class TimeZoneRegion(
    val code: String,
    val name: String,
    val zones: List<TimeZoneEntry>,
) {
    val minOffsetSeconds: Int get() = zones.minOf { it.offsetSeconds }
    val maxOffsetSeconds: Int get() = zones.maxOf { it.offsetSeconds }

    fun offsetRangeText(chinese: Boolean): String {
        val min = formatUtcOffset(ZoneOffset.ofTotalSeconds(minOffsetSeconds))
        val max = formatUtcOffset(ZoneOffset.ofTotalSeconds(maxOffsetSeconds))
        if (min == max) return min
        return if (chinese) "$min 至 $max" else "$min to $max"
    }
}

internal sealed interface OffsetQuery {
    data class Hours(val hours: Int, val partial: Boolean = true) : OffsetQuery
    data class Exact(val seconds: Int) : OffsetQuery
}

private val OFFSET_REGEX = Regex("^(?:utc|gmt)?\\s*([+\\-\u2212])\\s*(\\d{1,2})(?::(\\d{2}))?$", RegexOption.IGNORE_CASE)

/** Parses queries such as "UTC+8", "+08:00", "-5", "UTC−5:00" into an offset matcher. */
internal fun parseOffsetQuery(raw: String): OffsetQuery? {
    val trimmed = raw.trim()
    if (trimmed.isEmpty()) return null
    val match = OFFSET_REGEX.matchEntire(trimmed) ?: return null
    val negative = match.groupValues[1] == "-" || match.groupValues[1] == "\u2212"
    val hours = match.groupValues[2].toIntOrNull() ?: return null
    if (hours > 14) return null
    val minutesStr = match.groupValues[3]
    val sign = if (negative) -1 else 1
    if (minutesStr.isEmpty()) return OffsetQuery.Hours(sign * hours)
    val minutes = minutesStr.toIntOrNull() ?: return null
    if (minutes >= 60) return null
    return OffsetQuery.Exact(sign * (hours * 3600 + minutes * 60))
}

/** Pure JVM-testable directory holding canonical time zones grouped by region and sorted for display. */
class TimeZoneDirectory(
    entries: List<TimeZoneEntry>,
    private val locale: Locale = Locale.ENGLISH,
) {
    val allEntries: List<TimeZoneEntry>
    val regions: List<TimeZoneRegion>
    private val byId: Map<String, TimeZoneEntry>
    private val textCollator = Collator.getInstance(locale)

    init {
        val zoneComparator = Comparator<TimeZoneEntry> { a, b ->
            val byOffset = a.offsetSeconds.compareTo(b.offsetSeconds)
            if (byOffset != 0) byOffset else textCollator.compare(a.city, b.city)
        }
        allEntries = entries.sortedWith(zoneComparator)
        byId = allEntries.associateBy { it.id }
        regions = allEntries
            .filter { it.regionCode.isNotBlank() && it.regionName.isNotBlank() }
            .groupBy { it.regionCode }
            .map { (code, list) ->
                val sorted = list.sortedWith(zoneComparator)
                TimeZoneRegion(code, sorted.first().regionName, sorted)
            }
            .sortedWith { a, b -> textCollator.compare(a.name, b.name) }
    }

    fun findById(id: String): TimeZoneEntry? = byId[id]

    fun regionOf(zoneId: String): TimeZoneRegion? {
        val entry = byId[zoneId] ?: return null
        return regions.firstOrNull { it.code == entry.regionCode }
    }

    /** Flat search over region, city, generic name, IANA id, and UTC offset in both current locale and English. */
    fun search(query: String): List<TimeZoneEntry> {
        val normalized = query.trim().lowercase(Locale.ROOT)
        if (normalized.isEmpty()) return emptyList()
        val offsetQuery = parseOffsetQuery(normalized)
        val normalizedMinus = normalized.replace('\u2212', '-')
        return allEntries.filter { entry ->
            if (offsetQuery != null && entry.matchesOffset(offsetQuery)) return@filter true
            val fields = listOf(
                entry.id,
                entry.id.replace('_', ' '),
                entry.regionName,
                entry.regionNameEn,
                entry.city,
                entry.cityEn,
                entry.genericName,
                entry.genericNameEn,
                entry.offsetText,
                entry.offsetText.replace('\u2212', '-'),
            )
            fields.any { field ->
                val lower = field.lowercase(Locale.ROOT)
                lower.contains(normalized) || lower.contains(normalizedMinus)
            }
        }
    }
}

/** Canonicalizes an IANA zone ID via ICU while leaving fixed-offset IDs intact. */
fun canonicalTimeZoneId(id: String): String {
    if (id.isBlank()) return id
    return runCatching { IcuTimeZone.getCanonicalID(id) }.getOrNull() ?: id
}

/** Builds the canonical time zone entry for an arbitrary zone id (including fixed-offset device zones). */
fun describeTimeZone(id: String, locale: Locale, nowMs: Long = System.currentTimeMillis()): TimeZoneEntry {
    val canonical = canonicalTimeZoneId(id)
    val instant = Instant.ofEpochMilli(nowMs)
    val offset = runCatching { ZoneId.of(canonical).rules.getOffset(instant) }.getOrNull() ?: ZoneOffset.UTC
    val regionCode = runCatching { IcuTimeZone.getRegion(canonical) }.getOrNull()?.takeIf { it != "001" }.orEmpty()
    val regionName = if (regionCode.isNotEmpty()) Locale.Builder().setRegion(regionCode).build().getDisplayCountry(locale) else ""
    val regionNameEn = if (regionCode.isNotEmpty()) Locale.Builder().setRegion(regionCode).build().getDisplayCountry(Locale.ENGLISH) else ""
    val names = TimeZoneNames.getInstance(locale)
    val namesEn = TimeZoneNames.getInstance(Locale.ENGLISH)
    val fallbackCity = canonical.substringAfterLast('/').replace('_', ' ')
    val city = runCatching { names.getExemplarLocationName(canonical) }.getOrNull()?.takeIf { it.isNotBlank() } ?: fallbackCity
    val cityEn = runCatching { namesEn.getExemplarLocationName(canonical) }.getOrNull()?.takeIf { it.isNotBlank() } ?: fallbackCity
    val generic = runCatching { names.getDisplayName(canonical, TimeZoneNames.NameType.LONG_GENERIC, nowMs) }.getOrNull().orEmpty()
    val genericEn = runCatching { namesEn.getDisplayName(canonical, TimeZoneNames.NameType.LONG_GENERIC, nowMs) }.getOrNull().orEmpty()
    return TimeZoneEntry(
        id = canonical,
        regionCode = regionCode,
        regionName = regionName,
        regionNameEn = regionNameEn,
        city = city,
        cityEn = cityEn,
        genericName = generic,
        genericNameEn = genericEn,
        offsetSeconds = offset.totalSeconds,
    )
}

/** Returns the device's canonical time zone ID, falling back gracefully on fixed-offset zones. */
fun currentDeviceTimeZoneId(): String = canonicalTimeZoneId(deviceZone().id)

/** Formats a time zone summary for Settings / Onboarding, e.g. "上海 · 中国（UTC+08:00）". */
fun formatTimeZoneSummary(zoneId: String, locale: Locale, nowMs: Long = System.currentTimeMillis()): String {
    val resolved = zoneId.ifBlank { currentDeviceTimeZoneId() }
    return describeTimeZone(resolved, locale, nowMs).summaryLabel(locale.language == "zh")
}

/** Formats a short zone label for dialogs and hints, e.g. "上海（UTC+08:00）". */
fun formatTimeZoneShort(zoneId: String, locale: Locale, nowMs: Long = System.currentTimeMillis()): String {
    val resolved = zoneId.ifBlank { currentDeviceTimeZoneId() }
    return describeTimeZone(resolved, locale, nowMs).shortLabel(locale.language == "zh")
}

/** Loads all canonical location time zones from Android ICU for the two-level picker. */
fun loadTimeZoneDirectory(locale: Locale, nowMs: Long = System.currentTimeMillis()): TimeZoneDirectory {
    val names = TimeZoneNames.getInstance(locale)
    val namesEn = TimeZoneNames.getInstance(Locale.ENGLISH)
    val instant = Instant.ofEpochMilli(nowMs)
    val ids = IcuTimeZone.getAvailableIDs(IcuTimeZone.SystemTimeZoneType.CANONICAL_LOCATION, null, null)
    val regionNamesCache = HashMap<String, Pair<String, String>>()
    val entries = ids.mapNotNull { id ->
        val zone = runCatching { ZoneId.of(id) }.getOrNull() ?: return@mapNotNull null
        val regionCode = runCatching { IcuTimeZone.getRegion(id) }.getOrNull()?.takeIf { it != "001" } ?: return@mapNotNull null
        val (regionName, regionNameEn) = regionNamesCache.getOrPut(regionCode) {
            val regionLocale = Locale.Builder().setRegion(regionCode).build()
            regionLocale.getDisplayCountry(locale) to regionLocale.getDisplayCountry(Locale.ENGLISH)
        }
        if (regionName.isBlank()) return@mapNotNull null
        val fallbackCity = id.substringAfterLast('/').replace('_', ' ')
        val city = runCatching { names.getExemplarLocationName(id) }.getOrNull()?.takeIf { it.isNotBlank() } ?: fallbackCity
        val cityEn = runCatching { namesEn.getExemplarLocationName(id) }.getOrNull()?.takeIf { it.isNotBlank() } ?: fallbackCity
        val generic = runCatching { names.getDisplayName(id, TimeZoneNames.NameType.LONG_GENERIC, nowMs) }.getOrNull().orEmpty()
        val genericEn = runCatching { namesEn.getDisplayName(id, TimeZoneNames.NameType.LONG_GENERIC, nowMs) }.getOrNull().orEmpty()
        TimeZoneEntry(
            id = id,
            regionCode = regionCode,
            regionName = regionName,
            regionNameEn = regionNameEn,
            city = city,
            cityEn = cityEn,
            genericName = generic,
            genericNameEn = genericEn,
            offsetSeconds = zone.rules.getOffset(instant).totalSeconds,
        )
    }
    return TimeZoneDirectory(entries, locale)
}
