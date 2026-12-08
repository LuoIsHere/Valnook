package dev.valnook.crypto

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.MessageDigest
import java.time.Instant
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.serialization.Serializable
import org.junit.Assert.assertEquals
import org.junit.Assume.assumeTrue
import org.junit.Test

/**
 * Backups written by earlier versions must keep opening. The files in src/test/resources/fixtures/v1 were made once
 * by [FixtureGenerator] and are never regenerated for an unchanged format: if this test fails, the code broke the
 * format, not the fixture.
 */
class FixtureTest {
    private fun resource(name: String) =
        checkNotNull(FixtureTest::class.java.getResourceAsStream("/fixtures/v1/$name")) { name }.readBytes()

    private val secrets = formatJson.decodeFromString(
        FixtureSecrets.serializer(), resource("fixture.json").toString(Charsets.UTF_8))

    private fun decryptWith(unlock: (ContainerHeader) -> RootKey): String {
        val input = ByteArrayInputStream(resource("backup.val_backup"))
        val header = BackupContainer.readHeader(input)
        val out = ByteArrayOutputStream()
        unlock(header).use { BackupContainer.decrypt(header, input, out, it) }
        return sha256(out.toByteArray())
    }

    @Test fun fixture_files_match_their_description() {
        assertEquals(secrets.plainSha256, sha256(resource("plain.zip")))
        assertEquals(ContainerKind.ENCRYPTED, BackupContainer.sniff(resource("backup.val_backup")))
        assertEquals(ContainerKind.PLAIN_ZIP, BackupContainer.sniff(resource("plain.zip")))
    }

    @Test fun fixture_opens_with_its_passphrase() {
        assertEquals(secrets.plainSha256,
            decryptWith { BackupContainer.unlockWithPassphrase(it, secrets.passphrase.toCharArray()) })
    }

    @Test fun fixture_opens_with_its_recovery_key() {
        assertEquals(secrets.plainSha256,
            decryptWith { BackupContainer.unlockWithRecoveryKey(it, RecoveryKey.parse(secrets.recoveryKey)!!) })
    }
}

/**
 * Key files written by earlier versions must keep checking out: the signature covers the canonical body, so a change
 * in how fields are written (a serializer upgrade, a reordered field) would make every existing key file look forged.
 * The files in src/test/resources/fixtures/keyfile-v1 were made once by [FixtureGenerator] and are never regenerated
 * for an unchanged format.
 */
class KeyFileFixtureTest {
    private fun resource(name: String) =
        checkNotNull(KeyFileFixtureTest::class.java.getResourceAsStream("/fixtures/keyfile-v1/$name")) { name }.readBytes()

    private val secrets = formatJson.decodeFromString(
        KeyFileFixtureSecrets.serializer(), resource("fixture.json").toString(Charsets.UTF_8))
    private val bytes = resource(KeyFile.FILE_NAME)
    private val file = KeyFile.parse(bytes)
    private fun root() = RootKey.fromBytes(secrets.rootKeyHex.chunked(2).map { it.toInt(16).toByte() }.toByteArray())

    @Test fun the_key_file_reads_back_byte_for_byte_and_its_signature_checks_out() {
        assertEquals(bytes.toString(Charsets.UTF_8), file.encode().toString(Charsets.UTF_8))
        assertEquals(secrets.keyId, file.keyId.hex)
        assertEquals(secrets.revision, file.revision)
        assertEquals(KeyFileStatus.ACTIVE, file.status)
        root().use { assertEquals(true, file.verify(it)) }
    }

    @Test fun the_key_file_opens_with_its_passphrase_and_its_recovery_key() {
        val expected = root().use { it.copyBytes().toHex() }
        Passphrase.derive(secrets.passphrase.toCharArray(), file.kdf).use { key ->
            file.openRoot(key).use { assertEquals(expected, it.copyBytes().toHex()) }
            WalletKeyPair.open(file, key).close()
        }
        RecoveryKey.parse(secrets.recoveryKey)!!.use { key ->
            file.openRoot(key).use { assertEquals(expected, it.copyBytes().toHex()) }
            WalletKeyPair.open(file, key).close()
        }
    }
}

/**
 * Encrypted pictures written by earlier versions must keep opening. The files in src/test/resources/fixtures/image-v1
 * were made once by [FixtureGenerator]: a key file holding one image key generation, a synthetic picture with its
 * encrypted copy and cloud name, and a picture list with its encrypted copy.
 */
class ImageFixtureTest {
    private fun resource(name: String) =
        checkNotNull(ImageFixtureTest::class.java.getResourceAsStream("/fixtures/image-v1/$name")) { name }.readBytes()

    private val secrets = formatJson.decodeFromString(
        ImageFixtureSecrets.serializer(), resource("fixture.json").toString(Charsets.UTF_8))
    private val file = KeyFile.parse(resource(KeyFile.FILE_NAME))
    private fun root() = RootKey.fromBytes(hex(secrets.rootKeyHex))

    @Test fun the_picture_and_its_list_open_with_the_key_files_image_key() {
        val plain = resource("picture.bin")
        assertEquals(secrets.image, sha256(plain))
        root().use { root ->
            assertEquals(true, file.verify(root))
            assertEquals(secrets.imageKeyId, file.currentImageKeyId!!.hex)
            file.openImageKey(root, file.currentImageKeyId!!)!!.use { key ->
                assertEquals(secrets.name, key.name(secrets.image))
                assertEquals(sha256(plain), sha256(key.open(secrets.image, resource("picture.sealed"))))
                assertEquals(sha256(plain), sha256(key.seal(secrets.image, plain).let { key.open(secrets.image, it) }))
                assertEquals(sha256(resource("picture.sealed")), sha256(key.seal(secrets.image, plain)))
                assertEquals(
                    resource("list.json").toString(Charsets.UTF_8),
                    key.openList(secrets.backupId, resource("list.sealed")).toString(Charsets.UTF_8))
            }
        }
    }
}

/**
 * Passphrase copies of card backs written by earlier versions must keep opening. The files in
 * src/test/resources/fixtures/wallet-copy-v1 were made once by [FixtureGenerator]: a copy with both sections and one
 * without CVVs, sealed to the wallet public key of the keyfile-v1 fixture, so its passphrase and recovery key open
 * them.
 */
class WalletCopyFixtureTest {
    private fun resource(name: String) = checkNotNull(
        WalletCopyFixtureTest::class.java.getResourceAsStream("/fixtures/$name")) { name }.readBytes()

    private val keys = formatJson.decodeFromString(
        KeyFileFixtureSecrets.serializer(), resource("keyfile-v1/fixture.json").toString(Charsets.UTF_8))
    private val secrets = formatJson.decodeFromString(
        WalletCopyFixtureSecrets.serializer(), resource("wallet-copy-v1/fixture.json").toString(Charsets.UTF_8))
    private val file = KeyFile.parse(resource("keyfile-v1/${KeyFile.FILE_NAME}"))

    private fun check(wallet: WalletKeyPair) {
        val full = WalletCopy.parse(resource("wallet-copy-v1/copy.bin"))
        val bare = WalletCopy.parse(resource("wallet-copy-v1/copy-without-cvv.bin"))
        for (copy in listOf(full, bare)) {
            assertEquals(keys.keyId, copy.keyId.hex)
            assertEquals(secrets.cardId, copy.cardId)
            assertEquals(secrets.revision, copy.revision)
            assertEquals(secrets.details, copy.open(wallet, WalletCopy.Section.DETAILS)!!.toString(Charsets.UTF_8))
        }
        assertEquals(secrets.cvv, full.open(wallet, WalletCopy.Section.CVV)!!.toString(Charsets.UTF_8))
        assertEquals(null, bare.open(wallet, WalletCopy.Section.CVV))
    }

    @Test fun the_copies_open_with_the_key_files_passphrase_and_its_recovery_key() {
        Passphrase.derive(keys.passphrase.toCharArray(), file.kdf).use { key ->
            WalletKeyPair.open(file, key).use(::check)
        }
        RecoveryKey.parse(keys.recoveryKey)!!.use { key -> WalletKeyPair.open(file, key).use(::check) }
    }
}

/**
 * AI key blocks written by earlier versions must keep opening. The files in src/test/resources/fixtures/ai-key-v1 were
 * made once by [FixtureGenerator]: a block sealed with the root key of the keyfile-v1 fixture.
 */
class AiKeyFixtureTest {
    private fun resource(name: String) = checkNotNull(
        AiKeyFixtureTest::class.java.getResourceAsStream("/fixtures/$name")) { name }.readBytes()

    private val keys = formatJson.decodeFromString(
        KeyFileFixtureSecrets.serializer(), resource("keyfile-v1/fixture.json").toString(Charsets.UTF_8))
    private val secrets = formatJson.decodeFromString(
        AiKeyFixtureSecrets.serializer(), resource("ai-key-v1/fixture.json").toString(Charsets.UTF_8))

    @Test fun the_block_opens_with_the_key_files_root_key() {
        val block = AiKeyBlock.parse(resource("ai-key-v1/ai-key.bin"))
        assertEquals(keys.keyId, block.keyId.hex)
        RootKey.fromBytes(hex(keys.rootKeyHex)).use { root ->
            assertEquals(secrets.aiKey, block.open(root).toString(Charsets.UTF_8))
        }
    }
}

/** Test-only values for the AI key block fixture; synthetic, not any real service key. */
@Serializable
internal class AiKeyFixtureSecrets(
    val aiKey: String,
    val note: String,
)

/** Test-only values for the wallet copy fixture; synthetic, not any real card. */
@Serializable
internal class WalletCopyFixtureSecrets(
    val cardId: Long,
    val revision: Long,
    val details: String,
    val cvv: String,
    val note: String,
)

/** Test-only values for the picture fixture; not secrets of any real key file. */
@Serializable
internal class ImageFixtureSecrets(
    val rootKeyHex: String,
    val imageKeyId: String,
    val image: String,
    val name: String,
    val backupId: String,
    val note: String,
)

/** Test-only values for the key file fixture; not secrets of any real key file. */
@Serializable
internal class KeyFileFixtureSecrets(
    val passphrase: String,
    val recoveryKey: String,
    val rootKeyHex: String,
    val keyId: String,
    val revision: Long,
    val note: String,
)

/** Test-only values for the fixture; not secrets of any real backup. */
@Serializable
internal class FixtureSecrets(
    val passphrase: String,
    val recoveryKey: String,
    val plainSha256: String,
    val note: String,
)

internal fun sha256(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).toHex()

/**
 * Writes the fixture files. Skipped unless VALNOOK_WRITE_FIXTURES names the set: `true` for the container, `keyfile`
 * for the key file, `image` for the encrypted picture, `walletcopy` for the passphrase copies of a card back, `aikey`
 * for the AI key block. Run it only when a new format version is added (into a new fixtures directory), never to
 * "fix" a failing [FixtureTest], [KeyFileFixtureTest], [ImageFixtureTest], [WalletCopyFixtureTest] or
 * [AiKeyFixtureTest]:
 * `VALNOOK_WRITE_FIXTURES=true ./gradlew :core:crypto:test --tests '*FixtureGenerator*' --rerun`
 *
 * The fixture uses the lowest Argon2 cost the format accepts so tests stay fast; the cost is read from the header like
 * in any backup. The passphrase has edge spaces and punctuation to pin the bytes rule.
 */
class FixtureGenerator {
    @Test fun write_fixtures() {
        assumeTrue(System.getenv("VALNOOK_WRITE_FIXTURES") == "true")
        val dir = File("src/test/resources/fixtures/v1").apply { mkdirs() }
        val passphrase = " Fixture pass, v1! "
        val recovery = RecoveryKey.generate()
        val root = RootKey.generate()
        val keyId = KeyId.generate()
        val kdf = KdfParams(KdfParams.MIN_MEMORY_KIB, 1, 1, ByteArray(KdfParams.SALT_SIZE).also {
            java.security.SecureRandom().nextBytes(it)
        })
        val plain = syntheticZip()
        val header = Passphrase.derive(passphrase.toCharArray(), kdf).use { key ->
            ContainerHeader.create(
                keyId, kdf, KeyWrap.sealRoot(key, keyId, root), KeyWrap.sealRoot(recovery, keyId, root),
                "fixture-v1", Instant.parse("2026-11-29T00:00:00Z"))
        }
        val encrypted = ByteArrayOutputStream().also {
            BackupContainer.encrypt(ByteArrayInputStream(plain), it, header, root)
        }.toByteArray()
        File(dir, "plain.zip").writeBytes(plain)
        File(dir, "backup.val_backup").writeBytes(encrypted)
        val secrets = FixtureSecrets(
            passphrase, recovery.formatted(), sha256(plain),
            "Synthetic test fixture for container version 1. Not the secrets of any real backup.")
        File(dir, "fixture.json").writeText(
            kotlinx.serialization.json.Json { prettyPrint = true }
                .encodeToString(FixtureSecrets.serializer(), secrets) + "\n")
    }

    @Test fun write_key_file_fixture() {
        assumeTrue(System.getenv("VALNOOK_WRITE_FIXTURES") == "keyfile")
        val dir = File("src/test/resources/fixtures/keyfile-v1").apply { mkdirs() }
        val passphrase = " Key file fixture, v1! "
        val kdf = KdfParams(KdfParams.MIN_MEMORY_KIB, 1, 1, ByteArray(KdfParams.SALT_SIZE).also {
            java.security.SecureRandom().nextBytes(it)
        })
        RootKey.generate().use { root ->
            RecoveryKey.generate().use { recovery ->
                WalletKeyPair.generate().use { wallet ->
                    val keyId = KeyId.generate()
                    val file = Passphrase.derive(passphrase.toCharArray(), kdf).use { key ->
                        KeyFile.create(root, keyId, kdf, key, recovery, wallet)
                    }
                    File(dir, KeyFile.FILE_NAME).writeBytes(file.encode())
                    val secrets = KeyFileFixtureSecrets(
                        passphrase, recovery.formatted(), root.copyBytes().toHex(), keyId.hex, file.revision,
                        "Synthetic test fixture for key file version 1. Not the secrets of any real key file.")
                    File(dir, "fixture.json").writeText(
                        kotlinx.serialization.json.Json { prettyPrint = true }
                            .encodeToString(KeyFileFixtureSecrets.serializer(), secrets) + "\n")
                }
            }
        }
    }

    @Test fun write_image_fixture() {
        assumeTrue(System.getenv("VALNOOK_WRITE_FIXTURES") == "image")
        val dir = File("src/test/resources/fixtures/image-v1").apply { mkdirs() }
        val kdf = KdfParams(KdfParams.MIN_MEMORY_KIB, 1, 1, ByteArray(KdfParams.SALT_SIZE).also {
            java.security.SecureRandom().nextBytes(it)
        })
        // Not a real picture: synthetic bytes behind a WebP-like header. The format does not look inside.
        val plain = "RIFF".toByteArray(Charsets.US_ASCII) + ByteArray(4) + "WEBPVP8 ".toByteArray(Charsets.US_ASCII) +
            ByteArray(2048) { (it * 31 + 7).toByte() }
        val image = sha256(plain)
        val backupId = "fixture-image-v1"
        val list = "{\"protocolVersion\":2,\"backupId\":\"$backupId\",\"images\":[\"$image\"]}"
        RootKey.generate().use { root ->
            RecoveryKey.generate().use { recovery ->
                WalletKeyPair.generate().use { wallet ->
                    val keyId = KeyId.generate()
                    val file = Passphrase.derive(" Image fixture, v1! ".toCharArray(), kdf).use { key ->
                        KeyFile.create(root, keyId, kdf, key, recovery, wallet)
                    }
                    val id = file.currentImageKeyId!!
                    file.openImageKey(root, id)!!.use { key ->
                        File(dir, KeyFile.FILE_NAME).writeBytes(file.encode())
                        File(dir, "picture.bin").writeBytes(plain)
                        File(dir, "picture.sealed").writeBytes(key.seal(image, plain))
                        File(dir, "list.json").writeText(list)
                        File(dir, "list.sealed").writeBytes(key.sealList(backupId, list.toByteArray(Charsets.UTF_8)))
                        val secrets = ImageFixtureSecrets(
                            root.copyBytes().toHex(), id.hex, image, key.name(image), backupId,
                            "Synthetic test fixture for encrypted pictures, version 1. " +
                                "Not the secrets of any real key file.")
                        File(dir, "fixture.json").writeText(
                            kotlinx.serialization.json.Json { prettyPrint = true }
                                .encodeToString(ImageFixtureSecrets.serializer(), secrets) + "\n")
                    }
                }
            }
        }
    }

    /** Seals to the keyfile-v1 fixture, which must already exist; its passphrase opens the copies. */
    @Test fun write_wallet_copy_fixture() {
        assumeTrue(System.getenv("VALNOOK_WRITE_FIXTURES") == "walletcopy")
        val keys = File("src/test/resources/fixtures/keyfile-v1")
        val file = KeyFile.parse(File(keys, KeyFile.FILE_NAME).readBytes())
        val dir = File("src/test/resources/fixtures/wallet-copy-v1").apply { mkdirs() }
        // Not a real card: what the sections hold is up to the app, so plain text stands in for it.
        val secrets = WalletCopyFixtureSecrets(42, 5, "TEST-ONLY wallet copy details v1", "TEST-ONLY 000 / 0000",
            "Synthetic test fixture for wallet copies, version 1, sealed to the keyfile-v1 fixture. Not any real card.")
        val details = secrets.details.toByteArray(Charsets.UTF_8)
        File(dir, "copy.bin").writeBytes(WalletCopy.seal(file.walletPublicKey, file.keyId, secrets.cardId,
            secrets.revision, details, secrets.cvv.toByteArray(Charsets.UTF_8)).encode())
        File(dir, "copy-without-cvv.bin").writeBytes(WalletCopy.seal(file.walletPublicKey, file.keyId,
            secrets.cardId, secrets.revision, details, null).encode())
        File(dir, "fixture.json").writeText(
            kotlinx.serialization.json.Json { prettyPrint = true }
                .encodeToString(WalletCopyFixtureSecrets.serializer(), secrets) + "\n")
    }

    /** Seals with the root key of the keyfile-v1 fixture, which must already exist. */
    @Test fun write_ai_key_fixture() {
        assumeTrue(System.getenv("VALNOOK_WRITE_FIXTURES") == "aikey")
        val keys = File("src/test/resources/fixtures/keyfile-v1")
        val file = KeyFile.parse(File(keys, KeyFile.FILE_NAME).readBytes())
        val keySecrets = formatJson.decodeFromString(
            KeyFileFixtureSecrets.serializer(), File(keys, "fixture.json").readText())
        val dir = File("src/test/resources/fixtures/ai-key-v1").apply { mkdirs() }
        val secrets = AiKeyFixtureSecrets("TEST-ONLY sk-fixture-ai-key-v1",
            "Synthetic test fixture for AI key blocks, version 1, sealed with the root key of the keyfile-v1 " +
                "fixture. Not any real service key.")
        RootKey.fromBytes(hex(keySecrets.rootKeyHex)).use { root ->
            File(dir, "ai-key.bin").writeBytes(
                AiKeyBlock.seal(root, file.keyId, secrets.aiKey.toByteArray(Charsets.UTF_8)).encode())
        }
        File(dir, "fixture.json").writeText(
            kotlinx.serialization.json.Json { prettyPrint = true }
                .encodeToString(AiKeyFixtureSecrets.serializer(), secrets) + "\n")
    }

    /** A small ZIP shaped like a backup archive, with fixed entry times so its bytes do not depend on the clock. */
    private fun syntheticZip(): ByteArray = ByteArrayOutputStream().also { bytes ->
        ZipOutputStream(bytes).use { zip ->
            for ((name, text) in listOf(
                "manifest.json" to "{\"formatVersion\":1,\"note\":\"synthetic fixture\"}",
                "data/accounts.json" to "[{\"id\":\"a1\",\"name\":\"Example account\",\"currency\":\"CNY\"}]",
            )) {
                zip.putNextEntry(ZipEntry(name).apply { time = 1_764_374_400_000L })
                zip.write(text.toByteArray(Charsets.UTF_8))
                zip.closeEntry()
            }
        }
    }.toByteArray()
}
