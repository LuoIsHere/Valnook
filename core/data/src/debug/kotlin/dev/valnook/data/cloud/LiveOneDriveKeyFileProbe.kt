package dev.valnook.data.cloud

import java.net.URLEncoder

/**
 * Debug-only check of the OneDrive behaviour the backup key file relies on, in a folder of its own beside the backup
 * folder, removed again at the end. Writes only made-up bytes; only yes/no answers leave this class.
 */
class LiveOneDriveKeyFileProbe {
    /**
     * [createRefusedWhenPresent]: creating over an existing file fails; [replacedAtVersion]: a replace naming the
     * current version goes through; [staleReplaceRefused] / [staleDeleteRefused]: naming an old version fails with 412;
     * [readMatches]: what is read back is what was written; [deleted]: deleting at the current version removes it.
     */
    data class Result(
        val createRefusedWhenPresent: Boolean,
        val readMatches: Boolean,
        val replacedAtVersion: Boolean,
        val staleReplaceRefused: Boolean,
        val staleDeleteRefused: Boolean,
        val deleted: Boolean,
    )

    suspend fun run(accessToken: String): Result {
        val transport = UrlConnectionCloudTransport()
        val api = OneDriveRestApi(transport, backupFolderName = "Valnook_keyfile_probe")
        val folder = api.resolveOrCreateFolder(accessToken).id
        try {
            val first = "{\"probe\":1}".toByteArray()
            val second = "{\"probe\":2}".toByteArray()
            api.readKeyFile(accessToken, folder)?.let { api.deleteKeyFile(accessToken, folder, it.eTag) {} }
            val created = api.createKeyFile(accessToken, folder, first) {}
            val createRefused = try {
                api.createKeyFile(accessToken, folder, second) {}
                false
            } catch (_: KeyFileExists) {
                true
            }
            val read = api.readKeyFile(accessToken, folder)
            val readMatches = read != null && read.bytes.contentEquals(first)
            val replaced = api.replaceKeyFile(accessToken, folder, second, read?.eTag ?: created) {}
            val replacedAtVersion = api.readKeyFile(accessToken, folder)?.bytes?.contentEquals(second) == true
            val staleReplaceRefused = try {
                api.replaceKeyFile(accessToken, folder, first, read?.eTag ?: created) {}
                false
            } catch (_: KeyFileChanged) {
                true
            }
            val staleDeleteRefused = try {
                api.deleteKeyFile(accessToken, folder, read?.eTag ?: created) {}
                false
            } catch (_: KeyFileChanged) {
                true
            }
            // OneDrive may change the version on its own after a write; delete at the one it reports now.
            val current = api.readKeyFile(accessToken, folder)?.eTag ?: replaced
            api.deleteKeyFile(accessToken, folder, current) {}
            val deleted = api.readKeyFile(accessToken, folder) == null
            return Result(createRefused, readMatches, replacedAtVersion, staleReplaceRefused, staleDeleteRefused, deleted)
        } finally {
            val (drive, item) = folder.split('|')
            fun segment(value: String) = URLEncoder.encode(value, "UTF-8").replace("+", "%20")
            runCatching {
                transport.execute(CloudHttpRequest("DELETE",
                    "https://graph.microsoft.com/v1.0/drives/${segment(drive)}/items/${segment(item)}",
                    mapOf("Authorization" to "Bearer $accessToken"), null), null)
            }
        }
    }
}
