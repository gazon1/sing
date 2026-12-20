package com.singularity.todo.core.llm.contract

sealed interface ChatMessage {
    data class System(val content: String) : ChatMessage

    data class User(val content: String) : ChatMessage

    data class Assistant(val text: String) : ChatMessage
}
