plugins {
    alias(libs.plugins.android.library)
}
// Price data for the real data: the EODHD and Finnhub clients and the sync that records closes through the session's
// write gate. Requests go through Ktor without any logging plugin: EODHD's key is part of the address.
android {
    namespace = "dev.valnook.core.quote"
    compileSdk { version = release(37) }
    defaultConfig { minSdk = 33; testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner" }
    compileOptions { sourceCompatibility = JavaVersion.VERSION_11; targetCompatibility = JavaVersion.VERSION_11 }
}
dependencies {
    implementation(project(":core:domain"))
    implementation(project(":core:data"))
    implementation(libs.coroutines.core)
    implementation(libs.serialization.json)
    implementation(libs.room.ktx)
    implementation(libs.ktor.client.core)
    implementation(libs.ktor.client.cio)
    testImplementation(libs.junit)
    testImplementation(libs.coroutines.test)
    testImplementation(libs.ktor.client.mock)
    androidTestImplementation(libs.androidx.junit)
    androidTestImplementation(libs.androidx.test.runner)
    androidTestImplementation(libs.androidx.test.core)
    androidTestImplementation(libs.coroutines.test)
    androidTestImplementation(libs.ktor.client.mock)
}
