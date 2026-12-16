package com.singularity.todo.core.llm.contract

import kotlinx.serialization.json.JsonElement

sealed interface ChatMessage {
    data class System(val content: String) : ChatMessage
    data class User(val content: String) : ChatMessage
    data class Assistant(val text: String, val toolCalls: List<ToolCall> = emptyList()) : ChatMessage
    data class ToolResult(val callId: String, val toolName: String, val content: String, val isError: Boolean = false) : ChatMessage
}

data class ToolCall(
    val id: String,
    val name: String,
    val arguments: JsonElement,
)
