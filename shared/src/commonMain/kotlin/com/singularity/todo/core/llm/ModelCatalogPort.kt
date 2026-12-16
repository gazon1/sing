package com.singularity.todo.core.llm

import com.aallam.openai.api.exception.OpenAIException
import com.aallam.openai.client.OpenAI
import com.aallam.openai.client.OpenAIConfig
import com.aallam.openai.client.OpenAIHost
import com.aallam.openai.client.RetryStrategy
import kotlinx.coroutines.CancellationException

/**
 * The models an endpoint offers.
 *
 * The settings screen asks the endpoint what it can answer with, so the list comes
 * from the endpoint and not from a table in the app: a provider that adds a model
 * shows up without a release of the app.
 */
interface ModelCatalogPort {
    /** The model identifiers the endpoint at [baseUrl] offers, for the given [apiKey]. */
    suspend fun list(
        baseUrl: String,
        apiKey: String,
    ): List<String>
}

/** The model catalogue of an OpenAI-compatible endpoint. */
class OpenAiModelCatalog : ModelCatalogPort {
    override suspend fun list(
        baseUrl: String,
        apiKey: String,
    ): List<String> =
        try {
            OpenAI(
                OpenAIConfig(
                    token = apiKey,
                    host = OpenAIHost(baseUrl = baseUrl.withTrailingSlash()),
                    retry = RetryStrategy(maxRetries = 0),
                ),
            ).models().map { it.id.id }
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (failure: OpenAIException) {
            throw failure.toLlmFailure()
        }
}

/** The base URL a path is appended to must end with a slash. */
internal fun String.withTrailingSlash(): String = if (endsWith("/")) this else "$this/"
