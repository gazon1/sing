package com.singularity.todo.feature.ai.tools

import com.singularity.todo.core.llm.ModelResolver
import com.singularity.todo.core.llm.contract.ChatMessage
import com.singularity.todo.core.llm.contract.CompletionPort
import com.singularity.todo.core.llm.contract.ModelId
import com.singularity.todo.core.llm.contract.ModelStreamFrame
import com.singularity.todo.core.llm.contract.ToolDefinition
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow

/**
 * A [CompletionPort] that answers with a fixed text.
 *
 * ## Why the fake exists
 *
 * `decompose_and_create` asks a model to break a task into sub-tasks. A test that
 * wants to know what the tool does with the plan has to hand it a plan, and a real
 * transport would hand it a network call, an API key and an answer that differs on
 * every run. So the transport is replaced by one that answers from memory, and the
 * plan the test wants is the plan the tool gets.
 *
 * ## What the fake does not do
 *
 * It does not stream and it does not moderate: the tool calls neither, and a fake
 * that pretended to would be a second thing to keep honest.
 */
class FakeCompletionPort(
    private val answer: String,
    private val failure: Throwable? = null,
    /**
     * How long the answer takes, in milliseconds of virtual time.
     *
     * A test that needs the request to still be running while it does something
     * else — a user closing the sheet, say — needs an answer that has not arrived
     * yet.
     */
    private val delayMillis: Long = 0,
) : CompletionPort {
    /**
     * The conversation the tool handed the model.
     *
     * A test that asks whether the tool sent facts rather than titles has to read what
     * it sent; the answer alone cannot show it.
     */
    var lastMessages: List<ChatMessage>? = null
        private set

    /**
     * The conversation the tool handed the model, as text.
     *
     * A test that asks what the tool sent reads this; the answer alone cannot show it.
     */
    val lastText: String?
        get() =
            lastMessages?.joinToString("\n") { message ->
                when (message) {
                    is ChatMessage.System -> message.content
                    is ChatMessage.User -> message.content
                    is ChatMessage.Assistant -> message.text
                    is ChatMessage.ToolResult -> message.content
                }
            }

    override suspend fun complete(
        messages: List<ChatMessage>,
        model: ModelId,
        tools: List<ToolDefinition>,
    ): ChatMessage.Assistant {
        lastMessages = messages
        failure?.let { throw it }
        if (delayMillis > 0) delay(delayMillis)
        return ChatMessage.Assistant(text = answer)
    }

    /** The tool does not stream, so there is nothing to stream. */
    override fun stream(
        messages: List<ChatMessage>,
        model: ModelId,
        tools: List<ToolDefinition>,
    ): Flow<ModelStreamFrame> = flow { emit(ModelStreamFrame.TextDelta(answer)) }
}

/**
 * A [ModelResolver] that answers with one model.
 *
 * The model is never contacted — the tools only carry it into the request — so the id
 * is a name and nothing more.
 */
class FakeModelResolver(private val model: ModelId = ModelId(provider = "openai", model = "test-model")) :
    ModelResolver {
    override suspend fun resolve(): ModelId = model
}
