package dev.valnook.data

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.security.MessageDigest
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import org.json.JSONArray
import org.json.JSONObject

// For tests that alter a backup archive: unpack it, change rows or the manifest, and pack it again with the manifest's
// sizes and hashes brought up to date, so that only the change under test can make a restore refuse it. Tests that
// check a bad hash or size on purpose build their archive by hand.

/** Every entry of an archive, in archive order. */
internal fun unzipArchive(bytes: ByteArray): LinkedHashMap<String, ByteArray> {
    val files = linkedMapOf<String, ByteArray>()
    ZipInputStream(ByteArrayInputStream(bytes)).use { zip ->
        while (true) {
            val entry = zip.nextEntry ?: break
            files[entry.name] = zip.readBytes()
        }
    }
    return files
}

/** Packs [files] in their order. */
internal fun zipArchive(files: Map<String, ByteArray>): ByteArray = ByteArrayOutputStream().also { output ->
    ZipOutputStream(output).use { zip ->
        files.forEach { (name, data) -> zip.putNextEntry(ZipEntry(name)); zip.write(data); zip.closeEntry() }
    }
}.toByteArray()

/** SHA-256 as lowercase hex, the way manifests record it. */
internal fun sha256Hex(bytes: ByteArray): String =
    MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

/**
 * Keeps only the currencies an archive of data [version] lists, and counts them in the manifest and the snapshot
 * totals, for a test that turns a current archive into an older one.
 */
internal fun MutableMap<String, ByteArray>.keepCurrenciesOf(version: Int, manifest: JSONObject) {
    val path = "data/currencies.json"
    val kept = dev.valnook.data.portability.BackupContract.currenciesFor(version)
    val all = JSONArray(getValue(path).toString(Charsets.UTF_8))
    val list = JSONArray()
    repeat(all.length()) { index -> all.getJSONObject(index).let { if (it.getString("code") in kept) list.put(it) } }
    this[path] = list.toString().toByteArray()
    val totals = JSONObject(getValue("verification/snapshot_totals.json").toString(Charsets.UTF_8))
    totals.getJSONObject("recordCounts").put(path, list.length().toString())
    this["verification/snapshot_totals.json"] = totals.toString().toByteArray()
    val rows = manifest.getJSONArray("files")
    repeat(rows.length()) { index -> rows.getJSONObject(index).let { if (it.getString("path") == path) it.put("recordCount", list.length()) } }
}

/** Replaces the JSON Lines file at [path] with [change] applied to each of its rows; blank lines are dropped. */
internal fun MutableMap<String, ByteArray>.rewriteJsonl(path: String, change: (JSONObject) -> Unit) {
    this[path] = getValue(path).toString(Charsets.UTF_8).lineSequence().filter { it.isNotBlank() }
        .joinToString("") { line -> JSONObject(line).also(change).toString() + "\n" }.toByteArray()
}

/**
 * Unpacks [bytes] and lets [edit] change the entries and the manifest. Then every payload the manifest still lists and
 * the archive still holds gets its size and SHA-256 from its content, and the archive is packed again. Rows of
 * payloads [edit] removed stay listed unless [edit] drops them from the manifest too.
 */
internal fun rewriteArchive(
    bytes: ByteArray,
    edit: (files: MutableMap<String, ByteArray>, manifest: JSONObject) -> Unit,
): ByteArray {
    val files = unzipArchive(bytes)
    val manifest = JSONObject(files.getValue("manifest.json").toString(Charsets.UTF_8))
    edit(files, manifest)
    val rows = manifest.getJSONArray("files")
    repeat(rows.length()) { index ->
        val row = rows.getJSONObject(index)
        files[row.getString("path")]?.let { content ->
            row.put("uncompressedBytes", content.size)
            row.put("sha256", sha256Hex(content))
        }
    }
    files["manifest.json"] = manifest.toString().toByteArray()
    return zipArchive(files)
}
