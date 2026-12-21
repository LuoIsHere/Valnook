package dev.valnook.data.time

import android.icu.util.TimeZone
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.time.Clock
import java.time.DateTimeException
import java.time.Instant
import java.time.ZoneId

/** The device's current time zone; the sole place in core:data that reads the system default zone. */
fun deviceZoneId(): ZoneId = ZoneId.systemDefault()

/** Canonical IANA zone id (for example Asia/Calcutta -> Asia/Kolkata), keeping fixed offsets as written. */
fun canonicalZoneId(id: String): String = TimeZone.getCanonicalID(id) ?: id

fun canonicalDeviceZoneId(): String = canonicalZoneId(deviceZoneId().id)

/**
 * Resolves a stored IANA zone id to a [ZoneId]. Returns `zone to true` for blank (device zone) or valid ids, and
 * `deviceZoneId() to false` when a stored id cannot be recognized on this device.
 */
fun resolveZoneId(stored: String?): Pair<ZoneId, Boolean> {
    if (stored.isNullOrBlank()) return deviceZoneId() to true
    return try {
        ZoneId.of(stored) to true
    } catch (_: DateTimeException) {
        deviceZoneId() to false
    }
}

/** Mutable holder for the active session's ledger time zone. */
class LedgerZone(initial: ZoneId = deviceZoneId()) {
    private val state = MutableStateFlow(initial)
    val flow: StateFlow<ZoneId> = state.asStateFlow()
    val current: ZoneId get() = state.value

    fun update(zone: ZoneId) {
        state.value = zone
    }
}

/** A [Clock] whose zone is read dynamically from [zoneSource] on each call. */
class LedgerClock(
    private val zoneSource: () -> ZoneId,
    private val nowMillis: () -> Long = System::currentTimeMillis,
) : Clock() {
    override fun getZone(): ZoneId = zoneSource()
    override fun withZone(zone: ZoneId): Clock = LedgerClock({ zone }, nowMillis)
    override fun instant(): Instant = Instant.ofEpochMilli(nowMillis())
    override fun millis(): Long = nowMillis()
}
