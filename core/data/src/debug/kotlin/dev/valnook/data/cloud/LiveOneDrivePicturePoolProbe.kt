package dev.valnook.data.cloud

import org.json.JSONObject

/**
 * Debug-only, read-only census of the picture folders in the connected backup folder: what the plain pool and each
 * encrypted pool hold. It sends only GET requests, and only counts leave this class: no names, ids or response
 * bodies. [knownKeys] are picture keys this device knows, to check that no encrypted name shows one.
 */
class LiveOneDrivePicturePoolProbe(private val folderId: String, private val knownKeys: Set<String> = emptySet()) {
    /**
     * [plainFolder] whether bill_images/ is there, holding [plainPictures] pictures and [plainLists] lists;
     * [encryptedFolder] whether bill_images_encrypted/ is there, with one entry per pool folder in it, largest first, in
     * [encryptedPictures] and [encryptedLists]; [revealing] encrypted picture names that are a known or plain picture
     * key (must stay 0); [other] files or folders in these folders that are none of the above.
     */
    data class Result(
        val plainFolder: Boolean,
        val plainPictures: Int,
        val plainLists: Int,
        val encryptedFolder: Boolean,
        val encryptedPictures: List<Int>,
        val encryptedLists: List<Int>,
        val revealing: Int,
        val other: Int,
        val requests: Int,
    )

    private val http = UrlConnectionCloudTransport()
    private var requests = 0
    private var other = 0

    suspend fun run(accessToken: String): Result {
        val (drive, root) = folderId.split('|')
        val base = "https://graph.microsoft.com/v1.0/drives/$drive/items/$root:/"
        val auth = mapOf("Authorization" to "Bearer $accessToken", "Accept" to "application/json")
        suspend fun children(path: String): List<JSONObject>? = list("$base$path:/children", auth)

        val plain = children(ImagePool.FOLDER)
        val plainKeys = mutableSetOf<String>()
        var plainLists = 0
        plain?.forEach { item ->
            val name = item.getString("name")
            when {
                item.has("folder") -> if (name != ImagePool.LISTS) other++
                ImagePool.Plain.isPicture(name) -> plainKeys += name.substringBeforeLast('.')
                name != ImagePool.NOTICE -> other++
            }
        }
        if (plain.orEmpty().any { it.has("folder") && it.getString("name") == ImagePool.LISTS }) {
            plainLists = countLists(children("${ImagePool.FOLDER}/${ImagePool.LISTS}"), ImagePool.Plain)
        }

        val encrypted = children(ImagePool.ENCRYPTED_FOLDER)
        val pictures = mutableListOf<Int>()
        val lists = mutableListOf<Int>()
        val shown = knownKeys + plainKeys
        var revealing = 0
        encrypted?.forEach { item ->
            val name = item.getString("name")
            val pool = if (item.has("folder")) ImagePool.of(name) as? ImagePool.Encrypted else null
            if (pool == null) {
                if (item.has("folder") || name != ImagePool.NOTICE) other++
                return@forEach
            }
            var count = 0
            var hasLists = false
            children("${ImagePool.ENCRYPTED_FOLDER}/$name")?.forEach { child ->
                val childName = child.getString("name")
                when {
                    child.has("folder") -> if (childName == ImagePool.LISTS) hasLists = true else other++
                    pool.isPicture(childName) -> {
                        count++
                        if (childName.substringBeforeLast('.') in shown) revealing++
                    }
                    childName != ImagePool.NOTICE -> other++
                }
            }
            pictures += count
            lists += if (hasLists) countLists(children("${ImagePool.ENCRYPTED_FOLDER}/$name/${ImagePool.LISTS}"), pool)
                else 0
        }
        return Result(plain != null, plainKeys.size, plainLists, encrypted != null,
            pictures.sortedDescending(), lists.sortedDescending(), revealing, other, requests)
    }

    private fun countLists(items: List<JSONObject>?, pool: ImagePool): Int = items.orEmpty().count { item ->
        val list = !item.has("folder") && pool.backupOf(item.getString("name")) != null
        if (!list) other++
        list
    }

    /** Every child of a folder, following OneDrive's pages; null when the folder is not there. */
    private suspend fun list(first: String, auth: Map<String, String>): List<JSONObject>? {
        val items = mutableListOf<JSONObject>()
        var url: String? = first
        var pages = 0
        while (url != null) {
            check(++pages <= 100) { "TOO_MANY_PAGES" }
            requests++
            val response = http.execute(CloudHttpRequest("GET", url, auth), null)
            if (response.status == 404 && pages == 1) return null
            check(response.status in 200..299) { "status ${response.status}" }
            val json = JSONObject(response.body.toString(Charsets.UTF_8))
            val value = json.getJSONArray("value")
            for (index in 0 until value.length()) items += value.getJSONObject(index)
            url = json.optString("@odata.nextLink").takeIf { it.isNotEmpty() }
        }
        return items
    }
}
