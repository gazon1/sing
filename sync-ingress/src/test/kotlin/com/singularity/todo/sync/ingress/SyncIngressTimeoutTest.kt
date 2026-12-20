package com.singularity.todo.sync.ingress

import io.ktor.client.engine.ClientEngineClosedException
import io.ktor.client.plugins.HttpRequestTimeoutException
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.server.application.ApplicationStopped
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.isActive
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import java.io.IOException
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.Collections
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * The ingress and the database it forwards to.
 *
 * ## What is being checked
 *
 * That a database which stops answering ends the exchange instead of holding
 * it, that the service does not send the call twice while it waits, and that
 * the client is closed when the service stops.
 *
 * ## Why the database is a socket and not a fake
 *
 * A fake that answers in a millisecond cannot go quiet. The failure this is
 * about is a database that accepts the connection and then says nothing, and
 * the only way to be that database is a socket that stays open.
 *
 * ## Why the retry is not there
 *
 * A push may already have been applied on the server when the answer is lost.
 * Only the server can tell whether it was, and the answer is in the
 * idempotency table it keeps. A transport that retried on its own would send
 * the same patch twice and hope - so the count of what reached the database is
 * part of what is asserted here.
 */
@Tag("fast")
class SyncIngressTimeoutTest {
    @Test
    fun `a database that never answers ends the call in a timeout`() =
        runTest {
            val database = SilentDatabase()
            val client = ingressHttpClient(requestTimeout = 500, socketTimeout = 500)
            try {
                val rpc = PostgrestAuthenticatedSyncRpc(database.url(), "anon-key", client)

                val failure =
                    assertFailsWith<IOException> {
                        // Wall clock, not the test clock: the timeout under
                        // test is a real one.
                        withContext(Dispatchers.IO) {
                            rpc.call("sync_batch_apply", JsonObject(emptyMap()), "Bearer the-callers-own-token")
                        }
                    }

                assertTrue(
                    failure is HttpRequestTimeoutException || failure is SocketTimeoutException,
                    "the call must end in a timeout, not in " + failure::class.simpleName,
                )
            } finally {
                client.close()
                database.close()
            }
        }

    @Test
    fun `a database that never answers is asked once, not again`() =
        runTest {
            val database = SilentDatabase()
            val client = ingressHttpClient(requestTimeout = 500, socketTimeout = 500)
            try {
                val rpc = PostgrestAuthenticatedSyncRpc(database.url(), "anon-key", client)

                assertFailsWith<IOException> {
                    withContext(Dispatchers.IO) {
                        rpc.call("sync_batch_apply", JsonObject(emptyMap()), "Bearer the-callers-own-token")
                    }
                }

                // One connection, one request. The transport does not retry: a
                // push that was applied before the answer was lost must not be
                // applied again by the ingress.
                assertEquals(1, database.requests.get())
            } finally {
                client.close()
                database.close()
            }
        }

    @Test
    fun `the client is closed when the service stops`() {
        val client = ingressHttpClient()
        testApplication {
            application {
                syncIngressService(RecordingRpc(), client)
            }

            // The service has to be RUNNING before it can be stopped: the
            // routes and the stop handler are put in place when the server
            // starts, and a server that has not started has nothing to stop.
            startApplication()

            // The service is running here, so the client is open.
            assertTrue(client.isActive, "the client was closed while the service was running")

            // The server raises this event on the way down, and the client
            // must not outlive it: a client that keeps its connection pool
            // and its threads alive is a leak the service cannot see.
            application.monitor.raise(ApplicationStopped, application)

            // A closed client refuses to work. The port is one nothing
            // listens on: the point is not what the answer would be, but
            // that the client answers AT ALL - an open client would go and
            // try to connect, and a closed one refuses before it does.
            val failure =
                assertFailsWith<Exception> {
                    client.get("http://127.0.0.1:1/rest/v1/rpc").bodyAsText()
                }
            assertTrue(
                failure is ClientEngineClosedException || failure is CancellationException,
                "a closed client must refuse to work, but it failed with " + failure::class.simpleName,
            )
        }
    }

    /**
     * A database that accepts the connection and never answers.
     *
     * It counts the requests that reach it, because "the ingress sent it
     * twice" is a failure the count is the only witness of.
     */
    private class SilentDatabase : AutoCloseable {
        private val server = ServerSocket(0)

        /** The sockets that are held open, so they are not collected away. */
        private val held = Collections.synchronizedList(mutableListOf<Socket>())

        /** How many requests reached the database. */
        val requests = AtomicInteger()

        /** Whether the database has been closed. */
        @Volatile
        private var closed = false

        /** The thread that accepts the connections. */
        private val worker: Thread

        init {
            worker =
                Thread { acceptLoop() }.apply {
                    isDaemon = true
                    start()
                }
        }

        /**
         * The accepting loop.
         *
         * Every accepted socket is held open and silent: the connection is
         * there, the answer never comes. It is NOT closed after the first
         * bytes - a closed socket is a different failure (a broken
         * connection), and the failure under test is a server that says
         * nothing.
         */
        private fun acceptLoop() {
            while (!closed && !server.isClosed) {
                val socket =
                    try {
                        server.accept()
                    } catch (_: IOException) {
                        return
                    }
                requests.incrementAndGet()
                try {
                    socket.soTimeout = READ_TIMEOUT_MS
                    held += socket
                    val input = socket.getInputStream()
                    while (!closed && !socket.isClosed) {
                        val read = input.read(ByteArray(64))
                        if (read < 0) break
                    }
                } catch (_: Exception) {
                    // The caller went away, the socket was closed under the
                    // read, or the read timed out.
                } finally {
                    runCatching { socket.close() }
                    held -= socket
                }
            }
        }

        fun url(): String = "http://127.0.0.1:" + server.localPort + "/rest/v1"

        /**
         * Closes the database, and everything it is holding.
         *
         * Closing the server socket alone is not enough: the sockets it
         * accepted are still open, and the thread reading from them is still
         * blocked on a read that may not end for a minute. A test that leaves
         * that behind leaves a background thread and an open connection behind
         * with it, and a suite that runs the test many times leaves many.
         *
         * So the close closes the server, closes every socket it accepted - a
         * closed socket ends the blocked read - and waits for the thread to
         * finish, with a bounded wait: a thread that does not stop is a bug in
         * the test, and waiting for it for ever would hide it.
         */
        override fun close() {
            if (closed) return
            closed = true
            runCatching { server.close() }
            val sockets = synchronized(held) { held.toList() }
            sockets.forEach { socket -> runCatching { socket.close() } }
            worker.join(JOIN_TIMEOUT_MS)
        }

        private companion object {
            /** How long a held socket waits for bytes before giving up. */
            const val READ_TIMEOUT_MS = 60_000

            /** How long the close waits for the accepting thread to stop. */
            const val JOIN_TIMEOUT_MS = 5_000L
        }
    }

    /** A backend that answers, for the wiring that has no database in it. */
    private class RecordingRpc : AuthenticatedSyncRpc {
        override suspend fun call(
            function: String,
            params: JsonObject,
            authorization: String,
        ): String = "{}"
    }
}
