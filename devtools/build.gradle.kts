import com.powersync.plugins.utils.powersyncTargets

plugins {
    alias(libs.plugins.kotlinMultiplatform)
    alias(libs.plugins.kotlinSerialization)
    alias(libs.plugins.android.multiplatform.library)
    alias(libs.plugins.kotlinter)
    id("com.powersync.plugins.sonatype")
    id("com.powersync.plugins.sharedbuild")
    id("dokka-convention")
}

kotlin {
    // A browser cannot listen on a port, so there is no web target. An Apple Watch blocks the
    // network listener that the server needs, so watchOS is the simulator only.
    powersyncTargets(watchOS = false, android = {
        namespace = "com.powersync.devtools"
    })
    watchosSimulatorArm64()

    explicitApi()
    applyDefaultHierarchyTemplate()

    sourceSets {
        all {
            languageSettings {
                optIn("com.powersync.internal.InternalPowerSyncAPI")
                optIn("kotlin.time.ExperimentalTime")
            }
        }

        commonMain.dependencies {
            api(projects.common)
            implementation(libs.kotlinx.coroutines.core)
            implementation(libs.kotlinx.serialization.json)
            implementation(libs.ktor.server.core)
            implementation(libs.ktor.server.cio)
            implementation(libs.ktor.server.auth)
            implementation(libs.ktor.server.status.pages)
        }

        jvmTest.dependencies {
            implementation(projects.core)
            implementation(libs.kotlin.test)
            implementation(libs.ktor.client.okhttp)
        }
    }
}

dokka {
    moduleName.set("PowerSync DevTools")
}
