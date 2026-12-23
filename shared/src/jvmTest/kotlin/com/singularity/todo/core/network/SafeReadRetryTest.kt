package com.singularity.todo.core.network

import com.singularity.todo.core.error.runCatchingCancellable
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.plugins.HttpRequestTimeoutException
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.patch
import io.ktor.client.request.post
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.io.IOException
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The safe-read retry, exercised against a client whose answers the test chooses.
 *
 * ## What is at stake
 *
 * The policy is the one place where a request can be sent twice, so every
 * question about it is a question about a duplicate: which statuses are
 * repeated, which are not, which methods are eligible at all, and what happens
 * when the caller walks away mid-flight.
 *
 * The client here is built with the production policy - the same
 * [installSafeReadRetry] the calendar client uses - and only the wait between
 * attempts is stubbed out, so the assertions are about the envelope and not
 * about the clock.
 */
@Tag("fast")
class SafeReadRetryTest {
    /** A client with the production policy and no waiting. */
    private fun client(engine: MockEngine): HttpClient =
        HttpClient(engine) {
            expectSuccess = false
            installSafeReadRetry(backoff = { })
        }

    @Test
    fun `a transient read is asked again and then succeeds`() =
        runTest {
            var calls = 0
            val engine =
                MockEngine {
                    calls++
                    respond("{}", if (calls == 1) HttpStatusCode.ServiceUnavailable else HttpStatusCode.OK)
                }

            val response = client(engine).get("https://example.com/a")

            assertEquals(HttpStatusCode.OK, response.status)
            assertEquals(2, engine.requestHistory.size, "the read must be asked once more")
        }

    @Test
    fun `a read that keeps failing is attempted three times and then stops`() =
        runTest {
            val engine = MockEngine { respond("{}", HttpStatusCode.BadGateway) }

            val response = client(engine).get("https://example.com/a")

            assertEquals(HttpStatusCode.BadGateway, response.status, "the last answer is the answer")
            assertEquals(
                SafeReadRetry.MAX_RETRIES + 1,
                engine.requestHistory.size,
                "the envelope is finite and the terminal answer is handed back",
            )
        }

    @Test
    fun `a dead sync token is not asked again`() =
        runTest {
            val engine = MockEngine { respond("{}", HttpStatusCode.Gone) }

            client(engine).get("https://example.com/a")

            assertEquals(1, engine.requestHistory.size, "410 is a branch of the domain, not noise")
        }

    @Test
    fun `a stale etag is not asked again`() =
        runTest {
            val engine = MockEngine { respond("{}", HttpStatusCode.PreconditionFailed) }

            client(engine).get("https://example.com/a")

            assertEquals(1, engine.requestHistory.size, "412 is a branch of the domain, not noise")
        }

    @Test
    fun `a refusal is not asked again`() =
        runTest {
            val engine = MockEngine { respond("{}", HttpStatusCode.Forbidden) }

            client(engine).get("https://example.com/a")

            assertEquals(1, engine.requestHistory.size, "403 is the worker's business, not the transport's")
        }

    @Test
    fun `a missing answer is not asked again`() =
        runTest {
            val engine = MockEngine { respond("{}", HttpStatusCode.NotFound) }

            client(engine).get("https://example.com/a")

            assertEquals(1, engine.requestHistory.size, "404 is not transient")
        }

    @Test
    fun `a 408 is asked again`() =
        runTest {
            var calls = 0
            val engine =
                MockEngine {
                    calls++
                    if (calls == 1) {
                        respond("{}", HttpStatusCode.RequestTimeout)
                    } else {
                        respond("{}", HttpStatusCode.OK)
                    }
                }

            client(engine).get("https://example.com/a")

            assertEquals(2, calls, "408 is the server saying not now")
        }

    @Test
    fun `a request timeout is not asked again`() =
        runTest {
            var calls = 0
            val engine =
                MockEngine {
                    calls++
                    throw HttpRequestTimeoutException("the request ran out of time", null)
                }

            assertFailsWith<HttpRequestTimeoutException> {
                client(engine).get("https://example.com/a")
            }

            assertEquals(1, calls, "a timeout has already spent its budget")
        }

    @Test
    fun `a dropped connection is asked again`() =
        runTest {
            var calls = 0
            val engine =
                MockEngine {
                    calls++
                    if (calls == 1) throw IOException("the socket went away")
                    respond("{}", HttpStatusCode.OK)
                }

            val response = client(engine).get("https://example.com/a")

            assertEquals(HttpStatusCode.OK, response.status)
            // The count is the calls, not the history: a request that failed inside the
            // engine never reaches the history, so the history alone would say "one attempt".
            assertEquals(2, calls, "a transport failure is transient")
        }

    @Test
    fun `an insert is never asked again`() =
        runTest {
            val engine = MockEngine { respond("{}", HttpStatusCode.InternalServerError) }

            client(engine).post("https://example.com/a")

            assertEquals(1, engine.requestHistory.size, "a replayed insert is a duplicated event")
        }

    @Test
    fun `an update is never asked again`() =
        runTest {
            val engine = MockEngine { respond("{}", HttpStatusCode.InternalServerError) }

            client(engine).patch("https://example.com/a")

            assertEquals(1, engine.requestHistory.size, "a replayed update is a second write")
        }

    @Test
    fun `a deletion is never asked again`() =
        runTest {
            val engine = MockEngine { respond("{}", HttpStatusCode.ServiceUnavailable) }

            client(engine).delete("https://example.com/a")

            assertEquals(1, engine.requestHistory.size, "a cancellation is not a failure")
        }

    @Test
    fun `a cancelled read stops at once and is not asked again`() =
        runTest {
            val engine = MockEngine { respond("{}", HttpStatusCode.ServiceUnavailable) }
            val waiting = CompletableDeferred<Unit>()
            val client =
                HttpClient(engine) {
                    expectSuccess = false
                    installSafeReadRetry(
                        backoff = {
                            waiting.complete(Unit)
                            awaitCancellation()
                        },
                    )
                }

            val job = launch { client.get("https://example.com/a") }
            waiting.await()
            job.cancelAndJoin()

            assertEquals(1, engine.requestHistory.size, "a cancelled read must not be attempted again")
        }

    /**
     * A read cancelled while it is *in flight* is not asked again either.
     *
     * The other cancellation test cancels during the backoff — between two attempts,
     * where the request is over and the wait has begun. This one cancels during the
     * request itself: the engine is asked, the engine suspends, and the caller walks
     * away. That is the case the retry plugin has to get right on its own, because the
     * cancellation arrives while the request is in flight rather than between two of
     * them.
     *
     * Three things are pinned. The cancellation comes out as a cancellation and not as a
     * recoverable failure — the caller asked to stop, and a failed request it did not
     * make is a lie. No second attempt starts: a request that was cancelled has not
     * failed, so there is nothing to repeat. And the client is closed afterwards, so a
     * cancelled read does not leave anything of it running.
     */
    @Test
    fun `a read cancelled while the request is in flight is not asked again`() =
        runTest {
            var calls = 0
            val entered = CompletableDeferred<Unit>()
            val engine =
                MockEngine {
                    calls++
                    entered.complete(Unit)
                    // Suspends until the request's context is cancelled — the shape of a
                    // request that is waiting for the network. No sleep, no wall clock.
                    awaitCancellation()
                }
            val client =
                HttpClient(engine) {
                    expectSuccess = false
                    installSafeReadRetry(backoff = { })
                }

            // `runCatchingCancellable` re-throws a cancellation instead of turning it
            // into a value, so the flag below says what the client did: a client that
            // swallowed the cancellation and answered with something else would set it.
            var answered = false
            val job =
                launch {
                    runCatchingCancellable { client.get("https://example.com/a") }
                    answered = true
                }
            entered.await()
            job.cancelAndJoin()
            client.close()

            assertFalse(
                answered,
                "the cancellation is not turned into a recoverable failure: the request came back with an answer",
            )
            assertTrue(job.isCancelled, "and it comes out as a cancellation")
            assertEquals(1, calls, "a cancelled request must not be attempted again")
            assertTrue(
                client.coroutineContext.job.isCompleted,
                "the client is closed, so nothing of it is left running",
            )
        }

    /**
     * The request timeout covers the whole exchange, the retries included.
     *
     * The client installs its timeouts *before* the retry policy, and in Ktor the
     * timeout plugin's send handler then wraps the retry plugin's: the timeout is
     * started once, and every attempt and every wait between them happens inside
     * it. So a read that is attempted three times is still one exchange of the
     * client's request timeout - three attempts do not buy three of them.
     *
     * The test says so by the outcome. With the timeout around the whole exchange,
     * the attempts that do not fit in the budget are cut off and the caller hears
     * about the timeout. With a timeout per attempt, the three attempts fit and the
     * caller gets the last answer instead.
     *
     * The clock is the test's, and the timeout is measured with it: an attempt is
     * given 300 ms and the exchange 400, so the second attempt cannot finish inside
     * the budget and the third cannot start.
     */
    @Test
    fun `the request timeout covers the retries too`() =
        runTest {
            var calls = 0
            val engine =
                MockEngine {
                    calls++
                    delay(300)
                    respond("{}", HttpStatusCode.BadGateway)
                }
            val client =
                HttpClient(engine) {
                    expectSuccess = false
                    install(HttpTimeout) { requestTimeoutMillis = 400 }
                    installSafeReadRetry(backoff = { })
                }

            val failure = assertFails { client.get("https://example.com/a") }

            assertTrue(
                failure is HttpRequestTimeoutException || failure is CancellationException,
                "the exchange ran out of time rather than answering: $failure",
            )
            assertTrue(
                calls < SafeReadRetry.MAX_RETRIES + 1,
                "the timeout cut the exchange short: $calls attempts",
            )
            client.close()
        }
}
