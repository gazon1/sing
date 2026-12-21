import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.RegularFile
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.CacheableTask
import org.gradle.api.tasks.PathSensitivity
import org.gradle.process.CommandLineArgumentProvider
import org.gradle.process.ExecOperations
import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import java.io.File
import java.io.IOException
import java.io.StringReader
import java.util.Properties
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import java.time.Duration as JavaDuration

plugins {
    alias(libs.plugins.kotlinMultiplatform)
    id("com.android.kotlin.multiplatform.library")
    alias(libs.plugins.composeMultiplatform)
    alias(libs.plugins.composeCompiler)
    alias(libs.plugins.kotlinxSerialization)
    // Koin Compiler Plugin — validates classic DSL (single { ... }) at compile time.
    // No @Single/@Factory annotations needed; koin-annotations 4.x is incompatible (see AGENTS.md).
    id("io.insert-koin.compiler.plugin")
    alias(libs.plugins.detekt)
}

koinCompiler {
    // The detector is a raw text match. This module's *test* sources build Koin
    // applications for graph tests and name the entry point in one check, which the
    // plugin reads as an aggregator and turns into a forced full-graph re-run on every
    // build. A test compilation is not an aggregator, so that re-run is off here. The
    // production entry point lives in the launch modules, not in this library.
    // Per-module compileSafety stays on.
    //
    // The non-incremental edit is a different cause: the in-process execution
    // strategy on a KMP module (KT-62686), not this flag. See ADR
    // 2026-11-05-the-koin-plugin-forced-the-aggregator-compile-to-rerun.
    strictSafety = false
    strictSafetyForceOff = true
}

// ── The Pkl configuration codegen (#3665) ──────────────────────────────────
//
// Pkl ships an official Gradle plugin (`org.pkl-lang`) that evaluates the
// configuration modules and runs the official Kotlin code generator over them.
// The plugin registers the generated Kotlin into a JVM `SourceSet` and fails
// at CONFIGURATION time when there is none — and in this build there is none:
// `:shared` is a Kotlin Multiplatform module, the Kotlin Multiplatform plugin
// refuses the `java` plugin outright ("'java' Plugin Incompatible with
// 'org.jetbrains.kotlin.multiplatform' Plugin"), and the source roots
// inventory refuses a plain Java module as well.
//
// So the official PLUGIN does not fit this build, but the official CODE
// GENERATOR does: `org.pkl.codegen.kotlin.Main` turns a Pkl module into plain
// Kotlin, and plain Kotlin is what `commonMain` compiles — for the Android
// target and for the JVM Desktop one, out of ONE generated directory.
//
// What is left is an adapter of a few lines: a build-time configuration that
// holds the Pkl tools, a task that runs the official generator over the
// configuration modules, and the registration of the generated directory as a
// source directory of `commonMain`. Nothing of Pkl reaches an application
// artifact — the tools sit on the classpath of the TASK, not of a compilation.
val pklCodegen by configurations.creating {
    isCanBeConsumed = false
    isCanBeResolved = true
}

// The configuration modules of the application, and the three artifacts the
// pipeline produces. All of them are under `build/` — nothing generated is
// ever committed, and a clean checkout builds the configuration from the Pkl
// modules alone.
//
//   types/   the Kotlin the official generator writes: the SHAPE of the
//            configuration;
//   .json    the evaluated module: the VALUES of the configuration;
//   values/  the Kotlin that carries the values: the CHANNEL between them.
//
// The directory and the output root can be pointed elsewhere by a build
// property, and the reason is the FINGERPRINT check: the contract of the
// environment allowlist is that a changed approved value re-runs the
// evaluation, and a contract that can only be checked against the PRODUCTION
// allowlist is not checkable at all — the production allowlist is empty on
// purpose. The check therefore runs the real tasks against a temporary
// configuration and a temporary allowlist, and the properties are how it
// points the build at them. The defaults are the production paths, so a
// build that says nothing about them is the production build.
val appConfigConfigDir =
    providers.gradleProperty("appConfig.configDir").orNull
        ?: rootProject.layout.projectDirectory
            .dir("config/app-config")
            .asFile.absolutePath
val appConfigModules = rootProject.layout.projectDirectory.dir(appConfigConfigDir)
val appConfigOutput =
    layout.buildDirectory.dir(
        providers.gradleProperty("appConfig.outputDir").orNull ?: "generated/pkl/appConfig",
    )
val appConfigTypes = appConfigOutput.map { it.dir("types") }
val appConfigJson = appConfigOutput.map { it.file("AppConfig.json") }
val appConfigValues = appConfigOutput.map { it.dir("values") }

// The root module of the configuration, and the class the generator writes
// for it. The file name and the class name are the same because the module
// declares the same name — a module that is renamed makes the channel fail
// with the names of the classes it found, which is the loud failure a
// renamed module deserves.
val appConfigRootModule = "AppConfig.pkl"
val appConfigRootClass = "AppConfig"

// The approved environment variables, and the script that holds the policy.
// The list is DECLARED in the repository and not in a build property: a name
// nobody reviewed is a name nobody read.
val appConfigAllowlist =
    rootProject.layout.projectDirectory.file(
        providers.gradleProperty("appConfig.allowlist").orNull
            ?: "config/app-config/approved-environment.tsv",
    )
val appConfigPolicy = rootProject.layout.projectDirectory.file("scripts/evaluate-app-config.py")
val appConfigChannel = rootProject.layout.projectDirectory.file("scripts/app-config-values.py")

/**
 * One approved variable, as the allowlist declares it.
 *
 * @param name the name of the environment variable the evaluator reads.
 * @param localKey the key the checkout's own file uses, or empty when the
 *   variable has none.
 */
data class AppConfigVariable(val name: String, val localKey: String)

/**
 * The approved environment variables, as the allowlist declares them.
 *
 * The file is tab-separated: the name, the classification, what the value
 * is, and the key the checkout's own `local.properties` uses. The build
 * reads the NAMES and the KEYS; the values come from the environment or
 * from the checkout, and the script that evaluates the configuration reads
 * the SAME file, so the two cannot disagree about what is approved.
 *
 * The file is read through a PROVIDER, and not at configuration time. A
 * name that was read while the build script was evaluated is captured by the
 * configuration cache: a build that reused the entry would approve the names
 * of the allowlist as it was BEFORE the change, and the variable that was
 * approved by the change would stay invisible.
 */
fun appConfigEnvVariables(text: String): List<AppConfigVariable> =
    text
        .lineSequence()
        .map { it.trim() }
        .filter { it.isNotEmpty() && !it.startsWith("#") }
        .map { line ->
            val fields = line.split('\t')
            AppConfigVariable(
                name = fields[0].trim(),
                localKey = fields.getOrNull(3)?.trim().orEmpty(),
            )
        }.toList()

/**
 * The checkout's own values, from `local.properties`.
 *
 * The file is the per-checkout channel: it is not committed, and it is
 * where a developer puts the project their build talks to. It is read
 * through a PROVIDER, for the same reason the allowlist is: a value read
 * while the build script was evaluated is captured by the configuration
 * cache, and a build that reused the entry would keep the value of the
 * build before it.
 *
 * The file is optional — a checkout without one is a supported checkout —
 * and a missing file is an empty set of values, not a failure.
 *
 * The file is the one in the root of the checkout, unless a build points
 * the channel at another one with the `appConfig.localProperties`
 * property. A check that has to prove what the channel reads cannot use the
 * developer's own file: it would have to write to it, and a check that
 * writes to a developer's file is a check that breaks their checkout.
 */
val appConfigLocalPropertiesFile: Provider<RegularFile> =
    providers
        .gradleProperty("appConfig.localProperties")
        .map { rootProject.layout.projectDirectory.file(it) }
        .orElse(rootProject.layout.projectDirectory.file("local.properties"))

val appConfigLocalProperties: Provider<String> =
    providers
        .fileContents(appConfigLocalPropertiesFile)
        .asText
        .orElse("")

/**
 * The values of the approved variables, as the build finds them.
 *
 * Two channels, in one order: the ENVIRONMENT first, and the checkout's own
 * file second. The environment is the channel CI and a packager use; the
 * file is the channel a developer uses. A value in the environment wins,
 * because a build that says what it wants says it louder than a file that
 * says what it usually wants.
 *
 * The provider is read when the task's inputs are snapshotted, and not when
 * the build script is evaluated: a value read at configuration time would be
 * captured by the configuration cache, and a build that reused the entry
 * would keep the value of the build before it.
 *
 * The checkout's own file is read as a Java PROPERTIES file, and not as a
 * list of `key=value` lines. `local.properties` is the file the platform's
 * own build reads, and it is read by `java.util.Properties` everywhere else
 * in the ecosystem; a hand-written parser that accepts `=` and nothing else
 * rejects the other forms of that format — `key: value`, `key value`, the
 * escaped characters and the continued lines — and rejects them silently,
 * which is the worst way to reject a file. The standard parser reads every
 * form the format allows, and a malformed file is a failed build rather than
 * an empty configuration.
 *
 * The values of that file are TRIMMED, as they were before the channel moved
 * here: a file that says `supabase.url=https://example.supabase.co ` says
 * the URL with a space at the end of the line, and a URL with a space at the
 * end of it is not a URL. The parser of the format keeps that space, and the
 * channel is what removes it — the same way the build script that read the
 * file before this one removed it.
 *
 * The environment wins over the file, but an EMPTY environment variable does
 * not: a variable that is set to nothing says nothing, and a channel that
 * takes it as the answer would drop a value the checkout does carry. A
 * variable that is set to something is the answer, even when what it says is
 * wrong: a wrong value fails the validation loudly, and a fallback would
 * hide it.
 */
fun appConfigEnvValues(text: String): Map<String, String> {
    val local =
        Properties()
            .apply { load(StringReader(appConfigLocalProperties.get())) }
            .entries
            .associate { (key, value) -> key.toString() to value.toString().trim() }
    return appConfigEnvVariables(text)
        .mapNotNull { (name, localKey) ->
            val fromEnvironment =
                providers.environmentVariable(name).orNull?.takeIf { it.isNotEmpty() }
            val fromFile =
                localKey
                    .takeIf { it.isNotEmpty() }
                    ?.let { local[it] }
                    ?.takeIf { it.isNotEmpty() }
            val value = fromEnvironment ?: fromFile ?: return@mapNotNull null
            name to value
        }.toMap()
}

// The allowlist, as a provider: the file is read when the tasks' inputs are
// snapshotted, and the read is tracked as an input of the build.
val appConfigAllowlistText = providers.fileContents(appConfigAllowlist).asText

// The java executable the Pkl tools run with: the JVM that runs the build.
// The Pkl tools are Java 17 bytecode, and the build runs on a newer one.
val appConfigJava: String = File(System.getProperty("java.home"), "bin/java").absolutePath

/**
 * The interpreter that runs the policy, as an ABSOLUTE path.
 *
 * The policy runs with an environment that holds the approved variables and
 * nothing else — no PATH to look a program up in. The interpreter is
 * therefore resolved BEFORE the environment is emptied, the same way the JVM
 * that runs the Pkl tools is. A name that cannot be resolved is left as it
 * is: the failure is then the one the operating system reports, and it names
 * the program that is missing.
 */
fun absoluteExecutable(name: String): String {
    val searchPath = System.getenv("PATH") ?: return name
    return searchPath
        .split(File.pathSeparator)
        .asSequence()
        .filter { it.isNotEmpty() }
        .map { File(it, name) }
        .firstOrNull { it.isFile && it.canExecute() }
        ?.absolutePath
        ?: name
}

// The interpreter that runs the policy script.
val appConfigPython: String = absoluteExecutable("python3")

/**
 * A task that runs a process with an environment it BUILDS.
 *
 * A Gradle `Exec` extends the environment of the daemon: the process it
 * starts inherits every variable the daemon has, and the daemon inherits them
 * from the client that started it. The variables the policy approves would
 * then be ADDED to that environment, and the policy would have to trust that
 * the variables it finds there are the ones the build approved.
 *
 * The process is therefore started with the environment it is given, and the
 * environment is the values of the task and nothing else: no PATH, no HOME,
 * and no variable of the shell that started the build. The interpreter and the
 * JVM are absolute paths, so neither of them needs a PATH to be found.
 *
 * The output of the process is captured, not streamed: the policy prints its
 * diagnostics only when it fails, and the failure message carries them. The
 * values of the approved variables are redacted by the policy itself, so a
 * build log never carries one.
 */
abstract class IsolatedProcessTask : DefaultTask() {
    /** The interpreter that runs the process: an absolute path. */
    @get:Internal
    abstract val interpreter: Property<String>

    /** The directory the process runs in. */
    @get:Internal
    abstract val workingDirectory: DirectoryProperty

    /** The arguments of the process, as the providers that hold them. */
    @get:Internal
    abstract val argumentProviders: ListProperty<CommandLineArgumentProvider>

    /**
     * The process runs with the command of the task and the given values.
     */
    protected fun runIsolated(
        what: String,
        values: Map<String, String>,
    ): String {
        val command = listOf(interpreter.get()) + argumentProviders.get().flatMap { it.asArguments() }
        return runIsolated(what, command, values)
    }

    /**
     * The process runs with the given command and the given values.
     */
    protected fun runIsolated(
        what: String,
        command: List<String>,
        values: Map<String, String>,
    ): String {
        val builder = ProcessBuilder(command)
        builder.environment().clear()
        values.forEach { (name, value) -> builder.environment()[name] = value }
        builder.directory(workingDirectory.get().asFile)
        builder.redirectErrorStream(true)
        val process = builder.start()

        // stdout is read on its own thread: a read that blocks the caller
        // cannot be interrupted by Gradle's cancellation, and the process
        // would keep running with a full pipe. The reader caps the retained
        // output and keeps draining the rest so the child never blocks.
        val outputLimit = 1024 * 1024
        val output = StringBuilder()
        val readerThread =
            Thread {
                try {
                    val buf = CharArray(8192)
                    val reader = process.inputStream.bufferedReader(Charsets.UTF_8)
                    var retained = 0
                    var done = false
                    while (!done) {
                        val n = reader.read(buf)
                        if (n < 0) {
                            done = true
                        } else {
                            if (retained < outputLimit) {
                                val take = (outputLimit - retained).coerceAtMost(n)
                                output.append(buf, 0, take)
                                retained += take
                            }
                        }
                    }
                } catch (_: Exception) {
                    // The stream closed underneath the reader: that is the end of
                    // the output, not a failure of the task.
                }
            }
        readerThread.name = "isolated-process-reader"
        readerThread.isDaemon = true
        readerThread.start()

        val knownDescendants =
            ConcurrentHashMap
                .newKeySet<ProcessHandle>()

        fun captureDescendants() {
            if (process.isAlive) {
                try {
                    knownDescendants.addAll(process.toHandle().descendants().toList())
                } catch (_: Exception) {
                }
            }
        }
        captureDescendants()
        // Residual limitation: polling cannot guarantee capture of a descendant
        // whose parent exits between two polls. A strict guarantee would require
        // OS-level process groups or keeping the parent alive until its children
        // exit, neither of which is available through the JDK 21 Process API
        // without changing the command being run. Cleanup stays best-effort for
        // that race and reports a bounded reader-timeout failure instead of
        // hanging.
        val watcherThread =
            Thread {
                while (process.isAlive) {
                    captureDescendants()
                    try {
                        Thread.sleep(50)
                    } catch (_: InterruptedException) {
                        break
                    }
                }
                captureDescendants()
            }
        watcherThread.name = "isolated-process-descendant-watcher"
        watcherThread.isDaemon = true
        watcherThread.start()

        // Stop the watcher and take one last snapshot. Called from every exit
        // path so the watcher never keeps walking the tree after cleanup has
        // begun; the snapshot is best-effort and may miss a descendant whose
        // parent exited between two polls (see the residual limitation below).
        fun stopWatcher() {
            watcherThread.interrupt()
            runCatching { watcherThread.join(1000) }
            captureDescendants()
        }

        // The process and every process it starts belong to this task.
        try {
            // Wait in a way that can be cancelled: Thread.interrupt is not
            // delivered to Process.waitFor(), so poll and check the flag.
            while (process.isAlive) {
                if (Thread.currentThread().isInterrupted) {
                    terminateProcessTree(process)
                    readerThread.interrupt()
                    runCatching { readerThread.join(1000) }
                    Thread.currentThread().interrupt()
                    throw InterruptedException()
                }
                process.waitFor(100, TimeUnit.MILLISECONDS)
            }
            stopWatcher()
            // The main process exiting is NOT enough: a child that inherited its
            // stdout/stderr keeps the pipe open and the reader blocked. End the
            // whole tree first, then wait for the reader with a bound.
            terminateProcessTree(process, knownDescendants)
            if (!readerThread.isAlive) {
            } else {
                readerThread.interrupt()
                runCatching { process.inputStream.close() }
            }
            val readerFinished =
                runCatching {
                    readerThread.join(5000)
                    true
                }.getOrDefault(false) && !readerThread.isAlive
            if (!readerFinished) {
                readerThread.interrupt()
                runCatching { process.inputStream.close() }
                runCatching { readerThread.join(1000) }
                throw GradleException(
                    what + " failed: the output reader did not finish after the process tree ended",
                )
            }
            val code = process.exitValue()
            val text = output.toString()
            if (code != 0) {
                throw GradleException(what + " failed (exit code " + code + ")\n" + text.trim())
            }
            return text
        } catch (e: InterruptedException) {
            stopWatcher()
            terminateProcessTree(process, knownDescendants)
            readerThread.interrupt()
            runCatching { process.inputStream.close() }
            runCatching { readerThread.join(1000) }
            Thread.currentThread().interrupt()
            throw e
        } catch (e: IOException) {
            stopWatcher()
            terminateProcessTree(process, knownDescendants)
            readerThread.interrupt()
            runCatching { process.inputStream.close() }
            runCatching { readerThread.join(1000) }
            if (Thread.currentThread().isInterrupted) {
                Thread.currentThread().interrupt()
            }
            throw e
        } finally {
            stopWatcher()
            terminateProcessTree(process, knownDescendants)
            readerThread.interrupt()
            runCatching { process.inputStream.close() }
            runCatching { readerThread.join(1000) }
        }
    }

    /**
     * Ends the process that [runIsolated] started and every process it started,
     * gracefully first and then forcibly, within a bounded wait.
     *
     * The python interpreter may have spawned its own JVM (the Pkl evaluator or
     * the code generator); ProcessHandle.descendants() is what reaches it. The
     * descendants are asked to leave before their parent, deepest first, so a
     * parent cannot respawn a child in the gap between the signal and its death.
     */
    private fun terminateProcessTree(
        process: Process,
        extraDescendants: Collection<ProcessHandle> = emptyList(),
    ) {
        val handle = process.toHandle()
        val descendants =
            try {
                (handle.descendants().toList() + extraDescendants).distinct()
            } catch (e: Exception) {
                extraDescendants.distinct()
            }
        // Deepest first: sort by distance to the root.
        val ordered =
            descendants
                .map { descendant -> descendant to depthOf(descendant, handle) }
                .sortedByDescending { (_, depth) -> depth }
                .map { (descendant, _) -> descendant }
        val all = ordered + handle

        // Ask politely.
        all.forEach { candidate -> runCatching { candidate.destroy() } }

        // Bounded grace period.
        runCatching { process.waitFor(5L, TimeUnit.SECONDS) }

        // Whatever survived is not leaving politely.
        if (process.isAlive) {
            all.forEach { candidate -> runCatching { candidate.destroyForcibly() } }
            runCatching { process.waitFor(2L, TimeUnit.SECONDS) }
        }

        // Make sure the descendants are gone too, within a bounded wait.
        ordered.forEach { descendant ->
            runCatching {
                if (descendant.isAlive) {
                    descendant.destroyForcibly()
                }
                runCatching { descendant.onExit().get(2, TimeUnit.SECONDS) }
            }
        }
    }

    private fun depthOf(
        handle: ProcessHandle,
        root: ProcessHandle,
    ): Int {
        var depth = 0
        var current: ProcessHandle? = handle.parent().orElse(null)
        while (current != null && current != root && depth < 64) {
            depth++
            current = current.parent().orElse(null)
        }
        return depth
    }
}

/**
 * The Pkl tasks of the application configuration, as CACHEABLE tasks.
 *
 * `Exec` is not cacheable by default: Gradle does not know that running the
 * evaluation twice from the same inputs produces the same output. Here it does
 * — the evaluation is a pure function of the Pkl modules, of the tool jar and
 * of the approved environment variables — so the task says so, and a build
 * cache entry can restore the generated Kotlin instead of running the
 * evaluation again.
 *
 * The tasks run the POLICY script, not the Pkl tools directly: the flags, the
 * sanitized environment and the approved variables are one policy, and they
 * live in one place — `scripts/evaluate-app-config.py`. A second copy of the
 * flags in the build script would be a second answer to the question "what
 * may the evaluation read".
 */
@CacheableTask
abstract class PklAppConfigTask : Exec() {
    /** The configuration modules the evaluation reads. */
    @get:InputDirectory
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val pklModules: DirectoryProperty

    /** The file that declares the approved environment variables. */
    @get:InputFile
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val allowlist: RegularFileProperty

    /** The policy: the script that holds the flags and the sanitized environment. */
    @get:InputFile
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val policy: RegularFileProperty

    /** The Pkl tools: the jar the evaluation runs with. */
    @get:Classpath
    abstract val pklTools: ConfigurableFileCollection

    /**
     * The values of the approved variables: the only environment the
     * evaluation may read, and the only environment that is an input of it.
     */
    @get:Input
    abstract val appConfigEnv: MapProperty<String, String>
}

/**
 * The official Pkl Kotlin code generator, as a CACHEABLE task.
 *
 * The generator writes the TYPES of the configuration: a Pkl module becomes
 * a Kotlin data class whose constructor takes the properties.
 */
@CacheableTask
abstract class PklKotlinCodegen : PklAppConfigTask() {
    /** The generated Kotlin: the shape of the configuration. */
    @get:OutputDirectory
    abstract val generatedTypes: DirectoryProperty
}

val generateAppConfig =
    tasks.register<PklKotlinCodegen>("generateAppConfig") {
        group = "build"
        description = "Generates the application configuration Kotlin from the Pkl modules."
        pklModules.set(appConfigModules)
        allowlist.set(appConfigAllowlist)
        policy.set(appConfigPolicy)
        pklTools.from(pklCodegen)
        appConfigEnv.set(providers.provider { appConfigEnvValues(appConfigAllowlistText.get()) })
        generatedTypes.set(appConfigTypes)
        workingDir = rootProject.projectDir
        executable = "python3"
        // The values the argument provider needs, copied out of the build
        // script: a provider that reaches into the script captures the whole
        // script, and the configuration cache cannot serialize that.
        val modulesDir = appConfigModules.asFile.absolutePath
        val rootModule = appConfigRootModule
        val java = appConfigJava
        val workingDirectory = rootProject.projectDir.absolutePath
        argumentProviders.add(
            CommandLineArgumentProvider {
                listOf(
                    policy.get().asFile.absolutePath,
                    "--mode",
                    "codegen",
                    "--pkl-classpath",
                    pklTools.singleFile.absolutePath,
                    "--java",
                    java,
                    "--modules-dir",
                    modulesDir,
                    "--root-module",
                    rootModule,
                    "--root-dir",
                    modulesDir,
                    "--allowlist",
                    allowlist.get().asFile.absolutePath,
                    "--output-dir",
                    generatedTypes.get().asFile.absolutePath,
                    "--working-dir",
                    workingDirectory,
                )
            },
        )
        // The values the evaluation may read are the approved ones, and the
        // CURRENT values of them: the environment of a Gradle daemon can be
        // older than the environment of the client that started the build.
        doFirst {
            appConfigEnv.get().forEach { (name, value) -> environment(name, value) }
        }
        doLast {
            // The Kotlin code generator writes a Java-mapper properties file
            // next to the Kotlin, and its content carries the time of the run
            // — two clean builds would differ, and a reproducible output is
            // the point of a generated source. Nothing here uses the Java
            // mapper, so the file is removed and the generated Kotlin is the
            // whole artifact.
            //
            // The removal is checked. A cleanup that fails leaves a file
            // whose content is the time of the run inside the generated
            // tree, and a task that reports success while its output holds
            // that file is a task that publishes a result it did not
            // produce — the next build compares a different tree and
            // rebuilds for ever. So the removal is verified, and a removal
            // that did not happen fails the task.
            //
            // The failure of the GENERATION is not masked by this one: the
            // `doLast` runs only when the generation succeeded, and a
            // generation that failed has already failed the task.
            val resources = generatedTypes.get().asFile.resolve("resources")
            if (resources.isDirectory) {
                val deleted = resources.deleteRecursively()
                if (!deleted || resources.exists()) {
                    throw GradleException(
                        "the generated resources directory ${resources.absolutePath} could not be " +
                            "removed — the generated tree would carry a file whose content is the " +
                            "time of the run, and the output would not be reproducible",
                    )
                }
            }
        }
    }

/**
 * The evaluation of the configuration module, as JSON.
 *
 * The official generator writes TYPES: a Pkl module becomes a Kotlin data
 * class whose constructor takes the properties, and the values the module
 * declares are materialized nowhere. The evaluation is what produces the
 * values, and JSON is what carries them from the evaluator to the value
 * channel.
 */
@CacheableTask
abstract class PklEvaluation : PklAppConfigTask() {
    /** The evaluated module: the VALUES of the configuration. */
    @get:OutputFile
    abstract val evaluatedModule: RegularFileProperty
}

val evaluateAppConfig =
    tasks.register<PklEvaluation>("evaluateAppConfig") {
        group = "build"
        description = "Evaluates the application configuration Pkl module into JSON."
        pklModules.set(appConfigModules)
        allowlist.set(appConfigAllowlist)
        policy.set(appConfigPolicy)
        pklTools.from(pklCodegen)
        appConfigEnv.set(providers.provider { appConfigEnvValues(appConfigAllowlistText.get()) })
        evaluatedModule.set(appConfigJson)
        workingDir = rootProject.projectDir
        executable = "python3"
        // The values the argument provider needs, copied out of the build
        // script: a provider that reaches into the script captures the whole
        // script, and the configuration cache cannot serialize that.
        val modulesDir = appConfigModules.asFile.absolutePath
        val rootModule = appConfigRootModule
        val java = appConfigJava
        val workingDirectory = rootProject.projectDir.absolutePath
        argumentProviders.add(
            CommandLineArgumentProvider {
                listOf(
                    policy.get().asFile.absolutePath,
                    "--mode",
                    "eval",
                    "--pkl-classpath",
                    pklTools.singleFile.absolutePath,
                    "--java",
                    java,
                    "--modules-dir",
                    modulesDir,
                    "--root-module",
                    rootModule,
                    "--root-dir",
                    modulesDir,
                    "--allowlist",
                    allowlist.get().asFile.absolutePath,
                    "--output",
                    evaluatedModule.get().asFile.absolutePath,
                    "--working-dir",
                    workingDirectory,
                )
            },
        )
        // The values the evaluation may read are the approved ones, and the
        // CURRENT values of them: the environment of a Gradle daemon can be
        // older than the environment of the client that started the build.
        doFirst {
            appConfigEnv.get().forEach { (name, value) -> environment(name, value) }
        }
    }

/**
 * The values of the evaluated configuration, as Kotlin.
 *
 * The channel reads the generated types and the evaluated values and writes
 * one Kotlin file: the values as constants, and one instance of the
 * generated type. The adapter is a script, and the script is an input of the
 * task — a change to it changes the output.
 */
@CacheableTask
abstract class AppConfigValues : DefaultTask() {
    /** The generated types: the shape of the configuration. */
    @get:InputDirectory
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val typesDir: DirectoryProperty

    /** The evaluated module: the values of the configuration. */
    @get:InputFile
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val evaluatedFile: RegularFileProperty

    /** The adapter that turns the two into Kotlin. */
    @get:InputFile
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val adapter: RegularFileProperty

    /** The name of the generated class of the root module. */
    @get:Input
    abstract val rootClass: Property<String>

    /** The Kotlin the channel writes. */
    @get:OutputDirectory
    abstract val outputDir: DirectoryProperty

    /** The process that runs the adapter. */
    @get:Inject
    abstract val execOperations: ExecOperations

    /**
     * The channel runs.
     *
     * The paths are absolute, and the paths are NOT an input: the declared
     * inputs are the types, the evaluated module and the adapter, all of them
     * read with relative path sensitivity, so a build cache entry stays
     * portable between checkouts. What the adapter writes does not name a
     * path either — the output is the same file wherever the checkout is.
     */
    @TaskAction
    fun generate() {
        val script = adapter.get().asFile.absolutePath
        val types = typesDir.get().asFile.absolutePath
        val evaluated = evaluatedFile.get().asFile.absolutePath
        val output = outputDir.get().asFile.absolutePath
        execOperations.exec {
            commandLine(
                "python3",
                script,
                "--types",
                types,
                "--values",
                evaluated,
                "--root-class",
                rootClass.get(),
                "--output-dir",
                output,
            )
        }
    }
}

val generateAppConfigValues =
    tasks.register<AppConfigValues>("generateAppConfigValues") {
        group = "build"
        description = "Turns the evaluated application configuration into Kotlin values."
        dependsOn(generateAppConfig, evaluateAppConfig)
        typesDir.set(appConfigTypes)
        evaluatedFile.set(appConfigJson)
        adapter.set(appConfigChannel)
        rootClass.set(appConfigRootClass)
        outputDir.set(appConfigValues)
    }

/**
 * The policy of the evaluation, proven by fixtures.
 *
 * The evaluation reads the outside world, and the rules about WHAT it may
 * read live in `scripts/evaluate-app-config.py`. A rule nobody runs is a
 * rule nobody has: this task runs the policy script against fixtures that
 * must succeed and fixtures that must fail, and it fails the build when one
 * of them behaves differently than the policy says.
 *
 * The task is not cacheable: it is a check and not a product, and a check
 * that a build cache can restore is a check that stops running.
 */
abstract class PklPolicyCheck : Exec() {
    /** The Pkl tools: the jar the fixtures are evaluated with. */
    @get:Classpath
    abstract val pklTools: ConfigurableFileCollection

    /** The fixtures: the modules the policy is judged by. */
    @get:InputDirectory
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val fixtures: DirectoryProperty

    /** The check itself. */
    @get:InputFile
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val check: RegularFileProperty
}

val checkAppConfigPolicy =
    tasks.register<PklPolicyCheck>("checkAppConfigPolicy") {
        group = "verification"
        description = "Proves the policy of the application configuration evaluation."
        pklTools.from(pklCodegen)
        fixtures.set(rootProject.layout.projectDirectory.dir("config/test-fixtures/app-config"))
        check.set(rootProject.layout.projectDirectory.file("scripts/check-app-config-policy.py"))
        workingDir = rootProject.projectDir
        executable = "python3"
        val java = appConfigJava
        val fixturesDir = fixtures.get().asFile.absolutePath
        val checkScript = check.get().asFile.absolutePath
        argumentProviders.add(
            CommandLineArgumentProvider {
                listOf(
                    checkScript,
                    "--pkl-classpath",
                    pklTools.singleFile.absolutePath,
                    "--java",
                    java,
                    "--fixtures",
                    fixturesDir,
                )
            },
        )
    }

/**
 * The gate of the release build: the release names a production project (#3850).
 *
 * The task reads the EVALUATED configuration — the same JSON the value channel
 * turns into Kotlin — and not the environment: the evaluated configuration is
 * what the build decided, after the policy and the schema have had their say
 * about it.
 */
abstract class ProductionAppConfigCheck : Exec() {
    /** The evaluated configuration the gate reads. */
    @get:InputFile
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val evaluated: RegularFileProperty

    /** Whether a release that names no production project at all stops the build. */
    @get:Input
    abstract val requireProduction: Property<Boolean>

    /** The gate itself. */
    @get:InputFile
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val gate: RegularFileProperty
}

//
// The release build of the Android application stops when it names a
// development project and no production one: the release would ship a
// build-time configuration of no project at all. A build that names NO project
// is a supported state — the application asks the user for one — so the gate
// allows it, unless the packager asks for the strict rule with the
// `appConfig.requireProductionSupabase` property.
val checkProductionAppConfig =
    tasks.register<ProductionAppConfigCheck>("checkProductionAppConfig") {
        group = "verification"
        description = "Refuses a release build that names no production Supabase project."
        dependsOn(evaluateAppConfig)
        evaluated.set(appConfigJson)
        gate.set(rootProject.layout.projectDirectory.file("scripts/check-production-app-config.py"))
        requireProduction.set(
            providers
                .gradleProperty("appConfig.requireProductionSupabase")
                .map { it.toBoolean() }
                .orElse(false),
        )
        executable = appConfigPython
        val script = gate.get().asFile.absolutePath
        val evaluatedFile = evaluated.get().asFile.absolutePath
        val required = requireProduction.get()
        argumentProviders.add(
            CommandLineArgumentProvider {
                buildList {
                    add(script)
                    add("--evaluated")
                    add(evaluatedFile)
                    if (required) add("--require")
                }
            },
        )
    }

/** kotlinx-coroutines-debug agent for jvmTest only. */
val coroutinesDebugAgent =
    configurations.create("coroutinesDebugAgent") {
        isCanBeConsumed = false
        isCanBeResolved = true
    }

// The stability contract.
val composeStabilityConfiguration: RegularFile =
    rootProject.layout.projectDirectory.file("config/compose/stability_config.conf")

composeCompiler {
    stabilityConfigurationFiles.addAll(composeStabilityConfiguration)
}

tasks.withType<org.jetbrains.kotlin.gradle.tasks.KotlinCompilationTask<*>>().configureEach {
    // The generated configuration is a source directory of the common source
    // set, so every compilation that compiles `commonMain` needs it to exist.
    dependsOn(generateAppConfig, generateAppConfigValues)
    inputs
        .file(composeStabilityConfiguration)
        .withPropertyName("composeStabilityConfiguration")
        .withPathSensitivity(PathSensitivity.RELATIVE)
}

// The ART profile of the Android library reads the baseline profiles of the
// module, and the generated configuration is among the directories it reads:
// the profile is prepared from a build whose configuration EXISTS. Gradle
// refuses a task that reads an output it does not depend on, and the release
// build of the application fails without this declaration — the debug build
// does not reach the task at all.
tasks.matching { it.name == "prepareAndroidMainArtProfile" }.configureEach {
    dependsOn(generateAppConfig)
}

kotlin {

    // The one JDK every target is compiled with and every consumer runs on —
    // the same 21 gradle-daemon-jvm.properties pins the daemon to. Makes the
    // choice explicit instead of inherited from whichever JDK launched Gradle
    // (the launcher on this host is 25); android's explicit `jvmTarget = 11`
    // below keeps its bytecode level untouched (#413).
    jvmToolchain(21)

    jvm {
        compilerOptions {
        }
    }

    android {
        namespace = "com.singularity.todo.shared"
        compileSdk {
            version =
                release(
                    libs.versions.sdk.compile
                        .get()
                        .toInt(),
                ) {
                    minorApiLevel = 1
                }
        }
        minSdk =
            libs.versions.sdk.min
                .get()
                .toInt()

        compilerOptions {
            jvmTarget = JvmTarget.JVM_11
            freeCompilerArgs.add("-Xskip-metadata-version-check")
            freeCompilerArgs.add("-Xbinary=allow-kotlin-metadata-version-mismatch=true")
            freeCompilerArgs.add("-Xopt-in=kotlin.time.ExperimentalTime")
            // Suppress warning: expect/actual classes are in Beta
            freeCompilerArgs.add("-Xexpect-actual-classes")
        }
        androidResources {
            enable = true
        }
        withDeviceTestBuilder {
            sourceSetTreeName = "test"
        }.configure {
            instrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        }
        // Enables Robolectric tests in src/androidHostTest/ (runs on JVM, no emulator).
        // See docs/decisions/2026-09-28-androidApp-smoke-tests-enabled.md
        withHostTest {}
    }

    // The device-test source set cannot resolve its own classpath.
    //
    // `commonTest` declares `kotlin-test-junit5` explicitly (the common tests are
    // JUnit 5), and the umbrella `kotlin-test` is added by the Kotlin Gradle Plugin
    // for variant inference. `androidDeviceTest` inherits `commonTestImplementation`,
    // so its compile classpath carries both — and the umbrella resolves to the
    // **JUnit 4** variant there, because the device tests run on the
    // AndroidJUnitRunner. Both `kotlin-test-junit` and `kotlin-test-junit5` provide
    // the `kotlin-test-framework-impl` capability, so two providers of one capability
    // land in one configuration and the resolution fails outright:
    //
    //     Cannot select module with conflict on capability
    //     'org.jetbrains.kotlin:kotlin-test-framework-impl'
    //
    // (the version is the one the catalog pins; it is not spelled out here because
    //  a coordinate with a version in it is a hardcoded literal to the
    //  version-catalog gate, and this comment would trip it)
    //
    // The failure is latent: it needs a task that actually resolves the classpath,
    // and the device-test source set is empty (`shared/src/androidDeviceTest` holds
    // no Kotlin), so nothing in the normal build touched it. `:shared:kspAndroidDeviceTest`
    // does — and it fails, with or without any other plugin in the build.
    //
    // Excluding the JUnit 5 artifact from the device-test configurations leaves a
    // single provider, and it is the one the device tests actually run under.
    // The source set is empty today; the fix is here so that the first device test
    // added to it does not arrive with an unresolvable classpath.
    //
    // Scoped by configuration *name*, deliberately: `configurations.configureEach`
    // inside a source-set block resolves to the project's configurations, not the
    // source set's, and excluding junit5 from all of them takes `kotlin.test.Test`
    // out of commonTest as well — which fails every test file with
    // "Unresolved reference 'Test'".
    configurations.matching { it.name.startsWith("androidDeviceTest") }.configureEach {
        exclude(group = "org.jetbrains.kotlin", module = "kotlin-test-junit5")
    }

    sourceSets {
        // The Pkl-generated configuration (#3665).
        //
        // Registered on the COMMON source set on purpose: the generated Kotlin
        // is plain Kotlin, and both targets — Android and JVM Desktop — must
        // compile the same configuration. A platform-specific registration
        // would compile it once per platform and let the two drift.
        commonMain {
            kotlin.srcDir(appConfigTypes.map { it.dir("kotlin") })
            // The VALUES of the configuration, and not only its shape: the
            // channel writes them into the same common source set, so both
            // targets read the same evaluated values.
            kotlin.srcDir(appConfigValues)
        }

        // Production code that only the JVM and Android targets can compile, and that
        // both of them need. There is exactly one inhabitant today: the screen-inspector
        // runtime (`mcp/introspection`), which the desktop tool-server host drives and
        // which the Android debug host must reach to expose the same logical contract
        // (#3074). It was in `jvmMain`, where the Android target could not see it.
        //
        // Why not `commonMain`: the runtime is not platform-neutral — it takes a Koin
        // container and a `TaskDetailCoordinator`, and it uses `java.util.UUID`,
        // `java.util.concurrent` and `synchronized`. Moving it to `commonMain` would mean
        // rewriting working concurrency for a third target this project does not build
        // (`CommonMainJvmApiTest` would refuse the move anyway). A source set that says
        // what is actually true — JVM bytecode, two targets — costs four lines and no
        // rewrite.
        //
        // Nothing else may move in here without the same argument: `commonMain` is the
        // default, and this set exists for code that genuinely cannot live there.
        val jvmAndroidMain by creating {
            dependsOn(commonMain.get())
        }
        jvmAndroidMain.dependencies {
            // OkHttp is the link-preview client's engine on both platforms: it is the
            // one that can opt a single client out of the system proxy, which the
            // connect-time DNS check needs to stay meaningful. The shared JVM client
            // stays on CIO (declared in jvmMain below).
            implementation(libs.ktor.client.okhttp)

            // Google ADK — the agent runtime (#3777, #3778). It owns the run loop,
            // the model/tool-call sequencing and the run lifecycle; the app keeps
            // the tools, the policy and the persistence.
            //
            // The artifacts live in `jvmAndroidMain` and not in `commonMain`: ADK
            // publishes JVM and Android variants (and a common metadata one), and
            // the adapter that speaks ADK is JVM-and-Android bytecode. ADK's types
            // therefore never reach a `commonMain` contract.
            implementation(libs.google.adk.core)
            // The maintained OpenAI-compatible provider integration: MiniMax and
            // CommandCode both answer on Chat Completions, and this is ADK's own
            // transport for them — the app keeps none.
            implementation(libs.google.adk.integrations.openai)
        }
        jvmMain.get().dependsOn(jvmAndroidMain)
        androidMain.get().dependsOn(jvmAndroidMain)

        // The ADK wire tests use the JDK loopback HTTP server. Run the same suite
        // against both the JVM and the Android host compilation of the adapter.
        getByName("androidHostTest").kotlin.srcDir("src/jvmTest/kotlin/com/singularity/todo/core/adk")

        commonMain.dependencies {
            // The MVI runtime (#3270): `MviViewModel`, `EventBus`, the intent/event markers
            // and the diagnostics seam. `api` because every ViewModel in this module extends
            // a type from it, so a consumer of `:shared` compiles against the same base class.
            api(project(":mvi"))

            // ADR rules live in `:adr-core` so that `:adr-cli` can use them without
            // depending on this module. `api` because the ADR tools in
            // `feature/ai/tools/AdrTools.kt` hand `AdrStorage.AdrFile` back to callers.
            api(project(":adr-core"))

            // The pure domain models: :shared and :core-database compile against them.
            api(project(":core-domain"))

            // Room/KSP and the persistence layer. The feature data implementations and
            // the DI graph use the AppDatabase/DAOs; KSP runs only in :core-database.
            implementation(project(":core-database"))

            // Compose
            implementation(libs.compose.runtime)
            implementation(libs.compose.foundation)
            implementation(libs.compose.material3)
            implementation(libs.compose.material3.adaptive.navigation.suite)
            implementation(libs.compose.material.icons.extended)
            implementation(libs.compose.ui)
            implementation(libs.compose.components.resources)
            implementation(libs.compose.ui.tooling.preview)

            // Lifecycle
            implementation(libs.androidx.lifecycle.viewmodel.compose)
            implementation(libs.androidx.lifecycle.runtime.compose)
            // lifecycle-viewmodel-navigation3: metadata (expect) in commonMain, actuals in android/jvm
            implementation(libs.androidx.lifecycle.viewmodel.navigation3)

            // Coroutines
            implementation(libs.kotlinx.coroutines.core)
            implementation(libs.kotlinx.datetime)

            // Persistent collections — the Compose compiler treats ImmutableList /
            // ImmutableSet / ImmutableMap as known-stable, so a leaf or a section
            // declared with them is compared by equals instead of by identity.
            // That is what lets a list row skip a recomposition. See
            // docs/architecture/compose-stability.md.
            //
            // `api`, not `implementation`: the types are in this module's public
            // API now — a state class holds an `ImmutableList`, a composable takes
            // an `ImmutableMap` — so a consumer that calls those APIs has to be
            // able to name the types.
            api(libs.kotlinx.collections.immutable)

            // Serialization
            implementation(libs.kotlinx.serialization.json)

            // Koin
            implementation(libs.koin.core)
            implementation(libs.koin.compose)
            implementation(libs.koin.compose.viewmodel)

            // Navigation 3 multiplatform runtime (NavKey, NavBackStack, NavEntry)
            // Platform-specific implementations (entryProvider, rememberNavBackStack) are in
            // the platform AARs: navigation3-runtime-android (androidMain).
            implementation(libs.androidx.navigation3.runtime)
            // Navigation 3 UI (NavDisplay) — the JetBrains KMP root, so `NavDisplay` is
            // available in commonMain: on Android it redirects to the androidx artifact,
            // on Desktop it carries the Compose Multiplatform port. The androidx line
            // publishes no desktop variant, so this is the only way to put a nested
            // graph's NavDisplay into common code.
            implementation(libs.androidx.navigation3.ui)

            // Ktor
            implementation(libs.ktor.client.core)
            implementation(libs.ktor.client.content.negotiation)
            implementation(libs.ktor.client.logging)
            implementation(libs.ktor.serialization.kotlinx.json)
            implementation(libs.ktor.client.json)

            // DataStore
            implementation(libs.androidx.datastore.preferences.core)

            // Kermit
            implementation(libs.kermit)

            // Okio — file I/O for FileLogWriter
            implementation(libs.okio)

            // Markdown
            implementation(libs.markdown.renderer)
            implementation(libs.markdown.renderer.m3)

            // Rich Text Editor
            implementation(libs.rich.editor.compose)

            // Vanniktech Emoji — the catalog, search and text analysis the project
            // icon picker reads (#2919).
            implementation(libs.vanniktech.emoji)
            implementation(libs.vanniktech.emoji.google)

            // MaterialKolor
            implementation(libs.materialkolor)

            // FileKit
            implementation(libs.filekit.core)
            implementation(libs.filekit.dialogs.compose)

            // Coil
            implementation(libs.coil.compose)
            implementation(libs.coil.core)

            // Ksoup — the HTML5 parser the link preview reads a page's metadata with.
            // `commonMain`, because the parsing is not a platform's business: both
            // targets read the same head of the same page.
            implementation(libs.ksoup)

            // Utils

            // Supabase
            implementation(libs.auth.kt)
            implementation(libs.postgrest.kt)
            implementation(libs.functions.kt)
            // The remote half of the backup feature: the archive goes into a
            // Supabase Storage bucket. Without it the "push to cloud" button can
            // only pretend.
            implementation(libs.storage.kt)

            // The Google account sign-in. The library is used for the credential
            // chooser and the platform's failure modes; the token exchange is this
            // project's, because the library has no refresh token.
            implementation(libs.kmpauth.google)

            // The Supabase credential model. The library's backend supplies the
            // sign-up, sign-in and sign-out calls; the operations it cannot
            // express (a magic link that must not create an account, the
            // magic-link exchange, and a refresh that must be able to say
            // "rejected") stay as direct calls into the SDK.
            //
            // The library is published against auth-kt 3.7.0 while this project
            // pins 3.8.0; Gradle resolves the higher one, so the binding between
            // the two is checked by the seam's own tests.
            implementation(libs.kmpauth.supabase)
        }

        androidMain.dependencies {
            implementation(libs.compose.ui.tooling)
            implementation(libs.compose.ui.tooling.preview)

            // ComponentActivity, SystemBarStyle and enableEdgeToEdge — the system
            // bars take their polarity from the app's theme mode, which is
            // resolved in commonMain. The alternative (the style is applied from
            // the activity, before the mode is known) would leave the bars
            // following the operating system while the app follows the user.
            implementation(libs.androidx.activity)

            // Google's authorization API — the offline authorization request that
            // produces the one-time code the server redeems.
            //
            // Declared here, not taken from KMPAuth: KMPAuth declares Play Services as
            // an `implementation` dependency, so it reaches the *runtime* classpath and
            // not the *compile* one. The classes are then missing exactly where they
            // are needed — in this project's own code, which asks Google for the grant.
            implementation(libs.play.services.auth)

            // Koin Android
            implementation(libs.koin.android)

            // navigation3-runtime-android: rememberNavBackStack, NavBackStack, NavEntry, entryProvider
            // navigation3-ui-android: NavDisplay
            implementation(libs.androidx.navigation3.runtime.android)
            implementation(libs.androidx.navigation3.ui.android)
            implementation(libs.androidx.lifecycle.viewmodel.navigation3)

            // Ktor OkHttp engine: declared once in jvmAndroidMain, which this set depends on.

            // DataStore
            implementation(libs.androidx.datastore.preferences)

            // FileKit Android
            implementation(libs.filekit.core)

            // Security — EncryptedSharedPreferences
            implementation(libs.android.security.crypto)

            // WorkManager — background job scheduling for SyncEngine
            implementation(libs.androidx.work.runtime)

            // NO AppTracer here. The SDK is proprietary (© VK, "Tracer's License
            // Agreement", not OSI-approved) and this module is about to be published
            // under Apache-2.0. It lives in the source-available `pro` catalogue
            // instead — see pro/build.gradle.kts and ADR
            // 2026-10-05-provenance-audit §3. The free Android binding is
            // FileCrashReportingPort, which writes to the rolling Kermit log.
        }

        jvmMain.dependencies {
            // Desktop UI — LocalAwtWindow for AwtMenuBarInstaller.
            implementation(libs.compose.ui.desktop)

            // Agent Client Protocol — the client half, used by the external-agent
            // screen. JVM-only on purpose: the SDK needs JDK 21, and this project
            // keeps the Android target at JVM_11 bytecode. Nothing in commonMain or
            // androidMain may depend on it — the mobile build must not acquire this.
            implementation(libs.acp)
            implementation(libs.acp.model)

            // OS keyring access (replaces the secret-tool CLI shell-out).
            implementation(libs.java.keyring)

            // The MCP tool server. It lives here rather than in the `:mcp-server`
            // module because the desktop application hands an external agent its tool
            // access by running *this* server in its own `--mcp-server` mode: the agent
            // must reach the same tools the application documents, and two copies of
            // the server would be two toolsets that drift apart.
            //
            // JVM-only, like the protocol library above: the MCP Kotlin SDK has no
            // Android artifact, and the mobile build must not acquire it.
            implementation(libs.kotlin.sdk)
            implementation(libs.ktor.io.jvm)
            implementation(libs.kotlinx.io.core.jvm)

            // Kermit Koin integration (JVM-only)
            implementation(libs.kermit.koin)

            // Koin
            implementation(libs.koin.core)

            // Ktor CIO
            implementation(libs.ktor.client.cio)

            // DataStore (full artifact includes JVM factory)
            implementation(libs.androidx.datastore.preferences)

            // DateTime
            implementation(libs.kotlinx.datetime)

            // FileKit JVM
            implementation(libs.filekit.core)
            implementation(libs.filekit.dialogs.compose)

            // Coil Ktor network
            implementation(libs.coil.network.ktor3)

            // Clikt — JVM CLI parsing (tool server / screen inspector / agent mode)
            implementation(libs.clikt)

            // Navigation 3 JVM (JetBrains navigation3-ui-desktop has proper NavDisplay implementation)
            implementation(libs.androidx.navigation3.runtime.desktop)
            implementation(libs.androidx.navigation3.ui.desktop)
            // lifecycle-viewmodel-navigation3: rememberViewModelStoreNavEntryDecorator for JVM
            implementation(libs.androidx.lifecycle.viewmodel.navigation3)
        }

        commonTest.dependencies {
            implementation(libs.jvm.test)
            implementation(libs.kotlin.test.junit5)
            implementation(libs.junit.jupiter)
            implementation(libs.junit.jupiter.params)
            // `verify()` walks every definition and reports the unresolvable ones. The graph test
            // otherwise asserts a hand-picked list, which cannot notice a definition that is
            // present, correct-looking, and never satisfiable.
            implementation(libs.koin.test)
            implementation(libs.kotlinx.coroutines.test)
            implementation(libs.turbine)
            // Kotest assertions — matchers only (shouldBe, shouldNotThrowAny, shouldContain).
            // Does NOT replace kotlin.test.Test — use alongside it in any test file.
            implementation(libs.kotest.assertions.core)
            // Allure test reporting — generates JSON results for CI integration
            implementation(libs.allure.kotlin.junit5)
        }

        jvmTest.dependencies {
            implementation(libs.androidx.sqlite.bundled)
            implementation(libs.androidx.room3.testing)
            // The shared sync server (#2686): a double that speaks the production
            // sync contract, and that the shipped artefacts must not carry. It lives
            // in `:shared-test-fixtures` because the Kotlin Multiplatform plugin does
            // not publish a consumable test-fixtures variant out of this module.
            implementation(project(":shared-test-fixtures"))
            // Architecture boundary tests (ArchitectureTest) — structural assertions
            // over commonMain sources, enforced as part of the regular test run.
            implementation(libs.konsist)
            // The Kotlin PSI (compiler-embeddable) — the Koin guard reads the SYNTAX TREE
            // of the test sources, not their text. Konsist already brings this jar onto
            // the runtime classpath; it is declared here because the guard names PSI
            // types, and a transitive runtime dependency cannot be compiled against.
            implementation(libs.kotlin.compiler.embeddable)
            // kotlinx-coroutines-debug for coroutine dump on failure (FailureContextExtension).
            implementation(libs.kotlinx.coroutines.debug)
            // The preview fetcher's rules — redirects to a private address, oversized
            // responses, wrong media types — are only observable against a client whose
            // answers the test chooses. No network, no fake engine of our own.
            implementation(libs.ktor.client.mock)
            // The public-address policy's oracle. `PublicAddresses` is a hand-written
            // allowlist in `commonMain`; this library is the reference classification it
            // is checked against, address by address, over a table of ranges. A second
            // hand-written classifier would only agree with the first by construction.
            implementation(libs.ipaddress)
            // The `@AutoClose` guard runs a deliberately failing body through the JUnit
            // Platform launcher, inside this JVM, so the failure lands in a listener of
            // its own instead of in the build's report. The launcher already sits on the
            // test runtime classpath — only the compile-time declaration is new.
            implementation(libs.junit.platform.launcher)
        }
    }
}

// ── The memory budget ───────────────────────────────────────────────────────
//
// The heap of a test fork is a MEASUREMENT, and the measurement lives in
// `config/docs/gradle-memory-budget.properties` — the record, one file, read by
// the build. The tables and the failed measurements behind it are in
// `docs/decisions/2026-10-22-gradle-memory-budget.md`.
//
// This module reads its OWN line of the record, so the number its test JVMs
// run with is the number the record holds for this module. `scripts/check-memory-budget.py`
// is what keeps the two in step.
val memoryBudget =
    Properties().apply {
        rootProject.file("config/docs/gradle-memory-budget.properties").inputStream().use { load(it) }
    }
val testTaskHeap =
    memoryBudget.getProperty("test.heap.module.shared")
        ?: throw GradleException(
            "config/docs/gradle-memory-budget.properties declares no test.heap.module.shared — " +
                "the heap of this module's test tasks has to be recorded somewhere.",
        )

// ── The architecture suite has a task of its own ─────────────────────────────
//
// The gates in the architecture package read the WHOLE tree. One of them —
// `CommonMainKonsistScope` — parses 1,238 files of `commonMain` with Konsist,
// and that scope is built once per JVM. Four forks built it four times: a
// quarter of the suite's CPU spent parsing the same tree four times over.
//
// So the arch suite runs in its own task with ONE fork. The scope is built
// once, and the classes that do not read the tree keep their four forks.
//
// The split is by PACKAGE and not by moving files: both tasks run the same
// compiled test classes and partition them with a filter, so an `internal`
// declaration is the same object in both and the shared fixtures stay shared.
//
// The arch gates' inputs are declared on THIS task and not on `jvmTest` — see
// the `archTask` flag in the block below. A gate that cannot be invalidated by
// the change it watches reports a verdict about a file it never re-read, and
// that is worse than no gate at all.
//
// The PACKAGE is declared once, in `config/docs/arch-suite.properties`, and
// read from there by this build and by the gates that have to agree with it
// (`scripts/check-test-runs.py`, `scripts/check-slow-tests-ran.py`,
// `scripts/test-impact-map.py`). It used to be written down in four places,
// and a rename that reached one of them left the others naming a package that
// no longer existed — each of those gates still reported green, because a
// gate that looks for a suite that is not there counts nothing instead of
// failing.
val archSuite =
    Properties().apply {
        rootProject.file("config/docs/arch-suite.properties").inputStream().use { load(it) }
    }
val archPackage =
    archSuite.getProperty("arch.package")
        ?: throw GradleException(
            "config/docs/arch-suite.properties declares no arch.package — the package the " +
                "architecture gates live in has to be recorded somewhere.",
        )
// The production source roots outside :shared's own commonMain that the
// architecture gates read as *sources*.
//
// They are declared once and used twice: as the roots the gate scans, and as the
// task's inputs. Both matter. A root that is not declared is a root that is not
// scanned, and a scan of less code reports green exactly like a scan of all of
// it. A root that is scanned but not an *input* is worse: the task is
// UP-TO-DATE after a change to that root, so the gate does not run and reports
// the answer it gave yesterday — a stale green, which is the failure mode that
// costs the most to notice.
val archScannedRoots =
    listOf(
        "shared/src/androidMain/kotlin",
        "shared/src/jvmMain/kotlin",
        "shared/src/jvmAndroidMain/kotlin",
        "desktopApp/src/main/kotlin",
    )

// The production root every gate reads but that is not one of the roots above:
// `:shared`'s own `commonMain`. The rich-text boundary gate walks it, so a change
// to it has to run the gate again — a root that is scanned but not an *input*
// leaves the task UP-TO-DATE and reports the answer it gave yesterday.
val archCommonMainRoot = "shared/src/commonMain/kotlin"

// The other production roots the architecture gates read through the shared
// Konsist scope — `:core-domain`, `:core-database` and `:mvi`.
//
// They are read as *sources* by the gates (the rich-text boundary gate walks them
// with the rest of the scope), so a change to one of them has to run the gates
// again. A root that is scanned but not an *input* leaves the task UP-TO-DATE and
// the gates answer with yesterday's verdict — the stale green, which is the
// failure mode that costs the most to notice.
val archScopeRoots =
    listOf(
        "core-domain/src/commonMain/kotlin",
        "core-database/src/commonMain/kotlin",
        "mvi/src/commonMain/kotlin",
    )

val archTest =
    tasks.register<Test>("archTest") {
        description = "The architecture gates — the ones that read the whole tree."
        group = "verification"
        val jvmTestSources = sourceSets.getByName("jvmTest")
        testClassesDirs = jvmTestSources.output.classesDirs
        classpath = jvmTestSources.runtimeClasspath
        filter { includeTestsMatching("$archPackage.*") }

        // The roots the gates read, declared as inputs: a change to any of them
        // has to run the gates again, or the answer is the one from yesterday.
        archScannedRoots.forEachIndexed { index, path ->
            inputs
                .dir(rootProject.layout.projectDirectory.dir(path))
                .withPropertyName("archScannedRoot$index")
                .withPathSensitivity(PathSensitivity.RELATIVE)
        }
        // `commonMain` is read by the gates as well — the rich-text boundary
        // gate walks it for the adapter's own files — so it is an input here.
        inputs
            .dir(rootProject.layout.projectDirectory.dir(archCommonMainRoot))
            .withPropertyName("archCommonMainRoot")
            .withPathSensitivity(PathSensitivity.RELATIVE)
        // The rest of the scope's roots: read by the gates, so they are inputs too.
        archScopeRoots.forEachIndexed { index, path ->
            inputs
                .dir(rootProject.layout.projectDirectory.dir(path))
                .withPropertyName("archScopeRoot$index")
                .withPathSensitivity(PathSensitivity.RELATIVE)
        }
        // The fixtures the positive controls read. They are files on disk that
        // never compile, so nothing else would tell the task that they changed.
        inputs
            .dir(layout.projectDirectory.dir("src/jvmTest/fixtures"))
            .withPropertyName("archFixtureRoot")
            .withPathSensitivity(PathSensitivity.RELATIVE)
        // The Koog-removal gate (#3569) reads the whole repository: every Kotlin
        // source — production *and* tests — and every Gradle file that could name
        // the dependency. Koog can come back in two ways, and a gate that watched
        // only one of them would watch the easier one.
        //
        // Declared as a file collection rather than a directory: the build
        // directories are excluded, so the task stays UP-TO-DATE when only build
        // output changed, and a new module is picked up without a list to keep in
        // sync. A root that is scanned but not an *input* leaves the task
        // UP-TO-DATE and the gate reports the answer it gave yesterday — the stale
        // green, which is the failure mode that costs the most to notice.
        inputs
            .files(
                rootProject.fileTree(rootProject.projectDir) {
                    exclude(
                        "**/build/**",
                        "**/.git/**",
                        "**/.gradle/**",
                        "**/node_modules/**",
                        "**/out/**",
                        "**/.idea/**",
                    )
                    include("**/*.kt", "**/*.gradle.kts", "**/*.gradle", "**/libs.versions.toml")
                },
            ).withPropertyName("koogScanFiles")
            .withPathSensitivity(PathSensitivity.RELATIVE)
        // The fork count is set in the `jvmTest`/`archTest` block below, where both
        // tasks are configured together: one fork for this one, four for the rest.
        // The merge is the same — a retried class must not be counted twice by the
        // run floor. `mergeReruns` itself is set for every test task in the root
        // `build.gradle.kts`; this line only records that this task depends on it.
    }

// The Related Tasks picker, measured on a restored synthetic dataset.
//
// It is a program and not a test: the dataset is a file that lives outside the
// test run, and a test that needed one would either skip itself or fail for a
// reason that has nothing to do with the claim. The dataset comes from the
// shared generator of #3090:
//
//   ./gw :import-cli:run --args="generate --profile 10k --seed 4242 --output build/perf/10k.zip"
//   ./gw :shared:relatedTaskPickerPerf -Pperf.archive=$PWD/build/perf/10k.zip
//
// A dataset that does not fit a backup archive is generated as a dataset
// directory (`--format dir`) and named with `-Pperf.dataset` instead:
// the two forms are different things, and the harness reads them differently.
//
// Read at configuration time on purpose: the configuration cache refuses a
// provider captured in a task action, and the values are the task's inputs —
// a different dataset is a different measurement, and the cache entry for the
// old one must not be reused.
val perfArchivePath = providers.gradleProperty("perf.archive").getOrElse("")
val perfDatasetPath = providers.gradleProperty("perf.dataset").getOrElse("")
val perfIterations = providers.gradleProperty("perf.iterations").getOrElse("10")
val perfWarmup = providers.gradleProperty("perf.warmup").getOrElse("3")
val perfOwner = providers.gradleProperty("perf.owner").getOrElse("perf-owner")
// Which experiment the dependency-query harness runs. The harness is one
// program with one dataset pipeline and one set of arguments; the experiments
// it can run differ in what they ask of the database, not in how the dataset is
// restored or how the arguments are read.
val perfExperiment = providers.gradleProperty("perf.experiment").getOrElse("sql-forms")
val relatedTaskPickerPerf =
    tasks.register<JavaExec>("relatedTaskPickerPerf") {
        description = "Measures the Related Tasks picker on a restored synthetic dataset."
        group = "verification"
        val jvmTestSources = sourceSets.getByName("jvmTest")
        classpath = jvmTestSources.runtimeClasspath
        mainClass.set("com.singularity.todo.feature.tasks.performance.RelatedTaskPickerPerformanceHarnessKt")
        // The heap is READ, not written here: the record of the module's budget
        // lives in `config/docs/gradle-memory-budget.properties`, and the gate
        // checks that this module's heap is the recorded one — a module that
        // names a heap of its own is a module whose heap the record holds.
        maxHeapSize = testTaskHeap
        // The dataset is a file outside the build directory, so there is nothing
        // to compare the outputs against: the task always runs.
        outputs.upToDateWhen { false }
        args(
            "--archive=${if (perfArchivePath.isBlank()) "" else File(perfArchivePath).absolutePath}",
            "--dataset=${if (perfDatasetPath.isBlank()) "" else File(perfDatasetPath).absolutePath}",
            "--iterations=$perfIterations",
            "--warmup=$perfWarmup",
            "--owner=$perfOwner",
        )
    }

// The user-scoped dependency reads, measured on a restored synthetic dataset.
//
// The same program shape as the picker harness above: a program, not a test, and
// the same dataset source — the shared generator of #3090:
//
//   ./gw :import-cli:run --args="generate --profile 100k --seed 4242 --output $PWD/build/perf/100k.zip"
//   ./gw :shared:dependencyQueryPerf -Pperf.archive=$PWD/build/perf/100k.zip
//
// The same task runs the second experiment of #3196 — the per-read overhead, the
// call around the statement — with `-Pperf.experiment=read-overhead`. One
// program, one dataset pipeline, one set of arguments: the experiments differ
// in what they ask of the database, not in how the dataset is restored.
//
//   ./gw :import-cli:run --args="generate --profile 100k --seed 4242 --tags 30 \
//     --dependency-density 0.1 --format dir --output $PWD/build/perf/100k-tags"
//   ./gw :shared:dependencyQueryPerf -Pperf.experiment=read-overhead \
//     -Pperf.dataset=$PWD/build/perf/100k-tags
val dependencyQueryPerf =
    tasks.register<JavaExec>("dependencyQueryPerf") {
        description = "Measures the user-scoped dependency reads on a restored synthetic dataset."
        group = "verification"
        val jvmTestSources = sourceSets.getByName("jvmTest")
        classpath = jvmTestSources.runtimeClasspath
        mainClass.set("com.singularity.todo.feature.tasks.performance.DependencyQueryPerformanceHarnessKt")
        maxHeapSize = testTaskHeap
        outputs.upToDateWhen { false }
        args(
            "--experiment=$perfExperiment",
            "--archive=${if (perfArchivePath.isBlank()) "" else File(perfArchivePath).absolutePath}",
            "--dataset=${if (perfDatasetPath.isBlank()) "" else File(perfDatasetPath).absolutePath}",
            "--iterations=$perfIterations",
            "--warmup=$perfWarmup",
            "--owner=$perfOwner",
        )
    }

// The FTS task-title ordering cost, measured on a restored synthetic dataset.
//
// Same shape as the picker/dependency harnesses: a program, not a test. The
// dataset comes from the shared generator of #3090:
//
//   ./gw :import-cli:run --args="generate --profile 10k --seed 4242 --output $PWD/build/perf/10k.zip"
//   ./gw :shared:ftsOrderingPerf -Pperf.archive=$PWD/build/perf/10k.zip
val ftsOrderingPerf =
    tasks.register<JavaExec>("ftsOrderingPerf") {
        description = "Measures FTS task-title match vs ordering cost on a restored synthetic dataset."
        group = "verification"
        val jvmTestSources = sourceSets.getByName("jvmTest")
        classpath = jvmTestSources.runtimeClasspath
        mainClass.set("com.singularity.todo.feature.search.performance.FtsOrderingPerformanceHarnessKt")
        maxHeapSize = testTaskHeap
        outputs.upToDateWhen { false }
        args(
            "--archive=${if (perfArchivePath.isBlank()) "" else File(perfArchivePath).absolutePath}",
            "--iterations=$perfIterations",
            "--warmup=$perfWarmup",
            "--owner=$perfOwner",
        )
    }

// JUnit Platform (Jupiter) — enables @Tag, @Nested, @ParameterizedTest, @TempDir, @AutoClose
tasks.withType<Test>().configureEach {
    // JUnit matches tags per class, so an over-narrow -Ptest.tags selection can discover
    // nothing — and the task would still report BUILD SUCCESSFUL. That is exactly how
    // `:desktopApp:test -Ptest.tags=fast,slow` ran zero tests for months. Discovering
    // nothing is a configuration error, not a pass.
    // Partial selection is the other half of the problem and is not detectable here;
    // `TestTagCoverageTest` (every test class carries a @Tag) is what keeps
    // `-Ptest.tags=fast,slow` from silently skipping the untagged majority.
    failOnNoDiscoveredTests = true

    useJUnitPlatform {
        // Jupiter parallel execution — classes run concurrently, methods within a class
        // also run concurrently by default (ExecutionMode.CONCURRENT).
        // Class-level parallelism is safe because:
        //   - no test touches the process-global Koin context, so no class needs its
        //     own JVM to keep a global apart (see NoGlobalKoinInJvmTestsTest)
        //   - MutableStateFlow in fakes handles concurrent StateFlow reads/writes
        //   - Room databases are opened per-class via @BeforeEach (see FakeDatabaseFactory)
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
            // `testAndroidHostTest` is exempt from an explicit tag list, and NOT by
            // accident. Robolectric is a JUnit4 runner, so its classes execute under the
            // Vintage engine — and the Vintage engine does not map Jupiter's `@Tag` onto
            // Platform tags, so `includeTags("fast","slow")` excludes them exactly like
            // an untagged class. `AndroidSyncDiGraphResolutionTest` compiled, was tagged
            // `@Tag("slow")`, and still did not run: 172 result files, none of them its.
            //
            // Applying a filter that provably cannot select anything in this source set
            // is worse than applying none: the filter reads as "these were considered"
            // and the class that #227 exists to protect was silently skipped. The
            // exemption keeps the task honest — it runs everything it contains, which is
            // what a source set holding exactly one test means.
            //
            // The default branch configures `excludeTags("slow")`, but that cannot exclude
            // a JUnit4 class either: Vintage maps only `@Category` onto Platform tags, so
            // a Jupiter `@Tag` is invisible to it. An explicit tag list drops the filter
            // altogether, which is the case CI uses.
            //
            // The hole itself is now checked, not just documented:
            // TestTagCoverageTest.tag_filtered_source_sets_run_on_an_engine_that_honours_tags
            // fails any *filtered* source set that declares a JUnit4 test, so this
            // exemption can no longer quietly spread to a source set the filter applies
            // to (#362).
            name == "testAndroidHostTest" && tags.isNotEmpty() && tags != listOf("all") -> {
                // Intentionally no filter — see above.
            }

            tags.isEmpty() -> {
                // Default: run everything EXCEPT @Tag("slow") — slow requires -Ptest.tags=slow
                excludeTags("slow")
            }

            // `-Ptest.tags=all` applies no tag filter at all. This is the only
            // setting that runs untagged tests, and JUnit's includeTags()
            // excludes them — so a CI step passing a tag list silently skips
            // every test that carries no @Tag. TestTagCoverageTest (arch) fails
            // the build for a class in a tag-filtered source set that has no
            // @Tag; the finding and the reasoning behind that gate's scope are in
            // `docs/decisions/2026-10-04-ci-test-tag-filter-and-vacuous-gates.md`.
            // (This pointer read `docs/decisions/deferred/an-untagged-test-class-...`,
            // which PR #645 deleted with the whole deferred/ tree; the deferred
            // entry had been promoted into that ADR.)
            tags == listOf("all") -> {
                Unit
            }

            else -> {
                includeTags(*tags.toTypedArray())
            }
        }
    }
    // Was the default ~512 MB, then 3 GB. The heap is MEASURED, not chosen: the full
    // population dies with `OutOfMemoryError: Java heap space` at 1024 MB (with the
    // Kover agent attached), and 1536 MB carries the whole suite without one.
    // Forked test JVMs do NOT inherit org.gradle.jvmargs (that's the daemon only).
    // HeapDumpPath is module-local so parallel test runs don't overwrite each
    // other's dumps. ADR 2026-10-22-gradle-memory-budget.
    //
    // The number itself is READ, not written here: `config/docs/gradle-memory-budget.properties`
    // holds it, and the gate checks that this module's heap is the recorded one.
    maxHeapSize = testTaskHeap
    jvmArgs(
        "-XX:+HeapDumpOnOutOfMemoryError",
        "-XX:HeapDumpPath=build/test-heap-dumps",
        // JVM-level crashes (SIGSEGV, SIGABRT, internal error) write an hs_err file here.
        //
        // Added because a fork of this task has died at least once with no failing test
        // and nothing to show for it afterwards. `build/test-heap-dumps/` is the one
        // directory under `build/` that no later run clears, so it is the only place a
        // crash report can be written and still be there to read tomorrow. The heap dump
        // directory, the reports and the results XML are all replaced by the next
        // successful run — which is exactly why that failure could not be diagnosed
        // afterwards. See `docs/decisions/2026-10-07-a-fork-that-died-left-no-evidence.md`.
        //
        // This catches the JVM dying, not the kernel killing it: SIGKILL from the OOM
        // killer produces no hs_err, and only the exit code Gradle prints. That case is
        // still open, and the file being absent is the evidence that distinguishes them.
        "-XX:ErrorFile=build/test-heap-dumps/hs_err_pid%p.log",
    )
}

// Per-class JVM forking is disabled (forkEvery = 0).
//
// It used to be 1 for three reasons, all of which no longer hold:
//   - Koin global state: no test uses it any more — every test builds its own
//     koinApplication graph, and NoGlobalKoinInJvmTestsTest rejects a global call.
//   - BackgroundFailureHandler: now a value, not process-wide mutable state.
//   - FileSystemContract temp paths: unique via RUN_ID (UUID) + atomic counter.
//
// The value is published as a system property and asserted by ForkEveryIsolationTest.
tasks.withType<Test>().matching { it.name == "jvmTest" || it.name == "archTest" }.configureEach {
    // True for the architecture task and false for the JVM test task. The arch
    // gates read trees the other tests do not, and their inputs are declared on
    // their own task — see the `archTest` task above.
    val archTask = name == "archTest"
    forkEvery = 0

    // The run manifest is written by the ROOT build script, for every module.
    // It used to be written here, by this module alone, and the gate that asks
    // "were the slow classes supposed to run here?" could only answer for
    // `shared`: for `desktopApp` — where 49 of 62 classes are slow — the
    // answer was a fallback that cannot tell "selected no slow class" from
    // "deliberately fast-only". That distinction is the whole question, so the
    // manifest is a convention, not a copy in one module.

    // Published so `ForkEveryIsolationTest` can assert the invariant instead of trusting a
    // comment here. Per-class forking is now off; there is no process-global Koin state
    // left for it to isolate.
    systemProperty("jvmTest.forkEvery", forkEvery.toString())

    // mergeReruns=true: retry attempts (when -Dretry.maxAttempts > 1 is passed) merge
    // into one <testcase> with a <flakyFailure> child, matching desktopApp. Without it
    // a retried shared test produces two <testcase> elements, and check-test-runs.py
    // counts both — the flake-rate aggregator reads the <flakyFailure> signal instead.
    // The setting itself lives in the root `build.gradle.kts`, where every test task
    // gets it; the reader in `scripts/src/traceability/junit_xml.py` depends on it.

    // The architecture gates run in `archTest` — they read the whole tree, and the
    // Konsist scope they build is per-JVM. See the `archTest` task above.
    if (!archTask) {
        filter { excludeTestsMatching("$archPackage.*") }
    }
    // Forks in parallel, each JVM reused across classes. `forkEvery = 1` used to isolate
    // KoinPlatform state between classes; it costs a JVM start per class, and at
    // 190 classes that was 7m58s of which the tests themselves were a fraction.
    // Parallel forks overlap the startup cost — each fork is still its own
    // process — and nothing needs the per-class process any more.
    //
    // Scaled to the machine AND capped by the budget: CI runners have 2-4 cores,
    // and four forks there oversubscribe rather than speed anything up. Half the
    // cores, and never more than the budget's count — the budget is the ceiling
    // the memory arithmetic fixes, and the core count is what the machine can
    // actually run at once. Taking only the budget's number oversubscribed the
    // small runners, which is what the ADR promised they would not do.
    //
    // It used to be `availableProcessors / 2` capped at eight, which on a
    // 16-core host made it eight — 12 GB of forks plus the 6144 MB daemon, half
    // again over the ceiling `config/docs/gradle-memory-budget.properties`
    // records. The count belongs there, beside the heap it multiplies.
    val budgetForks = memoryBudget.getProperty("test.forks.module.shared")?.toIntOrNull() ?: 4
    maxParallelForks =
        if (archTask) {
            // One fork for the architecture suite. The Konsist scope these gates
            // build is per-JVM, and building it costs a quarter of the suite's CPU:
            // four forks built the same scope four times. One fork builds it once.
            1
        } else {
            (Runtime.getRuntime().availableProcessors() / 2).coerceIn(1, budgetForks)
        }
    // Apply heap directly to the jvmTest fork — the global configureEach above
    // also sets this, but being explicit avoids ordering ambiguity.
    maxHeapSize = testTaskHeap
    // JFR profiling — enable with `-PJFR=true`. Records to build/reports/jfr/.
    // `jfc` settings file is in project root so it's not buried in build/.
    if (project.hasProperty("JFR")) {
        // Azul JDK 21: all JFR options go into `-XX:StartFlightRecording=...`
        // (no separate `-XX:FlightRecordingOptions=`). Path is absolute so it resolves
        // regardless of the fork's working directory (Gradle workers run from
        // shared/build/allure-results/, not project root).
        //
        // The path comes from the build directory, so it is this worktree's own.
        // It used to be an absolute path into one checkout, and every other
        // worktree wrote its recording into a directory that belonged to
        // somebody else — or, once that checkout was gone, nowhere at all.
        val jfrDir = layout.buildDirectory.dir("reports/jfr")
        doFirst { jfrDir.get().asFile.mkdirs() }
        jvmArgs(
            "-XX:+UnlockDiagnosticVMOptions",
            "-XX:+DebugNonSafepoints",
            "-XX:StartFlightRecording=" +
                "disk=false," +
                "filename=" + jfrDir.get().asFile.absolutePath + "/" + name + "-%p.jfr," +
                "dumponexit=true",
        )
    }
    // Absolute path to commonMain sources for ArchitectureTest (Konsist scope).
    // Passed as a system property instead of relying on the test JVM working dir,
    // which is not guaranteed to be the project directory.
    systemProperty(
        "commonMain.root",
        layout.projectDirectory
            .dir("src/commonMain/kotlin")
            .asFile.absolutePath,
    )
    // The repository root, for the gates that read the whole tree rather than one
    // module — the Koog-removal gate (#3569) walks every Kotlin source and every
    // Gradle file from here. A path rather than an assumption about where the JVM
    // was started: the test task's working directory is the Allure output folder,
    // so a relative path would resolve against the wrong place.
    systemProperty(
        "repo.root",
        rootProject.layout.projectDirectory.asFile.absolutePath,
    )
    // The search grammar's rule and citations moved to :core-domain with core/search.
    systemProperty(
        "coreDomain.root",
        rootProject.layout.projectDirectory
            .dir("core-domain/src/commonMain/kotlin")
            .asFile.absolutePath,
    )
    // The FTS DAO moved to :core-database; SearchCostDoesNotGrowTest reads it.
    systemProperty(
        "coreDatabase.root",
        rootProject.layout.projectDirectory
            .dir("core-database/src/commonMain/kotlin")
            .asFile.absolutePath,
    )
    // The MVI runtime moved to :mvi (#3270). The architecture scans have to read it: a root
    // missing from `CommonMainKonsistScope` or `SourceScan` does not fail, it reports green
    // over less code — the exact failure mode those scopes' own KDoc warns about.
    systemProperty(
        "mvi.root",
        rootProject.layout.projectDirectory
            .dir("mvi/src/commonMain/kotlin")
            .asFile.absolutePath,
    )
    // The production source sets that are NOT the commonMain roots, and that can
    // name the rich-editor library at all.
    //
    // `CommonMainKonsistScope` reads the commonMain roots. Outside them the
    // library is not on the compile classpath — `:shared` declares it as
    // `implementation`, so no consumer of `:shared` inherits it, and the compiler
    // refuses the import there. Two places can still name it: `:shared`'s own
    // platform source sets (they see the module's own dependency) and `:desktopApp`
    // (it declares the library itself). Those are the roots the rich-text boundary
    // gate has to read; a root that is not declared is a root that is not scanned,
    // and a scan of less code reports green exactly like a scan of all of it.
    systemProperty(
        "platformProductionRoots",
        archScannedRoots.joinToString(File.pathSeparator) { path ->
            rootProject.layout.projectDirectory
                .dir(path)
                .asFile.absolutePath
        },
    )
    // The fixtures the architecture gates' positive controls read. They sit
    // outside the Kotlin source path — they exist to be wrong — so the gates
    // have to be told where they are.
    systemProperty(
        "jvmTestFixtures.root",
        layout.projectDirectory
            .dir("src/jvmTest/fixtures")
            .asFile.absolutePath,
    )
    // Absolute paths to :shared's own test sources and resources, for the tests that
    // read files rather than calling code.
    //
    // `workingDir` below is set to `build/allure-results` so the Allure listener
    // writes where the upload step looks. That silently redefined what every
    // relative path in a test means: they used to resolve against the module
    // directory and now resolve against a build output directory. The symptom was
    // loud for the tests that read a known file — `GenuiSurfaceCorpusTest` and
    // `GenuiFirstAttemptReplayTest` failed with `FileNotFoundException` on
    // run 39005284790 — and quiet for the ones that walk a directory:
    // `SharedHarnessConventionsTest` found nothing and reported green over zero
    // files, which is the failure mode that costs the most to notice.
    //
    // Same reason as `commonMain.root` above: a property that says where the tree is,
    // rather than an assumption about where the JVM was started.
    systemProperty(
        "jvmTestSources.root",
        layout.projectDirectory
            .dir("src/jvmTest/kotlin")
            .asFile.absolutePath,
    )
    // commonTest compiles into jvmTest, so a source-reading gate that walks only
    // jvmTest/Kotlin reports green over a copy written in commonTest.
    systemProperty(
        "commonTestSources.root",
        layout.projectDirectory
            .dir("src/commonTest/kotlin")
            .asFile.absolutePath,
    )
    systemProperty(
        "jvmTestResources.root",
        layout.projectDirectory
            .dir("src/jvmTest/resources")
            .asFile.absolutePath,
    )
    // `PlatformSeamGuardTest` answers "is this seam injected anywhere?", and the seam
    // registry is a project-wide declaration — so the scan has to be project-wide too.
    // `HostEnvironmentPort`'s only production consumer is `AdrStorage`, which moved to
    // `:adr-core` when `:adr-cli` was cut off from `:shared` (#542). Without this the
    // guard reported an injected seam as an orphan: true for `:shared`, false for the
    // repository.
    systemProperty(
        "adrCoreCommonMain.root",
        rootProject.layout.projectDirectory
            .dir("adr-core/src/commonMain/kotlin")
            .asFile.absolutePath,
    )
    // Absolute path to desktopApp jvmTest sources for ViewModelTestCoverageTest, which
    // aggregates test roots across modules and so cannot be written relatively.
    //
    // `DesktopTestHarnessEnforcementTest` used to read this too, and no longer does:
    // it enforces :desktopApp's own conventions, so it moved to
    // `desktopApp/src/jvmTest` where the path is relative and the property was
    // unnecessary. The property stays for the remaining reader — see #153.
    systemProperty(
        "desktopAppJvmTest.root",
        layout.projectDirectory
            .dir("../desktopApp/src/jvmTest/kotlin")
            .asFile.absolutePath,
    )
    // Allure test reporting — results written to build/allure-results/
    //
    // The listener reads `allure.results.directory` from the SYSTEM PROPERTIES:
    // `AllureLifecycle.getDefaultWriter()` asks `PropertiesUtils.loadAllureProperties()`,
    // which is the classpath `allure.properties` plus `System.getProperties()`, and
    // falls back to a working-directory-relative `allure-results` only when the key
    // is absent. The comment that used to stand here claimed the key was NOT read
    // and that the path was always relative to the forked JVM's working directory.
    // That is wrong, and it cost a directory level: the results landed in
    // `build/allure-results/allure-results/` — one level deeper than every upload
    // glob, every report command and the CI artifact path expected.
    //
    // `workingDir` stays, because it answers a different question: the tests read
    // files relative to the module, and the working directory is what made those
    // paths resolve. The property decides where the RESULTS go; the working
    // directory decides where the test's own relative paths go.
    val allureDir =
        layout.buildDirectory
            .dir("allure-results")
            .get()
            .asFile
    systemProperty("allure.results.directory", allureDir.also { it.mkdirs() }.absolutePath)
    workingDir = allureDir
    // The tests above read files OUTSIDE :shared while they run, so those trees are
    // inputs to this task whether or not they feed the compiler. Without this, editing
    // a desktopApp or mcp-server test leaves :shared:jvmTest UP-TO-DATE, and an
    // architecture gate re-reports the previous run's verdict about files that have
    // since changed.
    //
    // Measured 2026-10-05: TestTagCoverageTest flagged a desktopApp class as untagged.
    // The class was given a tag, the run still failed, and the class was correctly
    // reported again and again — because nothing had invalidated the task. Only
    // --rerun-tasks produced the new, passing verdict. A gate that can report a stale
    // result is worse than no gate, because the stale result looks like a pass.
    //
    // These are the ARCH gates' inputs, and the arch gates have their own task
    // (`archTest`). Declaring them here would make a change to a desktopApp test
    // re-run the four hundred classes that do not read it.
    if (archTask) {
        inputs
            .dir(layout.projectDirectory.dir("../desktopApp/src/jvmTest/kotlin"))
            .withPropertyName("desktopAppJvmTestSources")
            .withPathSensitivity(PathSensitivity.RELATIVE)
        inputs
            .dir(layout.projectDirectory.dir("../mcp-server/src/test"))
            .withPropertyName("mcpServerTestSources")
            .withPathSensitivity(PathSensitivity.RELATIVE)
    }
    // The build files themselves, for `DetektSourceSetsAreAllScannedTest`, which reads
    // each module's `detekt.source` list. Found by being bitten: that test watches for
    // a source set being left out of the list, and editing the list did not re-run the
    // test — `:shared:jvmTest` was UP-TO-DATE and reported a verdict about a file it
    // had not re-read. A gate that cannot be invalidated by the change it watches is
    // worse than no gate, because its silence looks like a pass.
    // The arch gates read the build files, the flows and the skills — and the
    // arch gates have their own task, so these inputs are declared on it.
    if (archTask) {
        inputs
            .files(
                rootProject.file("shared/build.gradle.kts"),
                rootProject.file("androidApp/build.gradle.kts"),
                rootProject.file("desktopApp/build.gradle.kts"),
                rootProject.file("mcp-server/build.gradle.kts"),
            ).withPropertyName("moduleBuildFiles")
            .withPathSensitivity(PathSensitivity.RELATIVE)
        // The manifests, for `ScreenInspectorHostIsDebugOnlyTest`, which asserts that the
        // Android debug host is declared in `androidApp/src/debug` and **not** in
        // `androidApp/src/main`. Measured 2026-11-22 while writing the gate: with the
        // provider deliberately injected into the main manifest, the arch task reported
        // the previous run's GREEN and exited 0, because a manifest is not a compile input
        // of `:shared` and nothing invalidated the task. That is the same defect the
        // MaestroFlows input below exists for — a blocking gate re-reporting a verdict
        // about a file it never re-read — and it is why the input is declared here rather
        // than trusted to the source-set walk the test does.
        inputs
            .files(
                rootProject.file("androidApp/src/main/AndroidManifest.xml"),
                rootProject.file("androidApp/src/debug/AndroidManifest.xml"),
            ).withPropertyName("androidManifests")
            .withPathSensitivity(PathSensitivity.RELATIVE)
        // The Android app's source trees, for the same gate. Measured 2026-11-22: with a
        // file added under `androidApp/src/pro` that names the debug host, the arch task
        // reported UP-TO-DATE and exited 0 — `:shared` does not compile that tree, so
        // nothing invalidated the task, and the gate re-reported a verdict about files it
        // had never read. A whole directory rather than the three paths the test names
        // today: the point is that a *new* file in any of them is noticed.
        inputs
            .dir(rootProject.layout.projectDirectory.dir("androidApp/src"))
            .withPropertyName("androidAppSources")
            .withPathSensitivity(PathSensitivity.RELATIVE)
    }
    // MaestroFlowTagsTest walks up from commonMain.root to the worktree root and reads
    // Maestro/. That tree is not a compile input of :shared at all, so the gate went
    // UP-TO-DATE on every flow edit and re-reported the previous run's verdict.
    //
    // Measured 2026-10-04, with a probe rather than by reasoning: inject a valid
    // Maestro command carrying an unknown `id:` into a flow, run the gate twice with the
    // same filter, and the second run printed `:shared:jvmTest UP-TO-DATE` /
    // BUILD SUCCESSFUL with the bad selector still in the tree. That is the whole failure
    // mode — a blocking gate that reports green about a file it never re-read.
    //
    // The earlier fix on this task covered desktopApp and mcp-server because those were
    // the trees a hit happened to involve. This is the same defect one level over, and
    // the reason the invariant is now enforced by check-test-task-inputs.py rather than
    // by whoever touches it next.
    if (archTask) {
        inputs
            .dir(layout.projectDirectory.dir("../Maestro"))
            .withPropertyName("maestroFlows")
            .withPathSensitivity(PathSensitivity.RELATIVE)
    }
    // Passed in rather than derived. MaestroFlowTagsTest used to walk up four levels from
    // commonMain.root to find Maestro/, which produced a path no build file mentioned —
    // and an undeclared path is an undeclared path. Declaring it here also makes the
    // dependency visible to scripts/check-test-task-inputs.py, which fails when a
    // path-valued system property points outside its module with no input covering it.
    // A derived path is invisible to that gate by construction, which is why deriving it
    // was the defect rather than the style.
    systemProperty(
        "maestro.root",
        layout.projectDirectory
            .dir("../Maestro")
            .asFile.absolutePath,
    )
    // The search query grammar, read by `SearchQueryGrammarAgreementTest`.
    //
    // That test answers "does every rule in the grammar have a counterpart in the
    // code, and does every rule the code claims have one in the grammar?" — which
    // means it has to read the document itself, not a copy of it. The path is declared
    // rather than derived for the reason `maestro.root` is declared: a derived path
    // is invisible to scripts/check-test-task-inputs.py, which fails when a path-valued
    // system property points outside its module with no input covering it.
    systemProperty(
        "searchQueryGrammar.spec",
        rootProject.file("docs/specs/search-query-grammar.md").absolutePath,
    )
    // The document is not a compile input of :shared, so without this the task went
    // UP-TO-DATE on every grammar edit and re-reported the previous run's verdict —
    // a gate that cannot be invalidated by the change it watches.
    inputs
        .file(rootProject.file("docs/specs/search-query-grammar.md"))
        .withPropertyName("searchQueryGrammarSpec")
        .withPathSensitivity(PathSensitivity.RELATIVE)
    // The archive's inventory, read by `BackupInventoryTest`.
    //
    // That test answers "does the document account for every table of the
    // schema?" — which means it has to read the document itself and the schema
    // export, not a copy of either. The paths are declared rather than derived
    // for the reason `searchQueryGrammar.spec` is declared: a derived path is
    // invisible to scripts/check-test-task-inputs.py, which fails when a
    // path-valued system property points outside its module with no input
    // covering it.
    systemProperty(
        "backupDoc",
        rootProject.file("docs/architecture/backup.md").absolutePath,
    )
    // Neither the document nor the schema export is a compile input of :shared,
    // so without this the task went UP-TO-DATE on every edit of either and
    // re-reported the previous run's verdict — a gate that cannot be invalidated
    // by the change it watches.
    inputs
        .file(rootProject.file("docs/architecture/backup.md"))
        .withPropertyName("backupDoc")
        .withPathSensitivity(PathSensitivity.RELATIVE)
    inputs
        .dir(rootProject.layout.projectDirectory.dir("core-database/schemas"))
        .withPropertyName("roomSchemaExports")
        .withPathSensitivity(PathSensitivity.RELATIVE)
    // The backup bucket's RLS policy, read by `BackupBucketPolicyTest`.
    //
    // That test answers "is every policy on the backups bucket scoped to the
    // caller's own uid?" — a policy that checked only the bucket would let any
    // signed-in account read and delete another account's archives, so the check
    // has to read the migration itself rather than a copy of it. The path is
    // declared for the reason `searchQueryGrammar.spec` is declared: a derived
    // path is invisible to scripts/check-test-task-inputs.py, which fails when a
    // path-valued system property points outside its module with no input
    // covering it.
    systemProperty(
        "backupBucketPolicy.migration",
        rootProject.file("infra/supabase/migrations/2026-10-24-backup_storage_bucket.sql").absolutePath,
    )
    inputs
        .file(rootProject.file("infra/supabase/migrations/2026-10-24-backup_storage_bucket.sql"))
        .withPropertyName("backupBucketPolicyMigration")
        .withPathSensitivity(PathSensitivity.RELATIVE)
    // The text-field inventory in the skill, read by `TextFieldShapeConventionTest`.
    //
    // That test answers "is every text field in the app classified?" — and the
    // classification is published in two places: the registry in the test, and the
    // inventory table in the skill a developer reads before adding a field. The test
    // compares the two, so the skill is an input of the test and has to be declared:
    // edit the inventory, leave :shared:jvmTest UP-TO-DATE, and the gate re-reports a
    // verdict about a table it never re-read — the same failure mode as the Maestro
    // flows above.
    if (archTask) {
        inputs
            .dir(rootProject.layout.projectDirectory.dir(".agents/skills"))
            .withPropertyName("agentSkills")
            .withPathSensitivity(PathSensitivity.RELATIVE)
    }
    systemProperty(
        "skills.root",
        rootProject.layout.projectDirectory
            .dir(".agents/skills")
            .asFile.absolutePath,
    )
    // The Desktop packaging script, read by `JvmReminderSchedulerLauncherPathTest`.
    //
    // That test pins `/opt/singularity-todo/bin/singularity-todo` — the path a
    // `systemd --user` reminder unit executes — against jpackage's `packageName`, which
    // lives in this file. Two files, two modules, and until now zero references:
    // renaming the package would leave every Desktop reminder silently unable to fire,
    // discovered after installation.
    //
    // It also carries the premise: jpackage's default `installationPath` is
    // `/opt/<packageName>`, and no `/usr/bin` symlink is created. The test used to pin
    // `/usr/bin/<packageName>` on the belief that it was, which no package ever
    // produced; it was a constant compared with a constant and passed against the exact
    // bug it existed to prevent. The release pipeline now installs the real package and
    // runs the launcher before publishing (#664), so the path is checked against an
    // artifact rather than only against this file's opinion.
    //
    // The path is declared rather than derived. Deriving it from `commonMain.root` by
    // walking parent directories is exactly what the `maestro.root` comment above calls
    // out as the defect — an invisible path is invisible to the invalidation wiring too.
    // The file is already an input of this task via `moduleBuildFiles`, so editing it
    // re-runs the test rather than letting it report a stale pass.
    systemProperty(
        "desktopApp.buildScript",
        rootProject.file("desktopApp/build.gradle.kts").absolutePath,
    )
    // SyncPeriodicTriggerWiringTest reads the androidMain and jvmMain platform
    // modules. Same staleness hazard as above: edit a platform module, leave
    // :shared:jvmTest UP-TO-DATE, and the gate re-reports a verdict about the
    // binding it was supposed to have caught missing.
    if (archTask) {
        inputs
            .dir(layout.projectDirectory.dir("src/androidMain/kotlin"))
            .withPropertyName("androidMainSources")
            .withPathSensitivity(PathSensitivity.RELATIVE)
        inputs
            .dir(layout.projectDirectory.dir("src/jvmMain/kotlin"))
            .withPropertyName("jvmMainSources")
            .withPathSensitivity(PathSensitivity.RELATIVE)
        // The two trees the architecture gates read outside this module and outside
        // the compilation: the MVI runtime and the ADR core. `CommonMainKonsistScope`,
        // `SourceScan`, `MviBoundaryTest` and `PlatformSeamGuardTest` read them, and a
        // root that is not a compile input of this module is a dependency only Gradle
        // cannot see — so the gate would re-report the previous run's verdict about a
        // file it had never re-read.
        inputs
            .dir(rootProject.layout.projectDirectory.dir("mvi/src/commonMain/kotlin"))
            .withPropertyName("mviSources")
            .withPathSensitivity(PathSensitivity.RELATIVE)
        inputs
            .dir(rootProject.layout.projectDirectory.dir("adr-core/src/commonMain/kotlin"))
            .withPropertyName("adrCoreCommonMainSources")
            .withPathSensitivity(PathSensitivity.RELATIVE)
    }
    // Scan roots for ViewModelTestCoverageTest: it matches a production ViewModel
    // against the test classes that mention it, so it needs the commonTest and
    // jvmTest trees as well as commonMain. Absent properties make its top-level
    // vals throw, which surfaces as NoClassDefFoundError on the second test —
    // the first failure hides behind an initialiser error.
    systemProperty(
        "commonTest.root",
        layout.projectDirectory
            .dir("src/commonTest/kotlin")
            .asFile.absolutePath,
    )
    systemProperty(
        "jvmTest.root",
        layout.projectDirectory
            .dir("src/jvmTest/kotlin")
            .asFile.absolutePath,
    )
    // The exported Room schemas, read at runtime by the generated round-trip test.
    //
    // `MigrationRoundTripSupport.schemaFile(version)` resolves
    // `core-database/schemas/com.singularity.todo.core.database.AppDatabase/<version>.json`
    // and opens it. That tree is not a compile input of :shared, so the task's
    // up-to-date check did not see it: an export that changed — a re-export with
    // different columns, which is exactly the defect `check-room-schema-integrity.py`
    // now catches statically — left :shared:jvmTest UP-TO-DATE, and the round-trip
    // test re-reported a verdict about a schema it had never re-read.
    //
    // Declared as a directory rather than per version, because the test reads one file
    // per step and the set of steps changes with the chain.
    inputs
        .dir(layout.projectDirectory.dir("../core-database/schemas"))
        .withPropertyName("exportedRoomSchemas")
        .withPathSensitivity(PathSensitivity.RELATIVE)
    // The positive control of UnannotatedTestMemberTest reads a committed class that is
    // broken on purpose, and this tree is on no compile path, so nothing else declares
    // it. Declared here for the same reason as every input above: a gate that cannot be
    // invalidated by the change it watches reports a verdict about a file it never re-read.
    if (archTask) {
        inputs
            .dir(layout.projectDirectory.dir("src/jvmTest/fixtures"))
            .withPropertyName("jvmTestFixtures")
            .withPathSensitivity(PathSensitivity.RELATIVE)
    }
    // Per-platform source roots for SyncPeriodicTriggerWiringTest, which checks that
    // each platform module binds exactly one SyncPeriodicTrigger.
    //
    // Narrower than a single repo-root property on purpose. A property pointing at the
    // worktree root would satisfy check-test-task-inputs.py only by declaring the whole
    // repository as an input of :shared:jvmTest — which makes the task re-run on a
    // change to any file anywhere, and re-introduces at module scale the staleness that
    // gate exists to prevent. These two paths are inside :shared, so the trees they
    // name are declared as inputs above and nothing else is dragged in.
    systemProperty(
        "androidMain.root",
        layout.projectDirectory
            .dir("src/androidMain/kotlin")
            .asFile.absolutePath,
    )
    systemProperty(
        "jvmMain.root",
        layout.projectDirectory
            .dir("src/jvmMain/kotlin")
            .asFile.absolutePath,
    )
    // The two trees the roots above point at, declared as inputs of BOTH test tasks.
    //
    // They used to be declared nowhere at all, and the roots are handed to BOTH test
    // tasks — `SearchCostDoesNotGrowTest` and `FtsTaskTitleOrderingTest` read
    // `coreDatabase.root`, `SearchQueryGrammarAgreementTest` reads `coreDomain.root`,
    // and none of them live in the architecture package.
    //
    // A root handed to a task that does not declare it is a dependency Gradle cannot
    // see: the tree of `:core-database` is not on the JVM classpath at all, so editing
    // it invalidated nothing — and the gate that reads it went UP-TO-DATE and
    // re-reported the previous run's verdict about files it had never re-read.
    //
    // The trees are named, not the repository: two directories, each with the module it
    // belongs to. A whole-repo input would make the task re-run on a change to any file
    // anywhere, and re-introduce at module scale the staleness this gate exists to prevent.
    inputs
        .dir(rootProject.layout.projectDirectory.dir("core-domain/src/commonMain/kotlin"))
        .withPropertyName("coreDomainSources")
        .withPathSensitivity(PathSensitivity.RELATIVE)
    inputs
        .dir(rootProject.layout.projectDirectory.dir("core-database/src/commonMain/kotlin"))
        .withPropertyName("coreDatabaseCommonMainSources")
        .withPathSensitivity(PathSensitivity.RELATIVE)
    // Enable TAGS.md golden regeneration:
    //   ./gradlew :shared:jvmTest -PupdateGoldens=true
    if (project.findProperty("updateGoldens")?.toString() == "true") {
        systemProperty("update.goldens", "true")
    }
    // Build directory path for FailureContextExtension coroutine dump output.
    systemProperty(
        "shared.build.dir",
        layout.buildDirectory
            .get()
            .asFile.absolutePath,
    )
    // Global test timeout: makes CoroutinesTimeoutExtension fire on a hard-hang
    // (Extension catches the exception and writes coroutines-timeout.txt before the harness
    // marks the test as failed). 5 minutes is long enough for any real test; it exists
    // to catch infinite loops and deadlocks, not to bound normal execution.
    systemProperty("junit.jupiter.timeout.default", "300000")
    // -javaagent for kotlinx-coroutines-debug: required for JDK 21+ compatibility.
    // Resolved eagerly as a plain String (not via CommandLineArgumentProvider) to avoid
    // capturing the Gradle script object, which breaks the configuration cache.
    val coroutinesDebugAgentPath: String =
        configurations
            .named("coroutinesDebugAgent")
            .get()
            .resolve()
            .single { it.name.contains("debug") && it.name.endsWith(".jar") }
            .absolutePath
    jvmArgs("-javaagent:$coroutinesDebugAgentPath")
}

dependencies {
    coroutinesDebugAgent(libs.kotlinx.coroutines.debug)
    androidRuntimeClasspath(libs.compose.ui.tooling)

    // The Pkl tools — the fat jar with the Pkl evaluator AND the official
    // Kotlin code generator. They are on the classpath of the CODE GENERATION
    // TASK only: no compilation, no runtime and no application artifact ever
    // sees them.
    add("pklCodegen", libs.pkl.tools)

    // androidHostTest — the Android/Robolectric-capable source set. It holds the
    // Android-only tests — the ones whose code lives in `androidMain`, which the JVM
    // lane cannot reach — and every test `testAndroidHostTest` executes from commonTest.
    // That split once left the task green while `PlatformModule.android.kt` — the half
    // of the graph where the sync cycle shipped as a StackOverflowError at app start —
    // was resolved by nothing at all (#227).
    //
    // The stack below was declared 2026-10-07 for `AndroidSyncDiGraphResolutionTest`,
    // which needs a real `Context` because `platformModule()` reads `get<Context>()`
    // inside several `single` bodies. Each entry is load-bearing:
    //
    // - `robolectric` + `androidx-test-core` + `androidx-testExt-junit`: Robolectric and
    //   the AndroidX JUnit4 runner, which supplies the shadowed Android runtime.
    // - `junit-vintage-engine` (RuntimeOnly): **required**, not optional. Robolectric is
    //   a JUnit4 runner and this task runs the JUnit Platform, so without the Vintage
    //   engine the class is silently skipped and the task passes having run nothing.
    //
    //   The engine has a consequence that cost a full verification cycle to find: it does
    //   not map Jupiter's `@Tag` onto Platform tags, so `includeTags("fast","slow")` — which
    //   this task applies like every other — excludes a Robolectric class no matter what
    //   it is tagged. The test was tagged `@Tag("slow")` and still did not run: 172 result
    //   files, none of them its. `testAndroidHostTest` is therefore exempted from an
    //   explicit tag filter above, because a filter that provably cannot select anything
    //   in this source set reads as "considered" while skipping the one class that
    //   matters.
    //
    // - `compose-ui-test-junit4` (AndroidX, NOT the JetBrains multiplatform artifact —
    //   AndroidX is Robolectric-compatible, JetBrains is not) is deliberately NOT
    //   declared: a graph-resolution test composes no UI, and a dependency with no
    //   consumer keeps upgrading while nothing in the tree says it is unused.
    //
    // **A test landed here on 2026-10-08** — `AndroidNotifierTest`, which covers the
    // `POST_NOTIFICATIONS` matrix on `AndroidNotifier.isSupported`. It needs no Room and
    // no native library, which is why it runs where `AndroidSyncDiGraphResolutionTest`
    // could not: `ApplicationProvider` and `ShadowNotificationManager` are pure framework
    // shadows. The SQLite limitation below is therefore a property of *that* test, not a
    // property of this source set, and the two must not be conflated — "the source set
    // holds no tests" was true for a day and false the next.
    //
    // The finding that made it so: Room's bundled SQLite ships an Android `.so` that
    // Robolectric cannot load on this host, so `AndroidSyncDiGraphResolutionTest`
    // compiled, ran, and then failed with `UnsatisfiedLinkError: no sqliteJni in
    // java.library.path` the moment it built the database. The stack stays for that test
    // because the fix is a native library in `jniLibs`, not a build change. The finding
    // and the smallest fix were recorded as
    // "the-android-graph-test-runs-but-cannot-open-a-database" in
    // `docs/decisions/deferred/`, a tree PR #645 deleted along with 128 other
    // deferred entries migrated to GitHub issues; the finding itself is not lost,
    // it just has no file to point at.
    add("androidHostTestRuntimeOnly", libs.junit.vintage.engine)
    // The other three were described above as load-bearing and were not declared; the
    // Vintage engine alone puts JUnit4 on the Platform but supplies no Android runtime,
    // so a class annotated `@RunWith(RobolectricTestRunner::class)` needs the runner and
    // `ApplicationProvider` on the compile classpath to exist at all.
    add("androidHostTestImplementation", libs.robolectric)
    add("androidHostTestImplementation", libs.androidx.test.core)
    add("androidHostTestImplementation", libs.androidx.testExt.junit)
    // sqlite-bundled-jvm explicitly (not transitively from androidMain), so that
    // the linux_x64 native ends up in androidHostTestRuntimeOnly for extraction below.
    // Robolectric on Linux x86_64 needs this instead of sqlite-bundled-android.
    add("androidHostTestRuntimeOnly", "androidx.sqlite:sqlite-bundled-jvm:${libs.versions.sqlite.get()}")
}

// ---------------------------------------------------------------------------
// sqlite-bundled-jvm native extraction for Robolectric on Linux
// ---------------------------------------------------------------------------
// Robolectric on Linux x86_64 needs the native library from sqlite-bundled-jvm,
// which ships `natives/linux_x64/libsqliteJni.so`.  The android target's
// `sqlite-bundled` resolves to sqlite-bundled-android (ARM ABIs only), which
// Robolectric cannot load on this host.  The task below extracts the linux_x64
// native from the JVM artifact into build/sqlite-natives/linux_x64/ and the
// test JVM is started with that directory on java.library.path.

val sqliteNativesDir = layout.buildDirectory.dir("sqlite-natives/linux_x64")

// sqlite-bundled-jvm ships `natives/linux_x64/libsqliteJni.so`.  Robolectric loads it
// before any test code runs, so this is a process-level JVM argument, not a test system
// property.  The task walks the jar inside the resolvable extract configuration and
// extracts the one .so into build/sqlite-natives/linux_x64/ — a directory that is on
// java.library.path when the test JVM starts.
val extractSqliteNatives =
    tasks.register<Copy>("extractSqliteNatives") {
        duplicatesStrategy = DuplicatesStrategy.EXCLUDE
        val sqliteJar =
            configurations
                .named("sqliteBundledJvmExtractedFiles")
                .get()
                .files
                .single { it.name.contains("sqlite-bundled-jvm") }
        from(
            zipTree(sqliteJar).filter { entry ->
                entry.name == "libsqliteJni.so"
            },
        )
        into(sqliteNativesDir)
    }

// A resolvable configuration that extends androidHostTestRuntimeOnly so that
// extractSqliteNatives can iterate over its resolved files.  Without this, the
// runtime-only configuration is declared `canBeResolved=false` by the Android
// Gradle Plugin and cannot be used in a task's DOCl.
val sqliteBundledJvmExtractedFiles =
    configurations.create("sqliteBundledJvmExtractedFiles") {
        extendsFrom(configurations.getByName("androidHostTestRuntimeOnly"))
        isTransitive = false
    }
dependencies.add(
    "sqliteBundledJvmExtractedFiles",
    "androidx.sqlite:sqlite-bundled-jvm:${libs.versions.sqlite.get()}",
)

// The test JVM must start with the native library path pointing at the extracted
// directory.  Robolectric loads it before any test code runs, so this is
// jvmArgs (process start) rather than a test system property.  afterEvaluate is
// required because withHostTest {} registers the task after the script evaluates.
afterEvaluate {
    tasks.named<Test>("testAndroidHostTest") {
        jvmArgs("-Djava.library.path=${sqliteNativesDir.get().asFile.absolutePath}")
        dependsOn(extractSqliteNatives)
        // Robolectric fetches its Android SDK jars at *runtime*, with its own
        // resolver, not with Gradle: the default repository is
        // `https://repo1.maven.org/maven2` and the jars are large — the CI
        // runner got HTTP 429 (rate limit) on them, and six tests failed with
        // `initializationError` while nothing was wrong with the tests
        // themselves. A rate limit on the upstream is not a failure of this
        // branch, but it keeps the lane red.
        //
        // The Google mirror of Maven Central serves the same artifacts and
        // answers with 200/206, so the resolver is pointed at it. The property
        // is Robolectric's own (`robolectric.dependency.repo.url`, read in
        // `MavenRoboSettings`), and the local cache is checked first, so this
        // changes where a missing jar is fetched from and nothing else.
        systemProperty(
            "robolectric.dependency.repo.url",
            "https://maven-central.storage-download.googleapis.com/maven2",
        )
        // Allure results belong in the same directory as the other tasks' —
        // `shared/build/allure-results/`.
        //
        // The property is set for `jvmTest` and `archTest` further up, but this
        // task was left out of that block, and the listener's fallback is a
        // working-directory-relative `allure-results`: the results landed in
        // `shared/allure-results/` — the module root, outside `build/` — where
        // neither the report generator (it merges `<module>/build/allure-results`)
        // nor the CI upload glob ever looks. The 13 tests this task runs were
        // absent from the report, and nothing said so.
        //
        // Only the property, not `workingDir`: the working directory of this task
        // is the module root on purpose, and the tests resolve their paths from
        // there.
        val allureDir =
            layout.buildDirectory
                .dir("allure-results")
                .get()
                .asFile
        systemProperty(
            "allure.results.directory",
            allureDir.also { it.mkdirs() }.absolutePath,
        )
        // commonTest is inherited by androidHostTest by default and would re-run
        // ~2600 tests already covered by :shared:jvmTest. Narrow to this source
        // set's own classes only (Robolectric platform seams).
        include(
            "com/singularity/todo/core/adk/AdkCancellationAndroidTest.class",
            "com/singularity/todo/mcp/ToolSurfaceWiringTest.class",
            "com/singularity/todo/core/di/AndroidGraphResolutionTest.class",
            "com/singularity/todo/core/notifications/AndroidNotifierTest.class",
            "com/singularity/todo/core/notifications/NotificationPermissionRequesterTest.class",
            "com/singularity/todo/core/security/ArchiveCryptoGoldenAndroidTest.class",
            // The Android half of the backup decoder's budget. The decoder lives in
            // androidMain, and the JVM lane cannot reach it — so the one test that
            // says "the phone reads an archive under a budget" has to live here, and
            // this list is what makes the task run it.
            "com/singularity/todo/core/backup/AndroidBackupCodecBudgetTest.class",
            // The phone's move. `AndroidFileSystem` lives in androidMain and the
            // contract test that pins the `FileSystem` port lives in jvmTest, so
            // the phone's own implementation had no test at all — and the move is
            // what makes the backup's writes atomic.
            "com/singularity/todo/core/files/AndroidFileSystemMoveTest.class",
            // The phone's file *source*. `AndroidFileSource` lives in androidMain too:
            // the system picker hands back a `content://` URI, which `AndroidFileSystem`
            // cannot open, so this class streams it through the ContentResolver instead
            // (and closes the stream the caller cannot see).
            //
            // The class was written and compiled, and this list did not name it, so
            // `:shared:testAndroidHostTest` reported "No tests found for given includes"
            // for it and passed. The three tests were in the tree and in no run — the
            // silent non-execution that `AndroidFileSourceTest`'s own row in
            // `docs/testing/android-test-inventory.md` recorded as `investigate` (#3087).
            "com/singularity/todo/core/files/AndroidFileSourceTest.class",
            // The phone's document branch. The export publishes into a document of
            // somebody else's provider, and two things about that branch are the
            // app's business: the deletion of a document the export created and
            // failed to fill, and the size the provider reports for a document that
            // is there.
            "com/singularity/todo/core/files/AndroidFileSystemSafTest.class",
            // The E2E build starts after the spotlight tour (#2819). The module lives
            // in androidMain, so the JVM lane cannot reach it.
            "com/singularity/todo/test/stubs/TestOnboardingModuleTest.class",
            // The link-preview DNS hook as the Android artifacts see it. The client
            // lives in jvmAndroidMain (OkHttp on both platforms), but this class runs
            // it under Robolectric against the Android build of those dependencies, so
            // the Android wiring is exercised and not just the JVM one.
            "com/singularity/todo/core/linkpreview/LinkPreviewDnsHookTest.class",
            // The Android contract of the reminder's expected fire moment: the scheduler
            // puts the moment into the PendingIntent, the receiver reads it back, and the
            // delivery acts on it. Only the framework can hold that chain - the extras
            // live in a PendingIntent the shadow holds - so the JVM lane cannot reach it.
            "com/singularity/todo/feature/reminders/AlarmExpectedFireAtContractTest.class",
        )
    }
}

// ---------------------------------------------------------------------------
// detekt — static analysis (semantics; formatting is ktlint CLI)
// ---------------------------------------------------------------------------
detekt {
    config.setFrom(rootProject.file("config/detekt/detekt.yml"))
    baseline = rootProject.file("config/detekt/baseline-shared.xml")
    buildUponDefaultConfig = true
    ignoreFailures = false // PR 3.3: enforcing — baseline covers accepted debt
    source.setFrom(
        "src/commonMain/kotlin",
        "src/commonTest/kotlin",
        "src/jvmMain/kotlin",
        "src/jvmTest/kotlin",
        // Shared by the JVM and Android targets only — see the comment on the source set
        // declaration above. It holds the screen-inspector runtime, which the desktop host
        // drives and the Android debug host reaches, so both platforms serve one contract.
        // Issue #3074.
        "src/jvmAndroidMain/kotlin",
        "src/androidMain/kotlin",
        // `androidHostTest` is declared and configured — `androidHostTestRuntimeOnly`
        // pulls the JUnit Vintage engine — and it holds Kotlin sources: the
        // Android-only tests the include list above names, whose code lives in
        // `androidMain` and is out of the JVM lane's reach. The Robolectric graph
        // test for #227 is **not written**: `SyncDiGraphResolutionTest` lives in
        // `jvmTest` and resolves the common DI module, so it never loads the Android
        // platform modules, which is the half that has never been resolved by a test.
        //
        // It is listed here anyway because a source set that exists but is not scanned
        // is worse than one that does not exist: detekt reports nothing about a path it
        // was never given, so a defect in it would be invisible rather than absent.
        // `DetektSourceSetsAreAllScannedTest` keeps the list honest — it fails on any
        // source set that contains Kotlin and is not scanned, and on any listed path that
        // does not exist at all.
        //
        // No parentheses in these comments: `DetektSourceSetsAreAllScannedTest` extracts
        // this call's argument list with a regex that stops at the first closing paren
        // anywhere inside the call — including one written inside a comment — and would
        // then read a truncated list and report this source set as unscanned.
        "src/androidHostTest/kotlin",
    )
}

dependencies {
    detektPlugins(project(":detekt-rules")) // PassThroughUseCaseRule — flags thin wrappers in *UseCase.kt
}

// ---------------------------------------------------------------------------
// kover — code coverage for all KMP source sets
// ---------------------------------------------------------------------------
// No `kover { }` block here. Coverage is configured once, at settings level
// (settings.gradle.kts): the plugin applies itself to every project, so the
// `com.singularity.todo.*` instrumentation filter arrives here as a convention
// and the report is produced once for the whole build. A per-project report
// would measure only this project's own test tasks — which is exactly the gap
// that made every Compose flow test in desktopApp invisible to the number.

// ---------------------------------------------------------------------------
// exportSyncFieldAllowlist — the derived field lists, exported from the models
// ---------------------------------------------------------------------------
//
// The derivation lives in Kotlin, because only the compiler knows what a model's
// serial descriptor holds. The tools that need the lists are Python, and a gate
// that runs a compiler is a gate nobody runs. So the lists are exported from the
// compiled classes, and the export is committed; the seed generator and the gate
// read that instead of parsing the Kotlin source.
//
// This replaces a regular expression that read the Kotlin source and stopped at
// the first closing parenthesis — inside a comment — and so read a list that was
// three names short.

val exportSyncFieldAllowlist =
    tasks.register<JavaExec>("exportSyncFieldAllowlist") {
        description = "Exports the derived sync field lists to config/docs/sync-field-allowlist.json"
        group = "sync"
        val jvmClasses = layout.buildDirectory.dir("classes/kotlin/jvm/main")
        val target = rootProject.layout.projectDirectory.file("config/docs/sync-field-allowlist.json")
        mainClass.set("com.singularity.todo.core.sync.SyncFieldAllowlistExportKt")
        classpath(files(jvmClasses), configurations.named("jvmRuntimeClasspath"))
        args(target.asFile.absolutePath)
        inputs.files(jvmClasses)
        outputs.file(target)
        dependsOn("compileKotlinJvm")
        doFirst {
            target.asFile.parentFile.mkdirs()
        }
    }

// ---------------------------------------------------------------------------
// generateSyncFieldAllowlistSql — the seed, generated from the derived lists
// ---------------------------------------------------------------------------

tasks.register<DefaultTask>("generateSyncFieldAllowlistSql") {
    description = "Generates the sync_field_allowlist seed SQL from the derived field lists"
    group = "sync"
    inputs.file(rootProject.file("config/docs/sync-field-allowlist.json"))
    outputs.file(rootProject.file("infra/supabase/sync_field_allowlist_seed.sql"))
    dependsOn("exportSyncFieldAllowlist")
    doLast {
        providers.exec {
            commandLine(
                "python3",
                rootProject.file("infra/gen_sync_allowlist_sql.py").absolutePath,
                rootProject.projectDir.absolutePath,
            )
        }
    }
}

// ---------------------------------------------------------------------------
// verifySyncFieldAllowlist — the committed export is what the code exports
// ---------------------------------------------------------------------------
//
// The export task writes the file, so it cannot also report that the file is
// wrong: it would have already overwritten it. This check asks the exporter
// whether the committed file says what the models declare, and the exporter
// answers by comparing the parsed lists — the same comparison the JVM test
// (`SyncFieldAllowlistExportTest`) makes, through the same function, so the
// two cannot drift into calling the same file current and stale.
//
// It is cheap on purpose: it compiles the JVM classes and runs one main. The
// price of the fast answer is that it says "the export is stale" without saying
// what changed; the export task and the diff say that.
val verifySyncFieldAllowlist =
    tasks.register<JavaExec>("verifySyncFieldAllowlist") {
        description = "Fails when config/docs/sync-field-allowlist.json is not what the code exports"
        group = "verification"
        val jvmClasses = layout.buildDirectory.dir("classes/kotlin/jvm/main")
        val committed = rootProject.layout.projectDirectory.file("config/docs/sync-field-allowlist.json")
        mainClass.set("com.singularity.todo.core.sync.SyncFieldAllowlistExportKt")
        classpath(files(jvmClasses), configurations.named("jvmRuntimeClasspath"))
        args("--check", committed.asFile.absolutePath)
        inputs.files(jvmClasses)
        // The committed file is an input, not an output: this task reads it and
        // compares, and it must not write over what it is checking.
        inputs.file(committed)
        dependsOn("compileKotlinJvm")
    }

// ---------------------------------------------------------------------------
// exportToolSurface — the tool surface, exported from the compiled declarations
// ---------------------------------------------------------------------------
//
// The drift gate reads the tool surface out of the Kotlin *sources*, because a gate
// that runs a compiler is a gate nobody runs. This task is the other half: it reads
// the same surface out of the *compiled* classes and writes it to
// `config/docs/tool-surface.json`, and a test says the committed file is current. The
// gate then compares what it parsed with what the compiler saw — parsed == exported ==
// compiled — so a parser that misreads a class cannot pass unnoticed.
//
// The file is generated, and it is generated from the code: there is no second copy of
// a description anywhere, only a projection of the one that exists.

val exportToolSurface =
    tasks.register<JavaExec>("exportToolSurface") {
        description = "Exports the declared MCP tool surface to config/docs/tool-surface.json"
        group = "documentation"
        // The compiled JVM classes and the JVM runtime classpath, named the way the
        // module names them. The KMP target objects are awkward to reach from a build
        // script, and the class directories are what the task actually runs against.
        val jvmClasses = layout.buildDirectory.dir("classes/kotlin/jvm/main")
        val target = rootProject.layout.projectDirectory.file("config/docs/tool-surface.json")
        mainClass.set("com.singularity.todo.mcp.ToolSurfaceExportKt")
        classpath(files(jvmClasses), configurations.named("jvmRuntimeClasspath"))
        args(target.asFile.absolutePath)
        inputs.files(jvmClasses)
        outputs.file(target)
        dependsOn("compileKotlinJvm")
        doFirst {
            target.asFile.parentFile.mkdirs()
        }
    }

// acpBridgeProbe — the application's ACP client, against a real bridge.
//
// The tests talk to a fake agent: ours, taught to answer what our client expects.
// That proves the client and the fake agree with each other, and says nothing about
// whether they agree with the protocol — which is written by somebody else. This task
// runs the same client against a real bridge and prints what came back.
//
// It is a task and not a test because it needs a real `npx`, a real network and a
// real bridge: a test that cannot run is a skipped test, and this repository does not
// allow skipped tests. `scripts/acp-bridge-probe.py` is the way in.
//
// The task does not fail the build on a failed probe: the probe's verdict is its exit
// code, and the script is what reports it. A task that failed the build would make
// every build on this machine depend on whether the network was up.
//
// The default bridge lives in the probe, so that the task and the probe cannot
// disagree about it. The script carries the same default, because a script has to
// know what it is about to drive before it hands it over — the two copies are the
// same string, and the script is the one a reader meets first.
// The task passes nothing when nobody said which bridge to drive, and the probe
// falls back to the Claude one — the bridge this repository registered first.
val acpBridgeProbe =
    tasks.register<JavaExec>("acpBridgeProbe") {
        description = "Drives the ACP client against a real agent bridge and prints what came back"
        group = "verification"
        val jvmClasses = layout.buildDirectory.dir("classes/kotlin/jvm/main")
        mainClass.set("com.singularity.todo.feature.ai.acp.AcpBridgeProbeKt")
        classpath(files(jvmClasses), configurations.named("jvmRuntimeClasspath"))
        // The bridge's command line travels in a file, one argument per line: a command
        // line that travels as a string comes back as a string, and a path with a space
        // in it does not survive being split on spaces.
        val commandFile = providers.gradleProperty("acpBridgeFile").orNull
        val bridge =
            if (commandFile != null) {
                rootProject.file(commandFile).readLines().filter { it.isNotBlank() }
            } else {
                emptyList()
            }
        args(listOf(rootProject.layout.projectDirectory.asFile.absolutePath) + bridge)
        inputs.files(jvmClasses)
        dependsOn("compileKotlinJvm")
        // The bridge may be an `npx` invocation downloading its package on first use,
        // and that download is not the handshake.
        timeout.set(JavaDuration.ofMinutes(10))
        // The probe's own verdict is its exit code, and the script reads the verdict out
        // of the output — so a probe that did not connect is a report, not a failed build.
        isIgnoreExitValue = true
    }

// verifyToolSurface — the committed catalogue is what the code exports, checked
// without running the whole test suite.
//
// The export task writes the file, so it cannot also report that the file is
// wrong: it would have already overwritten it. The check therefore exports to a
// scratch file and compares. That is the fast half of the answer — the JVM test
// (`ToolSurfaceExportTest`) says the same thing, but it lives in a suite that takes
// twenty minutes, and a tool description that changed shape is found in CI instead
// of in the loop where it was written.
//
// It is cheap on purpose: it compiles the JVM classes and runs one main. The price
// of the fast answer is that it says "the catalogue is stale" without saying what
// changed; the export task and the diff say that.
val verifyToolSurface =
    tasks.register<JavaExec>("verifyToolSurface") {
        description = "Fails when config/docs/tool-surface.json is not what the code exports"
        group = "verification"
        val jvmClasses = layout.buildDirectory.dir("classes/kotlin/jvm/main")
        val committed = rootProject.layout.projectDirectory.file("config/docs/tool-surface.json")
        val scratch = layout.buildDirectory.file("tool-surface-verify.json")
        mainClass.set("com.singularity.todo.mcp.ToolSurfaceExportKt")
        classpath(files(jvmClasses), configurations.named("jvmRuntimeClasspath"))
        args(scratch.get().asFile.absolutePath)
        inputs.files(jvmClasses)
        // The committed file is an input, not an output: this task reads it and
        // compares, and it must not write over what it is checking.
        inputs.file(committed)
        outputs.file(scratch)
        dependsOn("compileKotlinJvm")
        doFirst {
            scratch
                .get()
                .asFile.parentFile
                .mkdirs()
        }
        doLast {
            val exported = scratch.get().asFile.readText()
            val current = committed.asFile.takeIf { it.isFile }?.readText()
            if (exported != current) {
                throw GradleException(
                    "config/docs/tool-surface.json is not what the code exports. " +
                        "Regenerate it with: ./gw :shared:exportToolSurface",
                )
            }
        }
    }

// Retro: stale shared-jvm.jar dependency — ensure test compile sees main classes/jar.
tasks.named("compileTestKotlinJvm") {
    dependsOn("jvmJar")
}
