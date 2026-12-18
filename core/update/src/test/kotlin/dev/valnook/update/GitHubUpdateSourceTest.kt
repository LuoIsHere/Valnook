package dev.valnook.update

import dev.valnook.domain.update.LatestRelease
import dev.valnook.domain.update.ReleaseVersion
import dev.valnook.domain.update.UpdateCheckException
import dev.valnook.domain.update.UpdateCheckFailure
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.MockRequestHandleScope
import io.ktor.client.engine.mock.respond
import io.ktor.client.network.sockets.ConnectTimeoutException
import io.ktor.client.request.HttpRequestData
import io.ktor.client.request.HttpResponseData
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import java.net.UnknownHostException
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.fail
import org.junit.Test

class GitHubUpdateSourceTest {
    private val requests = mutableListOf<HttpRequestData>()

    private fun source(handler: suspend MockRequestHandleScope.(HttpRequestData) -> HttpResponseData) =
        GitHubUpdateSource(MockEngine { request -> requests += request; handler(request) })

    private fun MockRequestHandleScope.json(body: String, status: HttpStatusCode = HttpStatusCode.OK) =
        respond(body, status, headersOf(HttpHeaders.ContentType, "application/json"))

    private fun release(tag: String, page: String = PAGE + "tag/$tag") =
        """{"tag_name":"$tag","html_url":"$page","name":"Valnook $tag","draft":false,"prerelease":false,
            "assets":[{"name":"valnook-$tag.apk","size":40000000}],"body":"Synthetic notes"}"""

    private suspend fun failure(source: GitHubUpdateSource): UpdateCheckFailure {
        try {
            source.latest()
        } catch (error: UpdateCheckException) {
            return error.failure
        }
        fail("expected an UpdateCheckException")
        error("unreachable")
    }

    @Test
    fun the_latest_release_is_asked_for_with_nothing_about_the_app_or_device() = runTest {
        val latest = source { json(release("v0.0.22")) }.latest()
        assertEquals(LatestRelease(ReleaseVersion(0, 0, 22), PAGE + "tag/v0.0.22"), latest)
        val request = requests.single()
        assertEquals(HttpMethod.Get, request.method)
        assertEquals(GitHubUpdateSource.LATEST_URL, request.url.toString())
        assertEquals("application/vnd.github+json", request.headers[HttpHeaders.Accept])
        assertEquals("Valnook", request.headers[HttpHeaders.UserAgent])
        assertNull(request.headers[HttpHeaders.Authorization])
        assertNull(request.headers[HttpHeaders.Cookie])
        assertEquals(emptyList<String>(), request.url.parameters.names().toList())
    }

    @Test
    fun the_same_or_an_older_release_reads_as_it_is() = runTest {
        assertEquals(ReleaseVersion(0, 0, 21), source { json(release("v0.0.21")) }.latest().version)
        assertEquals(ReleaseVersion(0, 0, 9), source { json(release("0.0.9")) }.latest().version)
    }

    @Test
    fun refusals_and_other_statuses_are_told_apart() = runTest {
        assertEquals(UpdateCheckFailure.RATE_LIMITED, failure(source { json("{}", HttpStatusCode.Forbidden) }))
        assertEquals(UpdateCheckFailure.RATE_LIMITED, failure(source { json("{}", HttpStatusCode.TooManyRequests) }))
        // No release published yet, a server fault, and a redirect, which is not followed.
        assertEquals(UpdateCheckFailure.BAD_ANSWER, failure(source { json("{}", HttpStatusCode.NotFound) }))
        assertEquals(UpdateCheckFailure.BAD_ANSWER, failure(source { json("{}", HttpStatusCode.BadGateway) }))
        assertEquals(UpdateCheckFailure.BAD_ANSWER, failure(source {
            respond("", HttpStatusCode.Found, headersOf(HttpHeaders.Location, "https://example.test/latest"))
        }))
        assertEquals(0, requests.count { it.url.host == "example.test" })
    }

    @Test
    fun no_connection_and_no_answer_in_time_are_network_failures() = runTest {
        assertEquals(UpdateCheckFailure.NETWORK, failure(source { throw UnknownHostException("api.github.com") }))
        assertEquals(UpdateCheckFailure.NETWORK, failure(source { throw ConnectTimeoutException("synthetic", null) }))
        assertEquals(UpdateCheckFailure.NETWORK, failure(source { throw java.io.IOException("synthetic reset") }))
    }

    @Test
    fun only_a_release_of_this_repository_is_accepted() = runTest {
        listOf(
            """{"html_url":"${PAGE}tag/v0.0.22"}""",
            """{"tag_name":"v0.0.22"}""",
            """{"tag_name":22,"html_url":"${PAGE}tag/v0.0.22"}""",
            release("nightly"),
            release("v0.0.22-beta"),
            release("v0.0.22", "https://github.com/someone/Valnook/releases/tag/v0.0.22"),
            release("v0.0.22", "http://github.com/LuoIsHere/Valnook/releases/tag/v0.0.22"),
            release("v0.0.22", "https://github.com.example.test/LuoIsHere/Valnook/releases/tag/v0.0.22"),
            release("v0.0.22", PAGE + "../../../someone/app"),
            release("v0.0.22", PAGE + "tag/v0.0.22?go=https://example.test"),
            release("v0.0.22", PAGE),
            "[]",
            "not json",
        ).forEach { body -> assertEquals(body, UpdateCheckFailure.BAD_ANSWER, failure(source { json(body) })) }
    }

    @Test
    fun an_answer_far_larger_than_a_release_is_refused() = runTest {
        val huge = release("v0.0.22").replace("Synthetic notes", "x".repeat(1024 * 1024))
        assertEquals(UpdateCheckFailure.BAD_ANSWER, failure(source { json(huge) }))
    }

    private companion object {
        const val PAGE = "https://github.com/LuoIsHere/Valnook/releases/"
    }
}
