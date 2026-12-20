package com.singularity.todo.core.sync.binary

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Counts what the sync transports did, and nothing else.
 *
 * ## What is counted
 *
 * A transport, an operation and an outcome: `json` / `push` / `ok`,
 * `protobuf` / `pull` / `http_503`. That is the whole vocabulary, and it is
 * deliberately small: the numbers answer "which transport is being used and
 * is it working", which is what #3764 needs before it may retire the JSON
 * one.
 *
 * ## What is NOT counted
 *
 * No document, no patch, no token, no header, no URL with a query in it. A
 * counter that carried a payload would put a user's task titles into a
 * metrics sink, and a sink is the one place data leaks from quietly - it is
 * copied into dashboards, exported to third parties and kept longer than the
 * app keeps anything. So the counters hold three short strings and a number.
 *
 * ## One operation, one outcome
 *
 * The counters are the rollout's evidence, so they have to mean what they
 * say. Two rules hold that:
 *
 *  - **One logical operation records exactly one outcome.** A counter that
 *    says `ok` and `malformed` for one push tells the dashboard that two
 *    things happened, and neither of them is true.
 *  - **A 2xx answer is not a successful sync.** The answer has to arrive,
 *    be read, and be read as a success. A server that answers `200` with a
 *    refusal, or with an answer this build cannot read, has refused the
 *    operation - and the counters have to say so.
 *
 * Both transports follow these rules, and they use the SAME outcome names
 * for the SAME situation: a refused batch is `rejected` on the JSON wire and
 * on the binary one, and an answer that cannot be read is `malformed` on
 * both. The vocabulary lives here, in one place, so that the two clients
 * cannot drift apart - the rollout reads one table, and a table with two
 * definitions of "success" in it is not a table.
 *
 * ## Why the lock
 *
 * The sync engine pushes on one scope and the work scheduler pushes on
 * another, so two coroutines can record at the same time. A map that is
 * written from two threads is a map that can be corrupted, and a metrics
 * object that throws while counting is worse than one that counts badly. The
 * lock is the cheapest thing that is certainly right.
 */
class SyncTransportMetrics {
    private val lock = Mutex()
    private val counters = mutableMapOf<String, Long>()

    /**
     * Records one outcome.
     *
     * [transport] names the wire (`json`, `protobuf`), [operation] names the
     * call (`push`, `pull`, `snapshot`, `health`) and [outcome] names what
     * happened (`ok`, `http_401`, `failed`).
     */
    suspend fun record(
        transport: String,
        operation: String,
        outcome: String,
    ) {
        lock.withLock {
            val key = "$transport/$operation/$outcome"
            counters[key] = (counters[key] ?: 0L) + 1L
        }
    }

    /** The number of times one outcome happened. */
    suspend fun count(
        transport: String,
        operation: String,
        outcome: String,
    ): Long = lock.withLock { counters["$transport/$operation/$outcome"] ?: 0L }

    /** Every counter, as `transport/operation/outcome` to count. */
    suspend fun snapshot(): Map<String, Long> = lock.withLock { counters.toMap() }

    companion object {
        /** The wire the JSON transport counts itself under. */
        const val JSON_WIRE = "json"

        /** The wire the binary transport counts itself under. */
        const val PROTOBUF_WIRE = "protobuf"

        /** The operation a batch of patches is pushed under. */
        const val PUSH = "push"

        /** The operation the event feed is pulled under. */
        const val PULL = "pull"

        /** The operation the profile snapshot is fetched under. */
        const val SNAPSHOT = "snapshot"

        /** The operation the server's health is asked about under. */
        const val HEALTH = "health"

        /**
         * The operation was carried out, and the answer was read as a success.
         *
         * This is the ONLY outcome that means "the sync worked", and it is
         * recorded after the answer was decoded and understood - not when the
         * bytes arrived.
         */
        const val OK = "ok"

        /**
         * The server read the request and answered that it will not carry it
         * out: a refused batch, or a server that says it is not healthy.
         */
        const val REJECTED = "rejected"

        /**
         * The answer arrived, but it is not an answer this endpoint gives, or
         * it carries a value this build cannot read.
         */
        const val MALFORMED = "malformed"

        /**
         * The answer never came: the network, the transport or a timeout.
         */
        const val FAILED = "failed"

        /**
         * The code the two transports group an unreadable answer under.
         *
         * The same code on both wires, so the crash reporter has one group for
         * "the sync server answered something this build cannot read" and not
         * one group per transport.
         */
        const val MALFORMED_RESPONSE_CODE = "sync.malformed_response"

        /**
         * The outcome of an answer that arrived with a non-2xx status.
         *
         * The status is part of the outcome, because the statuses mean
         * different things: `http_401` is an identity the server refused,
         * `http_413` is a request too large, `http_503` is a server that is
         * busy. A single "failed" for all of them would throw away the one
         * thing the dashboard needs to tell them apart.
         */
        fun httpOutcome(status: Int): String = "http_$status"
    }
}
