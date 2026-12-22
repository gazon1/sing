package com.singularity.todo.pkl

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.nio.file.Files

/**
 * The plugin, proved against a real Kotlin Multiplatform project and the
 * REAL Pkl tools.
 *
 * The tests assert on FACTS — the tasks that exist, the source directories
 * that were registered, the files that were written, the inputs the tasks
 * declare and the processes that ran — and not on the shape of a Gradle
 * object. A fact is a fact in the next version of Gradle too, and a shape is
 * not.
 *
 * The Pkl tools are the jar of the repository's own catalogue, and every
 * build in this suite runs the official CLI: a plugin that proved itself
 * against a stub of the tools would prove that the stub works.
 */
class PklCodegenPluginTest {
    @TempDir
    lateinit var dir: File

    @Test
    fun `the plugin registers the tasks of the configuration`() {
        val wiring = wiring()

        assertEquals(
            "generateAppConfig:PklCodegenTask;evaluateAppConfig:PklEvaluationTask;" +
                "generateAppConfigValues:PklValuesTask;checkAppConfigPolicy:PklPolicyCheckTask",
            wiring["taskTypes"],
            "the tasks are not the ones the plugin declares",
        )
        assertEquals(
            "generateAppConfig:build;evaluateAppConfig:build;generateAppConfigValues:build;" +
                "checkAppConfigPolicy:verification",
            wiring["taskGroups"],
            "the tasks are not in the groups the build lists them in",
        )
    }

    @Test
    fun `the generated Kotlin is registered in the common source set`() {
        val wiring = wiring()
        val sourceDirs = wiring["srcdirs"]!!.split(";")

        assertTrue(
            sourceDirs.any { it == File(dir, "project/build/generated/types/kotlin").absolutePath },
            "the generated types are not a source directory of the common source set: $sourceDirs",
        )
        assertTrue(
            sourceDirs.any { it == File(dir, "project/build/generated/values").absolutePath },
            "the generated values are not a source directory of the common source set: $sourceDirs",
        )
    }

    @Test
    fun `every Kotlin compilation depends on the generation`() {
        val wiring = wiring()
        val dependencies = wiring["compileDependencies"]!!.split(";")

        assertTrue(
            "generateAppConfig" in dependencies,
            "the compilation does not depend on the generation: $dependencies",
        )
        assertTrue(
            "generateAppConfigValues" in dependencies,
            "the compilation does not depend on the values: $dependencies",
        )
    }

    @Test
    fun `the Pkl tools are not on the runtime classpath`() {
        val wiring = wiring()

        assertEquals(
            "",
            wiring["toolsExtendedBy"],
            "the Pkl tools are on the classpath of the application",
        )
    }

    @Test
    fun `every value that changes the result is an input of the tasks`() {
        val wiring = wiring()
        val inputs = wiring["taskInputs"]!!.split(";").associate { it.substringBefore(":") to it.substringAfter(":") }

        listOf("generateAppConfig", "evaluateAppConfig").forEach { task ->
            val declared = inputs[task]!!.split(",")
            listOf(
                "pklModules",
                "allowlist",
                "rootModule",
                "pklTools",
                "approvedEnvironment",
                "javaToolchain",
            ).forEach { input ->
                assertTrue(
                    input in declared,
                    "$task does not declare $input as an input: $declared",
                )
            }
        }
        val values = inputs["generateAppConfigValues"]!!.split(",")
        listOf("typesDir", "evaluatedFile", "rootClass").forEach { input ->
            assertTrue(
                input in values,
                "generateAppConfigValues does not declare $input as an input: $values",
            )
        }
    }

    @Test
    fun `the path of the JVM is not an input of the tasks`() {
        val wiring = wiring()
        val toolchain = wiring["toolchain"]!!

        assertFalse(
            toolchain.contains(File.separator),
            "the identity of the JVM carries a path: $toolchain",
        )
        assertTrue(
            toolchain.isNotBlank(),
            "the tasks declare no identity of the JVM they run the tools with",
        )
        val parts = toolchain.split(":")
        assertTrue(
            parts.size >= 3,
            "the JVM identity does not carry vendor, language version and runtime version: $toolchain",
        )
        assertTrue(
            parts[1].toIntOrNull() != null,
            "the JVM identity does not carry a language version: $toolchain",
        )
        assertTrue(
            parts.drop(2).joinToString(":").isNotBlank(),
            "the JVM identity does not carry a runtime version: $toolchain",
        )
    }

    @Test
    fun `the generation writes the types, the values and the evaluated module`() {
        val project = project()
        project.build("generateAppConfig", "evaluateAppConfig", "generateAppConfigValues")

        assertTrue(
            File(project.outputDir, "types/kotlin/com/singularity/todo/core/config/AppConfig.kt").isFile,
            "the generated types are not there",
        )
        assertTrue(
            File(project.outputDir, "types/kotlin/com/singularity/todo/core/config/Llm.kt").isFile,
            "the generated types do not hold the section the configuration declares",
        )
        assertTrue(
            File(project.outputDir, "values/com/singularity/todo/core/config/AppConfigValues.kt").isFile,
            "the generated values are not there",
        )
        assertTrue(
            File(project.outputDir, "AppConfig.json").isFile,
            "the evaluated module is not there",
        )
    }

    @Test
    fun `the generated values carry the evaluated values`() {
        val project = project()
        project.build("generateAppConfig", "evaluateAppConfig", "generateAppConfigValues")

        val values = File(project.outputDir, "values/com/singularity/todo/core/config/AppConfigValues.kt").readText()

        assertTrue(
            values.contains("public object AppConfigValues"),
            "the values are not in the object the application reads: $values",
        )
        assertTrue(
            values.contains("const val ID: String"),
            "the identifier of the configuration is not a constant: $values",
        )
        assertTrue(
            values.contains("LLM_DEFAULT_MODEL_ID"),
            "the values of the section are not constants: $values",
        )
        assertTrue(
            values.contains("\"gpt-4o-mini\""),
            "the evaluated value is not in the generated Kotlin: $values",
        )
        assertTrue(
            values.contains("public val config: AppConfig"),
            "the generated values do not carry an instance of the generated type: $values",
        )
    }

    @Test
    fun `the generated tree carries no file whose content is the time of the run`() {
        val project = project()
        project.build("generateAppConfig")

        assertFalse(
            File(project.outputDir, "types/resources").exists(),
            "the Java mapper of the generator is still there — two clean builds would differ",
        )
    }

    @Test
    fun `the second run of the generation does not run it again`() {
        val project = project()
        project.build("generateAppConfig")

        val second = project.output("generateAppConfig")

        assertTrue(
            second.contains("generateAppConfig UP-TO-DATE") || second.contains("FROM-CACHE"),
            "the generation ran again although nothing changed: $second",
        )
    }

    @Test
    fun `the build cache restores the generation`() {
        val cache = File(dir, "build-cache")
        val project = project(cache)
        project.build("generateAppConfig", "--build-cache")

        // The outputs are gone: what is left is the cache.
        project.outputDir.deleteRecursively()
        val second = project.output("generateAppConfig", "--build-cache")

        assertTrue(
            second.contains("generateAppConfig FROM-CACHE"),
            "the build cache did not restore the generation: $second",
        )
        assertTrue(
            File(project.outputDir, "types/kotlin/com/singularity/todo/core/config/AppConfig.kt").isFile,
            "the restored generation wrote nothing",
        )
    }

    @Test
    fun `the configuration cache is reused`() {
        val project = project()
        project.build("generateAppConfig", "--configuration-cache")

        val second = project.output("generateAppConfig", "--configuration-cache")

        assertTrue(
            second.contains("Configuration cache entry reused"),
            "the configuration cache was not reused: $second",
        )
    }

    @Test
    fun `an approved environment variable invalidates the generation`() {
        val project = project()
        project.build("evaluateAppConfig")

        val second =
            project.outputWithEnvironment(
                mapOf(TestProject.ALLOWLIST_VARIABLE to "another-value"),
                "evaluateAppConfig",
            )

        assertTrue(
            second.contains("evaluateAppConfig") && !second.contains("evaluateAppConfig UP-TO-DATE"),
            "the value of an approved variable did not invalidate the evaluation: $second",
        )
        val evaluated = File(project.outputDir, "AppConfig.json").readText()
        assertTrue(
            evaluated.contains("another-value"),
            "the evaluated module does not carry the value of the build that evaluated it: $evaluated",
        )
    }

    @Test
    fun `a variable that is not approved does not invalidate the generation`() {
        val project = project()
        project.build("evaluateAppConfig")

        val second = project.outputWithEnvironment(mapOf("APP_CONFIG_NOT_APPROVED" to "whatever"), "evaluateAppConfig")

        assertTrue(
            second.contains("evaluateAppConfig UP-TO-DATE"),
            "a variable nobody approved invalidated the evaluation: $second",
        )
    }

    @Test
    fun `a changed Pkl tool invalidates the generation`() {
        val project = project()
        project.build("generateAppConfig")

        // A file on the classpath of the tools is a tool that changed.
        project.write("tools/extra.marker", "another tool\n")
        val second = project.output("generateAppConfig")

        assertTrue(
            !second.contains("generateAppConfig UP-TO-DATE"),
            "the changed tools did not invalidate the generation: $second",
        )
    }

    @Test
    fun `a changed allowlist invalidates the generation`() {
        val project = project()
        project.build("evaluateAppConfig")

        // The allowlist is an input of the evaluation: the names it holds
        // are what says which variables may be read at all.
        project.write(
            "allowlist.tsv",
            "# The approved environment of the test project.\n" +
                "${TestProject.ALLOWLIST_VARIABLE}\tpublic-identifier\tthe identifier the configuration reads\n" +
                "APP_CONFIG_SECOND_ID\tpublic-identifier\tthe second identifier\n",
        )
        val second = project.output("evaluateAppConfig")

        assertTrue(
            !second.contains("evaluateAppConfig UP-TO-DATE"),
            "the changed allowlist did not invalidate the evaluation: $second",
        )
    }

    @Test
    fun `a changed Java toolchain invalidates the generation`() {
        val other = otherJdk()
        assumeTrue(other != null, "this machine has no second JDK to change the toolchain to")

        val project = project()
        project.build("generateAppConfig")

        project.javaVersion = other!!.first
        val second = project.output("generateAppConfig")

        assertTrue(
            !second.contains("generateAppConfig UP-TO-DATE"),
            "the changed toolchain did not invalidate the generation: $second",
        )
    }

    @Test
    fun `the generation is byte-identical when it runs again`() {
        val project = project()
        project.build("generateAppConfig", "evaluateAppConfig", "generateAppConfigValues")
        val first = project.generatedFiles()

        project.outputDir.deleteRecursively()
        project.build("generateAppConfig", "evaluateAppConfig", "generateAppConfigValues")
        val second = project.generatedFiles()

        assertEquals(
            first.keys.sorted(),
            second.keys.sorted(),
            "the two generations wrote different files",
        )
        first.forEach { (path, bytes) ->
            assertTrue(
                bytes.contentEquals(second.getValue(path)),
                "$path differs between two generations of the same inputs",
            )
        }
    }

    @Test
    fun `the project can be relocated and generates the same bytes`() {
        val project = project()
        project.build("generateAppConfig", "evaluateAppConfig", "generateAppConfigValues")
        val first = project.generatedFiles()

        val moved = File(dir, "moved")
        project.dir.copyRecursively(moved, overwrite = true)
        File(moved, "build").deleteRecursively()
        val relocated = TestProject(moved, TestProject.toolsJar())
        relocated.build("generateAppConfig", "evaluateAppConfig", "generateAppConfigValues")
        val second = relocated.generatedFiles()

        assertEquals(first.keys.sorted(), second.keys.sorted(), "the relocated project generated other files")
        first.forEach { (path, bytes) ->
            assertTrue(
                bytes.contentEquals(second.getValue(path)),
                "$path differs in the relocated project",
            )
        }
    }

    @Test
    fun `the pipeline runs without python in the PATH`() {
        val project = project()
        val bin = File(dir, "bin")
        bin.mkdirs()
        // A PATH with a `java` and nothing else: no python3 is reachable.
        val java = File(System.getProperty("java.home"), "bin/java")
        Files.createSymbolicLink(File(bin, "java").toPath(), java.toPath())

        val output =
            project.outputWithEnvironment(
                mapOf("PATH" to bin.absolutePath),
                "generateAppConfig",
                "evaluateAppConfig",
                "generateAppConfigValues",
            )

        assertTrue(
            output.contains("generateAppConfig") && !output.contains("FAILED"),
            "the pipeline needs something that is not the JVM: $output",
        )
        assertTrue(
            File(project.outputDir, "values/com/singularity/todo/core/config/AppConfigValues.kt").isFile,
            "the pipeline wrote nothing without a python in the PATH",
        )
    }

    @Test
    fun `approved environment reaches Pkl and changes only invalidate when effective value changes`() {
        val project = project()
        project.write(
            "config/AppConfig.pkl",
            """
            module com.singularity.todo.core.config.AppConfig

            import "parts/Llm.pkl"

            /// The identifier the configuration reads from the approved environment.
            id: String = read("env:${TestProject.ALLOWLIST_VARIABLE}")

            /// The defaults of the language-model client.
            llm: Llm = new Llm {}
            """.trimIndent() + "\n",
        )
        project.build("evaluateAppConfig")

        val upToDate =
            project.outputWithEnvironment(
                mapOf(TestProject.ALLOWLIST_VARIABLE to "test-identifier"),
                "evaluateAppConfig",
            )
        assertTrue(
            upToDate.contains("evaluateAppConfig UP-TO-DATE"),
            "same effective approved value should not invalidate evaluation: $upToDate",
        )

        val changed =
            project.outputWithEnvironment(
                mapOf(TestProject.ALLOWLIST_VARIABLE to "changed-identifier"),
                "evaluateAppConfig",
            )
        assertFalse(
            changed.contains("evaluateAppConfig UP-TO-DATE"),
            "changed effective approved value must invalidate evaluation: $changed",
        )
        val evaluated = File(project.outputDir, "AppConfig.json").readText()
        assertTrue(
            evaluated.contains("changed-identifier"),
            "evaluated output does not reflect changed approved value: $evaluated",
        )
    }

    @Test
    fun `hostile ambient java options and unrelated env do not reach the Pkl child process`() {
        val project = project()
        project.write(
            "config/AppConfig.pkl",
            """
            module com.singularity.todo.core.config.AppConfig

            import "parts/Llm.pkl"

            /// The identifier the configuration reads from the approved environment.
            id: String = read("env:${TestProject.ALLOWLIST_VARIABLE}")

            /// The defaults of the language-model client.
            llm: Llm = new Llm {}

            javaToolOptions: String = read?("env:JAVA_TOOL_OPTIONS") ?? "absent"
            jdkJavaOptions: String = read?("env:JDK_JAVA_OPTIONS") ?? "absent"
            underscoreJavaOptions: String = read?("env:_JAVA_OPTIONS") ?? "absent"
            hostileCanary: String = read?("env:HOSTILE_CANARY") ?? "absent"
            pathSeen: String = read?("env:PATH") ?? "absent"
            homeSeen: String = read?("env:HOME") ?? "absent"
            """.trimIndent() + "\n",
        )
        project.write(
            "allowlist.tsv",
            "# The approved environment of the test project.\n" +
                "${TestProject.ALLOWLIST_VARIABLE}\tpublic-identifier\tthe identifier the configuration reads\n",
        )

        // The Gradle build process itself runs with the normal host environment
        // (PATH/HOME present). We also inject hostile Java launcher vars and an
        // unrelated canary. The Pkl child process must see NONE of these because
        // PklCli replaces the child environment with only the approved values.
        val canary = "HOSTILE_CANARY_MUST_NOT_LEAK_12345"
        val hostileEnv =
            mapOf(
                "JAVA_TOOL_OPTIONS" to "-Dhostile.canary=$canary",
                "JDK_JAVA_OPTIONS" to "-Dhostile.canary=$canary",
                "_JAVA_OPTIONS" to "-Dhostile.canary=$canary",
                "HOSTILE_CANARY" to canary,
            )

        // Evaluation path (PklCli.evaluate).
        val evalOutput = project.outputWithEnvironment(hostileEnv, "evaluateAppConfig")
        assertTrue(evalOutput.contains("evaluateAppConfig"), "evaluation did not run: $evalOutput")
        val evaluated = File(project.outputDir, "AppConfig.json").readText()
        assertTrue(evaluated.contains("\"id\""), "evaluated output missing expected field: $evaluated")
        assertTrue(
            evaluated.contains("\"javaToolOptions\":\"absent\"") ||
                evaluated.contains("\"javaToolOptions\": \"absent\""),
            evaluated,
        )
        assertTrue(
            evaluated.contains("\"jdkJavaOptions\":\"absent\"") || evaluated.contains("\"jdkJavaOptions\": \"absent\""),
            evaluated,
        )
        assertTrue(
            evaluated.contains("\"underscoreJavaOptions\":\"absent\"") ||
                evaluated.contains("\"underscoreJavaOptions\": \"absent\""),
            evaluated,
        )
        assertTrue(
            evaluated.contains("\"hostileCanary\":\"absent\"") || evaluated.contains("\"hostileCanary\": \"absent\""),
            evaluated,
        )
        // PATH and HOME are present in the Gradle daemon environment but must not
        // be inherited by the Pkl child process (environment replacement, not merge).
        assertTrue(
            evaluated.contains("\"pathSeen\":\"absent\"") || evaluated.contains("\"pathSeen\": \"absent\""),
            evaluated,
        )
        assertTrue(
            evaluated.contains("\"homeSeen\":\"absent\"") || evaluated.contains("\"homeSeen\": \"absent\""),
            evaluated,
        )
        assertFalse(evaluated.contains(canary), "hostile canary leaked into evaluated output: $evaluated")
        assertFalse(evalOutput.contains(canary), "hostile canary leaked into Gradle output: $evalOutput")

        // Codegen path (PklCli.codegen) must also run under hostile ambient env.
        val codegenOutput = project.outputWithEnvironment(hostileEnv, "generateAppConfig")
        assertTrue(codegenOutput.contains("generateAppConfig"), "codegen did not run: $codegenOutput")
        assertFalse(codegenOutput.contains("FAILED"), "codegen failed under hostile env: $codegenOutput")
        assertFalse(codegenOutput.contains(canary), "hostile canary leaked into codegen output: $codegenOutput")
        assertTrue(
            File(project.outputDir, "types/kotlin/com/singularity/todo/core/config/AppConfig.kt").isFile,
            "codegen did not produce output under hostile env",
        )

        // Policy-check path (PklCli.evaluate via PklPolicyCheckTask/PklPolicyCheck)
        // must also run under hostile ambient env.
        val checkOutput = project.outputWithEnvironment(hostileEnv, "checkAppConfigPolicy")
        assertTrue(checkOutput.contains("checkAppConfigPolicy"), "policy check did not run: $checkOutput")
        assertFalse(checkOutput.contains("FAILED"), "policy check failed under hostile env: $checkOutput")
        assertFalse(checkOutput.contains(canary), "hostile canary leaked into policy-check output: $checkOutput")
    }

    @Test
    fun `unapproved env values do not reach Pkl and do not invalidate evaluation`() {
        val project = project()
        project.write(
            "config/AppConfig.pkl",
            """
            module com.singularity.todo.core.config.AppConfig

            import "parts/Llm.pkl"

            /// The identifier the configuration reads from the approved environment.
            id: String = read("env:${TestProject.ALLOWLIST_VARIABLE}")

            /// The defaults of the language-model client.
            llm: Llm = new Llm {}

            leaked: String = read?("env:UNAPPROVED_SECRET") ?? "absent"
            """.trimIndent() + "\n",
        )

        project.build("evaluateAppConfig")
        val first = File(project.outputDir, "AppConfig.json").readText()
        assertTrue(first.contains("\"leaked\":\"absent\"") || first.contains("\"leaked\": \"absent\""), first)

        val second =
            project.outputWithEnvironment(
                mapOf("UNAPPROVED_SECRET" to "TOP_SECRET_VALUE"),
                "evaluateAppConfig",
            )
        assertTrue(
            second.contains("evaluateAppConfig UP-TO-DATE"),
            "an unapproved variable invalidated evaluation: $second",
        )
        val after = File(project.outputDir, "AppConfig.json").readText()
        assertEquals(first, after, "unapproved env changed evaluation output")
        assertFalse(after.contains("TOP_SECRET_VALUE"), "unapproved secret leaked into evaluated output")
    }

    @Test
    fun `a failed generation leaves the previous output alone`() {
        val project = project()
        project.build("generateAppConfig")
        val before = project.generatedFiles()

        project.write("config/AppConfig.pkl", "module com.singularity.todo.core.config.AppConfig\n\nthis is not pkl\n")
        val failure = project.failure("generateAppConfig")

        assertTrue(
            failure.contains("AppConfig"),
            "the failure does not name the module that failed: $failure",
        )
        val after = project.generatedFiles()
        assertEquals(
            before.keys.sorted(),
            after.keys.sorted(),
            "a failed generation changed the tree of the build before it",
        )
        before.forEach { (path, bytes) ->
            assertTrue(
                bytes.contentEquals(after.getValue(path)),
                "$path changed although the generation failed",
            )
        }
    }

    @Test
    fun `a secret in the configuration is refused and never reaches the diagnostics`() {
        val project = project()
        val secret = "sk-0123456789abcdef01234567"
        project.write(
            "config/AppConfig.pkl",
            "module com.singularity.todo.core.config.AppConfig\n\napiKey: String = \"$secret\"\n",
        )

        val failure = project.failure("generateAppConfig")

        assertTrue(
            failure.contains("apiKey"),
            "the failure does not name the property that holds the secret: $failure",
        )
        assertFalse(
            failure.contains(secret),
            "the failure quotes the secret: $failure",
        )
    }

    @Test
    fun `the policy check proves the policy`() {
        val project = project()

        val output = project.output("checkAppConfigPolicy")

        assertTrue(
            !output.contains("FAILED"),
            "the policy check failed: $output",
        )
        assertTrue(
            output.contains("checkAppConfigPolicy"),
            "the policy check did not run: $output",
        )
    }

    @Test
    fun `the repository names the four tasks`() {
        val root = TestProject.repositoryRoot()
        val sources =
            listOf(File(root, "scripts"), File(root, ".github"), File(root, "hk.pkl"))
                .flatMap { candidate ->
                    if (candidate.isFile) listOf(candidate) else candidate.walkTopDown().filter { it.isFile }.toList()
                }.filter { candidate ->
                    runCatching { candidate.readText() }.isSuccess
                }
        val corpus = sources.joinToString("\n") { runCatching { it.readText() }.getOrDefault("") }

        listOf(
            ":shared:generateAppConfig",
            ":shared:evaluateAppConfig",
            ":shared:generateAppConfigValues",
            ":shared:checkAppConfigPolicy",
        ).forEach { task ->
            assertTrue(
                corpus.contains(task),
                "nothing in the repository names the task $task any more — the task is there, but nobody runs it",
            )
        }
    }

    @Test
    fun `a second consumer gets its own value object`() {
        val project = project(configurationName = "MyConfig", directory = "second")
        project.build("generateMyConfig", "evaluateMyConfig", "generateMyConfigValues")

        assertTrue(
            File(project.outputDir, "types/kotlin/com/singularity/todo/core/config/MyConfig.kt").isFile,
            "the generated types of the second consumer are not there",
        )
        val values = File(project.outputDir, "values/com/singularity/todo/core/config/MyConfigValues.kt")
        assertTrue(values.isFile, "the values of the second consumer are not there")
        assertTrue(
            values.readText().contains("public object MyConfigValues"),
            "the values of the second consumer carry the name of another configuration: ${values.readText()}",
        )
        assertFalse(
            File(project.outputDir, "values/com/singularity/todo/core/config/AppConfigValues.kt").exists(),
            "the values of the second consumer carry the name of another configuration",
        )
    }

    @Test
    fun `the tasks of a second consumer are named after it`() {
        val wiring = wiring(configurationName = "MyConfig", directory = "second")

        assertEquals(
            "generateMyConfig:PklCodegenTask;evaluateMyConfig:PklEvaluationTask;" +
                "generateMyConfigValues:PklValuesTask;checkMyConfigPolicy:PklPolicyCheckTask",
            wiring["taskTypes"],
            "the tasks are not the ones the plugin declares",
        )
    }

    @Test
    fun `the compilation of a second consumer depends on its own generation`() {
        val wiring = wiring(configurationName = "MyConfig", directory = "second")
        val dependencies = wiring["compileDependencies"]!!.split(";")

        assertTrue(
            "generateMyConfig" in dependencies,
            "the compilation does not depend on the generation: $dependencies",
        )
        assertTrue(
            "generateMyConfigValues" in dependencies,
            "the compilation does not depend on the values: $dependencies",
        )
    }

    @Test
    fun `the generated Kotlin of a second consumer is registered in the common source set`() {
        val wiring = wiring(configurationName = "MyConfig", directory = "second")
        val sourceDirs = wiring["srcdirs"]!!.split(";")

        assertTrue(
            sourceDirs.any { it == File(dir, "second/build/generated/types/kotlin").absolutePath },
            "the generated types are not a source directory of the common source set: $sourceDirs",
        )
        assertTrue(
            sourceDirs.any { it == File(dir, "second/build/generated/values").absolutePath },
            "the generated values are not a source directory of the common source set: $sourceDirs",
        )
    }

    @Test
    fun `a changed root class changes the generated API and invalidates the values`() {
        val project = project()
        project.build("generateAppConfig", "evaluateAppConfig", "generateAppConfigValues")
        assertTrue(
            File(project.outputDir, "values/com/singularity/todo/core/config/AppConfigValues.kt").isFile,
            "the values of the configuration are not there",
        )

        project.rootModule = "MyConfig.pkl"
        project.rootClass = "MyConfig"
        val second = project.output("generateAppConfig", "evaluateAppConfig", "generateAppConfigValues")

        assertFalse(
            second.contains("generateAppConfigValues UP-TO-DATE"),
            "the changed root class did not invalidate the values: $second",
        )
        assertTrue(
            File(project.outputDir, "values/com/singularity/todo/core/config/MyConfigValues.kt").isFile,
            "the values of the new root class are not there",
        )
        assertFalse(
            File(project.outputDir, "values/com/singularity/todo/core/config/AppConfigValues.kt").exists(),
            "the values of the previous root class survived",
        )
    }

    @Test
    fun `the generated Kotlin compiles`() {
        val project = project()

        project.build("compileKotlinJvm")

        val classes = File(project.dir, "build/classes/kotlin/jvm/main")
        assertTrue(classes.isDirectory, "the compilation wrote nothing")
        assertTrue(
            classes.walkTopDown().any { it.name == "AppConfigValues.class" },
            "the generated values are not in the compiled output",
        )
    }

    @Test
    fun `generated Kotlin compiles and round-trips control chars and unicode at runtime`() {
        val project = project()
        // A config with string values that exercise the full risky range:
        // C0 controls (incl. backspace, form feed, NUL), DEL, C1 controls,
        // quotes/backslash/dollar, CR/LF/TAB, non-ASCII, supplementary chars,
        // line/paragraph separators, and an empty string.
        project.write(
            "config/parts/Llm.pkl",
            """
            module com.singularity.todo.core.config.Llm

            defaultModelId: String = "gpt-\u{0008}4o\u{000C}-mini\u{0000}\u{001F}\u{007F}\u{0085}\u{009F}"
            openAiBaseUrl: String = "https://api.openai.com/v1?x=\"q\"&y=\\z&d=\u{0024}5"
            customBaseUrl: String? = "line1\nline2\r\ttab\u{2028}ls\u{2029}ps café 😀"
            """.trimIndent() + "\n",
        )
        project.write(
            "config/AppConfig.pkl",
            """
            module com.singularity.todo.core.config.AppConfig

            import "parts/Llm.pkl"

            /// The identifier the configuration reads from the approved environment.
            id: String = read("env:${TestProject.ALLOWLIST_VARIABLE}")

            /// The defaults of the language-model client.
            llm: Llm = new Llm {}
            """.trimIndent() + "\n",
        )
        project.build("generateAppConfig", "evaluateAppConfig", "generateAppConfigValues", "compileKotlinJvm")

        val classesDir = File(project.dir, "build/classes/kotlin/jvm/main")
        assertTrue(classesDir.isDirectory, "the compilation wrote nothing")

        val loader = java.net.URLClassLoader(arrayOf(classesDir.toURI().toURL()), javaClass.classLoader)
        loader.use {
            val valuesClass = Class.forName("com.singularity.todo.core.config.AppConfigValues", true, it)
            val instance = valuesClass.getField("INSTANCE").get(null)

            // Non-null string constants are emitted as const vals (static fields).
            val defaultModelId =
                valuesClass.getField("LLM_DEFAULT_MODEL_ID").get(null) as String
            val openAiBaseUrl =
                valuesClass.getField("LLM_OPEN_AI_BASE_URL").get(null) as String

            // Nullable string is emitted as a val (instance property).
            val customBaseUrlGetter = valuesClass.methods.first { m -> m.name == "getLLM_CUSTOM_BASE_URL" }
            val customBaseUrl = customBaseUrlGetter.invoke(instance) as String?

            val expectedDefaultModelId = "gpt-\u00084o\u000C-mini\u0000\u001F\u007F\u0085\u009F"
            val expectedOpenAiBaseUrl = "https://api.openai.com/v1?x=\"q\"&y=\\z&d=$5"
            val expectedCustomBaseUrl = "line1\nline2\r\ttab\u2028ls\u2029ps café 😀"

            assertEquals(expectedDefaultModelId, defaultModelId, "defaultModelId round-trip mismatch")
            assertEquals(expectedOpenAiBaseUrl, openAiBaseUrl, "openAiBaseUrl round-trip mismatch")
            assertEquals(expectedCustomBaseUrl, customBaseUrl, "customBaseUrl round-trip mismatch")

            // The values must also be preserved in the config instance.
            val config = valuesClass.getMethod("getConfig").invoke(instance)
            val llm = config.javaClass.getMethod("getLlm").invoke(config)
            assertEquals(expectedDefaultModelId, llm.javaClass.getMethod("getDefaultModelId").invoke(llm))
            assertEquals(expectedOpenAiBaseUrl, llm.javaClass.getMethod("getOpenAiBaseUrl").invoke(llm))
            assertEquals(expectedCustomBaseUrl, llm.javaClass.getMethod("getCustomBaseUrl").invoke(llm))
        }

        // The generated source must not contain raw control characters.
        val generatedSource =
            File(project.outputDir, "values/com/singularity/todo/core/config/AppConfigValues.kt").readText()
        val literalLines =
            generatedSource.lines().filter { it.contains("public const val LLM_") || it.contains("public val LLM_") }
        for (line in literalLines) {
            for (code in 0x00..0x1F) {
                assertFalse(line.contains(code.toChar()), "raw C0 U+${code.toString(16)} in generated literal: $line")
            }
            for (code in 0x7F..0x9F) {
                assertFalse(
                    line.contains(code.toChar()),
                    "raw control U+${code.toString(16)} in generated literal: $line",
                )
            }
            assertFalse(line.contains('\u2028'), "raw U+2028 in generated literal: $line")
            assertFalse(line.contains('\u2029'), "raw U+2029 in generated literal: $line")
        }

        // Determinism: regenerate and compare source bytes.
        val sourceBefore = generatedSource.toByteArray()
        project.build("generateAppConfigValues")
        val sourceAfter =
            File(project.outputDir, "values/com/singularity/todo/core/config/AppConfigValues.kt").readBytes()
        assertTrue(sourceBefore.contentEquals(sourceAfter), "generated values source is not deterministic")
    }

    private fun project(
        buildCache: File? = null,
        configurationName: String = "AppConfig",
        directory: String = "project",
    ): TestProject = TestProject(File(dir, directory), TestProject.toolsJar(), buildCache, configurationName)

    /** The wiring the probe found, as facts. */
    private fun wiring(
        configurationName: String = "AppConfig",
        directory: String = "project",
    ): Map<String, String> {
        val project = project(configurationName = configurationName, directory = directory)
        project.build("probePklWiring")
        return project.wiringSaw
            .readLines()
            .filter { it.contains('=') }
            .associate { line ->
                val key = line.substringBefore('=')
                val value = line.substringAfter('=')
                key to value
            }
    }

    /**
     * Another JDK of this machine, and the version it answers to.
     *
     * The toolchain is an input of the tasks, and a test that cannot change
     * it proves nothing about that. A machine with only one JDK has no second
     * toolchain to change to, and the test says so instead of pretending.
     *
     * Only the JDKs of `/usr/lib/jvm` are looked at: that is where the build
     * looks for them too. The JDKs the machine downloaded for Gradle live in
     * the Gradle home of the machine, and the build of the test runs with a
     * Gradle home of its own — a JDK the build cannot see is no toolchain to
     * change to.
     */
    private fun otherJdk(): Pair<Int, File>? {
        val current = System.getProperty("java.specification.version").toInt()
        val candidates: Sequence<File> = File("/usr/lib/jvm").listFiles()?.asSequence() ?: emptySequence()
        return candidates
            .mapNotNull { candidate ->
                // A toolchain is a JDK and not a runtime: a directory with a
                // runtime in it is not a toolchain the build can answer to.
                if (!File(candidate, "bin/java").isFile || !File(candidate, "bin/javac").isFile) {
                    return@mapNotNull null
                }
                val major = javaMajorOf(File(candidate, "release")) ?: return@mapNotNull null
                major to candidate
            }.filter { (major, _) -> major in USABLE_TOOLCHAIN_JAVA && major != current }
            .minByOrNull { (major, _) -> major }
    }

    /**
     * The major version a JDK answers to, read from its `release` file.
     *
     * The version of the legacy scheme is written `1.8.0_514`, and reading
     * only the first component of it yields `1` — a version no JDK has and
     * no toolchain can be asked for. The legacy scheme names the major
     * version in its second component.
     */
    private fun javaMajorOf(release: File): Int? {
        if (!release.isFile) {
            return null
        }
        val version =
            release
                .readLines()
                .firstOrNull { it.startsWith("JAVA_VERSION=") }
                ?.substringAfter('"')
                ?.substringBefore('"')
                ?: return null
        return javaMajorOf(version)
    }

    /** The major version of a JDK version string, or null when it names none. */
    private fun javaMajorOf(version: String): Int? {
        val parts = version.split('.')
        val first = parts.firstOrNull()?.toIntOrNull() ?: return null
        return if (first == 1) parts.getOrNull(1)?.toIntOrNull() else first
    }

    @Test
    fun `the major version of a JDK is read from its version string`() {
        assertEquals(8, javaMajorOf("1.8.0_514"), "the legacy scheme names the major version second")
        assertEquals(11, javaMajorOf("11.0.33+1"), "the modern scheme names the major version first")
        assertEquals(17, javaMajorOf("17.0.21+2"), "the modern scheme names the major version first")
        assertEquals(21, javaMajorOf("21"), "a bare version names the major version")
        assertTrue(javaMajorOf("openjdk") == null, "a version that names no number has no major version")
        assertTrue(javaMajorOf("1.8") == 8, "the legacy scheme may name the major version alone")
    }

    private companion object {
        /**
         * The Java versions the build can be asked for as a toolchain.
         *
         * The build runs on a modern JDK and cannot compile with a toolchain
         * older than the oldest one it supports, so a JDK of that age is not
         * a second toolchain to change to — it is a version no build will
         * answer to.
         */
        private val USABLE_TOOLCHAIN_JAVA = 17..25
    }
}
