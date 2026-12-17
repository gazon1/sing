package com.singularity.todo.core.llm

import com.aallam.openai.api.chat.ChatCompletion
import com.aallam.openai.api.chat.ChatCompletionChunk
import com.aallam.openai.api.chat.ChatCompletionRequest
import com.aallam.openai.client.OpenAI
import kotlinx.coroutines.flow.Flow

/**
 * The part of the OpenAI client the completion transport speaks to.
 *
 * The transport keeps its clients and closes them when they fall out of use. That
 * lifecycle is worth watching — a client closed under a running request breaks the
 * request — and a client that can only be watched through a socket cannot be watched
 * at all: the seam is where the OpenAI client is narrowed to the part the app uses, so
 * that a test can hold a client in its hand and watch it being closed.
 */
internal interface ChatClient {
    /** One answer, waited for. */
    suspend fun chatCompletion(request: ChatCompletionRequest): ChatCompletion

    /** The answer, as it arrives. */
    fun chatCompletions(request: ChatCompletionRequest): Flow<ChatCompletionChunk>

    /** The client's own resources: its connection pool and its threads. */
    fun close()
}

/** The OpenAI client, spoken to through the seam. */
internal class OpenAiChatClient(private val client: OpenAI) : ChatClient {
    override suspend fun chatCompletion(request: ChatCompletionRequest): ChatCompletion = client.chatCompletion(request)

    override fun chatCompletions(request: ChatCompletionRequest): Flow<ChatCompletionChunk> =
        client.chatCompletions(request)

    override fun close() {
        client.close()
    }
}

/** The part of the OpenAI client the model catalogue speaks to. */
internal interface ModelListClient {
    /** The identifiers of the models the endpoint offers. */
    suspend fun modelIds(): List<String>

    /** The client's own resources: its connection pool and its threads. */
    fun close()
}

/** The OpenAI client, spoken to through the seam. */
internal class OpenAiModelListClient(private val client: OpenAI) : ModelListClient {
    override suspend fun modelIds(): List<String> = client.models().map { it.id.id }

    override fun close() {
        client.close()
    }
}
