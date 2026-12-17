import com.powersync.plugins.utils.powersyncTargets

plugins {
    alias(libs.plugins.kotlinMultiplatform)
    alias(libs.plugins.android.multiplatform.library)
    alias(libs.plugins.kotlinter)
    id("com.powersync.plugins.sonatype")
    id("com.powersync.plugins.sharedbuild")
    id("dokka-convention")
}

kotlin {
    // The same targets as the devtools module, which this module replaces in release builds.
    powersyncTargets(android = {
        namespace = "com.powersync.devtools.noop"
    })

    explicitApi()
    applyDefaultHierarchyTemplate()

    sourceSets {
        commonMain.dependencies {
            api(projects.common)
        }
    }
}

dokka {
    moduleName.set("PowerSync DevTools (no-op)")
}
