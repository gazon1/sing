package com.singularity.todo.spike.adk

import org.junit.jupiter.api.Tag
import java.io.File
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * What the ADK runtime brings with it, and what it does not.
 *
 * The spike runs on the JVM, in the desktop's own test environment. These cases look at the
 * classpath that environment actually has: the ADK artifact there must be the JVM one, and the
 * Android-only families of artifacts — Firebase, ML Kit, Play Services — must not be on it at all.
 */
@Tag("fast")
class AdkSpikeIsolationTest {
    @Test
    fun `the ADK runtime carries the JVM artifact and no Android-only family`() {
        val entries =
            System
                .getProperty("java.class.path")
                .split(File.pathSeparator)
                .map { File(it).name }

        val adk = entries.filter { it.startsWith("google-adk") }
        assertTrue(adk.isNotEmpty(), "the ADK artifact is not on the classpath at all: $entries")
        assertTrue(
            adk.none { it.contains("android") },
            "the Android artifact of the ADK module is on the desktop classpath: $adk",
        )
        assertTrue(
            adk.any { it.contains("-jvm") },
            "the JVM artifact of the ADK module is not the one that was resolved: $adk",
        )

        val androidOnly =
            entries.filter {
                it.contains("firebase", ignoreCase = true) ||
                    it.contains("mlkit", ignoreCase = true) ||
                    it.contains("play-services", ignoreCase = true)
            }
        assertTrue(
            androidOnly.isEmpty(),
            "an Android-only artifact family is on the desktop classpath: $androidOnly",
        )
    }
}
