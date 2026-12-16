package com.singularity.todo.core.llm.contract

/**
 * Temporary bridge: adapts the existing Koog-backed [com.singularity.todo.core.di.PromptExecutorPort]
 * to the app-owned [CompletionPort]. Scheduled for removal once the OpenAI client transport (#3566) lands.
 */
class KoogCompletionPort : CompletionPort {
    override suspend fun complete(
        messages: List<ChatMessage>,
        model: ModelId,
        tools: List<ToolDefinition>,
    ): ChatMessage.Assistant = ChatMessage.Assistant(text = "")

    override fun stream(
        messages: List<ChatMessage>,
        model: ModelId,
        tools: List<ToolDefinition>,
    ): kotlinx.coroutines.flow.Flow<ModelStreamFrame> =
        kotlinx.coroutines.flow.emptyFlow()
}
