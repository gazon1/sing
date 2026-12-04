package com.singularity.todo.dependencyusage

import java.io.File
import kotlin.system.exitProcess

/**
 * The command line of the dependency-usage gate.
 *
 * The gate is run by Gradle, which resolves the configurations and writes the
 * manifest this program reads. The manifest is a file rather than a pipe
 * because a build that fails half way through must leave the measurement
 * behind, and a file is what a person can read.
 *
 * The exit code is the verdict: 0 is a clean tree, 1 is a finding, and 2 is a
 * measurement that failed.
 */
fun main(args: Array<String>) {
    var resolved: File? = null
    var root: File = File(".").absoluteFile
    var quiet = false
    var index = 0
    while (index < args.size) {
        val argument = args[index]
        when {
            argument == "--resolved" -> {
                resolved = File(valueOf(args, ++index, argument))
                index++
            }

            argument == "--root" -> {
                root = File(valueOf(args, ++index, argument)).absoluteFile
                index++
            }

            argument == "--quiet" -> {
                quiet = true
                index++
            }

            else -> {
                System.err.println("unknown argument: $argument")
                exitProcess(Report.COULD_NOT_MEASURE)
            }
        }
    }

    val manifest = resolved ?: File(root, "build/diagnostics/dependency-usage/resolved.tsv")
    val report =
        try {
            DependencyUsageAnalyzer.analyze(root, manifest, quiet)
        } catch (e: Exception) {
            System.err.println("could not measure: ${e.message}")
            e.printStackTrace()
            exitProcess(Report.COULD_NOT_MEASURE)
        }
    report.output.forEach { println(it) }
    report.errors.forEach { System.err.println(it) }
    exitProcess(report.exitCode)
}

/** The value that follows [flag], or a complaint about the command line. */
private fun valueOf(
    args: Array<String>,
    index: Int,
    flag: String,
): String {
    if (index >= args.size) {
        System.err.println("$flag needs a value")
        exitProcess(Report.COULD_NOT_MEASURE)
    }
    return args[index]
}
