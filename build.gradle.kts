// P0-5 audit: did not exist before this pass. Declares plugin versions
// ONCE at the root (`apply false` -- each module applies what it needs),
// which is the standard way to avoid every module re-resolving/re-declaring
// versions independently. No build logic, no module restructuring.
//
// VERSION PROVENANCE: Kotlin 1.9.24 and kotlinx.coroutines 1.8.1 are not
// invented here -- every module's existing .snippet file already pinned
// kotlinx.coroutines to 1.8.1, and the test-dependency additions from
// P0-1/P0-3 already pinned kotlin-test to 1.9.24; this file is just
// centralizing versions that were already chosen. AGP 8.4.0 and
// compileSdk/minSdk (in each module's build.gradle.kts) have NO source
// anywhere in this repo -- no AndroidManifest.xml, no gradle.properties,
// no doc mentions compileSdk/minSdk/namespace at all (grep-verified,
// zero hits). Those are PLACEHOLDER values (a recent stable AGP/SDK
// combination), flagged as needing your confirmation, not presented as
// sourced facts -- same discipline this codebase already applies to its
// own provisional strategy thresholds.

plugins {
    id("com.android.library") version "8.4.0" apply false
    id("org.jetbrains.kotlin.android") version "1.9.24" apply false
    id("org.jetbrains.kotlin.jvm") version "1.9.24" apply false
    id("com.google.protobuf") version "0.9.4" apply false
}
