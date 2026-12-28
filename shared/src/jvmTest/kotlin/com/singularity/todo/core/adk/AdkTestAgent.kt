package com.singularity.todo.core.adk

import com.google.adk.kt.agents.Instruction
import com.google.adk.kt.agents.LlmAgent
import com.google.adk.kt.events.Event
import com.google.adk.kt.models.LlmRequest
import com.google.adk.kt.models.LlmResponse
import com.google.adk.kt.models.Model
import com.google.adk.kt.runners.InMemoryRunner
import com.google.adk.kt.types.Content
import com.google.adk.kt.types.FunctionCall
import com.google.adk.kt.types.FunctionResponse
import com.google.adk.kt.types.Part
import com.google.adk.kt.types.Role
import com.singularity.todo.core.ai.AppTool
import com.singularity.todo.core.error.runCatchingCancellable
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.toList

/**
 * The agent, driven by a script.
 *
 * ## Why a model of our own
 *
 * ADK has a testing module -- `google/adk-kotlin`, project `:google-adk-kotlin-testing`,
 * package `com.google.adk.kt.testing` -- and it is the obvious place to look. It is not
 * usable here, and the reason is written down in its own build file:
 *
 * > Source-only KMP test fixtures shared by the core, a2a and processor tests.
 * > Not published; consumed only by other modules' test source sets.
 *
 * So `com.google.adk:google-adk-kotlin-testing` is not on Maven Central and not on
 * Google's Maven, at any version, and neither is the artifact the Java ADK keeps its
 * `com.google.adk.testing.TestLlm` in -- that one lives in `core/src/test/java` and is
 * never published either. There is nothing to depend on.
 *
 * What the unpublished module holds does not close the gap either:
 *
 * - `DummyTool`, `DummyAgent`, `testInvocationContext()` and `testSession()` are fixtures
 *   for ADK's *own* internals. They would let a test exercise ADK's routing -- which is
 *   ADK's guarantee, not ours -- and they would not remove a single line of what this
 *   repository writes, because the tools here are the app's own and the agent here is the
 *   app's own agent.
 * - `DummyLiveModel` is a model for the *live* (streaming) API. The app talks the plain
 *   `Model` API, and for that API ADK ships no scripted implementation at all: the core
 *   artifact carries the real providers and nothing else.
 *
 * A model is therefore the one piece of the runner that has to be written here -- and it
 * is written as small as the job allows: it answers with the responses it was given, one
 * response per request, and it remembers which tools each request carried. A request the
 * script does not answer is an error, not a reason to answer again: a model that repeats
 * its last answer hides the very thing a test is looking for.
 *
 * The runner is ADK's own, the toolset is the app's own [AdkToolSet], and every tool is
 * reached through the app's own [AdkToolBridge]. A test that called the tool directly
 * would prove something weaker: it would prove that the tool proposes, not that the
 * agent's path to the tool cannot write.
 */
internal class ScriptedAdkModel(
    script: List<LlmResponse>,
    /**
     * Told about every request, with the number of the request (1 is the first).
     *
     * A test that has to change something *between* two requests needs a moment it
     * can name: the model is asked for the second request only after the first one
     * was answered, so this hook is the seam between the two.
     */
    private val onRequest: (Int) -> Unit = {},
) : Model {
    override val name: String = "scripted"

    private val script = script.toMutableList()

    /**
     * The tools of every request, one entry per request, in the order the requests came.
     *
     * A set of all the tools cannot say *when* a tool was offered: a tool that was offered
     * in the first turn and gone in the second looks exactly like a tool that was never
     * offered at all. The kill switches are read per request, so what a test wants to know
     * is what a particular request carried.
     */
    val requests: MutableList<Set<String>> = mutableListOf()

    override fun generateContent(
        request: LlmRequest,
        stream: Boolean,
    ): Flow<LlmResponse> {
        requests += request.tools.keys
        onRequest(requests.size)
        val answer =
            script.removeFirstOrNull()
                ?: error(
                    "the model was asked for an answer the script does not have. The script " +
                        "holds one answer per request, and a request that was not scripted is " +
                        "a request the test did not expect.",
                )
        return flowOf(answer)
    }
}

/**
 * What one run of the agent produced.
 *
 * @property events the events of the run. A run that failed has none — read
 *   [failure] to tell a run that failed from a run that said nothing.
 * @property failure what the run failed with, or null when it did not fail.
 *   It is kept here rather than swallowed: an empty list of events is what a
 *   failed run looks like, and a test that reads only the events cannot tell a
 *   failure from a run that never reached the tool.
 */
internal class AdkAgentRun(
    val events: List<Event>,
    val model: ScriptedAdkModel,
    val toolsetNames: List<String>,
    val failure: Throwable? = null,
)

/**
 * Runs one session of the agent, the way the app runs it.
 *
 * The runner is ADK's own, the toolset is the app's own [AdkToolSet], and every tool is
 * reached through the app's own [AdkToolBridge]. The agent is built the way the app builds
 * it, down to what a failed tool call looks like: the app's own [AdkToolErrorHandler] is
 * the callback ADK asks what to tell the model. A test that left the callback out would
 * see a different failure than the user sees, and would prove nothing about the boundary
 * the agent really has.
 *
 * @param toolbox the tools the agent is given -- the app's own toolbox, or one tool of it.
 * @param script what the model answers, one answer per request.
 * @param flags the kill switches, read every time the tools are asked for. A provider and
 *   not a map: the switches are read per request, and a test that changes one between two
 *   turns has to be able to say so.
 */
internal suspend fun runAdkSession(
    toolbox: List<AppTool>,
    script: List<LlmResponse>,
    flags: () -> Map<String, Boolean> = { emptyMap() },
    onRequest: (Int) -> Unit = {},
): AdkAgentRun {
    val model = ScriptedAdkModel(script, onRequest)
    val toolSet = AdkToolSet(toolbox, flags)
    val agent =
        LlmAgent(
            name = AdkNames.AGENT,
            model = model,
            instruction = Instruction("You are the in-app agent."),
            toolsets = listOf(toolSet),
            // What a failed tool call looks like to the model is ADK's callback, and the
            // app's own handler is what fills it -- the same one the app's turn uses.
            onToolErrorCallbacks = listOf(AdkToolErrorHandler()),
        )
    val runner = InMemoryRunner(agent = agent, appName = AdkNames.APP)
    val events =
        runCatchingCancellable {
            runner
                .runAsync(
                    userId = AdkNames.USER,
                    sessionId = SESSION_ID,
                    newMessage = Content.fromText(Role.USER, "Do it."),
                ).toList()
        }
    return AdkAgentRun(
        events = events.getOrNull().orEmpty(),
        model = model,
        toolsetNames = toolSet.getTools(null).map { it.name },
        failure = events.exceptionOrNull(),
    )
}

/**
 * Runs the agent the way the app runs it, with the model asking for one call of one tool.
 *
 * @param tool the tool the model calls.
 * @param args the arguments the model sends.
 * @param flags the kill switches, read every time the tools are asked for.
 * @param id the id of the call. Two runs of the same session answer to the same id, so a
 *   test that runs more than one call names them apart.
 */
internal suspend fun runAdkToolCall(
    tool: AppTool,
    args: Map<String, Any?>,
    flags: () -> Map<String, Boolean> = { emptyMap() },
    id: String = "call-1",
): AdkAgentRun =
    runAdkSession(
        toolbox = listOf(tool),
        script =
            listOf(
                toolCall(tool.name, args, id = id),
                LlmResponse(content = Content.fromText(Role.MODEL, "Done.")),
            ),
        flags = flags,
    )

/**
 * The model's answer: a call to one tool.
 *
 * @param id the id of the call. Two calls of the same tool in one session are two calls,
 *   and the id is what tells their answers apart.
 */
internal fun toolCall(
    name: String,
    args: Map<String, Any?>,
    id: String = "call-1",
): LlmResponse =
    LlmResponse(
        content =
            Content(
                role = Role.MODEL,
                parts =
                    listOf(
                        Part(
                            functionCall =
                                FunctionCall(name = name, args = args, id = id),
                        ),
                    ),
            ),
    )

/**
 * What the run answered to the call of a tool.
 *
 * @param id the id of the call, when the test has to tell two calls of the same tool
 *   apart. Without it the first answer of that name is the one that is read.
 */
internal fun List<Event>.answerFor(
    name: String,
    id: String? = null,
): FunctionResponse? =
    asSequence()
        .flatMap {
            it.content
                ?.parts
                .orEmpty()
                .asSequence()
        }.mapNotNull { it.functionResponse }
        .firstOrNull { it.name == name && (id == null || it.id == id) }

/** Whether an event carries the call to a tool. */
internal fun Event.calledTool(name: String): Boolean =
    content
        ?.parts
        ?.any { it.functionCall?.name == name } == true

/**
 * Whether the answer to a call carries the tool's own result.
 *
 * ADK answers a call that ran with the tool's result under `result`, and a call
 * that failed -- or a call to a tool that is not there -- with an `error`. A tool
 * that was called and never finished has neither: there is no answer at all.
 */
internal fun FunctionResponse.carriesResult(): Boolean =
    response.containsKey("result") && !response.containsKey("error")

/** The model's answer: the work is done. */
internal fun doneAnswer(): LlmResponse = LlmResponse(content = Content.fromText(Role.MODEL, "Done."))

/** The session the runs belong to. The agent keeps no memory between them. */
internal const val SESSION_ID = "adk-test-agent"
