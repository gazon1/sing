package com.singularity.todo.core.llm

import com.aallam.openai.api.chat.ChatCompletionRequest
import com.aallam.openai.api.chat.ChatMessage
import com.aallam.openai.api.chat.Tool
import com.aallam.openai.api.chat.assistantMessage
import com.aallam.openai.api.chat.systemMessage
import com.aallam.openai.api.chat.toolMessage
import com.aallam.openai.api.chat.userMessage
import com.aallam.openai.api.core.Parameters
import com.aallam.openai.client.OpenAI
import com.aallam.openai.client.OpenAIHost
import com.singularity.todo.core.llm.contract.CompletionPort
import com.singularity.todo.core.llm.contract.ModelId
import com.singularity.todo.core.llm.contract.ModelStreamFrame
import com.singularity.todo.core.llm.contract.ToolDefinition
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.serialization.json.Json
import com.singularity.todo.core.llm.contract.ChatMessage as AppChatMessage

class OpenAiCompletionPort(baseUrl: String, apiKey: String) : CompletionPort {
    private val client: OpenAI = OpenAI(apiKey, host = OpenAIHost(baseUrl))

    private val json = Json { ignoreUnknownKeys = true }

    override suspend fun complete(
        messages: List<AppChatMessage>,
        model: ModelId,
        tools: List<ToolDefinition>,
    ): AppChatMessage.Assistant {
        val request =
            ChatCompletionRequest(
                model =
                    com.aallam.openai.api.model
                        .ModelId(model.model),
                messages = messages.map { it.toOpenAi() },
                tools = tools.map { it.toOpenAiTool() }.takeIf { it.isNotEmpty() },
            )
        val response = client.chatCompletion(request)
        val choice = response.choices.firstOrNull()
        val msg = choice?.message
        val toolCalls =
            msg?.toolCalls?.map { tc ->
                val ftc = tc as com.aallam.openai.api.chat.ToolCall.Function
                com.singularity.todo.core.llm.contract.ToolCall(
                    id = ftc.id.toString(),
                    name = ftc.function.name,
                    arguments =
                        try {
                            json.parseToJsonElement(ftc.function.arguments)
                        } catch (
                            e: Exception,
                        ) {
                            kotlinx.serialization.json.JsonNull
                        },
                )
            } ?: emptyList()
        return AppChatMessage.Assistant(text = msg?.content.orEmpty(), toolCalls = toolCalls)
    }

    override fun stream(
        messages: List<AppChatMessage>,
        model: ModelId,
        tools: List<ToolDefinition>,
    ): Flow<ModelStreamFrame> =
        flow {
            val request =
                ChatCompletionRequest(
                    model =
                        com.aallam.openai.api.model
                            .ModelId(model.model),
                    messages = messages.map { it.toOpenAi() },
                    tools = tools.map { it.toOpenAiTool() }.takeIf { it.isNotEmpty() },
                )
            val response = client.chatCompletion(request)
            val choice = response.choices.firstOrNull()
            val msg = choice?.message
            msg?.content?.let { if (it.isNotEmpty()) emit(ModelStreamFrame.TextDelta(it)) }
            msg?.toolCalls?.forEach { tc ->
                val ftc = tc as com.aallam.openai.api.chat.ToolCall.Function
                emit(ModelStreamFrame.ToolCallComplete(ftc.id.toString(), ftc.function.name, ftc.function.arguments))
            }
        }

    private fun AppChatMessage.toOpenAi(): ChatMessage =
        when (this) {
            is AppChatMessage.System -> {
                systemMessage { content = this@toOpenAi.content }
            }

            is AppChatMessage.User -> {
                userMessage { content = this@toOpenAi.content }
            }

            is AppChatMessage.Assistant -> {
                assistantMessage {
                    content = this@toOpenAi.text
                }
            }

            is AppChatMessage.ToolResult -> {
                toolMessage {
                    content = this@toOpenAi.content
                    toolCallId =
                        com.aallam.openai.api.chat
                            .ToolId(this@toOpenAi.callId)
                }
            }
        }

    private fun ToolDefinition.toOpenAiTool(): Tool =
        Tool(
            type =
                com.aallam.openai.api.chat
                    .ToolType("function"),
            function =
                com.aallam.openai.api.chat.FunctionTool(
                    name = name,
                    description = description,
                    parameters = Parameters(json.parseToJsonElement(parametersJsonSchema)),
                ),
        )
}
