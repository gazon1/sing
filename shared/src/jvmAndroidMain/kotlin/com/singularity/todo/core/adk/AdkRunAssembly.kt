package com.singularity.todo.core.adk

import com.google.adk.kt.agents.BaseAgent
import com.google.adk.kt.agents.RunConfig
import com.google.adk.kt.apps.App
import com.google.adk.kt.events.Event
import com.google.adk.kt.plugins.Plugin
import com.google.adk.kt.runners.AbstractRunner
import com.google.adk.kt.runners.InMemoryRunner
import com.google.adk.kt.sessions.SessionKey
import com.google.adk.kt.sessions.SessionService
import com.google.adk.kt.types.Content
import com.google.adk.kt.types.Role
import com.google.adk.kt.workflow.Node
import com.singularity.todo.core.llm.contract.AgentSession
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import java.util.UUID

/**
 * The app's own assembly of one ADK run.
 *
 * ## What is whose
 *
 * ADK owns the run: the runner, the session the run belongs to, the invocation and the events
 * the run writes. The app owns what the run is made of: the root -- an agent or a graph -- and
 * the request that starts it.
 *
 * ## Why the run is assembled here
 *
 * The chat agent and the workflow graphs are two roots of the same runtime, and they are run
 * the same way: the same app name, the same naming of the session, the same call. What differed was
 * where that call was written -- once in the chat adapter and once in the graph -- and a call
 * written twice is a call that can drift: the graph's run would forget how a conversation is
 * seeded, or the chat's run would grow a second way of naming a session.
 *
 * So the run is assembled once, here, and both roots come through it. The seam has two
 * consumers -- the chat agent and the workflow graphs -- and it is the reason a graph can be
 * hosted behind the same boundary as the chat without a second runtime.
 *
 * The class is open, and so is the call that runs a graph, because a run can fail in ways the
 * runtime alone cannot produce on demand: a test stands where the run's events are carried and
 * breaks them, to see what a graph does when the run it belongs to fails halfway through.
 */
internal open class AdkRunAssembly(
    /**
     * The store of the app's conversations, or null when this assembly serves only the runs
     * that belong to no conversation.
     *
     * A chat turn belongs to a conversation and needs the app's store; a graph's run belongs
     * to no conversation and needs none, so an assembly without a store is not a lesser one
     * -- it is one that cannot be asked to remember a conversation, and says so if it is.
     */
    private val conversations: AdkSessionService? = null,
) {
    /**
     * Runs a chat agent and answers the run's events.
     *
     * The agent is the root of the run, and the run is the agent's turn: the request is the
     * user's message, and the events are the turn's.
     */
    fun runAgent(
        agent: BaseAgent,
        request: AdkRunRequest,
        plugins: List<Plugin> = emptyList(),
    ): Flow<Event> =
        flow {
            val runner =
                InMemoryRunner(
                    agent = agent,
                    appName = AdkNames.APP,
                    sessionService = serviceFor(request),
                    plugins = plugins,
                )
            emitAll(runner.run(request))
        }

    /**
     * Runs a workflow graph and answers the run's events.
     *
     * The graph is the root of the run, and the run is the graph's: the request is what the
     * operation is asked to do, and the events are the steps it took.
     */
    open fun runGraph(
        root: Node,
        request: AdkRunRequest,
        plugins: List<Plugin> = emptyList(),
    ): Flow<Event> =
        flow {
            val runner =
                InMemoryRunner(
                    app = App(appName = AdkNames.APP, rootNode = root, plugins = plugins),
                    sessionService = serviceFor(request),
                )
            emitAll(runner.run(request))
        }

    /**
     * The run itself: whose it is, the message it starts with, and the bound it carries.
     *
     * Both roots are run the same way -- the same message, the same session, the same bound --
     * and this is where that one way is written.
     */
    private fun AbstractRunner.run(request: AdkRunRequest): Flow<Event> =
        runAsync(
            userId = request.userId,
            sessionId = request.sessionId,
            newMessage = Content.fromText(Role.USER, request.message),
            runConfig = request.runConfig,
        )

    /**
     * The service the run's memory lives in.
     *
     * A run that belongs to a conversation lives in the app's own service, and the words of the
     * conversation are seeded into it before the run starts. A run that belongs to no
     * conversation lives in a service of its own, which the run's end collects: the memory of
     * an unnamed run is nobody's business, and it must not reach the transcript of a chat.
     */
    private suspend fun serviceFor(request: AdkRunRequest): SessionService {
        val session = request.session ?: return AdkSessionService()
        val store =
            requireNotNull(conversations) {
                "a run that belongs to a conversation needs the app's session store"
            }
        store.seed(
            key = SessionKey(AdkNames.APP, request.userId, request.sessionId),
            history = session.history,
        )
        return store
    }
}

/**
 * One run: whose it is, what it is told, and where its memory is.
 *
 * The app's own type, on purpose: it crosses into ADK's runner and nothing of ADK's shape
 * crosses back out of it.
 */
internal data class AdkRunRequest(
    /** Who the run belongs to. The default identity is for a run that belongs to no profile. */
    val userId: String = AdkNames.USER,
    /** The conversation the run belongs to, or null for a run that belongs to no conversation. */
    val session: AgentSession? = null,
    /** What the run is told. */
    val message: String,
    /** The run's own bound, for the roots that carry one. */
    val runConfig: RunConfig? = null,
) {
    /**
     * The name the run's memory is kept under.
     *
     * A run that belongs to a conversation is named after it; a run that belongs to no
     * conversation gets a name of its own, and forgets it when it ends.
     */
    val sessionId: String get() = session?.id ?: UUID.randomUUID().toString()
}
