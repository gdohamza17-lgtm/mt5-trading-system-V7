// Kept as com.android.library per the approved BUILD MODULE CLASSIFICATION
// REPORT: strongest evidence of any module besides engine1-receiving
// itself -- this module holds a field of the ACTUAL Engine1Bootstrap type
// (`import com.trading.engine1.Engine1Bootstrap`), whose constructor
// requires android.content.Context. Real Kotlin-compile-time type
// resolution, not just AAR packaging.
//
// SDK values: EXTERNAL BUILD CONFIGURATION REQUIRED -- see
// gradle.properties.example at the repo root.

plugins {
    id("com.android.library")
    id("org.jetbrains.kotlin.android")
}

fun requireSdkProperty(key: String): Int =
    providers.gradleProperty(key).orNull?.toIntOrNull()
        ?: throw GradleException(
            "Missing required Gradle property '$key'. Copy gradle.properties.example " +
            "(repo root) to gradle.properties and fill in real SDK values."
        )

android {
    namespace = "com.trading.composition"
    compileSdk = requireSdkProperty("mt5.compileSdk")
    defaultConfig {
        minSdk = requireSdkProperty("mt5.minSdk")
    }
}

dependencies {
    implementation(project(":engine1-receiving"))
    implementation(project(":engine2-analysis"))
    implementation(project(":engine3-decision"))
    implementation(project(":engine4-execution"))
    implementation(project(":account-state-layer"))
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.8.1")

    testImplementation("org.jetbrains.kotlin:kotlin-test:1.9.24")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.8.1")
}
