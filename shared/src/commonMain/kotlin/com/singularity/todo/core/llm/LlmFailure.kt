package com.singularity.todo.core.llm

/**
 * A model request that did not succeed.
 *
 * ## What it carries, and what it does not
 *
 * The kind of failure and, where the provider said so, the status code. It never
 * carries the API key, the request body or the provider error text: a failure ends
 * up in a log or on a screen, and both outlive the request that caused them.
 */
class LlmFailure(val kind: Kind, val status: Int? = null, override val message: String, cause: Throwable? = null) :
    Exception(message, cause) {
    /** What went wrong, in the terms the app acts on. */
    enum class Kind {
        /** The endpoint rejected the key. */
        UNAUTHORIZED,

        /** The endpoint refused the request itself. */
        INVALID_REQUEST,

        /** The endpoint is busy and asked the caller to come back. */
        RATE_LIMITED,

        /** The endpoint failed. */
        PROVIDER,

        /** The answer could not be read. */
        MALFORMED,

        /** The endpoint could not be reached. */
        NETWORK,
    }
}

/**
 * The failure the transport reports for a provider error.
 *
 * The provider's own text is not carried: it can echo the request, and a failure
 * outlives the request. The kind is what the app acts on.
 */
internal fun com.aallam.openai.api.exception.OpenAIException.toLlmFailure(): LlmFailure {
    val kind =
        when (this) {
            is com.aallam.openai.api.exception.AuthenticationException,
            is com.aallam.openai.api.exception.PermissionException,
            -> LlmFailure.Kind.UNAUTHORIZED

            is com.aallam.openai.api.exception.InvalidRequestException -> LlmFailure.Kind.INVALID_REQUEST

            is com.aallam.openai.api.exception.RateLimitException -> LlmFailure.Kind.RATE_LIMITED

            // The request never reached the endpoint, or the answer never came back:
            // a transport failure, not a refusal by the endpoint itself.
            is com.aallam.openai.api.exception.OpenAITimeoutException -> LlmFailure.Kind.NETWORK

            is com.aallam.openai.api.exception.OpenAIIOException -> LlmFailure.Kind.NETWORK

            // The endpoint was reached and failed.
            is com.aallam.openai.api.exception.OpenAIHttpException,
            is com.aallam.openai.api.exception.OpenAIServerException,
            -> LlmFailure.Kind.PROVIDER

            is com.aallam.openai.api.exception.OpenAIAPIException -> LlmFailure.Kind.PROVIDER
        }
    return LlmFailure(
        kind = kind,
        message = "The model endpoint refused the request.",
        cause = this,
    )
}
