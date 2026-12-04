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
 * Writes the fixture files. Skipped unless VALNOOK_WRITE_FIXTURES=true; run it only when a new container version is
 * added (into a new fixtures directory), never to "fix" a failing [FixtureTest]:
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
