package com.singularity.todo.core.sync.binary

/**
 * The Protobuf transport's one capability: put bytes on a path, read bytes back.
 *
 * ## Why the transport is a port and not the client
 *
 * The transport is the seam that lets the SAME request be proven on two wires.
 * A contract test drives one scenario through the JSON client and through the
 * Protobuf client and compares what came back; for that comparison to mean
 * anything, the Protobuf client must be drivable without a network. A port
 * that takes bytes and answers bytes is that seam, and it is deliberately
 * smaller than an HTTP client: it knows nothing about URLs, headers or status
 * codes beyond what the caller needs to decide whether the exchange worked.
 *
 * ## What the port does NOT carry
 *
 * No identity. The caller's credentials are the transport's business, not the
 * caller's: the client asks for a path and a body, and the transport adds
 * whatever the session holds. A port that took a token would let a caller
 * name an identity, and a client that can name an identity is a client that
 * can name somebody else's.
 */
interface SyncBinaryTransport {
    /**
     * Posts [body] to [path] and answers what came back.
     *
     * The status is returned rather than thrown: a refusal is an answer, and
     * the client decides what it means. Only a failure to reach the server at
     * all throws.
     */
    suspend fun post(
        path: String,
        body: ByteArray,
    ): SyncBinaryResponse
}

/**
 * What the transport answered with.
 *
 * A class and not a data class: a [ByteArray] compares by identity, so a data
 * class over one would say two equal answers are different and a test that
 * compared them would fail for a reason that has nothing to do with the
 * answer.
 */
class SyncBinaryResponse(
    /** The HTTP status the server answered with. */
    val status: Int,
    /** The body, as the server sent it. */
    val body: ByteArray,
) {
    /** Whether the server accepted the exchange. */
    val isSuccess: Boolean
        get() = status in 200..299
}

/**
 * The paths the Protobuf ingress serves.
 *
 * ## Why they are written out here
 *
 * The client and the server must agree on the paths, and two lists of paths
 * are two answers to one question. The list lives in the module BOTH sides
 * depend on, and the server's routes are checked against it.
 *
 * The prefix is the contract's version: `sync.v1` in the package, `sync/v1`
 * in the path. A second version is a second prefix, not a second meaning
 * inside this one.
 */
object SyncBinaryPaths {
    /** A batch of patches, in. */
    const val PUSH: String = "sync/v1/push"

    /** A page of the event feed, in. */
    const val PULL: String = "sync/v1/pull"

    /** The account's profile documents, in. */
    const val SNAPSHOT: String = "sync/v1/snapshot"

    /** A question about the server's health, in. */
    const val HEALTH: String = "sync/v1/health"

    /** Every path the ingress serves. */
    val ALL: List<String> = listOf(PUSH, PULL, SNAPSHOT, HEALTH)
}
