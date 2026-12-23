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
 * ## What this is for
 *
 * The tests that use it are about the path between the model and the tool: which tools
 * the agent is offered, what happens when the model calls one, and what the tool does to
 * the user's data. None of that is about a model, so the model is a script: it asks for
 * one tool call and then answers.
 *
 * ## What is still the real thing
 *
 * The runner is ADK's own, the toolset is the app's own [AdkToolSet], and the tool is
 * reached through the app's own [AdkToolBridge]. A test that called the tool directly
 * would prove something weaker: it would prove that the tool proposes, not that the
 * agent's path to the tool cannot write.
 */
internal class ScriptedAdkModel(script: List<LlmResponse>) : Model {
    override val name: String = "scripted"

    private val script = script.toMutableList()

    /** The tools every request carried. The request is where the declaration boundary is. */
    val sawTools: MutableSet<String> = mutableSetOf()

    override fun generateContent(
        request: LlmRequest,
        stream: Boolean,
    ): Flow<LlmResponse> {
        sawTools += request.tools.keys
        val answer = if (script.size > 1) script.removeFirst() else script.first()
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
 * Runs the agent the way the app runs it: ADK's own runner, the app's own toolset.
 *
 * @param tool the tool the model calls.
 * @param args the arguments the model sends.
 * @param flags the kill switches, read when the tools are asked for.
 */
internal suspend fun runAdkToolCall(
    tool: AppTool,
    args: Map<String, Any?>,
    flags: Map<String, Boolean> = emptyMap(),
): AdkAgentRun {
    val model =
        ScriptedAdkModel(
            listOf(
                toolCall(tool.name, args),
                LlmResponse(content = Content.fromText(Role.MODEL, "Done.")),
            ),
        )
    val toolSet = AdkToolSet(listOf(tool)) { flags }
    val agent =
        LlmAgent(
            name = AdkNames.AGENT,
            model = model,
            instruction = Instruction("You are the in-app agent."),
            toolsets = listOf(toolSet),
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

/** The model's answer: a call to one tool. */
internal fun toolCall(
    name: String,
    args: Map<String, Any?>,
): LlmResponse =
    LlmResponse(
        content =
            Content(
                role = Role.MODEL,
                parts =
                    listOf(
                        Part(
                            functionCall =
                                FunctionCall(name = name, args = args, id = "call-1"),
                        ),
                    ),
            ),
    )

/** What the run answered to the call of a tool. */
internal fun List<Event>.answerFor(name: String): FunctionResponse? =
    asSequence()
        .flatMap {
            it.content
                ?.parts
                .orEmpty()
                .asSequence()
        }.mapNotNull { it.functionResponse }
        .firstOrNull { it.name == name }

/** Whether an event carries the call to a tool. */
internal fun Event.calledTool(name: String): Boolean =
    content
        ?.parts
        ?.any { it.functionCall?.name == name } == true

/**
 * Whether the answer to a call carries the tool's own result.
 *
 * ADK answers a call that ran with the tool's result under `result`, and a call
 * that failed — or a call to a tool that is not there — with an `error`. A tool
 * that was called and never finished has neither: there is no answer at all.
 */
internal fun FunctionResponse.carriesResult(): Boolean =
    response.containsKey("result") && !response.containsKey("error")

/** The session the runs belong to. The agent keeps no memory between them. */
internal const val SESSION_ID = "adk-test-agent"
