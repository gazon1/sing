package com.singularity.todo.pkl

import org.gradle.process.ExecOperations
import java.io.ByteArrayOutputStream
import java.io.File

/** What one Pkl process did: its exit code and what it said. */
internal class PklOutcome(val exitCode: Int, val stdout: String, val stderr: String) {
    /** Everything the process said, in one piece. */
    val diagnostics: String get() = stdout + stderr
}

/**
 * The official Pkl CLI, as it is run.
 *
 * The CLI is the official one — the evaluator (`org.pkl.cli.Main`) and the
 * official Kotlin code generator (`org.pkl.codegen.kotlin.Main`) — and it is
 * the ONLY thing this plugin runs: the policy, the value channel and the
 * output check are Kotlin, and the Pkl modules are Pkl.
 *
 * The flags are the policy of the evaluation, and they are here because
 * there is nowhere else they can live:
 *
 *   --no-project             no `PklProject` file above the checkout can
 *                            change what the module means;
 *   --allowed-modules=file:  a package or a network module is refused;
 *   --allowed-resources       only the environment and the one property the
 *                            renderer itself reads are readable.
 *
 * The environment of the child is REPLACED, not extended: the child sees the
 * approved variables and nothing else — no PATH, no HOME, no variable of the
 * shell that started the build. That is the whole point of the allowlist:
 * Pkl's `env:` reader can only read what is there.
 */
internal class PklCli(
    private val execOperations: ExecOperations,
    private val javaExecutable: String,
    private val pklClasspath: String,
) {
    /** Evaluates the root module into [output], as JSON. */
    fun evaluate(
        rootModule: File,
        rootDir: File,
        output: File,
        environment: Map<String, String>,
    ): PklOutcome =
        run(
            arguments =
                listOf("org.pkl.cli.Main", "eval", "--format", "json") +
                    FLAGS +
                    listOf(
                        "--root-dir",
                        rootDir.absolutePath,
                        "--output-path",
                        output.absolutePath,
                        rootModule.absolutePath,
                    ),
            workingDir = rootDir,
            environment = environment,
        )

    /** Generates the Kotlin of the modules into [outputDir]. */
    fun codegen(
        modules: List<File>,
        rootDir: File,
        outputDir: File,
        environment: Map<String, String>,
    ): PklOutcome =
        run(
            arguments =
                listOf("org.pkl.codegen.kotlin.Main") +
                    FLAGS +
                    listOf("--root-dir", rootDir.absolutePath, "--output-dir", outputDir.absolutePath) +
                    modules.map { it.absolutePath },
            workingDir = rootDir,
            environment = environment,
        )

    /** The command, as it is run: no shell, no interpolation, no surprises. */
    private fun run(
        arguments: List<String>,
        workingDir: File,
        environment: Map<String, String>,
    ): PklOutcome {
        val stdout = ByteArrayOutputStream()
        val stderr = ByteArrayOutputStream()
        val result =
            execOperations.exec { spec ->
                spec.executable = javaExecutable
                // The classpath is an ARGUMENT and not an environment
                // variable: the environment of the child is replaced with
                // the approved variables, and a classpath that travels in an
                // environment variable is a classpath nothing can see.
                spec.args = listOf("-cp", pklClasspath) + arguments
                spec.workingDir = workingDir
                spec.setEnvironment(environment)
                spec.isIgnoreExitValue = true
                spec.standardOutput = stdout
                spec.errorOutput = stderr
            }
        return PklOutcome(
            exitCode = result.exitValue,
            stdout = stdout.toString(Charsets.UTF_8),
            stderr = stderr.toString(Charsets.UTF_8),
        )
    }

    internal companion object {
        /** The flags every evaluation of a configuration runs with. */
        val FLAGS: List<String> =
            listOf(
                "--no-project",
                "--allowed-modules=file:",
                "--allowed-resources=env:,prop:pkl.outputFormat",
            )
    }
}
