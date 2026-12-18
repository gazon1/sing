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
import java.util.concurrent.ConcurrentHashMap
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
 * The session is the runtime's working memory: it lives while the app lives. The conversation
 * itself — what the reader can read back, what syncs to another device, what survives a
 * restart — is the app's own transcript in Room, and the app's. This store holds neither a
 * second copy of the transcript nor a copy that syncs: it is the runtime's memory, and the
 * transcript is the record.
 *
 * That is why [seed] exists. When the runtime's memory is empty but the app has a transcript —
 * after a restart, or on another device — the app hands the words of the conversation over, and
 * the session starts from them. The seed is used once per conversation: after that the session
 * remembers the conversation itself.
 */
internal class AdkSessionService : SessionService {
    /** The sessions of this app, by the conversation's id. */
    private val sessions = ConcurrentHashMap<String, Session>()

    /** The words of a conversation, waiting for the session that will hold them. */
    private val seeds = ConcurrentHashMap<String, List<Event>>()

    /**
     * The words of a conversation, for a runtime whose memory of it is empty.
     *
     * A conversation the runtime already remembers is left alone: the seed is a restoration, not
     * a correction, and a conversation that has grown since the seed was taken must not be
     * rolled back to it.
     */
    fun seed(
        sessionId: String,
        history: List<ChatMessage>,
    ) {
        if (sessions.containsKey(sessionId)) return
        seeds.putIfAbsent(sessionId, history.map { it.toEvent() })
    }

    override suspend fun createSession(
        key: SessionKey,
        state: Map<String, Any>?,
    ): Session {
        val existing = sessions[key.conversationId()]
        if (existing != null) return existing
        val events = CopyOnWriteArrayList(seeds.remove(key.conversationId()).orEmpty())
        val session =
            Session(
                key = key,
                state = State(initialState = state.orEmpty()),
                events = events,
            )
        sessions[key.conversationId()] = session
        return session
    }

    override suspend fun getSession(
        key: SessionKey,
        config: GetSessionConfig?,
    ): Session? = sessions[key.conversationId()]

    override suspend fun listSessions(
        appName: String,
        userId: String,
    ): ListSessionsResponse = ListSessionsResponse(sessions.values.toList())

    override suspend fun deleteSession(key: SessionKey) {
        sessions.remove(key.conversationId())
        seeds.remove(key.conversationId())
    }

    override suspend fun listEvents(key: SessionKey): ListEventsResponse =
        ListEventsResponse(events = sessions[key.conversationId()]?.events?.toList().orEmpty())

    override suspend fun appendEvent(
        session: Session,
        event: Event,
    ): Event = super.appendEvent(session, event)

    /** The id of the conversation the session belongs to. */
    fun sessionId(key: SessionKey): String = key.conversationId()
}

/**
 * The name of the conversation the session holds.
 *
 * ADK allows a session key without an id — it means "make one" — but the app always names the
 * conversation itself, so a key without an id is not a conversation and gets a name of its own.
 */
private fun SessionKey.conversationId(): String = id.orEmpty()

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
