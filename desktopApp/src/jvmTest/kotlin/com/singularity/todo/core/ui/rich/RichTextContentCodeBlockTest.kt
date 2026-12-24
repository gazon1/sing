@file:OptIn(ExperimentalTestApi::class)

package com.singularity.todo.core.ui.rich

import androidx.compose.foundation.layout.width
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.dp
import com.singularity.todo.core.settings.ThemeMode
import com.singularity.todo.core.ui.theme.SingularityTheme
import com.singularity.todo.test.helpers.runIsolatedComposeTest
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * The read-only surface renders a code block.
 *
 * A note is read in the note preview as often as it is written, and a block
 * that is written in the editor and lost in the preview would be a block the
 * person cannot read back. The surface is the same editor with a different
 * job, so the block comes through it — with its code, and with the language
 * the library colours it by.
 */
@Tag("fast")
class RichTextContentCodeBlockTest {
    @Test
    fun `the code of a block is shown as it was written`() =
        runIsolatedComposeTest {
            // The document is one text, so the words of the block are not a node
            // of their own: the surface lays its text out, and the layout is
            // where the words are.
            var laidOut: TextLayoutResult? = null

            setContent {
                SingularityTheme {
                    RichTextContent(
                        html = "<p>Before</p><pre><code class=\"language-kotlin\">val x = 1</code></pre><p>After</p>",
                        onTextLayout = { laidOut = it },
                    )
                }
            }
            waitForIdle()

            val drawn =
                assertNotNull(laidOut, "the surface never laid its text out").layoutInput.text.text
            assertTrue(drawn.contains("Before"), "the text around the block is still there: $drawn")
            assertTrue(drawn.contains("After"), "the text after the block is still there: $drawn")

            val code = "val x = 1"
            val at = drawn.indexOf(code)
            assertTrue(at >= 0, "the code of the block is drawn: $drawn")

            // The library colours the tokens of a code block, so a span over the
            // code is what says that the block was drawn as a block and not as
            // plain text that happens to be in the document.
            val styles =
                assertNotNull(laidOut, "the surface never laid its text out").layoutInput.text.spanStyles
            assertTrue(
                styles.any { it.start < at + code.length && it.end > at },
                "the code is drawn as a code block: $drawn",
            )
        }

    @Test
    fun `the block is drawn in the dark theme too`() =
        runIsolatedComposeTest {
            // A note is read in the theme the person chose, and a block that is
            // drawn in the light theme and lost in the dark one is a block that
            // cannot be read at night.
            var laidOut: TextLayoutResult? = null

            setContent {
                SingularityTheme(themeMode = ThemeMode.Dark) {
                    RichTextContent(
                        html = "<p>Before</p><pre><code class=\"language-kotlin\">val x = 1</code></pre><p>After</p>",
                        onTextLayout = { laidOut = it },
                    )
                }
            }
            waitForIdle()

            val drawn =
                assertNotNull(laidOut, "the surface never laid its text out").layoutInput.text.text
            assertTrue(drawn.contains("val x = 1"), "the code of the block is drawn: $drawn")
            assertTrue(drawn.contains("After"), "the text after the block is still there: $drawn")
        }

    @Test
    fun `a long line of code is drawn whole`() =
        runIsolatedComposeTest {
            // A line of code that is longer than the surface is wrapped or it is
            // scrolled — but it is not cut: a block that lost the end of its
            // line would be a block that shows code the note does not hold.
            val longLine = "val result = listOf(" + (1..40).joinToString(", ") { "\"item-$it\"" } + ")"
            var laidOut: TextLayoutResult? = null

            setContent {
                SingularityTheme {
                    RichTextContent(
                        html = "<pre><code class=\"language-kotlin\">$longLine</code></pre>",
                        onTextLayout = { laidOut = it },
                    )
                }
            }
            waitForIdle()

            val drawn =
                assertNotNull(laidOut, "the surface never laid its text out").layoutInput.text.text
            assertTrue(drawn.contains("item-40"), "the end of the line is drawn: $drawn")
            assertTrue(drawn.contains("item-1"), "the start of the line is drawn: $drawn")
        }

    @Test
    fun `the block is drawn whole on a narrow surface and on a wide one`() =
        runIsolatedComposeTest {
            // The surface the block is read on varies: a narrow pane on one
            // screen, a wide one on another. A block that is cut at the edge
            // of a narrow surface shows code the note does not hold, and a
            // block that is cut on a wide one hides the end of a line. The
            // surface wraps the line; it never cuts it.
            val longLine = "val result = listOf(" + (1..24).joinToString(", ") { "\"item-$it\"" } + ")"
            val html = "<pre><code class=\"language-kotlin\">$longLine</code></pre>"
            var narrow: TextLayoutResult? = null
            var wide: TextLayoutResult? = null

            setContent {
                SingularityTheme {
                    RichTextContent(
                        html = html,
                        modifier = Modifier.width(200.dp),
                        onTextLayout = { narrow = it },
                    )
                    RichTextContent(
                        html = html,
                        modifier = Modifier.width(1400.dp),
                        onTextLayout = { wide = it },
                    )
                }
            }
            waitForIdle()

            val narrowLayout = assertNotNull(narrow, "the narrow surface never laid its text out")
            val wideLayout = assertNotNull(wide, "the wide surface never laid its text out")

            for ((surface, layout) in listOf("narrow" to narrowLayout, "wide" to wideLayout)) {
                val drawn = layout.layoutInput.text.text
                assertTrue(drawn.contains("item-1"), "the start of the line is drawn on the $surface surface: $drawn")
                assertTrue(drawn.contains("item-24"), "the end of the line is drawn on the $surface surface: $drawn")
            }

            assertTrue(
                narrowLayout.lineCount > wideLayout.lineCount,
                "the narrow surface wraps the line and the wide one does not: " +
                    "${narrowLayout.lineCount} and ${wideLayout.lineCount}",
            )
        }
}
