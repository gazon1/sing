package com.singularity.todo.pkl

import org.gradle.api.Action
import org.gradle.api.GradleException
import org.gradle.api.Plugin
import org.gradle.api.Project
import org.gradle.api.Task
import org.gradle.api.file.Directory
import org.gradle.api.provider.Provider
import org.gradle.api.tasks.TaskProvider
import org.gradle.jvm.toolchain.JavaLanguageVersion
import org.gradle.jvm.toolchain.JavaLauncher
import org.gradle.jvm.toolchain.JavaToolchainService
import org.jetbrains.kotlin.gradle.dsl.KotlinMultiplatformExtension
import org.jetbrains.kotlin.gradle.tasks.KotlinCompilationTask

/**
 * The Pkl codegen plugin.
 *
 * It turns Pkl modules into Kotlin and registers the generated Kotlin as a
 * source set of the consuming Kotlin Multiplatform module. It exists so that
 * the integration is reusable: a module that wants generated configuration
 * applies the plugin and declares what it generates, and does not carry a
 * copy of the tasks, of their inputs and of their outputs.
 *
 * What the plugin does NOT do:
 *
 * - it does not evaluate anything at configuration time, and it reads no
 *   environment variable while the build script is evaluated — the approved
 *   values are read through providers, so a configuration cache entry never
 *   carries the value of the build before it;
 * - it does not put the Pkl tools on any runtime classpath. The tools are on
 *   the classpath of the TASKS, and of nothing else;
 * - it does not run anything but the OFFICIAL Pkl CLI. The policy of the
 *   evaluation, the value channel and the check of the generated tree are
 *   Kotlin, and they are here — one implementation, and no second one to
 *   drift away from it.
 */
class PklCodegenPlugin : Plugin<Project> {
    override fun apply(target: Project) {
        val extension = target.extensions.create(EXTENSION_NAME, PklCodegenExtension::class.java)

        // The configuration that holds the Pkl tools. It is created HERE and
        // not in the wiring below, so that the consumer's `dependencies {}`
        // block can add the tools to it: a configuration that exists only
        // after the build script was evaluated is a configuration that
        // nothing can depend on.
        target.configurations.create(TOOLS_CONFIGURATION) { configuration ->
            configuration.isCanBeConsumed = false
            configuration.isCanBeResolved = true
            configuration.description = "The Pkl tools: the evaluator and the official Kotlin code generator."
        }

        // The tasks are named after the configuration, and the name is known
        // only when the build script has declared it — which is why the
        // wiring happens after the evaluation of the script and not during the
        // application of the plugin.
        target.afterEvaluate {
            wire(target, extension)
        }
    }

    private fun wire(
        project: Project,
        extension: PklCodegenExtension,
    ) {
        if (!extension.name.isPresent) {
            throw GradleException(
                "the Pkl codegen plugin needs the name of the configuration: " +
                    "set `name` in the `pklCodegen` block",
            )
        }
        val name = extension.name.get()
        val tools = project.configurations.named(TOOLS_CONFIGURATION)

        // The output layout. It is the plugin's, and it is the same one the
        // application configuration has always had: the generated types, the
        // generated values and the evaluated module, all under one directory
        // that lives under `build/`.
        val outputDir = extension.outputDir
        val typesDir = outputDir.map { it.dir(TYPES_DIRECTORY) }
        val valuesDir = outputDir.map { it.dir(VALUES_DIRECTORY) }
        val evaluatedFile =
            extension.rootModule.flatMap { module ->
                outputDir.map { dir -> dir.file(module.removeSuffix(".pkl") + ".json") }
            }

        // The approved environment. The names come from the allowlist, and
        // the values come from the environment of the build — read through
        // providers, so that they are read when the task's inputs are
        // snapshotted and not when the build script is evaluated. A value read
        // at configuration time is captured by the configuration cache, and a
        // build that reused the entry would approve the names of the allowlist
        // as it was BEFORE the change.
        val allowlistText = project.providers.fileContents(extension.allowlist).asText
        val providers = project.providers
        val approvedEnvironment =
            providers.provider {
                PklPolicy
                    .approvedNames(allowlistText.get())
                    .mapNotNull { variable ->
                        providers.environmentVariable(variable).orNull?.let { variable to it }
                    }.toMap()
            }

        // The values of the checkout's own `local.properties`: the fallback of
        // the environment. The file is OPTIONAL, and it is read through a
        // provider, for the same reason the allowlist is: a value read while
        // the build script was evaluated is captured by the configuration
        // cache, and a build that reused the entry would keep the value of the
        // build before it.
        //
        // Only the keys the allowlist names are read: the file holds the keys
        // of the whole checkout, and a value that no approved variable names
        // is not configuration and not an input of the build.
        val localValues =
            providers.provider {
                val file = extension.localProperties.orNull ?: return@provider emptyMap()
                val text =
                    project.providers
                        .fileContents(file)
                        .asText
                        .orElse("")
                        .get()
                val local = PklPolicy.readLocalProperties(text)
                val approved = PklPolicy.approvedLocalKeys(allowlistText.get())
                local.filterKeys { approved.contains(it) }
            }

        // The JVM the Pkl tools run with. It is chosen EXPLICITLY, through the
        // toolchain service of Gradle, and not through the `java.home` of the
        // daemon: the choice is then a decision of the build and not an
        // accident of the machine it runs on. The identity of that JVM — its
        // vendor and its version — is an input of the tasks that run the
        // tools, so that a build that ran with another JVM does not reuse the
        // result of the build before it.
        val toolchains = project.extensions.getByType(JavaToolchainService::class.java)
        val launcher =
            toolchains.launcherFor { spec ->
                spec.languageVersion.set(JavaLanguageVersion.of(extension.javaVersion.getOrElse(JAVA_VERSION)))
            }
        val javaExecutable = launcher.map { it.executablePath.asFile.absolutePath }
        val javaToolchain = launcher.map { identity(it) }

        val generate =
            register(project, "generate" + name, PklCodegenTask::class.java) { task ->
                task.group = "build"
                task.description = "Generates the Kotlin of the $name configuration from the Pkl modules."
                task.pklModules.set(extension.modules)
                task.allowlist.set(extension.allowlist)
                task.rootModule.set(extension.rootModule)
                task.pklTools.from(tools)
                task.approvedEnvironment.set(approvedEnvironment)
                task.localValues.set(localValues)
                task.javaExecutable.set(javaExecutable)
                task.javaToolchain.set(javaToolchain)
                task.generatedTypes.set(typesDir)
            }

        val evaluate =
            register(project, "evaluate" + name, PklEvaluationTask::class.java) { task ->
                task.group = "build"
                task.description = "Evaluates the $name configuration Pkl module into JSON."
                task.pklModules.set(extension.modules)
                task.allowlist.set(extension.allowlist)
                task.rootModule.set(extension.rootModule)
                task.pklTools.from(tools)
                task.approvedEnvironment.set(approvedEnvironment)
                task.localValues.set(localValues)
                task.javaExecutable.set(javaExecutable)
                task.javaToolchain.set(javaToolchain)
                task.evaluatedModule.set(evaluatedFile)
            }

        val values =
            register(project, "generate" + name + "Values", PklValuesTask::class.java) { task ->
                task.group = "build"
                task.description = "Turns the evaluated $name configuration into Kotlin values."
                task.dependsOn(generate, evaluate)
                task.typesDir.set(typesDir)
                task.evaluatedFile.set(evaluatedFile)
                task.rootClass.set(extension.rootClass)
                task.outputDir.set(valuesDir)
            }

        // The check task exists when the fixtures exist: a check is not a
        // product, and a configuration that declares no fixtures has no policy
        // to prove.
        if (extension.fixtures.isPresent) {
            register(project, "check" + name + "Policy", PklPolicyCheckTask::class.java) { task ->
                task.group = "verification"
                task.description = "Proves the policy of the $name configuration evaluation."
                task.pklTools.from(tools)
                task.fixtures.set(extension.fixtures)
                task.javaExecutable.set(javaExecutable)
                task.javaToolchain.set(javaToolchain)
            }
        }

        registerSources(project, extension, typesDir, valuesDir, generate, values)
    }

    /**
     * The generated Kotlin is registered as a source set of the consuming
     * module, and every Kotlin compilation of that module depends on the
     * generation.
     *
     * The registration goes through the PUBLIC Kotlin Multiplatform API —
     * `kotlin { sourceSets { … } }` — and not through the Java `SourceSet` the
     * official Pkl plugin uses: that one does not exist in a Kotlin
     * Multiplatform module, and the Kotlin Gradle Plugin's internals are not
     * an API to build a plugin on.
     *
     * The dependency on the generation is EXPLICIT. A source directory that
     * is not an output of a task carries no dependency, and a compilation that
     * ran before the generation would compile the previous generation — or
     * nothing at all on a clean checkout.
     */
    private fun registerSources(
        project: Project,
        extension: PklCodegenExtension,
        typesDir: Provider<Directory>,
        valuesDir: Provider<Directory>,
        generate: TaskProvider<PklCodegenTask>,
        values: TaskProvider<PklValuesTask>,
    ) {
        if (!project.plugins.hasPlugin(KOTLIN_MULTIPLATFORM_PLUGIN)) {
            throw GradleException(
                "the Pkl codegen plugin registers the generated Kotlin in a Kotlin Multiplatform " +
                    "source set, and the module it is applied to does not apply the Kotlin " +
                    "Multiplatform plugin",
            )
        }
        val multiplatform = project.extensions.getByType(KotlinMultiplatformExtension::class.java)
        val sourceSets = extension.sourceSets.get()
        if (sourceSets.isEmpty()) {
            throw GradleException(
                "the Pkl codegen plugin needs at least one Kotlin Multiplatform source set: " +
                    "declare it in the `pklCodegen` block",
            )
        }
        sourceSets.forEach { sourceSetName ->
            multiplatform.sourceSets.named(sourceSetName).configure { sourceSet ->
                // The generated types live under `types/kotlin`: the official
                // Kotlin code generator writes them there, next to the Java
                // mapper resources that are removed afterwards.
                sourceSet.kotlin.srcDir(typesDir.map { it.dir("kotlin") })
                // The VALUES of the configuration, and not only its shape:
                // the channel writes them into the same source set, so every
                // target reads the same evaluated values.
                sourceSet.kotlin.srcDir(valuesDir)
            }
        }
        project.tasks.withType(KotlinCompilationTask::class.java).configureEach { task ->
            task.dependsOn(generate)
            task.dependsOn(values)
        }
    }

    private fun <T : Task> register(
        project: Project,
        name: String,
        type: Class<T>,
        configuration: Action<T>,
    ): TaskProvider<T> = project.tasks.register(name, type, configuration)

    internal companion object {
        private const val EXTENSION_NAME = "pklCodegen"
        private const val TOOLS_CONFIGURATION = "pklTools"
        private const val TYPES_DIRECTORY = "types"
        private const val VALUES_DIRECTORY = "values"
        private const val KOTLIN_MULTIPLATFORM_PLUGIN = "org.jetbrains.kotlin.multiplatform"

        /**
         * The JVM the Pkl tools run with.
         *
         * It is the version the daemon of this repository runs on
         * (`gradle/gradle-daemon-jvm.properties`), and the version the plugin
         * itself compiles with. The Pkl tools are Java 17 bytecode, and every
         * newer JVM runs them.
         */
        const val JAVA_VERSION = 21

        /**
         * The identity of a JVM: its vendor and its version.
         *
         * The path of the installation is NOT part of it: a path is a property of
         * the machine, and a build cache entry that carries it does not travel to
         * the next machine. The identity travels, and it is what says whether the
         * result of a build can be reused — two JVMs of the same vendor and the
         * same version are treated as the same tool, and the ADR says so.
         */
        internal fun identity(launcher: JavaLauncher): String {
            val metadata = launcher.metadata
            return "${metadata.vendor}:${metadata.languageVersion.asInt()}:${metadata.javaRuntimeVersion}"
        }
    }
}

/** The identity of a JVM, exposed for build logic and tests without widening the plugin internals. */
internal fun pklJvmIdentity(launcher: JavaLauncher): String = PklCodegenPlugin.identity(launcher)
