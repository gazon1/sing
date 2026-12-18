package com.singularity.todo.spike.adk

import com.google.adk.kt.agents.BaseAgent
import com.google.adk.kt.agents.RunConfig
import com.google.adk.kt.agents.StreamingMode
import com.google.adk.kt.runners.InMemoryRunner
import com.google.adk.kt.types.Content
import com.google.adk.kt.types.Role
import com.singularity.todo.core.error.runCatchingCancellable
import com.singularity.todo.core.llm.AgentEvent
import com.singularity.todo.core.llm.TextGenPort
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow

/**
 * The app's own [TextGenPort], answered by an ADK agent.
 *
 * This is the shape a production adapter would have: the application asks for a turn in its own
 * terms, and ADK runs the turn behind it. The turn ends when the run ends — a run that was
 * cancelled, or that failed, ends without [AgentEvent.TurnCompleted], exactly as the app's own
 * runtime ends a turn that did not finish.
 *
 * The agent is built per call, because what this call may do — the instructions — belongs to the
 * call and not to the agent. That is the app's rule, and ADK's agent is cheap enough to obey it.
 */
class AdkTextGen(
    private val buildAgent: (instructions: String) -> BaseAgent,
    private val appName: String = "singularity-todo-spike",
    private val userId: String = "spike",
    private val sessionId: String = "spike",
) : TextGenPort {
    override suspend fun generate(
        prompt: String,
        systemPrompt: String?,
        model: String?,
    ): Result<String> =
        runCatchingCancellable {
            val answer = StringBuilder()
            streamChat(prompt, systemPrompt.orEmpty()).collect { event ->
                if (event is AgentEvent.TextDelta) answer.append(event.text)
            }
            answer.toString()
        }

    override fun streamChat(
        message: String,
        instructions: String,
    ): Flow<AgentEvent> =
        flow {
            val runner = InMemoryRunner(agent = buildAgent(instructions), appName = appName)
            val bridge = AdkEventBridge()
            runner
                .runAsync(
                    userId = userId,
                    sessionId = sessionId,
                    newMessage = Content.fromText(Role.USER, message),
                    runConfig = RunConfig(streamingMode = StreamingMode.SSE),
                ).collect { event ->
                    bridge.map(event).forEach { emit(it) }
                }
            // The run finished: the turn finished. A run that was cancelled never gets here.
            emit(AgentEvent.TurnCompleted)
        }

    override suspend fun listModels(
        baseUrl: String,
        apiKey: String,
    ): Result<List<String>> =
        Result.failure(
            UnsupportedOperationException("ADK carries no model catalogue; the app's own endpoint lists the models."),
        )
}
