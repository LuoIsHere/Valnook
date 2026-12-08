package dev.valnook.data.repository

import android.util.AtomicFile
import dev.valnook.crypto.KeyFile
import dev.valnook.crypto.KeyId
import dev.valnook.crypto.WalletCopy
import dev.valnook.domain.repository.WalletPrivateContent
import java.io.File
import org.json.JSONObject

/** The wallet public key that passphrase copies of card backs are sealed to, and the id of its key file. */
class WalletCopyTarget(val keyId: KeyId, val publicKey: ByteArray)

/** What the card back storage needs from backup encryption to keep passphrase copies. */
interface WalletCopyKeys {
    /**
     * Whether backup encryption is on here. Once it is off, no copy is written, and the copies and the key files kept
     * for them go, except copies a restore brought that are still to be recovered, with the key files that open them.
     */
    val enabled: Boolean

    /** The key new copies are sealed to: the key file in use. Null while backup encryption is off or unsettled. */
    fun copyTarget(): WalletCopyTarget?

    /** The key file [keyId] as this device last had it: the one in use, or one kept for older copies. */
    fun walletKeyFile(keyId: KeyId): KeyFile?

    /**
     * Copies are sealed only to [used] now: other key files kept for older copies can go. [restored] are the keys of
     * copies a restore brought that are still to be recovered (their cards have no card back here yet): turning
     * encryption off keeps their key files, the one in use included, so those card backs can still be recovered.
     */
    fun keepWalletKeyFiles(used: Set<KeyId>, restored: Set<KeyId>)

    /**
     * Keeps [file] for copies sealed to it that a restore brought, unless this device already has a file for its key
     * id, which then stays as it is. The caller has checked [file] with its root key. Kept whether encryption is on or
     * off, until [keepWalletKeyFiles] leaves it out.
     */
    fun keepWalletKeyFile(file: KeyFile)
}

/**
 * The passphrase copies on this device, one file per card, named like the card's encrypted record. A copy is encrypted
 * already ([WalletCopy]), so the files are written as they are, in a directory of their own that is never backed up.
 */
internal class WalletCopyFiles(private val directory: File) {
    private fun file(token: String): AtomicFile {
        require(runCatching { java.util.UUID.fromString(token).toString() == token }.getOrDefault(false))
        return AtomicFile(File(directory, "$token.bin"))
    }

    /** Null when there is none. Throws when it cannot be read or parsed. */
    fun read(token: String): WalletCopy? {
        val file = file(token)
        if (!file.baseFile.exists() && !File(file.baseFile.path + ".bak").exists()) return null
        return WalletCopy.parse(file.readFully())
    }

    fun write(token: String, copy: WalletCopy) {
        check(directory.isDirectory || directory.mkdirs())
        val file = file(token)
        val stream = file.startWrite()
        try {
            stream.write(copy.encode())
            file.finishWrite(stream)
        } catch (error: Exception) {
            file.failWrite(stream)
            throw error
        }
    }

    fun names(): Set<String> = directory.listFiles().orEmpty().mapNotNull { file ->
        file.name.removeSuffix(".bak").removeSuffix(".new").takeIf { it.endsWith(".bin") }?.removeSuffix(".bin")
    }.filter { runCatching { java.util.UUID.fromString(it).toString() == it }.getOrDefault(false) }.toSet()

    fun delete(token: String) = file(token).delete()
}

/**
 * What the two sections of a copy hold: UTF-8 JSON objects. The CVVs go in their own section, so a copy can be passed
 * on without them. The revision is in the copy's header, not here.
 */
internal object WalletCopySections {
    fun details(content: WalletPrivateContent): ByteArray = JSONObject()
        .put("number", content.number).put("expiry", content.expiry).put("holder", content.holder)
        .put("backColor", content.backColor).put("edgeColor", content.edgeColor)
        .put("showNumberSpacing", content.showNumberSpacing)
        .toString().toByteArray(Charsets.UTF_8)

    fun cvv(content: WalletPrivateContent): ByteArray =
        JSONObject().put("cvv1", content.cvv1).put("cvv2", content.cvv2).toString().toByteArray(Charsets.UTF_8)

    /**
     * The content [details] and [cvv] describe, at [revision]; without a CVV section the CVVs are empty. Checked like
     * a read record: CVVs saved before the strict rule stay as they were, and the next save checks them.
     *
     * @throws org.json.JSONException or IllegalArgumentException when a section is not what [details] and [cvv] write.
     */
    fun content(details: ByteArray, cvv: ByteArray?, revision: Long): WalletPrivateContent {
        val main = JSONObject(details.toString(Charsets.UTF_8))
        val codes = cvv?.let { JSONObject(it.toString(Charsets.UTF_8)) }
        return WalletPrivateContent(main.getString("number"), main.getString("expiry"),
            codes?.getString("cvv1") ?: "", codes?.getString("cvv2") ?: "",
            main.getLong("backColor"), main.getLong("edgeColor"), revision,
            main.getBoolean("showNumberSpacing"), main.getString("holder")).validated(legacyCvv = true)
    }
}

/** A card back whose primary record can never be read again, with its copy when it has a readable one. */
class LostWalletBack internal constructor(val cardId: Long, internal val token: String, val copy: WalletCopy?)

/** A card back opened from its copy, to be written back as the primary of the card [token] links to. */
internal class RestoredBack(val token: String, val cardId: Long, val content: WalletPrivateContent)
