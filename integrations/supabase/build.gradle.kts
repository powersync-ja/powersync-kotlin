import com.powersync.plugins.utils.powersyncTargets
import org.jetbrains.kotlin.gradle.plugin.mpp.KotlinNativeTarget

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
    // The Supabase KMP project does not support arm64 watchOS builds
    powersyncTargets(watchOS = false, android = {
        namespace = "com.powersync.connector.supabase"
    }, web = true)

    targets.withType<KotlinNativeTarget> {
        compilations.named("main") {
            compileTaskProvider {
                compilerOptions.freeCompilerArgs.add("-Xexport-kdoc")
            }
        }
    }

    explicitApi()
    applyDefaultHierarchyTemplate()

    sourceSets {
        commonMain.dependencies {
            api(projects.common)
            implementation(libs.kotlinx.coroutines.core)
            implementation(libs.supabase.client)
            api(libs.supabase.auth)
            api(libs.supabase.storage)
        }

        val commonNonWebMain = create("commonNonWebMain") {
            dependsOn(commonMain.get())
        }

        jvmMain {
            dependsOn(commonNonWebMain)
        }
        androidMain {
            dependsOn(commonNonWebMain)
        }
        nativeMain {
            dependsOn(commonNonWebMain)
        }

        val commonIntegrationTest = create("commonIntegrationTest") {
            dependsOn(commonTest.get())

            dependencies {
                implementation(projects.internal.testutils)

                implementation(libs.kotlin.test)
                implementation(libs.kotlinx.io)
                implementation(libs.test.turbine)
                implementation(libs.test.coroutines)
                implementation(libs.test.kotest.assertions)

                implementation(libs.sqldelight.coroutines)
                implementation(libs.ktor.client.mock)
            }
        }

        // The PowerSync SDK links the core extension, so we can just run tests as-is.
        jvmTest.get().dependsOn(commonIntegrationTest)

        // We have special setup in this build configuration to make these tests link the PowerSync extension, so they
        // can run integration tests along with the executable for unit testing.
        nativeTest.orNull?.dependsOn(commonIntegrationTest)
    }
}

dokka {
    moduleName.set("PowerSync Supabase Connector")
}
