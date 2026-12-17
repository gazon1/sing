package com.singularity.todo.core.ai

import co.touchlab.kermit.Logger
import com.singularity.todo.core.llm.AgentEvent
import com.singularity.todo.core.llm.ToolCallStatus
import com.singularity.todo.core.llm.contract.ChatMessage
import com.singularity.todo.core.llm.contract.ModelStreamFrame
import com.singularity.todo.core.llm.contract.ToolCall
import com.singularity.todo.core.llm.contract.ToolDefinition
import com.singularity.todo.core.llm.contract.ToolExecutionResult
import com.singularity.todo.core.llm.toolCallSummary
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json

/**
 * One chat turn in which the model may call tools, expressed entirely in app-owned contracts.
 */
internal class ToolCallLoop(
    tools: List<AppTool>,
    private val maxRounds: Int = DEFAULT_MAX_ROUNDS,
    json: Json = Json { ignoreUnknownKeys = true },
) {
    private val logger = Logger.withTag("ToolCallLoop")

    private val toolsByName: Map<String, AppTool> = tools.associateBy { it.name }
    private val definitions: List<ToolDefinition> = tools.map { it.definition }
    private val json: Json = json

    fun run(
        initialMessages: List<ChatMessage>,
        stream: suspend (List<ChatMessage>, List<ToolDefinition>) -> Flow<ModelStreamFrame>,
    ): Flow<AgentEvent> =
        flow {
            var current: List<ChatMessage> = initialMessages
            var toolRounds = 0

            while (true) {
                val outcome =
                    streamRound(current, definitions, "r$toolRounds", stream) { emit(AgentEvent.TextDelta(it)) }

                if (outcome.calls.isEmpty()) {
                    emit(AgentEvent.TurnCompleted)
                    return@flow
                }

                val results =
                    outcome.calls.map { pending ->
                        emit(AgentEvent.ToolCallUpdated(pending.id, pending.call.name, ToolCallStatus.RUNNING))
                        val result = execute(pending.call)
                        emit(
                            AgentEvent.ToolCallUpdated(
                                id = pending.id,
                                name = pending.call.name,
                                status = if (result.isError) ToolCallStatus.FAILED else ToolCallStatus.COMPLETED,
                                summary = toolCallSummary(pending.call.name, pending.call.arguments.toString()),
                            ),
                        )
                        result
                    }
                current = conversationWith(current, outcome, results)
                toolRounds++

                if (toolRounds >= maxRounds) {
                    streamRound(current, emptyList(), "r${toolRounds + 1}", stream) { emit(AgentEvent.TextDelta(it)) }
                    emit(AgentEvent.TurnCompleted)
                    return@flow
                }
            }
        }

    private suspend fun streamRound(
        current: List<ChatMessage>,
        definitions: List<ToolDefinition>,
        callPrefix: String,
        stream: suspend (List<ChatMessage>, List<ToolDefinition>) -> Flow<ModelStreamFrame>,
        onText: suspend (String) -> Unit,
    ): RoundOutcome {
        val text = StringBuilder()
        val calls = mutableListOf<PendingCall>()
        var callSeq = 0

        stream(current, definitions).collect { frame ->
            when (frame) {
                is ModelStreamFrame.TextDelta -> {
                    text.append(frame.text)
                    onText(frame.text)
                }

                is ModelStreamFrame.ToolCallComplete -> {
                    val id = frame.id ?: "${callPrefix}_call_$callSeq"
                    callSeq++
                    val arguments =
                        try {
                            json.parseToJsonElement(frame.arguments)
                        } catch (cancellation: CancellationException) {
                            throw cancellation
                        } catch (malformed: SerializationException) {
                            // The model sent arguments that are not JSON. The tool's own
                            // decoder will report the mismatch back to the model with the
                            // tool's schema; this log says which call it was.
                            logger.w(malformed) { "tool call ${frame.name} carried arguments that are not JSON" }
                            kotlinx.serialization.json.JsonNull
                        }
                    calls +=
                        PendingCall(
                            id = id,
                            call = ToolCall(id = id, name = frame.name, arguments = arguments),
                        )
                }
            }
        }

        return RoundOutcome(text = text.toString(), calls = calls)
    }

    private fun conversationWith(
        current: List<ChatMessage>,
        outcome: RoundOutcome,
        results: List<ToolExecutionResult>,
    ): List<ChatMessage> {
        val assistant = ChatMessage.Assistant(text = outcome.text, toolCalls = outcome.calls.map { it.call })
        val resultMessages =
            results.map {
                ChatMessage.ToolResult(
                    callId = it.callId,
                    toolName = it.toolName,
                    content = it.content,
                    isError = it.isError,
                )
            }
        return current + assistant + resultMessages
    }

    @Suppress("TooGenericExceptionCaught")
    private suspend fun execute(call: ToolCall): ToolExecutionResult {
        val tool =
            toolsByName[call.name]
                ?: return ToolExecutionResult(call.id, call.name, "There is no tool named \"${call.name}\".", true)

        return try {
            val result = tool.execute(call.arguments)
            ToolExecutionResult(call.id, call.name, result, false)
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (malformed: SerializationException) {
            ToolExecutionResult(call.id, call.name, malformedArguments(call, malformed), true)
        } catch (malformed: IllegalArgumentException) {
            ToolExecutionResult(call.id, call.name, malformedArguments(call, malformed), true)
        } catch (failure: Exception) {
            // Only the failures of the tool are the tool's own. A fatal error — a
            // VirtualMachineError, a ThreadDeath, a LinkageError — is the JVM saying
            // that the process is in trouble, and turning it into an ordinary tool
            // failure would hide it from the code that has to deal with it: the round
            // would go on calling tools as if nothing had happened.
            ToolExecutionResult(
                call.id,
                call.name,
                "The tool failed: ${failure.message ?: failure::class.simpleName}",
                true,
            )
        }
    }

    private fun malformedArguments(
        call: ToolCall,
        malformed: Throwable,
    ): String =
        "The arguments did not fit the tool \"${call.name}\" (${malformed.message}). " +
            "Check the argument names and the allowed values in the tool's description."

    private data class RoundOutcome(val text: String, val calls: List<PendingCall>)

    private data class PendingCall(val id: String, val call: ToolCall)

    companion object {
        const val DEFAULT_MAX_ROUNDS = 4
    }
}
