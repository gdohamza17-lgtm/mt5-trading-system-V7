// P0-5: fixed a real dependency omission from the prior pass -- this
// module's own source imports EventEnvelope (from :engine1-receiving,
// BridgeEventMapper.kt) and CriticalEvent/TradeDirection/AccountStateLayer
// (from :account-state-layer, BridgeEventMapper.kt + Mt5BridgeClient.kt),
// grep-verified, but neither project() dependency was declared before now.
//
// Kept as com.android.library per the approved BUILD MODULE CLASSIFICATION
// REPORT: zero direct android.*/androidx.* usage in this module's own
// source (org.json.JSONObject is a plain Java/Maven artifact, not an
// Android package, despite also being bundled on-device), but it depends
// on :engine1-receiving (an Android library, real API usage there) and
// therefore inherits the same AAR-packaging constraint as engine2-analysis.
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
    namespace = "com.trading.engine4"
    compileSdk = requireSdkProperty("mt5.compileSdk")
    defaultConfig {
        minSdk = requireSdkProperty("mt5.minSdk")
    }
}

dependencies {
    implementation(project(":engine1-receiving")) // EventEnvelope (BridgeEventMapper.kt)
    implementation(project(":account-state-layer")) // CriticalEvent, TradeDirection, AccountStateLayer

    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.8.1")

    testImplementation("org.jetbrains.kotlin:kotlin-test:1.9.24")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.8.1")
}
