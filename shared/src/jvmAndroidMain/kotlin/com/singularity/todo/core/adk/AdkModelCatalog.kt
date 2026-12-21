package com.singularity.todo.core.adk

import com.singularity.todo.core.error.runCatchingCancellable
import com.singularity.todo.core.llm.LlmFailure
import com.singularity.todo.core.llm.ModelCatalogPort
import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.bodyAsText
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject

/**
 * The models an endpoint offers, asked of the endpoint itself.
 *
 * ## Why this sits next to the runtime
 *
 * The catalogue is the same conversation with the same endpoint that the agent has: the same
 * base URL and bearer key. Listing uses the app's existing HTTP client; generation uses
 * ADK's OpenAI-compatible transport. The settings screen has no separate provider-client
 * dependency.
 *
 * The route is the OpenAI-shaped one: `GET {baseUrl}/models`. MiniMax, CommandCode and every
 * other OpenAI-compatible provider answer it.
 */
internal class AdkModelCatalog(private val http: HttpClient) : ModelCatalogPort {
    override suspend fun list(
        baseUrl: String,
        apiKey: String,
    ): List<String> =
        runCatchingCancellable {
            val endpoint = baseUrl.trimEnd('/') + "/models"
            val response =
                http.get(endpoint) {
                    if (apiKey.isNotBlank()) {
                        header("Authorization", "Bearer $apiKey")
                    }
                }
            if (response.status.value !in 200..299) {
                throw LlmFailure(
                    kind =
                        when (response.status.value) {
                            401, 403 -> LlmFailure.Kind.UNAUTHORIZED
                            429 -> LlmFailure.Kind.RATE_LIMITED
                            else -> LlmFailure.Kind.PROVIDER
                        },
                    status = response.status.value,
                    message = "The model endpoint refused the request.",
                )
            }
            parse(response.bodyAsText())
        }.getOrElse { throw it.toLlmFailure() }

    /** The identifiers the endpoint answered with. */
    private fun parse(body: String): List<String> {
        val root = runCatching { Json.parseToJsonElement(body).jsonObject }.getOrNull() ?: return emptyList()
        // The OpenAI shape is `data`; some endpoints answer `models` for the same thing.
        val entries = (root["data"] as? JsonArray) ?: (root["models"] as? JsonArray) ?: return emptyList()
        return entries.mapNotNull { entry ->
            val element = entry as? JsonObject ?: return@mapNotNull null
            // CommandCode publishes relative route names in supported_endpoints.
            // Other OpenAI-compatible catalogues may omit this optional metadata.
            val endpoints = element["supported_endpoints"]
            val routesAdvertised = endpoints != null && endpoints != JsonNull
            val supportsChat =
                (endpoints as? JsonArray)?.any { it is JsonPrimitive && it.contentOrNull == "/chat/completions" } ==
                    true
            if (routesAdvertised && !supportsChat) {
                return@mapNotNull null
            }
            element["id"].modelName() ?: element["name"].modelName()
        }
    }

    private fun JsonElement?.modelName(): String? =
        (this as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull?.takeIf { it.isNotBlank() }
}
