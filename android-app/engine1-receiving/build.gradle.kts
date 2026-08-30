// P0-5: replaces the old approach (developer manually runs protoc, drops
// output into generated/, module points java.srcDir("generated") at it --
// documented in the old .snippet as "per your protoc run") with reproducible
// generation via the protobuf Gradle plugin, wired directly against the
// existing .proto files in ./proto -- NOT moved, NOT renamed, NOT edited.
// Zero field numbers, zero wire-format, zero package-option changes: this
// only changes HOW the exact same generated code gets produced.
//
// Kept as com.android.library per the approved BUILD MODULE CLASSIFICATION
// REPORT: real, direct usage of android.content.Context/SharedPreferences
// and androidx.security.crypto.* in SecureTokenStore.kt/Engine1Bootstrap.kt.
//
// SDK values: EXTERNAL BUILD CONFIGURATION REQUIRED -- see
// gradle.properties.example at the repo root. Not hardcoded; this build
// fails at configuration time with a clear message if unset, rather than
// silently defaulting to an invented number.

plugins {
    id("com.android.library")
    id("org.jetbrains.kotlin.android")
    id("com.google.protobuf")
}

fun requireSdkProperty(key: String): Int =
    providers.gradleProperty(key).orNull?.toIntOrNull()
        ?: throw GradleException(
            "Missing required Gradle property '$key'. Copy gradle.properties.example " +
            "(repo root) to gradle.properties and fill in real SDK values -- " +
            "see that file for why these aren't hardcoded in this build script."
        )

android {
    namespace = "com.trading.engine1"
    compileSdk = requireSdkProperty("mt5.compileSdk")
    defaultConfig {
        minSdk = requireSdkProperty("mt5.minSdk")
    }
    sourceSets {
        getByName("main") {
            proto {
                srcDir("proto") // the existing .proto files, untouched, at their existing path
            }
        }
    }
}

protobuf {
    protoc {
        artifact = "com.google.protobuf:protoc:3.25.3"
    }
    generateProtoTasks {
        all().forEach { task ->
            task.builtins {
                // "lite" option matches protobuf-javalite, which every
                // existing snippet in this repo already declared as the
                // dependency (kept below) -- NOT switching runtimes here,
                // just making the generation step reproducible.
                create("java") {
                    option("lite")
                }
            }
        }
    }
}

dependencies {
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.8.1")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")

    // SecureTokenStore — encrypted refresh-token persistence
    implementation("androidx.security:security-crypto:1.1.0-alpha06")

    // REQUIRED now that ProtoMessageCodec is wired to real generated classes —
    // protobuf-javalite is the correct runtime for `--java_out=lite:` output
    // (this dependency choice already existed in every module's old .snippet;
    // unchanged, only the generation mechanism changed).
    implementation("com.google.protobuf:protobuf-javalite:3.25.3")

    testImplementation("org.jetbrains.kotlin:kotlin-test:1.9.24")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.8.1")
}
