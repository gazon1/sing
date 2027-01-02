package com.singularity.todo.core.adk.graph

import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * How long one attempt of a node of a workflow may run.
 *
 * ## What is whose
 *
 * The runtime enforces the bound: ADK's own node configuration stops an attempt that ran out
 * of time. The app decides how long a node of its own may take, because the app knows which
 * node reaches the network and which one writes.
 *
 * ## Why there is no retry of the app's own
 *
 * A failed model call is tried again by the transport it goes through. ADK's OpenAI-compatible
 * integration allows two retries per call, and it retries exactly the failures that mean "not
 * now": an endpoint that could not be reached, and an endpoint that asked the caller to come
 * back later. A retry above that one would only multiply the attempts a run spends, so the app
 * has none.
 *
 * The node that creates a proposal is not tried again either, and that is not the transport's
 * business: a second attempt would leave the user two proposals of the same change, and the
 * app has no idempotency contract for it.
 */
internal data class NodePolicies(
    /** The bound of the node that asks the model a question. */
    val model: Duration = 60.seconds,
    /** The bound of the node that creates a proposal. */
    val proposal: Duration = 15.seconds,
    /** The bound of the nodes that stay inside the app. */
    val local: Duration = 30.seconds,
) {
    companion object {
        /** The bounds the app's workflows run with. */
        val Default: NodePolicies = NodePolicies()
    }
}
