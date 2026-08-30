// P0-5 correction: converted from com.android.library to kotlin("jvm").
// Per the approved BUILD MODULE CLASSIFICATION REPORT: zero android.*/
// androidx.* usage anywhere in this module's source, and it's a leaf
// module (no project() dependencies), so nothing forces Android
// packaging on it either. This removes unjustified compileSdk/minSdk
// placeholders entirely rather than requiring external configuration for
// values this module never actually needed.

plugins {
    id("org.jetbrains.kotlin.jvm")
}

dependencies {
    testImplementation("org.jetbrains.kotlin:kotlin-test:1.9.24")
}
