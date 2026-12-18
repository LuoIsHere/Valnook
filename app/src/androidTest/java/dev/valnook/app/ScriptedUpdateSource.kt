package dev.valnook.app

import dev.valnook.domain.update.LatestRelease
import dev.valnook.domain.update.ReleaseVersion
import dev.valnook.domain.update.UpdateCheckException
import dev.valnook.domain.update.UpdateCheckFailure
import dev.valnook.domain.update.UpdateSource
import kotlinx.coroutines.CompletableDeferred

/** Stands in for GitHub in device tests: answers as [answer] says and counts the requests. */
class ScriptedUpdateSource : UpdateSource {
    /** The next answer; null fails as no connection does. */
    @Volatile var answer: String? = null
    /** When set, each request waits for it, so a test can see the check in progress. */
    @Volatile var gate: CompletableDeferred<Unit>? = null
    @Volatile var requests = 0
        private set

    override suspend fun latest(): LatestRelease {
        requests++
        gate?.await()
        val tag = answer ?: throw UpdateCheckException(UpdateCheckFailure.NETWORK)
        return LatestRelease(ReleaseVersion.parse(tag)!!, PAGE + "tag/v$tag")
    }

    companion object {
        const val PAGE = "https://github.com/LuoIsHere/Valnook/releases/"
    }
}
