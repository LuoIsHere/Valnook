package dev.valnook.app.update

import dev.valnook.app.BuildConfig
import dev.valnook.domain.update.UpdateCheckResult
import dev.valnook.domain.update.UpdateSource
import dev.valnook.domain.update.checkForUpdate
import javax.inject.Inject
import javax.inject.Singleton

/** The app's own updates: this device's record of versions, and where the newest release is read from. */
@Singleton
class AppUpdates @Inject constructor(val preferences: AppUpdatePreferences, private val source: UpdateSource) {
    /** Asks for the newest release now and compares it with the running version. */
    suspend fun check(): UpdateCheckResult = checkForUpdate(source, BuildConfig.VERSION_NAME)
}
