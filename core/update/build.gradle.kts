plugins {
    alias(libs.plugins.android.library)
}
// Checking for updates: one GET for this app's latest release on GitHub, through Ktor without any logging plugin.
android {
    namespace = "dev.valnook.core.update"
    compileSdk { version = release(37) }
    defaultConfig { minSdk = 33 }
    compileOptions { sourceCompatibility = JavaVersion.VERSION_11; targetCompatibility = JavaVersion.VERSION_11 }
}
dependencies {
    implementation(project(":core:domain"))
    implementation(libs.coroutines.core)
    implementation(libs.serialization.json)
    implementation(libs.ktor.client.core)
    implementation(libs.ktor.client.cio)
    testImplementation(libs.junit)
    testImplementation(libs.coroutines.test)
    testImplementation(libs.ktor.client.mock)
}
