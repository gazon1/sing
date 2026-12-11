package com.singularity.todo.core.linkpreview

import com.sun.net.httpserver.HttpServer
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.request.get
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Tag
import java.net.InetSocketAddress
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * The seam #3458 asked about, shown to work on the JVM engine this app ships.
 *
 * ## What it proves
 *
 * The engine's DNS hook decides **which address the socket connects to**, and
 * nothing else. A fake name is pinned to loopback, the request goes to a server
 * that only listens on loopback, and the server still receives the fake name in
 * the `Host` header. So a vetted address can be pinned without the request
 * losing the original hostname it must present.
 *
 * ## What it does not prove
 *
 * TLS. SNI and certificate-hostname verification read the same URL host the
 * `Host` header does (CIO sets `TLSConfigBuilder.serverName` from it, OkHttp from
 * `Address.url().host`), so the header is the JVM-observable half of the same
 * fact; asserting it over TLS would need a certificate issued for the fake name.
 *
 * ## Why it is slow
 *
 * It binds a real socket. Loopback only, ephemeral port, no external DNS.
 */
@Tag("slow")
@Tag("slow:platform")
class DnsPinningSeamTest {
    @Test
    fun `a pinned address is connected to while the original host is presented`() =
        runTest {
            val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
            var receivedHost: String? = null
            server.createContext("/") { exchange ->
                receivedHost = exchange.requestHeaders.getFirst("Host")
                exchange.sendResponseHeaders(204, -1)
                exchange.close()
            }
            server.start()
            try {
                val port = server.address.port
                val client =
                    HttpClient(CIO) {
                        engine { dnsResolver = { listOf("127.0.0.1") } }
                    }
                client.use { it.get("http://pinned.test:$port/") }
                assertEquals("pinned.test:$port", receivedHost)
            } finally {
                server.stop(0)
            }
        }
}
