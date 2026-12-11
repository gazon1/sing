package com.singularity.todo.core.linkpreview

import com.sun.net.httpserver.HttpServer
import io.ktor.client.request.get
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ProxySelector
import java.net.SocketAddress
import java.net.URI
import java.util.concurrent.atomic.AtomicInteger

/**
 * The Android link-preview DNS hook and the client that carries it.
 *
 * ## What is at stake
 *
 * The JVM lane runs the CIO hook; the phone runs OkHttp, whose `Dns` is a different
 * class. Two things must be shown here and nowhere else: the policy refuses a bad
 * answer, and the production client actually uses it and does not route around it
 * through a system proxy.
 *
 * ## Why the resolver is a parameter
 *
 * A mixed answer ("one public, one loopback") cannot be asked of the real resolver,
 * so [vettedDns] takes the lookup as a function and the test supplies the answer.
 * The policy under test is the production one.
 *
 * ## Why a JUnit4 class
 *
 * `androidHostTest` runs Robolectric, a JUnit4 runner, and a test method must return
 * void: `fun x() = runTest {}` returns a `TestResult` and is never discovered.
 */
class LinkPreviewDnsHookTest {
    private var saved: ProxySelector? = null

    @Before
    fun setUp() {
        saved = ProxySelector.getDefault()
    }

    @After
    fun tearDown() {
        ProxySelector.setDefault(saved)
    }

    private fun ip(text: String) = InetAddress.getByName(text)

    @Test
    fun `a loopback answer is refused`() {
        val dns = vettedDns { arrayOf(ip("127.0.0.1")) }
        assertTrue(dns.lookup("example.test").isEmpty())
    }

    @Test
    fun `a mixed public and private answer is refused whole`() {
        // The connection may land on either address, so one bad address refuses the name.
        val dns = vettedDns { arrayOf(ip("93.184.216.34"), ip("10.0.0.1")) }
        assertTrue(dns.lookup("example.test").isEmpty())
    }

    @Test
    fun `an empty answer is refused`() {
        val dns = vettedDns { emptyArray() }
        assertTrue(dns.lookup("example.test").isEmpty())
    }

    @Test
    fun `a public answer is passed through unchanged`() {
        val public = arrayOf(ip("93.184.216.34"))
        val dns = vettedDns { public }
        assertEquals(public.toList(), dns.lookup("example.test"))
    }

    /**
     * The system proxy is not consulted.
     *
     * A [ProxySelector] that records every call stands in for a system proxy. If the
     * client used it, the selector would be asked for this request and the proxy would
     * resolve the target itself, bypassing the DNS hook. The assertions are that it is
     * never asked, and that the local origin is never reached either (the DNS hook
     * refused the loopback answer).
     */
    @Test
    fun `the client does not consult the system proxy`() {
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
                client.use { runCatching { it.get("http://preview.test:${server.address.port}/") } }
            } finally {
                server.stop(0)
            }
            assertEquals("the system proxy selector must not be consulted", 0, selections.get())
            assertEquals("the loopback origin must receive no connection", 0, hits.get())
        }
    }
}
