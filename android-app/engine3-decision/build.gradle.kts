// P0-5 correction: converted from com.android.library to kotlin("jvm").
// Per the approved BUILD MODULE CLASSIFICATION REPORT: zero android.*/
// androidx.* usage anywhere in this module's source, and its only
// project() dependency (:account-state-layer) is itself now kotlin("jvm")
// -- no transitive AAR-packaging constraint either. compileSdk/minSdk
// placeholders removed entirely rather than externally required, since
// this module never actually needed them.

plugins {
    id("org.jetbrains.kotlin.jvm")
}

dependencies {
    implementation(project(":account-state-layer"))
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.8.1")

    testImplementation("org.jetbrains.kotlin:kotlin-test:1.9.24")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.8.1")
}
