package com.singularity.todo.core.config

import com.singularity.todo.core.llm.LlmProvider
import com.singularity.todo.core.llm.OpenAiConfig
import com.singularity.todo.core.settings.SettingsDefaults
import org.junit.jupiter.api.Tag
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * The Pkl module is the only source of the application configuration, and
 * this test is what says so.
 *
 * The generated Kotlin is built from the Pkl module at build time, so a
 * Kotlin literal that is not generated from it is a second source of truth.
 * This test reads the Pkl module and compares what it declares with what the
 * application consumes: a change to the Pkl default that does not reach the
 * application fails here, and a Kotlin literal that was written by hand fails
 * here too.
 *
 * The comparison is deliberately narrow — it reads the string defaults of the
 * module, which is what the configuration declares today. A module that grows
 * a value this test cannot read fails with a message that says so, rather
 * than passing silently.
 */
@Tag("fast")
class AppConfigSourceTest {
    @Test
    fun `the model the client uses is the one the Pkl module declares`() {
        val declared =
            declaredDefaults()["defaultModelId"]
                ?: error("the Pkl module declares no defaultModelId")

        assertEquals(
            declared,
            AppConfigValues.LLM_DEFAULT_MODEL_ID,
            "the generated value and the Pkl module disagree — the value channel is broken",
        )
        assertEquals(
            declared,
            OpenAiConfig.DEFAULT_MODEL,
            "the client reads a model that the Pkl module does not declare",
        )
        assertEquals(
            declared,
            SettingsDefaults.Ai.MODEL,
            "the settings default is a model that the Pkl module does not declare",
        )
    }

    @Test
    fun `the endpoints the providers use are the ones the Pkl module declares`() {
        val declared = declaredDefaults()

        assertEquals(
            declared["openAiBaseUrl"] ?: error("the Pkl module declares no openAiBaseUrl"),
            LlmProvider.OPENAI.defaultBaseUrl,
            "the OpenAI endpoint is not the one the Pkl module declares",
        )
        assertEquals(
            declared["openAiBaseUrl"] ?: error("the Pkl module declares no openAiBaseUrl"),
            SettingsDefaults.Ai.BASE_URL,
            "the settings endpoint is not the one the Pkl module declares",
        )
        assertEquals(
            declared["anthropicBaseUrl"] ?: error("the Pkl module declares no anthropicBaseUrl"),
            LlmProvider.ANTHROPIC_COMPATIBLE.defaultBaseUrl,
            "the Anthropic endpoint is not the one the Pkl module declares",
        )
        assertEquals(
            declared["ollamaBaseUrl"] ?: error("the Pkl module declares no ollamaBaseUrl"),
            LlmProvider.OLLAMA.defaultBaseUrl,
            "the Ollama endpoint is not the one the Pkl module declares",
        )
    }

    @Test
    fun `a custom provider has no default endpoint, and the module declares none`() {
        assertEquals(
            "",
            LlmProvider.CUSTOM.defaultBaseUrl,
            "a custom provider has no default endpoint",
        )
        assertEquals(
            emptySet<String>(),
            declaredDefaults().keys.filter { it.contains("custom", ignoreCase = true) }.toSet(),
            "the configuration declares a custom endpoint - the endpoint of a custom provider " +
                "is the user's own value, not a static default",
        )
    }

    @Test
    fun `every endpoint the module declares refuses an empty value`() {
        // An endpoint that is an empty string passes an evaluation that does
        // not constrain it, and it reaches nobody: the application would
        // carry a default that cannot be called. The constraint is in the
        // schema, and the schema is the only place that can refuse it.
        val constrained =
            configModules()
                .flatMap { module ->
                    Regex("""^\s*(\w+):\s*(String(?:\([^)]*\))?)\s*=""", RegexOption.MULTILINE)
                        .findAll(module.readText())
                        .map { it.groupValues[1] to it.groupValues[2] }
                }.toMap()

        listOf("defaultModelId", "openAiBaseUrl", "anthropicBaseUrl", "ollamaBaseUrl").forEach { name ->
            assertEquals(
                "String(length > 0)",
                constrained[name] ?: error("the configuration declares no " + name),
                "the " + name + " is not constrained to a non-empty value - an empty endpoint " +
                    "passes the evaluation and reaches nobody",
            )
        }
    }

    /**
     * The string defaults the Pkl module declares.
     *
     * The module is read, not evaluated: the evaluation happens at build
     * time, and what it produced is already compiled into the application.
     * A default this cannot read is a default the test refuses to guess.
     */
    private fun declaredDefaults(): Map<String, String> {
        val defaults = mutableMapOf<String, String>()
        configModules().forEach { module ->
            Regex("""^\s*(\w+):\s*String(?:\([^)]*\))?\s*=\s*\"([^\"]*)\"\s*$""", RegexOption.MULTILINE)
                .findAll(module.readText())
                .forEach { match ->
                    defaults[match.groupValues[1]] = match.groupValues[2]
                }
        }
        return defaults
    }

    /**
     * Every module of the configuration, in every directory of it.
     *
     * The configuration is a tree: the root module composes the modules
     * under `parts/`, and a value declared in one of them is a value the
     * configuration declares. A test that read the root module alone would
     * see an empty configuration the moment the first section moved into a
     * module of its own — and it would pass.
     */
    private fun configModules(): List<File> =
        File(repoRoot(), "config/app-config")
            .walkTopDown()
            .filter { it.isFile && it.extension == "pkl" }
            .sortedBy { it.path }
            .toList()

    private fun repoRoot(): File =
        generateSequence(File(System.getProperty("user.dir")).absoluteFile) {
            it.parentFile
        }.firstOrNull { File(it, "config/app-config").isDirectory }
            ?: error("could not find the repository root from ${System.getProperty("user.dir")}")
}
