package com.singularity.todo.core.network

import com.singularity.todo.core.config.AppConfigValues
import io.ktor.client.HttpClientConfig
import io.ktor.client.network.sockets.ConnectTimeoutException
import io.ktor.client.network.sockets.SocketTimeoutException
import io.ktor.client.plugins.HttpRequestRetry
import io.ktor.client.plugins.HttpRequestTimeoutException
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import kotlinx.io.IOException
import kotlinx.coroutines.delay as coroutineDelay

/**
 * Whether a client replays a request that failed, and under which rules.
 *
 * ## Why the policy is chosen where the client is built
 *
 * Ktor's retry plugin is installed on a *client*, and in this project a client
 * is shared by everything that asks for one. A policy that said "retry
 * anything transient" would therefore also cover the OAuth form submissions
 * and the calendar writes that travel over the very same client - and a
 * replayed insert is a duplicated event.
 *
 * So the policy is a parameter of the factory, and the only policy that
 * exists besides "no retry" is one that can only ever replay a `GET`.
 */
enum class HttpRetryPolicy {
    /**
     * Every request is attempted exactly once.
     *
     * The default for every client in this project that is not the Google
     * Calendar one: the shared graph client, the OAuth client and the link
     * preview client.
     */
    None,

    /**
     * A bounded retry for idempotent reads.
     *
     * Only `GET` requests are eligible, only a short allowlist of transient
     * statuses and transport failures is, and the number of attempts is
     * fixed. See [installSafeReadRetry].
     */
    SafeRead,
}

/**
 * The envelope of the safe-read retry.
 *
 * ## Why these numbers
 *
 * Three attempts in total, with a backoff of roughly half a second and then a
 * second. Long enough to ride out a dropped connection or a server that
 * hiccuped, short enough that the caller's own deadline is what ends the
 * wait.
 *
 * ## The budget is the request timeout, and it covers the whole exchange
 *
 * The client installs its timeouts *before* this policy (see
 * `HttpClientFactory`), and in Ktor the timeout plugin's send handler then
 * wraps the retry plugin's: the request timeout covers every attempt and
 * every wait between them, not each attempt on its own. So a read is bounded
 * by the client's thirty-second request timeout in total — three attempts do
 * not buy three of them.
 *
 * The backoff lives inside that budget too. Ktor's `exponentialDelay` waits
 * `baseDelayMs * base^(retry - 1)` milliseconds plus a random part of
 * `randomizationMs`, so the two waits this policy allows are at most 750 ms
 * and 1250 ms — two seconds at most, on top of the attempts themselves.
 *
 * ## Why the backoff ignores `Retry-After`
 *
 * Ktor's default honours the header, and `Retry-After` is whatever the
 * server felt like answering - minutes, sometimes. A background sync that
 * sleeps for an arbitrary number of seconds is a sync that holds a worker slot
 * for an arbitrary number of seconds, so the header is ignored and the
 * envelope above is what bounds the wait.
 *
 * The envelope itself is the application's budget and lives in the application
 * configuration (`config/app-config/parts/Sync.pkl`); the constants below
 * read it, so that the number has one owner.
 */
internal object SafeReadRetry {
    /** Retries after the first attempt: three attempts in total. */
    val MAX_RETRIES: Int = AppConfigValues.SYNC_HTTP_READ_MAX_RETRIES.toInt()

    /** The first backoff, doubled for each further attempt. */
    val BASE_DELAY_MS: Long = AppConfigValues.SYNC_HTTP_READ_BASE_DELAY_MILLIS

    /** The ceiling of a single backoff. */
    val MAX_DELAY_MS: Long = AppConfigValues.SYNC_HTTP_READ_MAX_DELAY_MILLIS

    /** The jitter added to a backoff, so that two clients do not sync up. */
    val RANDOMIZATION_MS: Long = AppConfigValues.SYNC_HTTP_READ_RANDOMIZATION_MILLIS
}

/**
 * Installs the safe-read retry on a client.
 *
 * ## What is retried
 *
 * - A `GET` that answered `408` or a `5xx`: the server said, in effect,
 *   "not now". Those are the statuses a calendar read can meet while Google
 *   is having a bad minute.
 * - A `GET` whose transport failed with an I/O error: the connection
 *   dropped, the socket was reset, the name did not resolve.
 *
 * ## What is not retried
 *
 * - Anything that is not a `GET`. The method is the first thing the
 *   predicate looks at, so a `POST`, a `PATCH`, a `DELETE` and an OAuth
 *   form submission are never replayed, whatever they answer.
 * - `401`, `403`, `404`, `409`, `410` and `412`: these are the
 *   answers the calendar domain acts on, not transport noise. `410` is a
 *   full resync, `412` is a re-read, and `403` with a rate limit is the
 *   worker's business.
 * - Timeouts. A request that ran out of time has already spent its budget,
 *   and the timeout that raised it cancels the request's context - retrying
 *   it would multiply the deadline instead of shortening it.
 * - Cancellation. A cancelled request is not a failed request, and the
 *   backoff it would wait through is cancellable, so it propagates at once.
 *
 * @param backoff how the wait between attempts is spent. The default waits;
 *   a test passes a no-op so that the envelope is asserted without the
 *   clock.
 */
internal fun HttpClientConfig<*>.installSafeReadRetry(backoff: suspend (Long) -> Unit = { coroutineDelay(it) }) {
    install(HttpRequestRetry) {
        retryIf(maxRetries = SafeReadRetry.MAX_RETRIES) { request, response ->
            request.method == HttpMethod.Get && response.status.isTransientForRead()
        }
        retryOnExceptionIf(maxRetries = SafeReadRetry.MAX_RETRIES) { request, cause ->
            request.method == HttpMethod.Get && cause.isTransientTransportFailure()
        }
        exponentialDelay(
            base = 2.0,
            baseDelayMs = SafeReadRetry.BASE_DELAY_MS,
            maxDelayMs = SafeReadRetry.MAX_DELAY_MS,
            randomizationMs = SafeReadRetry.RANDOMIZATION_MS,
            respectRetryAfterHeader = false,
        )
        delay(backoff)
    }
}

/** The statuses a read may be repeated after. */
private fun HttpStatusCode.isTransientForRead(): Boolean = this == HttpStatusCode.RequestTimeout || value in 500..599

/** The transport failures a read may be repeated after. */
private fun Throwable.isTransientTransportFailure(): Boolean =
    this is IOException &&
        this !is HttpRequestTimeoutException &&
        this !is ConnectTimeoutException &&
        this !is SocketTimeoutException
