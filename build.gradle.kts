import com.android.build.api.dsl.ApplicationExtension
import com.android.build.api.dsl.LibraryExtension
import com.android.build.api.variant.AndroidComponentsExtension
import dev.detekt.gradle.Detekt
import dev.detekt.gradle.DetektCreateBaselineTask
import dev.detekt.gradle.extensions.DetektExtension
import groovy.json.JsonOutput
import org.gradle.api.Transformer
import org.gradle.api.file.Directory
import org.gradle.api.file.FileSystemLocation
import org.gradle.api.internal.tasks.testing.filter.DefaultTestFilter
import org.gradle.api.plugins.JavaPluginExtension
import org.gradle.api.services.BuildService
import org.gradle.api.services.BuildServiceParameters
import org.gradle.api.specs.Spec
import org.gradle.api.tasks.Delete
import org.gradle.api.tasks.testing.junitplatform.JUnitPlatformOptions
import org.gradle.api.tasks.testing.logging.TestExceptionFormat
import org.gradle.build.event.BuildEventsListenerRegistry
import org.gradle.tooling.events.FinishEvent
import org.gradle.tooling.events.OperationCompletionListener
import org.gradle.tooling.events.task.TaskFinishEvent
import org.gradle.tooling.events.task.TaskSkippedResult
import org.gradle.tooling.events.task.TaskSuccessResult
import org.jetbrains.kotlin.gradle.dsl.KotlinAndroidExtension
import org.jetbrains.kotlin.gradle.dsl.KotlinMultiplatformExtension
import org.jetbrains.kotlin.gradle.dsl.KotlinProjectExtension
import org.jetbrains.kotlin.gradle.dsl.KotlinSingleTargetExtension
import org.jetbrains.kotlin.gradle.plugin.KotlinCompilation
import org.jetbrains.kotlin.gradle.plugin.KotlinPlatformType
import org.jetbrains.kotlin.gradle.plugin.KotlinSourceSetContainer
import org.jetbrains.kotlin.gradle.plugin.KotlinTarget
import org.jlleitschuh.gradle.ktlint.KtlintExtension
import org.jlleitschuh.gradle.ktlint.tasks.BaseKtLintCheckTask
import org.jlleitschuh.gradle.ktlint.tasks.GenerateReportsTask
import org.jlleitschuh.gradle.ktlint.tasks.KtLintFormatTask
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.HexFormat
import javax.inject.Inject

plugins {
    // this is necessary to avoid the plugins to be loaded multiple times
    // in each subproject's classloader
    id("com.android.application") apply false
    id("com.android.kotlin.multiplatform.library") apply false
    alias(libs.plugins.composeMultiplatform) apply false
    alias(libs.plugins.composeCompiler) apply false
    alias(libs.plugins.kotlinJvm) apply false
    alias(libs.plugins.kotlinMultiplatform) apply false
    id("com.google.devtools.ksp") apply false
    alias(libs.plugins.detekt) apply false
    alias(libs.plugins.ktlint) apply false
    // koinCompiler — the version is the DEFAULT of this id (settings.gradle.kts reads it
    // from gradle.properties), so the id alone is enough here.
    id("io.insert-koin.compiler.plugin") apply false
    // Kover is NOT listed here: it arrives on the classpath from the settings-level
    // `org.jetbrains.kotlinx.kover.aggregation` plugin (settings.gradle.kts) and is
    // applied to every project from there. Its version is kept in gradle.properties.
    // The project-level `kover { reports { total { ... } } }` API (needed for verify rules)
    // is available here because `kover.aggregation` auto-applies `org.jetbrains.kotlinx.kover`
    // to every project INCLUDING the root via beforeProject — so the plugin is already
    // on the classpath and the ID resolves; Gradle deduplicates it silently.
}

// The version catalog is the single source of truth for the versions below.
//
// They used to live in gradle.properties as well, which meant two places to bump
// and a dependabot PR that touched only the catalog left the build red on a
// version mismatch. `libs.versions.kotlin` does not resolve — the
// `kotlin-serialization` version key generates a nested accessor that shadows it —
// so the catalog is read through VersionCatalogsExtension, which accessor
// generation does not touch.
val versionCatalog = extensions.getByType<VersionCatalogsExtension>().named("libs")

// The catalog is the single source of truth, so a missing entry is a broken
// build, not something to paper over: `get()` would fail with a bare
// "No value present" and no hint about which key is missing.
fun versionOf(key: String): String =
    versionCatalog
        .findVersion(key)
        .orElseThrow { GradleException("the version catalog has no `$key` version") }
        .requiredVersion

val kotlinVersion: String = versionOf("kotlin")
val serializationVersion: String = versionOf("kotlin-serialization")
val collectionsImmutableVersion: String = versionOf("kotlinxCollectionsImmutable")

allprojects {
    configurations.matching { !it.name.startsWith("ktlint") }.all {
        resolutionStrategy.eachDependency {
            if (requested.group == "org.jetbrains.kotlin") {
                useVersion(kotlinVersion)
            }
            if (requested.group == "org.jetbrains.kotlinx") {
                if (requested.name == "kotlinx-serialization-json" ||
                    requested.name == "kotlinx-serialization-core" ||
                    requested.name == "kotlinx-serialization-bom"
                ) {
                    useVersion(serializationVersion)
                }
                if (requested.name == "kotlinx-collections-immutable") {
                    useVersion(collectionsImmutableVersion)
                }
            }
        }
    }
}

// The old CLI checked Git's tracked and non-ignored untracked Kotlin files, including
// fixtures, standalone builds and conditional modules. The plugin's default source-set
// tasks omit some of these and can visit generated or overlapping sources. Give each
// project one disjoint file collection using the plugin's check/format task API.
val lintRoot = layout.projectDirectory.asFile
val lintProjectDirs = allprojects.map { it.projectDir }.sortedByDescending { it.path.length }
val lintPaths =
    providers
        .exec {
            workingDir(lintRoot)
            commandLine("git", "ls-files", "-z", "--cached", "--others", "--exclude-standard", "--", "*.kt", "*.kts")
        }.standardOutput.asText
        .map { output ->
            val paths = output.split('\u0000').filter { it.isNotEmpty() }.distinct()
            check(paths.isNotEmpty()) { "Git returned no Kotlin files for the repository formatting check" }
            paths
        }
val ktlintVersion =
    providers.fileContents(layout.projectDirectory.file("mise.toml")).asText.map { text ->
        Regex("(?m)^ktlint = \"([^\"]+)\"$").find(text)?.groupValues?.get(1)
            ?: throw GradleException("mise.toml must pin ktlint for the scoped CLI and Gradle")
    }
allprojects {
    pluginManager.apply("org.jlleitschuh.gradle.ktlint")
    extensions.configure<KtlintExtension> {
        version.set(ktlintVersion)
    }
}
// Source-set tasks are registered by Kotlin and Android plugins as those plugins
// configure their model. Replace sources after their registration actions have run.
gradle.projectsEvaluated {
    allprojects {
        // Check the effective baseline after the module has configured the plugin.
        // The standalone CLI has no baseline.
        val baseline = extensions.getByType<KtlintExtension>().baseline
        require(!baseline.get().asFile.exists()) { "ktlint baselines are not part of the repository formatting policy" }
        baseline.disallowChanges()
        val moduleDir = projectDir
        val checkoutRoot = lintRoot
        val projectDirs = lintProjectDirs
        val ownedFiles =
            lintPaths.map { paths ->
                paths.map { checkoutRoot.resolve(it) }.filter { file ->
                    file.isFile && projectDirs.first { file.toPath().startsWith(it.toPath()) } == moduleDir
                }
            }
        tasks.withType<BaseKtLintCheckTask>().forEach { lint ->
            if (lint.name.endsWith("OverKotlinScripts")) {
                lint.setSource(ownedFiles)
                // Ktlint 15.0.1 skips its incremental action when the only change
                // is a removed source, leaving that file's old finding in the report.
                // Membership changes must force a non-incremental run.
                lint.inputs.property(
                    "gitKotlinPaths",
                    ownedFiles.map { files ->
                        files.map { it.relativeTo(checkoutRoot).invariantSeparatorsPath }.sorted()
                    },
                )
                // The plugin's relative source collection contains individual files.
                // Preserve file identity even when two paths have the same name.
                // Absolute path sensitivity also prevents a cache entry created
                // before a worktree move from restoring serialized old paths.
                lint.inputs
                    .files(ownedFiles)
                    .withPropertyName("gitKotlinFileContents")
                    .withPathSensitivity(PathSensitivity.ABSOLUTE)
                if (lint is KtLintFormatTask) {
                    // 15.0.1 also adds paths from its previous-run snapshot to
                    // the format work, even after a source disappears from Git's
                    // selection. The snapshot is plugin local state; clear it
                    // AFTER the up-to-date predicate has consumed it.
                    val snapshot = layout.buildDirectory.file("intermediates/ktLint/${lint.name}-snapshot.bin")
                    lint.doFirst {
                        val file = snapshot.get().asFile
                        check(!file.exists() || file.delete()) { "Cannot clear stale ktlint format snapshot: $file" }
                    }
                }
                // The plugin tracks editorconfigs above the project, but a source
                // below it may have a more specific editorconfig as well.
                lint.inputs
                    .files(
                        ownedFiles.map { files ->
                            files
                                .flatMap { file ->
                                    generateSequence(file.parentFile) { it.parentFile }
                                        .takeWhile { it.toPath().startsWith(checkoutRoot.toPath()) }
                                        .map { it.resolve(".editorconfig") }
                                        .toList()
                                }.distinct()
                                .filter { it.isFile }
                        },
                    ).withPathSensitivity(PathSensitivity.ABSOLUTE)
            } else {
                lint.setSource(emptyList<File>())
            }
            // A cache hit cannot replay the formatter's changes to its input files.
            if (lint is KtLintFormatTask) {
                lint.outputs.doNotCacheIf("ktlint format rewrites its inputs") { true }
            }
        }
        tasks.withType<GenerateReportsTask>().configureEach {
            // The plugin uses the project directory for paths in its reports.
            inputs.property("reportProjectDirectory", moduleDir.absolutePath)
        }
    }
}

// ---------------------------------------------------------------------------
// The test population, and the manifest of every run
// ---------------------------------------------------------------------------
//
// A POPULATION is a name: `-Ptest.population=fast` or `-Ptest.population=full`.
// The tags each name selects live in `config/test-populations.properties` —
// one file, read here, in settings.gradle.kts (which picks the coverage floors
// by population) and by the Python gates (which compare what a job's
// invocations asked for). Before this file existed the selection was the
// literal string "fast,slow", written in the workflow, in settings.gradle.kts
// and in a gate, and nothing said which of them was the definition.
//
// The name is turned into the tag list ONCE, here, and handed to every module
// as the `test.tags` property the modules already read. A module's build script
// does not know about populations: it reads a tag list, and this block is what
// puts the list there.
//
// The mapping itself is read by `settings.gradle.kts` and handed over through
// `gradle.extra` — the channel this repository already uses between a settings
// script and a module's build script (see the detekt coverage floor in
// `detekt-rules/build.gradle.kts`). Two readers of one file are two answers to
// "which populations exist", and they were: the settings script read the file
// with Java's Properties parser, which reads the `:` separator as well as the
// `=`, so it saw each population's PROPERTIES as populations of their own.
//
// `-Ptest.tags` still works and still wins: it is the raw knob, for a local
// run that wants a selection no population names. What does NOT work is
// passing both — two spellings of one selection is how they drift apart.
// Bind the JVM path and its content fingerprint in one declaration. A raw
// checkout-external system property is rejected by verifyTestExternalInputs.
private fun Test.bindExternalTestPath(
    property: String,
    value: String,
    content: FileCollection,
) {
    systemProperty(property, value)
    inputs.files(content).withPropertyName("externalTestPath.$property").withPathSensitivity(PathSensitivity.RELATIVE)
    extra["externalTestPath.$property"] = value
}

fun Test.externalTestPath(
    property: String,
    locations: List<File>,
) = bindExternalTestPath(
    property,
    locations.joinToString(File.pathSeparator) {
        it.absolutePath
    },
    project.files(locations),
)

fun Test.externalTestPath(
    property: String,
    location: File,
) = externalTestPath(property, listOf(location))

// Classpath order determines which duplicate class or resource the JVM loads.
fun Test.externalTestClasspath(
    property: String,
    collection: FileCollection,
) = bindExternalTestPath(property, collection.asPath, collection)

// For a filtered scan, expose the tree's own base directory to the JVM and
// fingerprint the very same tree. The caller cannot supply an unrelated root.
fun Test.externalTestTree(
    property: String,
    tree: ConfigurableFileTree,
) = bindExternalTestPath(property, tree.dir.absolutePath, tree)

project(":shared") {
    val checkout = rootProject.projectDir
    tasks.withType<Test>().matching { it.name in setOf("jvmTest", "archTest") }.configureEach {
        externalTestPath("mvi.root", checkout.resolve("mvi/src/commonMain/kotlin"))
        externalTestPath("coreDomain.root", checkout.resolve("core-domain/src/commonMain/kotlin"))
        externalTestPath("coreDatabase.root", checkout.resolve("core-database/src/commonMain/kotlin"))
        externalTestPath("searchQueryGrammar.spec", checkout.resolve("docs/specs/search-query-grammar.md"))
        externalTestPath("backupDoc", checkout.resolve("docs/architecture/backup.md"))
        externalTestPath(
            "backupBucketPolicy.migration",
            checkout.resolve("infra/supabase/migrations/2026-10-24-backup_storage_bucket.sql"),
        )
        // JvmReminderSchedulerLauncherPathTest is in the regular JVM suite.
        externalTestPath("desktopApp.buildScript", checkout.resolve("desktopApp/build.gradle.kts"))
        if (name == "archTest") {
            externalTestPath("adrCoreCommonMain.root", checkout.resolve("adr-core/src/commonMain/kotlin"))
            externalTestPath("desktopAppJvmTest.root", checkout.resolve("desktopApp/src/jvmTest/kotlin"))
            externalTestPath("maestro.root", checkout.resolve("Maestro"))
            externalTestPath("skills.root", checkout.resolve(".agents/skills"))
            externalTestPath(
                "platformProductionRoots",
                listOf(
                    "shared/src/androidMain/kotlin",
                    "shared/src/jvmMain/kotlin",
                    "shared/src/jvmAndroidMain/kotlin",
                    "desktopApp/src/main/kotlin",
                ).map(checkout::resolve),
            )
            // KoogRemovalGateTest reads Kotlin and Gradle source throughout the
            // repository. Match its scan, excluding generated and hidden trees.
            externalTestTree(
                "repo.root",
                rootProject.fileTree(checkout) {
                    include("**/*.kt", "**/*.gradle.kts", "**/*.gradle", "**/libs.versions.toml")
                    exclude(
                        "**/build/**",
                        "**/build-cache/**",
                        "**/node_modules/**",
                        "**/out/**",
                        "**/target/**",
                        "**/.*/**",
                    )
                },
            )
        }
    }
}

project(":mvi-consumer") {
    val sources = rootProject.file("mvi/src")
    tasks.withType<Test>().configureEach {
        externalTestPath("mvi.consumer.mviSourceRoot", sources)
    }
}

project(":import-cli") {
    tasks.withType<Test>().configureEach {
        val runtime =
            project.extensions
                .getByType<JavaPluginExtension>()
                .sourceSets
                .getByName("test")
                .runtimeClasspath
        // The converter tests launch a separate JVM with the same classpath.
        externalTestClasspath("synthetic.test.classpath", runtime)
    }
}

// Task result metadata belongs to the invocation, including when Gradle
// restores or reuses XML. It must stay outside cacheable Test outputs.
object TestRunEvents {
    interface Parameters : BuildServiceParameters {
        val directory: DirectoryProperty
        val reportDirectories: MapProperty<String, String>
    }

    abstract class Listener :
        BuildService<Parameters>,
        OperationCompletionListener {
        override fun onFinish(event: FinishEvent) {
            if (event !is TaskFinishEvent) return
            val task = event.descriptor.taskPath
            val resultDirectory = parameters.reportDirectories.get()[task] ?: return
            val result = event.result
            val outcome =
                when (result) {
                    is TaskSuccessResult -> {
                        when {
                            result.isFromCache -> "FROM-CACHE"
                            result.isUpToDate -> "UP-TO-DATE"
                            else -> "EXECUTED"
                        }
                    }

                    is TaskSkippedResult -> {
                        if (result.skipMessage == "NO-SOURCE") "NO-SOURCE" else "SKIPPED"
                    }

                    else -> {
                        "FAILED"
                    }
                }
            val file =
                parameters.directory
                    .get()
                    .asFile
                    .resolve(task.removePrefix(":").replace(':', '/') + ".properties")
            file.parentFile.mkdirs()
            val temporary = Files.createTempFile(file.parentFile.toPath(), "outcome-", ".tmp")
            val manifest = File(resultDirectory).resolve("run-manifest.properties")
            val digest =
                if (resultDirectory.isNotEmpty() && manifest.isFile) {
                    HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(manifest.readBytes()))
                } else {
                    ""
                }
            temporary.toFile().writeText(
                "task=$task\noutcome=$outcome\nstartedAt=${result.startTime}\nfinishedAt=${result.endTime}\n" +
                    "resultDirectory=$resultDirectory\nmanifestSha256=$digest\n",
            )
            Files.move(temporary, file.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        }
    }

    class Registration
        @Inject
        constructor(private val events: BuildEventsListenerRegistry) :
        Plugin<Project> {
            override fun apply(project: Project) {
                val listener =
                    project.gradle.sharedServices.registerIfAbsent("testRunEvents", Listener::class.java) {
                        parameters.directory.set(project.layout.buildDirectory.dir("test-run-outcomes"))
                        parameters.reportDirectories.set(emptyMap())
                    }
                events.onTaskCompletion(listener)
            }
        }
}

apply<TestRunEvents.Registration>()
val testRunEvents =
    gradle.sharedServices.registrations
        .named(
            "testRunEvents",
        ).get()
        .parameters as TestRunEvents.Parameters

// All Test tasks use the measured budget, including tasks registered by plugins.
val memoryBudget =
    java.util.Properties().apply {
        load(
            providers
                .fileContents(
                    layout.projectDirectory.file("config/docs/gradle-memory-budget.properties"),
                ).asText
                .get()
                .reader(),
        )
    }
val defaultTestHeap =
    memoryBudget.getProperty("test.heap.default")
        ?: throw GradleException("The memory budget declares no test.heap.default")

subprojects {
    val populations =
        (gradle.extra["test.populations"] as? Map<*, *>)
            ?.entries
            ?.associate { (name, tags) -> name.toString() to tags.toString() }
            ?: emptyMap()
    val population = providers.gradleProperty("test.population").orNull
    val explicitTags = providers.gradleProperty("test.tags").orNull

    if (population != null && explicitTags != null) {
        throw GradleException(
            "-Ptest.population=$population and -Ptest.tags=$explicitTags were both given. " +
                "One selection, one spelling: name a population, or spell the tags.",
        )
    }
    if (population != null) {
        val tags = populations[population]
        if (tags == null) {
            throw GradleException(
                "unknown test population '$population' — the known ones are: " +
                    populations.keys.sorted().joinToString(", ") +
                    " (config/test-populations.properties)",
            )
        }
        // The modules read `project.findProperty("test.tags")`. Handing them the
        // resolved list here is what lets six build scripts stay free of the
        // population vocabulary.
        extra["test.tags"] = tags
    }
    extra["test.population"] = population ?: ""

    val moduleKey = path.removePrefix(":").replace(':', '.')
    val heap = memoryBudget.getProperty("test.heap.module.$moduleKey", defaultTestHeap)
    val forkCeiling = memoryBudget.getProperty("test.forks.module.$moduleKey")?.toInt()
    extra["test.heap"] = heap
    tasks.withType<Test>().configureEach {
        maxHeapSize = heap
        if (forkCeiling != null && (project.path != ":shared" || name == "jvmTest")) {
            maxParallelForks = (Runtime.getRuntime().availableProcessors() / 2).coerceIn(1, forkCeiling)
        }
    }

    // The result manifest describes the report contents. It is restored with
    // the XML; the separate completion listener records the current outcome.
    tasks.withType<Test>().configureEach {
        // Snapshot configuration-time report metadata by value. Mapping the
        // Report output provider directly would attach task-output provenance
        // to the build service parameters and break Configuration Cache.
        val xmlReport = reports.junitXml
        val resultDirectory =
            providers.provider {
                if (xmlReport.required.get()) {
                    xmlReport.outputLocation
                        .get()
                        .asFile.absolutePath
                } else {
                    ""
                }
            }
        testRunEvents.reportDirectories.put(path, resultDirectory)
        val selectedPopulation = (project.findProperty("test.population") as String?) ?: ""
        val selectedTags = (project.findProperty("test.tags") as String?) ?: ""
        inputs.property("runManifestTaskPath", path)
        inputs.property("runManifestPopulation", selectedPopulation)
        inputs.property("runManifestTags", selectedTags)
        doLast {
            if (!reports.junitXml.required.get()) return@doLast
            // Gradle separates --tests patterns from the suite's configured filter.
            // The latter partitions the regular and architecture tasks by design.
            val filters = (filter as DefaultTestFilter).commandLineIncludePatterns
            val tagOptions = options as? JUnitPlatformOptions
            val runDir =
                reports.junitXml.outputLocation
                    .get()
                    .asFile
            runDir.mkdirs()
            val executed = runDir.listFiles()?.count { it.name.startsWith("TEST-") && it.name.endsWith(".xml") } ?: 0
            runDir.resolve("run-manifest.properties").writeText(
                """
                task=$name
                taskPath=$path
                partial=${filters.isNotEmpty()}
                filters=${filters.joinToString(",")}
                configuredFilters=${filter.includePatterns.joinToString(",")}
                configuredExcludes=${filter.excludePatterns.joinToString(",")}
                effectiveIncludeTags=${tagOptions?.includeTags.orEmpty().sorted().joinToString(",")}
                effectiveExcludeTags=${tagOptions?.excludeTags.orEmpty().sorted().joinToString(",")}
                population=$selectedPopulation
                tags=$selectedTags
                executedClasses=$executed
                finishedAt=${System.currentTimeMillis()}
                """.trimIndent() + "\n",
            )
        }
    }
}

// detektChanged — the scoped lint: the same detekt, over the changed files
// ---------------------------------------------------------------------------
// WHY
// ---
// `:shared:detekt` analyses the whole module: three to four minutes, of which
// the file the author just wrote is one part. A mechanical finding — a
// too-complex method, a long method, a missing blank line between `when`
// branches — is a finding about the file that was just written, so the
// whole-module run spends minutes to answer a question about one file.
//
// `detektChanged` is that run, scoped: the same config, the same baseline, the
// same rules, the same plugin classpath. Only the input is the set of changed
// files, so a finding here is the finding CI reports.
//
// WHERE THE FILE LIST COMES FROM
// ------------------------------
// `scripts/lint-changed.py` computes it from git — the merge base with the base
// branch plus the working tree, so a staged-but-uncommitted change counts — and
// hands it over as a Gradle property:
//
//   -PdetektChangedFilesFile=<path>   a file with one repo-relative path per line
//   -PdetektChangedFiles=a,b,c         the paths themselves, comma-separated
//
// Two properties, not one: a single property cannot be both "the path of a
// list" and "the list" without guessing, and the guess would read a Kotlin
// file as a list of paths.
//
// No property, no files, no task: `source` is empty and the task is skipped
// (NO-SOURCE). "Nothing changed here" is not a lint failure.
//
// WHY THE LIST IS READ AT CONFIGURATION TIME
// ------------------------------------------
// A provider would be evaluated at execution time, and the configuration cache
// refuses to serialize a lambda that captures the build script — the reason the
// kover tasks below have no `doLast`. A Gradle property is a plain string:
// there is nothing to serialize, and the caller decides the file list before
// Gradle starts.
//
// WHY `afterEvaluate`
// -------------------
// A module's `detekt { }` block says which directories that module's detekt
// scans, and it runs after the `plugins { }` block. At the moment the plugin is
// attached the extension does not know its source directories yet, and reading
// them then would silently scan the wrong set. `afterEvaluate` runs after the
// whole build script, when the extension is fully configured.
//
// WHY THE ROOT BUILD FILE
// -----------------------
// The detekt plugin's classes are needed to declare the task, and they are on
// the buildscript classpath of the root project (`alias(libs.plugins.detekt)
// apply false` above) but not on the classpath a script plugin applied from a
// module's build file would compile against.
//
// The task type is the same class the module's own detekt task uses: the
// subprojects' buildscript classloaders delegate to the root's, so the plugin's
// own `tasks.withType(Detekt::class.java)` conventions — config, rule set,
// plugin classpath, `buildUponDefaultConfig` — apply to this task too.
val changedFilesFileProperty: String = providers.gradleProperty("detektChangedFilesFile").orNull ?: ""
val changedFilesProperty: String = providers.gradleProperty("detektChangedFiles").orNull ?: ""

val changedPaths: List<String> =
    (
        if (changedFilesFileProperty.isNotEmpty()) {
            project.file(changedFilesFileProperty).readLines()
        } else {
            changedFilesProperty.split(',')
        }
    ).map { it.trim() }
        .filter { it.isNotEmpty() }

// The changed Kotlin files of the repository. The file types are the ones detekt
// includes by default (`*.kt`, `*.kts`); anything else is not a file CI would
// analyse either.
val changedKotlinFiles: List<File> =
    changedPaths
        .map { project.file(it).canonicalFile }
        .filter { it.isFile && (it.name.endsWith(".kt") || it.name.endsWith(".kts")) }

subprojects {
    plugins.withId("dev.detekt") {
        afterEvaluate {
            val extension = extensions.getByType(DetektExtension::class.java)

            // The files of THIS module that THIS module's detekt actually scans:
            // the same source directories the module's own detekt task scans. A
            // file outside them is not analysed by the whole-module run either,
            // so analysing it here would report a finding CI never reports.
            val moduleSourceDirs: List<File> =
                extension.source
                    .filter { it.exists() }
                    .files
                    .map { it.canonicalFile }

            val moduleFiles: List<File> =
                changedKotlinFiles.filter { file ->
                    moduleSourceDirs.any { dir -> file.toPath().startsWith(dir.toPath()) }
                }

            tasks.register<Detekt>("detektChanged") {
                group = "verification"
                description = "Run detekt over the changed Kotlin files of ${project.path} only"
                // Same baseline as the module's own detekt task: a finding the
                // baseline already carries is carried here too, or the scoped run
                // would report debt the whole-module run accepts.
                baseline.convention(extension.baseline)
                // Config, rule set, plugin classpath and `buildUponDefaultConfig`
                // are conventions the detekt plugin sets from the module's own
                // `detekt { }` block — the scoped task inherits them rather than
                // restating them.
                // `setSource`, not `source.setFrom`: the Detekt task overrides
                // `getSource()`, so Kotlin sees a read-only property there.
                setSource(moduleFiles)
            }
        }
    }
}

// detekt with type resolution — the analysis rules, run against a classpath
// ---------------------------------------------------------------------------
// WHY
// ---
// The detekt plugin registers, for every Kotlin compilation of a module, a
// task that runs the analysis WITH that compilation's classpath:
// `detektMainJvm`, `detektTestJvm`, `detektMainAndroid`, `detektHostTestAndroid`,
// and so on. The rules that need a resolved symbol — everything marked
// `dev.detekt.api.RequiresAnalysisApi` in detekt 2 (`UnusedPrivateFunction`,
// `UseOrEmpty`, `NoNameShadowing`, `LongParameterList`, ...) — is SKIPPED
// when the task carries no classpath.
//
// The task this repository gated on — `:module:detekt` — is the plugin's
// PLAIN aggregate: one task over the module's source list, with no classpath
// at all. So the analysis rules never ran here. The light analysis was the
// whole of the detekt verdict, and the rules that need a symbol were dead
// code in the gate.
//
// WHAT THIS BLOCK DOES
// --------------------
// 1. It reads the module's COMPILATIONS from the Kotlin model — the build's
//    own answer to "which source sets does this module compile?" — and finds
//    the type-resolution task of each. A compilation with no task is a source
//    set nobody analyses, and the build fails BY NAME.
// 2. It removes the GENERATED sources from them. The plugin gives a
//    compilation task the source directories of its source sets, and those
//    include the directories KSP and the Compose resource generator write into
//    `build/`. The plain task never saw them — its source list is `src/` — and
//    they are not code a developer wrote.
// 3. It points them at the module's TYPED baseline: a file of its own,
//    because the two runs do not report the same findings. The typed run
//    reports everything the light one does, and the findings of the rules the
//    light one skips. Which task is typed is decided by the task's own
//    CLASSPATH — the property that says the analysis runs with type
//    resolution — and read when the task runs.
// 4. It makes `:module:detekt` depend on them, so the gate entry every script
//    in this repository uses runs the analysis.
// 5. It gives the module a WORKFLOW for its typed baseline: the tasks that
//    produce the per-compilation baselines, the task that merges them into the
//    module's typed baseline, and the task that checks the committed baseline
//    against a fresh run. The root names the workflow; the module owns it.
//
// WHY THE TYPED BASELINE IS A SEPARATE FILE
// -----------------------------------------
// The light baseline (`config/detekt/baseline-shared.xml` and its siblings)
// carries the findings the light run reports. The typed run reports those
// PLUS the findings of the rules the light run skips, so one file cannot hold
// both without either growing the light baseline (which the ratchet forbids)
// or hiding the new findings. Two files, two ratchets: the light one keeps
// shrinking as it does today, and the typed one starts from the measurement
// this change took and shrinks from there.
//
// ADR: docs/decisions/2026-12-12-detekt-runs-with-type-resolution.md

/** The plain aggregate task the detekt plugin registers for every module. */
private val plainDetektTask = "detekt"

/** The scoped lint of the repository: the same detekt, over the changed files. */
private val scopedDetektTask = "detektChanged"

/** The root task that runs every module's per-compilation baseline tasks and merges them. */
private val typedBaselineTask = "detektTypedBaselines"

/** The root task that checks every module's typed baseline against a fresh run. */
private val typedBaselineCheckTask = "checkDetektTypedBaselines"

/** The task of one module that merges its per-compilation baselines into its typed one. */
private val mergeTypedBaselineTask = "mergeDetektTypedBaselines"

/** The task of one module that checks its typed baseline. */
private val checkTypedBaselineTask = "checkDetektTypedBaselines"

/** The generator that merges the per-compilation baselines into the module's one. */
private val baselineGenerator = "scripts/gen-detekt-typed-baselines.py"

/**
 * The source roots a Kotlin compilation compiles from.
 *
 * The Kotlin model is the build's own answer to "which directories does this
 * compilation read?", and it is the answer the detekt plugin builds the
 * source of its per-compilation task from. Reading it here is what lets the
 * wiring COMPARE the two instead of assuming they agree.
 *
 * The roots are read as PATHS, at configuration time, and the paths are what
 * the tasks carry: the compilation object itself holds the project it belongs
 * to, and a project in the state of a task is not serializable — the
 * configuration cache of this repository is strict.
 */
private fun KotlinCompilation<*>.sourceRoots(): List<File> =
    allKotlinSourceSets.flatMap { it.kotlin.srcDirs }.distinct()

/**
 * The names the detekt plugin gives its per-compilation tasks.
 *
 * THE ONE PLACE THAT KNOWS THE SPELLING
 * --------------------------------------
 * The plugin registers two tasks per Kotlin compilation: the analysis task
 * and the create-baseline sibling. Their names follow the plugin's own
 * convention — the compilation, and the target it belongs to, with the first
 * letter capitalised — and the plugin hands that convention to nobody: there
 * is no API that says "the task of this compilation is called that". So the
 * convention is written down HERE, once, and nowhere else. A second copy of
 * it is a second thing to keep in sync with the plugin, and the second copy
 * is the one that goes stale.
 *
 * THE VERSION IS PINNED
 * ---------------------
 * The convention is not a promise the plugin makes, it is what the plugin
 * happens to do in the version this build uses. A plugin that renamed its
 * tasks would leave this adapter pointing at tasks that do not exist, and the
 * build would fail with a message about a MISSING TASK — a message about the
 * wrong thing, pointing at the wrong file. So the version the adapter was
 * written against is declared here, and the build refuses to run with a
 * different one until the adapter has been looked at again.
 *
 * The check that does it lives in the root script, next to the version it
 * compares against.
 */
private object DetektTaskNaming {
    /** The detekt version whose task names this adapter mirrors. */
    const val MIRRORED_DETEKT_VERSION = "2.0.0-alpha.8"

    /** The name of the analysis task of [compilation] of [target]. */
    fun analysisTask(
        compilation: String,
        target: String?,
    ): String = "detekt" + suffix(compilation, target)

    /** The name of the create-baseline task of [compilation] of [target]. */
    fun createBaselineTask(
        compilation: String,
        target: String?,
    ): String = "detektBaseline" + suffix(compilation, target)

    /** The name of the light task of the source set [sourceSet]. */
    fun sourceSetTask(sourceSet: String): String = "detekt" + capitalize(sourceSet) + "SourceSet"

    /** The suffix both names carry: the compilation, then the target. */
    fun suffix(
        compilation: String,
        target: String?,
    ): String = capitalize(compilation) + (target?.let { capitalize(it) } ?: "")

    /** The first letter of [name], upper. The plugin's own spelling. */
    private fun capitalize(name: String): String = name.replaceFirstChar { it.uppercase() }
}

/**
 * A Kotlin compilation the detekt plugin analyses WITH a classpath.
 *
 * The plugin registers one type-resolution task per compilation, and one
 * sibling that writes the baseline of that run. The names are the plugin's own
 * spelling — the compilation, and the target it belongs to, with the first
 * letter capitalised — and they are READ from the build's model here, not
 * written out by hand: a list of task names is a list that goes stale the
 * moment a module adds a target.
 */
private class TypedCompilation(
    val compilation: String,
    val target: String?,
    private val kotlinCompilation: KotlinCompilation<*>,
    val taskName: String,
    val baselineTaskName: String,
) {
    /** How the compilation is named in a message. */
    val label: String get() = if (target == null) compilation else "$compilation / $target"

    /**
     * The directories this compilation compiles from, as the Kotlin model says.
     *
     * READ LATE, ON PURPOSE. The model of a multiplatform module is not final
     * while the build script is running: the default source set hierarchy —
     * the one that makes `jvmMain` read `commonMain` — is applied after the
     * script of the module has run, and a model read too early does not have
     * it. The roots are therefore read when the task that needs them is
     * realized, which is after every script of the build has run.
     *
     * The compilation object holds the project it belongs to, so it never
     * goes into the state of a task: what a task carries are the PATHS.
     */
    fun sourceRoots(): List<File> = kotlinCompilation.allKotlinSourceSets.flatMap { it.kotlin.srcDirs }.distinct()
}

/**
 * The compilations of [module] the detekt plugin analyses with a classpath.
 *
 * This is the build's own answer to "which source sets does this module
 * compile?", read from the Kotlin model rather than from a list written by
 * hand — the list is what the check below is supposed to catch being wrong.
 *
 * The three shapes a module can have:
 *
 *  - a KMP module: the plugin registers a task per compilation of every JVM
 *    and Android target, and the task name carries the target;
 *  - an Android application: the plugin registers a task per VARIANT, and a
 *    variant is a compilation of the Android target;
 *  - a plain JVM module: the plugin registers a task per compilation.
 *
 * A target the plugin does NOT analyse with a classpath — a native one, a
 * JS one — is a build error, not a skipped target. The repository has no iOS
 * and no JS, and a target that appears without a task would leave its source
 * sets outside the gate without a word: the same silent hole this whole
 * wiring exists to remove.
 *
 * The COMMON target of a multiplatform module is not such a target: it holds
 * no source of its own (`commonMain` belongs to the platform compilations,
 * which is where it is analysed), and the plugin registers no task for it.
 */
private fun typedCompilations(module: Project): List<TypedCompilation> {
    val android = module.extensions.findByType(KotlinAndroidExtension::class.java)
    if (android != null) {
        return android.target.compilations.map { compilation ->
            TypedCompilation(
                compilation = compilation.name,
                target = null,
                kotlinCompilation = compilation,
                taskName = DetektTaskNaming.analysisTask(compilation.name, null),
                baselineTaskName = DetektTaskNaming.createBaselineTask(compilation.name, null),
            )
        }
    }
    val kotlin = module.extensions.findByType(KotlinProjectExtension::class.java) ?: return emptyList()
    return when (kotlin) {
        is KotlinMultiplatformExtension -> {
            kotlin.targets.flatMap { target ->
                if (target.platformType == KotlinPlatformType.common) {
                    // The metadata target: no source of its own, no task.
                    return@flatMap emptyList()
                }
                if (
                    target.platformType != KotlinPlatformType.jvm &&
                    target.platformType != KotlinPlatformType.androidJvm
                ) {
                    throw GradleException(
                        "${module.path}: the Kotlin target '${target.name}' is a " +
                            "${target.platformType} target, and the detekt plugin analyses " +
                            "no such target with a classpath — its source sets would be " +
                            "outside the gate without anybody saying so. The gate covers " +
                            "the JVM and the Android JVM targets; a new platform needs a " +
                            "decision, not a silent skip.",
                    )
                }
                target.compilations.map { compilation ->
                    TypedCompilation(
                        compilation = compilation.name,
                        target = target.name,
                        kotlinCompilation = compilation,
                        taskName = DetektTaskNaming.analysisTask(compilation.name, target.name),
                        baselineTaskName =
                            DetektTaskNaming.createBaselineTask(compilation.name, target.name),
                    )
                }
            }
        }

        is KotlinSingleTargetExtension<*> -> {
            kotlin.target.compilations.map { compilation ->
                TypedCompilation(
                    compilation = compilation.name,
                    target = null,
                    kotlinCompilation = compilation,
                    taskName = DetektTaskNaming.analysisTask(compilation.name, null),
                    baselineTaskName = DetektTaskNaming.createBaselineTask(compilation.name, null),
                )
            }
        }

        else -> {
            emptyList()
        }
    }
}

// The root tasks of the typed baselines.
//
// `detektTypedBaselines` is the whole workflow: it runs every module's
// per-compilation create-baseline tasks and merges what they wrote into the
// committed typed baselines. `checkDetektTypedBaselines` is the same run with
// the merge replaced by a comparison — the check the CI job runs.
//
// The modules are the ones that are wired in: the root names the workflow, and
// each module publishes the PATH of its task to the registry. The root does
// NOT reach into the modules to collect them: a task collection of another
// project realizes EVERY task of that project, and one of those tasks (an
// Android module's Compose preview runfiles) refuses to be created in a build
// that does not need it. The wiring goes the other way round — the module
// names its task, the root listens to the registry.
val detektTypedRegistry =
    gradle.sharedServices.registerIfAbsent(
        DetektTypedTypes.Registry.NAME,
        DetektTypedTypes.Registry::class.java,
    ) {}

tasks.register(typedBaselineTask) {
    group = "verification"
    description =
        "Runs every module's per-compilation detekt create-baseline task and merges the " +
        "results into the typed baselines."
    dependsOn(detektTypedRegistry.map { it.mergeTasks.get() })
}

tasks.register(typedBaselineCheckTask) {
    group = "verification"
    description =
        "Checks that every module's typed baseline is what a fresh per-compilation run writes."
    dependsOn(detektTypedRegistry.map { it.checkTasks.get() })
}

// The two routers below decide, for ONE detekt task, where its baseline is
// written and whether the task is the task the build model says it is.
//
// They are classes, and not lambdas, because a lambda written inside the
// wiring block would close over that block — and over the `Project` it lives
// in. A `Project` in the state of a task is not serializable, and the
// configuration cache of this repository is strict (`problems=fail`). A class
// that holds paths and names holds nothing the cache cannot serialize.
private class DetektBaselineRouter(
    private val modulePath: String,
    private val taskName: String,
    private val typedBaseline: File,
    private val lightBaseline: File,
    private val expectedTyped: Boolean,
) : Transformer<File, Set<FileSystemLocation>> {
    override fun transform(locations: Set<FileSystemLocation>): File {
        val typed = locations.isNotEmpty()
        if (typed != expectedTyped) {
            val expectation =
                if (expectedTyped) {
                    "must analyse with a classpath — without one the rules that need a " +
                        "resolved symbol do not run, and the compilation it belongs to is not judged"
                } else {
                    "must not carry a classpath — it analyses the module's sources without type " +
                        "resolution"
                }
            throw GradleException(
                "$modulePath: the detekt task '$taskName' $expectation. The wiring and the build " +
                    "disagree about what this task is.",
            )
        }
        return if (typed) typedBaseline else lightBaseline
    }
}

/** Where the create-baseline task of one detekt task writes its baseline. */
private class CreateBaselineRouter(
    private val modulePath: String,
    private val taskName: String,
    private val typedDirectory: File,
    private val lightDirectory: File,
    private val expectedTyped: Boolean,
) : Transformer<File, Set<FileSystemLocation>> {
    override fun transform(locations: Set<FileSystemLocation>): File {
        val typed = locations.isNotEmpty()
        if (typed != expectedTyped) {
            throw GradleException(
                "$modulePath: the detekt create-baseline task '$taskName' and the build disagree " +
                    "about whether it analyses a compilation with a classpath.",
            )
        }
        val directory = if (typed) typedDirectory else lightDirectory
        return directory.resolve("$taskName.xml")
    }
}

/** The sources of a compilation that are not generated code. */
private class NotGeneratedSource(private val buildPath: Path) : Spec<File> {
    override fun isSatisfiedBy(element: File): Boolean = !element.toPath().startsWith(buildPath)
}

// The coverage of the typed tasks, as a table a human can read.
//
// The wiring FAILS the build when a compilation has no typed task, and the
// coverage task of the compilation FAILS it when the task does not analyse
// the sources of the compilation. So the table is not the check — it is the
// evidence of the check, printed by a task anybody can run:
// `Module | Compilation | Task | Classpath | Baseline | Source roots`.
//
// The rows are printed by the module that owns the compilation, because the
// source roots of a compilation are only complete when the task that reads
// them is realized — and a task is realized when the graph is built, which is
// after every script of the build has run.
private object TypedCoverage {
    const val TASK = "detektTypedCoverage"
}

// The types the typed detekt wiring needs Gradle to instantiate.
//
// WHY THEY LIVE IN AN OBJECT
// --------------------------
// A class declared at the top level of a build script is an INNER class of
// that script, and Gradle refuses to instantiate an inner class as a task or
// as a build service: "Class Build_gradle.X is a non-static inner class".
// A class nested in an OBJECT is a static one — it holds no reference to
// anything around it — and Gradle instantiates it as it instantiates a task
// class from a plugin. So the two types Gradle has to create live here, in one
// object, and the wiring names them from there.
object DetektTypedTypes {
    // The registry of the typed detekt tasks of the build.
    //
    // The root owns the aggregate tasks; the modules own the work. The two
    // halves meet HERE: a module publishes the PATHS of its tasks, and the
    // root reads them.
    //
    // WHY A SERVICE AND NOT A ROOT TASK
    // ---------------------------------
    // The wiring used to reach from the module into the root and configure the
    // root's tasks — `rootProject.tasks.named(...).configure { dependsOn(...) }` —
    // and that is the wrong direction: a module that configures a task of
    // another project makes the configuration of the two projects
    // order-dependent, and it is the kind of thing the configuration cache is
    // strict about. A build service is the mechanism Gradle provides for
    // exactly this — one shared object, both sides of it, and no task of one
    // project configured by another.
    abstract class Registry : BuildService<BuildServiceParameters.None> {
        /** The paths of the tasks that verify the coverage of a compilation. */
        abstract val coverageTasks: ListProperty<String>

        /** The paths of the tasks that merge the typed baselines. */
        abstract val mergeTasks: ListProperty<String>

        /** The paths of the tasks that check the typed baselines. */
        abstract val checkTasks: ListProperty<String>

        companion object {
            /** The name the service is registered under. One name, one service. */
            const val NAME = "detektTypedRegistry"
        }
    }

    // The task that verifies the coverage of ONE compilation and prints its row.
    //
    // The check is the point: a compilation whose sources are not analysed is a
    // source set the gate does not judge, and the gate is supposed to judge them
    // all. The task exists because the comparison needs the FILE SYSTEM — the
    // sources of a root are the files under it — and a build script must not walk
    // the file system while it is configured. Here the walk is the work of a task,
    // with its inputs declared, and the configuration cache keeps it.
    abstract class SourceCoverageTask : DefaultTask() {
        /** The row of the table this task prints. */
        @get:Input
        abstract val row: Property<String>

        /** The directories the compilation compiles from, as the build model says. */
        @get:InputFiles
        @get:PathSensitive(PathSensitivity.RELATIVE)
        abstract val expectedRoots: ConfigurableFileCollection

        /** The files the detekt task of the compilation analyses. */
        @get:InputFiles
        @get:PathSensitive(PathSensitivity.RELATIVE)
        abstract val analysedFiles: ConfigurableFileCollection

        /** The build directory of the module: the generated sources live there. */
        @get:Input
        abstract val generatedRoot: Property<String>

        @TaskAction
        fun verify() {
            val roots = expectedRoots.files.filter { it.isDirectory }.sortedBy { it.path }
            val analysed = analysedFiles.files.filter { it.isSourceFile() }.toSet()
            val generated = Path.of(generatedRoot.get())
            val missing =
                roots.flatMap { root ->
                    root
                        .walkTopDown()
                        .filter { it.isFile && it.isSourceFile() && !it.toPath().startsWith(generated) }
                        .filter { it !in analysed }
                }
            if (missing.isNotEmpty()) {
                val byRoot =
                    missing.groupBy { file ->
                        roots.firstOrNull { root -> file.toPath().startsWith(root.toPath()) }
                    }
                val report =
                    byRoot.entries.joinToString("\n") { (root, files) ->
                        "  ${root?.path ?: "<a root outside the compilation>"}: " +
                            "${files.size} file(s) are not analysed"
                    }
                throw GradleException(
                    "the detekt task of this compilation does not analyse every source root of " +
                        "the compilation:\n$report\nA source root the gate does not read is a hole " +
                        "in the gate, and a silent hole is the defect this wiring exists to remove.",
                )
            }
            val printed =
                row.get() +
                    roots.joinToString(prefix = "", postfix = "", separator = ", ") { it.path }
            logger.lifecycle(printed)
        }
    }

    /** Whether the file is one the detekt analysis reads. */
    private fun File.isSourceFile(): Boolean = extension == "kt" || extension == "kts"
}

tasks.register(TypedCoverage.TASK) {
    group = "verification"
    description =
        "Checks that every detekt task covers every source root of the compilation it " +
        "belongs to, and prints which task covers which compilation of which module."
    dependsOn(detektTypedRegistry.map { it.coverageTasks.get() })
}

// The naming adapter and the plugin it mirrors.
//
// The adapter (`DetektTaskNaming`) knows the names the detekt plugin gives
// its per-compilation tasks. Those names are the plugin's convention and not
// an API, so a new version of the plugin can rename them — and a renamed
// task would leave the wiring pointing at a task that does not exist, and the
// build would fail with a message about a missing task instead of a message
// about the renamed convention.
//
// The version is therefore PINNED, and the pin is checked here: the build
// says what changed and what has to be looked at, before anything else goes
// wrong.
val detektPluginVersion: String = libs.versions.detekt.get()
require(detektPluginVersion == DetektTaskNaming.MIRRORED_DETEKT_VERSION) {
    "the detekt plugin is $detektPluginVersion, and the task names of DetektTaskNaming " +
        "were written for ${DetektTaskNaming.MIRRORED_DETEKT_VERSION}. The names of the " +
        "per-compilation tasks are the plugin's convention and not an API: a new version " +
        "can rename them, and a renamed task leaves the wiring pointing at a task that " +
        "does not exist. Look at the tasks the plugin registers now, update " +
        "DetektTaskNaming.MIRRORED_DETEKT_VERSION, and check that every compilation of " +
        "every module still has its task — a task that disappeared is a source set the " +
        "gate stopped judging."
}

// The wiring of the typed tasks, module by module.
//
// WHY PROJECT-LOCAL
// ----------------
// The wiring runs in the module that owns the tasks: `plugins.withId` fires
// when the detekt plugin is applied, and `afterEvaluate` fires when the
// module's build script has said everything it has to say. Nothing here walks
// the projects of the build and changes the tasks of another project: a build
// that mutates a project it does not own is a build whose configuration
// depends on the order the projects happen to be evaluated in.
//
// WHY AFTER EVALUATE
// ------------------
// The plugin registers its type-resolution tasks from the Kotlin model, and
// the model is final when the build script has run. The tasks are read — and
// so realized — here, which means the plugin's own configuration of them has
// happened before this wiring changes anything.
//
// WHY NO LIFECYCLE LISTENER
// -------------------------
// There is no `gradle.projectsEvaluated` here, and there is none anywhere in
// this block: a lifecycle listener is not supported by the configuration cache,
// and this repository runs with `org.gradle.configuration-cache=true` and
// `org.gradle.configuration-cache.problems=fail`. The wiring is a callback of
// the module that owns the tasks, which is what the configuration cache
// supports.
//
// WHY NO PROJECT IN THE TASK STATE
// --------------------------------
// Every value that ends up in a task — a baseline path, a source filter — is
// computed by an OBJECT that holds plain values (paths, names, flags) and by
// nothing else. A lambda that closed over this block would close over the
// `Project` it lives in, and the configuration cache cannot serialize a
// `Project`. That is why the helpers below are classes and not lambdas.
subprojects {
    // The source roots of the ANDROID VARIANTS of the module.
    //
    // An Android application has no Kotlin source sets in the Kotlin model:
    // its sources belong to the variants, and the variant is what knows them.
    // The detekt plugin reads them from there — `variant.sources.kotlin` —
    // and so does this wiring, because the coverage check compares what the
    // task analyses with what the build says the compilation compiles from,
    // and for an Android module the build says it in the variant.
    //
    // The directories are a PROVIDER, and they are read when the task that
    // needs them runs: the Android build fills them in after the scripts have
    // run, and a value read too early is not there yet.
    @Suppress("UnstableApiUsage")
    val androidVariantRoots =
        mutableMapOf<String, org.gradle.api.provider.Provider<out Collection<Directory>>>()
    plugins.withId("com.android.base") {
        val components = project.extensions.findByType(AndroidComponentsExtension::class.java)
        components?.onVariants { variant ->
            variant.sources.kotlin?.let { androidVariantRoots[variant.name] = it.all }
            variant.nestedComponents.forEach { nested ->
                nested.sources.kotlin?.let { androidVariantRoots[nested.name] = it.all }
            }
        }
    }

    plugins.withId("dev.detekt") {
        // The auto-correct switch.
        //
        // `--auto-correct` on the command line is a TASK option: it reaches
        // the task it is written next to and no other task. The typed tasks
        // are other tasks, so the command line cannot reach them — and the
        // correction of a typed finding is a correction like any other. The
        // property reaches EVERY detekt task of the module, the aggregate and
        // the typed ones alike, and it reaches all of them in ONE invocation:
        // the CLI option reached only the LAST matching task, which is why
        // the correction had to be run once per module.
        if (project.providers.gradleProperty("detekt.autoCorrect").orNull == "true") {
            project.extensions
                .getByType(DetektExtension::class.java)
                .autoCorrect
                .set(true)
        }

        afterEvaluate {
            val module = project
            val compilations = typedCompilations(module)
            if (compilations.isEmpty()) return@afterEvaluate

            // The typed baseline of the module: one file, shared by every
            // compilation of the module. A baseline entry is a rule and a
            // signature, not a compilation, so the union of the compilations'
            // findings is exactly what one file has to hold.
            val modulePath = module.path

            // The FIXTURES are not production modules. They are the shapes the
            // wiring has to work on — a JVM module, a multiplatform one, an Android
            // application — and they live behind a flag, so the free build does not
            // carry them. A fixture has no baseline of its own: the baseline workflow
            // is not registered for it, and what IS registered is the part the
            // fixtures are for — the typed tasks, and the coverage that says they
            // read every source root of their compilation.
            val isFixture = modulePath.startsWith(":scripts:")
            val typedBaseline = rootProject.file("config/detekt/baseline-${module.name}-typed.xml")

            // The generated sources. The plugin gives a compilation task the
            // source directories of its source sets, and those include the
            // directories KSP and the Compose resource generator write into
            // `build/`.
            val buildPath =
                module.layout.buildDirectory
                    .get()
                    .asFile
                    .toPath()

            // Where the per-task baselines are written. NOT into `config/detekt/`:
            // a baseline task that writes into the committed directory
            // overwrites a committed baseline, and a baseline nobody reads is
            // not worth the risk. The union of these files is the typed
            // baseline — `scripts/gen-detekt-typed-baselines.py` writes it.
            val baselineDirectory =
                module.layout.buildDirectory
                    .get()
                    .asFile
                    .resolve("detekt-baselines/${module.name}")
            val typedDirectory = baselineDirectory.resolve("typed")
            val lightDirectory = baselineDirectory.resolve("light")

            // Every compilation the module compiles from must be analysed by a
            // type-resolution task. A compilation no task covers is a source set
            // the gate does not judge, and the gate is supposed to judge them
            // all.
            val typedTasks =
                compilations.map { compilation ->
                    val task = module.tasks.findByName(compilation.taskName) as? Detekt
                    if (task == null) {
                        throw GradleException(
                            "$modulePath: the compilation ${compilation.label} has no " +
                                "type-resolution detekt task (${compilation.taskName}). The name " +
                                "comes from DetektTaskNaming, the adapter that mirrors the names " +
                                "the detekt plugin gives its per-compilation tasks; the version it " +
                                "was written for is ${DetektTaskNaming.MIRRORED_DETEKT_VERSION}. " +
                                "Either the plugin renamed its tasks — and the adapter has to " +
                                "follow — or the compilation is not analysed at all, and a source " +
                                "set the gate does not judge is a hole, and a silent hole is the " +
                                "defect this wiring exists to remove.",
                        )
                    }
                    task
                }

            // The outputs of the create-baseline tasks are REMOVED before every
            // run of the baseline workflow.
            //
            // WHY
            // ---
            // A create-baseline task whose compilation has no source is SKIPPED
            // by Gradle — its source is `@SkipWhenEmpty` — and a skipped task
            // does not run its action. So the file it wrote the last time stays
            // on the disk, and the merge would read that file as the result of
            // THIS run: a finding of a source set that no longer exists would
            // keep suppressing itself in the committed baseline, and the check
            // would accept the stale result as fresh.
            //
            // The removal is a task of its own, and the create-baseline tasks
            // DEPEND on it. A removal inside the action of the task itself
            // would not run either — for the same reason the action does not.
            val cleanBaselineOutputs =
                module.tasks.register<Delete>("cleanDetektBaselineOutputs") {
                    group = "verification"
                    description =
                        "Removes the baseline outputs of ${module.path}, so that a stale " +
                        "output of an earlier run cannot be read as the result of this one."
                    // The directories the create-baseline tasks write into — and
                    // nothing else: the merged baseline is not an output of a
                    // create-baseline task, and the check compares it with a
                    // fresh run.
                    delete(typedDirectory)
                    delete(lightDirectory)
                }
            module.tasks.withType(DetektCreateBaselineTask::class.java).forEach { task ->
                task.dependsOn(cleanBaselineOutputs)
            }

            // The create-baseline siblings of those tasks: the same
            // compilations, the same names, the other half of the pair.
            val typedBaselineTasks =
                compilations.map { compilation ->
                    val task =
                        module.tasks.findByName(compilation.baselineTaskName)
                            as? DetektCreateBaselineTask
                    if (task == null) {
                        throw GradleException(
                            "$modulePath: the compilation ${compilation.label} has no detekt " +
                                "create-baseline task (${compilation.baselineTaskName}) — the typed " +
                                "baseline of the module cannot be written without it.",
                        )
                    }
                    task
                }

            // The baseline of a task: the module's TYPED baseline for the task
            // that analyses WITH a classpath, the task's own light baseline for
            // the task that does not.
            //
            // The discriminator is the ANALYSIS CLASSPATH — the property that
            // says the analysis runs with type resolution — and it is read when
            // the task runs, not while the build is configured: resolving it
            // resolves the compile classpath, and Gradle refuses that in the
            // middle of a configuration ("ConcurrentModificationException"). So
            // the decision is made by a provider, at the moment the task's own
            // inputs are read.
            //
            // WHICH PROPERTY CARRIES IT
            // -------------------------
            // detekt 2.0.0-alpha.8 renamed the analysis classpath of the
            // ANALYSIS task: the plugin fills `libraries` (the jars and class
            // directories the analysis resolves symbols against) and leaves
            // `classpath` empty. The create-baseline sibling still carries its
            // classpath in `classpath`. So the two kinds of task are read from
            // two different properties, and reading both from one of them says
            // "no task analyses with type resolution" — which is the answer the
            // plugin stopped giving in alpha.8.
            //
            // The wiring and the build have to agree about what a task is. A
            // task the model says analyses a compilation and that carries no
            // classpath is a task that silently analyses nothing, and a task
            // the model says analyses nothing and that carries one is a task
            // the gate does not judge. Both are build errors, by name.
            if (!isFixture) {
                module.tasks.withType(Detekt::class.java).forEach { task ->
                    val expectedTyped = compilations.any { it.taskName == task.name }
                    // The baseline the plugin gave the task, read AFTER the task was
                    // realized: the plugin sets it when it registers the task, and
                    // a task that is not realized yet carries no convention.
                    val lightBaseline =
                        task.baseline.orNull?.asFile
                            ?: extensions
                                .getByType(DetektExtension::class.java)
                                .baseline
                                .get()
                                .asFile
                    task.baseline.set(
                        module.layout.file(
                            task.libraries.elements.map(
                                DetektBaselineRouter(
                                    modulePath = modulePath,
                                    taskName = task.name,
                                    typedBaseline = typedBaseline,
                                    lightBaseline = lightBaseline,
                                    expectedTyped = expectedTyped,
                                ),
                            ),
                        ),
                    )
                }
            }

            // The generated sources are not code a developer wrote, and the
            // plain task never saw them — its source list is `src/`.
            typedTasks.forEach { task ->
                task.setSource(task.source.filter(NotGeneratedSource(buildPath)))
            }

            // The create-baseline siblings of those tasks. The plugin writes
            // them to `<baseline>-<compilation>.xml`, and two compilations of
            // the same name (the JVM and the Android `main`) would write to the
            // SAME file, each replacing the other's findings. They are
            // redirected into the build directory, one file per task, and the
            // union of those files is the typed baseline.
            //
            // The LIGHT create-baseline tasks are redirected too, for the same
            // reason: a baseline task that writes into `config/detekt/`
            // overwrites a committed baseline.
            module.tasks.withType(DetektCreateBaselineTask::class.java).forEach { task ->
                val expectedTyped = compilations.any { it.baselineTaskName == task.name }
                task.baseline.set(
                    module.layout.file(
                        task.classpath.elements.map(
                            CreateBaselineRouter(
                                modulePath = modulePath,
                                taskName = task.name,
                                typedDirectory = typedDirectory,
                                lightDirectory = lightDirectory,
                                expectedTyped = expectedTyped,
                            ),
                        ),
                    ),
                )
                task.setSource(task.source.filter(NotGeneratedSource(buildPath)))
            }

            // The gate entry. `:module:detekt` is the task every script in this
            // repository runs (CI, `hk`, `just detekt`), so the
            // analysis is wired into it rather than into a new task nobody calls.
            //
            // FINALIZER, NOT DEPENDENCY
            // -------------------------
            // A dependency is not enough here. Gradle does NOT run a task whose
            // dependency failed — `--continue` does not change that, it only
            // keeps the INDEPENDENT tasks going. With `dependsOn`, a finding in
            // `detektMainJvm` would skip `detekt` itself, and the module would
            // lose the light verdict AND the corrections `--auto-correct` makes:
            // the finding nobody could correct anyway would cost the
            // correction of the finding that could be corrected.
            //
            // A finalizer runs when the finalized task is done — failed or not.
            // So the light analysis always runs, the typed analysis always
            // runs, and the gate is the verdict of both.
            module.tasks.named(plainDetektTask).configure { finalizedBy(typedTasks) }

            // Every detekt task of the module has to be a task the build model
            // knows: the plain one, the task of a source set, or the typed task
            // of a compilation. A task that is none of those analyses sources
            // nobody judges — and it would sit outside the gate without a
            // word, which is the defect this whole wiring exists to remove.
            val sourceSetTasks =
                module.extensions
                    .findByType(KotlinSourceSetContainer::class.java)
                    ?.sourceSets
                    ?.names
                    ?.map { DetektTaskNaming.sourceSetTask(it) }
                    ?.toSet()
                    .orEmpty()
            val knownTasks =
                compilations.map { it.taskName }.toSet() +
                    sourceSetTasks +
                    plainDetektTask +
                    scopedDetektTask
            module.tasks.withType(Detekt::class.java).forEach { task ->
                if (task.name !in knownTasks) {
                    throw GradleException(
                        "$modulePath: the detekt task '${task.name}' is not a task the build " +
                            "model knows. It is neither the plain task, nor the task of a source " +
                            "set, nor the typed task of a compilation — and a task the gate does " +
                            "not know about analyses sources nobody judges.",
                    )
                }
            }

            // The coverage of every compilation: the task has to analyse every
            // source root of the compilation it belongs to.
            //
            // The task of the compilation is the one the plugin registered, and
            // the roots are the ones the build model names — the Kotlin model
            // for a Kotlin module, the Android variant for an Android one. The
            // comparison needs the file system, so it is the work of a task and
            // not of the configuration: a build script must not walk the file
            // system while it is configured.
            //
            // The task is a FINALIZER of the module's gate, next to the typed
            // tasks themselves: a source root the analysis does not read is a
            // hole in the gate, and the gate has to fail on it.
            val coverageTasks =
                typedTasks.mapIndexed { index, detektTask ->
                    val compilation = compilations[index]
                    val suffix = DetektTaskNaming.suffix(compilation.compilation, compilation.target)
                    module.tasks
                        .register(
                            "detektTypedSourceCoverage$suffix",
                            DetektTypedTypes.SourceCoverageTask::class.java,
                        ).also { provider ->
                            provider.configure {
                                group = "verification"
                                description =
                                    "Checks that the detekt task of ${compilation.label} analyses " +
                                    "every source root of the compilation."
                                row.set(
                                    "${module.path} | ${compilation.label} | " +
                                        "${compilation.taskName} | typed | ${typedBaseline.name} | ",
                                )
                                // The source of the analysis task already skips the
                                // GENERATED sources — the wiring filtered them out
                                // above — so the two sides of the comparison agree
                                // on what a source is.
                                analysedFiles.from(detektTask.source)
                                generatedRoot.set(
                                    module.layout.buildDirectory
                                        .get()
                                        .asFile.absolutePath,
                                )
                                val variantRoots = androidVariantRoots[compilation.compilation]
                                if (variantRoots != null) {
                                    // An Android compilation: its sources belong to the variant.
                                    //
                                    // The GENERATED directories are left out: they are not
                                    // code a developer wrote, the analysis is told to
                                    // skip them, and they are written by another task —
                                    // an input that names an output of a task it does
                                    // not depend on is a build error, and rightly so.
                                    expectedRoots.from(
                                        variantRoots.map { directories ->
                                            directories.filterNot { it.asFile.toPath().startsWith(buildPath) }
                                        },
                                    )
                                } else {
                                    // A Kotlin compilation: its sources are the source sets of the
                                    // compilation. READ LATE — the model of a compilation is only
                                    // complete when the task that reads it is realized. The
                                    // generated directories are left out for the reason the
                                    // Android branch gives.
                                    expectedRoots.from(
                                        compilation.sourceRoots().filterNot { it.toPath().startsWith(buildPath) },
                                    )
                                }
                            }
                        }
                }
            module.tasks.named(plainDetektTask).configure { finalizedBy(coverageTasks) }

            // The workflow of the typed baseline, module by module.
            //
            // `mergeDetektTypedBaselines` runs the per-compilation create-baseline
            // tasks and merges what they wrote into the module's typed baseline.
            // `checkDetektTypedBaselines` runs the same tasks and compares the
            // result with the committed baseline instead of writing it.
            //
            // Gradle owns the sequence: the merge runs after the tasks whose
            // output it reads, and the check runs after them too. The generator
            // is CALLED by the task — not by the configuration, and not by a
            // human remembering to run it — and it is told WHICH module to
            // merge, so the list of modules lives in the build and not in the
            // script.
            //
            // The paths are PASSED to the generator instead of being derived
            // from the module's name: the build knows where the outputs are and
            // where the baseline goes, and a generator that guesses the path
            // from a name guesses it wrong the moment the module is not named
            // after its directory.
            //
            // A FIXTURE writes its merged baseline into its build directory and
            // not into `config/detekt/`: a fixture is not a module of the
            // product, and a committed baseline of one would be debt nobody
            // signed for.
            val mergedBaselineFile =
                if (isFixture) {
                    baselineDirectory.resolve("merged-typed-baseline.xml")
                } else {
                    rootProject.file("config/detekt/baseline-${module.name}-typed.xml")
                }

            module.tasks.register<Exec>(mergeTypedBaselineTask) {
                group = "verification"
                description =
                    "Merges the per-compilation detekt baselines of ${module.path} into its " +
                    "typed baseline."
                dependsOn(typedBaselineTasks)
                commandLine(
                    listOf(
                        "python3",
                        rootProject.file(baselineGenerator).absolutePath,
                        "--module",
                        module.name,
                        "--source-dir",
                        typedDirectory.absolutePath,
                        "--target",
                        mergedBaselineFile.absolutePath,
                    ) +
                        typedBaselineTasks.flatMap { task ->
                            listOf("--task", task.name)
                        },
                )
                workingDir(rootProject.projectDir)
            }

            module.tasks.register<Exec>(checkTypedBaselineTask) {
                group = "verification"
                description =
                    "Checks that the typed baseline of ${module.path} is what a fresh " +
                    "per-compilation run writes."
                dependsOn(typedBaselineTasks)
                commandLine(
                    listOf(
                        "python3",
                        rootProject.file(baselineGenerator).absolutePath,
                        "--module",
                        module.name,
                        "--source-dir",
                        typedDirectory.absolutePath,
                        "--target",
                        mergedBaselineFile.absolutePath,
                        "--check",
                    ) +
                        typedBaselineTasks.flatMap { task ->
                            listOf("--task", task.name)
                        },
                )
                workingDir(rootProject.projectDir)
            }

            // The root workflows run the modules' tasks; the modules name the
            // tasks they run and publish their PATHS. The two halves meet in
            // the registry — a shared service — and the root never reaches
            // into a module it does not own, and no module reaches into the
            // root's tasks.
            val registry =
                project.gradle.sharedServices
                    .registerIfAbsent(
                        DetektTypedTypes.Registry.NAME,
                        DetektTypedTypes.Registry::class.java,
                    ) {}
                    .get()
                    ?: error(
                        "the build service '${DetektTypedTypes.Registry.NAME}' is not registered. The " +
                            "root build script registers it; a module that does not find it is a " +
                            "build whose two halves do not meet.",
                    )
            if (!isFixture) {
                registry.mergeTasks.add("${module.path}:$mergeTypedBaselineTask")
                registry.checkTasks.add("${module.path}:$checkTypedBaselineTask")
            }
            registry.coverageTasks.addAll(
                coverageTasks.map { task -> "${module.path}:${task.name}" },
            )
        }
    }
}

// Test tasks are never served from the build cache
// ---------------------------------------------------------------------------
//
// The build cache is what makes the JVM job reusable: compiling `shared`,
// `desktopApp` and `androidApp` is the same work on every run of the same
// commit, and re-doing it is a large share of the job's half hour. A cache
// entry for a compilation task is exactly what the cache is for.
//
// A test task is a different thing. Served from the cache, it did not run — and
// the gate that measures how many tests ran (`scripts/check-test-runs.py`) has to
// be able to tell a real run from a restored one. A restored run is not evidence
// about today; it is evidence about the last run of the same commit, on a
// machine nobody is watching.
//
// So the exclusion lives here, in the build, rather than in the CI step. The step
// used to pass `--no-build-cache`, which excluded *everything* — the compilation
// included — while the comment next to it claimed the cache stayed "warm for
// configuration and compilation tasks". A flag is a property of the invocation;
// this is a property of the task, and it holds in every invocation: CI, the
// CI, and a local run.
allprojects {
    tasks.withType<Test>().configureEach {
        outputs.cacheIf { false }
    }
}

// ---------------------------------------------------------------------------
// The report every test task writes
// ---------------------------------------------------------------------------
//
// Four settings that decide what a failed test LOOKS like, and that every
// module has to agree on — because the reporters read the reports, and a
// report whose shape depends on which module produced it is a report that
// has to be understood twice.
//
// 1. `mergeReruns` — a retried test is ONE testcase with a `<flakyFailure>`
//    child, not two testcases. Without it the XML holds a failed testcase and
//    a passed one under the same name, the count floor sees two tests where
//    there is one, and the CI reporter cannot tell "passed on retry" from
//    "failed and then somebody ran it again". The reader in
//    `scripts/src/traceability/junit_xml.py` reads `<flakyFailure>` as retry
//    HISTORY, so a module that does not merge its reruns reports a retried
//    failure as a plain failure. Two modules set this by hand; it belongs to
//    every test task.
//
// 2. `events("failed", "skipped")` — a failed testcase prints its identity and
//    full trace; a skipped testcase prints as SKIPPED, never as a failure.
//
// 3. `exceptionFormat = FULL` — Gradle's default prints the exception's
//    `toString()` and a truncated trace. The trace is the evidence: a
//    developer who reads the CI log has to find the failing frame in it, and
//    a summary where the evidence is is the defect this audit found.
//
// 4. There is no third knob: Gradle's `maxStackTraceLines` is gone from the
//    `Test` task (it was a Gradle 2.x property, and `FULL` prints the whole
//    trace without a cap). The audit that proposed it had remembered a
//    property that no longer exists.
//
// The tag selection is NOT here, and cannot be: a module whose test classes
// are untagged would discover nothing under an explicit tag list, and a
// module whose only class is `@Tag("slow")` discovers nothing without one.
// The selection stays where the module knows the shape of its own tests.
allprojects {
    tasks.withType<Test>().configureEach {
        reports.junitXml.mergeReruns.set(true)
        testLogging {
            events("failed", "skipped")
            exceptionFormat = TestExceptionFormat.FULL
        }
    }
}

// ---------------------------------------------------------------------------
// The Allure report
// ---------------------------------------------------------------------------
//
// Three modules already collect Allure results — the `allure-junit5` agent sits
// on the test classpath in :shared, :desktopApp and :mcp-server — and CI
// already uploads the raw JSON. What nobody could do with it was READ it: a
// pile of `*-result.json` files is not a report.
//
// The generator is a Maven artifact, not a binary on PATH. `allure-commandline`
// publishes a POM whose jar carries `io.qameta.allure.CommandLine`, and the
// report generation itself lives in the transitive `allure-generator`.
// Resolving it through Gradle means no PATH assumption, no toolchain pin, and
// the same classpath the build already resolves for everything else.
//
// The task deliberately does NOT depend on the test tasks. It aggregates the
// results that are on disk. In CI the suite has already run; making the report
// depend on the tests would re-run them whenever this invocation differs from
// the one that produced them — a different `-Ptest.population` makes the test
// task out of date, and the report would cost a second full suite.
val allureCommandline by configurations.creating {
    isCanBeConsumed = false
    isCanBeResolved = true
}

dependencies {
    allureCommandline(libs.allure.commandline)
}

// The modules that carry the Allure agent. Named explicitly rather than
// derived from "every subproject": a module that lost the agent would then
// quietly contribute nothing, and the report would just be shorter.
val allureResultModules = listOf("shared", "desktopApp", "mcp-server")

val allureMergedResults = layout.buildDirectory.dir("allure-results-merged")
val allureReportDirectory = layout.buildDirectory.dir("reports/allure")

// The generator reads one directory and does NOT recurse into it — pointing it
// at a tree of per-module directories produces an EMPTY report and exit code 0,
// which is the quietest possible failure. So the results are merged into one
// flat directory first.
val allureMergeResults by tasks.registering(Sync::class) {
    description = "Collects the Allure results of every module into one directory."
    group = "reporting"
    from(
        allureResultModules.map { module ->
            layout.projectDirectory.dir(module).dir("build/allure-results")
        },
    ) {
        include("**/*-result.json")
        include("**/*-attachment.*")
        // Flatten. The generator reads ONE directory and does not recurse, so a
        // file that stays one level down is a file the report never shows — and
        // the symptom is an empty report with exit code 0. The names are UUIDs,
        // so flattening cannot make two modules collide.
        eachFile { path = name }
    }
    into(allureMergedResults)
}

// The empty report.
//
// The generator pointed at a directory with nothing in it writes a
// complete-looking HTML page with zero tests and exits 0, and CI uploads it
// as `allure-report-<run_id>`. A human opens it and reads "nothing ran" as
// "nothing failed". So the build refuses to produce one.
//
// The check is a separate task, and it counts the SOURCE directories rather
// than the merged one:
//
// - A `doLast` on the merge task would never run when there is no source at
//   all — Gradle reports such a task as `NO-SOURCE` and skips its actions —
//   which is exactly the case the check is for.
// - A `Sync` with no source does not clean its destination either, so a
//   previous run's results would still be there and the report would show
//   them. Counting the sources catches that too: no module has results, the
//   build stops, and the stale report is never rendered.
//
// `mcp-server` legitimately contributes nothing (its only test class is
// `@Tag("slow")`), so the count is over all modules together.
val allureRequireResults =
    tasks.register("allureRequireResults") {
        description = "Fails when the suite produced no Allure results to report."
        group = "reporting"
        dependsOn(allureMergeResults)
        // Resolved to plain files here, at configuration time: a closure that
        // reached for a script-level property would capture the Gradle script
        // object, and the configuration cache refuses to serialize it.
        val moduleResultDirs =
            allureResultModules.map { module ->
                layout.projectDirectory
                    .dir(module)
                    .dir("build/allure-results")
                    .asFile
            }
        doLast {
            val collected =
                moduleResultDirs.sumOf { dir ->
                    dir.listFiles { file -> file.name.endsWith("-result.json") }?.size ?: 0
                }
            if (collected == 0) {
                throw GradleException(
                    "No Allure results to report: none of " +
                        "${moduleResultDirs.joinToString(", ")} holds a *-result.json. " +
                        "The report would be an empty page that looks like a clean run. " +
                        "Run the test tasks first, and check that every module's results " +
                        "land in <module>/build/allure-results/.",
                )
            }
        }
    }

tasks.register<JavaExec>("allureReport") {
    description = "Generates the Allure HTML report from the collected results."
    group = "reporting"
    dependsOn(allureRequireResults)
    classpath = files(allureCommandline)
    mainClass.set("io.qameta.allure.CommandLine")
    args(
        "generate",
        "--clean",
        "-o",
        allureReportDirectory.get().asFile.absolutePath,
        allureMergedResults.get().asFile.absolutePath,
    )
    inputs.dir(allureMergedResults)
    outputs.dir(allureReportDirectory)
}

// ---------------------------------------------------------------------------
// Aggregated code coverage
// ---------------------------------------------------------------------------
// koverVerify is registered by the settings-level `kover.aggregation` plugin on every
// project. The settings-level `kover { }` block (settings.gradle.kts) only handles
// filters and the `enableCoverage()` flag — it does NOT expose `reports { total { } }`.
//
// The project-level `kover { reports { total { xml { } } verify { } } }` DSL is
// also NOT available on the root project at root-build-script evaluation time:
// `kover.aggregation` applies `org.jetbrains.kotlinx.kover` to the root via
// `beforeProject` AFTER the root build script has already been evaluated.
// Symptom of trying to use it: every reference inside the `kover { }` block
// (`reports`, `total`, `xml`, `verify`, `rule`, `minBound`) is "Unresolved".
//
// The only way to configure kover verify rules on the root project WAS through
// `plugins.withId("org.jetbrains.kotlinx.kover") { configure<KoverProjectExtension> { ... } }`
// — a deferred block, evaluated when the plugin is attached, which is why it
// worked while the DSL block above did not. That block is GONE: it is where the
// app's coverage floors used to live, and the floors it declared were never
// evaluated by anything, so the rule was a number in a file that no task read.
// The floors now live in `settings.gradle.kts`, in the aggregation plugin's own
// settings-level block, which is where the plugin reads them. See
// docs/decisions/2026-10-22-the-app-coverage-floor-lives-in-the-settings.md.
//
// The root build script still owns the REPORT: `koverReport` is the task that
// runs every JVM test task and merges their execution data, and `:koverVerify`
// depends on it, so the verification reads the same report the run produced.
//
// `:koverXmlReport` alone is NOT enough, and this is not obvious. Kover's aggregation
// plugin picks up whichever `Test` tasks happen to be in the task graph
// (`gradle.taskGraph.hasTask(task.path)`) and only orders them against the report with
// `mustRunAfter` — never `dependsOn` — see KoverProjectGradlePlugin.configureArtifactGeneration.
// So on a clean checkout `:koverXmlReport` succeeds and writes a near-empty report.
// `koverReport` is the entry point that is correct by construction: it runs every JVM
// test task and then merges their execution data.
//
// `:adr-core:jvmTest` was missing here, and that was a measurement gap rather than a
// style question: `:adr-core` holds the app's ADR rules (`com.singularity.todo.feature.ai.tools`),
// so its classes ARE in the coverage denominator — but nothing ran its tests in the
// coverage job, and the report scored them by whatever `:shared`'s suite happened to
// touch. Its tests are green (`:adr-core:jvmTest`, 8 s) and now they run. The
// denominator does not change — the classes were already in it — so the measured
// coverage can only rise.
//
// `:adr-cli` is absent for the opposite reason: it is build tooling, excluded from
// the coverage scope in settings.gradle.kts.
//
// `:detekt-rules:test` is deliberately absent — that project is `skipProjects`-ed in
// settings.gradle.kts (build tooling, not app code) and its suite is currently red on
// this branch without any gate noticing, so pulling it in here would turn an unrelated
// pre-existing defect into a coverage-job failure.
//
// No `doLast` here: any lambda in a Kotlin build script captures the script instance,
// which the configuration cache refuses to serialize. Kover does not print the XML path
// on success (only the HTML task does, via an `onlyIf`), so the path is in the
// description, and `:koverVerify` is the real consumer.
tasks.register("koverReport") {
    group = "verification"
    description = "Runs every JVM test task and writes build/reports/kover/report.xml."
    // String paths, not task references: they are resolved lazily, which keeps the
    // configuration cache happy and works before the subprojects have been evaluated.
    dependsOn(
        ":shared:jvmTest",
        ":shared:testAndroidHostTest",
        ":desktopApp:test",
        ":mcp-server:test",
        ":androidApp:test",
        ":adr-core:jvmTest", // app code in the denominator (feature.ai.tools): its own tests measure it
        ":core-domain:jvmTest", // app code in the denominator: without it the report scored its classes unrun
        ":mvi:jvmTest", // the MVI runtime (#3270): app code consumers run, so its tests measure it
        ":detekt-rules:test", // rule-coverage measurement: koverXmlReport needs test data
        ":koverXmlReport",
    )
    if (rootProject.findProject(":pro") != null) {
        // The Pro module joins the coverage denominator only in the Pro build.
        dependsOn(":pro:testDebugUnitTest")
    }
}

// `:koverVerify` on its own measures NOTHING.
//
// The aggregation plugin merges the execution data of whichever `Test` tasks happen
// to be in the task graph, and it never depends on them — so a standalone
// `:koverVerify` verifies an empty report. Measured on 2026-10-22:
//
//   Rule 'app instruction coverage' violated: instructions covered percentage is
//   0.000000, but expected minimum is 27
//
// That was invisible while the app floors did not exist: the rule set was empty, and
// an empty rule set is satisfied by an empty measurement. With the floors declared in
// settings.gradle.kts it is a permanent red, in CI and locally alike.
//
// One line makes the task correct by construction: it pulls in the same entry point
// that runs the tests and writes the report. The test tasks are then up to date in
// every caller that has already run them, so this costs nothing there.
//
// `matching { }.configureEach { }` rather than `named(...)`: the aggregation plugin
// registers the task, and this configuration must not depend on whether that happened
// before or after this script was evaluated.
tasks.matching { it.name == "koverVerify" }.configureEach {
    dependsOn("koverReport")

    // The estimate, printed before the run.
    //
    // The instrumented coverage run costs ~37 minutes (the Kover agent
    // multiplies the cost of every test; the uninstrumented `:shared:jvmTest`
    // takes 6 min 44 s). That number decides whether a timeout is adequate,
    // and it was nowhere: a 15-minute timeout on a 37-minute task kills the
    // run after a quarter of an hour and reports a failure that says nothing
    // about the code.
    //
    // The estimate is read from `config/docs/coverage-cost.properties` — the
    // same file `docs/testing/gate-costs.md` publishes, so the number the
    // build prints and the number the reader reads cannot drift apart.
    val coverageCostFile = rootProject.file("config/docs/coverage-cost.properties")
    // Configuration time, not action time: the configuration cache forbids
    // reaching for `project` at execution time, and the population is a
    // property of the invocation, not of the run.
    val coveragePopulation =
        (project.findProperty("test.population") as String?)?.takeIf { it.isNotEmpty() }
            ?: "fast"
    doFirst {
        val costs =
            java.util.Properties().apply {
                if (coverageCostFile.isFile) {
                    coverageCostFile.inputStream().use { load(it) }
                }
            }
        val population = coveragePopulation
        val millis = costs.getProperty("$population.ms")
        val measuredAt = costs.getProperty("measuredAt") ?: "an unrecorded date"
        if (millis == null) {
            logger.lifecycle(
                "koverVerify: no recorded cost for the '$population' population " +
                    "(${coverageCostFile.name}) — this run is instrumented and takes " +
                    "tens of minutes.",
            )
        } else {
            val minutes = millis.toLong() / 60_000
            logger.lifecycle(
                "koverVerify: the instrumented coverage run of the '$population' population " +
                    "takes about $minutes min (measured $measuredAt; " +
                    "${costs.getProperty("machine") ?: "an unnamed machine"}) — " +
                    "see docs/testing/gate-costs.md",
            )
        }
    }
}

// Same reasoning applies to the HTML report, so it gets a wrapper rather than a
// second copy of the test-task list. Depending on `koverReport` is what puts the
// test tasks in the graph; `:koverHtmlReport` then reuses their execution data.
tasks.register("koverHtml") {
    group = "verification"
    description = "Runs every JVM test task and writes build/reports/kover/html."
    dependsOn("koverReport", ":koverHtmlReport")
}

// Markdown table from the Kover XML report. Depends on koverReport so the XML
// is guaranteed to exist when this task runs. Parses the XML natively using
// javax.xml (available in the Gradle JVM) — no python3 dependency.
//
// The report path arrives as a task *input*, not as `project.rootProject.layout`
// read inside the action. The configuration cache forbids reaching for `project`
// at execution time, and this task did exactly that — so it has failed on every
// invocation since configuration-cache hardening (2026-10-16, CI run 38942680186
// among others). `ci.yml` marks the step `|| true`, so the failure was invisible
// and the coverage table has been missing from the job summary on every run while
// the workflow claimed to report one. The local recipe `just coverage-markdown`
// was broken the same way.
//
// Input over the *directory* rather than the file, deliberately: `@InputFile`
// would fail Gradle's own validation with "file does not exist" whenever the XML
// is absent, which replaces a message that names the fix (":koverReport first")
// with one that does not.
abstract class KoverMarkdownTableTask : DefaultTask() {
    @get:InputFiles
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val reportsDir: ConfigurableFileCollection

    @TaskAction
    fun generate() {
        val xmlFile = reportsDir.singleFile.resolve("report.xml")

        if (!xmlFile.exists()) {
            throw GradleException(
                "kover-markdown-table: ${xmlFile.absolutePath} not found. " +
                    "Run ':koverReport' first.",
            )
        }

        val rows = mutableListOf<ModuleCoverage>()
        val doc =
            javax.xml.parsers.DocumentBuilderFactory
                .newInstance()
                .newDocumentBuilder()
                .parse(xmlFile)

        // Kover may emit <project name="..."> elements. The <counter> elements
        // appear nested inside them. getElementsByTagName finds elements at ANY depth,
        // so we must first check whether <project> elements exist at all; if they do,
        // we read counters per-project rather than globally.
        val projectEls = doc.getElementsByTagName("project")
        if (projectEls.length > 0) {
            for (i in 0 until projectEls.length) {
                val projectEl = projectEls.item(i) as org.w3c.dom.Element
                val name = projectEl.getAttribute("name").ifBlank { "?" }
                val mod = ModuleCoverage(name)
                val counters = projectEl.getElementsByTagName("counter")
                for (j in 0 until counters.length) {
                    updateModuleFromCounter(mod, counters.item(j) as org.w3c.dom.Element)
                }
                rows.add(mod)
            }
        } else {
            // No <project> wrappers: scan all counters in document order and keep the
            // last value of each type — mirrors the Python script's behaviour.
            val total = ModuleCoverage("total")
            val allCounters = doc.getElementsByTagName("counter")
            for (i in 0 until allCounters.length) {
                updateModuleFromCounter(total, allCounters.item(i) as org.w3c.dom.Element)
            }
            rows.add(total)
        }

        printTable(rows)
    }

    private fun updateModuleFromCounter(
        mod: ModuleCoverage,
        el: org.w3c.dom.Element,
    ) {
        val type = el.getAttribute("type")
        if (type !in listOf("LINE", "BRANCH", "INSTRUCTION", "CLASS")) return
        val missed = el.getAttribute("missed").toIntOrNull() ?: 0
        val covered = el.getAttribute("covered").toIntOrNull() ?: 0
        when (type) {
            "LINE" -> {
                mod.lineMissed = missed
                mod.lineCovered = covered
            }

            "BRANCH" -> {
                mod.branchMissed = missed
                mod.branchCovered = covered
            }

            "INSTRUCTION" -> {
                mod.instrMissed = missed
                mod.instrCovered = covered
            }

            "CLASS" -> {
                mod.classMissed = missed
                mod.classCovered = covered
            }
        }
    }

    private fun printTable(rows: List<ModuleCoverage>) {
        // The CLASS column is the one that says WHICH report this is. The
        // percentages alone cannot tell a full report from a partial one: the
        // fast population's report held 4735 classes over 579,002 instructions
        // on 2026-10-23, while the full population's report of 2026-10-22 held
        // 4642 classes over 565,144 — the fast report is not the smaller of
        // the two universes, it is the same one on a tree that grew. A reader
        // who compares "28.7%" with a recorded floor and reads it as a fifth
        // of the codebase has misread the report — and then measures something
        // that was never broken.
        //
        // (The number published before this column existed — 2.82M
        // instructions — was the sum of every INSTRUCTION counter in the XML,
        // so five times the report's own denominator. The percentages were
        // unaffected: the ratio is the same at every level.)
        println(
            "| Module | CLASS (covered/total) | LINE (covered/total) | BRANCH (covered/total) | INSTRUCTION (covered/total) |",
        )
        println("|---|---|---|---|---|")
        for (r in rows) {
            println(
                "| ${r.name} | ${cell(r.classCovered, r.classMissed)} " +
                    "| ${cell(r.lineCovered, r.lineMissed)} " +
                    "| ${cell(r.branchCovered, r.branchMissed)} " +
                    "| ${cell(r.instrCovered, r.instrMissed)} |",
            )
        }
    }

    private fun cell(
        covered: Int,
        missed: Int,
    ): String {
        val total = covered + missed
        if (total == 0) return "—"
        return "$covered/$total (${String.format("%.1f", covered * 100.0 / total)}%)"
    }
}

private data class ModuleCoverage(val name: String) {
    var instrCovered = 0
    var instrMissed = 0
    var lineCovered = 0
    var lineMissed = 0
    var branchCovered = 0
    var branchMissed = 0
    var classCovered = 0
    var classMissed = 0
}

tasks.register<KoverMarkdownTableTask>("koverMarkdownTable") {
    group = "verification"
    description = "Parses build/reports/kover/report.xml and prints a markdown coverage table to stdout."
    // Configuration time, not action time — the same boundary the input exists to
    // enforce. `layout` here is the project's own, resolved while the configuration
    // cache is being written.
    reportsDir.from(layout.buildDirectory.dir("reports/kover"))
    dependsOn("koverReport")
}

// App coverage floors: INSTRUCTION 27% / BRANCH 20% / LINE 27% for the full
// population, and a second set for the fast population.
//
// They live in settings.gradle.kts, and that is not a matter of taste. The
// aggregation plugin registers `:koverXmlReport`, `:koverHtmlReport` and
// `:koverVerify` on the root project and reads its rules from the
// settings-level `kover { reports { verify { } } }` — the root project has no
// Kover extension of its own to configure. The `plugins.withId("org.jetbrains.
// kover") { configure { … } }` block that used to declare them HERE never ran
// at all: probed on 2026-10-22 with a `println` inside it, and the line never
// appeared. So the floors this file declared were never evaluated by anything,
// and the CI step that reads them ("Coverage floors") was green no matter what
// the coverage was.
//
// The floors are also per population now — a fast run measures less coverage
// than a full one — and the population is read from the same `-Ptest.tags`
// property the tests use. See ADR 2026-10-22-ci-fast-only-pr-full-on-schedule.
//
// What stays here is the report READING: the markdown table below renders
// build/reports/kover/report.xml, which is the aggregate the floors above are
// checked against.

// ---------------------------------------------------------------------------
// The source roots inventory
// ---------------------------------------------------------------------------
//
// `config/source-roots.tsv` lists the production source roots the affected-test
// selector reads, and the build CHECKS that file against what the build
// really has: `writeSourceRootsModel` writes the source sets of every module,
// the directories they are compiled from, and which of them hold production
// code, and `scripts/check-source-roots.py` judges the inventory against that
// report.
//
// The judge is a script and not a rule inside a `doLast`: a rule there cannot
// be tested without breaking the build on purpose, and the judge has its own
// tests.
//
// What production code is comes from the source model of the module: a Kotlin
// project compiles a production COMPILATION (the one Kotlin itself calls
// `main`), an Android project compiles a production SOURCE SET (the base one),
// and a module whose kind this collector does not know FAILS the build by
// name.
//
// The collector stays in this file: `build-logic/` is not wired into this
// build yet, so a second build for one task is a bigger change than the task.
//
// The contract, and the reasons behind it, are in
// `docs/decisions/2026-12-05-the-selector-reads-its-source-roots-from-one-inventory.md`.

// The variants of the Android modules, collected while the modules are
// configured: AGP hands the variants out one by one, and the directories a
// variant compiles from are final only when the whole build has been
// configured.
val androidVariants = mutableMapOf<String, MutableList<com.android.build.api.variant.Variant>>()

allprojects {
    plugins.withId("com.android.application") {
        extensions
            .getByType(com.android.build.api.variant.ApplicationAndroidComponentsExtension::class.java)
            .onVariants { variant ->
                androidVariants.getOrPut(project.path) { mutableListOf() }.add(variant)
            }
    }
    plugins.withId("com.android.library") {
        extensions
            .getByType(com.android.build.api.variant.LibraryAndroidComponentsExtension::class.java)
            .onVariants { variant ->
                androidVariants.getOrPut(project.path) { mutableListOf() }.add(variant)
            }
    }
}

// The rows of the model, and the model as the build hands it to the task: a
// property, so the task reads data and not a project.
val collectedRows = mutableListOf<String>()

// The CUSTOM compilations of every module of the build: the roles file names
// them, and a name the build does not have is a leftover.
val collectedCustomCompilations = mutableMapOf<String, MutableSet<String>>()
val sourceRootsModel = objects.property<String>()

// The FIXTURE run writes its model to its own file: the fixtures are modules
// the free build does not have, and their model must not overwrite the model
// of the real build - a model of the fixtures read as the model of the build
// is a report about something else.
val sourceRootsFixtureMode: Boolean =
    providers
        .gradleProperty("sourceRootsFixtures")
        .isPresent

val sourceRootsModelFile: Provider<RegularFile> =
    layout.buildDirectory.file(
        if (sourceRootsFixtureMode) {
            "source-roots/model-fixtures.tsv"
        } else {
            "source-roots/model.tsv"
        },
    )

val rootDirectory = rootProject.projectDir

/** The path of [file] relative to the root project, with `/` separators. */
fun relativePathOf(file: File): String =
    rootDirectory
        .toPath()
        .relativize(file.toPath())
        .toString()
        .replace(File.separatorChar, '/')

/** The directories an Android variant compiles its code from. */
fun variantDirectories(
    module: Project,
    variant: com.android.build.api.variant.Component,
): Set<String> {
    val buildDirectory =
        module.layout.buildDirectory
            .get()
            .asFile
    val directories = mutableSetOf<String>()
    listOfNotNull(variant.sources.java, variant.sources.kotlin).forEach { source ->
        val compiled =
            try {
                source.all.get()
            } catch (failure: Exception) {
                throw GradleException(
                    "${module.path} / ${variant.name}: the build does not say which " +
                        "directories the variant compiles from",
                    failure,
                )
            }
        compiled.forEach { directory ->
            // A GENERATED directory is not a source a developer writes.
            if (directory.asFile.absolutePath.startsWith(buildDirectory.absolutePath + File.separator)) {
                return@forEach
            }
            directories += relativePathOf(directory.asFile)
        }
    }
    return directories
}

/**
 * The source sets of an Android module that hold production code.
 *
 * AGP compiles a VARIANT from the base source set PLUS the directories of the
 * variant itself, so the source sets a build ships are the ones at least one
 * VARIANT compiles from - the base one, the build type ones, the flavor ones
 * and the variant ones.
 *
 * The name of such a source set is not spelled out here: the build says which
 * ones it is. A source set no variant compiles from - the test ones - holds
 * test code, and a rule that guessed from the name would be wrong in the next
 * build.
 */
fun androidProductionSourceSets(
    module: Project,
    directories: Map<String, Set<String>>,
): Map<String, Set<String>> {
    val variants = androidVariants[module.path].orEmpty()
    if (variants.isEmpty()) {
        throw GradleException(
            "${module.path} applies an Android plugin, but the build declares no variant for it",
        )
    }
    // A source set and the VARIANTS that compile it: the map keeps the
    // variants, so a source set that two classifications meet in can be
    // named with them.
    val production = sortedMapOf<String, MutableSet<String>>()
    variants.forEach { variant ->
        val compiled = variantDirectories(module, variant)
        directories.forEach { (name, dirs) ->
            if (dirs.isEmpty()) {
                return@forEach
            }
            // The source set takes part in the variant when the variant
            // compiles from one of its directories.
            if (dirs.any { directory -> directory in compiled }) {
                production.getOrPut(name) { mutableSetOf() } += variant.name
            }
        }
    }
    return production
}

// The roles of the custom compilations, read from the file that writes them
// down: a module path, a compilation name, and the role — production or test.
//
// The file is read through the provider API, so the configuration cache knows
// that the build depends on it: a change to the roles is a change to the
// build, not a change nobody sees.
val compilationRoles: Map<String, Map<String, String>> =
    run {
        val file = layout.projectDirectory.file("config/source-roots-compilations.tsv")
        val text =
            try {
                providers.fileContents(file).asText.get()
            } catch (failure: Exception) {
                throw GradleException(
                    "config/source-roots-compilations.tsv cannot be read (${failure.message}) — " +
                        "the roles of the custom compilations are written down there",
                    failure,
                )
            }
        val roles = mutableMapOf<String, MutableMap<String, String>>()
        text.lineSequence().forEachIndexed { index, raw ->
            val line = raw.trim()
            if (line.isEmpty() || line.startsWith("#")) {
                return@forEachIndexed
            }
            val fields = line.split("\t").map { it.trim() }
            if (fields.size != 3) {
                throw GradleException(
                    "config/source-roots-compilations.tsv line ${index + 1}: expected three " +
                        "tab-separated fields (module, compilation, role), got ${fields.size}",
                )
            }
            val module = fields[0]
            val compilation = fields[1]
            val role = fields[2]
            if (module.isEmpty()) {
                throw GradleException(
                    "config/source-roots-compilations.tsv line ${index + 1}: the module is empty",
                )
            }
            if (!module.startsWith(":")) {
                throw GradleException(
                    "config/source-roots-compilations.tsv line ${index + 1}: the module must be " +
                        "a Gradle path like `:shared`, got `$module`",
                )
            }
            if (compilation.isEmpty()) {
                throw GradleException(
                    "config/source-roots-compilations.tsv line ${index + 1}: $module names no " +
                        "compilation",
                )
            }
            if (role != "production" && role != "test") {
                throw GradleException(
                    "config/source-roots-compilations.tsv line ${index + 1}: the role of " +
                        "$module / $compilation is `$role` — it is `production` or `test`",
                )
            }
            val moduleRoles = roles.getOrPut(module) { mutableMapOf() }
            if (moduleRoles.containsKey(compilation)) {
                throw GradleException(
                    "config/source-roots-compilations.tsv line ${index + 1}: $module / " +
                        "$compilation is declared twice",
                )
            }
            moduleRoles[compilation] = role
        }
        roles
    }

/** What the build says about one module: its source sets and their directories. */
fun collectModule(module: Project) {
    val buildDirectory =
        module.layout.buildDirectory
            .get()
            .asFile
    val directories = sortedMapOf<String, MutableSet<String>>()
    // A source set and the COMPILATIONS that classify it: the maps keep the
    // compilations, so a source set that two classifications meet in can be
    // named with them.
    val production = sortedMapOf<String, MutableSet<String>>()
    val testSets = sortedMapOf<String, MutableSet<String>>()
    // The CUSTOM compilations of this module: the ones Kotlin does not call
    // `main` or `test`. Their roles are written down in the roles file.
    val customCompilations = mutableSetOf<String>()

    fun record(
        name: String,
        dirs: Iterable<File>,
    ) {
        val known = directories.getOrPut(name) { mutableSetOf() }
        dirs.forEach { dir ->
            // A GENERATED directory is not a source a developer writes: the
            // inventory maps the sources. A directory that is not there yet IS
            // named: the build declares it, and the judge asks the checkout
            // whether it holds code.
            if (dir.absolutePath.startsWith(buildDirectory.absolutePath + File.separator)) {
                return@forEach
            }
            val path = relativePathOf(dir)
            // The model lists the directories of a source set comma-separated,
            // so a directory with a comma cannot be named in it. The build says
            // so instead of writing a model that cannot be read back.
            if (path.contains(',')) {
                throw GradleException(
                    "${module.path} / $name compiles from '$path', and a directory " +
                        "with a comma cannot be named in the model",
                )
            }
            known += path
        }
    }

    // The files a set of directories HOLDS. A directory the build generates
    // holds no code a developer wrote: the inventory maps the sources, and a
    // generated directory is not one of them.
    fun sourcesIn(dirs: Iterable<File>): List<String> {
        val generated = buildDirectory.absolutePath + File.separator
        val files = mutableListOf<String>()
        dirs.forEach { dir ->
            if (!dir.isDirectory || dir.absolutePath.startsWith(generated)) {
                return@forEach
            }
            dir
                .walkTopDown()
                .filter { it.isFile }
                .forEach { file -> files += relativePathOf(file) }
        }
        return files
    }

    // The kind of the module — and with it the model that says what the
    // production code of the module is. The kind is read from the plugin the
    // module applies, and a module whose model is not one of the three below
    // is refused by name: a module the collector does not understand must not
    // pass as a module without production code.
    val isAndroid =
        module.plugins.hasPlugin("com.android.application") ||
            module.plugins.hasPlugin("com.android.library")
    val isMultiplatform = module.plugins.hasPlugin("org.jetbrains.kotlin.multiplatform")
    val isJvm = module.plugins.hasPlugin("org.jetbrains.kotlin.jvm")
    val kotlin = module.extensions.findByType(KotlinProjectExtension::class.java)

    when {
        isAndroid -> {
            // AGP's source sets are NOT in the Kotlin extension — a Kotlin-only
            // reading of the model would miss the Android app.
            val android =
                module.extensions.findByType(ApplicationExtension::class.java)
                    ?: module.extensions.findByType(LibraryExtension::class.java)
                    ?: throw GradleException(
                        "${module.path} applies an Android plugin, but the build reports " +
                            "no Android extension for it",
                    )
            android.sourceSets?.forEach { sourceSet ->
                record(sourceSet.name, sourceSet.java.directories.map { module.file(it) })
                record(sourceSet.name, sourceSet.kotlin.directories.map { module.file(it) })
            }
            androidProductionSourceSets(module, directories).forEach { (name, variants) ->
                production.getOrPut(name) { mutableSetOf() } += variants
            }
        }

        isMultiplatform || isJvm -> {
            // Production source sets are the build's own answer: the source
            // sets of the compilation Kotlin calls `main` — for a
            // multiplatform module that is the whole platform chain, for a JVM
            // module the source set `main`. A source set the build compiles
            // into a test is not production.
            //
            // A compilation with another NAME is a CUSTOM one, and the name
            // says nothing: `dev` is production code in one module and test
            // code in the next. Its role is written down in
            // config/source-roots-compilations.tsv, and a custom compilation
            // that file does not name FAILS the build by name.
            val targets: List<KotlinTarget> =
                when (kotlin) {
                    is KotlinMultiplatformExtension -> kotlin.targets.toList()
                    is KotlinSingleTargetExtension<*> -> listOf(kotlin.target)
                    else -> emptyList()
                }
            val roles = compilationRoles[module.path].orEmpty()

            fun setsOf(compilation: KotlinCompilation<*>): List<String> =
                compilation.allKotlinSourceSets.map { it.name }

            /** The source sets of [compilation], classified by [compilation]. */
            fun classify(
                sets: List<String>,
                compilation: String,
                into: MutableMap<String, MutableSet<String>>,
            ) {
                sets.forEach { set ->
                    into.getOrPut(set) { mutableSetOf() } += compilation
                }
            }

            // The PLATFORM targets classify. A source set they compile into
            // production code is production; a source set they compile into a
            // test is test code.
            targets
                .filter { it.platformType != KotlinPlatformType.common }
                .flatMap { it.compilations }
                .forEach { compilation ->
                    when (compilation.name) {
                        KotlinCompilation.MAIN_COMPILATION_NAME -> {
                            classify(setsOf(compilation), compilation.name, production)
                        }

                        KotlinCompilation.TEST_COMPILATION_NAME -> {
                            classify(setsOf(compilation), compilation.name, testSets)
                        }

                        else -> {
                            customCompilations += compilation.name
                            val role =
                                roles[compilation.name]
                                    ?: throw GradleException(
                                        "${module.path} / ${compilation.name}: a custom compilation " +
                                            "nobody classified — write its role (production or test) " +
                                            "into config/source-roots-compilations.tsv",
                                    )
                            val sets = setsOf(compilation)
                            if (role == "production") {
                                classify(sets, compilation.name, production)
                            } else {
                                classify(sets, compilation.name, testSets)
                            }
                        }
                    }
                }

            // A source set that is production code AND test code is
            // classified TWICE OVER. The inventory has one flag for a source
            // set, and a collector that quietly prefers production turns the
            // ambiguity into a decision — and maps code the build does not
            // ship. The build says so by name instead.
            val ambiguous = production.keys.filter { it in testSets }
            if (ambiguous.isNotEmpty()) {
                val detail =
                    ambiguous.joinToString("; ") { set ->
                        "$set — production " +
                            "(${production.getValue(set).sorted().joinToString(", ")}) and test " +
                            "(${testSets.getValue(set).sorted().joinToString(", ")})"
                    }
                throw GradleException(
                    "${module.path}: the source sets are classified twice over: $detail — " +
                        "a source set is either production code or test code, and the " +
                        "inventory has one flag for it",
                )
            }

            // The METADATA target is checked SEPARATELY: it compiles the
            // shared source sets, and it must not classify them by itself. A
            // shared source set the platform targets do not classify is a
            // source set nobody mapped, and the build says so by name instead
            // of letting the inventory miss it in silence.
            targets
                .filter { it.platformType == KotlinPlatformType.common }
                .flatMap { it.compilations }
                .forEach { compilation ->
                    val sets = setsOf(compilation)
                    val unclassified =
                        sets.filter { !production.containsKey(it) && !testSets.containsKey(it) }
                    if (unclassified.isNotEmpty()) {
                        throw GradleException(
                            "${module.path}: the metadata target compiles " +
                                "${unclassified.joinToString(", ")}, and no platform target " +
                                "classifies it — declare the role of the compilation " +
                                "${compilation.name} in config/source-roots-compilations.tsv",
                        )
                    }
                    val expected =
                        when (compilation.name) {
                            KotlinCompilation.MAIN_COMPILATION_NAME -> "production"
                            KotlinCompilation.TEST_COMPILATION_NAME -> "test"
                            else -> roles[compilation.name]
                        }
                    if (expected != null) {
                        val wrong =
                            sets.filter { set ->
                                if (expected == "production") {
                                    !production.containsKey(set)
                                } else {
                                    production.containsKey(set)
                                }
                            }
                        if (wrong.isNotEmpty()) {
                            throw GradleException(
                                "${module.path}: the metadata target compiles " +
                                    "${wrong.joinToString(", ")} as $expected code, and the " +
                                    "platform targets say otherwise",
                            )
                        }
                    }
                }
        }

        module.plugins.hasPlugin("java") -> {
            throw GradleException(
                "${module.path} is a Java module, and the source roots inventory reads " +
                    "the source models of Kotlin Multiplatform, Kotlin/JVM and AGP modules " +
                    "only — a Java module is a module the inventory cannot map",
            )
        }

        kotlin != null -> {
            throw GradleException(
                "${module.path} applies a Kotlin plugin this collector does not know, " +
                    "and the source roots inventory reads the source models of Kotlin " +
                    "Multiplatform, Kotlin/JVM and AGP modules only",
            )
        }

        else -> {
            // A module with no source model of its own — the container of
            // another module. It has to be visible anyway: it is a module of
            // the build, and the inventory has to say whether it maps it or
            // excludes it.
        }
    }

    // The source sets of the Kotlin extension, in every module that has one —
    // including an Android module, where the Kotlin plugin contributes the
    // source sets of the variant test compilations. They are read AFTER the
    // production is decided: a compilation can bring a source set with it,
    // and a source set the build has but the report does not name is a hole
    // in the report.
    kotlin?.sourceSets?.forEach { sourceSet ->
        record(sourceSet.name, sourceSet.kotlin.srcDirs)
    }

    // The JAVA directories of the module. A Kotlin/JVM module compiles Java
    // sources too, and they live in directories of their own: `src/main/java`
    // and `src/test/java` are roots of the SAME source set as
    // `src/main/kotlin` and `src/test/kotlin`.
    //
    // The Java plugin is the source of truth for them. The Kotlin plugin
    // MIRRORS the Java directories into its own source set — so the model
    // would carry them anyway — but a mirroring of another plugin is a
    // convention of that plugin, not a fact of this build, and the fact is
    // read from the plugin that owns the directories.
    //
    // The model has ONE source set for a source set of the build, so the Java
    // directories are recorded INTO the source set of the same name: a Java
    // directory and a Kotlin directory of one source set are one root, not
    // two.
    //
    // An Android module is left out: AGP has a source model of its own, and
    // its Java source sets are not the source sets the build compiles from.
    if (!isAndroid && module.plugins.hasPlugin("java")) {
        val java = module.extensions.findByType(JavaPluginExtension::class.java)
        java?.sourceSets?.forEach { sourceSet ->
            // A Java source set the Kotlin model does not have is a source set
            // of another model: it is not merged into anything.
            if (sourceSet.name !in directories) {
                // FAIL CLOSED. A source set that holds NOTHING is not a hole:
                // there is no code in it to miss, and a source set nobody
                // filled in is not production code. A source set that holds
                // SOURCES is code the build compiles and the model does not
                // name — and a model that does not name it is a hole in the
                // inventory: the selector would stop seeing the production
                // code of the module, and the failure of that is a SMALLER
                // selection, not a red build.
                //
                // The build says so by name instead of skipping it in
                // silence. Carrying such a source set is a decision of its
                // own: its role — production or test — has to be written
                // down, the way the role of a custom compilation is.
                val sources = sourcesIn(sourceSet.java.srcDirs)
                if (sources.isNotEmpty()) {
                    val shown = sources.take(5).joinToString(", ")
                    val more = if (sources.size > 5) " (+${sources.size - 5} more)" else ""
                    throw GradleException(
                        "${module.path} / ${sourceSet.name}: a Java source set the Kotlin model " +
                            "does not have, and it holds sources — $shown$more. The build " +
                            "compiles code the source roots model does not name; give the source " +
                            "set a role in the model, or remove its sources.",
                    )
                }
                return@forEach
            }
            record(sourceSet.name, sourceSet.java.srcDirs)
        }
    }

    collectedCustomCompilations[module.path] = customCompilations

    val moduleDirectory = relativePathOf(module.projectDir).ifEmpty { "." }
    if (directories.isEmpty()) {
        collectedRows += "${module.path}\t$moduleDirectory\t-\t-\t-"
    } else {
        directories.forEach { (name, dirs) ->
            val flag = if (production.containsKey(name)) "yes" else "no"
            val listed = if (dirs.isEmpty()) "-" else dirs.sorted().joinToString(",")
            collectedRows += "${module.path}\t$moduleDirectory\t$name\t$flag\t$listed"
        }
    }
}

/** SERIALIZE: the report the judge reads — the rows of the model, with a header. */
fun modelText(rows: List<String>): String =
    buildString {
        append("# The source sets of the build, as the build declares them.\n")
        append("# Written by the Gradle task `writeSourceRootsModel`.\n")
        append("# module\tdirectory\tsource set\tproduction\tdirectories\n")
        rows.forEach { row -> append(row).append('\n') }
    }

// The report is taken when EVERY build script has run: a module's source sets
// are not final before the other modules have had their say. The callback runs
// while the build is still CONFIGURING, so what it collects is stored in the
// configuration cache entry like any other configuration result — measured by
// `scripts/verify-source-roots-configuration-cache.py`.
gradle.projectsEvaluated {
    rootProject.allprojects
        .sortedBy { it.path }
        .forEach { module -> collectModule(module) }
    // The roles file is a CONTRACT and not an allowlist: every entry names a
    // custom compilation the build really has, and a name the build does
    // not have is a leftover of a compilation that is gone.
    compilationRoles.forEach { (module, roles) ->
        val custom = collectedCustomCompilations[module]
        if (custom == null) {
            // A module behind a flag (`:pro`, the fixtures) is not in this
            // build, and the build that has it judges it.
            val directory = rootDirectory.resolve(module.removePrefix(":").replace(":", "/"))
            if (directory.isDirectory) {
                return@forEach
            }
            throw GradleException(
                "config/source-roots-compilations.tsv: $module is not a module of this build — " +
                    "the roles of its compilations are a leftover",
            )
        }
        roles.forEach { (compilation, _) ->
            if (compilation !in custom) {
                throw GradleException(
                    "config/source-roots-compilations.tsv: $module / $compilation is not a custom " +
                        "compilation of this build — the role is a leftover",
                )
            }
        }
    }
    sourceRootsModel.set(modelText(collectedRows))
}

// The coverage denominator follows live project dependencies and the already
// collected source-set model, including plugin-created Android test tasks.
// The verifier runs independently of the expensive instrumented test suite.
abstract class VerifyCoverageTaskList : DefaultTask() {
    @get:Input
    abstract val denominator: SetProperty<String>

    @get:Input
    abstract val measured: SetProperty<String>

    @get:Input
    abstract val requiredTests: MapProperty<String, List<String>>

    @get:Input
    abstract val testRoots: MapProperty<String, List<String>>

    @get:Internal
    abstract val checkout: DirectoryProperty

    @get:InputFiles
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val testSources: ConfigurableFileCollection

    @TaskAction
    fun verify() {
        val root = checkout.get().asFile
        val measuredTests = measured.get()
        val missing =
            denominator.get().flatMap { module ->
                val hasSources =
                    testRoots.get().getValue(module).any { directory ->
                        root.resolve(directory).walkTopDown().any { it.isFile && it.extension in setOf("kt", "java") }
                    }
                if (!hasSources) {
                    emptyList()
                } else {
                    val required = requiredTests.get().getValue(module)
                    if (required.isEmpty()) listOf("$module (no test task)") else required - measuredTests
                }
            }
        check(missing.isEmpty()) {
            "koverReport does not run tests of projects in the coverage denominator: ${missing.sorted()}"
        }
        logger.lifecycle(
            "Coverage task list: measured ${measured.get().sorted()}, denominator ${denominator.get().sorted()}",
        )
    }
}

fun Task.testsIn(module: Project): Set<Test> {
    val pending = ArrayDeque<Task>()
    val visited = mutableSetOf<Task>()
    val tests = mutableSetOf<Test>()
    pending.add(this)
    while (pending.isNotEmpty()) {
        val task = pending.removeFirst()
        if (!visited.add(task)) continue
        if (task is Test && task.enabled) tests += task
        pending.addAll(task.taskDependencies.getDependencies(task).filter { it.project == module })
    }
    return tests
}

gradle.projectsEvaluated {
    tasks.register<VerifyCoverageTaskList>("verifyCoverageTaskList") {
        group = "verification"
        description = "Checks the coverage measurement against the live Gradle model."
        val report = rootProject.tasks.named("koverReport").get()
        val declared = report.taskDependencies.getDependencies(report)
        check(declared.any { it.path == ":koverXmlReport" && it.enabled }) {
            "koverReport does not write the XML report"
        }
        val testDependencies = declared.filter { it.path != ":koverXmlReport" }
        val reportTests = testDependencies.associateWith { it.testsIn(it.project) }
        val stale = reportTests.filterValues { it.isEmpty() }.keys
        check(stale.isEmpty()) { "koverReport does not run tests through declared tasks: ${stale.map { it.path }}" }
        val measuredModules = testDependencies.map { it.project.path }.toSet()
        check(measuredModules.isNotEmpty()) { "koverReport has no enabled test tasks" }
        val skipProjects = gradle.extra["coverage.skippedProjects"] as Provider<*>
        val skipped = (skipProjects.get() as Set<*>).map { it.toString() }.toSet()
        val modules = rootProject.allprojects.associateBy { it.path }
        val pending = ArrayDeque<String>()
        pending.addAll(measuredModules)
        pending.addAll(modules.values.filter { it.plugins.hasPlugin("com.android.application") }.map { it.path })
        val built = mutableSetOf<String>()
        while (pending.isNotEmpty()) {
            val path = pending.removeFirst()
            if (!built.add(path)) continue
            val module = modules.getValue(path)
            pending.addAll(
                module.configurations
                    .filterNot { it.name.startsWith("kover", ignoreCase = true) }
                    .flatMap { configuration ->
                        configuration.allDependencies.withType<ProjectDependency>().map { it.path }
                    },
            )
        }
        val roots =
            collectedRows.groupBy { it.substringBefore('\t') }.mapValues { (_, rows) ->
                rows
                    .map { it.split('\t') }
                    .filter { it[3] == "no" && it[4] != "-" }
                    .flatMap { it[4].split(',') }
                    .distinct()
            }
        val scope = built - skipped - ":"
        denominator.set(scope)
        measured.set(
            reportTests.values
                .flatten()
                .map { it.path }
                .toSet(),
        )
        requiredTests.set(
            scope.associateWith { path ->
                val tests =
                    modules
                        .getValue(path)
                        .tasks
                        .withType<Test>()
                        .toList()
                // A separately filtered task over the same compiled suite (e.g.
                // architecture tests) does not replace the suite's regular task.
                val suites = tests.groupBy { it.testClassesDirs.files }
                suites.values
                    .flatMap { suite ->
                        val regular = suite.filter { it.filter.includePatterns.isEmpty() }
                        (regular.ifEmpty { suite }).map { it.path }
                    }.sorted()
            },
        )
        testRoots.set(roots)
        checkout.set(rootProject.layout.projectDirectory)
        testSources.from(roots.values.flatten().map { rootDirectory.resolve(it) })
    }
}

// Inspect the final Test configuration, including module and plugin overrides.
abstract class VerifyTestContract : DefaultTask() {
    @get:Input
    abstract val findings: ListProperty<String>

    @get:Input
    abstract val counts: MapProperty<String, Int>

    @get:Optional
    @get:OutputFile
    abstract val verdictFile: RegularFileProperty

    init {
        counts.convention(emptyMap())
        outputs.upToDateWhen { false }
    }

    @TaskAction
    fun verify() {
        val errors = findings.get()
        verdictFile.orNull?.asFile?.let { file ->
            file.parentFile.mkdirs()
            val verdict =
                mapOf("passed" to errors.isEmpty(), "blocking_errors" to errors, "findings" to errors) + counts.get()
            file.writeText(JsonOutput.toJson(verdict))
        }
        check(errors.isEmpty()) { errors.joinToString("\n") }
        logger.lifecycle("$name: all configured Test tasks satisfy the contract")
    }
}

gradle.projectsEvaluated {
    tasks.register<VerifyTestContract>("verifyTestMemoryBudget") {
        group = "verification"
        val problems = mutableListOf<String>()
        var taskCount = 0
        rootProject.subprojects.forEach { module ->
            val key = module.path.removePrefix(":").replace(':', '.')
            val heap = memoryBudget.getProperty("test.heap.module.$key")
            val forks = memoryBudget.getProperty("test.forks.module.$key")?.toInt() ?: 1
            val testTasks = module.tasks.withType<Test>().toList()
            taskCount += testTasks.size
            val hasTestSources =
                collectedRows.any { row ->
                    val fields = row.split('\t')
                    fields[0] == module.path && fields[3] == "no" && fields[4] != "-" &&
                        fields[4].split(',').any { path ->
                            rootDirectory.resolve(path).walkTopDown().any {
                                it.isFile &&
                                    it.extension in setOf("kt", "java")
                            }
                        }
                }
            if (testTasks.isNotEmpty() && hasTestSources && heap == null) {
                problems += "${module.path}: missing test.heap.module.$key in the memory budget"
            }
            testTasks.forEach { test ->
                val expectedHeap = heap ?: defaultTestHeap
                if (test.maxHeapSize != expectedHeap) {
                    problems += "${test.path}: heap ${test.maxHeapSize}, expected $expectedHeap"
                }
                if (test.maxParallelForks > forks) {
                    problems += "${test.path}: ${test.maxParallelForks} forks exceed budget $forks"
                }
            }
        }
        if (taskCount == 0) problems += "The build model declares no Test tasks"
        findings.set(problems)
    }
}

gradle.projectsEvaluated {
    tasks.register<VerifyTestContract>("verifyTestExternalInputs") {
        group = "verification"
        val problems = mutableListOf<String>()
        var taskCount = 0
        var pathProperties = 0
        var checkedRoots = 0
        rootProject.subprojects.forEach { module ->
            val modulePath = module.projectDir.toPath()
            module.tasks.withType<Test>().forEach { test ->
                taskCount++
                test.extra.properties.filterKeys { it.startsWith("externalTestPath.") }.forEach { (key, declared) ->
                    val property = key.removePrefix("externalTestPath.")
                    if (test.systemProperties[property]?.toString() != declared) {
                        problems += "${test.path}: $property overrides its declared external test input"
                    }
                }
                test.systemProperties.forEach { (property, raw) ->
                    val value = raw.toString()
                    val segments = value.split(File.pathSeparator).map(::File)
                    val paths = if (segments.all { it.isAbsolute }) segments else listOf(File(value))
                    // Path-valued properties use an absolute path or a list of
                    // absolute paths. URI and other scalar values are not paths.
                    val pathProperty = paths.all { it.isAbsolute }
                    if (pathProperty) pathProperties++
                    val external = pathProperty && paths.any { !it.toPath().normalize().startsWith(modulePath) }
                    if (external) checkedRoots++
                    if (external &&
                        (
                            !test.extra.has("externalTestPath.$property") ||
                                test.extra["externalTestPath.$property"] != value
                        )
                    ) {
                        problems += "${test.path}: $property must declare its external input with externalTestPath"
                    }
                }
            }
        }
        if (taskCount == 0) problems += "The build model declares no Test tasks"
        counts.set(mapOf("checked_roots" to checkedRoots, "path_properties" to pathProperties))
        verdictFile.set(rootProject.layout.buildDirectory.file("test-task-model/external-inputs-verdict.json"))
        findings.set(problems)
    }
}

// Export only build-owned facts. The profile registry and historical result
// policies stay in the Python readers. Associate a Test with the compilation
// whose classes it actually executes, including separately filtered tasks.
fun testTaskModel(): String =
    buildString {
        append(
            "# task-model-v1: path, kind, enabled, reports, roots, includes, excludes, filter-in, filter-out\n",
        )
        rootProject.allprojects.sortedBy { it.path }.forEach { module ->
            append("${module.path}\tproject\ttrue\t\t\t\t\t\t\n")
            val sourceSets = collectedRows.map { it.split('\t') }.filter { it[0] == module.path && it[3] == "no" }
            val rootsBySet = sourceSets.associate { it[2] to it[4].split(',').filter { path -> path != "-" } }
            rootsBySet.forEach { (name, roots) ->
                append("${module.path}#$name\tsource\ttrue\t\t${roots.sorted().joinToString(",")}\t\t\t\t\n")
            }
            val kotlin = module.extensions.findByType(KotlinProjectExtension::class.java)
            val targets =
                when (kotlin) {
                    is KotlinMultiplatformExtension -> kotlin.targets.toList()
                    is KotlinSingleTargetExtension<*> -> listOf(kotlin.target)
                    else -> emptyList()
                }
            val compilations =
                targets.flatMap { it.compilations }.filter {
                    it.target.platformType !=
                        KotlinPlatformType.common
                }
            val android = androidVariants[module.path].orEmpty()
            val androidRoots =
                android
                    .mapNotNull { variant ->
                        val test =
                            (variant as? com.android.build.api.variant.HasUnitTest)?.unitTest ?: return@mapNotNull null
                        variant.computeTaskName("test", "UnitTest") to variantDirectories(module, test)
                    }.toMap()
            val testTasks = module.tasks.withType<Test>().toList()
            val rootsByTask =
                testTasks.associateWith { test ->
                    val classes = test.testClassesDirs.files
                    val roots =
                        compilations
                            .filter { compilation ->
                                compilation.output.classesDirs.files
                                    .any { it in classes }
                            }.flatMap { compilation ->
                                compilation.allKotlinSourceSets.flatMap { rootsBySet[it.name].orEmpty() }
                            }.toSet()
                    val allRoots = roots + androidRoots[test.name].orEmpty()
                    check(allRoots.isNotEmpty() || classes.isEmpty() || !test.enabled) {
                        "${test.path}: no source roots of a live compilation match the test class directories $classes"
                    }
                    allRoots
                }

            fun row(
                task: Task,
                kind: String,
                reports: Set<String>,
                roots: Set<String>,
                test: Test? = null,
            ) {
                val fields =
                    listOf(
                        task.path,
                        kind,
                        task.enabled.toString(),
                        reports.sorted().joinToString(","),
                        roots.sorted().joinToString(","),
                        test
                            ?.includes
                            .orEmpty()
                            .sorted()
                            .joinToString(","),
                        test
                            ?.excludes
                            .orEmpty()
                            .sorted()
                            .joinToString(","),
                        test
                            ?.filter
                            ?.includePatterns
                            .orEmpty()
                            .sorted()
                            .joinToString(","),
                        test
                            ?.filter
                            ?.excludePatterns
                            .orEmpty()
                            .sorted()
                            .joinToString(","),
                    )
                append(fields.joinToString("\t")).append('\n')
            }

            fun reports(test: Test) =
                if (test.reports.junitXml.required
                        .get()
                ) {
                    setOf(
                        relativePathOf(
                            test.reports.junitXml.outputLocation
                                .get()
                                .asFile,
                        ),
                    )
                } else {
                    emptySet()
                }
            testTasks.sortedBy { it.path }.forEach { test ->
                row(test, "jvm", reports(test), rootsByTask.getValue(test), test)
            }
            // AGP's test lifecycle refers to the enabled unit test tasks of its variants.
            val aggregate = module.tasks.findByName("test")
            if (aggregate != null && aggregate !is Test) {
                val children = aggregate.testsIn(module)
                row(
                    aggregate,
                    "jvm",
                    children.flatMap(::reports).toSet(),
                    children.flatMap { rootsByTask.getValue(it) }.toSet(),
                )
            }
            android.forEach { variant ->
                val device = (variant as? com.android.build.api.variant.HasAndroidTest)?.androidTest ?: return@forEach
                val task =
                    module.tasks.findByName(variant.computeTaskName("connected", "AndroidTest")) ?: return@forEach
                row(task, "device", emptySet(), variantDirectories(module, device))
            }
        }
    }

gradle.projectsEvaluated {
    tasks.register("writeTestTaskModel") {
        group = "verification"
        val model = testTaskModel()
        val destination = rootProject.layout.buildDirectory.file("test-task-model/model.tsv")
        inputs.property("model", model)
        outputs.file(destination)
        outputs.upToDateWhen { false }
        doLast {
            destination.get().asFile.apply {
                parentFile.mkdirs()
                writeText(model)
            }
        }
    }
}

val writeSourceRootsModel =
    tasks.register("writeSourceRootsModel") {
        group = "verification"
        description = "Writes the source sets of the build for the source roots inventory."
        val model = sourceRootsModel
        val modelFile = sourceRootsModelFile
        outputs.file(modelFile)
        // The model is a REPORT, not an artifact: it is rewritten every time, so
        // a file left over from an earlier build can never be read as the build's
        // answer.
        outputs.upToDateWhen { false }
        doLast {
            val file = modelFile.get().asFile
            file.parentFile.mkdirs()
            file.writeText(model.get())
        }
    }

val verifySourceRootsInventory =
    tasks.register<Exec>("verifySourceRootsInventory") {
        group = "verification"
        description = "Checks the source roots inventory against the build."
        dependsOn(writeSourceRootsModel)
        val modelFile = sourceRootsModelFile
        val judge = rootDir.resolve("scripts/check-source-roots.py")
        workingDir(rootDir)
        // The judge runs WITHOUT `--quiet`: its verdict says what was checked —
        // including the production source sets that hold no code and need no
        // root. An absent root has to be a checked fact, and the log is where
        // the check is shown.
        commandLine("python3", judge.path, "--model", modelFile.get().asFile.path)
    }
