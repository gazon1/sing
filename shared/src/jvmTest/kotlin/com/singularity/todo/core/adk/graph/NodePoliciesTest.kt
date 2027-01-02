package com.singularity.todo.core.adk.graph

import com.singularity.todo.core.adk.AdkRetryingModel
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration

/**
 * The bounds of the workflow's nodes: how long one attempt of a node may run.
 *
 * ## What is under test
 *
 * Every node of a run is bounded in time, and the node that reaches the network is given the
 * longest bound of them -- a question to a model takes longer than the app's own work, and a
 * write is held shorter than that.
 *
 * ## Where the retry of a failed call lives
 *
 * Not here. A failed model call is tried again by the transport it goes through, and the number
 * of attempts it allows is ADK's: two retries per call, declared once in `AdkRetryingModel` and
 * proven over the wire in `AdkRuntimeTest`, which counts the HTTP requests a failing endpoint
 * receives. The app has no retry of its own above that one, so a run spends at most three
 * transport attempts and not more.
 */
@Tag("fast")
class NodePoliciesTest {
    private val policies = NodePolicies.Default

    @Test
    fun `every attempt of every node is bounded in time`() {
        listOf(
            policies.model,
            policies.proposal,
            policies.local,
        ).forEach { bound ->
            assertTrue(
                bound > Duration.ZERO,
                "a node's attempt is bounded: $bound",
            )
        }
    }

    @Test
    fun `the node that asks the model is given the longest bound`() {
        assertTrue(
            policies.model > policies.local,
            "a question to a model takes longer than the app's own work: ${policies.model} > ${policies.local}",
        )
        assertTrue(
            policies.local > policies.proposal,
            "a write is held shorter than the app's own work: ${policies.local} > ${policies.proposal}",
        )
    }

    @Test
    fun `the retry of a failed model call belongs to the transport`() {
        assertEquals(
            3,
            AdkRetryingModel.TRANSPORT_RETRIES + 1,
            "one call and the two retries the transport allows, and no retry of the app's own above them",
        )
    }
}
