package com.singularity.todo.core.adk

import co.touchlab.kermit.Logger
import com.google.adk.kt.agents.CallbackContext
import kotlinx.coroutines.CancellationException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * A safe, allowlisted record of one failed agent turn.
 *
 * It carries only structured metadata that is useful for diagnosis and safe to keep:
 * no prompts, model output, tool arguments/results, transcript text, credentials,
 * headers, or exception messages/bodies.
 */
internal data class AgentErrorDiagnostic(
    val category: String,
    val providerId: String,
    val httpStatus: Int?,
    val agentName: String?,
    val correlationId: String?,
    val retryCount: Int,
)

/**
 * The canonical owner of agent-turn failure diagnostics.
 *
 * ADK may surface the same failure through [AdkAgentErrorPlugin] and the turn's
 * normal exception path. This recorder emits exactly one record per turn and ignores
 * cancellation, which is control flow rather than an agent failure.
 *
 * The record's retry count is the number of retries the transport actually made: it is
 * told by [AdkRetryingModel], which hears every retry from ADK's own retry callback. The
 * first attempt is not a retry, and a model call that was never retried is not one either.
 *
 * The record is best-effort observability: a sink that fails does not change what the
 * caller of the turn sees.
 */
internal class AgentTurnDiagnostics(
    private val providerId: String,
    private val agentName: String = AdkNames.AGENT,
    private val sink: (AgentErrorDiagnostic) -> Unit = defaultSink,
) {
    private val emitted = AtomicBoolean(false)

    private val retries = AtomicInteger(0)

    @Volatile
    private var callbackAgentName: String? = null

    @Volatile
    private var correlationId: String? = null

    /** Records one actual transport retry: the initial attempt is not a retry. */
    fun noteRetry() {
        retries.incrementAndGet()
    }

    /** Records safe context from ADK's agent-error callback, then emits once. */
    fun noteAgentError(
        context: CallbackContext,
        error: Throwable,
    ) {
        if (error.isCancellation()) return
        val resolvedAgentName = context.agentName.takeUnless { it.isBlank() }
        callbackAgentName = resolvedAgentName
        correlationId = context.invocationId
        emit(error, resolvedAgentName)
    }

    /** Emits a diagnostic for a turn failure when the callback did not report it. */
    fun reportFailure(error: Throwable) {
        if (error.isCancellation()) return
        emit(error)
    }

    private fun emit(
        error: Throwable,
        agentNameOverride: String? = null,
    ) {
        if (!emitted.compareAndSet(false, true)) return
        val failure = error.toLlmFailure()
        val record =
            AgentErrorDiagnostic(
                category = failure.kind.name,
                providerId = providerId,
                httpStatus = failure.status,
                agentName = agentNameOverride ?: callbackAgentName ?: agentName,
                correlationId = correlationId,
                retryCount = retries.get(),
            )
        try {
            sink(record)
        } catch (cancellation: CancellationException) {
            // A cancellation is control flow, not a broken sink: it is not swallowed.
            throw cancellation
        } catch (_: Exception) {
            // Best-effort observability: a sink that fails must not replace the original
            // agent failure, nor turn a finished turn into a failed one.
        }
    }

    internal companion object {
        const val TAG = "AdkAgentError"
        val defaultSink: (AgentErrorDiagnostic) -> Unit = { record ->
            Logger.withTag(TAG).w { "Agent turn failed: $record" }
        }
    }
}

internal fun Throwable.isCancellation(): Boolean =
    generateSequence(this) { it.cause }.any { it is CancellationException }
