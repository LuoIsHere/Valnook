plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.serialization)
}
java { sourceCompatibility = JavaVersion.VERSION_11; targetCompatibility = JavaVersion.VERSION_11 }
kotlin { compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_11) } }
dependencies {
    implementation(libs.serialization.json)
    // The user of this module picks the artifact: the app ships tink-android (same API, smaller protobuf runtime),
    // JVM tools and these tests use tink. BouncyCastle is used only for Argon2id.
    compileOnly(libs.tink)
    compileOnly(libs.bouncycastle)
    testImplementation(libs.junit)
    testImplementation(libs.tink)
    testImplementation(libs.bouncycastle)
}
