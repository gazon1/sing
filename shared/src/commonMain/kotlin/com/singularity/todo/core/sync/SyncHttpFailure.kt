package com.singularity.todo.core.sync

import com.singularity.todo.core.error.TransportException

/**
 * A failure that carries the HTTP status the exchange that caused it had.
 *
 * ## Why the status travels beside the failure and not inside it
 *
 * The status is what tells a refusal from a lost connection, and the rollout
 * measures both. [TransportException] is the project's public failure, and it
 * is not changed here: its constructors, its fields and its meaning are the
 * same as they were, because a metric is not a reason to reshape an error
 * every caller reads.
 *
 * So the status is carried in the wrapper the SEAM throws, and the wrapper is
 * unwrapped again before the failure leaves the client: what the caller sees
 * is the same [TransportException] it has always seen, and what the counters
 * see is the status the server answered with.
 *
 * ## Why it is internal
 *
 * It is a seam between two files of this module, not a thing a caller may
 * catch. A transport that answers `401` throws the project's failure; the
 * status beside it is instrumentation, and instrumentation that can be
 * caught from outside becomes part of the contract by accident.
 */
internal class SyncHttpFailure(
    /** The status the server answered with, or null when no answer arrived. */
    val status: Int?,
    /** The failure the caller sees. */
    val error: TransportException,
) : RuntimeException(error.message, error)

/**
 * The status an answer that arrived carries on the JSON wire.
 *
 * PostgREST answers a function call with `200` and a body, and the SDK hands
 * the body over only for an answer that arrived - so an answer that this
 * transport read is an answer that carried `200`. That is what lets the JSON
 * wire name the status of an answer it could not read, exactly as the binary
 * wire names the status of the answer it could not decode.
 *
 * The status of a REFUSED call is not assumed: it comes from the server, and
 * it is carried by [SyncHttpFailure].
 */
internal object SyncHttpStatus {
    /** The status an answer that arrived carries. */
    const val ANSWERED: Int = 200
}
