// P0-5 audit: this file did not exist anywhere in the checkout before this
// pass -- there was no way to build more than one module together, let
// alone "clean checkout -> build -> test" as a whole. Minimal addition:
// declares the plugin/dependency repositories and includes the six
// existing modules under android-app/ exactly as they already are on
// disk. No module renamed, moved, or restructured.
//
// SDK values: EXTERNAL BUILD CONFIGURATION REQUIRED. compileSdk/minSdk
// have no source anywhere in this repo (re-confirmed, zero hits). Rather
// than invent numbers, the four Android-library modules read
// gradle.properties keys `mt5.compileSdk`/`mt5.minSdk` via Gradle's
// providers API and fail with a clear, actionable error at configuration
// time if unset -- see gradle.properties.example at the repo root.

pluginManagement {
    repositories {
        google()
        gradlePluginPortal()
        mavenCentral()
    }
}

dependencyResolutionManagement {
    repositories {
        google()
        mavenCentral()
    }
}

rootProject.name = "mt5-trading-system-v3"

include(
    ":engine1-receiving",
    ":engine2-analysis",
    ":engine3-decision",
    ":engine4-execution",
    ":account-state-layer",
    ":composition-root"
)

project(":engine1-receiving").projectDir = file("android-app/engine1-receiving")
project(":engine2-analysis").projectDir = file("android-app/engine2-analysis")
project(":engine3-decision").projectDir = file("android-app/engine3-decision")
project(":engine4-execution").projectDir = file("android-app/engine4-execution")
project(":account-state-layer").projectDir = file("android-app/account-state-layer")
project(":composition-root").projectDir = file("android-app/composition-root")

// NOTE: android-app/build.gradle.kts.snippet (the consolidated root-level
// snippet) implies an eighth, top-level "app" module aggregating all of
// the above (it references engine1-receiving/generated directly and lists
// dependencies like okhttp/security-crypto that belong to an application,
// not a library). No such module's source exists anywhere in this
// checkout (no AndroidManifest.xml, no Application class, nothing under
// android-app/ besides the six engine/layer directories). NOT invented
// here -- see the P0-5 report's "remaining blocker" section.
