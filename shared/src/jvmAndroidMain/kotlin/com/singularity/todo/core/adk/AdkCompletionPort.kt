package com.singularity.todo.core.adk

import com.google.adk.kt.models.LlmRequest
import com.google.adk.kt.types.Content
import com.google.adk.kt.types.GenerateContentConfig
import com.google.adk.kt.types.Role
import com.singularity.todo.core.llm.LlmFailure
import com.singularity.todo.core.llm.contract.ChatMessage
import com.singularity.todo.core.llm.contract.CompletionPort
import com.singularity.todo.core.llm.contract.ModelId
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first

/**
 * The app's own [CompletionPort], answered by ADK.
 *
 * ## What this port is for
 *
 * The model-powered tools ask the model a question of their own — a persona and a request, and
 * the answer as text. That question has no tools and no rounds: it is one request, and the
 * answer is one string. ADK's agent runtime is not needed for it, and the app's contract says so:
 * the port answers a question, and the agent's turns are runs (see `TextGenPort`).
 *
 * ## What is the app's and what is ADK's
 *
 * The question is the app's: the messages are the app's, and the model is the app's. The
 * transport is ADK's: the request is ADK's own [LlmRequest], and it is carried by ADK's
 * OpenAI-compatible integration.
 */
internal class AdkCompletionPort(private val provider: AdkProvider) : CompletionPort {
    @Suppress("TooGenericExceptionCaught") // the transport fails in more ways than one, and the port names them all
    override suspend fun complete(
        messages: List<ChatMessage>,
        model: ModelId,
    ): ChatMessage.Assistant =
        try {
            val config = provider.config()
            val adkModel = provider.model(model, config)
            val response =
                adkModel
                    .generateContent(
                        LlmRequest(
                            model = adkModel,
                            contents =
                                messages.mapNotNull { message ->
                                    when (message) {
                                        is ChatMessage.User -> Content.fromText(Role.USER, message.content)
                                        is ChatMessage.Assistant -> Content.fromText(Role.MODEL, message.text)
                                        is ChatMessage.System -> null
                                    }
                                },
                            config =
                                GenerateContentConfig(
                                    systemInstruction =
                                        messages
                                            .filterIsInstance<ChatMessage.System>()
                                            .joinToString("\n\n") { it.content }
                                            .takeIf { it.isNotBlank() }
                                            ?.let { Content.fromText(Role.SYSTEM, it) },
                                ),
                        ),
                        stream = false,
                    ).first()

            // A refusal that came back as a successful response is still a refusal.
            if (response.errorMessage != null || response.errorCode != null) {
                throw LlmFailure(
                    kind = LlmFailure.Kind.PROVIDER,
                    message = "The model endpoint refused the request.",
                )
            }

            ChatMessage.Assistant(
                text =
                    response.content
                        ?.parts
                        ?.mapNotNull { it.text }
                        ?.joinToString("")
                        .orEmpty(),
            )
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (failure: Exception) {
            throw failure.toLlmFailure()
        }
}
