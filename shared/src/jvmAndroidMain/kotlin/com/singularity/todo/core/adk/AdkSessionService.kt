package com.singularity.todo.core.adk

import com.google.adk.kt.events.Event
import com.google.adk.kt.sessions.GetSessionConfig
import com.google.adk.kt.sessions.ListEventsResponse
import com.google.adk.kt.sessions.ListSessionsResponse
import com.google.adk.kt.sessions.Session
import com.google.adk.kt.sessions.SessionKey
import com.google.adk.kt.sessions.SessionService
import com.google.adk.kt.sessions.State
import com.google.adk.kt.types.Content
import com.google.adk.kt.types.Part
import com.google.adk.kt.types.Role
import com.singularity.todo.core.llm.contract.ChatMessage
import com.singularity.todo.feature.ai.chat.data.ChatConversationDao
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList

/**
 * The agent's memory of its conversations, as ADK's own session store.
 *
 * ## What it is for
 *
 * Before, every turn of a conversation started a fresh runtime with an empty memory, and the
 * conversation reached the model as a block of text the app pasted in front of the question:
 * six turns, two hundred characters each. The model saw a summary of a conversation, not the
 * conversation.
 *
 * Now the conversation is a session: the runtime remembers it by name, and the second turn of
 * a conversation is the second turn of *that* conversation — with the tool calls of the first
 * turn and the answers to them in the context, which a text block never carried.
 *
 * ## What is stored where
 *
 * The session is the runtime's working memory and lives in the process. Room holds the
 * durable local transcript, independently of the session. Chat history can travel through a
 * backup, and the Sync Engine does not synchronize it.
 *
 * [seed] restores an absent session from the available text after restart or backup restore.
 * Live sessions retain ADK tool events; a textual seed cannot reconstruct those events.
 * The seed is used once per conversation.
 */
internal class AdkSessionService(
    private val conversations: ChatConversationDao? = null,
    scope: CoroutineScope? = null,
) : SessionService {
    private val mutex = Mutex()
    private val sessions = mutableMapOf<SessionKey, Session>()

    init {
        // A named session lives as long as its local conversation does. Only the identities
        // are observed; the transcript and ADK event history are still stored independently.
        if (conversations != null) {
            requireNotNull(scope).launch {
                conversations.observeConversationOwners().distinctUntilChanged().collect { rows ->
                    val owners = rows.associate { it.id to it.userId }
                    mutex.withLock {
                        val candidates = sessions.keys.filter { owners[it.roomId()] != it.userId }
                        for (key in candidates) {
                            // The observation may predate a newly created conversation. Confirm
                            // its absence/changed owner against the current row before releasing it.
                            if (conversations.ownerOfConversation(key.roomId()) != key.userId) sessions.remove(key)
                        }
                    }
                }
            }
        }
    }

    /** Create the initial session and its text history atomically, unless it already exists. */
    suspend fun seed(
        key: SessionKey,
        history: List<ChatMessage>,
    ) {
        require(!key.id.isNullOrBlank())
        mutex.withLock {
            checkConversationOwner(key)
            sessions.getOrPut(key) {
                Session(key = key, events = CopyOnWriteArrayList(history.map { it.toEvent() }))
            }
        }
    }

    override suspend fun createSession(
        key: SessionKey,
        state: Map<String, Any>?,
    ): Session =
        mutex.withLock {
            require(key.id == null || key.id?.isNotBlank() == true)
            val resolved = key.copy(id = key.id ?: UUID.randomUUID().toString())
            checkConversationOwner(resolved)
            sessions.getOrPut(resolved) {
                Session(key = resolved, state = State(initialState = state.orEmpty()), events = CopyOnWriteArrayList())
            }
        }

    override suspend fun getSession(
        key: SessionKey,
        config: GetSessionConfig?,
    ): Session? = mutex.withLock { sessions[key] }

    override suspend fun listSessions(
        appName: String,
        userId: String,
    ): ListSessionsResponse =
        mutex.withLock {
            ListSessionsResponse(sessions.values.filter { it.key.appName == appName && it.key.userId == userId })
        }

    override suspend fun deleteSession(key: SessionKey) {
        mutex.withLock { sessions.remove(key) }
    }

    override suspend fun listEvents(key: SessionKey): ListEventsResponse =
        mutex.withLock { ListEventsResponse(events = sessions[key]?.events?.toList().orEmpty()) }

    /** A deletion or ownership change racing creation must not resurrect the old session. */
    private suspend fun checkConversationOwner(key: SessionKey) {
        if (conversations != null && conversations.ownerOfConversation(key.roomId()) != key.userId) {
            sessions.remove(key)
            error("The local conversation no longer belongs to this profile.")
        }
    }

    private fun SessionKey.roomId(): String = requireNotNull(id).removePrefix("chat-")
}

/**
 * A message of the app's transcript, as an event of the runtime's memory.
 *
 * The user's words are the user's turn, and the agent's answer is the agent's turn — the same
 * shape the runtime itself writes, so the restored conversation and the grown one are read the
 * same way.
 */
private fun ChatMessage.toEvent(): Event =
    when (this) {
        is ChatMessage.User -> {
            Event(
                author = Role.USER,
                content = Content(role = Role.USER, parts = listOf(Part(text = content))),
            )
        }

        is ChatMessage.Assistant -> {
            Event(
                author = AdkNames.AGENT,
                content = Content(role = Role.MODEL, parts = listOf(Part(text = text))),
            )
        }

        // The persona is the agent's instruction, not a turn of the conversation.
        is ChatMessage.System -> {
            Event(author = Role.SYSTEM)
        }
    }
