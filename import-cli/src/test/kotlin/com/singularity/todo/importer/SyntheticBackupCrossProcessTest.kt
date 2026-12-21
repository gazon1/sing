package com.singularity.todo.importer

import com.singularity.todo.core.process.StandardProcessRunner
import java.time.Duration
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class SyntheticBackupCrossProcessTest {
    @Test
    fun `same seed produces same checksum in separate JVM processes`() {
        val first = runGenerator("42")
        val second = runGenerator("42")
        assertEquals(first, second)
        assertTrue(first.isNotBlank())
    }

    private fun runGenerator(seed: String): String {
        val javaHome = System.getProperty("java.home")
        val javaBin = "$javaHome/bin/java"
        val classpath = System.getProperty("synthetic.test.classpath", System.getProperty("java.class.path"))
        val result =
            StandardProcessRunner(mergeError = true).run(
                listOf(
                    javaBin,
                    "-cp",
                    classpath,
                    "com.singularity.todo.importer.SyntheticBackupCrossProcessMainKt",
                    seed,
                ),
                Duration.ofSeconds(60),
            )
        val text = result.stdout.trim()
        assertEquals(0, result.exitCode, "generator process failed: $text")
        return text.lines().last()
    }
}
