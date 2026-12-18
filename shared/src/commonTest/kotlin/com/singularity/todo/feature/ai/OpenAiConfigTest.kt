@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package com.singularity.todo.feature.ai

import com.singularity.todo.core.config.AppConfigValues
import com.singularity.todo.core.llm.ApiKey
import com.singularity.todo.core.llm.LlmProvider
import com.singularity.todo.core.llm.OpenAiConfig
import com.singularity.todo.core.llm.SettingsReader
import com.singularity.todo.test.fakes.FakeSecureStorage
import com.singularity.todo.test.fakes.FakeSettingsRepository
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Wraps a [FakeSettingsRepository] as a [SettingsReader] for use in [OpenAiConfig.resolve]. */
private fun FakeSettingsRepository.asSettingsReader() =
    object : SettingsReader {
        override val aiProvider = this@asSettingsReader.aiProvider
        override val aiBaseUrl = this@asSettingsReader.aiBaseUrl
        override val aiModel = this@asSettingsReader.aiModel
    }

@Tag("fast")
class OpenAiConfigTest {
    @Test fun resolveReturnsEmptyKeyWhenNoKeyStored() =
        runTest {
            val secure = FakeSecureStorage()
            val settings = FakeSettingsRepository()

            val cfg = OpenAiConfig.resolve(secure, settings.asSettingsReader())

            assertFalse(cfg.apiKey.isConfigured)
            assertEquals(ApiKey.EMPTY, cfg.apiKey)
        }

    @Test fun resolveReadsStoredApiKey() =
        runTest {
            val secure = FakeSecureStorage(mutableMapOf(OpenAiConfig.KEY_OPENAI to "sk-test"))
            val settings = FakeSettingsRepository()

            val cfg = OpenAiConfig.resolve(secure, settings.asSettingsReader())

            assertTrue(cfg.apiKey.isConfigured)
            assertEquals("sk-test", cfg.apiKey.value)
        }

    @Test fun resolveAppliesProviderDefaultUrlWhenSettingsHasBlankUrl() =
        runTest {
            val secure = FakeSecureStorage(mutableMapOf(OpenAiConfig.KEY_OPENAI to "k"))
            val settings =
                FakeSettingsRepository().apply {
                    setAiBaseUrl("")
                }

            val cfg = OpenAiConfig.resolve(secure, settings.asSettingsReader())

            assertEquals(LlmProvider.OPENAI.defaultBaseUrl, cfg.baseUrl)
        }

    @Test fun resolvePreservesCustomBaseUrlOverProviderDefault() =
        runTest {
            val secure = FakeSecureStorage(mutableMapOf(OpenAiConfig.KEY_OPENAI to "k"))
            val settings =
                FakeSettingsRepository().apply {
                    setAiBaseUrl("https://my-proxy.example.com/v1")
                }

            val cfg = OpenAiConfig.resolve(secure, settings.asSettingsReader())

            assertEquals("https://my-proxy.example.com/v1", cfg.baseUrl)
        }

    @Test fun resolveFallsBackToDefaultModelWhenSettingsBlank() =
        runTest {
            val secure = FakeSecureStorage(mutableMapOf(OpenAiConfig.KEY_OPENAI to "k"))
            val settings =
                FakeSettingsRepository().apply {
                    setAiModel("")
                }

            val cfg = OpenAiConfig.resolve(secure, settings.asSettingsReader())

            assertEquals(OpenAiConfig.DEFAULT_MODEL, cfg.defaultModelId)
        }

    @Test fun resolveUsesStoredModelWhenSet() =
        runTest {
            val secure = FakeSecureStorage(mutableMapOf(OpenAiConfig.KEY_OPENAI to "k"))
            val settings =
                FakeSettingsRepository().apply {
                    setAiModel("gpt-4o")
                }

            val cfg = OpenAiConfig.resolve(secure, settings.asSettingsReader())

            assertEquals("gpt-4o", cfg.defaultModelId)
        }

    @Test fun resolveMapsUnknownProviderIdToOpenAi() =
        runTest {
            val secure = FakeSecureStorage(mutableMapOf(OpenAiConfig.KEY_OPENAI to "k"))
            val settings =
                FakeSettingsRepository().apply {
                    setAiProvider("anthropic")
                }

            val cfg = OpenAiConfig.resolve(secure, settings.asSettingsReader())

            assertEquals(LlmProvider.OPENAI, cfg.provider)
        }

    @Test fun resolveUsesOllamaDefaultUrlWhenProviderIsOllamaAndUrlBlank() =
        runTest {
            val secure = FakeSecureStorage(mutableMapOf(OpenAiConfig.KEY_OPENAI to "k"))
            val settings =
                FakeSettingsRepository().apply {
                    setAiProvider("ollama")
                    setAiBaseUrl("")
                }

            val cfg = OpenAiConfig.resolve(secure, settings.asSettingsReader())

            assertEquals(LlmProvider.OLLAMA, cfg.provider)
            assertEquals(AppConfigValues.LLM_OLLAMA_BASE_URL, cfg.baseUrl)
        }

    // ─── resolveBaseUrl (pure) ─────────────────────────────────────────────────

    @Test fun resolveBaseUrlReturnsProviderDefaultWhenStoredIsBlank() {
        assertEquals(AppConfigValues.LLM_OPEN_AI_BASE_URL, OpenAiConfig.resolveBaseUrl("", LlmProvider.OPENAI))
        assertEquals(AppConfigValues.LLM_OLLAMA_BASE_URL, OpenAiConfig.resolveBaseUrl("", LlmProvider.OLLAMA))
    }

    @Test fun resolveBaseUrlReplacesStoredUrlWhenItMatchesAnotherProviderDefault() {
        assertEquals(
            AppConfigValues.LLM_OPEN_AI_BASE_URL,
            OpenAiConfig.resolveBaseUrl(AppConfigValues.LLM_OLLAMA_BASE_URL, LlmProvider.OPENAI),
        )
    }

    @Test fun resolveBaseUrlKeepsStoredUrlWhenItIsACustomEndpoint() {
        assertEquals(
            "https://my-proxy.example.com/v1",
            OpenAiConfig.resolveBaseUrl("https://my-proxy.example.com/v1", LlmProvider.OPENAI),
        )
    }

    @Test fun resolveBaseUrlKeepsCurrentProviderDefault() {
        assertEquals(
            AppConfigValues.LLM_OPEN_AI_BASE_URL,
            OpenAiConfig.resolveBaseUrl(AppConfigValues.LLM_OPEN_AI_BASE_URL, LlmProvider.OPENAI),
        )
    }
}
