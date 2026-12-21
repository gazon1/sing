import org.gradle.api.provider.Provider
import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import java.util.Properties

plugins {
    id("com.android.application")
    alias(libs.plugins.composeCompiler)
    alias(libs.plugins.detekt)
    // NOTE: `alias(libs.plugins.tracer)` used to be here. The vendor plugin and SDK
    // are in :pro (FSL-1.1-ALv2) — see pro/build.gradle.kts. Applying it here would
    // put proprietary code in an Apache-2.0 module. ADR 2026-10-05-provenance-audit §3.
    id("io.insert-koin.compiler.plugin")
    `maven-publish`
}

// Whether to build the source-available `pro` catalogue in. Default false, so a fresh
// clone is Apache-2.0-only and needs no proprietary artefact to resolve. Read through
// `providers.*` rather than System.getenv for the same configuration-cache reason the
// Tracer tokens used to be: a raw environment read is snapshotted at configuration time
// and silently goes stale.
val withPro: Boolean =
    providers
        .gradleProperty("withPro")
        .orElse("false")
        .map { it.toBoolean() }
        .get()

kotlin {
    compilerOptions {
        jvmTarget = JvmTarget.JVM_11
    }
}

// The Google ADK (`:shared` declares it) arrives with `net.sf.kxml:kxml2` — a
// desktop implementation of the legacy `org.xmlpull.v1` XML pull parser API.
// Android ships that API in the platform: `android.content.res.XmlResourceParser`
// implements `org.xmlpull.v1.XmlPullParser`. The jar is therefore a SECOND,
// program-class copy of an API the platform provides as a library class, and R8
// refuses to merge the two:
//
//   ERROR: R8: Library class android.content.res.XmlResourceParser implements
//   program class org.xmlpull.v1.XmlPullParser
//   (origin: .../net.sf.kxml/kxml2/2.3.0/kxml2-2.3.0.jar)
//
// The release build died in `minifyReleaseWithR8` before it produced an APK
// (#3851). The exclusion is HERE, in the module whose Android runtime classpath
// R8 reads: on Android the platform's own parser factory is the one that
// answers, and the desktop application keeps the jar — the JVM has no such API
// of its own.
configurations.matching { it.name.endsWith("RuntimeClasspath") }.configureEach {
    exclude(group = "net.sf.kxml", module = "kxml2")
}

dependencies {
    implementation(project(":shared"))

    // The custom rule sets (via :detekt-rules plugin / ServiceLoader). Without this, no
    // project rule applies to androidApp at all.
    detektPlugins(project(":detekt-rules"))

    // AndroidX
    implementation(libs.androidx.activity.compose)

    // DataStore
    implementation(libs.androidx.datastore.preferences)

    // Koin
    implementation(libs.koin.android)

    // Navigation 3 — the deep-link request type lives in the runtime, and the
    // Activity turns the incoming intent into one. `:shared` declares nav3 as
    // `implementation`, so it is not visible transitively.
    implementation(libs.androidx.navigation3.runtime)
    implementation(libs.androidx.navigation3.runtime.android)

    // DateTime — required because shared uses kotlinx.datetime.LocalDate in Task models
    implementation(libs.kotlinx.datetime)

    // Play In-App Updates
    implementation(libs.play.app.update)
    implementation(libs.play.app.update.ktx)

    // `Task.await()` — the way a Play Task is awaited without reading
    // `Task.result` synchronously. Play's own KTX wrapper around it is
    // `internal`, so the coroutine adapter is a separate artifact.
    implementation(libs.kotlinx.coroutines.play.services)

    // `Dispatchers.Main` — Play's update flow has to be started from the main
    // thread, and the gate's scope lives there.
    implementation(libs.kotlinx.coroutines.android)

    // Compose
    implementation(libs.compose.ui.tooling.preview)
    debugImplementation(libs.compose.ui.tooling)

    // The source-available catalogue. `-PwithPro=true` is what pulls it in, and it is
    // absent by default: the free configuration must build and pass every gate with no
    // proprietary code on the classpath at all. That is the property the open-core model
    // rests on, and it is only true if the default really is free.
    if (withPro) {
        implementation(project(":pro"))
    }

    // Testing — Android Instrumentation (adb device)
    androidTestImplementation(libs.androidx.testExt.junit)
    androidTestImplementation(libs.androidx.espresso.core)
    androidTestImplementation(libs.androidx.uiautomator)
    androidTestImplementation(libs.compose.foundation)
    androidTestImplementation(libs.compose.ui.test.junit4)
    // The Compose Multiplatform resources API. `:shared` declares it as
    // `implementation`, so the app does not see the types of the resource
    // environment on its own compile classpath — and the locale test names
    // them: it asks the platform for an environment and reads the bundle in
    // it. The artifact is already on the runtime classpath through `:shared`;
    // this declaration is about seeing it from the test.
    androidTestImplementation(libs.compose.components.resources)
    androidTestImplementation(libs.kotlinx.coroutines.test)
    androidTestImplementation(libs.koin.test)

    // Room's own migration test helper. The instrumented upgrade test builds
    // the old database from Room's exported schema with it, instead of parsing
    // the export by hand and writing out the DDL the helper already knows how
    // to apply.
    androidTestImplementation(libs.androidx.room3.testing)

    // The database seam — the instrumented upgrade test opens a real Room
    // database on the device and runs the migration chain on it. `:shared`
    // depends on `:core-database` with `implementation`, so the seam is not
    // visible here on its own.
    androidTestImplementation(project(":core-database"))

    // JVM unit tests. The update gate's decision — priority, cooldown, retry
    // after a failed check, the lifetime of the Activity that hosts the offer
    // — is logic, not device behaviour, and it is exercised on the JVM.
    testImplementation(libs.junit.jupiter)
    testImplementation(libs.kotlinx.coroutines.test)
    testRuntimeOnly(libs.junit.platform.launcher)
}

// ---------------------------------------------------------------------------
// Build provenance in versionName
//
// A green Maestro run is only evidence about the binary that ran. After an
// emulator is restored from a snapshot, `run-maestro` reinstalls nothing, so
// the device holds whatever APK the snapshot held — and the flows report a
// result for a build that no longer exists. Size and mtime are not a substitute
// for identity: both are satisfied by a rebuild that changed only the sources
// this run is supposed to be testing.
//
// So a debug build carries its git sha in versionName, and run-maestro reads
// that sha back with `dumpsys package` and refuses to run when it disagrees with
// the checkout. Release builds keep the plain version: a user-facing string is
// not the place for a build identifier, and a release sha is not evidence
// anyway — nobody runs flows against a release build.
//
// Read through providers.exec rather than a bare `git` call: the configuration
// cache snapshots the filesystem, so a value read by running git at
// configuration time goes stale exactly when the commit changes. An absent git
// (a source tarball, a CI export) yields "unknown" and the check degrades to
// comparing "unknown" with "unknown" instead of failing every build.
// ---------------------------------------------------------------------------
val gitShaProvider: Provider<String> =
    providers
        .exec {
            commandLine("git", "rev-parse", "--short=12", "HEAD")
        }.standardOutput.asText
        .map { it.trim() }
        .orElse("unknown")

// ---------------------------------------------------------------------------
// Google OAuth client id
//
// An OAuth client id is per-install-and-per-CI, and it identifies *this* app to Google
// rather than protecting anything secret. It is still not committed: a default one in the
// tree would be a value that silently works for whoever cloned it and fails for everyone
// else, which is the worst of both — a build that looks configured and cannot authorise.
//
// So the id is read from `local.properties` (gitignored, per-checkout) and defaults to the
// empty string. The empty default is a supported build, not a degraded one:
// `buildTimeGoogleClientId()` treats blank as "no id baked in" and the app asks the user
// to paste one, so a contributor without credentials gets a working app and a clear
// prompt rather than a build failure at configuration time.
//
// The file is read defensively because it is genuinely optional in this repo: worktrees
// and CI do not have one, and a missing file must not fail a build that has no use for
// its contents.
// ---------------------------------------------------------------------------
val googleClientId: String =
    run {
        val localProperties = rootProject.file("local.properties")
        if (!localProperties.isFile) {
            ""
        } else {
            val properties = Properties()
            localProperties.inputStream().use(properties::load)
            // `getProperty(key, default)` rather than a null check afterwards: an absent key
            // and a key explicitly set to an empty value both mean "not configured", and only
            // one of them arrives as null.
            properties.getProperty("google.client.id", "").trim()
        }
    }

val supabaseUrl: String =
    run {
        val localProperties = rootProject.file("local.properties")
        if (!localProperties.isFile) {
            ""
        } else {
            val properties = Properties()
            localProperties.inputStream().use(properties::load)
            properties.getProperty("supabase.url", "").trim()
        }
    }

val supabaseAnonKey: String =
    run {
        val localProperties = rootProject.file("local.properties")
        if (!localProperties.isFile) {
            ""
        } else {
            val properties = Properties()
            localProperties.inputStream().use(properties::load)
            properties.getProperty("supabase.anonKey", "").trim()
        }
    }

// ---------------------------------------------------------------------------
// Test auth bypass
//
// When true, the app bypasses the auth screen using in-memory stubs.
// For E2E smoke tests only; never set in production builds.
//
// A DEBUG build carries it BY DEFAULT. A debug build that opens on the
// sign-in screen cannot run a single flow — every flow then waits 45 seconds
// for a shell that is behind it, and the suite looks broken while it is
// really measuring the wrong binary. So the binary that cannot be tested
// must not be the one a build produces by accident: the default is the one
// that can.
//
// A release build never carries it unless somebody asks for it in so many
// words. `-PTEST_AUTH_BYPASS=false` is the way to ask for the real auth
// stack; it is the only way to turn the bypass off.
//
// The field is declared per build type rather than once in `defaultConfig`,
// because the two types disagree about it: a debug build starts signed in, a
// release build does not, and one declaration for both cannot say that.
// ---------------------------------------------------------------------------
val testAuthBypass: Boolean? =
    providers
        .gradleProperty("TEST_AUTH_BYPASS")
        .orNull
        ?.toBoolean()

// Escaped for embedding in a generated Java string literal.
//
// A client id is `NNNNNNNNNN-abcdefghijklmnop.apps.googleusercontent.com`, which contains
// no character needing this — but the value comes from a file a developer edits, and an
// unescaped backslash or quote there would produce a `BuildConfig.java` that does not
// compile, with an error pointing at generated code rather than at the file that caused it.
// Cheap to be right about, and it keeps the failure impossible instead of unlikely.
val googleClientIdLiteral: String =
    "\"" + googleClientId.replace("\\", "\\\\").replace("\"", "\\\"") + "\""

android {
    namespace = "com.singularity.todo"
    compileSdk =
        libs.versions.sdk.compile
            .get()
            .toInt()
    compileSdkMinor = 1

    defaultConfig {
        applicationId = "com.singularity.todo"
        minSdk =
            libs.versions.sdk.min
                .get()
                .toInt()
        targetSdk =
            libs.versions.sdk.target
                .get()
                .toInt()
        versionCode = (project.findProperty("VERSION_CODE") as String?)?.toIntOrNull() ?: 1
        versionName = (project.findProperty("VERSION_NAME") as String?) ?: "0.1.0"

        // The Application class differs between the two configurations, and the
        // difference is not cosmetic: `ProSingularityApp` implements the vendor's
        // `HasTracerConfiguration`, so naming it in the free build would put a
        // proprietary type in an Apache-2.0 module. A manifest placeholder keeps the
        // choice in one place instead of editing the manifest per configuration.
        manifestPlaceholders["appClass"] =
            if (withPro) {
                "com.singularity.todo.pro.ProSingularityApp"
            } else {
                "com.singularity.todo.SingularityApp"
            }

        // Instrumentation test runner
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"

        // Consumed reflectively by shared's `buildTimeGoogleClientId()` — shared compiles
        // before this module's BuildConfig exists, so it cannot import the field.
        // `GOOGLE_CLIENT_ID` is the field name that lookup asks for.
        buildConfigField("String", "GOOGLE_CLIENT_ID", googleClientIdLiteral)

        // Consumed reflectively by shared's `buildTimeSupabaseConfig()` — shared compiles
        // before this module's BuildConfig exists, so it cannot import the field.
        // `SUPABASE_URL` and `SUPABASE_ANON_KEY` are the field names that lookup asks for.
        // The values come from local.properties (CI: injected, dev: personal project).
        buildConfigField("String", "SUPABASE_URL", "\"" + supabaseUrl + "\"")
        buildConfigField("String", "SUPABASE_ANON_KEY", "\"" + supabaseAnonKey + "\"")
    }
    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
            // ADK's Google API/auth JARs each contain a classpath index. The APK contains
            // dexed classes, so the Java JAR indexes are unnecessary and collide on merge.
            excludes += "/META-INF/INDEX.LIST"
            // Preserve both dependency reports from the Apache HTTP client libraries.
            merges += "/META-INF/DEPENDENCIES"
        }
    }
    buildTypes {
        debug {
            // `0.1.0+g<sha>` — the sha is what `dumpsys package versionName`
            // gives back, and what run-maestro compares against the checkout
            // before it runs a single flow. Gradle accepts `+` in versionName;
            // the character survives into the manifest unchanged.
            versionNameSuffix = "+g${gitShaProvider.get()}"
            // When true, SingularityApp loads test stubs that bypass Supabase auth entirely.
            // The app starts with a fake signed-in session, no network calls are made, and the
            // auth screen is never shown. For E2E smoke tests only; never set in production.
            buildConfigField("boolean", "TEST_AUTH_BYPASS", (testAuthBypass ?: true).toString())
            // A debug build normally replaces the installed app in place. When the
            // installed app carries a different signature — a release build signed
            // with the key from the CI secrets — Android refuses the update, and
            // the only way in is to uninstall, which takes the app's local data
            // with it. A suffix turns the debug build into a second app on the
            // device: it installs next to the release build and each keeps its own
            // data, so a fix can be tried on a phone that carries real data.
            //
            // Off by default. Maestro flows and the CI smoke run address the app
            // as `com.singularity.todo`, and that name must not move.
            val parallelInstallSuffix = (project.findProperty("parallelInstallSuffix") as String?) ?: ""
            if (parallelInstallSuffix.isNotEmpty()) {
                applicationIdSuffix = parallelInstallSuffix
            }
        }
        release {
            isMinifyEnabled = true
            // A release build never bypasses the auth screen unless somebody
            // asks for it in so many words.
            buildConfigField("boolean", "TEST_AUTH_BYPASS", (testAuthBypass ?: false).toString())
            // Signing is driven by GitHub Actions secrets (ANDROID_KEYSTORE_BASE64 etc.)
            // set as env vars by release.yml.  The production job fails-closed if any
            // secret is absent, so a missing key never silently produces an unsigned
            // APK.  The manual dry-run job holds no key at all and builds an unsigned
            // APK on purpose: it is the artefact of a build that had no credential.
            val keystorePath = System.getenv("SIGNING_KEYSTORE_PATH")
            val keystorePassword = System.getenv("SIGNING_KEYSTORE_PASSWORD")
            val keyAlias = System.getenv("SIGNING_KEY_ALIAS")
            val keyPassword = System.getenv("SIGNING_KEY_PASSWORD")
            if (keystorePath != null && keystorePassword != null && keyAlias != null && keyPassword != null) {
                signingConfig =
                    signingConfigs.create("release") {
                        storeFile = file(keystorePath)
                        storePassword = keystorePassword
                        this.keyAlias = keyAlias
                        this.keyPassword = keyPassword
                    }
            }
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
        }
    }
    sourceSets {
        // The exported Room schemas, as assets of the test APK: the instrumented
        // upgrade test plants a database of an older version and needs Room's own
        // DDL for it — the same export the JVM fixture applies. The exports are
        // read where they are written by Room, so the two tiers cannot drift.
        //
        // The fixture rows live next to the exports for the same reason: one
        // file describes the database a user of the oldest supported version
        // had, and both tiers read it — the JVM tier from the repository, the
        // Android tier from this asset.
        getByName("androidTest") {
            // `directories`, not `srcDir(...)` / `srcDirs(...)`: both are deprecated in AGP 9.
            assets.directories.add(rootProject.file("core-database/schemas").absolutePath)
            assets.directories.add(rootProject.file("core-database/fixtures").absolutePath)
        }
        if (withPro) {
            // Compiled only in the pro configuration. `getByName("main").kotlin.srcDir`
            // rather than a named source set: the files belong to the main variant (they
            // are part of the shipped app), they are simply not part of the free build.
            // `directories`, not `srcDir(...)` / `srcDirs(...)`: both are deprecated in AGP 9.
            // Adding to the set rather than replacing it keeps the default
            // `src/main/kotlin` in place — `setSrcDirs` would have dropped it.
            getByName("main").kotlin.directories.add("src/pro/kotlin")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
    testOptions {
        unitTests {
            // The framework's methods are stubs in a JVM unit test, and a
            // stub throws by default. `Log.w` is how a failed update check is
            // made observable, and a test that exercises the failure path
            // would fail on the log call rather than on the decision — the
            // default value is the log line the check would have written.
            isReturnDefaultValues = true
        }
    }
    buildFeatures {
        compose = true
        buildConfig = true
        // REQUIRED by AppTracer from AGP 9 onward: the SDK embeds resources at
        // build time via resValues, and AGP 9 disabled the feature by default.
        // Omitting this fails at RUNTIME, not at build time. This is the first
        // resValues use in the repo, so it sets the pattern for future SDKs.
        resValues = true
    }
}

// ---------------------------------------------------------------------------
// detekt — static analysis
// ---------------------------------------------------------------------------
// detekt — static analysis
//
// 2026-10-05: this module was on detekt-minimal.yml with ignoreFailures = true, which
// meant it was outside the governance net in two ways at once: no custom rule applied to
// it, and nothing it did report could fail a build. It now uses the same config as
// :shared and :detekt-rules, with the custom rule sets on the classpath.
//
// The module is small (8 files in src/main) and came to 0 findings after auto-correct and
// two real fixes, so there is no baseline to carry — `baseline-androidApp.xml` does not
// exist and should not be created unless a future change needs one.
detekt {
    config.setFrom(rootProject.file("config/detekt/detekt.yml"))
    baseline =
        rootProject
            .file("config/detekt/baseline-androidApp.xml")
            .takeIf { it.isFile }
    buildUponDefaultConfig = true
    ignoreFailures = false // enforcing — a baseline covers accepted debt when there is one
    // `src/debug` is scanned. It was not, and that was the defect: a source set detekt
    // is not told about is a source set where a real defect can hide indefinitely, and
    // it is invisible from the report — detekt scans what it is told to scan and says
    // nothing about what it was not told to scan.
    //
    // The six findings that remain are carried in the baseline with a reason each, not
    // suppressed by source set. A seeder that blocks a thread, stamps real time and
    // swallows failures is doing its job, and the rules forbidding those are right for
    // production code; but baselining them as one blanket exemption would make them
    // indistinguishable from the nine formatting defects that were genuinely fixed. The
    // split was measured before anything changed: 15 findings, 9 fixed, 6 baselined.
    //
    // Policy and the alternative considered: openspec/changes/androidapp-debug-lint-policy,
    // docs/decisions/2026-10-05-debug-source-set-is-linted.md, issue #99.
    // `DetektSourceSetsAreAllScannedTest` fails if a source set is added to this module
    // and not here, which is the class of defect this line used to be.
    // A flat literal list on purpose, with `src/pro/kotlin` always in it.
    //
    // `DetektSourceSetsAreAllScannedTest` reads this list with a regex and fails if a
    // source set that exists on disk is missing from it. A conditional spread —
    // `*(if (withPro) arrayOf("src/pro/kotlin") else emptyArray())` — compiles and looks
    // clever, but the path is then invisible to that test, which is precisely the omission
    // the test exists to catch.
    //
    // Linting the pro sources in *both* configurations is also just correct: the directory
    // is on disk either way, and a file nobody lints is a file where a defect accumulates
    // without a signal. Only *compilation* is gated on `withPro`, not linting.
    source.setFrom(
        "src/main/kotlin",
        "src/test/kotlin",
        "src/androidTest/kotlin",
        "src/debug/kotlin",
        "src/pro/kotlin",
    )
}

// JUnit Platform (Jupiter) — the JVM unit tests.
//
// The tag filter is the same one every other module applies, so the
// population a run selects is the population every module sees: an absent
// selector runs everything except the slow half.
tasks.withType<Test>().configureEach {
    useJUnitPlatform {
        systemProperty("junit.jupiter.execution.parallel.enabled", "true")
        systemProperty("junit.jupiter.execution.parallel.mode.default", "concurrent")
        systemProperty("junit.jupiter.execution.parallel.mode.classes.default", "concurrent")
        systemProperty("junit.jupiter.execution.parallel.config.strategy", "dynamic")

        val tags =
            (project.findProperty("test.tags") as String?)
                ?.split(",")
                ?.map { it.trim() }
                ?.filter { it.isNotEmpty() } ?: emptyList()
        when {
            tags.isEmpty() -> {
                // Default: run everything EXCEPT @Tag("slow") — slow requires -Ptest.tags=slow
                excludeTags("slow")
            }

            tags == listOf("all") -> {
                Unit
            }

            else -> {
                includeTags(*tags.toTypedArray())
            }
        }
    }

    // Discovering nothing is a configuration error, not a pass — the same rule
    // every other module carries. This module's classes are `@Tag("fast")`,
    // so a run that selects the fast population discovers them, and a run
    // that selects nothing is a broken selector rather than an empty suite.
    failOnNoDiscoveredTests = true
}
