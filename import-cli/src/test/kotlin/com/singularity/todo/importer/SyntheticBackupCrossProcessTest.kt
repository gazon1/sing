package com.singularity.todo.importer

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
        val process =
            ProcessBuilder(
                javaBin,
                "-cp",
                classpath,
                "com.singularity.todo.importer.SyntheticBackupCrossProcessMainKt",
                seed,
            ).redirectErrorStream(true)
                .start()
        val output = StringBuilder()
        val reader = process.inputStream.bufferedReader()
        val thread =
            Thread {
                reader.forEachLine { line -> output.appendLine(line) }
            }
        thread.start()
        val finished = process.waitFor(60, java.util.concurrent.TimeUnit.SECONDS)
        if (!finished) {
            process.destroyForcibly()
            thread.join(5_000)
            error("generator process timed out")
        }
        thread.join(5_000)
        val text = output.toString().trim()
        assertEquals(0, process.exitValue(), "generator process failed: $text")
        return text.lines().last()
    }
}
