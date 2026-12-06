package dev.valnook.data.cloud

import dev.valnook.domain.cloud.CloudAccessProvider
import dev.valnook.domain.cloud.CloudAccessResult
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

/** A token Graph turns down is swapped once for a fresh one of the same account; anything else is reported as before. */
class GraphTokensTest {
    /** Hands out "old" for account "a"; a fresh token is [fresh], counted in [freshAsked]. */
    private class Accounts(var fresh: CloudAccessResult = CloudAccessResult.Granted("new")) : CloudAccessProvider {
        var freshAsked = 0
        override suspend fun access(accountReference: String): CloudAccessResult =
            if (accountReference == "a") CloudAccessResult.Granted("old") else CloudAccessResult.AuthorizationRequired
        override suspend fun freshAccess(accountReference: String): CloudAccessResult = fresh.also { freshAsked++ }
    }

    /** Graph that turns down the bearer tokens in [rejected] and records each one it is sent. */
    private class Graph(private val rejected: Set<String>) : CloudHttpTransport {
        val sent = mutableListOf<String?>()
        override suspend fun execute(request: CloudHttpRequest, output: java.io.OutputStream?): CloudHttpResponse {
            val token = request.headers["Authorization"]?.removePrefix("Bearer ")
            sent += token
            return if (token in rejected) CloudHttpResponse(401, emptyMap(), ByteArray(0))
                else CloudHttpResponse(200, mapOf("Date" to "Sun, 06 Dec 2026 08:00:00 GMT"), ByteArray(0))
        }
    }

    @Test fun a_token_turned_down_is_renewed_once_and_later_requests_send_the_fresh_one() = runBlocking {
        val accounts = Accounts()
        val tokens = GraphTokens(accounts)
        val graph = Graph(rejected = setOf("old"))
        val api = OneDriveRestApi(graph, tokens = tokens)
        val token = (tokens.access("a") as CloudAccessResult.Granted).accessToken
        assertNotNull(api.serverUtcMs(token))
        assertEquals(listOf("old", "new"), graph.sent)
        // The caller still holds the old token: the fresh one goes instead, without being turned down first.
        assertNotNull(api.serverUtcMs(token))
        assertEquals(listOf("old", "new", "new"), graph.sent)
        assertEquals(1, accounts.freshAsked)
    }

    @Test fun a_fresh_token_turned_down_too_is_reported_without_asking_again() = runBlocking {
        val accounts = Accounts()
        val tokens = GraphTokens(accounts)
        val graph = Graph(rejected = setOf("old", "new"))
        val api = OneDriveRestApi(graph, tokens = tokens)
        tokens.access("a")
        val error = assertThrows(DriveRequestException::class.java) { runBlocking { api.serverUtcMs("old") } }
        assertEquals(401, error.statusCode)
        assertEquals(listOf("old", "new"), graph.sent)
        assertEquals(1, accounts.freshAsked)
    }

    @Test fun a_token_not_handed_out_here_or_an_account_signed_out_since_is_not_renewed() = runBlocking {
        val accounts = Accounts(fresh = CloudAccessResult.AuthorizationRequired)
        val tokens = GraphTokens(accounts)
        val graph = Graph(rejected = setOf("old", "stray"))
        val api = OneDriveRestApi(graph, tokens = tokens)
        val stray = assertThrows(DriveRequestException::class.java) { runBlocking { api.serverUtcMs("stray") } }
        assertEquals(401, stray.statusCode)
        assertEquals(0, accounts.freshAsked)
        tokens.access("a")
        val signedOut = assertThrows(DriveRequestException::class.java) { runBlocking { api.serverUtcMs("old") } }
        assertEquals(401, signedOut.statusCode)
        assertEquals(listOf("stray", "old"), graph.sent)
        assertEquals(1, accounts.freshAsked)
        // Without tokens to renew from, a 401 is reported at once, as before.
        val plain = Graph(rejected = setOf("old"))
        assertThrows(DriveRequestException::class.java) { runBlocking { OneDriveRestApi(plain).serverUtcMs("old") } }
        assertEquals(listOf("old"), plain.sent)
    }

    @Test fun requests_turned_down_with_the_same_token_share_one_fresh_token() = runBlocking {
        val accounts = Accounts()
        val tokens = GraphTokens(accounts)
        tokens.access("a")
        assertEquals("new", tokens.refresh("old"))
        assertEquals("new", tokens.refresh("old"))
        assertEquals("new", tokens.current("old"))
        assertEquals(1, accounts.freshAsked)
        assertNull(tokens.refresh("stray"))
    }
}
