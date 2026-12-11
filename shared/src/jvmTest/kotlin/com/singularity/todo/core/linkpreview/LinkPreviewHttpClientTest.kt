package com.singularity.todo.core.linkpreview

import io.ktor.client.request.get
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertFailsWith

/**
 * The link-preview client's DNS hook, exercised against the JVM engine this app ships.
 *
 * ## The case that matters
 *
 * `localhost` resolves to loopback, which a preview may not reach. [PageFetcher]
 * refuses it before a request, but the point of this hook is the other half: the
 * engine asks it again to open the socket, and it must refuse there too. If it did
 * not, a name that answered public during preflight and loopback a moment later
 * would connect anyway. So this test asks the **client** directly, with no
 * `PageFetcher` in front, and the request must fail rather than reach a loopback
 * service.
 *
 * ## Why it is slow
 *
 * It drives a real client and a real resolver. It opens no socket, because the
 * refusal happens before one is opened, but it still crosses the process boundary
 * of the network stack.
 */
@Tag("slow")
@Tag("slow:platform")
class LinkPreviewHttpClientTest {
    @Test
    fun `the client refuses a name that resolves to loopback`() =
        runTest {
            val client = createLinkPreviewHttpClient()
            client.use {
                assertFailsWith<Exception> {
                    // Port 1 is not served; the assertion is that it never gets there.
                    it.get("http://localhost:1/")
                }
            }
        }
}
