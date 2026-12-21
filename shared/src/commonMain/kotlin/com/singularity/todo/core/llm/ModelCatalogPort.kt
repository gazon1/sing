package com.singularity.todo.core.llm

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
