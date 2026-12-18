package com.singularity.todo.core.llm

import com.aallam.openai.client.OpenAI

/**
 * The part of the OpenAI client the model catalogue speaks to.
 *
 * The catalogue keeps its client and closes it when it falls out of use. That
 * lifecycle is worth watching — a client closed under a running request breaks the
 * request — and a client that can only be watched through a socket cannot be watched
 * at all: the seam is where the OpenAI client is narrowed to the part the app uses, so
 * that a test can hold a client in its hand and watch it being closed.
 */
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
