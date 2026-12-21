package com.singularity.todo.pkl

import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.Property
import org.gradle.api.provider.SetProperty

/**
 * The DSL of the Pkl codegen plugin.
 *
 * The plugin does ONE thing: it turns Pkl modules into Kotlin, and it
 * registers that Kotlin as a source set of the consuming Kotlin Multiplatform
 * module. The DSL declares the five things that need to be declared for that
 * to happen — the modules, the evaluation inputs, the scripts that hold the
 * policy, the output, and the source sets — and nothing else.
 *
 * It is deliberately NOT a configuration framework: the plugin does not read
 * the environment, does not decide what a value means, and does not own the
 * shape of the configuration. The Pkl modules are the shape, the policy of
 * the evaluation is the plugin's, and the environment is the consumer's
 * business.
 */
abstract class PklCodegenExtension {
    /**
     * The name of the configuration, as the TASKS are named after it.
     *
     * `AppConfig` gives `generateAppConfig`, `evaluateAppConfig`,
     * `generateAppConfigValues` and `checkAppConfigPolicy` — the names the
     * rest of the build already knows. The name is not cosmetic: a task that
     * is renamed is a task that the CI, the hooks and the scripts have to be
     * told about, and a rename that nobody is told about is a task that runs
     * when nobody asked for it.
     */
    abstract val name: Property<String>

    /**
     * The directory that holds the Pkl modules of the configuration.
     *
     * It is the ROOT of the configuration: the modules of the configuration
     * are the ones under it, and nothing outside it is read.
     */
    abstract val modules: DirectoryProperty

    /**
     * The root module of the configuration, relative to [modules].
     *
     * The root module is the one the evaluation evaluates and the one the
     * generated types are named after.
     */
    abstract val rootModule: Property<String>

    /**
     * The class the root module generates, as the value channel writes it.
     */
    abstract val rootClass: Property<String>

    /**
     * The file that declares the APPROVED environment variables.
     *
     * The names in it are the only environment the evaluation may read, and
     * their values are an INPUT of the tasks that evaluate the configuration:
     * a build that ran with another value must not reuse the result of the
     * build before it.
     */
    abstract val allowlist: RegularFileProperty

    /**
     * The checkout's own `local.properties`.
     *
     * It is the per-checkout channel of the values: a developer puts the
     * project their build talks to there, and CI puts it in the environment
     * instead. The file is OPTIONAL — a checkout without one is a supported
     * checkout — and the values it carries are read only for the keys the
     * allowlist names.
     *
     * The environment wins over the file: a build that says what it wants
     * says it louder than a file that says what it usually wants.
     */
    abstract val localProperties: RegularFileProperty

    /**
     * The fixtures the policy check is judged by.
     *
     * It is OPTIONAL, and it decides whether the check task exists at all: a
     * check is not a product, and a check that a build cache can restore is a
     * check that stops running.
     */
    abstract val fixtures: DirectoryProperty

    /**
     * Where the generated Kotlin lands.
     *
     * The layout under it is the plugin's: `types/` holds the generated types,
     * `values/` the generated values, and the evaluated module is the JSON file
     * named after the root module. Nothing generated is ever committed: the
     * whole tree is under `build/`.
     */
    abstract val outputDir: DirectoryProperty

    /**
     * The Kotlin Multiplatform source sets that compile the generated Kotlin.
     *
     * `commonMain` is the one the application uses, and it is the right one:
     * the generated Kotlin is plain Kotlin, and both shipped targets —
     * Android and JVM Desktop — must compile the same configuration. A
     * platform-specific registration would compile it twice and let the two
     * drift.
     */
    abstract val sourceSets: SetProperty<String>

    /**
     * The version of the JVM the Pkl tools run with.
     *
     * It is EXPLICIT and not inherited: the tools are Java programs, and the
     * JVM they run with is part of what the result depends on — a build
     * that ran with another JVM must not reuse the result of the build
     * before it. The default is the JVM the repository itself builds with.
     *
     * The choice is a version and not a path: a path is a property of the
     * machine, and a build cache entry that carries it does not travel to the
     * next machine.
     */
    abstract val javaVersion: Property<Int>
}
