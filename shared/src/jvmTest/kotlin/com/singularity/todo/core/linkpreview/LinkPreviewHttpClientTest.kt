package com.singularity.todo.core.linkpreview

import com.sun.net.httpserver.HttpServer
import io.ktor.client.request.get
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Tag
import java.net.InetSocketAddress
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/**
 * The production link-preview client's DNS hook, exercised against the JVM engine
 * this app ships.
 *
 * ## The case that matters
 *
 * `localhost` resolves to loopback, which a preview may not reach. [PageFetcher]
 * refuses it before a request, but the point of the hook is the other half: the
 * engine asks it again to open the socket, and it must refuse there too. So a
 * **real** server listens on loopback and the request goes to it by name. If the
 * hook let the address through, the server would see the connection and the count
 * would not be zero; a request to a closed port would pass this test even with no
 * protection at all, because the TCP refusal alone fails it. That is why the
 * server exists.
 *
 * ## What is not here
 *
 * The system-proxy opt-out. On the JVM, CIO has no per-client way to disable the
 * system proxy in 3.6.1 (see the client's KDoc), so the proxy case is a documented
 * limit, not a tested property. Android, on OkHttp, opts out and tests it in
 * `androidHostTest`.
 *
 * ## Why it is slow
 *
 * It binds a real socket and drives a real client. Loopback only, ephemeral port,
 * no external DNS.
 */
@Tag("slow")
@Tag("slow:platform")
class LinkPreviewHttpClientTest {
    @Test
    fun `the client refuses a name that resolves to loopback before connecting`() =
        runTest {
            val hits = AtomicInteger()
            val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
            server.createContext("/") { exchange ->
                hits.incrementAndGet()
                exchange.sendResponseHeaders(200, -1)
                exchange.close()
            }
            server.start()
            try {
                val client = createLinkPreviewHttpClient()
                client.use {
                    assertFailsWith<Exception> { it.get("http://localhost:${server.address.port}/") }
                }
                // The server is listening and would answer; only the DNS hook can stop
                // the connection from ever reaching it.
                assertEquals(0, hits.get(), "the loopback server must receive no connection")
            } finally {
                server.stop(0)
            }
        }
}
