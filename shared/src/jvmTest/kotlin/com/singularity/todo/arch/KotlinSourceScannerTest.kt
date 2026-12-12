package com.singularity.todo.arch

import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The scanner that tells code from prose.
 *
 * The gate is only as good as this: a rule that mistakes a URL for a comment
 * drops the line that follows it, and a rule that counts a KDoc as a use of
 * the library fails the build over a sentence.
 */
@Tag("fast")
class KotlinSourceScannerTest {
    @Test
    fun `a comment is not code`() {
        val code =
            KotlinSourceScanner.codeOnly(
                """
                |// a line comment
                |/* a block comment */
                |val kept = 1
                """.trimMargin(),
            )

        assertFalse("a line comment" in code)
        assertFalse("a block comment" in code)
        assertTrue("val kept = 1" in code)
    }

    @Test
    fun `a nested block comment is not code`() {
        val code =
            KotlinSourceScanner.codeOnly(
                """
                |/* outer /* inner */ still outer */
                |val kept = 1
                """.trimMargin(),
            )

        assertFalse("inner" in code)
        assertFalse("still outer" in code)
        assertTrue("val kept = 1" in code)
    }

    @Test
    fun `a URL in a string is not a comment`() {
        val code =
            KotlinSourceScanner.codeOnly(
                """
                |val link = "https://example.com/note/1"
                |val kept = 1
                """.trimMargin(),
            )

        assertFalse("example.com" in code)
        assertTrue("val kept = 1" in code)
    }

    @Test
    fun `a name in a string is not a reference`() {
        val code = KotlinSourceScanner.codeOnly("""val text = "com.example.Type" """.trimIndent())

        assertFalse("com.example.Type" in code)
        assertTrue("val text" in code)
    }

    @Test
    fun `a raw string is not code`() {
        // The source is built from characters: a raw string cannot be held
        // inside another raw string.
        val quote = 34.toChar()
        val triple = quote.toString() + quote + quote
        val source =
            "val text = " + triple + "\n" +
                "com.example.Type" + "\n" +
                triple + "\n" +
                "val kept = 1"

        val code = KotlinSourceScanner.codeOnly(source)

        assertFalse("com.example.Type" in code)
        assertTrue("val kept = 1" in code)
    }

    @Test
    fun `a char literal is not a string`() {
        val code =
            KotlinSourceScanner.codeOnly(
                """
                |val quote = '"'
                |val kept = 1
                """.trimMargin(),
            )

        assertTrue("val quote" in code)
        assertTrue("val kept = 1" in code)
    }

    @Test
    fun `an escaped quote does not end a string`() {
        val quote = 34.toChar()
        val backslash = 92.toChar()
        val source =
            "val text = " + quote + "a " + backslash + quote + " b" + quote + "\nval kept = 1"

        val code = KotlinSourceScanner.codeOnly(source)

        assertTrue("val kept = 1" in code)
    }

    @Test
    fun `the code in a string template is code`() {
        // The dollar is written as a character: a raw string would interpolate it.
        val quote = 34.toChar()
        val dollar = 36.toChar()
        val source = "val text = " + quote + "count: " + dollar + "{1 + 1}" + quote + " "

        val code = KotlinSourceScanner.codeOnly(source)

        assertFalse("count:" in code)
        assertTrue("1 + 1" in code)
    }

    @Test
    fun `a comment in a string template is not the end of the template`() {
        // A brace inside a comment is not the end of the interpolation. A scanner
        // that read it as one would leave the rest of the line in the string,
        // and a name that sits there would be lost with it.
        val quote = 34.toChar()
        val dollar = 36.toChar()
        val slash = 47.toChar()
        val star = 42.toChar()
        val source =
            "val text = " + quote + dollar + "{ " + slash + star + " } " + star + slash +
                " com.mohamedrejeb.richeditor }" + quote

        val code = KotlinSourceScanner.codeOnly(source)

        assertTrue("com.mohamedrejeb.richeditor" in code)
    }

    @Test
    fun `a line comment in a string template is not the end of the template`() {
        val quote = 34.toChar()
        val dollar = 36.toChar()
        val slash = 47.toChar()
        val source =
            "val text = " + quote + dollar + "{ " + slash + slash + " }" + "\n" +
                "com.mohamedrejeb.richeditor }" + quote

        val code = KotlinSourceScanner.codeOnly(source)

        assertTrue("com.mohamedrejeb.richeditor" in code)
    }

    @Test
    fun `a character literal in a string template is not the end of the template`() {
        // A brace in a character literal is a character, not the end of the
        // interpolation.
        val quote = 34.toChar()
        val dollar = 36.toChar()
        val singleQuote = 39.toChar()
        val brace = 125.toChar()
        val source =
            "val text = " + quote + dollar + "{ " + singleQuote + brace + singleQuote +
                " com.mohamedrejeb.richeditor }" + quote

        val code = KotlinSourceScanner.codeOnly(source)

        assertTrue("com.mohamedrejeb.richeditor" in code)
    }

    @Test
    fun `a nested string in a string template is not the end of the template`() {
        // The expression in a template may hold a string of its own. The string
        // closes back into the template — the expression goes on after it.
        val quote = 34.toChar()
        val dollar = 36.toChar()
        val source =
            "val text = " + quote + dollar + "{ " + quote + "inner" + quote +
                " com.mohamedrejeb.richeditor }" + quote

        val code = KotlinSourceScanner.codeOnly(source)

        assertTrue("com.mohamedrejeb.richeditor" in code)
    }

    @Test
    fun `a nested raw string in a string template is not the end of the template`() {
        val quote = 34.toChar()
        val dollar = 36.toChar()
        val triple = quote.toString() + quote + quote
        val source =
            "val text = " + quote + dollar + "{ " + triple + "inner" + triple +
                " com.mohamedrejeb.richeditor }" + quote

        val code = KotlinSourceScanner.codeOnly(source)

        assertTrue("com.mohamedrejeb.richeditor" in code)
    }

    @Test
    fun `the code keeps its shape`() {
        val source =
            """
            |package com.example
            |
            |class Example {
            |    val kept = 1
            |}
            """.trimMargin()

        assertEquals(source, KotlinSourceScanner.codeOnly(source))
    }
}
