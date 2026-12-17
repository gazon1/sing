package com.singularity.todo.core.llm

import com.aallam.openai.api.exception.OpenAIHttpException
import com.aallam.openai.client.OpenAIConfig
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.time.Duration.Companion.seconds

/**
 * The model catalogue, spoken to by a fake endpoint.
 *
 * The catalogue asks the endpoint what it can answer with. The client it asks over
 * owns a connection pool and its threads, so the client belongs to the question: it is
 * closed when the question is answered, refused or abandoned.
 */
@Tag("fast")
class OpenAiModelCatalogTest {
    private val baseUrl = "https://models.example.test/v1"
    private val apiKey = "test-key"

    /** A client the test can watch and steer. */
    private class WatchedClient(private val answer: suspend () -> List<String>, private val closeFailure: Throwable?) :
        ModelListClient {
        /** How often the client was closed. */
        var closes = 0

        override suspend fun modelIds(): List<String> = answer()

        override fun close() {
            closes++
            closeFailure?.let { throw it }
        }
    }

    /** The clients the catalogue made, and the way each of them answers. */
    private class WatchedClients(
        private val answerFor: (OpenAIConfig) -> suspend () -> List<String> = { { emptyList() } },
        private val closeFailure: Throwable? = null,
    ) : (OpenAIConfig) -> ModelListClient {
        val made = mutableListOf<WatchedClient>()
        val configs = mutableListOf<OpenAIConfig>()

        override fun invoke(config: OpenAIConfig): ModelListClient {
            val client = WatchedClient(answerFor(config), closeFailure)
            made += client
            configs += config
            return client
        }
    }

    @Test
    fun theListIsAskedOfTheEndpointTheUserConfigured() =
        runTest {
            val clients = WatchedClients(answerFor = { { listOf("gpt-4o-mini", "gpt-4o") } })
            val catalog = OpenAiModelCatalog(clientFactory = clients)

            val models = catalog.list(baseUrl, apiKey)

            assertEquals(listOf("gpt-4o-mini", "gpt-4o"), models)
            val config = clients.configs.single()
            assertEquals(apiKey, config.token)
            assertEquals("$baseUrl/", config.host.baseUrl)
        }

    @Test
    fun theClientIsClosedWhenTheListIsDone() =
        runTest {
            val clients = WatchedClients()
            val catalog = OpenAiModelCatalog(clientFactory = clients)

            catalog.list(baseUrl, apiKey)

            assertEquals(1, clients.made.single().closes, "the client of a finished list was left open")
        }

    @Test
    fun everyListClosesItsOwnClient() =
        runTest {
            val clients = WatchedClients()
            val catalog = OpenAiModelCatalog(clientFactory = clients)

            catalog.list(baseUrl, apiKey)
            catalog.list(baseUrl, apiKey)

            assertEquals(2, clients.made.size, "the catalogue kept a client between two lists")
            clients.made.forEach { client ->
                assertEquals(1, client.closes, "a client of the catalogue was not closed exactly once")
            }
        }

    @Test
    fun aCancelledListClosesItsClient() =
        runTest {
            val clients = WatchedClients(answerFor = { { awaitCancellation() } })
            val catalog = OpenAiModelCatalog(clientFactory = clients)

            val job =
                launch(start = CoroutineStart.UNDISPATCHED) {
                    catalog.list(baseUrl, apiKey)
                }
            job.cancelAndJoin()

            assertEquals(1, clients.made.single().closes, "the client of a cancelled list was left open")
        }

    @Test
    fun aFailureToCloseDoesNotMaskTheFailureOfTheList() =
        runTest {
            val clients =
                WatchedClients(
                    answerFor = { { throw OpenAIHttpException() } },
                    closeFailure = IllegalStateException("the client did not close cleanly"),
                )
            val catalog = OpenAiModelCatalog(clientFactory = clients)

            val failure = assertFailsWith<LlmFailure> { catalog.list(baseUrl, apiKey) }

            assertEquals(LlmFailure.Kind.PROVIDER, failure.kind)
            assertEquals(1, clients.made.single().closes, "the client of a failed list was left open")
        }

    @Test
    fun theListIsAskedWithinTheLimitsItHadBefore() =
        runTest {
            val clients = WatchedClients()
            val catalog = OpenAiModelCatalog(clientFactory = clients)

            catalog.list(baseUrl, apiKey)

            val timeout = clients.configs.single().timeout
            assertEquals(15.seconds, timeout.request, "the request limit of the model list was lost")
            assertEquals(10.seconds, timeout.connect, "the connect limit of the model list was lost")
        }
}
