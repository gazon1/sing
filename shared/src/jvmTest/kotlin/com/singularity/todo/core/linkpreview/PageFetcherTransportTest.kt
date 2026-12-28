package com.singularity.todo.core.linkpreview

import com.singularity.todo.core.network.installSharedTimeouts
import com.sun.net.httpserver.HttpServer
import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Tag
import java.io.ByteArrayOutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.GZIPOutputStream
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * The size limit, on the transport the app actually uses.
 *
 * The limit is a limit on **the bytes the parser is handed**, not on the bytes that
 * travel: a server may answer compressed, and the compression is undone somewhere
 * between the socket and the parser. A test that answers with plain bytes proves
 * nothing about that — the case worth proving is a body that is small on the wire
 * and large once it is decoded, which is exactly what a compressed response is.
 *
 * So this test drives a real server over a real socket, with a real OkHttp engine —
 * the engine both shipped targets use — and the decompression happens where it
 * happens in production.
 *
 * ## Why the client here is not the production client
 *
 * The production client refuses a loopback address: its DNS hook asks
 * [PublicAddresses] about every answer, and a loopback answer is not a public one.
 * That is the SSRF policy doing its job, and this server — bound to 127.0.0.1 —
 * cannot be reached through it. Loosening the production client to reach a test
 * server would be a production bypass, so it is not done.
 *
 * What the client below is, then, is the **production configuration** — the same
 * engine, the same refusal of the system proxy, the same timeouts, the same
 * "redirects are off" rule — with the one rule that keeps it away from this server
 * left out. Everything the case is about (the decompression, the byte count, the
 * limit) is the same code in both. And the last test in this class pins the point
 * that matters: the **production** client still refuses this address, so nothing
 * here is a way into the app's own network.
 *
 * @Tag slow: it binds sockets and drives a real client. Loopback only.
 */
@Tag("slow")
@Tag("slow:platform")
class PageFetcherTransportTest {
    private lateinit var server: HttpServer
    private val hits = AtomicInteger()

    /** The bytes a preview reads at most. */
    private val maxBytes = 1024

    @BeforeEach
    fun setUp() {
        server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/compressed") { exchange ->
            hits.incrementAndGet()
            val compressed = gzip(LARGE_BODY.toByteArray())
            exchange.responseHeaders.set("Content-Type", "text/html; charset=utf-8")
            exchange.responseHeaders.set("Content-Encoding", "gzip")
            exchange.sendResponseHeaders(200, compressed.size.toLong())
            exchange.responseBody.use { it.write(compressed) }
        }
        server.createContext("/exact") { exchange ->
            hits.incrementAndGet()
            val body = bodyOf(maxBytes)
            val compressed = gzip(body)
            exchange.responseHeaders.set("Content-Type", "text/html; charset=utf-8")
            exchange.responseHeaders.set("Content-Encoding", "gzip")
            exchange.sendResponseHeaders(200, compressed.size.toLong())
            exchange.responseBody.use { it.write(compressed) }
        }
        server.createContext("/over") { exchange ->
            hits.incrementAndGet()
            val body = bodyOf(maxBytes + 1)
            val compressed = gzip(body)
            exchange.responseHeaders.set("Content-Type", "text/html; charset=utf-8")
            exchange.responseHeaders.set("Content-Encoding", "gzip")
            exchange.sendResponseHeaders(200, compressed.size.toLong())
            exchange.responseBody.use { it.write(compressed) }
        }
        server.createContext("/small") { exchange ->
            hits.incrementAndGet()
            val body = "<title>Small</title>".toByteArray()
            exchange.responseHeaders.set("Content-Type", "text/html; charset=utf-8")
            exchange.sendResponseHeaders(200, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
        server.start()
    }

    @AfterEach
    fun tearDown() {
        server.stop(0)
    }

    /**
     * The production transport, without the rule that keeps it away from this server.
     *
     * See the class comment: this is the production configuration, and the DNS hook
     * — the one rule that refuses a loopback answer — is what is left out.
     */
    private fun transport(): HttpClient =
        HttpClient(OkHttp) {
            expectSuccess = false
            followRedirects = false
            installSharedTimeouts()
            engine {
                config {
                    proxy(Proxy.NO_PROXY)
                }
            }
        }

    /**
     * The preflight's answer for any host.
     *
     * The name `localhost` resolves to the loopback address for the transport,
     * and this is the address the *preflight* is told about it: a public one. That
     * is the shape of the DNS rebinding case, and it is what lets the request go
     * out at all — the production client is the thing that refuses it, and the last
     * test in this class shows that it does.
     */
    private val publicResolver =
        object : HostAddressResolver {
            override suspend fun resolve(host: String): List<String> = listOf("93.184.216.34")
        }

    private fun address(path: String): String = "http://localhost:${server.address.port}$path"

    @Test
    fun `a compressed body that decodes past the limit is refused`() =
        runTest {
            val compressed = gzip(LARGE_BODY.toByteArray())
            assertTrue(
                compressed.size < maxBytes,
                "the premise of this case: the body is small on the wire",
            )
            assertTrue(
                LARGE_BODY.length > maxBytes,
                "and large once it is decoded",
            )
            transport().use { http ->
                val failure =
                    assertFailsWith<PreviewFetchException> {
                        PageFetcher(http, publicResolver).fetch(address("/compressed"), maxBytes, FetchKind.Html)
                    }
                assertTrue(
                    failure.message.orEmpty().contains("larger than"),
                    "the refusal must be the size limit, not the transport: ${failure.message}",
                )
            }
            assertEquals(1, hits.get(), "the request went out and was refused on its size")
        }

    @Test
    fun `a body that decodes within the limit is read`() =
        runTest {
            transport().use { http ->
                val page =
                    PageFetcher(http, publicResolver).fetch(address("/small"), maxBytes, FetchKind.Html)
                assertTrue(page.bytes.decodeToString().contains("Small"))
            }
        }

    /**
     * The boundary itself, on the transport the app uses.
     *
     * A limit that is off by one is a limit that is not the limit: a body of
     * exactly the allowed size must be read, and a body of one byte more must be
     * refused. The bodies here are compressed, so what is measured is the decoded
     * form — the bytes the parser is handed, which is what the limit is about.
     */
    @Test
    fun `a body that decodes to exactly the limit is read`() =
        runTest {
            transport().use { http ->
                val page =
                    PageFetcher(http, publicResolver).fetch(address("/exact"), maxBytes, FetchKind.Html)

                assertEquals(maxBytes, page.bytes.size, "the body that is exactly at the limit is read whole")
            }
        }

    @Test
    fun `a body that decodes to one byte over the limit is refused`() =
        runTest {
            transport().use { http ->
                val failure =
                    assertFailsWith<PreviewFetchException> {
                        PageFetcher(http, publicResolver).fetch(address("/over"), maxBytes, FetchKind.Html)
                    }
                assertTrue(
                    failure.message.orEmpty().contains("larger than"),
                    "the refusal must be the size limit, not the transport: ${failure.message}",
                )
            }
        }

    /**
     * The production client still refuses this address.
     *
     * The case above reaches a loopback server through a client of the test's own
     * making. This is the other half of the claim: the client the app ships does
     * not, and cannot, reach it — the DNS hook asks [PublicAddresses] about every
     * answer, and a loopback answer is not a public one.
     */
    @Test
    fun `the production client refuses the loopback server`() =
        runTest {
            createLinkPreviewHttpClient { arrayOf(InetAddress.getByName("127.0.0.1")) }.use { http ->
                assertFailsWith<Exception> {
                    PageFetcher(http, publicResolver).fetch(address("/small"), maxBytes, FetchKind.Html)
                }
            }
            assertEquals(0, hits.get(), "the loopback server must receive no connection")
        }

    private companion object {
        /**
         * A body that is small once compressed and large once decoded.
         *
         * The same paragraph many times over: compression eats the repetition, so
         * the wire form is a fraction of the decoded form.
         */
        val LARGE_BODY = "<p>a preview paragraph</p>".repeat(200)

        /** A body of exactly [size] bytes, so the boundary can be asked about. */
        fun bodyOf(size: Int): ByteArray = ByteArray(size) { 'a'.code.toByte() }

        /** The compressed form of [bytes]. */
        fun gzip(bytes: ByteArray): ByteArray {
            val out = ByteArrayOutputStream()
            GZIPOutputStream(out).use { it.write(bytes) }
            return out.toByteArray()
        }
    }
}
