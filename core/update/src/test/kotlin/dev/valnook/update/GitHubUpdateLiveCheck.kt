package dev.valnook.update

import io.ktor.client.engine.ProxyBuilder
import io.ktor.client.engine.cio.CIO
import io.ktor.http.Url
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

/**
 * One real request to GitHub, skipped unless VALNOOK_UPDATE_LIVE is "true"; VALNOOK_QUOTE_PROXY ("http://host:port")
 * routes it through a proxy where GitHub needs one. It prints the version and page GitHub answered with.
 */
class GitHubUpdateLiveCheck {
    @Test
    fun the_latest_release_reads() = runBlocking {
        assumeTrue(System.getenv("VALNOOK_UPDATE_LIVE") == "true")
        val proxy = System.getenv("VALNOOK_QUOTE_PROXY")?.takeIf { it.isNotBlank() }
        GitHubUpdateSource(CIO.create { if (proxy != null) this.proxy = ProxyBuilder.http(Url(proxy)) }).use { source ->
            val latest = source.latest()
            println("latest release: ${latest.version} at ${latest.pageUrl}")
            assertTrue(latest.pageUrl.startsWith(GitHubUpdateSource.RELEASES_PAGE))
        }
    }
}
