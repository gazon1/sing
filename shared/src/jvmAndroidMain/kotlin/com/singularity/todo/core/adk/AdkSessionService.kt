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
import java.util.IdentityHashMap
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.time.Instant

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
 *
 * ## The view and the memory
 *
 * ADK can hand a run a *narrower* session than the one it keeps: a config that selects the last
 * few events, or only the events after a moment in time. Such a session is a **view**: it holds
 * the events the run may see and a state of its own, while the memory keeps everything.
 *
 * The view is what the model sees; the memory is what the conversation is. Nothing is dropped
 * from the memory because a run looked at a narrower window, and nothing the run adds to the view
 * is lost: every event that ends the run is written to both, once — as long as the memory behind
 * the view is still the memory of that conversation.
 *
 * A window narrows what a run sees, not what a session holds: a session that does not exist yet is
 * created fresh, and a fresh session has no history to narrow.
 */
internal class AdkSessionService(
    private val conversations: ChatConversationDao? = null,
    scope: CoroutineScope? = null,
) : SessionService {
    private val mutex = Mutex()
    private val sessions = mutableMapOf<SessionKey, Session>()

    /**
     * The session each detached view was cut from, by identity.
     *
     * A key names a conversation; an instance names a *life*. A view can outlive the session it
     * came from - the conversation is deleted and its name is taken again - and such a view must
     * not write into the session that took the name. The identity of the session it was cut from
     * is therefore remembered, and the link is dropped when that session is gone.
     */
    private val viewOrigins = IdentityHashMap<Session, Session>()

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
                            if (conversations.ownerOfConversation(key.roomId()) != key.userId) forget(key)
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
    ): Session? =
        mutex.withLock {
            val memory = sessions[key] ?: return@withLock null
            // No config, no view: the run gets the memory itself, as it always did.
            if (config == null) {
                memory
            } else {
                memory.viewOf(config).also { viewOrigins[it] = memory }
            }
        }

    /**
     * Writes an event to the run's session and to the memory it came from.
     *
     * ADK's own lifecycle is kept: a partial event is skipped (a streaming chunk is superseded by
     * the aggregated event that follows it), `temp:` state reaches the run and nobody else, and the
     * remaining delta is applied to the state of the session it was written to.
     *
     * What ADK does not know about is a **view**: the session it is given may be a narrow copy of
     * the memory. The event is therefore written to both — to the view, so the run sees what it
     * just did, and to the memory, so the conversation keeps everything — exactly once each.
     *
     * The memory is found by identity, not by name: a view belongs to the session it was cut
     * from, and a conversation whose session was deleted and then created anew is a different
     * session under the same name. Such a view writes to itself and to nobody else.
     */
    override suspend fun appendEvent(
        session: Session,
        event: Event,
    ): Event {
        // A partial event is superseded by the final aggregated event, so it is not history.
        if (event.partial) return event

        return mutex.withLock {
            // The session this view was cut from, or the session itself when it is not a view.
            val origin = viewOrigins[session] ?: session
            val memory = sessions[session.key]
            // The memory behind the view - but only while it is still the memory behind it. A view
            // of a deleted session, whose name has been taken again, writes to nobody.
            val history = memory?.takeIf { it === origin && it !== session }

            // The run's own session: `temp:` lives here, and nowhere else.
            session.state.applyTempDelta(event.actions.stateDelta)
            event.actions.removeTempKeys()
            session.state.applyDelta(event.actions.stateDelta)
            session.events.add(event)
            session.lastUpdateTime = Instant.fromEpochMilliseconds(event.timestamp)

            // The memory behind the view: the same event, the same order, the same state.
            if (history != null) {
                history.state.applyDelta(event.actions.stateDelta)
                history.events.add(event)
                history.lastUpdateTime = Instant.fromEpochMilliseconds(event.timestamp)
            }

            event
        }
    }

    override suspend fun listSessions(
        appName: String,
        userId: String,
    ): ListSessionsResponse =
        mutex.withLock {
            ListSessionsResponse(sessions.values.filter { it.key.appName == appName && it.key.userId == userId })
        }

    override suspend fun deleteSession(key: SessionKey) {
        mutex.withLock { forget(key) }
    }

    override suspend fun listEvents(key: SessionKey): ListEventsResponse =
        mutex.withLock { ListEventsResponse(events = sessions[key]?.events?.toList().orEmpty()) }

    /** A deletion or ownership change racing creation must not resurrect the old session. */
    private suspend fun checkConversationOwner(key: SessionKey) {
        if (conversations != null && conversations.ownerOfConversation(key.roomId()) != key.userId) {
            forget(key)
            error("The local conversation no longer belongs to this profile.")
        }
    }

    /**
     * Drops a session and every link that pointed at it.
     *
     * The link is what tells a view which session it belongs to. Once the session is gone the
     * link is worth nothing and holding it would keep a deleted conversation alive in memory.
     */
    private fun forget(key: SessionKey) {
        sessions.remove(key)?.let { session ->
            viewOrigins.entries.removeIf { it.value === session }
        }
    }

    /**
     * The number of detached views still linked to a session.
     *
     * Test-only: the links are an implementation detail, and this is the only way to see that a
     * deleted conversation leaves none of them behind.
     */
    internal suspend fun trackedViewCount(): Int = mutex.withLock { viewOrigins.size }

    private fun SessionKey.roomId(): String = requireNotNull(id).removePrefix("chat-")

    /**
     * A view of the session: the events the config selects, and a state of its own.
     *
     * The events are shared with the memory, not copied: they are history, and history does not
     * change. The state is copied, because the run writes to it — `temp:` state and the deltas of
     * the turn — and the memory must not see them until the turn's events are written.
     */
    private fun Session.viewOf(config: GetSessionConfig): Session =
        Session(
            key = key,
            state = State(initialState = state),
            events = CopyOnWriteArrayList(selectedEvents(config)),
            lastUpdateTime = lastUpdateTime,
        )

    /**
     * The events a config selects: the last `numRecentEvents` of them, then those at or after
     * `afterTimestamp`. Both filters compose, and ADK's own order is kept: the recent ones are
     * taken first, and the timestamp then cuts into what is left.
     */
    private fun Session.selectedEvents(config: GetSessionConfig): List<Event> {
        var selected: List<Event> = events
        config.numRecentEvents?.let { selected = selected.takeLast(it) }
        config.afterTimestamp?.let { threshold ->
            selected = selected.filterNot { Instant.fromEpochMilliseconds(it.timestamp) < threshold }
        }
        return selected
    }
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
