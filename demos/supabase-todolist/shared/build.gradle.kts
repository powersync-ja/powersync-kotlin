import com.codingfeline.buildkonfig.compiler.FieldSpec.Type.BOOLEAN
import com.codingfeline.buildkonfig.compiler.FieldSpec.Type.STRING
import org.jetbrains.kotlin.gradle.ExperimentalWasmDsl
import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import java.util.Properties

plugins {
    alias(libs.plugins.kotlinMultiplatform)
    alias(libs.plugins.android.multiplatform.library)
    alias(libs.plugins.jetbrainsCompose)
    alias(libs.plugins.compose.compiler)
    alias(libs.plugins.buildKonfig)
}

version = "1.0-SNAPSHOT"

kotlin {
    android {
        namespace = "com.powersync.demos.shared"
        compileSdk =
            libs.versions.android.compileSdk
                .get()
                .toInt()
        minSdk =
            libs.versions.android.minSdk
                .get()
                .toInt()

        compilerOptions {
            jvmTarget.set(JvmTarget.JVM_17)
        }

        androidResources {
            enable = true
        }
    }

    jvm()
    listOf(iosArm64(), iosSimulatorArm64()).forEach { target ->
        target.binaries.framework {
            baseName = "shared"
            isStatic = true
        }
    }
    js {
        browser()
        // https://youtrack.jetbrains.com/issue/CMP-4906
        binaries.executable()
    }
    @OptIn(ExperimentalWasmDsl::class)
    wasmJs {
        browser()
        // https://youtrack.jetbrains.com/issue/CMP-4906
        binaries.executable()
    }

    sourceSets {
        commonMain.dependencies {
            // When copying this example, use the current version available
            // at: https://central.sonatype.com/artifact/com.powersync/core
            api(projects.core) // "com.powersync:core"
            implementation(projects.integrations.supabase) // "com.powersync:connector-supabase"
            implementation(projects.compose) // "com.powersync:compose"
            implementation(libs.compose.runtime)
            implementation(libs.compose.foundation)
            implementation(libs.compose.material)
            implementation(libs.compose.components.resources)
            implementation(libs.kmp.lifecycle.compose)
            implementation(libs.supabase.client)
            api(libs.koin.core)
            implementation(libs.koin.compose.viewmodel)
            implementation(libs.ktor.client.logging)
        }
        androidMain.dependencies {
            api(libs.androidx.activity.compose)
            api(libs.androidx.appcompat)
            api(libs.androidx.core)
        }

        iosMain.dependencies {
            // PowerSync DevTools. In release builds of the app, start returns null.
            implementation(projects.devtools) // "com.powersync:devtools"
        }

        jvmMain.dependencies {
            implementation(libs.compose.desktop)
            implementation(libs.kotlinx.coroutines.swing)
        }
    }
}

val localProperties =
    Properties().apply {
        val localPropertiesFile = parent!!.file("local.properties")
        if (localPropertiesFile.exists()) {
            localPropertiesFile.inputStream().use { load(it) }
        }
    }

buildkonfig {
    packageName = "com.powersync.demos"
    exposeObjectWithName = "Config"

    defaultConfigs {
        fun stringConfigField(name: String) {
            val propValue = localProperties.getProperty(name, "")
            if (propValue.isBlank()) {
                println("Warning: Property $name not found in local.properties")
            }

            buildConfigField(STRING, name, propValue)
        }

        stringConfigField("POWERSYNC_URL")
        stringConfigField("SUPABASE_URL")
        stringConfigField("SUPABASE_ANON_KEY")

        // Optional: another host for the DevTools page, for example a local build.
        buildConfigField(STRING, "POWERSYNC_DEVTOOLS_PAGE", localProperties.getProperty("POWERSYNC_DEVTOOLS_PAGE", ""))

        val useCheckpointRequests = localProperties.getProperty("USE_CHECKPOINT_REQUESTS", "false")
        buildConfigField(BOOLEAN, "USE_CHECKPOINT_REQUESTS", useCheckpointRequests)
        
        // App version from Gradle project version
        buildConfigField(STRING, "APP_VERSION", "\"${project.version}\"")
    }
}
