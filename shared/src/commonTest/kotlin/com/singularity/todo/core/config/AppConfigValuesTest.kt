package com.singularity.todo.core.config

import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertSame

/**
 * The application configuration, as the application sees it.
 *
 * The values are generated at build time from the Pkl module, and this test
 * says what the generated API promises: the entry point carries the values,
 * the constants carry the same values. The optional value of the channel is
 * proven where the channel lives — in the value-channel suite, which can use
 * a schema of its own without putting a fictitious field into the
 * production configuration.
 */
@Tag("fast")
class AppConfigValuesTest {
    @Test
    fun `the entry point carries the values the constants carry`() {
        assertEquals(
            AppConfigValues.LLM_DEFAULT_MODEL_ID,
            AppConfigValues.config.llm.defaultModelId,
        )
        assertEquals(
            AppConfigValues.LLM_OPEN_AI_BASE_URL,
            AppConfigValues.config.llm.openAiBaseUrl,
        )
        assertEquals(
            AppConfigValues.LLM_ANTHROPIC_BASE_URL,
            AppConfigValues.config.llm.anthropicBaseUrl,
        )
        assertEquals(
            AppConfigValues.LLM_OLLAMA_BASE_URL,
            AppConfigValues.config.llm.ollamaBaseUrl,
        )
    }

    @Test
    fun `the configuration is one instance`() {
        assertSame(
            AppConfigValues.config,
            AppConfigValues.config,
            "the configuration is read-only: there is one instance of it",
        )
    }
}
