package com.singularity.todo.pkl

import org.gradle.testkit.runner.BuildResult
import org.gradle.testkit.runner.GradleRunner
import java.io.File

/**
 * A project that applies the Pkl codegen plugin, for the tests to run against.
 *
 * The project is a REAL Kotlin Multiplatform project, and it runs the REAL
 * Pkl tools: the plugin under test is proved against the official CLI and
 * not against a stub of it. A stub would prove that the stub works.
 *
 * The tools are the jar of the repository's own catalogue — the same jar the
 * application configuration is built with — and they are put on the
 * classpath of the plugin's `pklTools` configuration, which is where the
 * plugin reads them from.
 *
 * The project declares ONE configuration, and the name of it is the name of
 * the consumer: `AppConfig` is the configuration of the repository, and
 * `MyConfig` is a second consumer of the same plugin. The tasks, the outputs
 * and the generated Kotlin are named after it.
 */
class TestProject(
    val dir: File,
    /** The jar of the Pkl tools. */
    val toolsJar: File,
    /** The build cache of the project, when it has one. */
    val buildCacheDir: File? = null,
    /** The name of the configuration, as the tasks are named after it. */
    val configurationName: String = "AppConfig",
    initialRootModule: String = "$configurationName.pkl",
    initialRootClass: String = configurationName,
) {
    /**
     * The version of the JVM the tools run with, when the test wants to
     * choose one.
     *
     * Setting it rewrites the build script of the project: the toolchain is
     * an input of the tasks, and a test that changes it proves that the
     * input is really an input.
     */
    var javaVersion: Int? = null
        set(value) {
            field = value
            write("build.gradle.kts", buildScript())
        }

    /**
     * The root module of the configuration, relative to the modules.
     *
     * Setting it rewrites the module and the build script of the project: the
     * root module is an input of the tasks, and a test that changes it proves
     * that the input is really an input.
     */
    var rootModule: String = initialRootModule
        set(value) {
            field = value
            writeModule()
            write("build.gradle.kts", buildScript())
        }

    /**
     * The class the root module generates.
     *
     * Setting it rewrites the module and the build script of the project: the
     * root class is an input of the value channel, and a test that changes it
     * proves that the input is really an input.
     */
    var rootClass: String = initialRootClass
        set(value) {
            field = value
            writeModule()
            write("build.gradle.kts", buildScript())
        }

    init {
        write("settings.gradle.kts", settings())
        write("build.gradle.kts", buildScript())
        write("allowlist.tsv", ALLOWLIST)
        writeModule()
        write("config/parts/Llm.pkl", LLM)
        copyFixtures()
    }

    /** The directory the generated Kotlin lands in. */
    val outputDir: File get() = File(dir, "build/generated")

    /** The file the probe task writes: the wiring it found. */
    val wiringSaw: File get() = File(dir, "build/wiring.txt")

    /** The runner of this project. */
    fun runner(vararg arguments: String): GradleRunner =
        GradleRunner
            .create()
            .withProjectDir(dir)
            .withPluginClasspath()
            .withEnvironment(environment())
            .withArguments(*arguments, "--stacktrace")
            .forwardOutput()

    /** Runs the build and returns its result. */
    fun build(vararg arguments: String): BuildResult = runner(*arguments).build()

    /** Runs the build and returns its output. */
    fun output(vararg arguments: String): String = runner(*arguments).build().output

    /** Runs the build with [environment] as the build's environment. */
    fun outputReplacingEnvironment(
        environment: Map<String, String>,
        vararg arguments: String,
    ): String {
        val runner = runner(*arguments)
        return runner.withEnvironment(environment).build().output
    }

    /** Runs the build with [environment] added to the environment of the build. */
    fun outputWithEnvironment(
        environment: Map<String, String>,
        vararg arguments: String,
    ): String {
        val runner = runner(*arguments)
        return runner
            .withEnvironment(environment() + environment)
            .build()
            .output
    }

    /** Runs the build, expects it to fail, and returns what it said. */
    fun failure(vararg arguments: String): String = runner(*arguments).buildAndFail().output

    /** The environment of the builds: the approved variable and nothing else. */
    private fun environment(): Map<String, String> = System.getenv() + mapOf(ALLOWLIST_VARIABLE to "test-identifier")

    /** Writes a file of the project. */
    fun write(
        path: String,
        content: String,
    ) {
        val file = File(dir, path)
        file.parentFile.mkdirs()
        file.writeText(content)
    }

    /** Every generated file of the project, by its path relative to the output. */
    fun generatedFiles(): Map<String, ByteArray> =
        outputDir
            .walkTopDown()
            .filter { it.isFile }
            .associate { it.relativeTo(outputDir).path to it.readBytes() }

    /** The settings of the project. */
    private fun settings(): String {
        val settings = StringBuilder()
        settings.appendLine("rootProject.name = \"pkl-test\"")
        if (buildCacheDir != null) {
            // The build cache of the project, when the test wants one. The
            // directory is OUTSIDE the project, so that a copy of the project
            // — the relocation the tests do — finds the same cache entries.
            settings.appendLine()
            settings.appendLine("buildCache { local { directory = file(\"${buildCacheDir.absolutePath}\") } }")
        }
        return settings.toString()
    }

    /** The build script of the project. */
    private fun buildScript(): String {
        val script =
            """
            import org.jetbrains.kotlin.gradle.dsl.KotlinMultiplatformExtension

            plugins {
                // Both plugins come from the classpath the test runs with: the
                // plugin under test, and the Kotlin plugin the plugin under test
                // registers the generated Kotlin for.
                id("singularity.pkl")
                id("org.jetbrains.kotlin.multiplatform")
            }

            repositories {
                // The Google mirror of Central, before Central itself. The CI
                // runners lost access to repo.maven.apache.org (see the root
                // settings.gradle.kts); this generated project resolves its
                // Kotlin compiler-plugin classpath (kotlin-scripting-*) and
                // standard library here, and a cold CI cache has no other source
                // for them. The plugins are injected by TestKit and need no
                // repository — only the artifacts the compilation resolves do.
                maven {
                    name = "MavenCentralGoogleMirror"
                    url = uri("https://maven-central.storage-download.googleapis.com/maven2/")
                }
                mavenCentral()
            }

            // The Pkl tools: the jar of the repository's own catalogue, and the
            // files of `tools/` — a file added there changes the classpath of the
            // tools, and a classpath that changed is a tool that changed.
            dependencies {
                add("pklTools", files("${toolsJar.absolutePath}"))
                add("pklTools", fileTree("tools"))
            }

            pklCodegen {
                name.set("@@NAME@@")
                modules.set(layout.projectDirectory.dir("config"))
                rootModule.set("@@ROOT_MODULE@@")
                rootClass.set("@@ROOT_CLASS@@")
                allowlist.set(layout.projectDirectory.file("allowlist.tsv"))
                fixtures.set(layout.projectDirectory.dir("fixtures"))
                outputDir.set(layout.buildDirectory.dir("generated"))
                sourceSets.add("commonMain")
                @@JAVA_VERSION@@
            }

            // The Kotlin plugin the plugin under test registers the generated
            // Kotlin for.
            extensions.configure<KotlinMultiplatformExtension>("kotlin") {
                jvm()
            }

            // The probe: it writes what the wiring looks like, so that the test
            // asserts on the facts and not on the shape of a Gradle object.
            tasks.register("probePklWiring") {
                val projectRef = project
                val allTasks = project.tasks
                val configurations = project.configurations
                val output = layout.buildDirectory.file("wiring.txt").get().asFile
                doLast {
                    output.parentFile.mkdirs()
                    val kotlin = projectRef.extensions.findByName("kotlin")
                    val diagnostics =
                        listOf(
                            "hasKmp=" + projectRef.plugins.hasPlugin("org.jetbrains.kotlin.multiplatform"),
                            "kotlinClass=" + (kotlin?.javaClass?.name ?: "none"),
                            "kotlinIsKmp=" + (kotlin is KotlinMultiplatformExtension),
                        ).joinToString(" | ")
                    val dirs =
                        (kotlin as? KotlinMultiplatformExtension)
                            ?.sourceSets
                            ?.getByName("commonMain")
                            ?.kotlin
                            ?.srcDirs
                            ?.map { it.absolutePath }
                            ?.sorted()
                            ?: emptyList()
                    val compile = allTasks.getByName("compileKotlinJvm")
                    val dependencies =
                        compile.taskDependencies.getDependencies(compile).map { it.name }.sorted()
                    // The tools must not reach any other configuration: a
                    // configuration that extends the one that holds them is a
                    // configuration that puts them on a classpath.
                    val extendedBy =
                        configurations
                            .filter { configuration -> configuration.extendsFrom.any { it.name == "pklTools" } }
                            .map { it.name }
                            .sorted()
                    val names =
                        listOf(
                            "generate@@NAME@@",
                            "evaluate@@NAME@@",
                            "generate@@NAME@@Values",
                            "check@@NAME@@Policy",
                        )
                    // The INPUTS of a task, as the task DECLARES them: Gradle
                    // keeps the file-backed properties out of `inputs.properties`,
                    // and a declared input that is not in that map is still an
                    // input.
                    val declaredInputs = { task: org.gradle.api.Task ->
                        val declared = mutableSetOf<String>()
                        var type: Class<*>? = task.javaClass
                        while (type != null && type != org.gradle.api.Task::class.java) {
                            type.declaredMethods.forEach { method ->
                                val annotations = method.annotations.map { it.annotationClass.java.name }
                                val isInput =
                                    annotations.any { annotation ->
                                        annotation.endsWith(".Input") ||
                                            annotation.endsWith(".InputFile") ||
                                            annotation.endsWith(".InputFiles") ||
                                            annotation.endsWith(".InputDirectory") ||
                                            annotation.endsWith(".Classpath") ||
                                            annotation.endsWith(".OutputFile") ||
                                            annotation.endsWith(".OutputDirectory")
                                    }
                                if (isInput) {
                                    declared += method.name.removePrefix("get").replaceFirstChar { it.lowercase() }
                                }
                            }
                            type = type.superclass
                        }
                        declared.sorted().joinToString(",")
                    }
                    output.writeText(
                        buildString {
                            appendLine("diagnostics=" + diagnostics)
                            appendLine("srcdirs=" + dirs.joinToString(";"))
                            appendLine("compileDependencies=" + dependencies.joinToString(";"))
                            appendLine("toolsExtendedBy=" + extendedBy.joinToString(","))
                            appendLine("runtimeConfigurations=" + configurations.names.sorted().joinToString(";"))
                            appendLine(
                                "taskTypes=" +
                                    names.map {
                                        it + ":" + allTasks.getByName(it).javaClass.simpleName.removeSuffix("_Decorated")
                                    }
                                        .joinToString(";"),
                            )
                            appendLine(
                                "taskGroups=" +
                                    names.map { it + ":" + allTasks.getByName(it).group }.joinToString(";"),
                            )
                            // The INPUTS of the tasks, as Gradle sees them: the
                            // names are the property names of the task, and a
                            // property that is not an input is not in the map.
                            appendLine(
                                "taskInputs=" +
                                    names.map { name ->
                                        val task = allTasks.getByName(name)
                                        name + ":" + declaredInputs(task)
                                    }.joinToString(";"),
                            )
                            appendLine(
                                "toolchain=" +
                                    allTasks.getByName("generate@@NAME@@").inputs.properties["javaToolchain"],
                            )
                        },
                    )
                }
            }
            """.trimIndent()
        return script
            .replace("@@NAME@@", configurationName)
            .replace("@@ROOT_MODULE@@", rootModule)
            .replace("@@ROOT_CLASS@@", rootClass)
            .replace(
                "@@JAVA_VERSION@@",
                javaVersion?.let { "    javaVersion.set($it)" } ?: "",
            )
    }

    /** The root module of the configuration, as the module the project holds. */
    private fun writeModule() {
        write(
            "config/$rootModule",
            """
            module com.singularity.todo.core.config.$rootClass

            import "parts/Llm.pkl"

            /// The identifier the configuration reads from the approved environment.
            id: String = read("env:$ALLOWLIST_VARIABLE")

            /// The defaults of the language-model client.
            llm: Llm = new Llm {}
            """.trimIndent() + "\n",
        )
    }

    /** The fixtures of the policy check, copied from the repository. */
    private fun copyFixtures() {
        repositoryFixtures().copyRecursively(File(dir, "fixtures"), overwrite = true)
    }

    companion object {
        /** The allowlist of the project: one approved variable, nothing else. */
        const val ALLOWLIST_VARIABLE = "APP_CONFIG_TEST_ID"

        private val ALLOWLIST =
            """
            # The approved environment of the test project.
            $ALLOWLIST_VARIABLE	public-identifier	the identifier the configuration reads
            """.trimIndent() + "\n"

        /** The section of the configuration: a module of its own. */
        private val LLM =
            """
            module com.singularity.todo.core.config.Llm

            /// The model the client uses when the user has no preference.
            defaultModelId: String(length > 0) = "gpt-4o-mini"

            /// The endpoint of the provider.
            openAiBaseUrl: String(length > 0) = "https://api.openai.com/v1"
            """.trimIndent() + "\n"

        /**
         * The fixtures of the policy check, as the repository declares them.
         *
         * The plugin is proved against the fixtures of THIS repository: they
         * are the scenarios the policy is written for, and a copy of them in
         * the test would be a copy that drifts.
         */
        fun repositoryFixtures(): File = File(repositoryRoot(), "config/test-fixtures/app-config")

        /** The root of the repository the tests run in. */
        fun repositoryRoot(): File {
            var directory = File(System.getProperty("user.dir")).absoluteFile
            while (true) {
                if (File(directory, "config/test-fixtures/app-config").isDirectory) {
                    return directory
                }
                directory = directory.parentFile ?: error("the root of the repository is not found")
            }
        }

        /**
         * The jar of the Pkl tools, as the test runtime classpath holds it.
         *
         * The tools are a dependency of the test, and the jar is found the
         * way every other classpath entry is: by the classpath itself.
         */
        fun toolsJar(): File {
            val classpath = System.getProperty("java.class.path").orEmpty().split(File.pathSeparator)
            return classpath
                .map { File(it) }
                .firstOrNull { it.isFile && it.name.startsWith("pkl-tools") }
                ?: error("the Pkl tools are not on the classpath of the test")
        }
    }
}
