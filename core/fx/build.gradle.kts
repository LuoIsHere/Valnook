plugins {
    alias(libs.plugins.android.library)
}
// Automatic exchange rates for the real data: the Frankfurter client and the sync that writes the rates and their
// history through the session's write gate.
android {
    namespace = "dev.valnook.core.fx"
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
    testImplementation(libs.junit)
    testImplementation(libs.coroutines.test)
    androidTestImplementation(libs.androidx.junit)
    androidTestImplementation(libs.androidx.test.runner)
    androidTestImplementation(libs.androidx.test.core)
    androidTestImplementation(libs.coroutines.test)
}
