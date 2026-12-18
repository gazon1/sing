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
 */
class SyncIngressFailure(
    val status: Int,
    message: String,
    cause: Throwable? = null,
) : RuntimeException(message, cause)

