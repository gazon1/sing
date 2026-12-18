package com.singularity.todo.core.llm

import com.singularity.todo.core.config.AppConfigValues

/**
 * Known LLM providers the app can target.
 *
 * The id is the user-facing identifier persisted in settings; the defaultBaseUrl is
 * the endpoint the [LlmProvider] points at when the user has not entered a custom URL.
 * Switching providers in Settings auto-fills the URL only when the current value is
 * blank or matches the previous provider's default — see [OpenAiConfig.resolveBaseUrl].
 *
 * The endpoints are the ones the Pkl configuration declares
 * (`config/app-config/AppConfig.pkl`), evaluated at build time.
 */
enum class LlmProvider(val id: String, val defaultBaseUrl: String) {
    OPENAI("openai", AppConfigValues.LLM_OPEN_AI_BASE_URL),
    OPENAI_COMPATIBLE("openai-compatible", AppConfigValues.LLM_OPEN_AI_BASE_URL),
    ANTHROPIC_COMPATIBLE("anthropic-compatible", AppConfigValues.LLM_ANTHROPIC_BASE_URL),
    OLLAMA("ollama", AppConfigValues.LLM_OLLAMA_BASE_URL),

    // MiniMax and CommandCode both answer on the OpenAI-shaped Chat Completions
    // route, and both are reached through the same maintained transport (#3777).
    // Their endpoints are their own: MiniMax serves `/v1/chat/completions`,
    // CommandCode serves `/provider/v1/chat/completions`. CommandCode also
    // serves `/provider/v1/messages` (Anthropic Messages) and `/provider/v1/models`
    // (the model catalogue's route); the Anthropic route is not spoken by the
    // runtime yet, and a model that only speaks it cannot be reached.
    MINIMAX("minimax", AppConfigValues.LLM_MINIMAX_BASE_URL),
    COMMANDCODE("commandcode", AppConfigValues.LLM_COMMAND_CODE_BASE_URL),

    // A custom provider has no default endpoint, and the empty string is what
    // this contract has always meant by "the user's own endpoint": the
    // endpoint of a custom provider is the USER's value, not a static
    // default, so the configuration does not declare one.
    CUSTOM("custom", ""),
    ;

    companion object {
        val DEFAULT: LlmProvider = OPENAI

        /** Resolves a stored id back to a provider, falling back to [DEFAULT] for unknown values. */
        fun fromId(id: String?): LlmProvider = entries.firstOrNull { it.id == id } ?: DEFAULT
    }
}
