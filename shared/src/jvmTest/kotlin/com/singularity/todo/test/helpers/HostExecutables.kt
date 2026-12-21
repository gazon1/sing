package com.singularity.todo.test.helpers

import com.singularity.todo.core.process.StandardProcessRunner
import java.io.File
import java.time.Duration

fun binaryIsOnPath(name: String): Boolean =
    pathEntries().any { directory ->
        File(directory, name).let { it.isFile && it.canExecute() }
    }

fun commandSucceeds(vararg argv: String): Boolean =
    runCatching { StandardProcessRunner(outputLimit = 0).run(argv.toList(), Duration.ofSeconds(5)).exitCode == 0 }
        .getOrDefault(false)

private fun pathEntries(): List<String> =
    pathVariable()
        ?.split(File.pathSeparator)
        .orEmpty()

private fun pathVariable(): String? =
    System
        .getenv()
        .entries
        .firstOrNull { it.key.equals("PATH", ignoreCase = true) }
        ?.value
