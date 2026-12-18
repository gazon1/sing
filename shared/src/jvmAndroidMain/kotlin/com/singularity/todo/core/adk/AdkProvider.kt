package com.singularity.todo.core.adk

import com.google.adk.kt.models.openai.ChatCompletions
import com.google.adk.kt.types.HttpOptions
import com.singularity.todo.core.llm.LlmFailure
import com.singularity.todo.core.llm.OpenAiConfig
import com.singularity.todo.core.llm.SettingsReader
import com.singularity.todo.core.llm.contract.ModelId
import com.singularity.todo.core.security.SecureStoragePort

/**
 * The provider the app talks to, as ADK's own model.
 *
 * ## What is the app's and what is ADK's
 *
 * The endpoint, the model and the key are the app's: the endpoint and the model come from the
 * settings, and the key comes from the secure storage of the profile that is active NOW. The
 * transport is ADK's: ADK's OpenAI-compatible integration speaks the Chat Completions route that
 * MiniMax, CommandCode, OpenAI and every other OpenAI-shaped provider answer on.
 *
 * ## The key is read per request
 *
 * The key belongs to the profile, and the profile can change while the app runs. A model that
 * captured the key at construction would keep talking to the profile the user has left, so the
 * model is built per request, with the key of the profile that is active at that moment.
 */
internal class AdkProvider(private val secureStorage: SecureStoragePort, private val settings: SettingsReader) {
    /**
     * The configuration of the provider: the endpoint, the model and the key.
     *
     * Read per call, and never cached: the endpoint and the model are the user's settings, and
     * the key is the active profile's.
     */
    suspend fun config(): OpenAiConfig = OpenAiConfig.resolve(secureStorage, settings)

    /**
     * The model the request goes to.
     *
     * @throws LlmFailure when no endpoint is configured — an endpoint that is not there is not a
     *   request that can be made, and the failure says so instead of the transport's own words.
     */
    fun model(
        model: ModelId,
        config: OpenAiConfig,
    ): ChatCompletions {
        if (config.baseUrl.isBlank()) {
            throw LlmFailure(
                kind = LlmFailure.Kind.PROVIDER,
                message = "No model endpoint is configured.",
            )
        }
        return ChatCompletions(
            name = model.model,
            // A blank key is no key: the header is left out, and the endpoint decides what to
            // do with it. ADK's own default (the OPENAI_API_KEY of the environment) is not the
            // app's default — the app's key is the profile's.
            apiKey = config.apiKey.value.takeIf { it.isNotBlank() },
            httpOptions = HttpOptions(baseUrl = config.baseUrl),
        )
    }
}
