import kotlinx.kover.gradle.plugin.dsl.CoverageUnit

@Suppress("UnstableApiUsage")
rootProject.name = "singularity-todo"

pluginManagement {
    repositories {
        google {
            mavenContent {
                includeGroupAndSubgroups("androidx")
                includeGroupAndSubgroups("com.android")
                includeGroupAndSubgroups("com.google")
            }
        }
        // Maven Central through Google's official mirror.
        //
        // The GitHub-hosted runners lost access to repo.maven.apache.org on
        // 2026-11-18: every job that resolved the buildscript classpath from
        // Central died with "Could not find kover-gradle-plugin-0.9.11.jar".
        // That message is Gradle's way of reporting a JAR that is not there —
        // the POM resolves, the JAR does not — and it names only Central,
        // because Central is where the metadata came from.
        //
        // The mirror is Google's full mirror of Central, and it is listed
        // BEFORE Central on purpose. Gradle fetches a module's artifacts from
        // the same repository that served its metadata, so a fallback listed
        // after Central is never consulted for a JAR Central could not serve.
        // Central stays in the list as the fallback for whatever the mirror
        // does not carry.
        //
        // The plugin portal stays last, as the fallback for whatever the
        // mirror does not carry. Nothing in this build NEEDS it: the plugins
        // that used to make the portal mandatory (the foojay toolchain
        // resolver) are gone — see the ADR below.
        maven {
            name = "MavenCentralGoogleMirror"
            url = uri("https://maven-central.storage-download.googleapis.com/maven2/")
        }
        mavenCentral()
        gradlePluginPortal()
        // The reusable Pkl KMP plugin (#4101) — the EXTERNAL plugin that owns
        // the reusable Gradle/Pkl integration, published by JitPack under the
        // `com.github.gazon1` group.
        //
        // JitPack serves ONE group, and it serves it from anywhere on the
        // internet, so it is fenced with `exclusiveContent`: the module of
        // the plugin is resolved from JitPack and from nowhere else, and
        // nothing else of this build is ever looked up there. The version is
        // an immutable release tag, read from `gradle.properties` — one
        // number, one place (ADR 2026-12-17-one-version-one-place).
        exclusiveContent {
            forRepository {
                maven {
                    name = "JitPack"
                    url = uri("https://jitpack.io")
                }
            }
            filter {
                includeModule("com.github.gazon1", "pkl-kotlin-gradle-plugin")
            }
        }
    }
    // The DEFAULT version of every plugin this build applies.
    //
    // A module applies a plugin by its id alone — `id("com.android.application")` —
    // and the number comes from here. That is the whole point: the version of a
    // plugin lives in exactly one place (gradle.properties, read through
    // `providers.gradleProperty`), and no module repeats it.
    //
    // It cannot live in the version catalog: the catalog hands a version to the
    // plugin ONLY through an alias, and an alias in a module's `plugins {}` block
    // is the second copy of the number the user had to delete. The catalog stays
    // the catalogue of libraries; this block is the catalogue of build plugins.
    // ADR 2026-12-17-one-version-one-place.
    plugins {
        // The DOT form of `version(...)` is deliberate. Dependabot's Gradle
        // parser reads a plugin's version out of a `plugins { }` block with the
        // regex `version\s+<token>` — the infix form `version <expression>`
        // matches it, and the expression it would capture here is
        // `providers.gradleProperty(`, which is not a version. The dot form has
        // no whitespace after `version`, so the parser sees no version at all
        // and leaves the plugin alone: these four versions are the build's own,
        // and a bump of them is a change of `gradle.properties`.
        id("com.android.application").version(providers.gradleProperty("agpVersion").get()).apply(false)
        id(
            "com.android.kotlin.multiplatform.library",
        ).version(providers.gradleProperty("agpVersion").get()).apply(false)
        id("com.google.devtools.ksp").version(providers.gradleProperty("kspVersion").get()).apply(false)
        id(
            "io.insert-koin.compiler.plugin",
        ).version(providers.gradleProperty("koinCompilerPluginVersion").get()).apply(false)
        id(
            "org.jetbrains.kotlinx.kover.aggregation",
        ).version(providers.gradleProperty("koverVersion").get()).apply(false)
        // Square Wire — the Protobuf generator. The version is a build-plugin
        // version, so it lives in gradle.properties with the other plugin
        // versions, and not in the version catalogue.
        id(
            "com.squareup.wire",
        ).version(providers.gradleProperty("wireVersion").get()).apply(false)
        // The reusable Pkl KMP plugin (#4101). The id is applied by `:shared`
        // without a version of its own — the number lives in
        // `gradle.properties`, and it is the same number the resolution
        // strategy below turns into the JitPack coordinate.
        id(
            "dev.gazon1.pkl-kmp",
        ).version(providers.gradleProperty("pklKmpPluginVersion").get()).apply(false)
    }
    // Map plugin id "koin" → module "io.insert-koin:koin-gradle-plugin".
    // Koin 4.x publishes the compiler as a plain Gradle plugin JAR without a
    // plugin-marker artifact, so the plugins DSL alone can't resolve it.
    resolutionStrategy {
        eachPlugin {
            if (requested.id.id == "koin") {
                useModule("io.insert-koin:koin-gradle-plugin:${requested.version}")
            }
            // The compiler plugin (io.insert-koin.compiler.plugin) also lacks a
            // plugin-marker artifact in some releases; resolve it explicitly.
            //
            // The version is read from the property, NOT from `requested.version`:
            // a plugin whose version comes from the DEFAULT declared in
            // `pluginManagement.plugins` arrives here with a null
            // `requested.version` (the default is applied after this strategy
            // runs), and the module coordinate would read
            // "io.insert-koin:koin-compiler-gradle-plugin:null". One number, one
            // place — gradle.properties — is read here and by the default above.
            if (requested.id.id == "io.insert-koin.compiler.plugin") {
                useModule(
                    "io.insert-koin:koin-compiler-gradle-plugin:" +
                        providers.gradleProperty("koinCompilerPluginVersion").get(),
                )
            }
            // The Pkl KMP plugin is published on JitPack as a MODULE and not
            // as a plugin-marker artifact, so the plugins DSL alone cannot
            // resolve it: the coordinate is named here, and it carries the
            // immutable tag from `gradle.properties`.
            if (requested.id.id == "dev.gazon1.pkl-kmp") {
                useModule(
                    "com.github.gazon1:pkl-kotlin-gradle-plugin:" +
                        providers.gradleProperty("pklKmpPluginVersion").get(),
                )
            }
        }
    }
}

dependencyResolutionManagement {
    repositories {
        google {
            mavenContent {
                includeGroupAndSubgroups("androidx")
                includeGroupAndSubgroups("com.android")
                includeGroupAndSubgroups("com.google")
            }
        }
        // The same mirror as in pluginManagement above, and for the same reason:
        // the runners could not fetch from repo.maven.apache.org, and Gradle
        // resolves a module's artifacts only from the repository that served
        // its metadata. Listed first, Central second.
        maven {
            name = "MavenCentralGoogleMirror"
            url = uri("https://maven-central.storage-download.googleapis.com/maven2/")
        }
        mavenCentral()
        // The keymap runtime (#4104) is published by its own repository
        // through JitPack. The group is named here, so the repository is
        // consulted for the keymap artifacts and for nothing else.
        maven {
            name = "JitPack"
            url = uri("https://jitpack.io")
            content {
                includeGroup("com.github.gazon1.keymap-runtime")
            }
        }
        // The published Sync Engine (#4004).
        //
        // `com.github.gazon1.sync-engine` is published through JitPack, and the
        // repository that publishes it is NOT a general-purpose one: JitPack
        // builds any GitHub repository on demand, so an unscoped `maven(...)`
        // entry would let this build resolve an artefact from a repository that
        // happens to be on GitHub — which is not a supply chain this project
        // wants.
        //
        // `exclusiveContent` is the narrow form: the group is served from JitPack
        // and from nowhere else, and every other group keeps the repositories
        // above. The ordering of those is untouched — JitPack is added last and
        // takes only the one group it owns.
        exclusiveContent {
            forRepository {
                maven {
                    name = "JitPack"
                    url = uri("https://jitpack.io")
                }
            }
            filter {
                includeGroup("com.github.gazon1.sync-engine")
            }
        }
    }
}

plugins {
    // The foojay toolchain resolver is NOT applied here, and that is a
    // deliberate change (ADR 2026-12-17-the-build-needs-one-jdk-not-a-portal-plugin).
    //
    // It was the only plugin in this build whose artifact exists nowhere but
    // the Gradle Plugin Portal: `org.gradle.toolchains:foojay-resolver` answers
    // 404 on Maven Central and on Google's Central mirror, and the marker
    // answers 404 on the mirror too. A plugin in the `plugins {}` block is
    // resolved during SETTINGS EVALUATION, so when the portal is unreachable
    // the whole build dies before a single task runs:
    //
    //   Plugin [id: 'org.gradle.toolchains.foojay-resolver-convention',
    //   version: '1.0.0'] was not found in any of the following sources
    //
    // That is what happened to every job of this repository on 2026-12-16,
    // on `dev` as well as on this branch: the runners could not reach
    // plugins.gradle.org, and the failure looked like a broken build script.
    // It was neither: `dev` failed with the identical error.
    //
    // Gradle 9 does not need the resolver for this build. The daemon JVM
    // criteria in gradle/gradle-daemon-jvm.properties pin the daemon to Zulu 21
    // and give Gradle a download URL for it, and Gradle's own
    // toolchain provisioning service installs that same JDK for a
    // `jvmToolchain(21)` request — verified with a cold GRADLE_USER_HOME: the
    // JDK was provisioned and the build compiled without any plugin
    // (ADR 2026-12-17-the-build-needs-one-jdk-not-a-portal-plugin).
    //
    // Every module in this build therefore asks for 21, and no build step
    // needs a JDK that only the portal could have provisioned.
    // Settings-level Kover.
    //
    // The version lives in gradle.properties (`koverVersion`) and reaches the
    // build through `pluginManagement.plugins` above — nowhere else. Kover is
    // not a dependency of the application — it is a dependency of the TESTING
    // stage: it measures coverage of the app's classes, and the app never
    // depends on it. The version catalog is the catalogue of what the app
    // ships and consumes, so a tool that only the build uses does not belong
    // in it.
    //
    // Before this, the version was in BOTH places: the catalog said 0.9.11 and
    // the settings script said 0.9.11. That is two sources of truth about one
    // number, and the worse half of it: a Dependabot bump of the catalog entry
    // did NOT change the version this build applied — the bump was a no-op, and
    // a Python gate existed only to tell the two apart.
    //
    // What Dependabot does NOT cover any more: it parses nothing out of
    // `gradle.properties`, so a version that lives only there stops being
    // proposed for a bump. Kover's bump is a change of that file now — and CI's
    // `Toolchain build` lane compiles the project against it either way.
    //
    // The `.aggregation` id is the settings-level variant: the plain id resolves to the
    // project plugin, which Gradle refuses to apply to a Settings object.
    id("org.jetbrains.kotlinx.kover.aggregation")
}

// Coverage is measured across every test JVM in the build, not per project.
//
// The reason is a measured one: `desktopApp` has 27 Compose flow tests that render the
// real shared screens, and every one of them was invisible to the number. Per-project
// Kover instruments only that project's own classes, so `:desktopApp:koverXmlReport`
// reported 3 classes / 220 instructions / 0 covered while those tests were executing
// ~80k instructions of shared UI. A settings-level report aggregates them, which makes
// "0% on this package" mean "no test touches it" instead of "no test in this project
// touches it".
//
// The plugin registers `koverXmlReport` / `koverHtmlReport` / `koverVerify` on the root
// project, writing to `build/reports/kover/report.xml`. Its settings-level `reports { }`
// block only takes filters and verification rules — there is no `total { }` there, and
// asking for one fails script compilation with "Unresolved reference".
//
// `enableCoverage()` is what attaches the Kover agent to every `Test` task, and
// it is a property of the CONFIGURATION, not of the task graph. Measured
// 2026-10-23: an invocation that names no coverage task at all
// (`./gw :shared:jvmTest --tests '…CapabilityFlagTest' --info`) still runs the
// test JVM with `-javaagent:…/build/kover/kover-jvm-agent-0.9.9.jar` on its
// command line, and `--dry-run` lists `:koverAgentSearch`. So a job that drops
// `koverReport` from its invocation moves the REPORT and leaves the COST.
//
// The switch is therefore a Gradle property, so that one job can opt out of
// the instrumentation while another job opts in:
//
//   -Pcoverage.enabled=false   the agent is not attached, and the root coverage
//                              tasks are not registered — so a path that does
//                              not measure coverage cannot name a coverage task
//   -Pcoverage.enabled=true    today's behaviour, and the default
//
// The default is ON, because the measurement is the exception and a property
// that defaulted to OFF would silently stop instrumenting a run that asked for
// nothing: the coverage report step passes `-Pcoverage.enabled=true`
// explicitly, the verify step relies on the default, and the fast surfaces pass
// `false`.
//
// `KoverSettingsExtensionImpl.coverageIsEnabled` is `convention(false)`, and
// nothing in the settings DSL flips it: `KoverSettingsGradlePlugin` reads it
// in `beforeProject` and returns early when false, so the root tasks are
// simply never registered. Confirmed against the 0.9.9 sources, not inferred.
//
// The `includedClasses` filter is the same one the per-project blocks used, and for the
// same reason (ADR 2026-09-25-test-jvm-heap-default): the IntelliJ coverage runtime
// keeps one ClassData entry per loaded class, and the model-client classpath alone contributes
// 3000+ of them.
//
// ── The switch itself ─────────────────────────────────────────────────────────
val coverageProperty =
    providers
        .gradleProperty("coverage.enabled")
        .getOrElse("true")
        .trim()
        .lowercase()
require(coverageProperty == "true" || coverageProperty == "false") {
    "the property 'coverage.enabled' is '$coverageProperty', and it is a boolean — pass " +
        "'-Pcoverage.enabled=true' or '-Pcoverage.enabled=false'. A value nobody reads " +
        "is a value nobody checks."
}
val coverageEnabled = coverageProperty == "true"
// ── The population the run measures ─────────────────────────────────────────
//
// A coverage floor describes a MEASUREMENT, and the measurement depends on the
// population that ran: the fast population exercises fewer classes, so it
// measures less coverage. Two populations therefore need two sets of floors —
// one set that describes a fast run and one that describes a full run.
//
// The population is read from the SAME property the tests use
// (`-Ptest.population`), so there is exactly one source of truth. A separate
// `-Pcoverage.profile` could disagree with the population the tests ran, and
// then the floor would be checked against a run that never happened.
//
// The name is turned into the tag list by `config/test-populations.properties`
// — the same file the root build script reads to hand the modules their tag
// list. The floor therefore cannot disagree with the selection: both read one
// definition.
//
// A population that selects `slow` is the full one. An absent population means
// the default run, which excludes `slow` and therefore measures the fast
// population.
//
// ── Reading the file ─────────────────────────────────────────────────────────
//
// The file carries TWO kinds of line, and the separators are the contract:
//
//     fast=fast             a POPULATION: the name, and the tags it selects
//     fast.includes-slow: false   a PROPERTY of a population
//
// Java's Properties parser reads BOTH `=` and `:` as the key/value separator,
// so a plain `load()` cannot tell the two apart: `stringPropertyNames()` would
// answer with four names where the file declares two populations, and
// `getProperty("fast.includes-slow")` would hand a build the string "false" as
// if it were a tag list — a population that selects a tag named "false", and
// therefore no tests at all.
//
// So the populations are read the way the Python reader reads them (see
// `scripts/src/workflow_gradle.py`): a line is a population when it carries an
// `=`, and the `:`-separated properties are not populations at all. The
// properties are read by the shell and by the gate, never by the build.
val testPopulations: Map<String, String> =
    rootDir
        .resolve("config/test-populations.properties")
        .readLines()
        .map { it.trim() }
        .filter { it.isNotEmpty() && !it.startsWith("#") && it.contains('=') }
        .associate { line ->
            val name = line.substringBefore('=').trim()
            val tags = line.substringAfter('=').trim()
            require(name.isNotEmpty() && tags.isNotEmpty()) {
                "config/test-populations.properties: a population without tags: $line"
            }
            name to tags
        }
require(testPopulations.isNotEmpty()) {
    "config/test-populations.properties: no populations are declared"
}
// The root build script needs the same mapping, and it must not read the file
// a second time: two readers of one file are two answers to "which
// populations exist". The channel is the one this repository already uses
// between a settings script and a module's build script (see the detekt
// coverage floor below).
gradle.extra["test.populations"] = testPopulations
val testPopulation = providers.gradleProperty("test.population").getOrElse("")
val testTags = providers.gradleProperty("test.tags").getOrElse("")
val selectedTags =
    when {
        testPopulation.isNotEmpty() -> {
            val declared = testPopulations[testPopulation]
            require(declared != null) {
                "unknown test population '$testPopulation' — the known ones are: " +
                    testPopulations.keys.sorted().joinToString(", ") +
                    " (config/test-populations.properties)"
            }
            declared
        }

        else -> {
            testTags
        }
    }.split(",").map { it.trim() }.filter { it.isNotEmpty() }
val measuredFullPopulation = selectedTags.any { it == "slow" }

// Floors rounded down from measured values, one set per population.
//
// Named constants, not bare literals, because the minimum acceptable floor is policy and the
// measured value is a fact — mixing them in one number means raising the floor looks
// like a measurement and lowering it looks like a rounding. The `require` block is the
// same contract as DETEKT_RULE_BRANCH_FLOOR's below: the declaration is the claim, and the
// claim is checked in the file that makes it.
//
// FULL population — the floor this repository carried before the split, measured
// 2026-10-15: 27.6 instruction / 20.7 branch / 27.4 line.
//
// That measurement was not a full-population measurement, and the file says so
// rather than leaving the number to be read as one: the 2026-10-15 figures are
// almost exactly what the FAST population measured on 2026-10-22
// (27.73 / 23.23 / 31.26), while a real full run (2026-10-22,
// `-Ptest.tags=fast,slow`) measured 55.88 / 40.44 / 57.23 — roughly twice as
// much.
//
// So the full population's floor is the FAST population's, and the ordering is
// deliberate: the WIDER population's floor shall not be below the narrower
// one's. A floor taken from a wider run is unreachable by a narrower one, and
// the two floors are compared by whoever reads them — a reader who sees the
// full population held to LESS than the fast one concludes that the full
// population is held to a weaker standard, which is the opposite of what a
// wider population means.
//
// Raising the floor to the FULL measurement (55.88 / 40.44 / 57.23) is a
// POLICY decision, not a measurement: the floor is the minimum acceptable
// coverage, and the nightly would then fail on a fraction of a percentage
// point of drift. This change makes the floor real — before it, the rule was
// never evaluated at all (see the ADR of 2026-10-22) — and a conservative
// floor that is enforced beats a strict one that is a promise. The question
// of tightening it is recorded in that ADR as an open decision.
val FULL_INSTRUCTION_COVERAGE_FLOOR = 27
val FULL_BRANCH_COVERAGE_FLOOR = 23
val FULL_LINE_COVERAGE_FLOOR = 31

// FAST population — the floors were recorded from the 2026-10-22 measurement
// (27.73 instruction / 23.23 branch / 31.26 line) and re-measured on 2026-10-23
// on this branch: 28.78 / 23.92 / 32.06, over 4735 classes and 579,002
// instructions. The floors stay where they were — a floor is a floor and not a
// target, and the re-measurement clears it with margin.
//
// The FAST measurement is a real aggregate and not a partial one: the report
// holds 4735 classes over 579,002 instructions — MORE classes than the full run of
// 2026-10-22 held (4642 over 565,144), because the tree grew in between. A
// report that had measured a fraction of the codebase would have shown a
// fraction of the classes; that check is what makes this number usable as a
// floor.
//
// The denominator is the report's own ROOT counters. The number published
// before (2.82M instructions) was the sum of every INSTRUCTION counter in the
// XML — the method, class, source-file, package and root levels together — so
// it was five times the report's denominator. The percentages were unaffected
// (the ratio is the same at every level), which is why the wrong denominator
// survived the measurement it was read from.
val FAST_INSTRUCTION_COVERAGE_FLOOR = 27
val FAST_BRANCH_COVERAGE_FLOOR = 23
val FAST_LINE_COVERAGE_FLOOR = 31

require(FULL_INSTRUCTION_COVERAGE_FLOOR >= 27) {
    "app instruction coverage floor must not drop below 27% — measured 27.6% on 2026-10-15"
}
require(FULL_BRANCH_COVERAGE_FLOOR >= 23) {
    "app branch coverage floor must not drop below 23% — measured 23.23% on 2026-10-22"
}
require(FULL_LINE_COVERAGE_FLOOR >= 31) {
    "app line coverage floor must not drop below 31% — measured 31.26% on 2026-10-22"
}
require(FAST_INSTRUCTION_COVERAGE_FLOOR >= 27) {
    "app fast-population instruction coverage floor must not drop below 27% — " +
        "measured 27.73% on 2026-10-22"
}
require(FAST_BRANCH_COVERAGE_FLOOR >= 23) {
    "app fast-population branch coverage floor must not drop below 23% — " +
        "measured 23.23% on 2026-10-22"
}
require(FAST_LINE_COVERAGE_FLOOR >= 31) {
    "app fast-population line coverage floor must not drop below 31% — " +
        "measured 31.26% on 2026-10-22"
}

// The detekt-rules branch-coverage floor.
//
// Branch coverage inside the custom detekt rules, not "is the rule wired up":
// the two rules found to be no-ops on 2026-10-05 both had full file coverage
// in the sense that mattered and zero behavioural coverage. 60 %, set below the
// 65.1 % (627/963 branches) measured 2026-10-10 and re-measured at 65.6 %
// (725/1105) on 2026-10-15. A floor, not a target — raise it in the same
// commit that raises coverage, and never lower it without recording why here;
// below 60 also means editing `KOVER_MIN_FLOOR` in
// scripts/check-coverage-floor-declaration.py, which is deliberate friction
// rather than an oversight.
//
// It moved here from detekt-rules/build.gradle.kts on 2026-10-23. Every
// coverage floor of this repository is declared in this file, so the policy has
// one home; the module used to be a second home for one number, and the gate
// that checks the declaration had to carry an exception for it. The module
// still binds the floor — Kover reads the rule there — but it no longer
// declares it.
//
// The gap is a list, not a percentage. `just tkr`'s branch section printed this on
// 2026-10-15 — 65.6% (725/1105), worst ten by missed branch:
// NoEmptyOnClickLambdaRule (31), NoPopupWithoutResourceIdMapping (29),
// PassThroughUseCaseRule (22), NoSwallowedCancellation (20),
// NoUnwiredReporterInBindingPolicy (17), NoRealDelayInTestRule (16),
// IntentMethodNameRule (16), NoOpUpdateStateRule (16), NoCoroutineLaunchInInit (16),
// ProhibitUserIdInObserveRule (15) — 34 of 60 rule classes had at least one missed
// branch, so the head of the list is where the next test goes, not where it ends.
val DETEKT_RULE_BRANCH_FLOOR = 60

// The floor's minimum lives HERE, and the gate that checks the declaration holds
// every module-bound floor to the same number from its own side:
// scripts/check-coverage-floor-declaration.py declares `KOVER_MIN_FLOOR = 60` and
// reads the `require(...)` thresholds of this file. The two are deliberately
// separate numbers in separate places — a gate that read the minimum back out
// of the file it judges would only see what that file says, and lowering both
// together would look like a policy that had been lowered on purpose.
// ADR 2026-10-15-kover-floor-lives-in-the-build-file records why the floor
// itself came here.
//
// The assertion is deliberately the *minimum acceptable*, not a restatement: raising the
// floor needs no edit here, while lowering it past this line is the "a floor that cannot
// fail" defect and has to be a deliberate, visible change to this line.
//
// `require` rather than a comment because a comment is what the Python regex was reading
// by proxy. Here it runs on every configuration, including in CI, and a mistake is a
// configuration failure instead of a passing gate.
require(DETEKT_RULE_BRANCH_FLOOR >= 60) {
    "detekt-rules branch coverage floor must not drop below 60% — a lower floor lets " +
        "koverVerify pass on a suite that stopped exercising the rules, which is the " +
        "defect this constant exists to prevent. Measured 65.6% on 2026-10-15."
}

// The module binds the floor instead of declaring it, because that is where Kover
// reads the rule. A settings script cannot be imported by a build script, so the
// value travels through `gradle.extra` — the extra properties of the Gradle object
// are the one channel a settings script and a module's build script share. The
// module reads it back under this key and fails configuration with a message that
// says what to declare, if it is ever missing.
gradle.extra["kover.detektRulesBranchCoverageFloor"] = DETEKT_RULE_BRANCH_FLOOR

// The floors that apply to THIS run.
val appInstructionCoverageFloor =
    if (measuredFullPopulation) FULL_INSTRUCTION_COVERAGE_FLOOR else FAST_INSTRUCTION_COVERAGE_FLOOR
val appBranchCoverageFloor =
    if (measuredFullPopulation) FULL_BRANCH_COVERAGE_FLOOR else FAST_BRANCH_COVERAGE_FLOOR
val appLineCoverageFloor =
    if (measuredFullPopulation) FULL_LINE_COVERAGE_FLOOR else FAST_LINE_COVERAGE_FLOOR

kover {
    // The switch, not a constant: the pull-request path runs the suite
    // without the agent, and the coverage job runs it with one. With the agent
    // off, the root `koverReport` / `koverHtmlReport` / `koverVerify` tasks are
    // not registered — which is the point: a path that does not measure
    // coverage cannot name a coverage task.
    if (coverageEnabled) {
        enableCoverage()
    }
    // Build tooling, not application code. `detekt-rules` is the custom-rule
    // module; its rules are exercised by 56 tests, which CI runs via
    // `:detekt-rules:test` (ci.yml) and `check.sh`. Including the module would
    // put custom-detekt classes into the app coverage denominator — a different
    // question from the one the floor asks — and would make the aggregated
    // report depend on a suite that is not currently maintained.
    // `:adr-cli` is the ADR toolchain's command line — build tooling, like
    // `:detekt-rules` above. Its classes are not in the app's coverage
    // denominator today (it is not built during the coverage job, so there is
    // nothing to instrument), and this line says so instead of leaving it to
    // that accident: the day `:adr-cli` becomes a dependency of the app, its
    // classes would otherwise enter the denominator with no test task behind
    // them, and the report would score them 0%.
    //
    // `scripts/check-coverage-task-list.py` is what keeps the two lists
    // honest against each other: every project with tests is either measured
    // by the report or excluded from its scope.
    //
    // `:tools:unwritten-properties` is the third tooling module: it is a
    // repository tool (it checks that properties are written down), it
    // applies the plain kotlin("jvm") plugin — so it has no detekt task — and
    // nothing in the app depends on it. Its tests are build tooling, not
    // application behaviour, and they run in CI (the module was judged by
    // nobody until 2026-10-23).
    // `:import-cli` is the backup CLI — a command line, like `:adr-cli` above.
    // The desktop baseline (#2975) restores the synthetic archive it generates,
    // so the coverage job builds the module now, and its classes
    // (`com.singularity.todo.importer.*`) would enter the app's coverage
    // denominator with no test task of theirs behind them: the report would
    // score the CLI 0% while the reader assumes the app is measured. The CLI
    // is tooling, not application code, so it is excluded from the scope —
    // and its own suite still runs (`scripts/changed-modules.py` maps the
    // module to `:import-cli:test`).
    skipProjects(
        // The sync protocol's Protobuf modules, #3755 #3756 #3757. The
        // contract, the ingress service and the PostgreSQL proof are the
        // TRANSPORT, not the application: the report of the app must not score
        // a measurement of the wire the app happens to speak.
        //
        // They are FIRST in this list on purpose. The gate that reads this
        // list reads the text of the call, and it stops at the first closing
        // bracket - and the comments below contain one. An entry written
        // after such a comment is an entry the gate cannot see, and an entry
        // the gate cannot see is an exclusion that does not happen.
        ":sync-proto",
        ":sync-ingress",
        ":sync-integration",
        ":detekt-rules",
        ":adr-cli",
        ":tools:unwritten-properties",
        ":import-cli",
        // The integration suite: it holds no production code, only tests that
        // apply the migrations to a real PostgreSQL. Its classes would enter
        // the coverage denominator as uncovered application code, and the
        // floors are about the application.
        ":integration-tests",
        // The test fixtures of `:shared` (#2686). A double is not application code,
        // and the report would score it 0% while the reader assumes the app is
        // measured. The fixtures are exercised by the tests of the modules that use
        // them, not by a suite of their own.
        ":shared-test-fixtures",
        // The Protobuf toolchain spike (#3753). The module holds a schema and the
        // code a generator writes from it — neither is application code, and the
        // coverage report of the app must not score a measurement of the
        // generator's output.
        ":spike:protobuf",
    )
    instrumentation {
        includedClasses.add("com.singularity.todo.*")
    }

    // ── The app coverage floors ─────────────────────────────────────────────
    //
    // These live HERE, in the aggregation plugin's own `reports { verify { } }`,
    // and not in the root build script. The reason is not a preference: the
    // root project has no Kover extension of its own to configure. The
    // aggregation plugin registers `:koverXmlReport`, `:koverHtmlReport` and
    // `:koverVerify` on the root and reads ITS OWN settings-level rules —
    // a `plugins.withId("org.jetbrains.kotlinx.kover") { configure { … } }`
    // block in the root build script never runs at all (probed: the block's
    // `println` never appeared), so the floors it declared were never
    // evaluated. The rule lives where the plugin reads it.
    //
    // A floor belongs to a NAMED POPULATION, not to the project. A run that
    // selected fewer classes measures less coverage, so one floor cannot
    // describe both a fast run and a full run: it is either trivially
    // satisfied by the fast one or unreachable by it.
    //
    // The population is read from the SAME property the tests use
    // (`-Ptest.tags`), so there is exactly one source of truth. A separate
    // `-Pcoverage.profile` could disagree with `-Ptest.tags`, and then the
    // floor would be checked against a run that never happened.
    //
    // Each floor is written down only from a measurement of ITS OWN
    // population, and the comparison stays one-sided: a fuller population
    // passing a narrower population's floor is legitimate, not a defect.
    reports {
        verify {
            rule("app instruction coverage") {
                filters { includedClasses.add("com.singularity.todo.*") }
                bound {
                    minValue.set(appInstructionCoverageFloor)
                    coverageUnits.set(CoverageUnit.INSTRUCTION)
                }
            }
            rule("app branch coverage") {
                filters { includedClasses.add("com.singularity.todo.*") }
                bound {
                    minValue.set(appBranchCoverageFloor)
                    coverageUnits.set(CoverageUnit.BRANCH)
                }
            }
            rule("app line coverage") {
                filters { includedClasses.add("com.singularity.todo.*") }
                bound {
                    minValue.set(appLineCoverageFloor)
                    coverageUnits.set(CoverageUnit.LINE)
                }
            }
        }
    }
}

include(":androidApp")
include(":desktopApp")
include(":shared")
// The test fixtures of `:shared` — the doubles more than one test module needs
// (#2686). A module and not a source set of `:shared`: the Kotlin Multiplatform
// plugin does not publish a consumable test-fixtures variant out of an Android
// Multiplatform library, so a cross-project consumer resolves the production
// variant and never sees the fixture. See `shared-test-fixtures/build.gradle.kts`.
include(":shared-test-fixtures")
// The reusable MVI runtime (#3270). `:shared` depends on it; it depends on nothing of the
// application's — no Compose, Koin, Room, Navigation or app error types.
include(":mvi")
// The consumer proof for `:mvi` (#3271): a module that depends on `:mvi` and on
// nothing of the application's. It is the evidence that the runtime is reusable
// outside `:shared` — a module that only compiles inside this application is not.
include(":mvi-consumer")
// The ADR toolchain's dependency chain, innermost first. `:adr-cli` depends on
// `:adr-core` and never on `:shared` — that edge is what made a markdown lister ship
// Compose, Room, SQLite and the model client (#522 follow-up). See ADR
// 2026-10-11-adr-storage-outlives-the-application.
include(":core-base")
include(":core-domain")
include(":core-database")
include(":adr-core")
include(":mcp-server")
include(":adr-cli")
include(":import-cli")
include(":detekt-rules")
// The migrations, applied to a real PostgreSQL. A module of its own: it needs
// Docker, it needs the Supabase CLI, and it holds no application code — so it
// is neither in the application's coverage nor in its lint population.
include(":integration-tests")
// A KSP processor, its own module: a detekt rule is handed one file at a
// time and this question spans files. Not yet applied to :shared.
include(":tools:unwritten-properties")
// The Protobuf toolchain spike (#3753): a module that takes a tiny schema,
// generates Kotlin from it with Square Wire and compiles the result for the two
// targets the product ships. The decision it backs is written down in
// `docs/architecture/protobuf-spike.md`.
include(":spike:protobuf")
// The Protobuf contract of the sync protocol (#3755): the Kotlin the
// generator writes from `proto/sync/v1/sync.proto`, and the mapping between
// the contract's value type and JSON. A leaf of the build graph — it depends
// on the Wire runtime and on JSON, and on nothing of the application's.
//
// NOT `:sync-contract`: that name is the one ADR
// `2026-12-18-the-sync-core-is-two-modules` reserves for the reusable
// protocol contract of the sync engine, and two modules answering to one name
// is a name that answers to neither.
include(":sync-proto")

// The binary sync ingress (#3756, #3757): the server that decodes the
// Protobuf contract and calls the SAME Postgres functions the JSON
// transport calls. A JVM module and not a part of `:shared`, because it is
// a service and not a library of the application - but it depends on
// `:shared`, because the arguments it sends have to be built by the same
// builder the JSON transport uses.
include(":sync-ingress")

// The PostgreSQL proof for the Protobuf transport (#3757): the one place
// where the two transports are measured against a real database with this
// repository's sync schema applied. Its suite is a task of its own and is
// NOT wired into `check` - it needs a database, and a suite that silently
// skips where it has no database is a suite nobody reads.
include(":sync-integration")

// The source-available `pro` catalogue (FSL-1.1-ALv2, see LICENSE.pro).
//
// Conditional on purpose, and this is the single most important line in the file for the
// open-core model. The project's rule is that **the public repository builds and passes
// every gate without `pro/`** — and an unconditional include would make the free
// configuration unbuildable, which would make the claim true only on paper. It also
// means a fresh clone resolves no proprietary artefact, so the Apache-2.0 build needs no
// credentials and no private repository.
//
// The price is that the code in `pro/` compiles only when this include is active, so CI
// has to run both configurations. `scripts/check-pro-licence-boundary.py` is what keeps
// that honest: it proves the free configuration really is free, which is otherwise a
// claim nothing would notice being false.
val withPro: Boolean =
    providers
        .gradleProperty("withPro")
        .orElse("false")
        .map { it.toBoolean() }
        .get()
if (withPro) {
    include(":pro")
}

// The FIXTURES of the source roots collector.
//
// The collector decides what production code is by reading the source model
// of the build. A collector that only ever runs against THIS build proves
// little: the Android variants, the flavor source sets, the custom Kotlin
// compilations - each of them is a case the build happens to have, and a
// change in the collector that broke one of them would stay unnoticed until
// a real build had that shape.
//
// So the build has modules that ARE those cases: an Android module with
// flavors and build types, a multiplatform module with custom compilations,
// and a JVM module with Java and Kotlin sources. They are behind a flag, so
// the free configuration - the one every gate runs - does not carry them.
//
//   -PsourceRootsFixtures=true      the fixtures, and the model of the build
//   -PsourceRootsFixtures=metadata  the fixtures PLUS a source set that only
//                                    the metadata target compiles. The build
//                                    with that module in it is a build that
//                                    is supposed to FAIL: the metadata target
//                                    must not classify a source set by itself.
//   -PsourceRootsFixtures=ambiguous the fixtures PLUS a module whose source
//                                    sets are classified as production AND
//                                    as test code. That build is supposed to
//                                    FAIL as well: an ambiguous source set
//                                    must not be resolved silently.
//   -PsourceRootsFixtures=javasonly  the fixtures PLUS a module with a Java
//                                    source set the Kotlin model does not
//                                    have. That build is supposed to FAIL as
//                                    well: a source set that holds sources and
//                                    that the model does not name is a hole in
//                                    the inventory, and a hole must not be
//                                    silent.
val sourceRootsFixtures: String =
    providers
        .gradleProperty("sourceRootsFixtures")
        .orElse("")
        .get()
if (sourceRootsFixtures.isNotEmpty()) {
    include(":scripts:source-roots-fixtures:android")
    include(":scripts:source-roots-fixtures:kmp")
    include(":scripts:source-roots-fixtures:jvm")
    if (sourceRootsFixtures == "metadata") {
        include(":scripts:source-roots-fixtures:orphan")
    }
    if (sourceRootsFixtures == "ambiguous") {
        include(":scripts:source-roots-fixtures:ambiguous")
    }
    if (sourceRootsFixtures == "javasonly") {
        include(":scripts:source-roots-fixtures:javasonly")
    }
}

// The FIXTURES of the typed detekt wiring.
//
// The wiring reads the Kotlin model of a module and finds the detekt task of
// every compilation — and the three shapes it has to work on are three
// different answers: a plain JVM module, a multiplatform one (whose tasks
// carry the target in their name, and whose source sets belong to more than
// one compilation), and an Android application (whose tasks are named after
// the variant, and whose sources do not come from the Kotlin model at all).
//
// This build has all three, so a wiring that breaks on one of them breaks
// HERE. What it does not have is a target the detekt plugin analyses no such
// task for — a native one — and the build with it in it is a build that is
// supposed to FAIL, and to fail by name.
//
//   -PdetektTypedFixtures=true     the three shapes
//   -PdetektTypedFixtures=native   the three shapes AND the native target
val detektTypedFixtures: String =
    providers
        .gradleProperty("detektTypedFixtures")
        .orElse("")
        .get()
if (detektTypedFixtures.isNotEmpty()) {
    include(":scripts:detekt-typed-fixtures:jvm")
    include(":scripts:detekt-typed-fixtures:kmp")
    include(":scripts:detekt-typed-fixtures:android")
    if (detektTypedFixtures == "native") {
        include(":scripts:detekt-typed-fixtures:native")
    }
}
