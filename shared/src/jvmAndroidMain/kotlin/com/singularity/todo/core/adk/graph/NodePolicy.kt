package com.singularity.todo.core.adk.graph

import com.google.adk.kt.workflow.NodeConfig
import com.google.adk.kt.workflow.NodeTimeoutException
import com.google.adk.kt.workflow.RetryConfig
import com.singularity.todo.core.llm.LlmFailure
import kotlinx.coroutines.CancellationException
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * What a node of a workflow does, and therefore how it may fail and be tried again.
 *
 * The classification is the app's, because the app is the one that knows what a node does to
 * the user's data. The runtime knows how to retry; it does not know what is safe to retry.
 */
internal enum class NodeEffect {
    /** Reads something and changes nothing. */
    READ_ONLY,

    /** Asks the model a question. */
    MODEL,

    /** Creates a proposal the user has yet to decide about. */
    PROPOSAL,

    /** Writes the user's data. */
    SIDE_EFFECTING,
}

/**
 * How one node of a workflow behaves: how long one attempt may run, and whether the node may
 * be tried again.
 *
 * The retry engine is ADK's -- the policy says *what* may be retried and the runtime does the
 * trying. There is no retry loop of the app's own anywhere near a node.
 */
internal data class NodePolicy(
    /** How long one attempt of the node may run. Always finite. */
    val timeout: Duration,
    /** The retry policy, or null when the node is never tried again. */
    val retry: NodeRetry? = null,
) {
    /** The policy as ADK's own node configuration. */
    fun toNodeConfig(): NodeConfig =
        NodeConfig(
            timeout = timeout,
            retryConfig =
                retry?.let { attempt ->
                    RetryConfig(
                        maxAttempts = attempt.maxAttempts,
                        initialDelay = attempt.initialDelay,
                        maxDelay = attempt.maxDelay,
                        backoffFactor = attempt.backoffFactor,
                        // No randomness: a run of the same workflow must behave the same way
                        // every time, or a test of it proves nothing.
                        jitter = 0.0,
                        // Only the failures the app classified as transient, and a timeout,
                        // which is a failure of the attempt and not of the operation.
                        exceptionClasses =
                            listOf(
                                TransientNodeFailure::class,
                                NodeTimeoutException::class,
                            ),
                    )
                },
        )
}

/**
 * How many times a node may be tried, and how long the waits between the attempts are.
 *
 * [maxAttempts] counts the first attempt: two attempts are one try and one retry.
 */
internal data class NodeRetry(
    /** The attempts in all, the first one included. */
    val maxAttempts: Int,
    /** The wait before the first retry. */
    val initialDelay: Duration,
    /** The ceiling on any single wait. */
    val maxDelay: Duration,
    /** The multiplier of the wait after each attempt. */
    val backoffFactor: Double = 2.0,
)

/**
 * The policies of the workflow's nodes, one per effect.
 *
 * ## What may be tried again
 *
 * - a node that only reads may be tried again: a second read changes nothing;
 * - a node that asks the model may be tried again: a question that was not answered has
 *   left nothing behind;
 * - a node that creates a proposal may **not**: a second attempt would create a second
 *   proposal, and the user would be asked to decide about the same change twice. The app
 *   has no idempotency contract for it, so the retry is off;
 * - a node that writes the user's data may **not**, for the same reason: the app has no
 *   idempotency contract for its writes.
 *
 * ## The attempt budget
 *
 * One workflow run of the app's own workflows spends at most:
 *
 * - one logical model call (the node that asks the model), which the transport tries at
 *   most three times -- the call and the two retries ADK's Chat Completions client allows;
 * - two attempts of that node, so at most two logical model calls;
 * - six transport attempts in all.
 *
 * The budget is finite, it is written down here and in the ADR, and the layers multiply into
 * it rather than into each other without limit.
 *
 * The transport's own budget is ADK's, and the app does not configure it: the number of
 * retries it allows is declared once, in `AdkRetryingModel`, and it is proven over the wire
 * in `AdkRuntimeTest` (three HTTP attempts per model call). The node budget above is the
 * app's own, and `NodePolicyTest` is where it is checked.
 */
internal data class NodePolicies(
    /** The policy of a node that reads and changes nothing. */
    val readOnly: NodePolicy =
        NodePolicy(
            timeout = 30.seconds,
            retry = NodeRetry(maxAttempts = 2, initialDelay = 200.milliseconds, maxDelay = 1.seconds),
        ),
    /** The policy of a node that asks the model a question. */
    val model: NodePolicy =
        NodePolicy(
            timeout = 60.seconds,
            retry = NodeRetry(maxAttempts = 2, initialDelay = 500.milliseconds, maxDelay = 2.seconds),
        ),
    /** The policy of a node that creates a proposal: never tried again. */
    val proposal: NodePolicy = NodePolicy(timeout = 15.seconds, retry = null),
    /** The policy of a node that writes the user's data: never tried again. */
    val sideEffecting: NodePolicy = NodePolicy(timeout = 15.seconds, retry = null),
) {
    companion object {
        /** The policies the app's workflows run with. */
        val Default: NodePolicies = NodePolicies()
    }
}

/**
 * A failure that may be tried again.
 *
 * The app classifies a failure before the runtime retries it: a node that cannot reach the
 * endpoint may be tried again, a node that was refused may not, and the runtime's own engine
 * does the trying. A failure that is not one of these is never retried.
 */
internal class TransientNodeFailure(message: String, cause: Throwable) : Exception(message, cause)

/**
 * Runs a block that may fail transiently, and tells the runtime the failure may be tried again.
 *
 * The kinds that are transient are the ones that mean "not now": the endpoint could not be
 * reached, or it asked the caller to come back. The kinds that mean "not ever" -- a refused
 * key, a refused request -- travel on as themselves, and a node that raised one is not tried
 * again.
 */
internal suspend fun <T> asTransient(block: suspend () -> T): T =
    try {
        block()
    } catch (cancelled: CancellationException) {
        // A cancellation is not a failure of the endpoint: it is the caller stopping the run,
        // and it must travel on as itself -- never as a failure the runtime may try again.
        throw cancelled
    } catch (failure: LlmFailure) {
        if (failure.kind == LlmFailure.Kind.NETWORK || failure.kind == LlmFailure.Kind.RATE_LIMITED) {
            throw TransientNodeFailure(failure.message, failure)
        }
        throw failure
    }
