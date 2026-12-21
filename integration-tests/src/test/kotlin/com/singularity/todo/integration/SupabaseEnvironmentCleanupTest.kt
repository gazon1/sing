package com.singularity.todo.integration

import org.junit.jupiter.api.Test
import java.io.IOException
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * The cleanup of the environment, and the container it has to stop.
 *
 * The environment owns two things: the directories it made, and the container
 * it started. The container is the one that matters — a container that
 * outlives the environment keeps its port, its memory and its image layer, and
 * the next run of the suite has to live with it.
 *
 * So the cleanup stops the container whatever else happened. A removal of a
 * temporary directory that fails is a problem with a temporary directory; it
 * is not a reason to leave a database running.
 *
 * And the failures are reported: the first one is the one that is thrown,
 * the others are attached to it, so that nothing is lost and nothing is
 * masked.
 */
class SupabaseEnvironmentCleanupTest {
    @Test
    fun `the container is stopped even when the removal of a directory fails`() {
        val environment = SupabaseEnvironment()
        val events = CopyOnWriteArrayList<String>()
        environment.container = RecordingContainer(events)
        environment.started = true
        val workDirectory = environment.newWorkDirectory()
        val attempts = CopyOnWriteArrayList<Path>()
        environment.removeDirectory = { path ->
            attempts.add(path)
            if (path == workDirectory) {
                throw IOException("cannot remove $path")
            }
            environment.deleteRecursively(path)
        }

        val failure = assertFailsWith<IOException> { environment.close() }

        assertEquals(
            "cannot remove $workDirectory",
            failure.message,
            "the failure of the removal was not the one that was reported",
        )
        assertEquals(
            listOf("stop"),
            events.toList(),
            "the container was not stopped — the failure of a removal decided that",
        )
        assertEquals(
            attempts.size,
            attempts.distinct().size,
            "a directory was removed twice — the environment removed a directory it does not own",
        )
    }

    @Test
    fun `the failures after the first are attached to it`() {
        val environment = SupabaseEnvironment()
        val events = CopyOnWriteArrayList<String>()
        environment.container = RecordingContainer(events)
        environment.started = true
        val workDirectory = environment.newWorkDirectory()
        val root = workDirectory.parent
        environment.removeDirectory = { path -> throw IOException("cannot remove $path") }

        val failure =
            try {
                assertFailsWith<IOException> { environment.close() }
            } finally {
                // The removals failed on purpose, so the directories are
                // still there — and the test does not leave them behind.
                environment.deleteRecursively(root)
            }

        assertEquals(
            "cannot remove $workDirectory",
            failure.message,
            "the first failure was not the one that was reported",
        )
        assertEquals(
            1,
            failure.suppressed.size,
            "the second failure was lost — a failure that is not reported is a failure nobody sees",
        )
        assertTrue(
            failure.suppressed
                .first()
                .message
                ?.startsWith("cannot remove") == true,
            "the failure that was attached is not the failure of the second removal",
        )
        assertEquals(
            listOf("stop"),
            events.toList(),
            "the container was not stopped — the failures of the removals decided that",
        )
    }
}

/**
 * A container that writes down what it was asked to do.
 *
 * The environment has to be able to talk to a container that is not the pinned
 * image — a container that fails on demand, and a container that a test can
 * watch.
 */
private class RecordingContainer(private val events: MutableList<String>) : PostgresContainer {
    override fun start() {
        events.add("start")
    }

    override fun stop() {
        events.add("stop")
    }

    override fun jdbcUrl(): String = "jdbc:postgresql://localhost:1/none"

    override fun jdbcUrlAsSuperuser(): String = jdbcUrl()

    override fun cliUrl(): String = "postgresql://localhost:1/none"

    override fun diagnostics(): String = "the fake container has nothing to report"

    override fun isAlive(): Boolean = true
}
