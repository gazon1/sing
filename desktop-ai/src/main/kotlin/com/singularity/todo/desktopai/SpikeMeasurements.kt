package com.singularity.todo.desktopai

import java.io.File
import java.lang.management.ManagementFactory

/**
 * What the spike costs.
 *
 * The question the spike answers is not "does Spring AI Agent work" but "is it worth
 * what it costs", and cost has three parts: the time to start, the memory it holds,
 * and the bytes it adds to a build. The third one is the one an application feels
 * most: every jar is downloaded, dexed or shaded, and kept.
 */
object SpikeMeasurements {
    /** How long the JVM has been up. */
    fun jvmUptimeMillis(): Long = ManagementFactory.getRuntimeMXBean().uptime

    /** The heap the run is holding. */
    fun heapUsedBytes(): Long {
        val runtime = Runtime.getRuntime()
        return runtime.totalMemory() - runtime.freeMemory()
    }

    /**
     * The runtime classpath, grouped by the artifact's first name part.
     *
     * The grouping is coarse on purpose: the question is "how much of this is
     * Spring's", not "which exact jar".
     */
    fun dependencyBytes(): Map<String, Long> {
        val classpath = System.getProperty("java.class.path").orEmpty()
        val byGroup = mutableMapOf<String, Long>()
        for (entry in classpath.split(File.pathSeparator)) {
            val file = File(entry)
            if (!file.isFile) continue
            val group = file.name.substringBefore('-')
            byGroup[group] = (byGroup[group] ?: 0L) + file.length()
        }
        return byGroup.toSortedMap()
    }

    /** The bytes of Spring's own artifacts on the classpath. */
    fun springBytes(): Long =
        dependencyBytes()
            .filterKeys { it.startsWith("spring") }
            .values
            .sum()

    /** The bytes of every artifact on the classpath. */
    fun totalBytes(): Long = dependencyBytes().values.sum()

    /** A one-line summary, for the demo's output and the report. */
    fun report(): String {
        val mib = 1024L * 1024L
        return "uptime " +
            jvmUptimeMillis() +
            " ms, heap " +
            heapUsedBytes() / mib +
            " MiB, classpath " +
            totalBytes() / mib +
            " MiB of which Spring's " +
            springBytes() / mib +
            " MiB"
    }
}
