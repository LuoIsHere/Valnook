package dev.valnook.designsystem

import androidx.compose.runtime.staticCompositionLocalOf
import java.time.ZoneId

/** The device's current time zone; the sole place in core:designsystem that reads the system default zone. */
fun deviceZone(): ZoneId = ZoneId.systemDefault()

/** The active session's ledger time zone for formatting record dates and times. */
val LocalLedgerZone = staticCompositionLocalOf<ZoneId> { deviceZone() }
