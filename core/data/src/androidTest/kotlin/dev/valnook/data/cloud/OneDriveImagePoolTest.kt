package dev.valnook.data.cloud

import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.valnook.crypto.ImageKey
import dev.valnook.crypto.KeyId
import java.net.URI
import java.net.URLDecoder
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** The picture folder on OneDrive: claimed only when it is Valnook's, never replacing a picture. */
@RunWith(AndroidJUnit4::class)
class OneDriveImagePoolTest {
    private val key = "c".repeat(64)
    private val plain = ImagePool.Plain
    private val imageKey = ImageKey.generate()
    private val encrypted = ImagePool.Encrypted(imageKey.id)

    /** Items by id under one backup folder ("root"), answering the Graph calls the picture folder makes. */
    private class Graph : CloudHttpTransport {
        data class Item(val id: String, val name: String, val parent: String, val folder: Boolean, var bytes: ByteArray = ByteArray(0))
        val items = linkedMapOf("root" to Item("root", "Valnook_backup", "", true))
        val calls = mutableListOf<String>()
        /** Bumps every file's version once, as OneDrive does by itself soon after an upload. */
        var versionBump = 0
        private var next = 0
        fun add(parent: String, name: String, folder: Boolean, bytes: ByteArray = ByteArray(0)) =
            Item("n${next++}", name, parent, folder, bytes).also { items[it.id] = it }
        fun child(parent: String, name: String) = items.values.firstOrNull { it.parent == parent && it.name == name }
        private fun json(item: Item) = JSONObject().put("id", item.id).put("name", item.name).put("eTag", "e-${item.id}-$versionBump")
            .put("createdDateTime", "2026-10-03T06:00:00Z").put("size", item.bytes.size).apply {
                if (item.folder) put("folder", JSONObject().put("childCount", items.values.count { it.parent == item.id }))
                else put("file", JSONObject().put("hashes", JSONObject().put("quickXorHash", QuickXorHash.of(item.bytes))))
            }
        private fun ok(body: JSONObject, status: Int = 200) = CloudHttpResponse(status, emptyMap(), body.toString().toByteArray())
        private fun missing() = CloudHttpResponse(404, emptyMap(), ByteArray(0))

        override suspend fun execute(request: CloudHttpRequest, output: java.io.OutputStream?): CloudHttpResponse {
            calls += "${request.method} ${request.url.substringAfter("/items/").substringBefore("?")}"
            val raw = URI(request.url).rawPath.substringAfter("/items/")
            val parts = raw.split(":/").map { URLDecoder.decode(it, "UTF-8") }
            val id = parts[0].substringBefore("/")
            val children = parts.size == 1 && parts[0].endsWith("/children")
            // A path may go down more than one folder, as refs/<backup>.json does.
            val target = if (parts.size >= 2) parts[1].split("/").fold(items[id]) { at, name -> at?.let { child(it.id, name) } }
                else items[id]
            val content = parts.size == 3 && parts[2] == "content"
            return when {
                request.method == "GET" && children -> ok(JSONObject().put("value",
                    JSONArray(items.values.filter { it.parent == id }.map(::json))))
                request.method == "POST" && parts[0].endsWith("/children") -> {
                    val name = JSONObject(String(request.body!!)).getString("name")
                    if (child(id, name) != null) CloudHttpResponse(409, emptyMap(), ByteArray(0)) else ok(json(add(id, name, true)), 201)
                }
                request.method == "PUT" && content -> {
                    if (target != null && request.url.contains("conflictBehavior=fail")) CloudHttpResponse(409, emptyMap(), ByteArray(0))
                    else ok(json((target ?: add(id, parts[1], false)).also { it.bytes = request.body!! }), 201)
                }
                request.method == "GET" && content -> target?.let { output!!.write(it.bytes); CloudHttpResponse(200, emptyMap(), ByteArray(0)) } ?: missing()
                request.method == "GET" -> target?.let { ok(json(it)) } ?: missing()
                request.method == "DELETE" -> {
                    val wanted = request.headers["If-Match"]
                    if (items[id] == null) missing()
                    else if (wanted != null && wanted != "e-$id-$versionBump") CloudHttpResponse(412, emptyMap(), ByteArray(0))
                    else { items.remove(id); CloudHttpResponse(204, emptyMap(), ByteArray(0)) }
                }
                else -> error("Unexpected ${request.method} $raw")
            }
        }
    }

    @Test fun a_missing_folder_is_made_with_its_notice_and_then_claimed_without_listing() = runBlocking {
        val graph = Graph(); val api = OneDriveRestApi(graph)
        val folder = api.claimImageFolder("synthetic", "drive|root", plain) {}
        val made = graph.child("root", ImagePool.FOLDER)!!
        assertEquals("drive|${made.id}", folder)
        assertTrue(plain.isNotice(String(graph.child(made.id, ImagePool.NOTICE)!!.bytes)))
        graph.calls.clear()
        assertEquals(folder, api.claimImageFolder("synthetic", "drive|root", plain) {})
        assertTrue(graph.calls.none { it.contains("/children") })
    }

    @Test fun a_folder_with_someone_elses_files_or_notice_is_never_claimed() = runBlocking {
        val graph = Graph(); val api = OneDriveRestApi(graph)
        val other = graph.add("root", ImagePool.FOLDER, true)
        graph.add(other.id, "holiday.jpg", false, byteArrayOf(1))
        assertThrows(ImageFolderConflict::class.java) { runBlocking { api.claimImageFolder("synthetic", "drive|root", plain) {} } }
        assertNull(api.findImageFolder("synthetic", "drive|root", plain))
        assertNull(graph.child(other.id, ImagePool.NOTICE))
        // A notice that is not Valnook's says the same.
        val second = Graph(); val secondApi = OneDriveRestApi(second)
        val folder = second.add("root", ImagePool.FOLDER, true)
        second.add(folder.id, ImagePool.NOTICE, false, "My own notes".toByteArray())
        assertThrows(ImageFolderConflict::class.java) { runBlocking { secondApi.claimImageFolder("synthetic", "drive|root", plain) {} } }
        // A file where the folder should be, too.
        val third = Graph(); third.add("root", ImagePool.FOLDER, false, byteArrayOf(1))
        assertThrows(ImageFolderConflict::class.java) { runBlocking { OneDriveRestApi(third).claimImageFolder("synthetic", "drive|root", plain) {} } }
        Unit
    }

    @Test fun valnooks_folder_without_its_notice_is_claimed_again_and_gets_it_back() = runBlocking {
        val graph = Graph(); val api = OneDriveRestApi(graph)
        val folder = graph.add("root", ImagePool.FOLDER, true)
        graph.add(folder.id, plain.pictureName(key), false, byteArrayOf(1, 2))
        val lists = graph.add(folder.id, ImagePool.LISTS, true)
        graph.add(lists.id, "${java.util.UUID.randomUUID()}.json", false, byteArrayOf(1))
        assertEquals("drive|${folder.id}", api.findImageFolder("synthetic", "drive|root", plain))
        assertNull(graph.child(folder.id, ImagePool.NOTICE))
        assertEquals("drive|${folder.id}", api.claimImageFolder("synthetic", "drive|root", plain) {})
        assertNotNull(graph.child(folder.id, ImagePool.NOTICE))
    }

    @Test fun pictures_go_up_once_and_lists_round_trip() = runBlocking {
        val graph = Graph(); val api = OneDriveRestApi(graph)
        val folder = api.claimImageFolder("synthetic", "drive|root", plain) {}
        val bytes = byteArrayOf(5, 6, 7)
        val first = api.uploadImage("synthetic", folder, plain, plain.pictureName(key), bytes) {}
        assertEquals(QuickXorHash.of(bytes), first.quickXor)
        // The same name again is the very same picture: the one there is returned, not replaced.
        val again = api.uploadImage("synthetic", folder, plain, plain.pictureName(key), byteArrayOf(9)) {}
        assertEquals(first.id, again.id)
        assertArrayEquals(bytes, graph.items.values.single { it.name == plain.pictureName(key) }.bytes)
        assertEquals(listOf(plain.pictureName(key)), api.listImages("synthetic", folder, plain, null).files.map { it.name })
        val backup = java.util.UUID.randomUUID().toString()
        assertNull(api.readImageList("synthetic", folder, plain, backup))
        api.writeImageList("synthetic", folder, plain, backup, plain.encodeList(backup, listOf(key))) {}
        assertEquals(setOf(key), api.readImageList("synthetic", folder, plain, backup)?.let { plain.decodeList(it, backup) })
        assertEquals(listOf("$backup.json"), api.listImageLists("synthetic", folder, plain, null).files.map { it.name })
        val out = java.io.ByteArrayOutputStream()
        api.downloadImage("synthetic", folder, plain, plain.pictureName(key), out)
        assertArrayEquals(bytes, out.toByteArray())
        // OneDrive changed its version after the upload: still deleted, as the same name and size are the same file.
        graph.versionBump++
        api.deleteImageFile("synthetic", plain, first) {}
        assertNull(graph.items.values.firstOrNull { it.name == plain.pictureName(key) })
    }

    @Test fun a_file_replaced_under_the_same_name_is_not_deleted() = runBlocking {
        val graph = Graph(); val api = OneDriveRestApi(graph)
        val folder = api.claimImageFolder("synthetic", "drive|root", plain) {}
        val first = api.uploadImage("synthetic", folder, plain, plain.pictureName(key), byteArrayOf(5, 6, 7)) {}
        graph.items.values.single { it.name == plain.pictureName(key) }.bytes = byteArrayOf(1, 2, 3, 4)
        graph.versionBump++
        val error = runCatching { api.deleteImageFile("synthetic", plain, first) {} }.exceptionOrNull() as? DriveRequestException
        assertEquals(412, error?.statusCode)
        assertNotNull(graph.items.values.firstOrNull { it.name == plain.pictureName(key) })
    }

    @Test fun a_picture_or_list_already_gone_counts_as_deleted() = runBlocking {
        val graph = Graph(); val api = OneDriveRestApi(graph)
        val folder = api.claimImageFolder("synthetic", "drive|root", plain) {}
        val picture = api.uploadImage("synthetic", folder, plain, plain.pictureName(key), byteArrayOf(5, 6, 7)) {}
        val backup = java.util.UUID.randomUUID().toString()
        api.writeImageList("synthetic", folder, plain, backup, plain.encodeList(backup, listOf(key))) {}
        val list = api.listImageLists("synthetic", folder, plain, null).files.single()
        api.deleteImageFile("synthetic", plain, picture) {}
        api.deleteImageFile("synthetic", plain, list) {}
        // Another device was first, or the answer to an earlier try was lost: nothing to do, and no failure.
        api.deleteImageFile("synthetic", plain, picture) {}
        api.deleteImageFile("synthetic", plain, list) {}
        assertTrue(graph.items.values.none { it.name == plain.pictureName(key) || it.name == "$backup.json" })
    }

    @Test fun an_encrypted_pool_is_made_under_its_own_parent_with_its_own_notice() = runBlocking {
        val graph = Graph(); val api = OneDriveRestApi(graph)
        val folder = api.claimImageFolder("synthetic", "drive|root", encrypted) {}
        val parent = graph.child("root", ImagePool.ENCRYPTED_FOLDER)!!
        val made = graph.child(parent.id, imageKey.id.hex)!!
        assertEquals("drive|${made.id}", folder)
        val notice = String(graph.child(made.id, ImagePool.NOTICE)!!.bytes)
        assertTrue(encrypted.isNotice(notice))
        assertFalse(plain.isNotice(notice))
        // A second generation goes beside it under the same parent; the plain pool is not made by either.
        val second = ImagePool.Encrypted(KeyId.generate())
        api.claimImageFolder("synthetic", "drive|root", second) {}
        assertEquals(2, graph.items.values.count { it.parent == parent.id && it.folder })
        assertNull(graph.child("root", ImagePool.FOLDER))
        assertEquals(folder, api.findImageFolder("synthetic", "drive|root", encrypted))
        assertNull(api.findImageFolder("synthetic", "drive|root", plain))
    }

    @Test fun an_encrypted_pool_is_never_claimed_over_someone_elses_folder_or_file() = runBlocking {
        // A file where the parent folder should be.
        val first = Graph(); first.add("root", ImagePool.ENCRYPTED_FOLDER, false, byteArrayOf(1))
        assertThrows(ImageFolderConflict::class.java) {
            runBlocking { OneDriveRestApi(first).claimImageFolder("synthetic", "drive|root", encrypted) {} }
        }
        assertNull(OneDriveRestApi(first).findImageFolder("synthetic", "drive|root", encrypted))
        // A folder of the pool's name with a plain pool's files: not an encrypted pool.
        val second = Graph()
        val parent = second.add("root", ImagePool.ENCRYPTED_FOLDER, true)
        val pool = second.add(parent.id, imageKey.id.hex, true)
        second.add(pool.id, plain.pictureName(key), false, byteArrayOf(1))
        assertThrows(ImageFolderConflict::class.java) {
            runBlocking { OneDriveRestApi(second).claimImageFolder("synthetic", "drive|root", encrypted) {} }
        }
        // The plain pool's notice does not make it Valnook's encrypted pool either.
        val third = Graph()
        val thirdPool = third.add(third.add("root", ImagePool.ENCRYPTED_FOLDER, true).id, imageKey.id.hex, true)
        third.add(thirdPool.id, ImagePool.NOTICE, false, plain.noticeText.toByteArray())
        assertThrows(ImageFolderConflict::class.java) {
            runBlocking { OneDriveRestApi(third).claimImageFolder("synthetic", "drive|root", encrypted) {} }
        }
        Unit
    }

    @Test fun an_encrypted_pool_without_its_notice_is_claimed_again_when_it_holds_only_its_files() = runBlocking {
        val graph = Graph(); val api = OneDriveRestApi(graph)
        val pool = graph.add(graph.add("root", ImagePool.ENCRYPTED_FOLDER, true).id, imageKey.id.hex, true)
        graph.add(pool.id, encrypted.pictureName(imageKey, key), false, byteArrayOf(1, 2))
        val lists = graph.add(pool.id, ImagePool.LISTS, true)
        graph.add(lists.id, "${java.util.UUID.randomUUID()}.bin", false, byteArrayOf(1))
        assertEquals("drive|${pool.id}", api.findImageFolder("synthetic", "drive|root", encrypted))
        assertEquals("drive|${pool.id}", api.claimImageFolder("synthetic", "drive|root", encrypted) {})
        assertTrue(encrypted.isNotice(String(graph.child(pool.id, ImagePool.NOTICE)!!.bytes)))
    }

    @Test fun encrypted_pictures_and_lists_go_up_under_their_own_names_only() = runBlocking {
        val graph = Graph(); val api = OneDriveRestApi(graph)
        val folder = api.claimImageFolder("synthetic", "drive|root", encrypted) {}
        val picture = ByteArray(64) { it.toByte() }
        val image = java.security.MessageDigest.getInstance("SHA-256").digest(picture).joinToString("") { "%02x".format(it) }
        val name = encrypted.pictureName(imageKey, image)
        assertTrue(name.endsWith(".bin") && !name.contains(image))
        val sealed = imageKey.seal(image, picture)
        val uploaded = api.uploadImage("synthetic", folder, encrypted, name, sealed) {}
        assertEquals(QuickXorHash.of(sealed), uploaded.quickXor)
        // A plain name is not one of this pool's, nor the other way round.
        assertThrows(IllegalArgumentException::class.java) {
            runBlocking { api.uploadImage("synthetic", folder, encrypted, plain.pictureName(image), picture) {} }
        }
        assertThrows(IllegalArgumentException::class.java) { plain.listName("not-a-backup-id") }
        assertEquals(listOf(name), api.listImages("synthetic", folder, encrypted, null).files.map { it.name })
        assertTrue(api.listImages("synthetic", folder, plain, null).files.isEmpty())
        val out = java.io.ByteArrayOutputStream()
        api.downloadImage("synthetic", folder, encrypted, name, out)
        assertArrayEquals(picture, imageKey.open(image, out.toByteArray()))
        val backup = java.util.UUID.randomUUID().toString()
        api.writeImageList("synthetic", folder, encrypted, backup, encrypted.encodeList(imageKey, backup, listOf(image))) {}
        val stored = api.readImageList("synthetic", folder, encrypted, backup)!!
        assertFalse(String(stored, Charsets.ISO_8859_1).contains(image))
        assertEquals(setOf(image), encrypted.decodeList(imageKey, stored, backup))
        assertEquals(listOf("$backup.bin"), api.listImageLists("synthetic", folder, encrypted, null).files.map { it.name })
        api.deleteImageFile("synthetic", encrypted, uploaded) {}
        assertTrue(api.listImages("synthetic", folder, encrypted, null).files.isEmpty())
    }

    @Test fun lists_open_only_for_their_backup_pool_and_key() {
        val backup = java.util.UUID.randomUUID().toString()
        val other = java.util.UUID.randomUUID().toString()
        val sealed = encrypted.encodeList(imageKey, backup, listOf(key))
        assertEquals(setOf(key), encrypted.decodeList(imageKey, sealed, backup))
        assertNull(encrypted.decodeList(imageKey, sealed, other))
        assertNull(encrypted.decodeList(imageKey, sealed.copyOf().also { it[20] = (it[20] + 1).toByte() }, backup))
        ImageKey.generate().use { stranger ->
            assertNull(ImagePool.Encrypted(stranger.id).decodeList(stranger, sealed, backup))
            // The key must be the pool's own.
            assertThrows(IllegalArgumentException::class.java) { encrypted.decodeList(stranger, sealed, backup) }
        }
        // A plain list is not an encrypted one, nor the other way round.
        assertNull(plain.decodeList(sealed, backup))
        assertNull(encrypted.decodeList(imageKey, plain.encodeList(backup, listOf(key)), backup))
        assertEquals(setOf(key), plain.decodeList(plain.encodeList(backup, listOf(key)), backup))
        assertEquals(ImagePool.Plain, ImagePool.of(null))
        assertEquals(encrypted, ImagePool.of(imageKey.id.hex))
        assertNull(ImagePool.of("not an id"))
    }

    @Test fun an_emptied_pool_folder_is_deleted_only_when_its_notice_and_an_empty_lists_folder_are_all_that_is_left() =
        runBlocking {
            val graph = Graph(); val api = OneDriveRestApi(graph)
            val folder = api.claimImageFolder("synthetic", "drive|root", encrypted) {}
            val id = folder.substringAfter('|')
            val picture = graph.add(id, encrypted.pictureName(imageKey, key), false, byteArrayOf(1))
            assertFalse(api.deleteImageFolder("synthetic", folder, encrypted) {})
            graph.items.remove(picture.id)
            val lists = graph.add(id, ImagePool.LISTS, true)
            val list = graph.add(lists.id, "${java.util.UUID.randomUUID()}.bin", false, byteArrayOf(1))
            assertFalse(api.deleteImageFolder("synthetic", folder, encrypted) {})
            graph.items.remove(list.id)
            // Something of the user's is never deleted with it.
            val notes = graph.add(id, "notes.txt", false, byteArrayOf(1))
            assertFalse(api.deleteImageFolder("synthetic", folder, encrypted) {})
            graph.items.remove(notes.id)
            assertNotNull(graph.items[id])
            assertTrue(api.deleteImageFolder("synthetic", folder, encrypted) {})
            assertNull(graph.items[id])
        }
}
