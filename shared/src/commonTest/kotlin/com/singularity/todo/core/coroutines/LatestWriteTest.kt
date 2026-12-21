package com.singularity.todo.core.coroutines

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The record of the last write of a target.
 *
 * The record answers two questions the screens that write drafts ask: is the write of
 * these values still on its way, and is this record the write of these values at all.
 * The answers have to survive a write that ends badly — a write that was refused and a
 * write that died are both "not landed", and neither of them may be mistaken for a
 * write that saved the draft.
 */
@Tag("fast")
class LatestWriteTest {
    /** A write that has not finished yet. */
    private fun runningWrite(): Deferred<Result<Unit>> = CompletableDeferred()

    /** A write that landed. */
    private fun landedWrite(): Deferred<Result<Unit>> =
        CompletableDeferred<Result<Unit>>().apply { complete(Result.success(Unit)) }

    /** A write the repository refused. */
    private fun refusedWrite(): Deferred<Result<Unit>> =
        CompletableDeferred<Result<Unit>>().apply {
            complete(Result.failure(IllegalStateException("the disk said no")))
        }

    /** A write that died instead of landing. */
    private fun diedWrite(): Deferred<Result<Unit>> =
        CompletableDeferred<Result<Unit>>().apply {
            completeExceptionally(IllegalStateException("the write died"))
        }

    @Test
    fun `a write that has not finished is running`() =
        runTest {
            val record = LatestWrite(values = "draft", edit = 1, write = runningWrite())

            assertTrue(record.isRunning, "a write that has not finished is not running")
            assertFalse(record.isLanded, "a write that has not finished has not landed")
            assertFalse(record.isRefused, "a write that has not finished was not refused")
        }

    @Test
    fun `a write that landed is landed`() =
        runTest {
            val record = LatestWrite(values = "draft", edit = 1, write = landedWrite())

            assertFalse(record.isRunning, "a write that landed is still running")
            assertTrue(record.isLanded, "a write that landed was not landed")
            assertFalse(record.isRefused, "a write that landed was refused")
        }

    @Test
    fun `a write that was refused is refused and not landed`() =
        runTest {
            val record = LatestWrite(values = "draft", edit = 1, write = refusedWrite())

            assertFalse(record.isRunning, "a write that was refused is still running")
            assertFalse(record.isLanded, "a write that was refused landed")
            assertTrue(record.isRefused, "a write that was refused was not refused")
        }

    @Test
    fun `a write that died is refused and not landed`() =
        runTest {
            val record = LatestWrite(values = "draft", edit = 1, write = diedWrite())

            assertFalse(record.isLanded, "a write that died landed")
            assertTrue(record.isRefused, "a write that died was not refused")
        }

    @Test
    fun `the record is the write of the values and the edit it was made for`() =
        runTest {
            val record = LatestWrite(values = "draft", edit = 1, write = landedWrite())

            assertTrue(
                record.isWriteOf("draft", 1),
                "the record is not the write of its own values",
            )
            assertFalse(record.isWriteOf("other", 1), "the record is the write of other values")
            assertFalse(record.isWriteOf("draft", 2), "the record is the write of another edit")
        }
}
