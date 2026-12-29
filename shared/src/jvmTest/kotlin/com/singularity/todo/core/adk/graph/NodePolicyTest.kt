package com.singularity.todo.core.adk.graph

import com.google.adk.kt.workflow.NodeTimeoutException
import com.singularity.todo.core.adk.AdkRetryingModel
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration

/**
 * The policies of the workflow's nodes: what may be tried again, and how much a run may spend.
 *
 * ## What is under test
 *
 * The policies are the app's answer to a question the runtime cannot answer for itself: what is
 * safe to try again. A node that only reads may be tried again; a node that asks the model may
 * be tried again; a node that proposes a change and a node that writes the user's data may not,
 * because a second attempt would leave the user two of the same change.
 *
 * The budget is written down as well, because an unbounded retry is a failure that only shows
 * up when the endpoint is down and the user's battery is empty.
 *
 * ## The two halves of the budget
 *
 * The budget has two halves, and they are checked apart. The node's own budget is the app's
 * policy, and it is checked here. The transport's budget is ADK's -- the app does not configure
 * it: the number of retries it allows is declared once, in `AdkRetryingModel`, and it is proven
 * over the wire in `AdkRuntimeTest`, which counts the HTTP requests a failing endpoint gets.
 */
@Tag("fast")
class NodePolicyTest {
    private val policies = NodePolicies.Default

    @Test
    fun `every attempt of every node is bounded in time`() {
        listOf(
            policies.readOnly,
            policies.model,
            policies.proposal,
            policies.sideEffecting,
        ).forEach { policy ->
            assertTrue(
                policy.timeout > Duration.ZERO,
                "a node's attempt is bounded: ${policy.timeout}",
            )
        }
    }

    @Test
    fun `a node that reads and a node that asks the model may be tried again`() {
        assertNotNull(policies.readOnly.retry, "a second read changes nothing")
        assertNotNull(policies.model.retry, "a question that was not answered has left nothing behind")
    }

    @Test
    fun `a node that proposes and a node that writes are never tried again`() {
        assertNull(
            policies.proposal.retry,
            "a second attempt would leave the user two proposals of the same change",
        )
        assertNull(
            policies.sideEffecting.retry,
            "the app has no idempotency contract for its writes",
        )
    }

    @Test
    fun `a node's attempts are few and named`() {
        val retry = requireNotNull(policies.model.retry)

        assertEquals(2, retry.maxAttempts, "one try and one retry")
        assertTrue(retry.initialDelay >= Duration.ZERO, "the wait is not negative")
        assertTrue(retry.maxDelay >= retry.initialDelay, "the ceiling is above the first wait")
        assertTrue(retry.backoffFactor >= 1.0, "the wait grows")
    }

    @Test
    fun `only the failures the app called transient are tried again`() {
        val retryable = requireNotNull(policies.model.toNodeConfig().retryConfig).exceptionClasses

        assertEquals(
            listOf(TransientNodeFailure::class, NodeTimeoutException::class),
            retryable,
            "a node is tried again for a failure that means not now, and for a timeout",
        )
    }

    @Test
    fun `the node that asks the model spends at most two attempts`() {
        val nodeAttempts = requireNotNull(policies.model.retry).maxAttempts

        assertEquals(
            2,
            nodeAttempts,
            "the node asks the model at most twice: one try and one retry",
        )
        assertNull(policies.proposal.retry, "the proposal node adds no attempts of its own")
    }

    @Test
    fun `the transport attempts of one run are counted from the transport's own budget`() {
        val nodeAttempts = requireNotNull(policies.model.retry).maxAttempts
        val transportAttempts = AdkRetryingModel.TRANSPORT_RETRIES + 1

        assertEquals(
            6,
            nodeAttempts * transportAttempts,
            "the most transport attempts one run may spend",
        )
    }
}
