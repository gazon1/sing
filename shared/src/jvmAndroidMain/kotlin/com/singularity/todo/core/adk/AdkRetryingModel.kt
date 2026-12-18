package com.singularity.todo.core.adk

import com.google.adk.kt.models.LlmRequest
import com.google.adk.kt.models.LlmResponse
import com.google.adk.kt.models.Model
import com.google.adk.kt.models.openai.ChatCompletionsApiException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import java.io.IOException

/**
 * The agent's model, with the retries the reader is told about.
 *
 * ## Why the retry is here and not in the transport
 *
 * ADK's OpenAI-compatible transport retries on its own, and it does it silently: the model
 * asked the endpoint, the endpoint was busy, the transport waited and asked again — and the
 * reader saw a spinner that said nothing for as long as it took. A reader who is waiting for
 * an answer deserves to know that the answer is being fetched again, especially when the wait
 * is long.
 *
 * So the attempt is counted here, where the count can be reported, and the count is reported
 * as an event the chat shows: "повтор 2/5".
 *
 * ## What is retried
 *
 * Only what is worth retrying: the endpoint is busy (429), the endpoint failed (5xx), or the
 * request did not arrive at all (a network failure). A request the endpoint refused — a wrong
 * key, a wrong request — is refused again just the same, so it is not retried at all.
 *
 * The retry is of the *model call*, never of the turn: a model call has no side effects, while a
 * turn may have called tools that changed the user's data.
 */
internal class AdkRetryingModel(
    private val delegate: Model,
    /** Told about every retry: the number of the retry and how many are allowed. */
    private val onRetry: (attempt: Int, total: Int) -> Unit,
) : Model {
    override val name: String get() = delegate.name

    // The transport fails in more ways than one, and the failure itself says whether it is
    // worth another attempt: the rule that decides is `isWorthRetrying`, not the type of the
    // exception. Everything else — a cancellation — is thrown on as it is.
    @Suppress("TooGenericExceptionCaught")
    override fun generateContent(
        request: LlmRequest,
        stream: Boolean,
    ): Flow<LlmResponse> =
        flow {
            var attempt = 0
            while (true) {
                attempt++
                try {
                    delegate.generateContent(request, stream).collect { emit(it) }
                    return@flow
                } catch (cancellation: CancellationException) {
                    throw cancellation
                } catch (failure: Exception) {
                    if (attempt > MAX_RETRIES || !failure.isWorthRetrying()) throw failure
                    onRetry(attempt, MAX_RETRIES)
                    delay(backoffMillis(attempt))
                }
            }
        }

    private companion object {
        /** How many times a request may be tried again. */
        const val MAX_RETRIES = 5

        /** The first wait before a retry. */
        const val FIRST_BACKOFF_MILLIS = 500L

        /** The longest wait before a retry. */
        const val MAX_BACKOFF_MILLIS = 8_000L

        /** How long to wait before the given retry: longer each time, up to a ceiling. */
        fun backoffMillis(attempt: Int): Long =
            (FIRST_BACKOFF_MILLIS shl (attempt - 1)).coerceAtMost(MAX_BACKOFF_MILLIS)

        /** Whether the failure is worth another attempt. */
        fun Throwable.isWorthRetrying(): Boolean =
            when (this) {
                is ChatCompletionsApiException -> statusCode == 429 || (statusCode ?: 0) >= 500
                is IOException -> true
                else -> false
            }
    }
}
