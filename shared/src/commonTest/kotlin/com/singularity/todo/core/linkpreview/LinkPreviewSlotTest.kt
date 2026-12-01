package com.singularity.todo.core.linkpreview

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The shared slot: what it shows, what it drops, and what it leaves running.
 *
 * The repository is a fake, so a test can say what was shown and what the network
 * would have been asked for — the second is the part the guard is about.
 */
@Tag("fast")
class LinkPreviewSlotTest {
    /** Records refreshes and hides, and answers `observe` from what the test stored. */
    private class FakePreviews : LinkPreviewRepository {
        val refreshed = mutableListOf<String>()
        val hidden = mutableListOf<String>()

        /** What every address shows when nothing else is stored for it. */
        var stored: LinkPreviewState = LinkPreviewState.Loading

        /** Answers per address, so a test can say what the *new* address shows. */
        val byUrl = mutableMapOf<String, LinkPreviewState>()

        /** What [refresh] answers, when it differs from [stored]. */
        var refreshResult: LinkPreviewState? = null

        /** Run when [refresh] is called, so a test can change the address mid-flight. */
        var onRefresh: suspend () -> Unit = {}

        override fun observe(url: String?): Flow<LinkPreviewState> =
            when {
                url == null -> flowOf(LinkPreviewState.None)
                else -> flowOf(byUrl[url] ?: stored)
            }

        override suspend fun refresh(url: String): LinkPreviewState {
            refreshed += url
            val answer = refreshResult ?: stored
            onRefresh()
            return answer
        }

        override suspend fun hide(url: String) {
            hidden += url
        }
    }

    private fun preview(url: String) =
        LinkPreview(
            url = url,
            siteName = "Example",
            title = "A page",
            description = null,
            imageUrl = null,
            fetchedAt = 0L,
        )

    @Test
    fun `the observed state is what the repository holds for the address`() =
        runTest {
            val previews = FakePreviews()
            val ready = LinkPreviewState.Ready(preview("https://example.com/a"))
            previews.byUrl["https://example.com/a"] = ready
            val slot =
                LinkPreviewSlot(previews, backgroundScope, flowOf("https://example.com/a")) { "https://example.com/a" }
            runCurrent()
            assertEquals(ready, slot.state.value)
        }

    @Test
    fun `no address shows no card`() =
        runTest {
            val previews = FakePreviews()
            previews.stored = LinkPreviewState.Ready(preview("https://example.com/a"))
            val slot = LinkPreviewSlot(previews, backgroundScope, flowOf(null)) { null }
            runCurrent()
            assertEquals(LinkPreviewState.None, slot.state.value)
        }

    @Test
    fun `another address replaces the one that was shown`() =
        runTest {
            val previews = FakePreviews()
            val urls = MutableStateFlow<String?>("https://example.com/a")
            previews.byUrl["https://example.com/a"] = LinkPreviewState.Ready(preview("https://example.com/a"))
            previews.byUrl["https://example.com/b"] = LinkPreviewState.Ready(preview("https://example.com/b"))
            val slot = LinkPreviewSlot(previews, backgroundScope, urls) { urls.value }
            runCurrent()
            assertEquals(LinkPreviewState.Ready(preview("https://example.com/a")), slot.state.value)

            urls.value = "https://example.com/b"
            runCurrent()
            assertEquals(LinkPreviewState.Ready(preview("https://example.com/b")), slot.state.value)
        }

    @Test
    fun `a late answer for an address that is no longer observed is dropped`() =
        runTest {
            // The address changes while the fetch is in flight. The card describes the
            // address being observed, so the late answer for the old one must not
            // replace what the collector is showing.
            val previews = FakePreviews()
            val urls = MutableStateFlow<String?>("https://example.com/a")
            previews.byUrl["https://example.com/a"] = LinkPreviewState.Ready(preview("https://example.com/a"))
            previews.byUrl["https://example.com/b"] = LinkPreviewState.None
            val slot = LinkPreviewSlot(previews, backgroundScope, urls) { urls.value }
            runCurrent()

            val gate = CompletableDeferred<Unit>()
            previews.refreshResult = LinkPreviewState.Ready(preview("https://example.com/a"))
            previews.onRefresh = { gate.await() }
            slot.refresh("https://example.com/a")
            runCurrent()

            urls.value = "https://example.com/b"
            runCurrent()
            assertEquals(LinkPreviewState.None, slot.state.value)

            gate.complete(Unit)
            runCurrent()

            assertEquals(
                LinkPreviewState.None,
                slot.state.value,
                "a card for an address that is no longer observed must not be shown",
            )
        }

    @Test
    fun `a late answer for an address the source already dropped is not shown`() =
        runTest {
            // The source names another address while the fetch is in flight, and the
            // collector has not seen that yet. The guard must ask the source what it
            // names now — not what the collector saw last.
            val previews = FakePreviews()
            previews.stored = LinkPreviewState.Loading
            val observed = MutableSharedFlow<String?>()
            val current = MutableStateFlow<String?>("https://example.com/a")
            val slot = LinkPreviewSlot(previews, backgroundScope, observed) { current.value }
            runCurrent()
            observed.emit("https://example.com/a")
            runCurrent()
            assertEquals(LinkPreviewState.Loading, slot.state.value)

            val gate = CompletableDeferred<Unit>()
            previews.refreshResult = LinkPreviewState.Ready(preview("https://example.com/a"))
            previews.onRefresh = { gate.await() }
            slot.refresh("https://example.com/a")
            runCurrent()

            // The source moves on; the collector is not told about it yet.
            current.value = "https://example.com/b"
            gate.complete(Unit)
            runCurrent()

            assertEquals(
                LinkPreviewState.Loading,
                slot.state.value,
                "a card for an address the source no longer names must not be shown",
            )
        }

    @Test
    fun `hiding dismisses the address the card is showing`() =
        runTest {
            val previews = FakePreviews()
            val ready = LinkPreviewState.Ready(preview("https://example.com/a"))
            previews.byUrl["https://example.com/a"] = ready
            val slot =
                LinkPreviewSlot(previews, backgroundScope, flowOf("https://example.com/a")) { "https://example.com/a" }
            runCurrent()
            slot.hide()
            runCurrent()
            assertEquals(listOf("https://example.com/a"), previews.hidden)
        }

    @Test
    fun `hiding while the card is only loading does nothing`() =
        runTest {
            val previews = FakePreviews()
            val slot =
                LinkPreviewSlot(previews, backgroundScope, flowOf("https://example.com/a")) { "https://example.com/a" }
            runCurrent()
            // There is no card to dismiss yet — the state is Loading — and a dismissal
            // of a card nobody can see is not a decision the user made.
            slot.hide()
            runCurrent()
            assertTrue(previews.hidden.isEmpty())
        }

    @Test
    fun `the owner's scope ends the collection`() =
        runTest {
            val previews = FakePreviews()
            val owner = CoroutineScope(StandardTestDispatcher(testScheduler) + Job())
            val urls = MutableStateFlow<String?>("https://example.com/a")
            previews.byUrl["https://example.com/a"] = LinkPreviewState.Ready(preview("https://example.com/a"))
            val slot = LinkPreviewSlot(previews, owner, urls) { urls.value }
            runCurrent()
            assertEquals(LinkPreviewState.Ready(preview("https://example.com/a")), slot.state.value)

            owner.cancel()
            urls.value = "https://example.com/b"
            previews.byUrl["https://example.com/b"] = LinkPreviewState.Ready(preview("https://example.com/b"))
            runCurrent()

            assertEquals(
                LinkPreviewState.Ready(preview("https://example.com/a")),
                slot.state.value,
                "a closed owner leaves no collection running",
            )
        }

    @Test
    fun `a fetch in flight is cancelled with the owner`() =
        runTest {
            val previews = FakePreviews()
            val owner = CoroutineScope(StandardTestDispatcher(testScheduler) + Job())
            val gate = CompletableDeferred<Unit>()
            previews.onRefresh = { gate.await() }
            val slot = LinkPreviewSlot(previews, owner, flowOf("https://example.com/a")) { "https://example.com/a" }
            runCurrent()

            slot.refresh("https://example.com/a")
            runCurrent()

            owner.cancel()
            gate.complete(Unit)
            runCurrent()

            assertEquals(
                LinkPreviewState.Loading,
                slot.state.value,
                "a cancelled owner leaves no fetch running",
            )
        }
}
