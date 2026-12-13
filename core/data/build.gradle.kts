plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.ksp)
    alias(libs.plugins.room)
}
android {
    namespace = "dev.valnook.core.data"
    compileSdk { version = release(37) }
    defaultConfig {
        minSdk = 33; testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        // Gradle device runs leave out tests that only run on request (see OptInTest); am instrument still runs them.
        testInstrumentationRunnerArguments["notAnnotation"] = "dev.valnook.data.OptInTest"
    }
    compileOptions { sourceCompatibility = JavaVersion.VERSION_11; targetCompatibility = JavaVersion.VERSION_11 }

}
room { schemaDirectory("$projectDir/schemas") }
androidComponents {
    onVariants { variant ->
        variant.deviceTests.values.forEach { test ->
            test.sources.assets?.addStaticSourceDirectory("$projectDir/schemas")
            // The fixed encrypted backups, so the device's Tink build is checked against them too.
            test.sources.assets?.addStaticSourceDirectory("$rootDir/core/crypto/src/test/resources/fixtures")
        }
    }
}
dependencies {
    implementation(project(":core:domain"))
    implementation(project(":core:crypto"))
    implementation(libs.tink.android)
    implementation(libs.bouncycastle)

    implementation(libs.coroutines.core)
    implementation(libs.serialization.json)
    testImplementation(libs.junit)
    testImplementation(libs.coroutines.test)
    api(libs.room.runtime)
    implementation(libs.room.ktx)
    ksp(libs.room.compiler)
    androidTestImplementation(libs.room.testing)
    // Two tests check that the web admin's read model never shows what the data layer keeps private.
    androidTestImplementation(project(":core:webadmin"))
    androidTestImplementation(libs.androidx.junit)
    androidTestImplementation(libs.androidx.test.runner)
    androidTestImplementation(libs.androidx.test.core)
    androidTestImplementation(libs.coroutines.test)
}
