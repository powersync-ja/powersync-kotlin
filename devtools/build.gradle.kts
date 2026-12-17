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
    // A browser cannot listen on a port, so there is no web target.
    powersyncTargets(android = {
        namespace = "com.powersync.devtools"
    })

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
        }

        // An Apple Watch blocks the network listener that the server needs. Its simulator allows it.
        val appleListenerMain =
            create("appleListenerMain") {
                dependsOn(appleMain.get())
            }
        val watchDeviceMain =
            create("watchDeviceMain") {
                dependsOn(appleMain.get())
            }
        listOf("iosArm64", "iosSimulatorArm64", "macosArm64", "tvosArm64", "tvosSimulatorArm64", "watchosSimulatorArm64").forEach {
            named("${it}Main") { dependsOn(appleListenerMain) }
        }
        listOf("watchosArm64", "watchosDeviceArm64").forEach {
            named("${it}Main") { dependsOn(watchDeviceMain) }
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
