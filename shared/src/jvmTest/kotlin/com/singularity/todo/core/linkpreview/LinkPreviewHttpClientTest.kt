package com.singularity.todo.core.linkpreview

import com.sun.net.httpserver.HttpServer
import io.ktor.client.request.get
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.parallel.Execution
import org.junit.jupiter.api.parallel.ExecutionMode
import org.junit.jupiter.api.parallel.Isolated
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
 *
 * ## Why the class is isolated
 *
 * The system proxy is a process-global: `ProxySelector.getDefault()` is what every
 * client in the JVM asks, and the CIO engine asks it for **every** request it makes
 * (`lookupGlobalProxy`). The suite runs the classes at the same time, so a test that
 * replaces the default selector without saying so counts the consultations of every
 * other client in the JVM — the test failed at random, with a count that had nothing
 * to do with the client under test.
 *
 * So the class owns the global while it runs ([Isolated]), its methods do not overlap
 * ([ExecutionMode.SAME_THREAD]), and the selector it installs answers the way the real
 * one would for every request but the one under test — a test that broke the other
 * clients would be a test that broke the suite.
 */
@Tag("slow")
@Tag("slow:platform")
@Isolated
@Execution(ExecutionMode.SAME_THREAD)
class LinkPreviewHttpClientTest {
    private lateinit var server: HttpServer
    private val hits = AtomicInteger()

    @BeforeEach
    fun setUp() {
        server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange ->
            hits.incrementAndGet()
            exchange.sendResponseHeaders(200, -1)
            exchange.close()
        }
        server.start()
    }

    @AfterEach
    fun tearDown() {
        server.stop(0)
    }

    private fun client(resolve: (String) -> Array<InetAddress>) = createLinkPreviewHttpClient(resolve)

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
     * A [ProxySelector] that watches the request stands in for a system proxy. If the
     * client used it, the selector would be asked for this request and the proxy would
     * resolve the target itself, bypassing the DNS hook. The assertion is that it is
     * never asked, and that the local origin is never reached either.
     */
    @Test
    fun `the client does not consult the system proxy`() =
        runTest {
            val selections = AtomicInteger()
            withWatchedProxy(selections) {
                client { arrayOf(InetAddress.getByName("127.0.0.1")) }.use {
                    runCatching { it.get("http://preview.test:${server.address.port}/") }
                }
            }
            assertEquals(0, selections.get(), "the system proxy selector must not be consulted")
            assertEquals(0, hits.get(), "the loopback origin must receive no connection")
        }

    /**
     * The traffic of another client is not this client's consultation.
     *
     * Every client in the JVM asks the system proxy about its own request — the CIO
     * engine does it for each request — and the suite runs them at the same time. A
     * counter that counted those consultations would report a violation of the proxy
     * policy for a request that never went near the proxy, and the test would fail at
     * random, for a reason that has nothing to do with the client under test.
     *
     * So the counter counts the consultations about the request under test, and the
     * selector answers the other requests the way the real one would.
     */
    @Test
    fun `the traffic of another client is not this client's consultation`() =
        runTest {
            val selections = AtomicInteger()
            withWatchedProxy(selections) {
                // Another client in the same JVM asks the system proxy about its own
                // request, the way the CIO engine does for every request it makes.
                val other = Thread { ProxySelector.getDefault().select(URI("http://another-client.test/")) }
                other.start()
                other.join()
            }
            assertEquals(
                0,
                selections.get(),
                "another client's consultation of the system proxy is not this client's " +
                    "consultation, and the counter must not confuse the two",
            )
        }

    /**
     * The body, with the system proxy standing in for a watcher.
     *
     * The selector is installed for the body alone and put back afterwards, whatever
     * the body does: the default selector belongs to the JVM, not to this test.
     */
    private suspend fun <T> withWatchedProxy(
        selections: AtomicInteger,
        body: suspend () -> T,
    ): T {
        val original = ProxySelector.getDefault()
        ProxySelector.setDefault(WatchedProxySelector(original) { selections.incrementAndGet() })
        return try {
            body()
        } finally {
            ProxySelector.setDefault(original)
        }
    }
}

/**
 * The system proxy, watched.
 *
 * It stands in for the system proxy: a request that went through it would be answered
 * with a proxy it cannot reach, so the request would show. Every *other* request is
 * answered the way the real selector would answer it — the JVM's other clients ask the
 * default selector too, and a test that broke them would be a test that broke the
 * suite.
 *
 * Only the consultations about the request under test are counted. The claim is about
 * that request, not about the traffic of the whole JVM.
 */
private class WatchedProxySelector(private val delegate: ProxySelector?, private val onWatched: () -> Unit) :
    ProxySelector() {
    override fun select(uri: URI): List<Proxy> {
        if (uri.host == WATCHED_HOST) {
            onWatched()
            return listOf(Proxy(Proxy.Type.HTTP, InetSocketAddress("127.0.0.1", 9)))
        }
        return delegate?.select(uri) ?: listOf(Proxy.NO_PROXY)
    }

    override fun connectFailed(
        uri: URI,
        sa: SocketAddress,
        ioe: java.io.IOException,
    ) {
        delegate?.connectFailed(uri, sa, ioe)
    }

    companion object {
        /** The host of the request under test — the one the policy is about. */
        const val WATCHED_HOST = "preview.test"
    }
}
