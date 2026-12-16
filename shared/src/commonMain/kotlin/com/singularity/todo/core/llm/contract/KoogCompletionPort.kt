package com.singularity.todo.core.llm.contract

import ai.koog.prompt.Prompt
import ai.koog.prompt.dsl.prompt
import ai.koog.prompt.message.MessagePart
import ai.koog.prompt.streaming.StreamFrame
import ai.koog.utils.time.KoogClock
import com.singularity.todo.core.di.PromptExecutorPort
import com.singularity.todo.core.llm.resolveModel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

/**
 * Temporary bridge: adapts the existing Koog-backed [com.singularity.todo.core.di.PromptExecutorPort]
 * to the app-owned [CompletionPort]. Scheduled for removal once the OpenAI client transport (#3566) lands.
 */
class KoogCompletionPort(private val executorPort: PromptExecutorPort? = null) : CompletionPort {
    override suspend fun complete(
        messages: List<ChatMessage>,
        model: ModelId,
        tools: List<ToolDefinition>,
    ): ChatMessage.Assistant {
        val port = executorPort ?: return ChatMessage.Assistant(text = "")
        val prompt = toKoogPrompt(messages)
        val llModel = resolveModel(model.model)
        val result = port.execute(prompt, llModel, emptyList())
        val text = result.parts.filterIsInstance<MessagePart.Text>().joinToString("") { it.text }
        return ChatMessage.Assistant(text = text)
    }

    override fun stream(
        messages: List<ChatMessage>,
        model: ModelId,
        tools: List<ToolDefinition>,
    ): Flow<ModelStreamFrame> {
        val port = executorPort ?: return kotlinx.coroutines.flow.emptyFlow()
        val prompt = toKoogPrompt(messages)
        val llModel = resolveModel(model.model)
        return port.executeStreaming(prompt, llModel, emptyList()).map { frame ->
            when (frame) {
                is StreamFrame.TextDelta -> {
                    ModelStreamFrame.TextDelta(frame.text)
                }

                is StreamFrame.ToolCallComplete -> {
                    ModelStreamFrame.ToolCallComplete(
                        frame.id,
                        frame.name,
                        frame.content,
                    )
                }

                else -> {
                    ModelStreamFrame.TextDelta("")
                }
            }
        }
    }

    private fun toKoogPrompt(messages: List<ChatMessage>): Prompt =
        prompt(Prompt.Empty, KoogClock.System) {
            messages.forEach { m ->
                when (m) {
                    is ChatMessage.System -> system(m.content)
                    is ChatMessage.User -> user(m.content)
                    is ChatMessage.Assistant -> assistant(m.text)
                    is ChatMessage.ToolResult -> user { }
                }
            }
        }
}
