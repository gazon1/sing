package com.singularity.todo.core.adk

import com.google.adk.kt.models.LlmRequest
import com.google.adk.kt.models.LlmResponse
import com.google.adk.kt.models.Model
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow

/**
 * Reports each retry of a model call using the transport's per-attempt header callback.
 *
 * ADK 2.1.0 owns the retry policy: two retries at most, and no retry after streaming
 * has started. Its public HttpOptions cannot disable retries or inspect response
 * headers. Starting a second model call on failure would multiply the request budget
 * and could repeat partial output. The callback counts the attempts ADK actually starts.
 */
internal class AdkRetryingModel(
    override val name: String,
    private val model: (onAttempt: () -> Unit) -> Model,
    private val onRetry: (attempt: Int, total: Int) -> Unit,
) : Model {
    override fun generateContent(
        request: LlmRequest,
        stream: Boolean,
    ): Flow<LlmResponse> =
        flow {
            var attempts = 0
            val delegate =
                model {
                    val retry = attempts++
                    if (retry > 0) onRetry(retry, MAX_RETRIES)
                }
            delegate.generateContent(request, stream).collect { emit(it) }
        }

    internal companion object {
        /** ADK 2.1.0's Chat Completions transport allows two retries per model call. */
        const val MAX_RETRIES = 2
    }
}
