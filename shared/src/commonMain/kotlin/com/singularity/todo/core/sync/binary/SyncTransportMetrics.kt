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
}
