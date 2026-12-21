pluginManagement {
    repositories {
        google {
            content {
                includeGroupByRegex("com\\.android.*")
                includeGroupByRegex("com\\.google.*")
                includeGroupByRegex("androidx.*")
            }
        }
        mavenCentral()
        gradlePluginPortal()
    }
}
plugins {
    id("org.gradle.toolchains.foojay-resolver-convention") version "1.0.0"
}
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral()
        maven {
            url = uri("https://pkgs.dev.azure.com/MicrosoftDeviceSDK/DuoSDK-Public/_packaging/Duo-SDK-Feed/maven/v1")
            content { includeGroup("com.microsoft.device.display") }
        }
    }
}

rootProject.name = "Valnook"
include(":app")
include(":core:domain", ":core:crypto", ":core:data", ":core:designsystem", ":core:webadmin", ":core:fx", ":core:quote",
    ":core:update")
include(":tools:decrypt")
include(":feature:accounts", ":feature:cash", ":feature:deposits", ":feature:investments")
include(":feature:settings")
include(":feature:statistics")
include(":feature:backup")
include(":feature:encryption")
include(":feature:webadmin")
include(":feature:wallet")
include(":feature:bills")
include(":feature:ai")
include(":feature:prices")
include(":feature:calendar")
