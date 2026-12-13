plugins {
    alias(libs.plugins.android.library)
}
// The phone's local web server for the web admin: pairing, the Ktor server, the LAN address and the read model the
// pages show. The app wires it to the session and serves the pages' files.
android {
    namespace = "dev.valnook.core.webadmin"
    compileSdk { version = release(37) }
    defaultConfig { minSdk = 33; testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner" }
    compileOptions { sourceCompatibility = JavaVersion.VERSION_11; targetCompatibility = JavaVersion.VERSION_11 }
}
dependencies {
    implementation(project(":core:domain"))
    implementation(project(":core:data"))
    implementation(libs.coroutines.core)
    implementation(libs.ktor.server.core)
    implementation(libs.ktor.server.cio)
    implementation(libs.ktor.server.websockets)
    testImplementation(libs.junit)
    testImplementation(libs.coroutines.test)
    androidTestImplementation(libs.androidx.junit)
    androidTestImplementation(libs.androidx.test.runner)
    androidTestImplementation(libs.androidx.test.core)
}
