package com.singularity.todo.feature.tasks.presentation.viewmodel.slot

import com.singularity.todo.core.linkpreview.LinkPreview
import com.singularity.todo.core.linkpreview.LinkPreviewRepository
import com.singularity.todo.core.linkpreview.LinkPreviewState
import com.singularity.todo.core.linkpreview.PreviewUrls
import com.singularity.todo.feature.tasks.domain.state.TaskDetailIntent
import com.singularity.todo.feature.tasks.presentation.viewmodel.TaskDetailDraftState
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@Tag("fast")
class TaskLinkPreviewSlotTest {
    private class FakePreviews : LinkPreviewRepository {
        val refreshed = mutableListOf<String>()
        val hidden = mutableListOf<String>()
        val used = mutableListOf<String>()
        val holds = mutableMapOf<String, CompletableDeferred<Unit>>()
        private val states = mutableMapOf<String, MutableStateFlow<LinkPreviewState>>()

        private fun state(url: String) =
            states.getOrPut(PreviewUrls.keyOf(url)) { MutableStateFlow(LinkPreviewState.Loading) }

        override fun observe(url: String?) = url?.let(::state) ?: flowOf(LinkPreviewState.None)

        override suspend fun refresh(url: String): LinkPreviewState {
            refreshed += url
            holds[url]?.await()
            return LinkPreviewState
                .Ready(
                    LinkPreview(url, "Example", "Page $url", null, null, 0L),
                ).also { state(url).value = it }
        }

        override suspend fun hide(url: String) {
            hidden += url
            state(url).value = LinkPreviewState.Hidden
        }

        override suspend fun markUsed(url: String) {
            used += url
        }
    }

    private fun draft(
        title: String,
        description: String = "",
    ) = TaskDetailDraftState().apply { seed(title, description) }

    @Test
    fun `title links precede description anchors and the first three distinct urls start in parallel`() =
        runTest {
            val first = "https://example.com/first"
            val second = "https://example.com/second"
            val third = "https://example.com/third?a=1&b=2"
            val previews = FakePreviews()
            for (url in listOf(first, second, third)) previews.holds[url] = CompletableDeferred()
            val draft =
                draft(
                    "task://abc https:///broken $first $second $second#same",
                    """
                    <p><a href="https://EXAMPLE.com:443/first#duplicate">Duplicate</a>
                    <a href="https://example.com/third?a=1&amp;b=2">Third</a>
                    <a href="https://example.com/fourth">Beyond the cap</a></p>
                    """.trimIndent(),
                )
            val slot = TaskLinkPreviewSlot(previews, testSlotScope(backgroundScope), draft.state)
            runCurrent()
            assertEquals(listOf(first, second, third), previews.refreshed)
            assertEquals(List(3) { LinkPreviewState.Loading }, slot.state.value.map { it.state })

            // Completion order must not reorder cards or postpone the earlier slots.
            previews.holds.getValue(third).complete(Unit)
            runCurrent()
            assertEquals(listOf(first, second, third), slot.state.value.map { it.key })
            assertTrue(
                slot.state.value
                    .last()
                    .state is LinkPreviewState.Ready,
            )
            assertEquals(
                LinkPreviewState.Loading,
                slot.state.value
                    .first()
                    .state,
            )
        }

    @Test
    fun `description only reads absolute anchors including recoverable markup`() =
        runTest {
            val previews = FakePreviews()
            val draft =
                draft(
                    "Buy milk",
                    """
                    <p>https://example.com/plain <a href="/relative">Relative</a>
                    <a href="task://1">Task</a><a href="note://2">Note</a><a href="mailto:a@b.test">Email</a>
                    <a href="https://">Empty host</a><a href=https://example.com/a>A
                    <a href=https://example.com/b>B
                    """.trimIndent(),
                )
            val slot = TaskLinkPreviewSlot(previews, testSlotScope(backgroundScope), draft.state)
            runCurrent()
            assertEquals(listOf("https://example.com/a", "https://example.com/b"), previews.refreshed)
            assertTrue(slot.state.value.all { it.state is LinkPreviewState.Ready })

            draft.setDescription("")
            runCurrent()
            assertTrue(slot.state.value.isEmpty())
        }

    @Test
    fun `a task whose fields have no eligible address stays empty`() =
        runTest {
            val previews = FakePreviews()
            val draft = draft("See task://abc", "<p>Buy milk</p>")
            val slot = TaskLinkPreviewSlot(previews, testSlotScope(backgroundScope), draft.state)
            runCurrent()
            assertTrue(previews.refreshed.isEmpty())
            assertTrue(slot.state.value.isEmpty())
        }

    @Test
    fun `describing a link again keeps its slot when the title changes`() =
        runTest {
            val existing = "https://example.com/a"
            val added = "https://example.com/b"
            val previews = FakePreviews()
            val draft = draft("Buy milk", """<a href="$existing">Read</a>""")
            val slot = TaskLinkPreviewSlot(previews, testSlotScope(backgroundScope), draft.state)
            runCurrent()

            draft.setTitle("Read $added then $existing")
            runCurrent()
            assertEquals(listOf(added, existing), slot.state.value.map { it.key })
            assertEquals(listOf(existing, added), previews.refreshed)

            draft.setDescription("""<p>Reworded <a href="$existing#anchor">description</a></p>""")
            runCurrent()
            assertEquals(listOf(existing, added), previews.refreshed)

            val selected = "https://EXAMPLE.com:443/a#top"
            draft.setTitle("Read $selected then $added")
            runCurrent()
            assertEquals(listOf(existing, added), slot.state.value.map { it.key })
            assertEquals(listOf(existing, added), previews.refreshed)
            assertEquals(
                selected,
                (
                    slot.state.value
                        .first()
                        .state as LinkPreviewState.Ready
                ).preview.url,
            )
        }

    @Test
    fun `a late result cannot replace a readded link even when the keys match`() =
        runTest {
            val original = "https://example.com/a"
            val other = "https://example.com/b"
            val readded = "$original#restored"
            val oldGate = CompletableDeferred<Unit>()
            val restoredGate = CompletableDeferred<Unit>()
            val requests = mutableListOf<String>()
            var oldReturned = false
            val previews =
                object : LinkPreviewRepository {
                    override fun observe(url: String?) = flowOf(LinkPreviewState.Loading)

                    override suspend fun refresh(url: String): LinkPreviewState.Ready {
                        requests += url
                        val title =
                            when (url) {
                                original -> {
                                    withContext(NonCancellable) { oldGate.await() }
                                    oldReturned = true
                                    "Old page"
                                }

                                readded -> {
                                    restoredGate.await()
                                    "Restored page"
                                }

                                else -> {
                                    "Other page"
                                }
                            }
                        return LinkPreviewState.Ready(LinkPreview(url, null, title, null, null, 0L))
                    }

                    override suspend fun hide(url: String) = Unit

                    override suspend fun markUsed(url: String) = Unit
                }
            val draft = draft(original)
            val slot = TaskLinkPreviewSlot(previews, testSlotScope(backgroundScope), draft.state)
            runCurrent()
            try {
                draft.setTitle(other)
                runCurrent()
                assertEquals(listOf(other), slot.state.value.map { it.key })

                draft.setTitle(readded)
                runCurrent()
                assertEquals(listOf(original, other, readded), requests)
                restoredGate.complete(Unit)
                runCurrent()
                val restored = slot.state.value.single()
                assertEquals(original, restored.key)
                assertEquals("Restored page", (restored.state as LinkPreviewState.Ready).preview.title)

                oldGate.complete(Unit)
                runCurrent()
                assertTrue(oldReturned)
                assertEquals(restored, slot.state.value.single())
            } finally {
                oldGate.complete(Unit)
            }
        }

    @Test
    fun `dismissing one ready card leaves the other visible`() =
        runTest {
            val first = "https://example.com/a"
            val second = "https://example.com/b"
            val previews = FakePreviews()
            val draft = draft("Read $first and $second")
            val slot = TaskLinkPreviewSlot(previews, testSlotScope(backgroundScope), draft.state)
            runCurrent()
            slot.onIntent(TaskDetailIntent.Domain.HideLinkPreview(second))
            runCurrent()
            assertEquals(listOf(second), previews.hidden)
            assertTrue(
                slot.state.value
                    .first()
                    .state is LinkPreviewState.Ready,
            )
            assertEquals(
                LinkPreviewState.Hidden,
                slot.state.value
                    .last()
                    .state,
            )
        }

    @Test
    fun `description edits and closing task detail discard pending work`() =
        runTest {
            val first = "https://example.com/a"
            val next = "https://example.com/b"
            val previews = FakePreviews()
            val firstGate = CompletableDeferred<Unit>().also { previews.holds[first] = it }
            val nextGate = CompletableDeferred<Unit>().also { previews.holds[next] = it }
            val draft = draft("Read", """<a href="$first">First</a>""")
            val owner = testSlotScope(backgroundScope)
            val slot = TaskLinkPreviewSlot(previews, owner, draft.state)
            runCurrent()

            draft.setDescription("""<a href="$next">Next</a>""")
            firstGate.complete(Unit)
            runCurrent()
            assertEquals(listOf(next), slot.state.value.map { it.key })
            assertEquals(
                LinkPreviewState.Loading,
                slot.state.value
                    .single()
                    .state,
            )

            owner.cancel()
            nextGate.complete(Unit)
            runCurrent()
            assertEquals(
                LinkPreviewState.Loading,
                slot.state.value
                    .single()
                    .state,
            )
        }
}
