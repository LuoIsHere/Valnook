package dev.valnook.app.update

import dev.valnook.app.BuildConfig
import dev.valnook.domain.update.AutoUpdateCheck
import dev.valnook.domain.update.LatestRelease
import dev.valnook.domain.update.UpdateCheckResult
import dev.valnook.domain.update.UpdateSource
import dev.valnook.domain.update.checkForUpdate
import java.time.Clock
import java.time.LocalDate
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** What the daily check has to tell; being up to date tells nothing. */
sealed interface AutoCheckOutcome {
    /** [asks]: the first time this release is found, told with a dialog; later only with a notice. */
    data class NewVersion(val release: LatestRelease, val asks: Boolean) : AutoCheckOutcome

    /** GitHub could not be asked or did not answer with a release. */
    data object Failed : AutoCheckOutcome
}

/** The app's own updates: this device's record of versions, where the newest release is read from, and the daily check. */
@Singleton
class AppUpdates @Inject constructor(
    val preferences: AppUpdatePreferences,
    private val source: UpdateSource,
    @dev.valnook.app.di.DeviceZone private val clock: Clock,
) {
    private val autoOn = MutableStateFlow(preferences.autoCheck)
    private val daily = Mutex()

    /** The "Check for updates automatically" switch. */
    val autoCheck: StateFlow<Boolean> = autoOn.asStateFlow()

    fun setAutoCheck(on: Boolean) {
        preferences.setAutoCheck(on, today())
        autoOn.value = on
    }

    /** Asks for the newest release now and compares it with the running version. */
    suspend fun check(): UpdateCheckResult = checkForUpdate(source, BuildConfig.VERSION_NAME)

    /**
     * The daily check ([AutoUpdateCheck]), when it is due; null when it is not, or when there is nothing to tell. A
     * check that finishes, whatever it found, counts for the day; one cancelled midway (the app left) does not, so it
     * runs again when the main screen next shows. Two at once cannot both run.
     */
    suspend fun autoCheck(): AutoCheckOutcome? = daily.withLock {
        val today = today()
        if (!AutoUpdateCheck.due(preferences.autoCheck, today, preferences.autoCheckedDay)) return@withLock null
        val result = check()
        preferences.markAutoChecked(today)
        when (result) {
            is UpdateCheckResult.NewVersion -> {
                val asks = AutoUpdateCheck.asksFirst(result.release.version, preferences.announcedVersion)
                if (asks) preferences.markAnnounced(result.release.version.toString())
                AutoCheckOutcome.NewVersion(result.release, asks)
            }
            UpdateCheckResult.UpToDate -> null
            is UpdateCheckResult.Failed -> AutoCheckOutcome.Failed
        }
    }

    private fun today(): Long = LocalDate.now(clock).toEpochDay()
}
