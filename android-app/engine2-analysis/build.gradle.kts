// P0-5: uses a real module dependency on :engine1-receiving instead of the
// old .snippet's sourceSets path hack (java.srcDir("../engine1-receiving/generated"))
// -- the old snippet itself already flagged this as the "recommended" option.
// No source/logic change to QuoteNormalizer or anything else in this module.
//
// Kept as com.android.library per the approved BUILD MODULE CLASSIFICATION
// REPORT: this module's own source has zero android.*/androidx.* usage,
// but it depends on :engine1-receiving, which must stay an Android library
// (real API usage there) and therefore produces an AAR -- Gradle/AGP
// variant-aware resolution requires the consumer to also apply an Android
// plugin. This is a packaging constraint, not a direct-API one.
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
    namespace = "com.trading.engine2"
    compileSdk = requireSdkProperty("mt5.compileSdk")
    defaultConfig {
        minSdk = requireSdkProperty("mt5.minSdk")
    }
}

dependencies {
    implementation(project(":engine1-receiving")) // for the generated protobuf classes + RawWireEvent/EventEnvelope/SymbolRegistry
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.8.1")
    implementation("com.google.protobuf:protobuf-javalite:3.25.3")

    testImplementation("org.jetbrains.kotlin:kotlin-test:1.9.24")
}
