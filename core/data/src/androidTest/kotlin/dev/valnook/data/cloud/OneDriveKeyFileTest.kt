package dev.valnook.data.cloud

import androidx.test.ext.junit.runners.AndroidJUnit4
import java.io.OutputStream
import java.net.URI
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith

/** The key file of backup encryption on OneDrive: created once, replaced and deleted only at the version read. */
@RunWith(AndroidJUnit4::class)
class OneDriveKeyFileTest {
    private val folder = "drive|root"
    private val first = "{\"synthetic\":1}".toByteArray()
    private val second = "{\"synthetic\":2}".toByteArray()

    @Test fun create_read_replace_and_delete_at_the_version_read() = runBlocking {
        val graph = KeyGraph()
        val api = OneDriveRestApi(graph)
        assertNull(api.readKeyFile("synthetic", folder))
        val created = api.createKeyFile("synthetic", folder, first) {}
        val read = api.readKeyFile("synthetic", folder)!!
        assertArrayEquals(first, read.bytes)
        assertEquals(created, read.eTag)

        try {
            api.createKeyFile("synthetic", folder, second) {}
            fail("created twice")
        } catch (_: KeyFileExists) {
        }
        assertArrayEquals(first, graph.content)

        val replaced = api.replaceKeyFile("synthetic", folder, second, read.eTag) {}
        assertArrayEquals(second, graph.content)
        try {
            api.replaceKeyFile("synthetic", folder, first, read.eTag) {}
            fail("replaced a version that is gone")
        } catch (_: KeyFileChanged) {
        }
        assertArrayEquals(second, graph.content)

        try {
            api.deleteKeyFile("synthetic", folder, read.eTag) {}
            fail("deleted a version that is gone")
        } catch (_: KeyFileChanged) {
        }
        api.deleteKeyFile("synthetic", folder, replaced) {}
        assertNull(graph.content)
        // Already gone counts as done.
        api.deleteKeyFile("synthetic", folder, replaced) {}
        // Every write named the folder's file by path; reads of content named the version.
        assertTrue(graph.contentReads.all { it != null })
    }

    @Test fun an_oversized_or_foreign_entry_reads_as_bytes_that_do_not_parse() = runBlocking {
        val graph = KeyGraph().apply { content = ByteArray(dev.valnook.crypto.KeyFile.MAX_SIZE + 10) { 'a'.code.toByte() } }
        val api = OneDriveRestApi(graph)
        assertEquals(0, api.readKeyFile("synthetic", folder)!!.bytes.size)
        graph.content = first
        graph.isFolder = true
        assertEquals(0, api.readKeyFile("synthetic", folder)!!.bytes.size)
    }

    @Test fun the_key_file_is_never_listed_as_a_backup() = runBlocking {
        val graph = KeyGraph().apply { content = first }
        assertTrue(OneDriveRestApi(graph).listPage("synthetic", folder, null).files.isEmpty())
    }

    /** One folder holding at most the key file, as Graph answers for it. */
    private class KeyGraph : CloudHttpTransport {
        var content: ByteArray? = null
        var version = 0
        var isFolder = false
        val contentReads = mutableListOf<String?>()
        private val eTag get() = "\"key,$version\""

        override suspend fun execute(request: CloudHttpRequest, output: OutputStream?): CloudHttpResponse {
            val path = URI(request.url).path
            val query = URI(request.url).query.orEmpty()
            fun response(status: Int, value: JSONObject = JSONObject()) =
                CloudHttpResponse(status, emptyMap(), value.toString().toByteArray())
            fun item() = JSONObject().put("id", "key").put("name", "valnook-key.json").put("eTag", eTag)
                .put("size", content!!.size).put("parentReference", JSONObject().put("id", "root").put("driveId", "drive"))
                .also { if (isFolder) it.put("folder", JSONObject()) else it.put("file", JSONObject()) }
            val ifMatch = request.headers["If-Match"]
            val base = "/v1.0/drives/drive/items/"
            return when {
                path == "${base}root:/valnook-key.json" && request.method == "GET" ->
                    if (content == null) response(404) else response(200, item())
                path == "${base}key/content" -> {
                    contentReads += ifMatch
                    if (ifMatch != null && ifMatch != eTag) response(412)
                    else { output!!.write(content!!); CloudHttpResponse(200, emptyMap(), byteArrayOf()) }
                }
                path == "${base}root:/valnook-key.json:/content" && request.method == "PUT" -> when {
                    "conflictBehavior=fail" in query && content != null -> response(409)
                    ifMatch != null && (content == null || ifMatch != eTag) -> response(412)
                    else -> { content = request.body; version++; response(201, item()) }
                }
                path == "${base}root:/valnook-key.json" && request.method == "DELETE" -> when {
                    content == null -> response(404)
                    ifMatch != eTag -> response(412)
                    else -> { content = null; response(204) }
                }
                path == "${base}root/children" -> response(200, JSONObject().put("value",
                    JSONArray().also { if (content != null) it.put(item()) }))
                else -> error("Unexpected synthetic request: ${request.method} $path")
            }
        }
    }
}
