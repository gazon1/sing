package com.singularity.todo.core.config

import com.singularity.todo.core.config.AppConfig.ConflictPolicy
import com.singularity.todo.core.config.AppConfig.Defaults
import com.singularity.todo.core.config.AppConfig.LlmDefaults
import com.singularity.todo.core.config.AppConfig.SyncDefaults
import com.singularity.todo.core.config.AppConfig.Theme
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * The consumer side of the Pkl proof (#3665).
 *
 * The test constructs the generated type and reads a value out of it, so a
 * change in the Pkl module that breaks the generated API fails here — in the
 * common test source set, which runs on the JVM and therefore covers the code
 * the Android target compiles as well.
 */
@Tag("fast")
class GeneratedConfigProbeTest {
    @Test
    fun `reads the theme out of the generated configuration`() {
        val defaults =
            Defaults(
                llm =
                    LlmDefaults(
                        defaultModelId = "gpt-4o-mini",
                        maxOutputTokens = 4096L,
                        endpoints = listOf("https://api.openai.com/v1"),
                    ),
                sync =
                    SyncDefaults(
                        intervalMinutes = 15L,
                        conflictPolicy = ConflictPolicy.LAST_WRITE_WINS,
                    ),
                theme = Theme.DARK,
                featureFlags = mapOf("offlineFirst" to true),
                supportEmail = null,
            )

        assertEquals("Dark", GeneratedConfigProbe.themeName(defaults))
    }
}
