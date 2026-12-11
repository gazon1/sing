package com.singularity.todo.core.linkpreview

import com.sun.net.httpserver.HttpServer
import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.request.get
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Tag
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ProxySelector
import java.net.SocketAddress
import java.net.URI
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * The link-preview client's DNS hook and proxy policy, on the JVM.
 *
 * The client is the same OkHttp one the phone runs, so these cases cover the
 * production mechanism on both targets.
 *
 * @Tag slow: it binds sockets and drives a real client. Loopback only.
 */
@Tag("slow")
@Tag("slow:platform")
class LinkPreviewHttpClientTest {
    private lateinit var server: HttpServer
    private val hits = AtomicInteger()
    private var saved: ProxySelector? = null

    @BeforeEach
    fun setUp() {
        server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange ->
            hits.incrementAndGet()
            exchange.sendResponseHeaders(200, -1)
            exchange.close()
        }
        server.start()
        saved = ProxySelector.getDefault()
    }

    @AfterEach
    fun tearDown() {
        ProxySelector.setDefault(saved)
        server.stop(0)
    }

    private fun client(resolve: (String) -> Array<InetAddress>) =
        HttpClient(OkHttp) {
            expectSuccess = false
            followRedirects = false
            engine {
                config { proxy(Proxy.NO_PROXY) }
                dns = vettedDns(resolve)
            }
        }

    @Test
    fun `a name that resolves to loopback is refused before connecting`() =
        runTest {
            client { arrayOf(InetAddress.getByName("127.0.0.1")) }.use {
                assertFailsWith<Exception> { it.get("http://preview.test:${server.address.port}/") }
            }
            assertEquals(0, hits.get(), "the loopback server must receive no connection")
        }

    /**
     * The DNS rebinding case, end to end.
     *
     * The preflight answer is public, so [PageFetcher] lets the request go; the
     * connect-time answer is loopback. The hook must refuse it, and the loopback
     * server must receive nothing. This is the scenario the protection exists for,
     * and only a resolver whose answer changes between the two lookups can produce
     * it deterministically.
     */
    @Test
    fun `an answer that changes from public to loopback between preflight and connect is refused`() =
        runTest {
            // Preflight (PageFetcher's resolver) says public, so the request is allowed to go.
            val preflight =
                object : HostAddressResolver {
                    override suspend fun resolve(host: String): List<String> = listOf("93.184.216.34")
                }
            // The engine, connecting, resolves the same name to loopback.
            client { arrayOf(InetAddress.getByName("127.0.0.1")) }.use { http ->
                val fetcher = PageFetcher(http, preflight)
                assertFailsWith<PreviewFetchException> {
                    fetcher.fetch("http://rebind.test:${server.address.port}/", 1024, FetchKind.Html)
                }
            }
            assertEquals(0, hits.get(), "the rebinding target must receive no connection")
        }

    @Test
    fun `a mixed public and private answer is refused whole`() {
        val dns =
            vettedDns {
                arrayOf(InetAddress.getByName("93.184.216.34"), InetAddress.getByName("10.0.0.1"))
            }
        assertTrue(dns.lookup("example.test").isEmpty())
    }

    @Test
    fun `an empty answer is refused`() {
        val dns = vettedDns { emptyArray() }
        assertTrue(dns.lookup("example.test").isEmpty())
    }

    @Test
    fun `a public answer is passed through unchanged`() {
        val public = arrayOf(InetAddress.getByName("93.184.216.34"))
        assertEquals(public.toList(), vettedDns { public }.lookup("example.test"))
    }

    /**
     * The system proxy is not consulted.
     *
     * A [ProxySelector] that records every call stands in for a system proxy. If the
     * client used it, the selector would be asked for this request and the proxy would
     * resolve the target itself, bypassing the DNS hook. The assertion is that it is
     * never asked, and that the local origin is never reached either.
     */
    @Test
    fun `the client does not consult the system proxy`() =
        runTest {
            val selections = AtomicInteger()
            ProxySelector.setDefault(
                object : ProxySelector() {
                    override fun select(uri: URI): List<Proxy> {
                        selections.incrementAndGet()
                        return listOf(Proxy(Proxy.Type.HTTP, InetSocketAddress("127.0.0.1", 9)))
                    }

                    override fun connectFailed(
                        uri: URI,
                        sa: SocketAddress,
                        ioe: java.io.IOException,
                    ) = Unit
                },
            )
            client { arrayOf(InetAddress.getByName("127.0.0.1")) }.use {
                runCatching { it.get("http://preview.test:${server.address.port}/") }
            }
            assertEquals(0, selections.get(), "the system proxy selector must not be consulted")
            assertEquals(0, hits.get(), "the loopback origin must receive no connection")
        }
}
