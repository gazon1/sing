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
