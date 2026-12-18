package dev.valnook.update

import dev.valnook.domain.update.LatestRelease
import dev.valnook.domain.update.ReleaseVersion
import dev.valnook.domain.update.UpdateCheckException
import dev.valnook.domain.update.UpdateCheckFailure
import dev.valnook.domain.update.UpdateSource
import io.ktor.client.HttpClient
import io.ktor.client.engine.HttpClientEngine
import io.ktor.client.engine.cio.CIO
import io.ktor.client.network.sockets.ConnectTimeoutException
import io.ktor.client.network.sockets.SocketTimeoutException
import io.ktor.client.plugins.HttpRequestTimeoutException
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.UserAgent
import io.ktor.client.request.header
import io.ktor.client.request.prepareGet
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.HttpHeaders
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.readAvailable
import java.io.ByteArrayOutputStream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * This app's latest release on GitHub, from its REST API. `latest` leaves out drafts and pre-releases. The request
 * carries no token, cookie, app version or device detail: only the API's media type and "User-Agent: Valnook", which
 * GitHub requires. Redirects are not followed, and only `tag_name` and `html_url` are read; the page must be one of
 * this repository's releases, so an answer can never send the browser elsewhere. Tests pass a mock engine.
 */
class GitHubUpdateSource(engine: HttpClientEngine = CIO.create()) : UpdateSource, AutoCloseable {
    private val client = HttpClient(engine) {
        expectSuccess = false
        followRedirects = false
        install(HttpTimeout) {
            connectTimeoutMillis = TIMEOUT_MS
            socketTimeoutMillis = TIMEOUT_MS
            requestTimeoutMillis = TIMEOUT_MS
        }
        install(UserAgent) { agent = "Valnook" }
    }

    override suspend fun latest(): LatestRelease {
        val body = runCatching {
            client.prepareGet(LATEST_URL) { header(HttpHeaders.Accept, "application/vnd.github+json") }.execute { response ->
                when (response.status.value) {
                    200 -> readLimited(response.bodyAsChannel())
                    // GitHub answers 403 or 429 once an address made too many requests without a token.
                    403, 429 -> throw UpdateCheckException(UpdateCheckFailure.RATE_LIMITED)
                    else -> throw UpdateCheckException(UpdateCheckFailure.BAD_ANSWER)
                }
            }
        }.getOrElse { throw failure(it) }
        return parseRelease(body)
    }

    override fun close() = client.close()

    private fun failure(error: Throwable): Throwable = when (error) {
        is UpdateCheckException -> error
        // Checked before cancellation, in case a timeout ever arrives as one.
        is HttpRequestTimeoutException, is ConnectTimeoutException, is SocketTimeoutException ->
            UpdateCheckException(UpdateCheckFailure.NETWORK)
        is CancellationException, is Error -> error
        else -> UpdateCheckException(UpdateCheckFailure.NETWORK)
    }

    private suspend fun readLimited(channel: ByteReadChannel): ByteArray {
        val memory = ByteArrayOutputStream()
        val buffer = ByteArray(16 * 1024)
        while (true) {
            currentCoroutineContext().ensureActive()
            val size = channel.readAvailable(buffer, 0, buffer.size)
            if (size < 0) break
            if (memory.size() + size > MAX_BYTES) throw UpdateCheckException(UpdateCheckFailure.BAD_ANSWER)
            memory.write(buffer, 0, size)
        }
        return memory.toByteArray()
    }

    internal companion object {
        const val LATEST_URL = "https://api.github.com/repos/LuoIsHere/Valnook/releases/latest"
        const val RELEASES_PAGE = "https://github.com/LuoIsHere/Valnook/releases/"
        private const val TIMEOUT_MS = 15_000L

        /** A release's answer is a few kilobytes, with its notes and files listed; anything far larger is not one. */
        private const val MAX_BYTES = 1024 * 1024

        /** What may follow [RELEASES_PAGE]: a path such as "tag/v0.0.22", without going up a level. */
        private val PAGE_PATH = Regex("[A-Za-z0-9._/-]+")

        fun parseRelease(body: ByteArray): LatestRelease {
            val release = try {
                Json.parseToJsonElement(body.decodeToString(throwOnInvalidSequence = true)) as? JsonObject
            } catch (_: SerializationException) {
                null
            } catch (_: CharacterCodingException) {
                null
            } ?: bad()
            val tag = release.text("tag_name") ?: bad()
            val page = release.text("html_url") ?: bad()
            val version = ReleaseVersion.parse(tag) ?: bad()
            val path = page.removePrefix(RELEASES_PAGE)
            if (path == page || !PAGE_PATH.matches(path) || ".." in path) bad()
            return LatestRelease(version, page)
        }

        private fun JsonObject.text(name: String): String? =
            (get(name) as? JsonPrimitive)?.takeIf { it.isString }?.content

        private fun bad(): Nothing = throw UpdateCheckException(UpdateCheckFailure.BAD_ANSWER)
    }
}
