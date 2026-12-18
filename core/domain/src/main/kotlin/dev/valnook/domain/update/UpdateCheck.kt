package dev.valnook.domain.update

/** The newest release published for this app: its version, and its page, where the app's package is downloaded. */
data class LatestRelease(val version: ReleaseVersion, val pageUrl: String)

/** Why a check for updates could not tell. All are shown alike: try again, or open the release page directly. */
enum class UpdateCheckFailure {
    /** No connection, a name that does not resolve, or no answer in time. */
    NETWORK,

    /** Refused for now, as GitHub does after too many requests from one address. */
    RATE_LIMITED,

    /** An answer that is not a release of this app: another status, another shape or a page elsewhere. */
    BAD_ANSWER
}

class UpdateCheckException(val failure: UpdateCheckFailure) : Exception(failure.name)

/** Where the newest release is read from. */
interface UpdateSource {
    /** Throws [UpdateCheckException] when it cannot tell, and nothing else except cancellation. */
    suspend fun latest(): LatestRelease
}

sealed interface UpdateCheckResult {
    /** [release] is newer than the running app. */
    data class NewVersion(val release: LatestRelease) : UpdateCheckResult

    /** The newest release is the running version, or older. */
    data object UpToDate : UpdateCheckResult

    data class Failed(val failure: UpdateCheckFailure) : UpdateCheckResult
}

/** Asks [source] for the newest release and offers it only when it is newer than [current], the running version. */
suspend fun checkForUpdate(source: UpdateSource, current: String): UpdateCheckResult {
    val release = try {
        source.latest()
    } catch (error: UpdateCheckException) {
        return UpdateCheckResult.Failed(error.failure)
    }
    // The running version always reads; were it not to, nothing is offered rather than every release.
    val running = ReleaseVersion.parse(current) ?: return UpdateCheckResult.UpToDate
    return if (release.version > running) UpdateCheckResult.NewVersion(release) else UpdateCheckResult.UpToDate
}
