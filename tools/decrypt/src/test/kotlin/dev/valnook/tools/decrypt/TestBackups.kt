package dev.valnook.tools.decrypt

import dev.valnook.crypto.BackupContainer
import dev.valnook.crypto.ContainerHeader
import dev.valnook.crypto.KeyFile
import dev.valnook.crypto.RootKey
import java.io.ByteArrayOutputStream
import java.io.File
import java.time.Instant
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/** Building and reading test files from the synthetic fixtures of core:crypto. */
internal object TestBackups {
    /** The key file fixture's secrets; synthetic, like the fixture. */
    const val KEY_PASSPHRASE = " Key file fixture, v1! "
    const val KEY_RECOVERY = "1XGBQ-J55WN-YMVJ9-QJ6T4-83H9E-R3R60-QC403-75V9G-QGVT2-3WWGF-AZ1AR"
    private const val KEY_ROOT_HEX = "d1357c35ae793019bfa43d8d030a1f2bc70bd2a78b5c9664d3e94d3989ec7356"

    fun resource(path: String): ByteArray =
        TestBackups::class.java.getResourceAsStream("/fixtures/$path")!!.use { it.readBytes() }

    /** Copies the fixture at [path] into [folder] under its own name. */
    fun copy(path: String, folder: File): File =
        File(folder, path.substringAfterLast('/')).apply { parentFile.mkdirs(); writeBytes(resource(path)) }

    fun keyFile(): KeyFile = KeyFile.parse(resource("keyfile-v1/valnook-key.json"))

    fun root(): RootKey = RootKey.fromBytes(ByteArray(32) { KEY_ROOT_HEX.substring(it * 2, it * 2 + 2).toInt(16).toByte() })

    fun zip(entries: Map<String, ByteArray>): ByteArray = ByteArrayOutputStream().also { bytes ->
        ZipOutputStream(bytes).use { zip ->
            entries.forEach { (name, content) ->
                zip.putNextEntry(ZipEntry(name))
                zip.write(content)
            }
        }
    }.toByteArray()

    fun entries(zip: ByteArray): Map<String, ByteArray> {
        val entries = linkedMapOf<String, ByteArray>()
        ZipInputStream(zip.inputStream()).use { input ->
            while (true) entries[(input.nextEntry ?: break).name] = input.readBytes()
        }
        return entries
    }

    /** [plain] encrypted as Valnook writes a backup with the key file fixture's key. */
    fun encrypted(plain: ByteArray, backupId: String = "test-backup"): ByteArray {
        val keyFile = keyFile()
        val header = ContainerHeader.create(keyFile.keyId, keyFile.kdf, keyFile.passphraseRoot, keyFile.recoveryRoot,
            backupId, Instant.parse("2026-12-01T00:00:00Z"))
        return ByteArrayOutputStream().also { out ->
            root().use { BackupContainer.encrypt(plain.inputStream(), out, header, it) }
        }.toByteArray()
    }
}
