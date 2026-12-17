pluginManagement {
    repositories {
        google {
            content {
                includeGroupByRegex("com\\.android.*")
                includeGroupByRegex("com\\.google.*")
                includeGroupByRegex("androidx.*")
            }
        }
        gradlePluginPortal()
        mavenCentral()
    }
    includeBuild("plugins")
}

dependencyResolutionManagement {
    repositories {
        google()
        mavenCentral()
        maven("https://maven.pkg.jetbrains.space/public/p/compose/dev")
    }
}

plugins {
    id("com.gradle.develocity") version "4.5.0"
}

rootProject.name = "powersync-root"

include(":internal:download-core-extension")
include(":internal:testutils")
include(":internal:prebuild-binaries")

include(":common")
include(":core")
include(":core-tests-android")
include(":integrations:room")
include(":static-sqlite-driver")
include(":sqlite3multipleciphers")
include(":internal:sqlite3mcandroid")

include(":integrations:sqldelight")
include(":integrations:sqldelight-test-database")
include(":integrations:supabase")

include(":compose")

include(":devtools")
include(":devtools-noop")

include(":demos:android-supabase-todolist")
include(":demos:supabase-todolist")
include(":demos:supabase-todolist:androidApp")
include(":demos:supabase-todolist:androidBackgroundSync")
include(":demos:supabase-todolist:desktopApp")
include(":demos:supabase-todolist:iosApp")
include(":demos:supabase-todolist:shared")
include(":demos:supabase-todolist:web")

enableFeaturePreview("TYPESAFE_PROJECT_ACCESSORS")

