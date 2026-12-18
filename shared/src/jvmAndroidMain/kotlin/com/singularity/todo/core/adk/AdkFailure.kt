package com.singularity.todo.core.adk

import com.google.adk.kt.models.openai.ChatCompletionsApiException
import com.singularity.todo.core.llm.LlmFailure
import java.io.IOException

/**
 * What the transport failed with, in the app's own terms.
 *
 * ## What it does not carry
 *
 * The provider's own text, and the request that caused the failure. A failure ends up in a log
 * or on a screen, and both outlive the request: the provider's text can echo the request, and
 * the request is the user's content. The kind is what the app acts on.
 */
internal fun Throwable.toLlmFailure(): LlmFailure {
    val kind =
        when (this) {
            is LlmFailure -> {
                return this
            }

            is ChatCompletionsApiException -> {
                when (statusCode) {
                    401, 403 -> LlmFailure.Kind.UNAUTHORIZED
                    400 -> LlmFailure.Kind.INVALID_REQUEST
                    429 -> LlmFailure.Kind.RATE_LIMITED
                    else -> LlmFailure.Kind.PROVIDER
                }
            }

            // The request never reached the endpoint, or the answer never came back: a
            // transport failure, not a refusal by the endpoint itself.
            is IOException -> {
                LlmFailure.Kind.NETWORK
            }

            else -> {
                LlmFailure.Kind.PROVIDER
            }
        }
    return LlmFailure(
        kind = kind,
        status = (this as? ChatCompletionsApiException)?.statusCode,
        message = "The model endpoint refused the request.",
        // A provider-controlled error type or a transport exception can contain request data.
        // Keep the original kind and status, so logging this failure cannot expose that data.
    )
}
