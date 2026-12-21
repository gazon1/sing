package com.singularity.todo.sync.ingress

/**
 * A failure the ingress can answer with an HTTP status.
 *
 * ## Why the status is carried and not derived
 *
 * The status is what the client sees, and the client groups its failures by
 * it. A malformed answer from the database is the database's fault (502), a
 * request the ingress itself refused is the caller's (400), and a missing
 * credential is (401). Deciding that here means the routes do not have to
 * know, and the codec does not have to return a status of its own.
 *
 * ## Why the answer is a code
 *
 * The body of the answer is a code from [SyncIngressCode], and the failure
 * is built through [of] so that it cannot be anything else: a code outside
 * the list becomes the generic one. The text of the exception that caused the
 * failure stays in the `cause` - it is the server's own business, and it is
 * the thing that must not reach the caller.
 */
class SyncIngressFailure private constructor(val status: Int, val code: String, cause: Throwable?) :
    RuntimeException(code, cause) {
        companion object {
            /**
             * A failure the ingress answers with [status] and a code.
             *
             * The code is normalized: a code the ingress does not speak becomes
             * the generic one, so the answer is always inside the vocabulary.
             */
            fun of(
                status: Int,
                code: String,
                cause: Throwable? = null,
            ): SyncIngressFailure = SyncIngressFailure(status, SyncIngressCode.of(code), cause)
        }
    }
