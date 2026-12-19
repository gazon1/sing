package com.singularity.todo.core.llm.contract

/**
 * One answer from a model, asked for with no tools.
 *
 * The port is what the model-powered tools use when they ask the model a question of their own:
 * a persona and a request, and the answer as text. The agent's own turns do not come through
 * here — they are runs, and the runtime owns them (see `TextGenPort`).
 */
interface CompletionPort {
    suspend fun complete(
        messages: List<ChatMessage>,
        model: ModelId,
    ): ChatMessage.Assistant
}
