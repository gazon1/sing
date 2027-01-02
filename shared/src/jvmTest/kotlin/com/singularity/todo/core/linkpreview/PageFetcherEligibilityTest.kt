package com.singularity.todo.core.linkpreview

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.respondError
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Tag
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * The order in which an address is judged, and what that order costs.
 *
 * An address that cannot be previewed — a scheme nobody fetches, a host nobody named,
 * credentials nobody wants sent — must cost nothing: no DNS lookup, no request. A
 * lookup is a question asked of somebody else's name server, and an address the app was
 * never going to fetch is no reason to ask one.
 *
 * The resolver here **counts** its calls, because "no lookup happened" is the claim
 * under test and a fetcher that merely refused would answer the same way.
 */
@Tag("fast")
class PageFetcherEligibilityTest {
    /** A resolver that counts the lookups it is asked for. */
    private class CountingResolver(private val answer: (String) -> List<String>) : HostAddressResolver {
        val calls = AtomicInteger()

        override suspend fun resolve(host: String): List<String> {
            calls.incrementAndGet()
            return answer(host)
        }
    }

    private fun client(engine: MockEngine): HttpClient =
        HttpClient(engine) {
            expectSuccess = false
            followRedirects = false
        }

    private fun engine(): MockEngine = MockEngine { respondError(HttpStatusCode.OK) }

    @Test
    fun `an unsupported scheme is refused without a lookup`() =
        runTest {
            val resolver = CountingResolver { listOf("93.184.216.34") }
            val request = engine()
            val fetcher = PageFetcher(client(request), resolver)
            assertFailsWith<PreviewFetchException> {
                fetcher.fetch("ftp://example.test/a", 1024, FetchKind.Html)
            }
            assertEquals(0, resolver.calls.get(), "an unsupported scheme must cost no lookup")
            assertEquals(0, request.requestHistory.size, "an unsupported scheme must cost no request")
        }

    @Test
    fun `an address carrying credentials is refused without a lookup`() =
        runTest {
            val resolver = CountingResolver { listOf("93.184.216.34") }
            val request = engine()
            val fetcher = PageFetcher(client(request), resolver)
            assertFailsWith<PreviewFetchException> {
                fetcher.fetch("https://user:secret@example.test/", 1024, FetchKind.Html)
            }
            assertEquals(0, resolver.calls.get(), "a credentialed address must cost no lookup")
            assertEquals(0, request.requestHistory.size)
        }

    @Test
    fun `an address naming no host is refused without a lookup`() =
        runTest {
            val resolver = CountingResolver { listOf("93.184.216.34") }
            val request = engine()
            val fetcher = PageFetcher(client(request), resolver)
            assertFailsWith<PreviewFetchException> {
                fetcher.fetch("https:///no-host-here", 1024, FetchKind.Html)
            }
            assertEquals(0, resolver.calls.get(), "an address with no host must cost no lookup")
            assertEquals(0, request.requestHistory.size)
        }

    @Test
    fun `an address that is not an address at all is refused without a lookup`() =
        runTest {
            val resolver = CountingResolver { listOf("93.184.216.34") }
            val request = engine()
            val fetcher = PageFetcher(client(request), resolver)
            assertFailsWith<PreviewFetchException> {
                fetcher.fetch("example.test/no-scheme", 1024, FetchKind.Html)
            }
            assertEquals(0, resolver.calls.get(), "an unparsable address must cost no lookup")
            assertEquals(0, request.requestHistory.size)
        }

    @Test
    fun `an eligible address is looked up and fetched`() =
        runTest {
            val resolver = CountingResolver { listOf("93.184.216.34") }
            val request =
                MockEngine {
                    respond(
                        content = "<title>Hi</title>",
                        status = HttpStatusCode.OK,
                        headers = headersOf(HttpHeaders.ContentType, "text/html"),
                    )
                }
            val page = PageFetcher(client(request), resolver).fetch("https://example.test/a", 1024, FetchKind.Html)
            assertEquals(1, resolver.calls.get(), "an eligible address is looked up once")
            assertTrue(page.bytes.decodeToString().contains("Hi"))
        }

    @Test
    fun `an address that resolves to a private one is refused`() =
        runTest {
            val resolver = CountingResolver { listOf("127.0.0.1") }
            val request = engine()
            val fetcher = PageFetcher(client(request), resolver)
            assertFailsWith<PreviewFetchException> {
                fetcher.fetch("https://example.test/a", 1024, FetchKind.Html)
            }
            assertEquals(1, resolver.calls.get())
            assertEquals(0, request.requestHistory.size, "a private answer must stop the request")
        }

    @Test
    fun `an address that resolves to a mixed answer is refused`() =
        runTest {
            val resolver = CountingResolver { listOf("93.184.216.34", "10.0.0.1") }
            val request = engine()
            val fetcher = PageFetcher(client(request), resolver)
            assertFailsWith<PreviewFetchException> {
                fetcher.fetch("https://example.test/a", 1024, FetchKind.Html)
            }
            assertEquals(0, request.requestHistory.size, "a mixed answer must stop the request")
        }

    @Test
    fun `an address that resolves to nothing is refused`() =
        runTest {
            val resolver = CountingResolver { emptyList() }
            val request = engine()
            val fetcher = PageFetcher(client(request), resolver)
            assertFailsWith<PreviewFetchException> {
                fetcher.fetch("https://example.test/a", 1024, FetchKind.Html)
            }
            assertEquals(0, request.requestHistory.size, "an empty answer must stop the request")
        }

    @Test
    fun `a redirect target carrying credentials is refused before it is looked up`() =
        runTest {
            val resolver = CountingResolver { listOf("93.184.216.34") }
            val request =
                MockEngine { req ->
                    if (req.url.host == "example.test") {
                        respond(
                            content = "",
                            status = HttpStatusCode.Found,
                            headers = headersOf(HttpHeaders.Location, "https://user:secret@target.test/"),
                        )
                    } else {
                        respondError(HttpStatusCode.OK)
                    }
                }
            val fetcher = PageFetcher(client(request), resolver)
            assertFailsWith<PreviewFetchException> {
                fetcher.fetch("https://example.test/a", 1024, FetchKind.Html)
            }
            assertEquals(
                1,
                resolver.calls.get(),
                "only the first hop is looked up — the credentialed target is refused before it is",
            )
            assertEquals(
                0,
                request.requestHistory.count { it.url.host == "target.test" },
                "the credentialed target must not be requested at all",
            )
        }

    @Test
    fun `a redirect target is looked up on its own terms`() =
        runTest {
            val resolver = CountingResolver { listOf("93.184.216.34") }
            val request =
                MockEngine { req ->
                    if (req.url.host == "example.test") {
                        respond(
                            content = "",
                            status = HttpStatusCode.Found,
                            headers = headersOf(HttpHeaders.Location, "https://target.test/b"),
                        )
                    } else {
                        respond(
                            content = "<title>B</title>",
                            status = HttpStatusCode.OK,
                            headers = headersOf(HttpHeaders.ContentType, "text/html"),
                        )
                    }
                }
            val page = PageFetcher(client(request), resolver).fetch("https://example.test/a", 1024, FetchKind.Html)
            assertEquals(2, resolver.calls.get(), "every hop is looked up on its own terms")
            assertEquals("https://target.test/b", page.finalUrl)
        }
}
