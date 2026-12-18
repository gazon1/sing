package com.singularity.todo.core.llm

import com.singularity.todo.core.llm.contract.ChatMessage
import com.singularity.todo.core.llm.contract.CompletionPort

/**
 * Asks the model for an answer, with a system prompt and a user prompt.
 *
 * The model-powered tools all ask the same shape of question — a persona and a
 * request — and all want the answer as text. This is that question, once.
 */
suspend fun CompletionPort.answer(
    systemPrompt: String,
    userPrompt: String,
    models: ModelResolver,
): String =
    complete(
        messages = listOf(ChatMessage.System(systemPrompt), ChatMessage.User(userPrompt)),
        model = models.resolve(),
        tools = emptyList(),
    ).text
