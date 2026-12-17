package com.singularity.todo.core.llm

import com.aallam.openai.api.exception.OpenAIException
import com.aallam.openai.api.http.Timeout
import com.aallam.openai.client.OpenAI
import com.aallam.openai.client.OpenAIConfig
import com.aallam.openai.client.OpenAIHost
import com.aallam.openai.client.RetryStrategy
import com.singularity.todo.core.error.runCatchingCancellable
import kotlinx.coroutines.CancellationException
import kotlin.time.Duration.Companion.seconds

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

/**
 * The model catalogue of an OpenAI-compatible endpoint.
 *
 * ## How it owns its client
 *
 * The client belongs to one list. It is closed when the list is done, whether the
 * list answered, failed or was cancelled: a client that is not closed keeps a
 * connection pool and its threads alive for as long as the app runs.
 */
class OpenAiModelCatalog internal constructor(private val clientFactory: (OpenAIConfig) -> ModelListClient) :
    ModelCatalogPort {
        constructor() : this({ settings -> OpenAiModelListClient(OpenAI(settings)) })

        override suspend fun list(
            baseUrl: String,
            apiKey: String,
        ): List<String> {
            val client = clientFactory(catalogConfig(baseUrl, apiKey))
            try {
                return client.modelIds()
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (failure: OpenAIException) {
                throw failure.toLlmFailure()
            } finally {
                // The close must not replace the failure that brought us here: a client that
                // does not close cleanly has nothing left to leak.
                runCatchingCancellable { client.close() }
            }
        }

        /**
         * The client the catalogue speaks over.
         *
         * The limits are the ones the model list used before the OpenAI client took over:
         * the settings screen asks the question while the user waits, so a slow endpoint
         * must not leave it spinning.
         */
        private fun catalogConfig(
            baseUrl: String,
            apiKey: String,
        ): OpenAIConfig =
            OpenAIConfig(
                token = apiKey,
                host = OpenAIHost(baseUrl = baseUrl.withTrailingSlash()),
                retry = RetryStrategy(maxRetries = 0),
                timeout = Timeout(request = REQUEST_TIMEOUT, connect = CONNECT_TIMEOUT),
            )

        private companion object {
            /** How long the whole request may take. */
            val REQUEST_TIMEOUT = 15.seconds

            /** How long the connection to the endpoint may take. */
            val CONNECT_TIMEOUT = 10.seconds
        }
    }

/** The base URL a path is appended to must end with a slash. */
internal fun String.withTrailingSlash(): String = if (endsWith("/")) this else "$this/"
