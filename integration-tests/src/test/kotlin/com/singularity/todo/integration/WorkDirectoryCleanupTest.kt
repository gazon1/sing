package com.singularity.todo.integration

import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The temporary directories, and the fact that they are gone afterwards.
 *
 * `deleteOnExit` does not remove a work directory: it removes a FILE when
 * the JVM exits, it does not remove a directory that holds anything, and it
 * runs at the end of the JVM rather than at the end of the work. So every run
 * of the suite left a directory behind, holding a directory of symlinks.
 *
 * The environment owns its work directories now, and the removal happens when
 * the work is done — including when the work FAILED, which is the case that
 * matters: a run that died is the run that leaves the most behind.
 */
@Tag("slow")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@SupabaseIntegrationTest(withDatabase = false, applyChain = false)
class WorkDirectoryCleanupTest {
    @Test
    fun `the work directory is gone when the work is done`(environment: SupabaseEnvironment) {
        var work: Path? = null
        environment.withWorkDirectory { directory ->
            work = directory
            assertTrue(
                Files.exists(directory.resolve("supabase").resolve("migrations")),
                "the work directory does not hold the migrations the CLI reads",
            )
        }

        assertFalse(
            Files.exists(work!!),
            "the work directory outlived the work: " + work,
        )
    }

    @Test
    fun `the work directory is gone even when the work fails`(environment: SupabaseEnvironment) {
        var work: Path? = null
        val failure =
            assertFailsWith<IllegalStateException> {
                environment.withWorkDirectory<Unit> { directory ->
                    work = directory
                    error("the CLI failed")
                }
            }

        assertEquals("the CLI failed", failure.message)
        assertFalse(
            Files.exists(work!!),
            "the work directory outlived the failure: " + work,
        )
    }
}
