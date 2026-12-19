@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package com.singularity.todo.core.adk

import com.google.adk.kt.sessions.SessionKey
import com.singularity.todo.core.llm.contract.ChatMessage
import com.singularity.todo.feature.ai.chat.data.ChatConversationEntity
import com.singularity.todo.test.fakes.FakeAppDatabase
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertNotSame
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

@Tag("fast")
class AdkSessionServiceTest {
    @Test
    fun `sessions are scoped to application user and conversation`() =
        runTest {
            val service = AdkSessionService()
            val key = SessionKey("app", "user", "chat")
            val first = service.createSession(key)
            val otherUser = service.createSession(key.copy(userId = "other"))
            val otherApp = service.createSession(key.copy(appName = "other"))
            val otherChat = service.createSession(key.copy(id = "other"))

            assertNotSame(first, otherUser)
            assertNotSame(first, otherApp)
            assertNotSame(first, otherChat)
            assertEquals(setOf(first, otherChat), service.listSessions("app", "user").sessions.toSet())
            service.deleteSession(key.copy(userId = "other"))
            assertSame(first, service.getSession(key))
            assertNull(service.getSession(key.copy(userId = "other")))
        }

    @Suppress("InjectDispatcher") // creation races on real worker threads
    @Test
    fun `concurrent creation returns one live session`() =
        runTest {
            val service = AdkSessionService()
            val key = SessionKey(AdkNames.APP, AdkNames.USER, "chat")
            val start = CompletableDeferred<Unit>()
            val jobs =
                List(16) {
                    async(Dispatchers.Default) {
                        start.await()
                        service.createSession(key)
                    }
                }
            start.complete(Unit)
            val sessions = jobs.awaitAll()
            sessions.forEach { assertSame(sessions.first(), it) }
        }

    @Test
    fun `seed is consumed once and deletion discards the old history`() =
        runTest {
            val service = AdkSessionService()
            val key = SessionKey(AdkNames.APP, AdkNames.USER, "chat")
            service.seed(key, listOf(ChatMessage.User("first")))
            service.seed(key, listOf(ChatMessage.User("stale")))
            val first = service.createSession(key)
            service.seed(key, listOf(ChatMessage.User("later")))
            assertSame(first, service.createSession(key))
            assertEquals(
                listOf("first"),
                first.events.map {
                    it.content
                        ?.parts
                        ?.single()
                        ?.text
                },
            )
            service.deleteSession(key)
            assertNull(service.getSession(key))
            assertEquals(emptyList(), service.listEvents(key).events)
            val fresh = service.createSession(key)
            assertNotSame(first, fresh)
            assertEquals(emptyList(), fresh.events)
        }

    @Test
    fun `anonymous session keys receive distinct generated ids`() =
        runTest {
            val service = AdkSessionService()
            val key = SessionKey("app", "user", null)
            val first = service.createSession(key)
            val second = service.createSession(key)
            assertNotEquals(first.key.id, second.key.id)
        }

    @Test
    fun `deleted Room conversations release only their own runtime memory`() =
        runTest {
            val dao = FakeAppDatabase().chatConversationDao()
            val first = ChatConversationEntity("first", "alice", 1, 1)
            val second = ChatConversationEntity("second", "bob", 1, 1)
            dao.upsertConversation(first)
            dao.upsertConversation(second)
            val service = AdkSessionService(dao, backgroundScope)
            val firstKey = SessionKey(AdkNames.APP, "alice", "chat-first")
            val secondKey = SessionKey(AdkNames.APP, "bob", "chat-second")
            service.seed(firstKey, listOf(ChatMessage.User("old")))
            service.seed(secondKey, listOf(ChatMessage.User("other")))
            val retained = service.getSession(secondKey)
            runCurrent()

            dao.deleteForUser(first.id, first.userId)
            runCurrent()
            assertNull(service.getSession(firstKey))
            assertSame(retained, service.getSession(secondKey))
            assertFailsWith<IllegalStateException> { service.seed(firstKey, listOf(ChatMessage.User("stale"))) }
            assertFailsWith<IllegalStateException> { service.createSession(firstKey) }
            assertNull(service.getSession(firstKey))

            dao.upsertConversation(first.copy(userId = "bob"))
            val newKey = firstKey.copy(userId = "bob")
            service.seed(newKey, listOf(ChatMessage.User("restored")))
            runCurrent()
            assertEquals(
                listOf("restored"),
                service.getSession(newKey)?.events?.map {
                    it.content
                        ?.parts
                        ?.single()
                        ?.text
                },
            )
            assertNull(service.getSession(firstKey))
        }

    @Suppress("InjectDispatcher") // creation and seed race on real worker threads
    @Test
    fun `racing seed and create cannot overwrite the first live session`() =
        runTest {
            val service = AdkSessionService()
            val key = SessionKey(AdkNames.APP, AdkNames.USER, "chat")
            val start = CompletableDeferred<Unit>()
            val seed =
                async(Dispatchers.Default) {
                    start.await()
                    service.seed(key, listOf(ChatMessage.User("first")))
                }
            val creation =
                async(Dispatchers.Default) {
                    start.await()
                    service.createSession(key)
                }
            start.complete(Unit)
            val created = creation.await()
            seed.await()
            val initial = created.events.toList()
            assertTrue(
                initial.isEmpty() || initial
                    .single()
                    .content
                    ?.parts
                    ?.single()
                    ?.text == "first",
            )
            service.seed(key, listOf(ChatMessage.User("stale")))
            assertSame(created, service.getSession(key))
            assertEquals(initial, created.events)
        }
}
