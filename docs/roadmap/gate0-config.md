# Gate 0 configuration proof

## Status

This document is a plan for the Gate 0 configuration run. It changes no build
file, version catalog, settings file, workflow, source file, test, module or
release step. No Gradle task, dependency report or git operation was run for it.
The pin set below is **conditional and not yet proven**: it is the aligned set
recorded in [desktop-wave-summary.md](desktop-wave-summary.md) (`## Gate 0 —
dependencies before code`) and [pc-continuation.md](pc-continuation.md) (`##
Gate 0 — version pins`), not an adopted build state. Gate 0 stays open until the
commands in `## Procedure` run green and every assertion in `##
Dependency-report assertions` and `## Acceptance criteria` holds. The shipped
repository still pins Kotlin `2.2.0` and Compose BOM `2026.06.00`
(`gradle/libs.versions.toml:2,13`), and no desktop module exists.

Evidence from this proof is CODE/configuration only. It does not produce PURE,
SIM-HARN or DEVICE evidence, and it does not prove rendering, a desktop binary,
a packaging task or a device walk. A passing configuration run is a precondition
for writing a screen, not a claim about the screen.

## Why the shipped pins cannot close Gate 0

The Android app resolves Compose `1.11.3` from BOM `2026.06.00`, and no published
Compose Multiplatform (CMP) release maps to that version: CMP `1.11.1` maps to
Compose `1.11.2` and CMP `1.12.2` maps to Compose `1.12.1`
([desktop-wave-summary.md](desktop-wave-summary.md), Gate 0 section). Kotlin
`2.2.0` has no published KMP-plugin envelope for AGP `8.13.2` (the range ends at
`8.10.0`, with Gradle capped at `8.14`). Taking a nearest-match pin would leave
`ui-common` compiling against two Compose API surfaces — a rendering failure,
not one isolated test — so no nearest-match pin is permitted.

## Exact pins

| Item | Shipped | Conditional Gate 0 pin | Role |
| --- | --- | --- | --- |
| Kotlin | `2.2.0` | `2.4.21` | KMP plugin (`org.jetbrains.kotlin.multiplatform`), Android plugin (`org.jetbrains.kotlin.android`) and Compose compiler plugin (`org.jetbrains.kotlin.plugin.compose`) all at `2.4.21` |
| Compose Multiplatform | not applied | `1.12.2` | desktop Gradle plugin (`org.jetbrains.compose`) and published artifact set |
| Compose BOM (Android) | `2026.06.00` | `2026.09.00` | resolves the Compose artifacts used by `ui-common` and `app` |
| Compose (resolved AndroidX artifacts) | `1.11.3` | `1.12.1` | version BOM `2026.09.00` resolves; the version CMP `1.12.2` expects |
| Gradle | `8.14.3` | `8.14.3` (unchanged) | wrapper; must fall inside the KMP plugin envelope |
| AGP | `8.13.2` | `8.13.2` (unchanged) | Android application plugin; must fall inside the KMP plugin envelope |
| JDK | 21 for JVM modules, Java 17 for `app` | 21 (unchanged) | `jvmToolchain(21)` for desktop and shared KMP code; `app` stays at Java 17 |

**AGP compatibility.** Kotlin `2.4.21` is recorded as covering shipped Gradle
`8.14.3` and AGP `8.13.2`. The run below must show that the resolved
`kotlin-gradle-plugin:2.4.21` configures an AGP `8.13.2` Android application and
an AGP `8.13.2` KMP Android library without forcing AGP down to `8.10.0` or
changing the wrapper. The future `ui-common` Android target must use the Kotlin
2.3+ plugin `com.android.kotlin.multiplatform.library` and the `android` DSL;
the scratch `sharedUi` module is that probe. If that combination fails to
configure, Gate 0 fails — it is not a reason to fall back to the older
`kotlin.android` plugin for the shared module.

The set remains conditional on the repo-wide Kotlin and BOM pins changing. If
that upgrade is not taken, Gate 0 stays open rather than adopting a
nearest-match pin.

## Scratch project

Create the proof in an isolated Gradle project outside the repository. Nothing
below is copied back into Flit, and no git operation is involved. Use the Flit
wrapper files so the Gradle version is exactly the shipped `8.14.3` rather than
a locally installed Gradle.

```
export GATE0_SCRATCH=/tmp/opencode/gate0-config-proof
mkdir -p "$GATE0_SCRATCH/gradle/wrapper"
cp -a /home/szszszs/flit/gradlew /home/szszszs/flit/gradlew.bat "$GATE0_SCRATCH"/
cp -a /home/szszszs/flit/gradle/wrapper/gradle-wrapper.properties \
      /home/szszszs/flit/gradle/wrapper/gradle-wrapper.jar "$GATE0_SCRATCH/gradle/wrapper/"
```

Create these files in `$GATE0_SCRATCH` with the contents shown. They mirror the
live plugin set and version catalog, with only the conditional pins changed.

`settings.gradle.kts`:

```kotlin
pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}
dependencyResolutionManagement {
    repositories {
        google()
        mavenCentral()
    }
}
rootProject.name = "gate0-proof"
include(":androidApp")
include(":sharedUi")
include(":desktopApp")
```

`gradle/libs.versions.toml`:

```toml
[versions]
kotlin = "2.4.21"
cmp = "1.12.2"
composeBom = "2026.09.00"
agp = "8.13.2"

[libraries]
androidx-compose-bom = { module = "androidx.compose:compose-bom", version.ref = "composeBom" }
androidx-compose-material3 = { module = "androidx.compose.material3:material3" }
androidx-compose-ui = { module = "androidx.compose.ui:ui" }

[plugins]
kotlin-multiplatform = { id = "org.jetbrains.kotlin.multiplatform", version.ref = "kotlin" }
kotlin-android = { id = "org.jetbrains.kotlin.android", version.ref = "kotlin" }
kotlin-compose = { id = "org.jetbrains.kotlin.plugin.compose", version.ref = "kotlin" }
compose = { id = "org.jetbrains.compose", version.ref = "cmp" }
android-application = { id = "com.android.application", version.ref = "agp" }
android-kmp-library = { id = "com.android.kotlin.multiplatform.library", version.ref = "agp" }
```

`build.gradle.kts` (root; keeps the `kotlin-reflect` alignment rule from the
live root build so a stray reflect version cannot hide in either report):

```kotlin
plugins {
    alias(libs.plugins.kotlin.multiplatform) apply false
    alias(libs.plugins.kotlin.android) apply false
    alias(libs.plugins.kotlin.compose) apply false
    alias(libs.plugins.compose) apply false
    alias(libs.plugins.android.application) apply false
    alias(libs.plugins.android.kmp.library) apply false
}

val kotlinReflectVersion = checkNotNull(libs.kotlin.reflect.get().version) {
    "kotlin-reflect must carry the Kotlin toolchain version"
}
allprojects {
    configurations.configureEach {
        resolutionStrategy.eachDependency {
            if (requested.group == "org.jetbrains.kotlin" &&
                requested.name == "kotlin-reflect"
            ) {
                useVersion(kotlinReflectVersion)
                because("kotlin-reflect matches the Kotlin toolchain")
            }
        }
    }
}
```

Add `kotlin-reflect = { module = "org.jetbrains.kotlin:kotlin-reflect",
version.ref = "kotlin" }` to `[libraries]` in the catalog above.

`androidApp/build.gradle.kts` (mirrors `app` with the BOM changed):

```kotlin
plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
}

android {
    namespace = "flit.gate0.androidprobe"
    compileSdk = 36
    defaultConfig {
        minSdk = 26
        targetSdk = 36
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies {
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.compose.ui)
}
```

`sharedUi/build.gradle.kts` (the future `ui-common` shape: one KMP Android
target via the Kotlin 2.3+ AGP plugin and one `jvm("desktop")` target):

```kotlin
plugins {
    alias(libs.plugins.kotlin.multiplatform)
    alias(libs.plugins.compose)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.android.kmp.library)
}

kotlin {
    androidTarget()
    jvm("desktop") {
        jvmToolchain(21)
    }
    sourceSets {
        commonMain.dependencies {
            implementation(compose.runtime)
            implementation(compose.ui)
            implementation(compose.material3)
        }
    }
}

android {
    namespace = "flit.gate0.sharedui"
    compileSdk = 36
}
```

`desktopApp/build.gradle.kts` (the future `:desktop` shape):

```kotlin
plugins {
    alias(libs.plugins.kotlin.multiplatform)
    alias(libs.plugins.compose)
    alias(libs.plugins.kotlin.compose)
}

kotlin {
    jvm("desktop") {
        jvmToolchain(21)
    }
    sourceSets {
        desktopMain.dependencies {
            implementation(compose.desktop.currentOs)
            implementation(project(":sharedUi"))
        }
    }
}
```

The `android { }` DSL details of `com.android.kotlin.multiplatform.library`
follow that AGP version's documented form; a configuration failure there is a
Gate 0 failure, not a cue to change the probe.

## Procedure

Run every command from `$GATE0_SCRATCH`. Keep the numbered log files; they are
the record of the proof. `--console=plain` keeps the output greppable.

1. Wrapper and JVM:

   ```
   ./gradlew --version --console=plain | tee 00-wrapper.txt
   ```

   Expect Gradle `8.14.3` and a Java 21 runtime. Add `--no-daemon` if a cached
   daemon would make the JVM line ambiguous.

2. Full configuration of all three projects (plugin resolution and target
   creation happen here, before any dependency report):

   ```
   ./gradlew help --console=plain | tee 01-configure.txt
   ```

3. Resolved buildscript classpath, to assert the plugin/AGP envelope:

   ```
   ./gradlew buildEnvironment :androidApp:buildEnvironment \
     :sharedUi:buildEnvironment :desktopApp:buildEnvironment \
     --console=plain | tee 02-plugin-env.txt
   ```

4. Android runtime classpath with BOM `2026.09.00`:

   ```
   ./gradlew :androidApp:dependencies --configuration debugRuntimeClasspath \
     --console=plain | tee 03-android-runtime.txt
   ```

5. Desktop runtime classpath with CMP `1.12.2`:

   ```
   ./gradlew :desktopApp:dependencies --configuration desktopRuntimeClasspath \
     --console=plain | tee 04-desktop-runtime.txt
   ```

6. All shared-module configurations, to cover both of its targets:

   ```
   ./gradlew :sharedUi:dependencies --console=plain | tee 05-sharedui-all.txt
   ```

7. Corroborating compile of the probe targets (recorded with the proof, but it
   does not replace the configuration and report checks above):

   ```
   ./gradlew :androidApp:compileDebugKotlin :sharedUi:compileKotlinDesktop \
     :desktopApp:compileDesktopKotlin --console=plain | tee 06-probe-compile.txt
   ```

No task in this procedure builds a screen, runs a test, packages a bundle or
touches the Flit working tree.

## Dependency-report assertions

Run these against the log files from `## Procedure`. "Must be empty" means a
zero-length result; a match is a failed assertion.

1. Layout and resolved versions observed:

   ```
   grep -E 'Gradle |JVM:' 00-wrapper.txt
   grep -E 'org\.jetbrains\.kotlin|org\.jetbrains\.compose|com\.android\.tools\.build:gradle' 02-plugin-env.txt
   ```

   Expect Gradle `8.14.3`, JVM `21`, `kotlin-gradle-plugin:2.4.21`,
   `compose-gradle-plugin:1.12.2`, `com.android.tools.build:gradle:8.13.2`, and
   no `2.2.0`, `1.11.1` or `8.10.0` in those lines.

2. One Compose coordinate resolves to one version across Android and desktop:

   ```
   grep -hE 'androidx\.compose' 03-android-runtime.txt 04-desktop-runtime.txt \
     | grep -oE 'androidx\.compose[a-zA-Z0-9_.-]*:[a-zA-Z0-9_.-]+:[0-9]+\.[0-9]+\.[0-9]+(-[a-zA-Z0-9]+)?' \
     | sort -u > compose-coords.txt
   cut -d: -f1,2 compose-coords.txt | sort | uniq -d   # must be empty
   ```

3. Every resolved AndroidX Compose module is `1.12.1`:

   ```
   grep -v ':1\.12\.1$' compose-coords.txt   # must be empty
   ```

4. The shipped and intermediate Compose versions are absent from both reports:

   ```
   grep -nE ':1\.11\.(2|3)' 03-android-runtime.txt 04-desktop-runtime.txt 05-sharedui-all.txt   # must be empty
   ```

5. CMP artifacts resolve to `1.12.2`:

   ```
   grep -hE 'org\.jetbrains\.compose' 04-desktop-runtime.txt 05-sharedui-all.txt \
     | grep -oE 'org\.jetbrains\.compose[a-zA-Z0-9_.-]*:[a-zA-Z0-9_.-]+:[0-9]+\.[0-9]+\.[0-9]+(-[a-zA-Z0-9]+)?' \
     | sort -u | grep -v ':1\.12\.2$'   # must be empty
   ```

6. Kotlin runtime artifacts agree with the compiler:

   ```
   grep -hE 'org\.jetbrains\.kotlin:' 03-android-runtime.txt 04-desktop-runtime.txt \
     | grep -E 'kotlin-(stdlib|reflect)' | grep -v ':2\.4\.21'   # must be empty
   ```

7. `sharedUi` resolves the same Compose set for its Android and desktop targets
   as steps 2–3 found, with no target-specific second version:

   ```
   grep -hE 'androidx\.compose' 05-sharedui-all.txt \
     | grep -oE 'androidx\.compose[a-zA-Z0-9_.-]*:[a-zA-Z0-9_.-]+:[0-9]+\.[0-9]+\.[0-9]+(-[a-zA-Z0-9]+)?' \
     | sort -u | grep -v ':1\.12\.1$'   # must be empty
   ```

## Acceptance criteria

Gate 0 closes only when all of the following hold:

- Every command in `## Procedure` exits zero, including the configuration run
  and the corroborating compile.
- The wrapper is Gradle `8.14.3` and the JVM is JDK 21; the AGP plugin resolved
  is `8.13.2` with `kotlin-gradle-plugin:2.4.21` and
  `compose-gradle-plugin:1.12.2`.
- The `com.android.kotlin.multiplatform.library` plugin configures an Android
  target at AGP `8.13.2` alongside the `jvm("desktop")` target. No fallback to
  `org.jetbrains.kotlin.android` for the shared module was used to make it pass.
- Assertions 2–7 in `## Dependency-report assertions` all pass: exactly one
  resolved version per Compose coordinate, `1.12.1` across Android, shared and
  desktop classpaths, `1.12.2` for CMP artifacts, and `2.4.21` for Kotlin
  runtime artifacts.
- The logs are kept together as the proof record, with the exact commands and
  their outputs. No nearest-match substitution was made in any file.
- The repo-wide Kotlin and BOM pins question has been decided: the conditional
  set is adopted only as a separate, explicit build change. A green scratch run
  does not itself edit `gradle/libs.versions.toml`.

Until these hold, the pin set stays conditional and Gate 0 stays open. No
`ui-common` or `:desktop` module is created and no desktop screen is written.

## On failure

A non-zero exit from any procedure command, or any failed assertion, leaves Gate
0 open. The response is to stop, not to adjust pins until the report looks
green:

- Record the failing command, its exit code and the offending resolved lines in
  the proof record, and carry the failure into
  [failure-analysis.md](failure-analysis.md) as the Gate 0 architecture item
  (`## Ranked release and desktop blockers`, rank 2). Do not report the set as
  proven or adopted.
- Do not take a nearest-match pin. Do not downgrade Compose to `1.11.2`/`1.11.3`
  to meet a BOM, do not drop AGP to `8.10.0` to meet a KMP plugin, and do not
  change the Gradle wrapper to make a plugin resolve. Each of those trades moves
  the mismatch into rendering or the shipped Android build.
- Do not create `ui-common` or `:desktop`, do not move any test-bearing seam,
  and do not start a desktop screen while the gate is open. The hard gate in
  [pc-continuation.md](pc-continuation.md) (`## Hard gate before any desktop
  screen`) and [03-quality-gates.md](03-quality-gates.md) still applies.
- Leave the Flit working tree unchanged. The scratch project is disposable and
  outside the repository; keep its logs for the record but do not commit it or
  run any git operation.
- Re-run the full procedure after the upstream compatibility question is
  resolved. A partial pass — for example, a green Android report with a second
  Compose version on the desktop classpath — is still a failure.

## Related documents

- [desktop-wave-summary.md](desktop-wave-summary.md) — Gate 0 decision and
  conditional upgrade rationale.
- [pc-continuation.md](pc-continuation.md) — Gate 0 pin table and the hard gate
  before any desktop screen.
- [desktop-toolchain.md](desktop-toolchain.md) — shipped pins, module build
  plans and the unresolved compatibility items.
- [desktop-risk-register.md](desktop-risk-register.md) — risk 1, Compose
  version alignment, and its verification step.
- [failure-analysis.md](failure-analysis.md) — Gate 0 as rank 2 blocker.
- [03-quality-gates.md](03-quality-gates.md) — completeness, evidence labels
  and failure-story rules.
