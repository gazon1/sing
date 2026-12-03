package com.singularity.todo.test.helpers

import org.junit.jupiter.api.Tag
import java.util.concurrent.TimeoutException
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * How a timeout is recognised, and what happens to the failure afterwards.
 *
 * The classifier used to look at the exception's class name and message, so a failure
 * whose message happened to contain the word "timeout" produced a coroutine dump, and a
 * real timeout hidden in a cause did not. These lock down the type-based answer.
 */
@Tag("fast")
class CoroutinesTimeoutExtensionTest {
    @Test
    fun `a Jupiter timeout writes the dump and is rethrown unchanged`() {
        val failure = TimeoutException("test timed out after 5 s")
        var dumped = false

        val thrown =
            assertFailsWith<Throwable> {
                captureTimeoutDump(failure) { dumped = true }
            }

        assertTrue(dumped, "a timeout must produce a coroutine dump")
        assertSame(failure, thrown)
    }

    @Test
    fun `a timeout wrapped in a cause is recognised`() {
        val failure = IllegalStateException("the invocation failed", TimeoutException("timed out"))
        var dumped = false

        val thrown =
            assertFailsWith<Throwable> {
                captureTimeoutDump(failure) { dumped = true }
            }

        assertTrue(dumped, "a wrapped timeout must produce a coroutine dump")
        assertSame(failure, thrown)
    }

    @Test
    fun `a failure whose message mentions a timeout is not a timeout`() {
        val failure = IllegalStateException("the database connection timed out")
        var dumped = false

        val thrown =
            assertFailsWith<Throwable> {
                captureTimeoutDump(failure) { dumped = true }
            }

        assertFalse(dumped, "an unrelated failure must not produce a coroutine dump")
        assertSame(failure, thrown)
    }

    @Test
    fun `a dump that cannot be written does not replace the original failure`() {
        val failure = TimeoutException("test timed out after 5 s")

        val thrown =
            assertFailsWith<Throwable> {
                captureTimeoutDump(failure) { error("the diagnostics directory is not writable") }
            }

        assertSame(failure, thrown)
    }
}
