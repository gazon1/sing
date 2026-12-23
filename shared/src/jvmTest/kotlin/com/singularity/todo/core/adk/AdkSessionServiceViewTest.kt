package com.singularity.todo.core.adk

import com.google.adk.kt.events.Event
import com.google.adk.kt.events.EventActions
import com.google.adk.kt.sessions.GetSessionConfig
import com.google.adk.kt.sessions.SessionKey
import com.google.adk.kt.sessions.State
import com.google.adk.kt.types.Content
import com.google.adk.kt.types.Part
import com.google.adk.kt.types.Role
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotSame
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Instant

/**
 * The narrow view of a session: what a run is allowed to see, and what the memory keeps.
 *
 * ADK can hand a run a session that holds fewer events than the memory does - the last few, or
 * only the ones after a moment in time. Such a session is a **view**, and the two rules that make
 * it safe are these: the view never changes the memory, and the memory never loses what the view
 * saw. Everything here is a check of one of those two rules.
 */
@Tag("fast")
class AdkSessionServiceViewTest {
    private val key = SessionKey(AdkNames.APP, AdkNames.USER, "chat")

    @Test
    fun `a session without a config is the memory itself`() =
        runTest {
            val service = AdkSessionService()
            val memory = service.createSession(key)
            service.appendEvent(memory, event("one", 1_000))
            service.appendEvent(memory, event("two", 2_000))

            val loaded = service.getSession(key, null)

            assertSame(memory, loaded, "without a config the run gets the memory, as it always did")
            assertEquals(listOf("one", "two"), loaded?.events?.map { it.contentText() })
        }

    @Test
    fun `a recent count shows the last events and keeps the rest in the memory`() =
        runTest {
            val service = AdkSessionService()
            val memory = service.createSession(key)
            listOf("one", "two", "three", "four").forEachIndexed { index, text ->
                service.appendEvent(memory, event(text, 1_000L * (index + 1)))
            }

            val view = service.getSession(key, GetSessionConfig(numRecentEvents = 2))!!

            assertEquals(listOf("three", "four"), view.events.map { it.contentText() })
            assertEquals(
                listOf("one", "two", "three", "four"),
                memory.events.map { it.contentText() },
                "the memory keeps everything the view did not show",
            )
        }

    @Test
    fun `a timestamp shows the events at or after it`() =
        runTest {
            val service = AdkSessionService()
            val memory = service.createSession(key)
            listOf("one", "two", "three").forEachIndexed { index, text ->
                service.appendEvent(memory, event(text, 1_000L * (index + 1)))
            }

            val view =
                service.getSession(
                    key,
                    GetSessionConfig(afterTimestamp = Instant.fromEpochMilliseconds(2_000)),
                )!!

            assertEquals(listOf("two", "three"), view.events.map { it.contentText() })
        }

    @Test
    fun `the filters compose in ADK's order the recent ones first`() =
        runTest {
            val service = AdkSessionService()
            val memory = service.createSession(key)
            listOf("one", "two", "three", "four").forEachIndexed { index, text ->
                service.appendEvent(memory, event(text, 1_000L * (index + 1)))
            }

            val view =
                service.getSession(
                    key,
                    GetSessionConfig(
                        numRecentEvents = 2,
                        afterTimestamp = Instant.fromEpochMilliseconds(4_000),
                    ),
                )!!

            assertEquals(
                listOf("four"),
                view.events.map { it.contentText() },
                "the last two are taken first, and the timestamp then cuts into them",
            )
        }

    @Test
    fun `a count of zero shows nothing and takes nothing away`() =
        runTest {
            val service = AdkSessionService()
            val memory = service.createSession(key)
            service.appendEvent(memory, event("one", 1_000))

            val view = service.getSession(key, GetSessionConfig(numRecentEvents = 0))!!

            assertEquals(emptyList(), view.events.toList())
            assertEquals(listOf("one"), memory.events.map { it.contentText() })
        }

    @Test
    fun `a negative count is refused by ADK itself`() {
        assertFailsWith<IllegalArgumentException> { GetSessionConfig(numRecentEvents = -1) }
    }

    @Test
    fun `the view has a state of its own`() =
        runTest {
            val service = AdkSessionService()
            val memory = service.createSession(key)
            memory.state["shared"] = "from the memory"

            val view = service.getSession(key, GetSessionConfig(numRecentEvents = 1))!!
            view.state["shared"] = "from the view"
            view.state["only here"] = "yes"

            assertNotSame(memory.state, view.state)
            assertEquals("from the memory", memory.state["shared"])
            assertNull(memory.state["only here"])
            assertEquals("from the view", view.state["shared"])
        }

    @Test
    fun `the view shares the events of the memory and changes none of them`() =
        runTest {
            val service = AdkSessionService()
            val memory = service.createSession(key)
            val stored = event("one", 1_000)
            service.appendEvent(memory, stored)

            val view = service.getSession(key, GetSessionConfig(numRecentEvents = 1))!!

            assertSame(
                stored,
                view.events.single(),
                "an event of history is history, and history does not change",
            )
            assertEquals("one", stored.contentText())
        }

    @Test
    fun `an event written to the view is written to the memory once`() =
        runTest {
            val service = AdkSessionService()
            val memory = service.createSession(key)
            service.appendEvent(memory, event("one", 1_000))
            val view = service.getSession(key, GetSessionConfig(numRecentEvents = 1))!!

            service.appendEvent(view, event("two", 2_000))

            assertEquals(listOf("one", "two"), view.events.map { it.contentText() })
            assertEquals(listOf("one", "two"), memory.events.map { it.contentText() })
        }

    @Test
    fun `temporary state reaches the run and nobody else`() =
        runTest {
            val service = AdkSessionService()
            val memory = service.createSession(key)
            val view = service.getSession(key, GetSessionConfig(numRecentEvents = 1))!!

            val written =
                service.appendEvent(
                    view,
                    event(
                        "two",
                        2_000,
                        actions =
                            EventActions(
                                stateDelta =
                                    mutableMapOf(
                                        "temp:note" to "for the run",
                                        "kept" to "yes",
                                    ),
                            ),
                    ),
                )

            assertEquals("for the run", view.state["temp:note"])
            assertEquals("yes", view.state["kept"])
            assertNull(memory.state["temp:note"], "a temporary key is not history")
            assertEquals("yes", memory.state["kept"])
            assertFalse(
                written.actions.stateDelta.containsKey("temp:note"),
                "the temporary key is gone before the event is stored",
            )
        }

    @Test
    fun `a removed key is removed from the view and from the memory`() =
        runTest {
            val service = AdkSessionService()
            val memory = service.createSession(key)
            memory.state["gone"] = "soon"
            val view = service.getSession(key, GetSessionConfig(numRecentEvents = 1))!!

            service.appendEvent(
                view,
                event(
                    "two",
                    2_000,
                    actions = EventActions(stateDelta = mutableMapOf("gone" to State.REMOVED)),
                ),
            )

            assertNull(view.state["gone"])
            assertNull(memory.state["gone"])
        }

    @Test
    fun `a partial event is not history`() =
        runTest {
            val service = AdkSessionService()
            val memory = service.createSession(key)
            val view = service.getSession(key, GetSessionConfig(numRecentEvents = 1))!!

            val chunk =
                event(
                    "half a thought",
                    2_000,
                    partial = true,
                    actions = EventActions(stateDelta = mutableMapOf("temp:note" to "for the run")),
                )
            service.appendEvent(view, chunk)

            assertEquals(emptyList(), view.events.toList())
            assertEquals(emptyList(), memory.events.toList())
            assertTrue(
                chunk.actions.stateDelta.containsKey("temp:note"),
                "a partial event is left as it was: it was never stored",
            )
        }

    @Test
    fun `the memory keeps the order and the timestamps of its events`() =
        runTest {
            val service = AdkSessionService()
            val memory = service.createSession(key)
            val view = service.getSession(key, GetSessionConfig(numRecentEvents = 1))!!

            service.appendEvent(view, event("one", 1_000))
            service.appendEvent(view, event("two", 2_000))
            service.appendEvent(view, event("three", 3_000))

            assertEquals(listOf(1_000L, 2_000L, 3_000L), memory.events.map { it.timestamp })
            assertEquals(listOf("one", "two", "three"), memory.events.map { it.contentText() })
            assertEquals(Instant.fromEpochMilliseconds(3_000), memory.lastUpdateTime)
        }

    @Test
    fun `sequential filtered turns keep the memory whole`() =
        runTest {
            val service = AdkSessionService()
            val memory = service.createSession(key)

            repeat(3) { turn ->
                val view = service.getSession(key, GetSessionConfig(numRecentEvents = 2))!!
                service.appendEvent(view, event("turn $turn", 1_000L * (turn + 1)))
            }

            assertEquals(listOf("turn 0", "turn 1", "turn 2"), memory.events.map { it.contentText() })
        }

    @Suppress("InjectDispatcher") // the appends race on real worker threads
    @Test
    fun `concurrent appends to a view are written to the memory once each`() =
        runTest {
            val service = AdkSessionService()
            val memory = service.createSession(key)
            val view = service.getSession(key, GetSessionConfig(numRecentEvents = 2))!!
            val start = CompletableDeferred<Unit>()

            val writes =
                List(16) { index ->
                    async(Dispatchers.Default) {
                        start.await()
                        service.appendEvent(view, event("event $index", 1_000L + index))
                    }
                }
            start.complete(Unit)
            writes.awaitAll()

            val texts = memory.events.map { it.contentText() }
            assertEquals(16, texts.size)
            assertEquals(16, texts.toSet().size, "no event is written twice")
        }

    @Test
    fun `a deleted conversation is not resurrected by a view`() =
        runTest {
            val service = AdkSessionService()
            service.createSession(key)
            val view = service.getSession(key, GetSessionConfig(numRecentEvents = 1))!!

            service.deleteSession(key)
            service.appendEvent(view, event("after the deletion", 2_000))

            assertNull(service.getSession(key), "the memory of a deleted conversation stays deleted")
            assertEquals(listOf("after the deletion"), view.events.map { it.contentText() })
        }

    @Test
    fun `a stale view cannot append into a recreated session`() =
        runTest {
            val service = AdkSessionService()
            val first = service.createSession(key)
            service.appendEvent(first, event("before the deletion", 1_000))
            val view = service.getSession(key, GetSessionConfig(numRecentEvents = 1))!!

            service.deleteSession(key)
            val second = service.createSession(key)
            assertNotSame(first, second, "the name is taken again by a different session")

            service.appendEvent(view, event("from the stale view", 2_000))

            assertEquals(
                emptyList(),
                second.events.map { it.contentText() },
                "the event of a stale view belongs to the session that is gone, not to the one that took its name",
            )
            assertEquals(
                listOf("before the deletion", "from the stale view"),
                view.events.map { it.contentText() },
                "the view keeps working: the run that holds it is not interrupted",
            )
        }

    @Test
    fun `a deleted conversation leaves no link behind`() =
        runTest {
            val service = AdkSessionService()
            service.createSession(key)
            service.getSession(key, GetSessionConfig(numRecentEvents = 1))

            assertEquals(1, service.trackedViewCount(), "the view knows the session it was cut from")

            service.deleteSession(key)

            assertEquals(
                0,
                service.trackedViewCount(),
                "a deleted conversation leaves no link behind: nothing keeps it alive",
            )
        }

    /** An event of the conversation, with the moment it happened. */
    private fun event(
        text: String,
        timestamp: Long,
        partial: Boolean = false,
        actions: EventActions = EventActions(),
    ): Event =
        Event(
            author = Role.USER,
            content = Content(role = Role.USER, parts = listOf(Part(text = text))),
            actions = actions,
            partial = partial,
            timestamp = timestamp,
        )
}
