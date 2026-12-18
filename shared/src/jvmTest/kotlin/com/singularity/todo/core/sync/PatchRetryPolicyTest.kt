package com.singularity.todo.core.sync

import com.singularity.todo.core.config.AppConfigValues
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The persistent retry policy's own contract: what it accepts, and what it schedules.
 *
 * The policy is `open` and its constructor values are public, so a caller can build a
 * nonsensical one — and the nonsense has to be rejected at construction rather than
 * discovered on the first failed patch, in production, at 3 a.m.
 */
@Tag("fast")
class PatchRetryPolicyTest {
    @Test
    fun `the application's budget is the one the configuration declares`() {
        val policy = SyncWorkBudget.patchRetryPolicy

        assertEquals(
            AppConfigValues.SYNC_PATCH_RETRY_BASE_DELAY_MILLIS,
            policy.delayFor(1),
            "the first retry waits the base delay of the configuration",
        )
        assertEquals(
            AppConfigValues.SYNC_PATCH_MAX_ATTEMPTS.toInt(),
            policy.maxAttempts,
            "and the attempt budget is the one of the configuration",
        )
    }

    @Test
    fun `the delay grows exponentially and is capped`() {
        val policy = policy(baseDelayMs = 1_000L, maxDelayMs = 10_000L)

        assertEquals(1_000L, policy.delayFor(1))
        assertEquals(2_000L, policy.delayFor(2))
        assertEquals(4_000L, policy.delayFor(3))
        assertEquals(8_000L, policy.delayFor(4))
        assertEquals(10_000L, policy.delayFor(5), "the cap holds")
        assertEquals(10_000L, policy.delayFor(50), "and keeps holding")
    }

    @Test
    fun `the delay never shrinks and never exceeds the cap`() {
        val policy = policy(baseDelayMs = 1_000L, maxDelayMs = 10_000L)

        var previous = 0L
        for (attempts in 1..200) {
            val delay = policy.delayFor(attempts)
            assertTrue(delay >= previous, "the delay must not shrink at attempt $attempts")
            assertTrue(delay <= 10_000L, "the delay must not exceed the cap at attempt $attempts")
            assertTrue(delay >= 1_000L, "the delay must never be shorter than the base")
            previous = delay
        }
    }

    @Test
    fun `a huge attempt count cannot overflow into a negative delay`() {
        val policy = policy(baseDelayMs = 1_000L, maxDelayMs = Long.MAX_VALUE / 2)

        val delay = policy.delayFor(Int.MAX_VALUE)

        assertTrue(delay > 0, "a delay of $delay is nonsense")
        assertTrue(delay >= 1_000L, "and it is not shorter than the base")
        assertTrue(delay <= Long.MAX_VALUE / 2, "and it is within the cap")
    }

    @Test
    fun `an attempt count below one is refused`() {
        val policy = SyncWorkBudget.patchRetryPolicy

        assertFailsWith<IllegalArgumentException> { policy.delayFor(0) }
        assertFailsWith<IllegalArgumentException> { policy.delayFor(-1) }
    }

    @Test
    fun `an invalid configuration is refused at construction`() {
        assertFailsWith<IllegalArgumentException> { policy(baseDelayMs = 0L) }
        assertFailsWith<IllegalArgumentException> { policy(baseDelayMs = -1L) }
        assertFailsWith<IllegalArgumentException> { policy(maxDelayMs = 0L) }
        assertFailsWith<IllegalArgumentException> { policy(maxDelayMs = -1L) }
        assertFailsWith<IllegalArgumentException> { policy(baseDelayMs = 10_000L, maxDelayMs = 9_999L) }
        assertFailsWith<IllegalArgumentException> { policy(maxAttempts = 0) }
        assertFailsWith<IllegalArgumentException> { policy(maxAttempts = -1) }
    }

    @Test
    fun `exhaustion is reached at the attempt limit and not before`() {
        val policy = policy(maxAttempts = 3)

        assertFalse(policy.isExhausted(0))
        assertFalse(policy.isExhausted(2))
        assertTrue(policy.isExhausted(3))
        assertTrue(policy.isExhausted(4))
    }

    /**
     * A policy with the given budget, and the configured budget where the test does
     * not name one.
     *
     * The policy has no defaults of its own — the budget belongs to the application
     * configuration — so a test that wants a different schedule names the parts it
     * changes and inherits the rest from the configuration.
     */
    private fun policy(
        baseDelayMs: Long = SyncWorkBudget.patchRetryBaseDelayMillis,
        maxDelayMs: Long = SyncWorkBudget.patchRetryMaxDelayMillis,
        maxAttempts: Int = SyncWorkBudget.patchMaxAttempts,
    ): PatchRetryPolicy = PatchRetryPolicy(baseDelayMs, maxDelayMs, maxAttempts)
}
