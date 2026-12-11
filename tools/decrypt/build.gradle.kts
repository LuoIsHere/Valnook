import java.time.ZoneOffset
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.Properties
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

// valnook-decrypt: opens encrypted backups and pictures with the passphrase or recovery key, without the app.
// `./gradlew :tools:decrypt:distZip` builds build/distributions/valnook-decrypt-<version>.zip, which is uploaded to a
// release by hand like the APK.
plugins {
    alias(libs.plugins.kotlin.jvm)
    application
}

val toolVersion: String = Properties().apply {
    rootProject.file("version.properties").inputStream().use(::load)
}.getProperty("version.name")
version = toolVersion

java { sourceCompatibility = JavaVersion.VERSION_11; targetCompatibility = JavaVersion.VERSION_11 }
kotlin { compilerOptions { jvmTarget.set(JvmTarget.JVM_11) } }

application {
    applicationName = "valnook-decrypt"
    mainClass.set("dev.valnook.tools.decrypt.MainKt")
    // Argon2id may ask for up to 128 MiB (the most the format accepts), on top of the streams.
    applicationDefaultJvmArgs = listOf("-Xmx512m")
}

dependencies {
    implementation(project(":core:crypto"))
    // core:crypto leaves the Tink artifact to its user: the JVM one here, as in its own tests.
    implementation(libs.tink)
    implementation(libs.bouncycastle)
    implementation(libs.serialization.json)
    testImplementation(libs.junit)
}

// The format fixtures of core:crypto, which the tool must keep opening; read in place, never copied.
sourceSets.test { resources.srcDir(rootProject.file("core/crypto/src/test/resources")) }

// The version, fixed for a commit, goes in with the resources the unit tests see.
val versionResource = tasks.register("versionResource") {
    val dir = layout.buildDirectory.dir("generated/version")
    val value = toolVersion
    inputs.property("version", value)
    outputs.dir(dir)
    doLast {
        val file = dir.get().file("dev/valnook/tools/decrypt/version.properties").asFile
        file.parentFile.mkdirs()
        file.writeText("version=$value\n")
    }
}
sourceSets.main { resources.srcDir(versionResource) }

// The build time differs on every build, so it goes only into the jar: unit tests run from the class folders, read it
// as unknown, and are not run again just because the clock moved.
val buildTime = tasks.register("buildTime") {
    val dir = layout.buildDirectory.dir("generated/buildTime")
    outputs.dir(dir)
    outputs.upToDateWhen { false }
    doLast {
        val stamp = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss 'UTC'").format(ZonedDateTime.now(ZoneOffset.UTC))
        val file = dir.get().file("dev/valnook/tools/decrypt/build-time.properties").asFile
        file.parentFile.mkdirs()
        file.writeText("builtAt=$stamp\n")
    }
}
tasks.jar {
    archiveBaseName.set("valnook-decrypt")
    from(buildTime)
}

// One archive is enough; the zip opens everywhere.
tasks.distTar { enabled = false }
