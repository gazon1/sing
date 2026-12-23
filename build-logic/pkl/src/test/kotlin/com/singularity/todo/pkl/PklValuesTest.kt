package com.singularity.todo.pkl

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import java.io.File

/**
 * The value channel, proved.
 *
 * The channel turns two files into a third: the generated TYPES of the
 * configuration and the evaluated VALUES of it become the Kotlin the
 * application reads. It is the one place where a value can be lost or
 * changed on the way, so the properties asserted here are about that:
 *
 * - a scalar becomes a constant, and the constant carries the evaluated value;
 * - an ABSENT optional value stays absent — the channel does not invent a
 *   default for it, and it does not turn it into an empty string;
 * - a required value that the evaluation did not produce is refused, because a
 *   channel that invents one is a channel that lies;
 * - a value the channel cannot carry without guessing — a collection, a
 *   mapping, an enum — is refused, and the message names the property;
 * - the same types and the same values always produce the same Kotlin: the
 *   output is a function of its inputs, and nothing else.
 */
class PklValuesTest {
    @TempDir
    lateinit var dir: File

    @Test
    fun `a scalar becomes a constant that carries the value`() {
        val source =
            render(
                TYPES,
                """{"llm": {"defaultModelId": "gpt-4o-mini", "openAiBaseUrl": "https://api.openai.com/v1"}}""",
            )

        assertTrue(
            source.contains("public const val LLM_DEFAULT_MODEL_ID: String = \"gpt-4o-mini\""),
            source,
        )
        assertTrue(
            source.contains("public const val LLM_OPEN_AI_BASE_URL: String = \"https://api.openai.com/v1\""),
            source,
        )
    }

    @Test
    fun `an absent optional value stays absent`() {
        val source =
            render(
                TYPES,
                """{"llm": {"defaultModelId": "gpt-4o-mini", "openAiBaseUrl": "https://api.openai.com/v1"}}""",
            )

        assertTrue(source.contains("public val LLM_CUSTOM_BASE_URL: String? = null"), source)
        assertTrue(source.contains("customBaseUrl = LLM_CUSTOM_BASE_URL"), source)
        assertFalse(source.contains("LLM_CUSTOM_BASE_URL: String? = \"\""), source)
    }

    @Test
    fun `a missing required value is refused`() {
        val failure =
            assertThrows<PklPolicyException> {
                render(TYPES, """{"llm": {"openAiBaseUrl": "https://api.openai.com/v1"}}""")
            }

        assertTrue(failure.message!!.contains("defaultModelId"), failure.message)
        assertTrue(failure.message!!.contains("refuses to invent one"), failure.message)
    }

    @Test
    fun `a value the channel cannot carry is refused by name`() {
        val types = TYPES.replace("val customBaseUrl: String?", "val endpoints: List<String>")

        val failure =
            assertThrows<PklPolicyException> {
                render(
                    types,
                    """{"llm": {"defaultModelId": "gpt-4o-mini", "openAiBaseUrl": "https://x", "endpoints": ["https://x"]}}""",
                )
            }

        assertTrue(failure.message!!.contains("endpoints"), failure.message)
    }

    @Test
    fun `the same inputs produce the same Kotlin`() {
        val values = """{"llm": {"defaultModelId": "gpt-4o-mini", "openAiBaseUrl": "https://x"}}"""

        assertEquals(render(TYPES, values), render(TYPES, values))
    }

    @Test
    fun `a missing root class is refused`() {
        val failure =
            assertThrows<PklPolicyException> {
                types()
                PklValues.render(types(), values("{}"), "Config")
            }

        assertTrue(failure.message!!.contains("AppConfig"), failure.message)
    }

    @Test
    fun `the Kotlin lands in the package of the generated types`() {
        val output = File(dir, "values")

        val rendered =
            PklValues.render(
                types(),
                values("""{"llm": {"defaultModelId": "gpt-4o-mini", "openAiBaseUrl": "https://api.openai.com/v1"}}"""),
                "AppConfig",
            )
        PklValues.publish(rendered, output)

        val written =
            File(output, "com/singularity/todo/core/config/AppConfigValues.kt")
        assertTrue(written.isFile, "the values were not written: ${output.walkTopDown().toList()}")
        assertTrue(written.readText().contains("gpt-4o-mini"), written.readText())
    }

    @Test
    fun `the value object of the application configuration keeps its name`() {
        val source = render(TYPES, VALUES)

        assertTrue(source.contains("public object AppConfigValues"), source)
        assertTrue(source.contains("public val config: AppConfig"), source)
    }

    @Test
    fun `the value object is named after the root class of the configuration`() {
        val source = render(MY_CONFIG_TYPES, VALUES, "MyConfig")

        assertTrue(source.contains("public object MyConfigValues"), source)
        assertTrue(source.contains("public val config: MyConfig"), source)
        assertFalse(source.contains("AppConfigValues"), source)
    }

    @Test
    fun `the file of the values is named after the value object`() {
        val output = File(dir, "values")

        val rendered = PklValues.render(types("MyConfig", MY_CONFIG_TYPES), values(VALUES), "MyConfig")
        PklValues.publish(rendered, output)

        val written = File(output, "com/singularity/todo/core/config/MyConfigValues.kt")
        assertTrue(written.isFile, "the values of the second configuration are not there")
        assertTrue(written.readText().contains("public object MyConfigValues"), written.readText())
        assertFalse(
            File(output, "com/singularity/todo/core/config/AppConfigValues.kt").exists(),
            "the values of another configuration are there",
        )
    }

    @Test
    fun `a generation of another configuration leaves no Kotlin of the previous one behind`() {
        val output = File(dir, "values")
        val rendered = PklValues.render(types(), values(VALUES), "AppConfig")
        PklValues.publish(rendered, output)
        assertTrue(File(output, "com/singularity/todo/core/config/AppConfigValues.kt").isFile)

        val other = PklValues.render(types("MyConfig", MY_CONFIG_TYPES), values(VALUES), "MyConfig")
        PklValues.publish(other, output)

        assertFalse(
            File(output, "com/singularity/todo/core/config/AppConfigValues.kt").exists(),
            "the Kotlin of a previous generation survived",
        )
        assertTrue(File(output, "com/singularity/todo/core/config/MyConfigValues.kt").isFile)
    }

    @Test
    fun `a generation leaves no Kotlin of a previous one behind`() {
        val output = File(dir, "values")
        val stale = File(output, "com/singularity/todo/core/config/Removed.kt")
        stale.parentFile.mkdirs()
        stale.writeText("class Removed\n")

        val rendered =
            PklValues.render(
                types(),
                values("""{"llm": {"defaultModelId": "gpt-4o-mini", "openAiBaseUrl": "https://api.openai.com/v1"}}"""),
                "AppConfig",
            )
        PklValues.publish(rendered, output)

        assertFalse(stale.exists(), "the Kotlin of a previous generation survived")
    }

    @Test
    fun `a broken input fails the build`() {
        assertThrows<PklPolicyException> {
            PklValues.render(types(), values("{ not json"), "AppConfig")
        }
    }

    @Test
    fun `a required nested object becomes an instance`() {
        val source = render(NESTED_TYPES, """{"llm": {"defaultModelId": "gpt-4o-mini"}}""")

        assertTrue(source.contains("llm = AppConfig.Llm("), source)
        assertTrue(source.contains("public const val LLM_DEFAULT_MODEL_ID: String = \"gpt-4o-mini\""), source)
    }

    @Test
    fun `a required nested object without a value is refused`() {
        val failure = assertThrows<PklPolicyException> { render(NESTED_TYPES, "{}") }

        assertTrue(failure.message!!.contains("llm"), failure.message)
        assertTrue(failure.message!!.contains("refuses to invent one"), failure.message)
    }

    @Test
    fun `an optional nested object without a value is null`() {
        val source = render(NESTED_TYPES, """{"llm": {"defaultModelId": "gpt-4o-mini"}}""")

        assertTrue(source.contains("optionalLlm = null"), source)
        assertFalse(source.contains("optionalLlm = AppConfig.Llm("), source)
    }

    @Test
    fun `an optional nested object with an explicit null is null`() {
        val source =
            render(
                NESTED_TYPES,
                """{"llm": {"defaultModelId": "gpt-4o-mini"}, "optionalLlm": null}""",
            )

        assertTrue(source.contains("optionalLlm = null"), source)
    }

    @Test
    fun `an optional nested object with a value is an instance`() {
        val source =
            render(
                NESTED_TYPES,
                """{"llm": {"defaultModelId": "gpt-4o-mini"}, "optionalLlm": {"defaultModelId": "gpt-4o"}}""",
            )

        assertTrue(source.contains("optionalLlm = AppConfig.Llm("), source)
        assertFalse(source.contains("optionalLlm = null"), source)
    }

    @Test
    fun `an optional nested object of another shape is refused`() {
        val failure =
            assertThrows<PklPolicyException> {
                render(
                    NESTED_TYPES,
                    """{"llm": {"defaultModelId": "gpt-4o-mini"}, "optionalLlm": "not an object"}""",
                )
            }

        assertTrue(failure.message!!.contains("optionalLlm"), failure.message)
    }

    @Test
    fun `a nested optional value without a value is null`() {
        val source =
            render(
                NESTED_TYPES,
                """{"llm": {"defaultModelId": "gpt-4o-mini", "optional": null}}""",
            )

        assertTrue(source.contains("public val LLM_OPTIONAL: String? = null"), source)
        assertTrue(source.contains("optional = LLM_OPTIONAL"), source)
    }

    @Test
    fun `a nested optional object of another shape is refused by path`() {
        val failure =
            assertThrows<PklPolicyException> {
                render(
                    NESTED_TYPES,
                    """{"llm": {"defaultModelId": "gpt-4o-mini", "optional": ["not a string"]}}""",
                )
            }

        assertTrue(failure.message!!.contains("llm.optional"), failure.message)
    }

    @Test
    fun `two paths that name the same constant are refused`() {
        val failure =
            assertThrows<PklPolicyException> {
                render(COLLIDING_TYPES, """{"foo": {"barBaz": "one"}, "fooBar": {"baz": "two"}}""")
            }

        assertTrue(failure.message!!.contains("foo.barBaz"), failure.message)
        assertTrue(failure.message!!.contains("fooBar.baz"), failure.message)
        assertTrue(failure.message!!.contains("FOO_BAR_BAZ"), failure.message)
    }

    @Test
    fun `the same path with the same value is not a collision`() {
        val source =
            render(
                TYPES,
                """{"llm": {"defaultModelId": "gpt-4o-mini", "openAiBaseUrl": "https://x"}}""",
            )

        assertTrue(source.contains("public const val LLM_DEFAULT_MODEL_ID: String = \"gpt-4o-mini\""), source)
    }

    @Test
    fun `a string with control characters is rendered as a Kotlin string literal`() {
        val source =
            render(
                TYPES,
                """{"llm": {"defaultModelId": "A\nB\rC\tD\"E\\F${'$'}G\bH\fI\u0000\u0001\u001F\u007F\u0085\u2028\u2029Z", "openAiBaseUrl": "https://x"}}""",
            )

        val expectedLiteral =
            "\"A\\nB\\rC\\tD\\\"E\\\\F\\\$G\\bH\\u" + "000CI\\u" + "0000\\u" + "0001\\u" + "001f\\u" + "007f\\u" +
                "0085\\u" +
                "2028\\u" +
                "2029Z\""
        assertTrue(
            source.contains("public const val LLM_DEFAULT_MODEL_ID: String = $expectedLiteral"),
            source,
        )
    }

    @Test
    fun `a string with line separators round-trips through rendering`() {
        val source =
            render(
                TYPES,
                """{"llm": {"defaultModelId": "left\u2028middle\u2029right", "openAiBaseUrl": "https://x"}}""",
            )

        val expectedLiteral = "\"left\\u" + "2028middle\\u" + "2029right\""
        assertTrue(
            source.contains("public const val LLM_DEFAULT_MODEL_ID: String = $expectedLiteral"),
            source,
        )
    }

    @Test
    fun `unique nested properties keep their own constants`() {
        val source = render(COLLIDING_TYPES, """{"foo": {"barBaz": "one"}}""")

        assertTrue(source.contains("public const val FOO_BAR_BAZ: String = \"one\""), source)
    }

    /** The rendered Kotlin of the given types and values. */
    private fun render(
        types: String,
        values: String,
        rootClass: String = "AppConfig",
    ): String {
        val directory = File(dir, "types-${types.hashCode()}-$rootClass")
        directory.mkdirs()
        File(directory, "$rootClass.kt").writeText(types)
        val evaluated = File(dir, "values-${values.hashCode()}.json")
        evaluated.writeText(values)
        return PklValues.render(directory, evaluated, rootClass).source
    }

    /** The generated types of the test, as a directory. */
    private fun types(
        rootClass: String = "AppConfig",
        source: String = TYPES,
    ): File {
        val directory = File(dir, "types-$rootClass")
        directory.mkdirs()
        File(directory, "$rootClass.kt").writeText(source)
        return directory
    }

    /** The evaluated module of the test, as a file. */
    private fun values(content: String): File {
        val file = File(dir, "evaluated.json")
        file.writeText(content)
        return file
    }

    private companion object {
        /** The evaluated values of the test. */
        val VALUES = """{"llm": {"defaultModelId": "gpt-4o-mini", "openAiBaseUrl": "https://api.openai.com/v1"}}"""

        val TYPES =
            """
            package com.singularity.todo.core.config

            data class AppConfig(
              val llm: Llm
            ) {
              data class Llm(
                val defaultModelId: String,
                val openAiBaseUrl: String,
                val customBaseUrl: String?
              )
            }
            """.trimIndent()

        /** The generated types of a SECOND configuration: the same shape, another name. */
        val MY_CONFIG_TYPES =
            """
            package com.singularity.todo.core.config

            data class MyConfig(
              val llm: Llm
            ) {
              data class Llm(
                val defaultModelId: String,
                val openAiBaseUrl: String,
                val customBaseUrl: String?
              )
            }
            """.trimIndent()

        val NESTED_TYPES =
            """
            package com.singularity.todo.core.config

            data class AppConfig(
              val llm: Llm,
              val optionalLlm: Llm?
            ) {
              data class Llm(
                val defaultModelId: String,
                val optional: String?
              )
            }
            """.trimIndent()

        val COLLIDING_TYPES =
            """
            package com.singularity.todo.core.config

            data class AppConfig(
              val foo: Foo,
              val fooBar: Bar?
            ) {
              data class Foo(
                val barBaz: String
              )
              data class Bar(
                val baz: String
              )
            }
            """.trimIndent()
    }
}
