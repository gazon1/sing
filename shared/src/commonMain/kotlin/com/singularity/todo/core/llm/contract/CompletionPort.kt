package com.singularity.todo.core.llm.contract

import kotlinx.coroutines.flow.Flow

interface CompletionPort {
    suspend fun complete(
        messages: List<ChatMessage>,
        model: ModelId,
        tools: List<ToolDefinition>,
    ): ChatMessage.Assistant

    fun stream(
        messages: List<ChatMessage>,
        model: ModelId,
        tools: List<ToolDefinition>,
    ): Flow<ModelStreamFrame>
}

data class TokenUsage(val promptTokens: Int?, val completionTokens: Int?, val totalTokens: Int?)
